package com.flute.music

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
    private const val FAILED_FORMAT_MS = 30 * 60 * 1000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = InnerTubeClient()
    @Volatile private var initialized = false

    // One urgent lane (tap/Next/retry) and one background lane
    // (neighbour/download/prefetch). An urgent request cancels
    // queued background work for other songs: latest track wins,
    // skipped songs do not extract behind the tapped one.
    private val urgentExecutor = Executors.newFixedThreadPool(2) as ThreadPoolExecutor
    private val backgroundExecutor = Executors.newFixedThreadPool(2) as ThreadPoolExecutor
    // Urgent race lanes: InnerTube aur NewPipe saath daudte hain,
    // pehla success jeet-ta hai. Haarnewala HTTP apne aap khatam
    // hota hai, uska result phenk diya jata hai (stash/format
    // sirf winner ka lagta hai).
    private val raceExecutor = Executors.newCachedThreadPool()
    @Volatile private var innerTubeBothFailedAtMs = 0L
    @Volatile private var innerTubeOkAtMs = 0L

    private class InFlight(val videoId: String, val urgent: Boolean) {
        val waiters = ArrayList<AudioCallback>()
        @Volatile var future: Future<*>? = null
        @Volatile var done = false
        @Volatile var result: AudioResult? = null
    }

    private val inFlight = ConcurrentHashMap<String, InFlight>()
    private val failedUntil = ConcurrentHashMap<String, Long>()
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
        val cls = if (failedClass.isNullOrEmpty()) lastChosen[videoId] ?: return ""
                  else failedClass
        if (cls != FORMAT_OPUS && cls != FORMAT_M4A) return ""
        failedUntil[failedKey(videoId, cls)] =
            System.currentTimeMillis() + FAILED_FORMAT_MS
        Cache.invalidate(videoId)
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

    @JvmStatic
    fun noteChosenFormat(videoId: String?, formatClass: String?) {
        if (videoId.isNullOrEmpty() || formatClass.isNullOrEmpty()) return
        if (lastChosen.size > 256) lastChosen.clear()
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
            }
        } catch (_: Throwable) {}
    }

    /** One-shot: stashed alternate when fresh (opus 3m, m4a 6m),
     *  of a different class than the failed one, and not marked
     *  dead for this video; null otherwise (caller re-extracts,
     *  and markStreamFailed already steered that extraction to
     *  the other format). Per-video only — no global poisoning. */
    @JvmStatic
    fun takeFreshAlternate(videoId: String?, failedClass: String?): AudioResult? {
        try {
            if (videoId.isNullOrEmpty()) return null
            val s = alternateStash.remove(videoId) ?: return null
            if (s.url.isEmpty()) return null
            val maxAgeMs = if (s.formatClass == FORMAT_M4A) 6 * 60 * 1000L
                           else 3 * 60 * 1000L
            if (System.currentTimeMillis() - s.mintedAtMs > maxAgeMs) return null
            if (!failedClass.isNullOrEmpty() && failedClass == s.formatClass) return null
            if (isFormatDeadForVideo(videoId, s.formatClass)) return null
            return s
        } catch (_: Throwable) {
            return null
        }
    }

    @JvmStatic
    fun extractAudio(videoId: String?, cb: AudioCallback?) =
        extractAudio(videoId, cb, true)

    @JvmStatic
    fun extractAudio(videoId: String?, cb: AudioCallback?, urgent: Boolean) {
        if (cb == null) return
        if (videoId.isNullOrEmpty()) {
            val failed = AudioResult().apply { error = "no video id" }
            mainHandler.post { try { cb.onResult(failed) } catch (_: Throwable) {} }
            return
        }
        init()
        if (urgent) cancelQueuedBackgroundExcept(videoId)

        val mine = InFlight(videoId, urgent)
        synchronized(mine) { mine.waiters.add(cb) }
        val existing = inFlight.putIfAbsent(videoId, mine)
        if (existing != null) {
            val doneResult: AudioResult?
            synchronized(existing) {
                doneResult = if (existing.done) existing.result else null
                if (!existing.done) existing.waiters.add(cb)
            }
            if (doneResult != null) {
                mainHandler.post { try { cb.onResult(doneResult) } catch (_: Throwable) {} }
            }
            return
        }

        val task = Runnable {
            val started = System.currentTimeMillis()
            val out = try {
                resolve(videoId, urgent, started)
            } catch (t: Throwable) {
                AudioResult().apply { error = t.message ?: "resolve failed" }
            }
            finish(mine, out)
        }
        mine.future = (if (urgent) urgentExecutor else backgroundExecutor).submit(task)
    }

    private fun innerTubeDeadlineMs(): Long {
        val failedAt = innerTubeBothFailedAtMs
        val okAt = innerTubeOkAtMs
        val degraded = failedAt > 0 && failedAt > okAt &&
            System.currentTimeMillis() - failedAt < DEGRADED_WINDOW_MS
        return if (degraded) DEGRADED_DEADLINE_MS else DEADLINE_MS
    }

    /** InnerTube leg. Success par AudioResult, fail par null
     *  (health stamp lag jata hai taaki agli baar probe budget
     *  chhota ho). Stash/noteChosen yahan NAHI — sirf winner ka. */
    private fun innerTubeAudio(videoId: String, prefer: String,
                               urgent: Boolean, started: Long): AudioResult? {
        val fast = client.getStreamFastSync(videoId, prefer, innerTubeDeadlineMs())
        if (fast == null || fast.url.isNullOrEmpty()) {
            innerTubeBothFailedAtMs = System.currentTimeMillis()
            return null
        }
        innerTubeOkAtMs = System.currentTimeMillis()
        val out = AudioResult()
        out.url = fast.url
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
            " itag=${out.itag} via ${fast.clientUsed} in " +
            "${System.currentTimeMillis() - started}ms")
        return out
    }

    private fun resolve(videoId: String, urgent: Boolean, started: Long): AudioResult {
        val opusFailed = isFormatDeadForVideo(videoId, FORMAT_OPUS)
        val m4aFailed = isFormatDeadForVideo(videoId, FORMAT_M4A)
        val prefer = when {
            opusFailed && !m4aFailed -> FORMAT_M4A
            m4aFailed && !opusFailed -> FORMAT_OPUS
            !urgent -> FORMAT_M4A
            else -> ""
        }
        if (!urgent) {
            // Background/prefetch: sequential hi rakho — gaana baj
            // raha hota hai, samay hai, double extraction ka data
            // kharch mat karo. Degraded probe budget yahan bhi
            // lagta hai, isliye prefetch bhi jaldi NewPipe par
            // pahunchta hai jab InnerTube bimaar ho.
            val fast = innerTubeAudio(videoId, prefer, false, started)
            if (fast != null) {
                noteChosenFormat(videoId, fast.formatClass)
                stashAlternate(videoId, fast)
                return fast
            }
            val np = NewPipeFallback.extract(videoId, prefer)
            if (np.url.isNotEmpty()) {
                noteChosenFormat(videoId, np.formatClass)
                stashAlternate(videoId, np)
                return np
            }
            return AudioResult().apply {
                error = np.error.ifEmpty { "InnerTube + NewPipeExtractor failed" }
            }
        }
        // Urgent (tap/Next/retry) RACE (2026-12-21): pehle
        // InnerTube ke poore fail hone ka intezaar hota tha
        // (deadline 4s tak), tab NewPipe shuru hota tha — yahi
        // der thi. Ab dono saath daudte hain, pehla success
        // jeet-ta hai. Lifecycle: winner milte hi wait khatam;
        // loser ka HTTP apne aap khatam hota hai aur result
        // phenk diya jata hai (stash/format sirf winner ka);
        // dono fail to NewPipe ka asli error surface hota hai;
        // RACE_WAIT_MS ke baad wait chhod kar error (iframe).
        val service = ExecutorCompletionService<AudioResult?>(raceExecutor)
        service.submit(Callable<AudioResult?> {
            try { innerTubeAudio(videoId, prefer, true, started) }
            catch (_: Throwable) { null }
        })
        service.submit(Callable<AudioResult?> {
            try { NewPipeFallback.extract(videoId, prefer) }
            catch (_: Throwable) { null }
        })
        var lastError = ""
        var remainingLegs = 2
        val waitDeadline = System.currentTimeMillis() + RACE_WAIT_MS
        while (remainingLegs > 0) {
            val waitMs = waitDeadline - System.currentTimeMillis()
            if (waitMs <= 0) break
            val done = try {
                service.poll(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } ?: break
            remainingLegs--
            val result = try { done.get() } catch (_: Throwable) { null }
            if (result != null && result.url.isNotEmpty()) {
                noteChosenFormat(videoId, result.formatClass)
                stashAlternate(videoId, result)
                DiagnosticsLog.log("ENGINE",
                    "race winner ${result.source} \"$videoId\" in " +
                    "${System.currentTimeMillis() - started}ms")
                return result
            }
            if (result != null && result.error.isNotEmpty()) {
                lastError = result.error
            }
        }
        return AudioResult().apply {
            error = lastError.ifEmpty { "InnerTube + NewPipeExtractor failed" }
        }
    }

    private fun finish(holder: InFlight, result: AudioResult) {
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

    /** Latest-track-wins for queued work. Running HTTP calls are
     *  short direct /player requests and finish on their own lane;
     *  queued skipped songs are cancelled before they start. */
    private fun cancelQueuedBackgroundExcept(activeVideoId: String) {
        for ((id, holder) in inFlight) {
            if (id == activeVideoId || holder.urgent || holder.done) continue
            val f = holder.future ?: continue
            if (f.cancel(false)) {
                DiagnosticsLog.log("ENGINE",
                    "canceled stale extraction for $id (active=$activeVideoId)")
                finish(holder, AudioResult().apply { error = "stale skip" })
            }
        }
    }

    /** The one URL cache. 20-minute freshness, expire= guard,
     *  mint UA and source carried with every entry. */
    object Cache {
        @JvmField val TTL_MS = 20 * 60 * 1000L
        @JvmField val OPUS_TTL_MS = TTL_MS
        @JvmField val PREFETCH_OPUS_STALE_MS = 10 * 60 * 1000L
        @JvmField val PREFETCH_M4A_STALE_MS = 10 * 60 * 1000L
        @JvmField val URGENT_OPUS_MAX_AGE_MS = TTL_MS
        @JvmField val URGENT_M4A_MAX_AGE_MS = TTL_MS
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
            source: String = ""
        ) {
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
            fun isTooOldForUrgent(nowMs: Long): Boolean = isExpired(nowMs)
            fun isStaleForPrefetch(nowMs: Long): Boolean =
                ageMs(nowMs) > PREFETCH_M4A_STALE_MS
        }

        private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>) =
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
            return e
        }

        @JvmStatic fun getForUrgent(videoId: String?): Entry? = get(videoId)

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
                result.itag, result.durationSec, result.userAgent, result.source)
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
                  source: String?) {
            if (videoId.isNullOrEmpty() || url.isNullOrEmpty()) return
            val existing = entries[videoId]
            if (existing != null && existing.fetchedAtMs > fetchedAtMs) return
            entries[videoId] = Entry(url, bitrate, mimeType ?: "",
                formatName ?: "", fetchedAtMs, itag, durationSec,
                userAgent ?: "", source ?: "")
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

        @JvmStatic @Synchronized
        fun clear() { entries.clear() }
    }
}
