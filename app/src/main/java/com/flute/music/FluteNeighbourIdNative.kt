package com.flute.music

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Native id-less neighbour matching (2026-12-24, user: link wala
 * hissa Kotlin native karo, web so jaye to bhi chale).
 *
 * Pehle ye kaam web karta tha (ensureNearbyQueueIds +
 * searchYouTubeVideoId): album/playlist/Spotify se aaya gaana
 * bina videoId ke queue me placeholder rehta tha, web title+
 * artist search karke id bharta tha, tab native use garam kar
 * pata tha. WebView so jaye / mar jaye to native placeholder ko
 * skip kar deta tha — gaana chhoot jata tha, garam bhi nahi
 * hota tha. Ab wahi match native hai: service neighbour window
 * (-1..+5, repeat-all wrap) ke id-less entries yahan deta hai,
 * ye strict score se videoId dhoondh kar callback deta hai,
 * service queue entry me id bhar kar persist + timeline
 * reconcile + neighbour warming re-arm karta hai. Web wala
 * raasta fallback hai (purana APK / browser), capability gate
 * se ek hi malik rehta hai (FluteBridge.nativeLinkResolver).
 *
 * Galat gaana kabhi nahi: web ka hi strict matcher port hai
 * (matchVideoScore tiers 100/90/70/60, 60 se neeche reject) aur
 * web ka hi ad guard (sponsored/promo/short candidate reject,
 * sped-up/slowed/edit par koi filter NAHI — user fence).
 * Search legs FluteSearchNative ke songs+videos hain (alag
 * client per kind, typing search se takraav nahi, cache+dedupe
 * wahi). Query order web wala: "title artist official audio",
 * fir "title artist", fir "artist title audio" — pehli query me
 * 60+ mila to wahi final (web bhi weak-best grace ke baad wahi
 * leta tha), nahi mila tab agli query.
 *
 * Guard lifecycles:
 * - inFlight key: ON ensure() accept par, clear success/fail/
 *   exception teeno par (finally). Reader: ensure() dedupe.
 *   Ek gaane ki do search kabhi saath nahi.
 * - attempts: background sirf 1 attempt, fail par negative park.
 *   Urgent is gin-ti se bahar hai.
 * - negativeUntil: ON background fail par (10 min, web wala TTL),
 *   clear expiry par (ensure me prune) ya success par. Reader:
 *   ensure() — park ke dauraan search nahi, gaana placeholder
 *   hi rehta hai (skip behaviour purana wala, galat id nahi).
 * - lastAttemptAt: attempts ke beech kam se kam 4s gap (sync
 *   burst search storm na kare), clear success/park par.
 * - Maps capped 128 (expired pehle, fir sabse purana) — process
 *   bhar nahi badhenge.
 * - Offline: ensure() turant return, attempt count nahi badhta
 *   (online aane par refresh chain dobara mangegi).
 */
object FluteNeighbourIdNative {

    class Candidate(
        @JvmField val instanceId: String,
        @JvmField val title: String,
        @JvmField val artist: String,
        @JvmField val durationMs: Long,
        @JvmField val queueIndex: Int,
    )

    fun interface MatchCallback {
        /** Main thread par. videoId strict-match wala hi hai. */
        fun onMatch(candidate: Candidate, videoId: String, score: Int)
    }

    fun interface FailCallback {
        /** Main thread par. Urgent match pakka fail hua. */
        fun onFail(candidate: Candidate)
    }

    // Background lazy-match: sirf 1 attempt (2026-12-27 user
    // confirm — 3 attempt x 3 query x songs+videos data khata
    // tha). Fail par 10min park; gaana baari par aaye to urgent
    // hold-match pura raasta chalata hai, skip nahi hota.
    private const val MAX_ATTEMPTS = 1
    private const val NEGATIVE_TTL_MS = 10 * 60 * 1000L
    private const val MIN_ATTEMPT_GAP_MS = 4_000L
    private const val LEG_WAIT_MS = 6_000L
    private const val MAX_KEYS = 128
    private const val AD_MIN_SONG_SEC = 50L

    private val mainHandler = Handler(Looper.getMainLooper())
    // Do thread: +1 match aur ek aur neighbour saath chal sakte
    // hain, isse zyada search current gaane se pipe nahi chheenta.
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "flute-neighbour-id").apply { isDaemon = true }
    }
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val attempts = ConcurrentHashMap<String, Int>()
    private val negativeUntil = ConcurrentHashMap<String, Long>()
    private val lastAttemptAt = ConcurrentHashMap<String, Long>()

    private fun keyOf(c: Candidate): String =
        if (c.instanceId.isNotEmpty()) "inst:" + c.instanceId
        else "ta:" + norm(c.title) + "|" + norm(c.artist)

    /**
     * Window ke id-less candidates match karo. Callback sirf
     * strict match par, main thread par. Fail = koi callback
     * nahi (placeholder waisa hi), log me wajah.
     */
    @JvmStatic
    fun ensure(candidates: List<Candidate>?, offlineNow: Boolean,
               cb: MatchCallback?) {
        if (candidates.isNullOrEmpty() || cb == null) return
        if (offlineNow) return
        val now = System.currentTimeMillis()
        prune(now)
        for (c in candidates) {
            if (c.title.isBlank()) continue
            val key = keyOf(c)
            val parkUntil = negativeUntil[key]
            if (parkUntil != null && parkUntil > now) continue
            val last = lastAttemptAt[key]
            if (last != null && now - last < MIN_ATTEMPT_GAP_MS) continue
            if (!inFlight.add(key)) continue
            lastAttemptAt[key] = now
            try {
                executor.execute { runMatch(key, c, cb) }
            } catch (t: Throwable) {
                inFlight.remove(key)
                DiagnosticsLog.log("ENGINE",
                    "native neighbour id match submit fail \"${c.title}\": " +
                    t.javaClass.simpleName)
            }
        }
    }

    private val urgentInFlight = ConcurrentHashMap.newKeySet<String>()

    /**
     * Explicit tap / placeholder par land: user isi gaane ko
     * sunna chahta hai — negative park aur attempt-gap bypass,
     * fail par callback pakka (caller tabhi skip karega).
     * Background attempts gin-ti nahi badhti: tap ka fail
     * neighbour ko 10min park nahi karega. Ek key par ek hi
     * urgent; dusra tap usi ke result ka intezaar karega
     * (caller ka hold timer terminal hai).
     */
    @JvmStatic
    fun ensureUrgent(c: Candidate?, offlineNow: Boolean,
                     cb: MatchCallback?, failCb: FailCallback?) {
        if (c == null || cb == null || c.title.isBlank()) {
            if (c != null) failCb?.onFail(c)
            return
        }
        if (offlineNow) {
            failCb?.onFail(c)
            return
        }
        val key = keyOf(c)
        if (!urgentInFlight.add(key)) return
        try {
            executor.execute {
                try {
                    runMatch(key, c, cb, urgent = true, failCb = failCb)
                } finally {
                    urgentInFlight.remove(key)
                }
            }
        } catch (t: Throwable) {
            urgentInFlight.remove(key)
            mainHandler.post { failCb?.onFail(c) }
        }
    }

    private fun runMatch(key: String, c: Candidate, cb: MatchCallback,
                         urgent: Boolean = false,
                         failCb: FailCallback? = null) {
        try {
            val expectedSec = if (c.durationMs > 0) c.durationMs / 1000 else 0
            // Background: 1 query, songs leg only (neeche).
            // Urgent (tap/land): 3 query, songs fir videos.
            val queries = if (urgent) listOf(
                "${c.title} ${c.artist} official audio",
                "${c.title} ${c.artist}",
                "${c.artist} ${c.title} audio",
            ) else listOf("${c.title} ${c.artist}")
            var bestId = ""
            var bestScore = 0
            var bestTitle = ""
            var bestArtist = ""
            for (query in queries) {
                val rows = searchSongsFirst(query, c, expectedSec,
                    songsOnly = !urgent)
                for (row in rows) {
                    val videoId = row.optString("videoId", "")
                    if (videoId.isEmpty()) continue
                    val title = row.optString("title", "")
                    val artist = row.optString("artist", "")
                    val durSec = row.optLong("duration", 0)
                    val adReason = adLikeReason(title, artist, durSec,
                        expectedSec, c.title)
                    if (adReason != null) {
                        DiagnosticsLog.log("ADGUARD",
                            "dropped native-lazy-match item \"$title\" by " +
                            "$artist ($videoId, ${durSec}s) — $adReason")
                        continue
                    }
                    val score = matchVideoScore(title, artist, c.title, c.artist)
                    if (score < 60) continue
                    val official = OFFICIAL_RE.containsMatchIn(title)
                    val bestOfficial = OFFICIAL_RE.containsMatchIn(bestTitle)
                    if (score > bestScore ||
                        (score == bestScore && official && !bestOfficial)) {
                        bestId = videoId; bestScore = score
                        bestTitle = title; bestArtist = artist
                    }
                }
                // Web wala rule: is query me 60+ mila to final,
                // agli query sirf tab jab kuch na mila ho.
                if (bestId.isNotEmpty()) break
            }
            if (bestId.isNotEmpty()) {
                attempts.remove(key)
                negativeUntil.remove(key)
                lastAttemptAt.remove(key)
                DiagnosticsLog.log("ADGUARD",
                    "native lazy match \"${c.title}\" by ${c.artist} -> " +
                    "\"$bestTitle\" by $bestArtist ($bestId, score $bestScore)")
                mainHandler.post {
                    try { cb.onMatch(c, bestId, bestScore) }
                    catch (_: Throwable) {}
                }
            } else if (urgent) {
                DiagnosticsLog.log("ENGINE",
                    "native urgent match fail \"${c.title}\" — caller skip/park decide karega")
                mainHandler.post { failCb?.onFail(c) }
            } else {
                noteFailure(key, c)
            }
        } catch (t: Throwable) {
            DiagnosticsLog.log("ENGINE",
                "native neighbour id match fail \"${c.title}\": " +
                t.javaClass.simpleName)
            if (urgent) {
                mainHandler.post { failCb?.onFail(c) }
            } else {
                noteFailure(key, c)
            }
        } finally {
            inFlight.remove(key)
        }
    }

    private fun noteFailure(key: String, c: Candidate) {
        val n = (attempts[key] ?: 0) + 1
        if (n >= MAX_ATTEMPTS) {
            attempts.remove(key)
            lastAttemptAt.remove(key)
            negativeUntil[key] = System.currentTimeMillis() + NEGATIVE_TTL_MS
            DiagnosticsLog.log("ENGINE",
                "native neighbour id match gave up for \"${c.title}\" " +
                "after $n attempts — not re-searching for " +
                (NEGATIVE_TTL_MS / 60000) + "min")
        } else {
            attempts[key] = n
            DiagnosticsLog.log("ENGINE",
                "native neighbour id match miss ${n}/$MAX_ATTEMPTS " +
                "for \"${c.title}\" — refresh chain dobara mangegi")
        }
    }

    /**
     * Songs leg pehle; videos sirf tab jab songs me 60+ match
     * na mile (2026-12-26 data: har lazy-match dono leg parallel
     * chalata tha, Search/Home 21MB). Aam gaana songs me mil
     * jata hai — videos ka poora jawab download hi nahi hoga.
     * Videos fallback waisa hi hai (remix/edit wahan milte
     * hain), sirf order badla.
     */
    private fun searchSongsFirst(query: String, c: Candidate,
                                 expectedSec: Long,
                                 songsOnly: Boolean = false): List<JSONObject> {
        val songs = searchOneLeg(query, videos = false)
        // Background: videos leg kabhi nahi (2026-12-27).
        if (songsOnly) return songs
        val hasMatch = songs.any { row ->
            val vid = row.optString("videoId", "")
            vid.isNotEmpty()
                && adLikeReason(row.optString("title", ""),
                    row.optString("artist", ""),
                    row.optLong("duration", 0),
                    expectedSec, c.title) == null
                && matchVideoScore(row.optString("title", ""),
                    row.optString("artist", ""),
                    c.title, c.artist) >= 60
        }
        if (hasMatch) return songs
        return songs + searchOneLeg(query, videos = true)
    }

    private fun searchOneLeg(query: String,
                             videos: Boolean): List<JSONObject> {
        val latch = CountDownLatch(1)
        val rows = java.util.Collections.synchronizedList(
            ArrayList<JSONObject>())
        val collect = { payload: String ->
            try {
                val arr = JSONObject(payload).optJSONArray("tracks")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { rows.add(it) }
                    }
                }
            } catch (_: Throwable) {}
            latch.countDown()
        }
        // offlineNow=false: ensure() ne pehle hi offline gate
        // laga diya hai; leg ka apna offline fast-fail yahan
        // dobara check karne ki zaroorat nahi.
        // Lazy client alag (2026-12-27): user search supersede na ho.
        if (videos) FluteSearchNative.searchVideosLazy(query) { collect(it) }
        else FluteSearchNative.searchSongsLazy(query) { collect(it) }
        try {
            latch.await(LEG_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return ArrayList(rows)
    }

    private fun prune(now: Long) {
        negativeUntil.entries.removeIf { it.value <= now }
        if (attempts.size > MAX_KEYS) {
            val it = attempts.keys.iterator()
            while (attempts.size > MAX_KEYS && it.hasNext()) {
                val k = it.next()
                if (!inFlight.contains(k)) it.remove()
            }
        }
        if (lastAttemptAt.size > MAX_KEYS) {
            lastAttemptAt.entries.removeIf {
                now - it.value > NEGATIVE_TTL_MS && !inFlight.contains(it.key)
            }
            // Leak hunt 2026-12-24: expired-only pruning left the
            // map over cap for a whole TTL window of fresh keys.
            // Evict oldest non-in-flight until actually capped.
            while (lastAttemptAt.size > MAX_KEYS) {
                val oldest = lastAttemptAt.entries
                    .filter { !inFlight.contains(it.key) }
                    .minByOrNull { it.value } ?: break
                lastAttemptAt.remove(oldest.key)
            }
        }
        // Leak hunt 2026-12-24: was one eviction per prune call,
        // so a burst stayed over cap. Loop to the cap.
        while (negativeUntil.size > MAX_KEYS) {
            val oldest = negativeUntil.entries.minByOrNull { it.value }
                ?: break
            negativeUntil.remove(oldest.key)
        }
    }

    // ---- web matcher ka exact port (useYouTube.matchVideoScore) ----
    private fun norm(s: String): String =
        s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), " ").trim()

    internal fun matchVideoScore(title: String, artist: String,
                                 targetTitle: String,
                                 targetArtist: String): Int {
        val t = norm(title)
        val a = norm(artist)
        val tt = norm(targetTitle)
        val ta = norm(targetArtist)
        if (tt.isEmpty()) return 0
        val titleExact = t == tt
        val titleHasAll = tt.split(" ").all { w -> t.contains(w) }
        // Empty candidate artist must not match (web wala guard).
        val artistMatch = ta.isNotEmpty() && a.isNotEmpty() &&
            (a.contains(ta) || ta.contains(a))
        if (titleExact && artistMatch) return 100
        if (titleHasAll && artistMatch) return 90
        if (titleExact) return 70
        if (titleHasAll) return 60
        return 0
    }

    // ---- web ad guard ka port (lib/adGuard.ts adLikeReason,
    // autoPick=true). Sped-up/slowed/edit par koi rule nahi. ----
    private val SPONSORED_RE =
        Regex("""\b(sponsored|promoted|advertisement)\b|#ad\b""",
            RegexOption.IGNORE_CASE)
    private val PROMO_RE =
        Regex("""\bofficial\s+(trailer|teaser)\b|\b(movie|film)\s+trailer\b""",
            RegexOption.IGNORE_CASE)
    private val OFFICIAL_RE =
        Regex("""official (audio|video|lyric)""", RegexOption.IGNORE_CASE)

    internal fun adLikeReason(title: String, artist: String,
                              durSec: Long, expectedSec: Long,
                              targetTitle: String): String? {
        if (SPONSORED_RE.containsMatchIn(title) ||
            SPONSORED_RE.containsMatchIn(artist)) return "sponsored-title"
        if (Regex("""^\s*(ad|advertisement)\s*:""",
                RegexOption.IGNORE_CASE).containsMatchIn(title)) {
            return "sponsored-title"
        }
        val allowPromo = Regex("""\b(trailer|teaser)\b""",
            RegexOption.IGNORE_CASE).containsMatchIn(targetTitle)
        if (!allowPromo && PROMO_RE.containsMatchIn(title)) {
            return "promo-trailer"
        }
        if (durSec > 0 && durSec < AD_MIN_SONG_SEC &&
            !(expectedSec in 1..65)) {
            return "short-${durSec}s"
        }
        if (expectedSec >= 90 && durSec > 0 && durSec <= 75 &&
            durSec < expectedSec * 0.45) {
            return "short-vs-expected-${durSec}s-of-${expectedSec}s"
        }
        return null
    }
}
