package com.flute.music

import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Flute's one-place playback engine (2026-12-21).
 *
 * RiMusic/Kreate shape, rebuilt for Flute: one Kotlin resolver owns
 * stream minting, the URL cache, in-flight joining and stale-skip
 * cancellation. The only minting path is InnerTubeClient's direct
 * /player request (ANDROID_VR, then IOS, one visitorData session,
 * exact mint UA forwarded to ExoPlayer). NewPipeExtractor runs
 * only as fallback when both clients fail. No global format-health
 * and no second cache: the alternate format is simply the other
 * direct stream from the same /player response.
 *
 * Untouched by design: WebView UI, search/artist/photos, Dhun,
 * notification card/controls, Stage 1 ExoPlayer timeline and the
 * 5-play/10-minute auto-save rule. Java callers keep the exact
 * FluteStreamResolver API they already used.
 */
object FluteStreamResolver {
    const val FORMAT_OPUS = "opus"
    const val FORMAT_M4A = "m4a"

    private const val DEADLINE_MS = 4_000L
    // Dono InnerTube client haal me fail hue hon to agli baar unhe
    // sirf chhota probe budget milta hai — NewPipe race me pehle
    // shuru ho jata hai. Success milte hi poora budget wapas.
    private const val DEGRADED_DEADLINE_MS = 1_200L
    private const val DEGRADED_WINDOW_MS = 10 * 60 * 1000L
    private const val RACE_WAIT_MS = 15_000L
    // 20-audit native: NewPipe leg overall caps + shortened race
    // wait once InnerTube has failed (NewPipe is then the only leg
    // left; waiting the full 15s only delays the caller's park /
    // retry). ON at race/sequential start, expiry = leg deadline /
    // waitDeadline below, cleared by resolve() returning (winner,
    // both-failed, or deadline), reader = resolve() poll loop.
    private const val NEWPIPE_URGENT_DEADLINE_MS = 10_000L
    private const val NEWPIPE_BACKGROUND_DEADLINE_MS = 8_000L
    private const val NEWPIPE_JOINED_URGENT_DEADLINE_MS = 6_000L
    private const val RACE_WAIT_AFTER_INNERTUBE_FAIL_MS = 9_000L
    private const val FAILED_FORMAT_MS = 30 * 60 * 1000L
    // UNPLAYABLE negative cache (2026-12-30, native owner):
    // InnerTube ne UNPLAYABLE kaha aur NewPipe bhi fail hua
    // to us videoId par 20m extraction band — neighbour
    // prefetch, repeat-one reload, watchdog retry, sync
    // re-arm, koi bhi InnerTube/NewPipe dobara hammer nahi
    // karega. Caller ko turant UNPLAYABLE error milta hai,
    // iframe fallback (web) ya agla gaana (native) wahi
    // purana raasta leta hai, bas extraction ka kharch/time
    // bachta hai. Disk/cache hit is gate se PEHLE caller
    // side par hai (resolveQueueStream/bridge), isliye
    // downloaded gaana isse nahi rukta. ON: resolve() dono
    // leg fail + UNPLAYABLE saboot, expiry: 20m ya success
    // par clear, reader: extractAudioInternal gate.
    private const val UNPLAYABLE_NEGATIVE_MS = 20 * 60 * 1000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = InnerTubeClient()
    @Volatile private var initialized = false
    // Format-prefer ke liye (neeche recordedSpansFormat):
    // FluteApplication.onCreate / warmUp / bridge constructor
    // se milta hai. Null ho to prefer purana wala hi rehta hai.
    @Volatile private var appContext: android.content.Context? = null

    @JvmStatic
    fun initContext(context: android.content.Context?) {
        if (context != null && appContext == null) {
            appContext = context.applicationContext
        }
        // Quality setting prefs se load (default high).
        try { FluteAudioQuality.get(context) } catch (_: Throwable) {}
    }

    // One urgent lane (tap/Next/retry) and one background lane
    // (neighbour/download/prefetch). An urgent request cancels
    // queued background work for other songs: latest track wins,
    // skipped songs do not extract behind the tapped one.
    private val urgentExecutor = Executors.newFixedThreadPool(2) as ThreadPoolExecutor
    private val backgroundExecutor = Executors.newFixedThreadPool(2) as ThreadPoolExecutor
    // Speculative 403 mint lane (pattern audit 2026-12-22): the
    // fresh link minted in parallel with an alternate-format swap
    // used to queue on backgroundExecutor behind the depth-4
    // neighbour warming submitted in parallel, so it often landed
    // after the alt had already died. One dedicated thread: at
    // most one alt-swap incident is live at a time, and a second
    // speculative mint queueing here still beats waiting behind
    // four neighbours. Holder/cancel/cache semantics are exactly
    // the old extractAudio(vid, cb, false) ones — only the lane
    // differs (see extractAudioSpeculative).
    // newFixedThreadPool(1), not newSingleThreadExecutor: the
    // latter returns a delegating wrapper, and the cast to
    // ThreadPoolExecutor would throw at object init.
    private val speculativeExecutor = Executors.newFixedThreadPool(1) as ThreadPoolExecutor
    // Urgent race lanes: InnerTube aur NewPipe saath daudte hain,
    // pehla success jeet-ta hai. Haarnewala HTTP apne aap khatam
    // hota hai, uska result phenk diya jata hai (stash/format
    // sirf winner ka lagta hai).
    private val raceExecutor = Executors.newCachedThreadPool()
    @Volatile private var innerTubeBothFailedAtMs = 0L
    @Volatile private var innerTubeOkAtMs = 0L

    // Flag lifecycles: urgent/protectedJob/neighbourJob ON at
    // holder creation or when a waiter of that kind joins;
    // speculativeJob ON only at creation (it picks the lane in
    // startHolder, so a speculative waiter joining an existing
    // holder does not set it — that holder's lane is already
    // chosen). All clear with the holder: finish(), the
    // cancellers below, or promotion replacing the holder
    // (flags carried into the urgent holder). Readers:
    // startHolder (lane), cancelStaleRequestsExcept,
    // cancelNeighbourExcept, cancelJobs, resolve().
    private class InFlight(val videoId: String, @Volatile var urgent: Boolean, @Volatile var protectedJob: Boolean = false, @Volatile var neighbourJob: Boolean = false, @Volatile var speculativeJob: Boolean = false) {
        // Recheck hissa-C (2026-12-24): a non-neighbour waiter
        // (download / search prefetch / speculative mint) riding
        // a neighbour holder must not be pruned with the window
        // — cancelNeighbourExcept killed its extraction and the
        // download failed "superseded" though nobody superseded
        // it. ON: holder created by, or joined by, a
        // non-neighbour waiter. Clear: with the holder (finish/
        // cancel). Reader: cancelNeighbourExcept only — an
        // urgent tap still cancelStale-kills background work.
        @Volatile var plainWaiter: Boolean = false
        val waiters = ArrayList<AudioCallback>()
        @Volatile var future: Future<*>? = null
        @Volatile var startedAtMs = 0L
        @Volatile var done = false
        @Volatile var result: AudioResult? = null
    }

    private val inFlight = ConcurrentHashMap<String, InFlight>()
    private val failedUntil = ConcurrentHashMap<String, Long>()
    private val unplayableUntil = ConcurrentHashMap<String, Long>()
    private val unplayableLogAt = ConcurrentHashMap<String, Long>()
    private val lastChosen = ConcurrentHashMap<String, String>()
    // One-shot alternate stash: the other direct stream from the
    // same /player response, kept only while fresh so a 403 retry
    // can swap format instantly instead of re-extracting.
    private val alternateStash = ConcurrentHashMap<String, AudioResult>()

    class AudioResult {
        @JvmField var url = ""
        @JvmField var bitrate = 0L
        @JvmField var mimeType = ""
        @JvmField var formatName = ""
        @JvmField var audioTrackName = ""
        @JvmField var audioTrackType = ""
        @JvmField var formatClass = ""
        @JvmField var itag = 0
        @JvmField var durationSec = 0L
        @JvmField var alternateUrl = ""
        @JvmField var alternateBitrate = 0L
        @JvmField var alternateMimeType = ""
        @JvmField var alternateFormatName = ""
        @JvmField var alternateFormatClass = ""
        @JvmField var alternateItag = 0
        @JvmField var freshExtraction = false
        @JvmField var mintedAtMs = 0L
        @JvmField var userAgent = ""
        @JvmField var source = ""
        @JvmField var error = ""
        // Extraction ke samay ki quality setting — cache stamp.
        @JvmField var quality = ""
    }

    fun interface AudioCallback {
        fun onResult(result: AudioResult)
    }

    @JvmStatic
    fun init() {
        if (initialized) return
        initialized = true
        try { client.refreshVisitorData() } catch (_: Throwable) {}
    }

    @JvmStatic fun isInitialized(): Boolean = true

    /**
     * First-song cold fix (2026-12-22): idle-warm the two lazy
     * inits the first tap used to pay serially inside the urgent
     * race / player build — SimpleCache (SQLite index load) and
     * NewPipeExtractor init + class loading. Background thread,
     * best-effort, no playback, no network extraction. Called
     * ~2.5s after launch from MainActivity so it never competes
     * with first paint; both inits are idempotent and their
     * normal first-use paths stay as the fallback.
     */
    @JvmStatic
    fun warmUp(context: android.content.Context?) {
        if (context == null) return
        initContext(context)
        val appCtx = context.applicationContext
        Thread {
            val t0 = System.currentTimeMillis()
            try { FluteAudioCache.getCache(appCtx) } catch (_: Throwable) {}
            try { NewPipeFallback.warmInit() } catch (_: Throwable) {}
            DiagnosticsLog.log(
                "ENGINE",
                "idle warm-up done in " +
                    (System.currentTimeMillis() - t0) + "ms (cache+NewPipe)"
            )
        }.apply { isDaemon = true; name = "Flute-WarmUp" }.start()
    }

    @JvmStatic
    fun formatClassOf(itag: Int, mime: String?, formatName: String?): String {
        if (itag == 251 || itag == 250 || itag == 249) return FORMAT_OPUS
        if (itag == 140 || itag == 139) return FORMAT_M4A
        val m = (mime ?: "").lowercase(Locale.ROOT)
        if ("opus" in m || "webm" in m) return FORMAT_OPUS
        if ("mp4" in m || "m4a" in m) return FORMAT_M4A
        val f = (formatName ?: "").lowercase(Locale.ROOT)
        if ("webm" in f || "opus" in f) return FORMAT_OPUS
        if ("m4a" in f || "mp4" in f) return FORMAT_M4A
        return ""
    }

    @JvmStatic
    fun formatClassOfUrl(url: String?): String {
        if (url.isNullOrEmpty()) return ""
        val itag = queryParam(url, "itag")?.toIntOrNull()
        if (itag != null) {
            val cls = formatClassOf(itag, "", "")
            if (cls.isNotEmpty()) return cls
        }
        val mime = (queryParam(url, "mime") ?: "").lowercase(Locale.ROOT)
        if ("opus" in mime || "webm" in mime) return FORMAT_OPUS
        if ("mp4" in mime || "m4a" in mime) return FORMAT_M4A
        return ""
    }

    private fun queryParam(url: String, name: String): String? {
        for (prefix in listOf("&$name=", "?$name=")) {
            val i = url.indexOf(prefix)
            if (i >= 0) {
                val start = i + prefix.length
                val end = url.indexOf('&', start).let { if (it < 0) url.length else it }
                return url.substring(start, end)
            }
        }
        return null
    }

    /** RiMusic-architecture (2026-12-22, apna code): googlevideo
     *  stream URL par range=0-<clen> jodo — bina iske CDN
     *  throttling karta hai aur buffering dheemi padti hai.
     *  clen URL ke andar hi exact content length hai, isliye
     *  estimate ka truncation risk nahi. Idempotent: range pehle
     *  se ho ya clen na mile to URL jaisa hai waisa. */
    @JvmStatic
    fun withRangeParam(url: String?): String {
        if (url.isNullOrEmpty()) return url ?: ""
        if (queryParam(url, "range") != null) return url
        val clen = queryParam(url, "clen")?.toLongOrNull() ?: return url
        if (clen <= 0) return url
        return url + (if (url.contains("?")) "&" else "?") + "range=0-" + clen
    }

    private fun normalizeResultUrls(result: AudioResult?): AudioResult? {
        if (result == null) return null
        result.url = withRangeParam(result.url)
        result.alternateUrl = withRangeParam(result.alternateUrl)
        return result
    }

    private fun failedKey(videoId: String, cls: String) = "$videoId|$cls"

    @JvmStatic
    fun videoFormatDeadMarkAtMs(videoId: String?, formatClass: String?): Long {
        if (videoId.isNullOrEmpty() || formatClass.isNullOrEmpty()) return 0
        val until = failedUntil[failedKey(videoId, formatClass)] ?: return 0
        if (System.currentTimeMillis() >= until) return 0
        return until - FAILED_FORMAT_MS
    }

    @JvmStatic
    fun isFormatDeadForVideo(videoId: String?, formatClass: String?): Boolean {
        if (videoId.isNullOrEmpty() || formatClass.isNullOrEmpty()) return false
        val until = failedUntil[failedKey(videoId, formatClass)] ?: return false
        return System.currentTimeMillis() < until
    }

    /** Per-video only. One song's 403 never poisons other songs. */
    @JvmStatic
    fun isFormatDead(videoId: String?, formatClass: String?): Boolean =
        isFormatDeadForVideo(videoId, formatClass)

    @JvmStatic
    fun markStreamFailed(videoId: String?, failedClass: String?): String {
        if (videoId.isNullOrEmpty()) return ""
        // 403 fresh guarantee (2026-12-27 confirm): format class
        // pehchan me na aaye tab bhi URL + NewPipe page cache
        // girao — warna retry cache-hit wahi mare URL deta tha.
        // Dead-mark sirf pehchane format par, cache-girana hamesha.
        Cache.invalidate(videoId)
        NewPipeFallback.invalidateInfoCache(videoId)
        val cls = if (failedClass.isNullOrEmpty()) lastChosen[videoId] ?: return ""
                  else failedClass
        if (cls != FORMAT_OPUS && cls != FORMAT_M4A) return ""
        // Cap (audit batch B): expired marks first, then oldest
        // expiry — the map must not grow for the whole session.
        if (failedUntil.size > 256) {
            val nowMs = System.currentTimeMillis()
            failedUntil.entries.removeIf { it.value <= nowMs }
            while (failedUntil.size > 256) {
                val oldest = failedUntil.entries.minByOrNull { it.value }
                    ?: break
                failedUntil.remove(oldest.key)
            }
        }
        failedUntil[failedKey(videoId, cls)] =
            System.currentTimeMillis() + FAILED_FORMAT_MS
        // Cache upar hi gir chuka hai (Drifter trap + class-
        // unknown raasta dono).
        DiagnosticsLog.log("ENGINE",
            "format health: $cls failed for \"$videoId\" — alternate first for 30m (per-video only)")
        return cls
    }

    @JvmStatic
    fun markStreamFailed(videoId: String?) { markStreamFailed(videoId, "") }

    @JvmStatic
    fun markStreamSucceeded(videoId: String?, formatClass: String?) {
        if (videoId.isNullOrEmpty() || formatClass.isNullOrEmpty()) return
        if (failedUntil.remove(failedKey(videoId, formatClass)) != null) {
            DiagnosticsLog.log("ENGINE",
                "format health: $formatClass played OK — failed flag cleared")
        }
    }

    /** UNPLAYABLE negative cache bacha hai kya (20m). */
    @JvmStatic
    fun isUnplayableNegativeCached(videoId: String?): Boolean {
        if (videoId.isNullOrEmpty()) return false
        val until = unplayableUntil[videoId] ?: return false
        if (System.currentTimeMillis() < until) return true
        unplayableUntil.remove(videoId, until)
        return false
    }

    private fun markUnplayable(videoId: String) {
        val now = System.currentTimeMillis()
        if (unplayableUntil.size > 256) {
            unplayableUntil.entries.removeIf { it.value <= now }
            while (unplayableUntil.size > 256) {
                val oldest = unplayableUntil.entries
                    .minByOrNull { it.value } ?: break
                unplayableUntil.remove(oldest.key)
            }
        }
        unplayableUntil[videoId] = now + UNPLAYABLE_NEGATIVE_MS
        DiagnosticsLog.log("ENGINE",
            "UNPLAYABLE negative cache ON 20m \"$videoId\" — " +
            "InnerTube/NewPipe extraction band, iframe/agla raasta")
    }

    @JvmStatic
    fun noteChosenFormat(videoId: String?, formatClass: String?) {
        if (videoId.isNullOrEmpty() || formatClass.isNullOrEmpty()) return
        if (lastChosen.size > 256 && !lastChosen.containsKey(videoId)) {
            // Evict a slice, not clear-all: clear-all also dropped
            // the CURRENT song's chosen format, so its next 403
            // could not be attributed to a class.
            var evict = 64
            val it = lastChosen.keys.iterator()
            while (evict > 0 && it.hasNext()) {
                val k = it.next()
                if (k != videoId) { it.remove(); evict-- }
            }
        }
        lastChosen[videoId] = formatClass
    }

    private fun stashAlternate(videoId: String, out: AudioResult) {
        try {
            if (out.alternateUrl.isEmpty()) return
            if (out.alternateFormatClass.isEmpty() ||
                out.alternateFormatClass == out.formatClass) return
            val cutoff = System.currentTimeMillis() - 6 * 60 * 1000L
            alternateStash.entries.removeIf { it.value.mintedAtMs < cutoff }
            while (alternateStash.size > 96) {
                val oldest = alternateStash.entries.minByOrNull { it.value.mintedAtMs }
                    ?: break
                alternateStash.remove(oldest.key)
            }
            alternateStash[videoId] = AudioResult().apply {
                url = out.alternateUrl; bitrate = out.alternateBitrate
                mimeType = out.alternateMimeType
                formatName = out.alternateFormatName
                formatClass = out.alternateFormatClass
                itag = out.alternateItag; durationSec = out.durationSec
                mintedAtMs = out.mintedAtMs; userAgent = out.userAgent
                source = out.source; freshExtraction = true
                quality = out.quality
            }
        } catch (_: Throwable) {}
    }

    /** One-shot: stashed alternate when fresh (opus 3m, m4a 6m),
     *  of a different class than the failed one, and not marked
     *  dead for this video; null otherwise (caller re-extracts,
     *  and markStreamFailed already steered that extraction to
     *  the other format). Per-video only — no global poisoning. */
    /** #35: memory pressure — drop the alternate-format stash
     *  (rebuildable: next extraction re-stashes). Playback and
     *  the stream-URL cache are untouched. */
    @JvmStatic
    fun dropAlternateStash() {
        try { alternateStash.clear() } catch (_: Throwable) {}
    }

    @JvmStatic
    fun takeFreshAlternate(videoId: String?, failedClass: String?): AudioResult? {
        try {
            if (videoId.isNullOrEmpty()) return null
            val s = alternateStash.remove(videoId) ?: return null
            if (s.url.isEmpty()) return null
            // 403 fix 2026-12-22: alternate usi umar ka hai jis
            // URL ne abhi 403 diya — purana alt aksar khud mar
            // chuka hota hai aur uska buffering stall sequential
            // time khata hai (Malang Sajna 20s). Windows urgent
            // cache se align: opus 2m / m4a 5m (pehle 3m/6m);
            // isse purana alt skip, seedha fresh extraction.
            val maxAgeMs = if (s.formatClass == FORMAT_M4A) 5 * 60 * 1000L
                           else 2 * 60 * 1000L
            if (System.currentTimeMillis() - s.mintedAtMs > maxAgeMs) return null
        // Quality badli ho to purana alt nahi — fresh extraction
        // nayi quality par hoga (bajta gaana isse nahi rukta,
        // alt sirf 403 recovery ka shortcut hai).
        if (s.quality.isNotEmpty()
            && s.quality != FluteAudioQuality.get(appContext)) return null
            if (!failedClass.isNullOrEmpty() && failedClass == s.formatClass) return null
            if (isFormatDeadForVideo(videoId, s.formatClass)) return null
            return normalizeResultUrls(s)
        } catch (_: Throwable) {
            return null
        }
    }

    @JvmStatic
    fun extractAudio(videoId: String?, cb: AudioCallback?) =
        extractAudio(videoId, cb, true)

    /** Mix second-song extraction: a main-track tap must not cancel it. */
    @JvmStatic
    fun extractAudioProtected(videoId: String?, cb: AudioCallback?) =
        extractAudioInternal(videoId, cb, true, true)

    @JvmStatic
    fun extractAudio(videoId: String?, cb: AudioCallback?, urgent: Boolean) =
        extractAudioInternal(videoId, cb, urgent, false)

    /** Neighbour-window warming (pattern fix 2026-12-22: 3-4 gaane
     *  instant, fir stall). A rapid Next used to cancelStale-kill
     *  the +2/+3 extraction that would have made the NEXT Next
     *  instant, so the window never slid ahead of a skip burst.
     *  Pure neighbour jobs survive an urgent tap; the service
     *  prunes out-of-window ones itself via cancelNeighbourExcept
     *  on every reschedule, so stale warming cannot pile up. A
     *  neighbour the user then TAPS becomes urgent and loses the
     *  survival exemption (see cancelStaleRequestsExcept). */
    @JvmStatic
    fun extractAudioNeighbour(videoId: String?, cb: AudioCallback?) =
        extractAudioInternal(videoId, cb, false, false, true)

    /** Speculative 403 mint: same semantics as the old
     *  extractAudio(videoId, cb, false) call — non-urgent
     *  sequential/race resolve, joins an existing holder as a
     *  plain waiter, a user Next tap still cancelStale-kills it,
     *  an alt 403 still joins/promotes it — but a fresh holder
     *  runs on speculativeExecutor instead of queueing behind
     *  neighbour warming on backgroundExecutor. */
    @JvmStatic
    @JvmOverloads
    fun extractAudioSpeculative(videoId: String?, cb: AudioCallback?, urgent: Boolean = false) =
        extractAudioInternal(videoId, cb, false, false, false, true)

    private fun extractAudioInternal(videoId: String?, cb: AudioCallback?,
                                     urgent: Boolean, protectedJob: Boolean,
                                     neighbourJob: Boolean = false,
                                     speculativeJob: Boolean = false) {
        if (cb == null) return
        if (videoId.isNullOrEmpty()) {
            val failed = AudioResult().apply { error = "no video id" }
            mainHandler.post { try { cb.onResult(failed) } catch (_: Throwable) {} }
            return
        }
        // UNPLAYABLE gate: extraction shuru hi mat karo.
        // Urgent tap bhi yahi se turant iframe/agla raasta
        // lega — 20m ke andar wahi UNPLAYABLE jawab pakka
        // hai, hammer sirf data/time khata tha. Log 1/min
        // per video, warna neighbour schedule spam karega.
        if (isUnplayableNegativeCached(videoId)) {
            val nowMs = System.currentTimeMillis()
            val lastLog = unplayableLogAt[videoId] ?: 0L
            if (nowMs - lastLog >= 60_000L) {
                unplayableLogAt[videoId] = nowMs
                val leftMin = ((unplayableUntil[videoId] ?: nowMs)
                    - nowMs + 59_999L) / 60_000L
                DiagnosticsLog.log("ENGINE",
                    "UNPLAYABLE negative cache hit \"$videoId\" — " +
                    "extraction band, ~${leftMin}m baki")
            }
            val failed = AudioResult().apply {
                error = "UNPLAYABLE negative-cache (20m) — " +
                    "extraction band"
            }
            mainHandler.post { try { cb.onResult(failed) } catch (_: Throwable) {} }
            return
        }
        init()
        if (urgent) cancelStaleRequestsExcept(videoId)

        val mine = InFlight(videoId, urgent, protectedJob, neighbourJob, speculativeJob)
        mine.plainWaiter = !neighbourJob
        synchronized(mine) { mine.waiters.add(cb) }
        val existing = inFlight.putIfAbsent(videoId, mine)
        if (existing != null) {
            var doneResult: AudioResult? = null
            var promoted: InFlight? = null
            var waiterOverflow = false
            synchronized(existing) {
                // 40-audit playback: a protected (Mix) waiter joining a
                // holder a main tap created first must upgrade the
                // holder — otherwise the next tap's cancelStale killed
                // the Mix extraction it was supposed to protect.
                if (protectedJob) existing.protectedJob = true
                if (neighbourJob) existing.neighbourJob = true
                if (!neighbourJob) existing.plainWaiter = true
                // speculativeJob deliberately NOT set on join: it
                // only picks the lane at startHolder, and this
                // holder's lane is already chosen — the speculative
                // waiter simply rides it, exactly as it rode a
                // neighbour/urgent holder before the lane existed.
                if (existing.done) {
                    doneResult = existing.result
                } else if (urgent && !existing.urgent &&
                    existing.startedAtMs > 0) {
                    // Delay fix 2026-12-22 + 2026-12-24 (Sao Paulo
                    // log: prefetch chal raha tha, Next par cancel +
                    // shuru se extraction, 12.9s): jo background
                    // extraction SHURU ho chuki hai use cancel karke
                    // restart karna hamesha dheema hai, umar chahe
                    // 100ms ho ya 2s — 700ms wali shart timeline
                    // loader ke urgent join par bhi cancel karwa
                    // deti thi. Usi ko join karo, waiter ko wahi
                    // result milega. Sirf QUEUED holder (startedAtMs
                    // = 0, koi kaam shuru nahi) promote hota hai
                    // neeche, taaki urgent lane me turant chale.
                    // Degraded haal me background bhi race chalata
                    // hai, healthy haal me InnerTube sequential
                    // jeet-ta hai — join urgent race se peeche nahi.
                    existing.urgent = true
                    existing.waiters.add(cb)
                    DiagnosticsLog.log("ENGINE",
                        "urgent joined in-flight prefetch \"" + videoId +
                        "\" age=" +
                        (System.currentTimeMillis() - existing.startedAtMs) +
                        "ms — restart nahi kiya")
                } else if (urgent && !existing.urgent) {
                    // A user tapped Next while this song was only being
                    // prefetched. Replace the background job with an urgent
                    // InnerTube/NewPipe race and carry every waiter forward.
                    val urgentHolder = InFlight(videoId, true, existing.protectedJob || protectedJob, existing.neighbourJob || neighbourJob, existing.speculativeJob || speculativeJob)
                    urgentHolder.plainWaiter = existing.plainWaiter || !neighbourJob
                    urgentHolder.waiters.addAll(existing.waiters)
                    urgentHolder.waiters.add(cb)
                    if (inFlight.replace(videoId, existing, urgentHolder)) {
                        existing.done = true
                        existing.result = AudioResult().apply {
                            error = "background extraction promoted to urgent"
                        }
                        existing.waiters.clear()
                        existing.future?.cancel(true)
                        // The old background InnerTube call may be inside a
                        // blocking socket read; close that socket before the
                        // urgent replacement starts.
                        try { client.cancelPlayerRequests(videoId) } catch (_: Throwable) {}
                        try { NewPipeFallback.cancel(videoId) } catch (_: Throwable) {}
                        promoted = urgentHolder
                    } else {
                        existing.waiters.add(cb)
                    }
                } else if (existing.waiters.size >= 64) {
                    // Leak hunt 2026-12-24: join list had no cap
                    // (Similar/Search cap theirs). Only NON-urgent
                    // joins land here — an urgent tap/Next waiter
                    // is never refused. Past 64 the extra waiter
                    // gets an immediate error answer below instead
                    // of queueing on the holder without bound.
                    waiterOverflow = true
                } else {
                    existing.waiters.add(cb)
                }
            }
            if (waiterOverflow) {
                val failed = AudioResult().apply {
                    error = "too many waiters for in-flight extraction"
                }
                mainHandler.post { try { cb.onResult(failed) } catch (_: Throwable) {} }
            } else if (promoted != null) {
                startHolder(promoted!!)
            } else if (doneResult != null) {
                mainHandler.post { try { cb.onResult(doneResult!!) } catch (_: Throwable) {} }
            }
            return
        }
        startHolder(mine)
    }

    private fun startHolder(holder: InFlight) {
        val task = Runnable {
            if (holder.done) return@Runnable
            val started = System.currentTimeMillis()
            holder.startedAtMs = started
            val out = try {
                resolve(holder.videoId, holder.urgent, started, holder)
            } catch (t: Throwable) {
                AudioResult().apply { error = t.message ?: "resolve failed" }
            }
            finish(holder, out)
        }
        val future = try {
            // Lane is picked once, here: urgent wins over
            // speculative (a promoted holder is urgent), a fresh
            // speculative holder gets its own thread, everything
            // else is background. A holder upgraded to urgent
            // AFTER submit (>=700ms join) stays on its lane and
            // resolve() re-reads holder.urgent — same as the old
            // background-lane join.
            (when {
                holder.urgent -> urgentExecutor
                holder.speculativeJob -> speculativeExecutor
                else -> backgroundExecutor
            }).submit(task)
        } catch (t: Throwable) {
            // Submit rejection must still answer every waiter and
            // clear inFlight — a leaked holder hangs this song forever.
            finish(holder, AudioResult().apply {
                error = "extraction submit failed: " + (t.message ?: t.javaClass.simpleName)
            })
            return
        }
        holder.future = future
        // Promotion can race the first submit before `future` is stored.
        if (holder.done) future.cancel(true)
    }

    private fun innerTubeDegraded(): Boolean {
        val failedAt = innerTubeBothFailedAtMs
        val okAt = innerTubeOkAtMs
        return failedAt > 0 && failedAt > okAt &&
            System.currentTimeMillis() - failedAt < DEGRADED_WINDOW_MS
    }

    private fun innerTubeDeadlineMs(): Long =
        if (innerTubeDegraded()) DEGRADED_DEADLINE_MS else DEADLINE_MS

    /** InnerTube leg. Success par AudioResult, fail par null
     *  (health stamp lag jata hai taaki agli baar probe budget
     *  chhota ho). Stash/noteChosen yahan NAHI — sirf winner ka. */
    private fun innerTubeAudio(videoId: String, prefer: String,
                               urgent: Boolean, started: Long,
                               holder: InFlight? = null): AudioResult? {
        val fast = client.getStreamFastSync(videoId, prefer, innerTubeDeadlineMs())
        if (fast == null || !isPlayableUrl(fast.url)) {
            // Audit batch B: a CANCELLED leg (superseded by a
            // newer tap, promoted background job, race loser
            // interrupted after the winner landed, service
            // destroy) is not an InnerTube failure — stamping
            // degraded here shrank the NEXT song's probe budget
            // for 10 minutes after every rapid Next burst.
            val cancelled = Thread.currentThread().isInterrupted ||
                (holder != null && holder.done)
            if (!cancelled) {
                innerTubeBothFailedAtMs = System.currentTimeMillis()
            }
            return null
        }
        innerTubeOkAtMs = System.currentTimeMillis()
        val out = AudioResult()
        out.url = fast.url ?: ""
        out.bitrate = fast.bitrate
        out.mimeType = fast.mimeType ?: ""
        out.formatName = if (out.mimeType.contains("opus")) "WebM Opus" else "M4A"
        out.audioTrackName = fast.audioTrackName ?: ""
        out.itag = fast.itag
        out.formatClass = formatClassOf(fast.itag, out.mimeType, "")
        out.durationSec = fast.durationSec
        out.alternateUrl = fast.alternateUrl ?: ""
        out.alternateBitrate = fast.alternateBitrate
        out.alternateMimeType = fast.alternateMimeType ?: ""
        out.alternateFormatName =
            if (out.alternateMimeType.contains("opus")) "WebM Opus" else "M4A"
        out.alternateFormatClass =
            formatClassOf(fast.alternateItag, out.alternateMimeType, "")
        out.alternateItag = fast.alternateItag
        out.userAgent = fast.userAgent ?: ""
        out.source = "InnerTube/" + (fast.clientUsed ?: "")
        out.mintedAtMs = started
        out.freshExtraction = true
        DiagnosticsLog.log("ENGINE",
            "InnerTube OK \"$videoId\": ${out.formatClass} " +
            (if (urgent) "urgent" else "background") +
            " itag=${out.itag} bitrate=${out.bitrate / 1000}kbps" +
            " quality=${FluteAudioQuality.get(appContext)}" +
            (if (FluteAudioQuality.ULTRA == FluteAudioQuality.get(appContext)
                    && out.bitrate in 1..160_000)
                " (ultra source me nahi, actual yahi hai)" else "") +
            " via ${fast.clientUsed} in " +
            "${System.currentTimeMillis() - started}ms")
        return out
    }

    /** Reject fast-but-unusable results before they can win the race/cache. */
    private fun isPlayableUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val uri = Uri.parse(url)
            (uri.scheme == "https" || uri.scheme == "http") &&
                !uri.host.isNullOrBlank()
        } catch (_: Throwable) {
            false
        }
    }

    private fun isPlayableResult(result: AudioResult?): Boolean =
        result != null && isPlayableUrl(result.url)

    /** Side effects (chosen-format note + alternate stash) may
     *  only land while this job is still the live one for the
     *  video: a cancelled/superseded extraction finishing late
     *  used to overwrite the newer song's stash/chosen format
     *  (audit batch B). */
    private fun jobStillLive(holder: InFlight?): Boolean =
        holder == null || (!holder.done &&
            inFlight[holder.videoId] === holder)

    /** Disk spans ka recorded format, jab spans asal me hon aur
     *  wo format dead-marked na ho; warna "". Extraction thread
     *  par chalta hai (main nahi): ek prefs read + cache index
     *  query. Cache cold ho to index banane ke bajaye recorded
     *  par bharosa (hasSpansOrColdCache) — pehla Next dheema
     *  nahi hoga. Context na mile to "" = purana prefer. */
    private fun recordedSpansFormat(videoId: String): String {
        return try {
            val ctx = appContext ?: return ""
            val recorded = FluteAudioCache.recordedHeadFormat(ctx, videoId)
            if (recorded != FORMAT_OPUS && recorded != FORMAT_M4A) return ""
            if (isFormatDeadForVideo(videoId, recorded)) return ""
            if (!FluteAudioCache.hasSpansOrColdCache(ctx, videoId)) return ""
            recorded
        } catch (_: Throwable) {
            ""
        }
    }

    private fun resolve(videoId: String, urgent: Boolean, started: Long,
                        holder: InFlight? = null): AudioResult {
        // Urgent-join upgrade (2026-12-22 recheck): when an urgent
        // tap joins a >=700ms background job, extractAudioInternal
        // flips holder.urgent (@Volatile) instead of restarting.
        // Re-read it here rather than trusting only the captured
        // parameter, so an upgrade that lands before this branch
        // decision takes the urgent race path and the urgent
        // format preference below. An upgrade landing after the
        // sequential leg has already started cannot retroactively
        // parallelise that leg — it finishes/fails first, then
        // NewPipe runs exactly as before.
        FluteDataUsage.noteExtraction()
        val qualityAtStart = FluteAudioQuality.get(appContext)
        val urgentNow = urgent || holder?.urgent == true
        val opusFailed = isFormatDeadForVideo(videoId, FORMAT_OPUS)
        val m4aFailed = isFormatDeadForVideo(videoId, FORMAT_M4A)
        // Format-flip evict fix (2026-12-24 data audit): disk par
        // pehle se spans hon (maslan urgent play ke opus spans)
        // aur background/download extraction m4a prefer karke
        // m4a link laaye, to playback/download guard poora gaana
        // removeResource kar deta tha — cached bytes barbaad,
        // gaana dobara network se. Ab spans wala recorded format
        // hi prefer hai, taaki link spans se mile. Dead-format
        // mark iske UPAR hai: recorded format hi 403 se mara ho
        // to use prefer nahi karenge (evict tab sahi hai, mara
        // format bajega hi nahi). Spans na hon to purana niyam:
        // background m4a (precache format), urgent khula ranking.
        val recorded = recordedSpansFormat(videoId)
        val prefer = when {
            opusFailed && !m4aFailed -> FORMAT_M4A
            m4aFailed && !opusFailed -> FORMAT_OPUS
            recorded.isNotEmpty() -> recorded
            !urgentNow -> FORMAT_M4A
            else -> ""
        }
        if (!urgentNow && !innerTubeDegraded()) {
            // Background/prefetch healthy InnerTube par sequential:
            // gaana baj raha hota hai, double extraction ka data
            // kharch mat karo. Lekin degraded haal me (log
            // 2026-12-22: VR/IOS cooldown, NewPipe hi jeet raha
            // 2.1-3.0s me) sequential matlab pehle 1.2s bimaar
            // InnerTube ka intezaar, fir NewPipe — neighbour
            // Next se pehle ready hi nahi hota tha. Degraded me
            // background bhi urgent jaisi race chalata hai.
            val fast = normalizeResultUrls(innerTubeAudio(videoId, prefer, false, started, holder))
            if (fast != null) fast.quality = qualityAtStart
            if (isPlayableResult(fast)) {
                if (jobStillLive(holder)) {
                    noteChosenFormat(videoId, fast!!.formatClass)
                    stashAlternate(videoId, fast)
                }
                return fast!!
            }
            // Bounded sequential leg: a background job joined by an
            // urgent tap mid-flight must not inherit an unbounded
            // NewPipe extraction. Joined-urgent gets the shorter cap.
            val npDeadlineMs = if (holder?.urgent == true)
                NEWPIPE_JOINED_URGENT_DEADLINE_MS
            else NEWPIPE_BACKGROUND_DEADLINE_MS
            val np = normalizeResultUrls(
                NewPipeFallback.extract(videoId, prefer, npDeadlineMs))!!
            np.quality = qualityAtStart
            if (isPlayableResult(np)) {
                if (jobStillLive(holder)) {
                    noteChosenFormat(videoId, np.formatClass)
                    stashAlternate(videoId, np)
                }
                return np
            }
            val innerErr = client.consumeStreamFailure(videoId)
            if (innerErr.contains("UNPLAYABLE")
                || np.error.contains("UNPLAYABLE")) {
                markUnplayable(videoId)
            }
            return AudioResult().apply {
                error = when {
                    innerErr.contains("UNPLAYABLE") ->
                        "UNPLAYABLE (InnerTube: $innerErr) + " +
                            "NewPipe: ${np.error}"
                    np.error.isNotEmpty() -> np.error
                    else -> "InnerTube + NewPipeExtractor failed"
                }
            }
        }
        // Urgent (tap/Next/retry): InnerTube + NewPipe race, pehla
        // playable jeet-ta hai, haarnewala cancel. Data bachat
        // grace (2026-12-25, extraction 9.22MB audit): InnerTube
        // haal me jeeta ho (10m ke andar, uske baad both-fail
        // nahi) to NewPipe leg 700ms ruk kar shuru hota hai —
        // InnerTube aksar usi me jeet jata hai aur NewPipe ka
        // poora watch-page download hota hi nahi. InnerTube
        // fail ho to NewPipe TURANT (grace intezaar nahi), 700ms
        // me jawab na aaye to NewPipe race me jud jata hai.
        // InnerTube bimaar/anjaan haal me grace NAHI — dono
        // saath, purani race bilkul waisi (pehla gaana, degraded
        // haal jahan NewPipe hi jeet raha tha). Risk sirf itna:
        // InnerTube dheema-fail ho to NewPipe 700ms late shuru;
        // deadline/never-stop chain waise hi peeche hai.
        val service = ExecutorCompletionService<AudioResult?>(raceExecutor)
        val legs = ArrayList<Future<AudioResult?>>(2)
        legs.add(service.submit(Callable<AudioResult?> {
            try { normalizeResultUrls(innerTubeAudio(videoId, prefer, true, started, holder)) }
            catch (_: Throwable) { null }
        }))
        val okAt = innerTubeOkAtMs
        val graceNewPipe = okAt > 0 && okAt > innerTubeBothFailedAtMs
            && System.currentTimeMillis() - okAt < 10 * 60_000L
        var newPipeStarted = false
        fun startNewPipe() {
            if (newPipeStarted) return
            newPipeStarted = true
            legs.add(service.submit(Callable<AudioResult?> {
                try {
                    normalizeResultUrls(NewPipeFallback.extract(
                        videoId, prefer, NEWPIPE_URGENT_DEADLINE_MS))
                } catch (_: Throwable) { null }
            }))
        }
        if (!graceNewPipe) startNewPipe()
        var lastError = ""
        var remainingLegs = 2
        var waitDeadline = System.currentTimeMillis() + RACE_WAIT_MS
        try {
            while (remainingLegs > 0) {
                var waitMs = waitDeadline - System.currentTimeMillis()
                if (waitMs <= 0) break
                if (!newPipeStarted) {
                    val untilGrace = 1400L // GPT audit: InnerTube 900-1400ms jeet par NewPipe page waste na ho; fail par turant start waisa hi
                        - (System.currentTimeMillis() - started)
                    if (untilGrace <= 0) {
                        startNewPipe()
                        continue
                    }
                    waitMs = minOf(waitMs, untilGrace)
                }
                val done = try {
                    service.poll(waitMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                if (done == null) {
                    // Grace jaag: NewPipe ab shuru, warna deadline.
                    if (!newPipeStarted) {
                        startNewPipe()
                        continue
                    }
                    break
                }
                remainingLegs--
                val result = try { done.get() } catch (_: Throwable) { null }
                // InnerTube leg (legs[0]) failed first: only the
                // bounded NewPipe leg remains, so shorten the total
                // race wait instead of holding the tap for 15s.
                // Grace haal me NewPipe yahi se turant shuru hota
                // hai — fail ka intezaar grace tak nahi rukta.
                if (done === legs[0] && !isPlayableResult(result)) {
                    startNewPipe()
                    val shortened = started +
                        RACE_WAIT_AFTER_INNERTUBE_FAIL_MS
                    if (shortened < waitDeadline) {
                        waitDeadline = shortened
                        DiagnosticsLog.log("ENGINE",
                            "race wait shortened after InnerTube fail \"" +
                            videoId + "\" — NewPipe-only budget to " +
                            RACE_WAIT_AFTER_INNERTUBE_FAIL_MS + "ms total")
                    }
                }
                if (isPlayableResult(result)) {
                    result!!.quality = qualityAtStart
                    // Winner-only side effects, and only while
                    // the job is still live (audit batch B).
                    if (jobStillLive(holder)) {
                        noteChosenFormat(videoId, result!!.formatClass)
                        stashAlternate(videoId, result)
                    }
                    DiagnosticsLog.log("ENGINE",
                        "race winner ${result!!.source} \"$videoId\" in " +
                        "${System.currentTimeMillis() - started}ms" +
                        if (!newPipeStarted)
                            " (grace: NewPipe download hi nahi hua)"
                        else "")
                    return result!!
                }
                if (result != null && result.error.isNotEmpty()) {
                    lastError = result.error
                }
            }
        } finally {
            // The losing leg must not keep doing extraction after a winner
            // (or the deadline) has decided this request.
            if (!legs[0].isDone) {
                legs[0].cancel(true)
                try { client.cancelPlayerRequests(videoId) } catch (_: Throwable) {}
            }
            if (legs.size > 1 && !legs[1].isDone) {
                legs[1].cancel(true)
                try { NewPipeFallback.cancel(videoId) } catch (_: Throwable) {}
            }
        }
        val innerErr = client.consumeStreamFailure(videoId)
        if (innerErr.contains("UNPLAYABLE")
            || lastError.contains("UNPLAYABLE")) {
            markUnplayable(videoId)
        }
        return AudioResult().apply {
            error = when {
                innerErr.contains("UNPLAYABLE") ->
                    "UNPLAYABLE (InnerTube: $innerErr) + " +
                    "NewPipe: $lastError"
                lastError.isNotEmpty() -> lastError
                else -> "InnerTube + NewPipeExtractor failed"
            }
        }
    }

    private fun finish(holder: InFlight, result: AudioResult) {
        // Success = UNPLAYABLE saboot purana tha; negative
        // cache aur bacha hua failure note dono saaf.
        if (result.url.isNotEmpty()) {
            unplayableUntil.remove(holder.videoId)
            try { client.consumeStreamFailure(holder.videoId) }
            catch (_: Throwable) {}
        }
        val waiters: List<AudioCallback>
        synchronized(holder) {
            if (holder.done) return
            holder.done = true
            holder.result = result
            waiters = ArrayList(holder.waiters)
            holder.waiters.clear()
        }
        inFlight.remove(holder.videoId, holder)
        mainHandler.post {
            for (w in waiters) try { w.onResult(result) } catch (_: Throwable) {}
        }
    }

    /** Service teardown: cancel all extraction jobs owned by the old service.
     *  The resolver singleton remains reusable after Android recreates service. */
    @JvmStatic
    fun cancelAllJobs() {
        cancelJobs(includeUrgent = true)
    }

    /** Compatibility helper for callers that only want to stop prefetch work. */
    @JvmStatic
    fun cancelBackgroundJobs() {
        cancelJobs(includeUrgent = false)
    }

    private fun cancelJobs(includeUrgent: Boolean) {
        for ((id, holder) in inFlight) {
            if (!includeUrgent && (holder.urgent || holder.protectedJob)) continue
            var future: Future<*>? = null
            var shouldCancel = false
            var waiters: List<AudioCallback> = emptyList()
            synchronized(holder) {
                if (!holder.done && (includeUrgent || !holder.urgent)) {
                    holder.done = true
                    holder.result = AudioResult().apply { error = "service destroyed" }
                    waiters = ArrayList(holder.waiters)
                    holder.waiters.clear()
                    future = holder.future
                    shouldCancel = true
                }
            }
            if (shouldCancel) {
                inFlight.remove(id, holder)
                try { future?.cancel(true) } catch (_: Throwable) {}
                try { client.cancelPlayerRequests(id) } catch (_: Throwable) {}
                try { NewPipeFallback.cancel(id) } catch (_: Throwable) {}
                val canceled = AudioResult().apply { error = "service destroyed" }
                mainHandler.post {
                    for (waiter in waiters) {
                        try { waiter.onResult(canceled) } catch (_: Throwable) {}
                    }
                }
            }
        }
    }

    /** Prune neighbour warming that fell out of the window
     *  (skip/landing reschedule). ON: extractAudioNeighbour.
     *  Clear: finish(), this prune, cancelAllJobs. Expiry: the
     *  service calls this on every schedule with the live
     *  depth-2 keep-set, so a neighbour job lives at most one
     *  window generation past its usefulness. */
    @JvmStatic
    fun cancelNeighbourExcept(keepVideoIds: Set<String>?) {
        for ((id, holder) in inFlight) {
            // Protected (Mix) waiter joined this neighbour holder:
            // pruning it killed the mix extraction it protected.
            // Plain (download/search/speculative) waiter likewise:
            // the window moving on does not supersede it.
            if (!holder.neighbourJob || holder.urgent || holder.protectedJob
                || holder.plainWaiter) continue
            if (keepVideoIds != null && keepVideoIds.contains(id)) continue
            var future: Future<*>? = null
            var shouldCancel = false
            var waiters: List<AudioCallback> = emptyList()
            synchronized(holder) {
                // Recheck under the lock: a plain/urgent/protected
                // waiter may have joined after the check above.
                if (!holder.done && !holder.urgent
                    && !holder.protectedJob && !holder.plainWaiter) {
                    holder.done = true
                    val canceled = AudioResult().apply {
                        error = "superseded by newer selection"
                    }
                    holder.result = canceled
                    waiters = ArrayList(holder.waiters)
                    holder.waiters.clear()
                    future = holder.future
                    shouldCancel = true
                }
            }
            if (shouldCancel) {
                inFlight.remove(id, holder)
                try { future?.cancel(true) } catch (_: Throwable) {}
                try { client.cancelPlayerRequests(id) } catch (_: Throwable) {}
                try { NewPipeFallback.cancel(id) } catch (_: Throwable) {}
                val canceled = AudioResult().apply {
                    error = "superseded by newer selection"
                }
                mainHandler.post {
                    for (waiter in waiters) {
                        try { waiter.onResult(canceled) } catch (_: Throwable) {}
                    }
                }
            }
        }
    }

    /** Latest user selection wins. Cancel stale prefetch AND stale urgent
     *  extraction jobs, then disconnect their active InnerTube sockets. This
     *  keeps a 5-skip burst from leaving old /player requests ahead of the
     *  final selected song. NewPipe interruption is best-effort; its worker
     *  runs on the independent race executor and cannot block the urgent lane. */
    private fun cancelStaleRequestsExcept(activeVideoId: String) {
        for ((id, holder) in inFlight) {
            // Pattern audit 2026-12-22: the neighbour exemption
            // must be pure-warming only. neighbourJob carries
            // onto urgent holders three ways — a neighbour waiter
            // joining an urgent holder, an urgent tap joining a
            // >=700ms neighbour extraction, and promotion copying
            // the flag — while cancelNeighbourExcept skips urgent
            // holders, so a tapped neighbour song was immune to
            // BOTH cancellers and a skip burst queued behind its
            // stale extraction on the 2-thread urgent lane. An
            // urgent+neighbour holder is a user selection like
            // any other: the newer tap supersedes it (waiters get
            // the same "superseded" result stale urgent jobs get,
            // which the neighbour callback already treats as a
            // cancellation, not a failure/backoff).
            if (id == activeVideoId || holder.protectedJob ||
                (holder.neighbourJob && !holder.urgent)) continue
            var shouldCancel = false
            var future: Future<*>? = null
            var waiters: List<AudioCallback> = emptyList()
            synchronized(holder) {
                if (!holder.done) {
                    holder.done = true
                    val canceled = AudioResult().apply { error = "superseded by newer selection" }
                    holder.result = canceled
                    waiters = ArrayList(holder.waiters)
                    holder.waiters.clear()
                    future = holder.future
                    shouldCancel = true
                }
            }
            if (shouldCancel) {
                inFlight.remove(id, holder)
                try { future?.cancel(true) } catch (_: Throwable) {}
                try { client.cancelPlayerRequests(id) } catch (_: Throwable) {}
                try { NewPipeFallback.cancel(id) } catch (_: Throwable) {}
                val canceled = AudioResult().apply { error = "superseded by newer selection" }
                mainHandler.post {
                    for (waiter in waiters) {
                        try { waiter.onResult(canceled) } catch (_: Throwable) {}
                    }
                }
                DiagnosticsLog.log("ENGINE",
                    "canceled stale extraction for $id (active=$activeVideoId, urgent=${holder.urgent})")
            }
        }
    }

    /** The one URL cache. 10-minute freshness (RiMusic-arch 2026-12-22: stale garam URL hi 403 ki jad tha; loader-time fresh mint sasta hai bytes pre-cache ke saath), expire= guard,
     *  mint UA and source carried with every entry. */
    object Cache {
        @JvmField val TTL_MS = 10 * 60 * 1000L
        @JvmField val OPUS_TTL_MS = TTL_MS
        // Aligned to the urgent caps below (20-audit native):
        // a neighbour counted "warmed" past the urgent age was
        // re-extracted on the Next tap anyway, so prefetch now
        // refreshes at exactly opus 2m / m4a 5m.
        // 90s (2026-12-24): refresh BEFORE the 2m urgent cap,
        // driven by the service 100s neighbour refresh timer.
        @JvmField val PREFETCH_OPUS_STALE_MS = 90 * 1000L
        @JvmField val PREFETCH_M4A_STALE_MS = 5 * 60 * 1000L
        // Audit batch B: urgent (tap/Next) must not gamble on an
        // aged link — these were TTL_MS (20m), so a 19-minute-old
        // opus URL was served urgent and 403'd into the retry
        // path. Opus links die fastest (stash window 3m), m4a
        // lasts longer (stash 6m); urgent caps sit just past
        // those. The aged entry stays in the cache as the
        // last-resort fallback (peek) when fresh extraction
        // fails — getForUrgent only refuses it as FIRST choice.
        @JvmField val URGENT_OPUS_MAX_AGE_MS = 2 * 60 * 1000L
        @JvmField val URGENT_M4A_MAX_AGE_MS = 5 * 60 * 1000L
        private const val MAX_ENTRIES = 50

        class Entry(
            @JvmField val url: String,
            @JvmField val bitrate: Long,
            @JvmField val mimeType: String,
            @JvmField val formatName: String,
            @JvmField val fetchedAtMs: Long,
            @JvmField val itag: Int = 0,
            @JvmField val durationSec: Long = 0,
            userAgent: String = "",
            source: String = "",
            quality: String = ""
        ) {
            @JvmField val quality: String = quality
            @JvmField val formatClass: String =
                formatClassOf(itag, mimeType, formatName)
                    .ifEmpty { formatClassOfUrl(url) }
            @JvmField val userAgent: String = userAgent
            @JvmField val source: String = source

            fun isExpired(nowMs: Long): Boolean {
                if (nowMs - fetchedAtMs > TTL_MS) return true
                val exp = queryParam(url, "expire")?.toLongOrNull() ?: return false
                return nowMs > exp * 1000L - 90_000L
            }
            fun ageMs(nowMs: Long): Long = maxOf(0L, nowMs - fetchedAtMs)
            fun isTooOldForUrgent(nowMs: Long): Boolean {
                if (isExpired(nowMs)) return true
                // Unknown class gets the SHORT (opus) cap: it may be
                // opus, and gambling an aged unknown link on a tap
                // is exactly the 403-into-retry path.
                val maxAge = if (formatClass == FORMAT_M4A)
                    URGENT_M4A_MAX_AGE_MS else URGENT_OPUS_MAX_AGE_MS
                return ageMs(nowMs) > maxAge
            }
            fun isStaleForPrefetch(nowMs: Long): Boolean {
                val staleMs = if (formatClass == FORMAT_M4A)
                    PREFETCH_M4A_STALE_MS else PREFETCH_OPUS_STALE_MS
                return ageMs(nowMs) > staleMs
            }
        }

        private val entries = object : LinkedHashMap<String, FluteStreamResolver.Cache.Entry>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FluteStreamResolver.Cache.Entry>) =
                size > MAX_ENTRIES
        }

        @JvmStatic @Synchronized
        fun get(videoId: String?): Entry? {
            if (videoId == null) return null
            val e = entries[videoId] ?: return null
            if (e.isExpired(System.currentTimeMillis())) {
                entries.remove(videoId)
                return null
            }
            // Quality badli: purani quality ka warmed link agle
            // gaane par nahi chalega — neighbour dobara extract
            // karega nayi quality par. Entry peek() ke liye rehti
            // hai (fresh fail ho to last-resort, never-stop).
            if (e.quality.isNotEmpty()
                && e.quality != FluteAudioQuality.get(null)) return null
            return e
        }

        /** Urgent first choice: fresh-enough entry or null.
         *  An aged-but-unexpired entry is KEPT (not removed) so
         *  the caller's peek() last-resort fallback still works
         *  when fresh extraction fails. */
        @JvmStatic @Synchronized
        fun getForUrgent(videoId: String?): Entry? {
            if (videoId == null) return null
            val e = entries[videoId] ?: return null
            val nowMs = System.currentTimeMillis()
            if (e.isExpired(nowMs)) {
                entries.remove(videoId)
                return null
            }
            if (e.isTooOldForUrgent(nowMs)) return null
            if (e.quality.isNotEmpty()
                && e.quality != FluteAudioQuality.get(null)) return null
            return e
        }

        @JvmStatic @Synchronized
        fun peek(videoId: String?): Entry? =
            if (videoId == null) null else entries[videoId]

        @JvmStatic @Synchronized
        fun putResult(videoId: String?, result: AudioResult?) {
            if (videoId == null || result == null) return
            putAt(videoId, result.url, result.bitrate, result.mimeType,
                result.formatName,
                if (result.mintedAtMs > 0) result.mintedAtMs
                else System.currentTimeMillis(),
                result.itag, result.durationSec, result.userAgent, result.source,
                result.quality)
        }

        @JvmStatic @Synchronized
        fun putAt(videoId: String?, url: String?, bitrate: Long,
                  mimeType: String?, formatName: String?, fetchedAtMs: Long,
                  itag: Int, durationSec: Long) =
            putAt(videoId, url, bitrate, mimeType, formatName, fetchedAtMs,
                itag, durationSec, "", "")

        @JvmStatic @Synchronized
        fun putAt(videoId: String?, url: String?, bitrate: Long,
                  mimeType: String?, formatName: String?, fetchedAtMs: Long,
                  itag: Int, durationSec: Long, userAgent: String?) =
            putAt(videoId, url, bitrate, mimeType, formatName, fetchedAtMs,
                itag, durationSec, userAgent, "")

        @JvmStatic @Synchronized
        fun putAt(videoId: String?, url: String?, bitrate: Long,
                  mimeType: String?, formatName: String?, fetchedAtMs: Long,
                  itag: Int, durationSec: Long, userAgent: String?,
                  source: String?, quality: String = "") {
            if (videoId.isNullOrEmpty() || url.isNullOrEmpty()) return
            val url = withRangeParam(url)
            val existing = entries[videoId]
            if (existing != null && existing.fetchedAtMs > fetchedAtMs) return
            // Audit batch B: re-putting the SAME signed URL (the
            // ACTION_PLAY seed path stamped it "now") must not
            // reset its age clock — same URL = same mint, however
            // old. A genuinely fresh extraction mints a new URL
            // and keeps its own fetchedAtMs.
            val effectiveFetchedAtMs =
                if (existing != null && existing.url == url)
                    minOf(existing.fetchedAtMs, fetchedAtMs)
                else fetchedAtMs
            entries[videoId] = Entry(url, bitrate, mimeType ?: "",
                formatName ?: "", effectiveFetchedAtMs, itag, durationSec,
                userAgent ?: "", source ?: "",
                quality ?: "")
        }

        @JvmStatic @Synchronized
        fun put(videoId: String?, url: String?, bitrate: Long,
                mimeType: String?, formatName: String?) =
            putAt(videoId, url, bitrate, mimeType, formatName,
                System.currentTimeMillis(), 0, 0)

        @JvmStatic @Synchronized
        fun invalidate(videoId: String?) {
            if (videoId != null) entries.remove(videoId)
        }

        /** Value-conditional invalidate (hunt 2026-12-23): a dead
         *  link reported late (precache/preload 403) must not evict
         *  a FRESHER URL cached after it was minted. True only
         *  when the cached entry was exactly this URL (range=
         *  normalised both sides) and was removed. */
        @JvmStatic @Synchronized
        fun invalidateIfUrl(videoId: String?, url: String?): Boolean {
            if (videoId == null || url.isNullOrEmpty()) return false
            val e = entries[videoId] ?: return false
            if (e.url != withRangeParam(url)) return false
            entries.remove(videoId)
            return true
        }

        @JvmStatic @Synchronized
        fun clear() { entries.clear() }

        /** Periodic cache saafai (2026-12-24 link native):
         *  expired entries sirf get() par hat-te the, peek()
         *  expired bhi deta tha aur map process bhar purane
         *  link rakhta tha. Service ki 100s neighbour refresh
         *  chain ise bulati hai (naya timer nahi). Sirf expired
         *  hat-ta hai — fresh/aged-but-unexpired entry last-
         *  resort fallback ke liye rehta hai, downloaded bytes
         *  (SimpleCache) bilkul nahi chhede jate. */
        @JvmStatic @Synchronized
        fun pruneExpired(): Int {
            val now = System.currentTimeMillis()
            val before = entries.size
            entries.entries.removeIf { it.value.isExpired(now) }
            return before - entries.size
        }
    }

    /** Ek saath saari link-cache saafai: URL cache expired,
     *  alternate stash purana (6m se purana kabhi use nahi
     *  hota), dead-format marks expired. Reader koi nahi —
     *  sirf safai hai, playback state nahi badalta. ON: service
     *  neighbour refresh chain (100s, sirf bajte gaane par).
     *  Clear/expiry: har map apni expiry se. */
    @JvmStatic
    fun pruneLinkCaches() {
        try {
            val now = System.currentTimeMillis()
            val urls = Cache.pruneExpired()
            val stashBefore = alternateStash.size
            alternateStash.entries.removeIf {
                now - it.value.mintedAtMs > 6 * 60 * 1000L
            }
            val failedBefore = failedUntil.size
            failedUntil.entries.removeIf { it.value <= now }
            unplayableUntil.entries.removeIf { it.value <= now }
            unplayableLogAt.entries.removeIf {
                !unplayableUntil.containsKey(it.key)
            }
            val removed = urls + (stashBefore - alternateStash.size) +
                (failedBefore - failedUntil.size)
            if (removed > 0) {
                DiagnosticsLog.log("ENGINE",
                    "link cache saafai: $removed purani entries hati " +
                    "(url=$urls stash=${stashBefore - alternateStash.size} " +
                    "deadmark=${failedBefore - failedUntil.size})")
            }
        } catch (_: Throwable) {}
    }
}
