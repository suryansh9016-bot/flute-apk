package com.flute.music;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.AudioTrackType;
import org.schabi.newpipe.extractor.stream.StreamInfo;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * v1.6: ad-free native audio via NewPipeExtractor.
 *
 * Why: the YouTube IFrame player (YT.Player) serves 3–4s pre-roll ads
 * on monetized tracks and auto-pauses embeds smaller than 200×200 —
 * both bugs the user hit on v1.5. NewPipeExtractor pulls the raw
 * audio-only stream URL (opus/m4a) straight out of YouTube's player
 * response (it handles signature decryption + client tokens), and that
 * URL goes directly to ExoPlayer — no iframe, no ads, no auto-pause,
 * and background playback is free because ExoPlayer is already the
 * native engine in FlutePlaybackService.
 *
 * Everything runs off the main thread: StreamInfo.getInfo() is a
 * blocking network call (a few seconds). Results come back on the main
 * thread through the callback. A failed extraction is reported, never
 * thrown — the web side falls back to the YT.Player path.
 */
public class NewPipeAudio {

    private static final String TAG = "FluteNewPipe";

    /** Same Chrome-mobile UA the InnerTube client uses for its fetches. */
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";

    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int READ_TIMEOUT_MS = 8000;

    private static volatile boolean initialized = false;
    // 2026-12-16 load-speed fix: was an unbounded cached pool with NO
    // in-flight dedupe — window refill + web neighbour hints + prewarm
    // + the actual play could all extract the SAME videoId in parallel
    // (and 3 neighbours at once), competing for bandwidth/CPU while the
    // tapped song waited. Now: 3 threads, urgent (play/advance/retry)
    // jumps ahead of background (neighbour/prewarm), and concurrent
    // requests for one videoId share ONE extraction.
    private static final AtomicLong SEQ = new AtomicLong();
    private static class Task implements Runnable, Comparable<Task> {
        volatile int priority; // 0 urgent, 1 background (promotable, see below)
        final long seq = SEQ.incrementAndGet();
        final Runnable body;
        Task(int priority, Runnable body) { this.priority = priority; this.body = body; }
        public void run() { body.run(); }
        public int compareTo(Task o) {
            int p = Integer.compare(priority, o.priority);
            return p != 0 ? p : Long.compare(seq, o.seq);
        }
    }
    private static final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            3, 3, 30, TimeUnit.SECONDS, new PriorityBlockingQueue<Runnable>());
    /** Evening hunt 2026-12-18 (play latency): priority only orders
     *  the QUEUE — a tap could wait out 3 RUNNING background
     *  neighbour extractions (~1-2s) before its own even started.
     *  Urgent work gets its own 2 threads so a fresh tap never
     *  queues behind pre-resolves. */
    private static final ThreadPoolExecutor urgentExecutor = new ThreadPoolExecutor(
            2, 2, 30, TimeUnit.SECONDS, new PriorityBlockingQueue<Runnable>());
    /** One in-flight extraction + its waiters. All fields guarded by
     *  synchronized(holder). The holder (not a bare waiter list) is
     *  what closes the join-after-completion race: the old code
     *  removed the list from IN_FLIGHT, copied it, then notified —
     *  a joiner on the JS-bridge thread that had already fetched
     *  the list reference but added itself after the copy was
     *  orphaned and its callback NEVER fired (stuck loading, no
     *  error). Now completion marks done+result under the lock
     *  before removal, so a late joiner either lands in the copy
     *  or sees done and is handed the result directly. */
    private static class InFlight {
        final List<AudioCallback> waiters = new ArrayList<>();
        Task task;
        boolean queued;
        boolean started;
        /** Audit Part B: an urgent joiner upgrades a queued
         *  background extraction — format preference is decided
         *  at run time from this, not the creator's captured
         *  urgent flag (a tap joining a neighbour pre-resolve
         *  otherwise got background global-dead avoidance and
         *  no both-dead alternation). */
        volatile boolean urgentRequested;
        boolean done;
        AudioResult result;
        Runnable watchdog;
    }
    /** Overall extraction deadline. The downloader timeouts are
     *  per-request (6s connect / 8s read) and StreamInfo.getInfo
     *  makes several requests, so a pathological extraction could
     *  hang every waiter (advance spinner, neighbour refill, web
     *  play) for minutes with no error and no fallback. The
     *  watchdog finishes the holder with an error at 25s — the
     *  zombie thread's late result is discarded by
     *  finishExtraction's idempotence, and a still-queued task
     *  that only starts after the watchdog skips its work. */
    private static final long EXTRACTION_WATCHDOG_MS = 25000;
    private static final ConcurrentHashMap<String, InFlight> IN_FLIGHT =
            new ConcurrentHashMap<>();
    // ---- Format health (2026-12-16 load-path fix) ----
    // Log pattern (20:28 Company, 20:31 Me and the Devil): CACHED
    // opus stream URLs 2004 repeatedly, fresh m4a plays; fresh opus
    // also plays (Past Lives, headphone Next) — opus is not dead,
    // aged/pre-resolved opus URLs are. The old ALTERNATE_NEXT flag
    // was consumed by ONE extraction, so seek-back to the same song
    // re-picked the dead opus shape and 2004'd again with no retry
    // left. Now health is remembered, not consumed:
    //  - per video: a format that 2004'd stays avoided for 30 min
    //    (seek-back/replay extracts the alternate every time);
    //  - global: any 2004 makes new extractions avoid that format
    //    for 10 min (vice versa for m4a), and the caller purges
    //    every cached URL of that format (StreamUrlCache);
    //  - background (neighbour/pre-resolve/download) extractions
    //    prefer m4a by default: those URLs sit in the cache/window
    //    and are played later — exactly the cache-hit-prone shape
    //    that keeps 2004ing as opus. A fresh urgent tap still gets
    //    opus first when nothing failed recently.
    // If BOTH formats are dead for a video, ranking falls back to
    // the default (fresh URL either way) — that is also the last
    // native retry before the YT fallback.
    public static final String FORMAT_OPUS = "opus";
    public static final String FORMAT_M4A = "m4a";
    private static final long VIDEO_FORMAT_DEAD_MS = 30 * 60 * 1000;
    private static final long GLOBAL_FORMAT_DEAD_MS = 10 * 60 * 1000;
    private static final ConcurrentHashMap<String, Long> VIDEO_OPUS_DEAD_UNTIL =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> VIDEO_M4A_DEAD_UNTIL =
            new ConcurrentHashMap<>();
    private static volatile long sGlobalOpusDeadUntilMs = 0;
    private static volatile long sGlobalM4aDeadUntilMs = 0;
    /** Last format class actually chosen per videoId, so a caller
     *  that only knows "this stream failed" can mark the right
     *  format dead. Session-only, capped by clear-on-overflow. */
    private static final ConcurrentHashMap<String, String> LAST_CHOSEN_FORMAT =
            new ConcurrentHashMap<>();

    /** Coarse format class for health/ranking: opus (251/250/249,
     *  webm/opus mime), m4a (140/139, mp4 mime), "" for anything
     *  else (vorbis etc. — never preferred, never marked dead). */
    public static String formatClassOf(int itag, String mime, String formatName) {
        if (itag == 251 || itag == 250 || itag == 249) return FORMAT_OPUS;
        if (itag == 140 || itag == 139) return FORMAT_M4A;
        String m = mime == null ? "" : mime.toLowerCase(java.util.Locale.ROOT);
        if (m.contains("opus") || m.contains("webm")) return FORMAT_OPUS;
        if (m.contains("mp4") || m.contains("m4a")) return FORMAT_M4A;
        String f = formatName == null ? "" : formatName.toLowerCase(java.util.Locale.ROOT);
        if (f.contains("webm") || f.contains("opus")) return FORMAT_OPUS;
        if (f.contains("m4a") || f.contains("mp4")) return FORMAT_M4A;
        return "";
    }

    /** Format class of a googlevideo URL (itag= / mime= params).
     *  "" when neither is recognisable (download-cache URLs keep
     *  their original params, so this still works for them). */
    public static String formatClassOfUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        int i = url.indexOf("&itag=");
        if (i < 0) i = url.indexOf("?itag=");
        if (i >= 0) {
            i += 1;
            int j = i + 5, k = j;
            while (k < url.length() && Character.isDigit(url.charAt(k))) k++;
            if (k > j) {
                try {
                    String cls = formatClassOf(
                            Integer.parseInt(url.substring(j, k)), "", "");
                    if (!cls.isEmpty()) return cls;
                } catch (Throwable ignored) {}
            }
        }
        // Extraction audit 2026-12-19: parse the mime= PARAMETER
        // only. The old whole-URL substring search could classify
        // by chance bytes inside the signature/n params ("mp4" /
        // "webm" appearing in an opaque token), marking/purging
        // the wrong format class. googlevideo carries
        // mime=audio%2Fwebm;+codecs%3D%22opus%22 or
        // mime=audio%2Fmp4;+codecs%3D%22mp4a.40.2%22.
        int m = url.indexOf("&mime=");
        if (m < 0) m = url.indexOf("?mime=");
        if (m >= 0) {
            int start = m + 6;
            int end = url.indexOf('&', start);
            String mime = (end < 0 ? url.substring(start)
                    : url.substring(start, end))
                    .toLowerCase(java.util.Locale.ROOT);
            if (mime.contains("opus") || mime.contains("webm")) {
                return FORMAT_OPUS;
            }
            if (mime.contains("mp4") || mime.contains("m4a")) {
                return FORMAT_M4A;
            }
        }
        return "";
    }

    /** When the live per-video dead mark for this class was set
     *  (0 = no live mark). Derived from the expiry so there is no
     *  second timestamp to keep in sync: ON in markStreamFailed,
     *  OFF on markStreamSucceeded / 30m expiry. StreamUrlCache
     *  uses it to tell a URL minted BEFORE the failure (pre-mark
     *  shape, suspect) from a both-dead fresh mint made after it
     *  (deliberately playable). */
    public static long videoFormatDeadMarkAtMs(String videoId,
                                               String formatClass) {
        if (videoId == null || formatClass == null) return 0;
        Long until = FORMAT_OPUS.equals(formatClass)
                ? VIDEO_OPUS_DEAD_UNTIL.get(videoId)
                : FORMAT_M4A.equals(formatClass)
                        ? VIDEO_M4A_DEAD_UNTIL.get(videoId) : null;
        if (until == null || System.currentTimeMillis() >= until) return 0;
        return until - VIDEO_FORMAT_DEAD_MS;
    }

    /** Same, for the global (10m) mark of a class. */
    public static long globalFormatDeadMarkAtMs(String formatClass) {
        long until = FORMAT_OPUS.equals(formatClass)
                ? sGlobalOpusDeadUntilMs
                : FORMAT_M4A.equals(formatClass)
                        ? sGlobalM4aDeadUntilMs : 0;
        if (until == 0 || System.currentTimeMillis() >= until) return 0;
        return until - GLOBAL_FORMAT_DEAD_MS;
    }

    private static boolean deadUntil(Long untilMs, long nowMs) {
        return untilMs != null && nowMs < untilMs;
    }

    /** True when this format must not be handed out for this video
     *  right now (per-video memory OR the global recent-failure
     *  window). Aged/no-age-known serving paths use this so a
     *  dead-format URL is never served from cache/window.
     *  Abyss Watchers 2026-12-18 21:32: the global window is
     *  evidence about AGED urls of that format (other songs'
     *  403s), not proof a URL minted seconds ago is dead — both
     *  formats globally dead made every neighbour refill back
     *  off and left prev/next/next2 empty. Fresh-URL paths use
     *  the two narrower tests below instead: per-video death
     *  always blocks, global-only death blocks only aged urls. */
    public static boolean isFormatDead(String videoId, String formatClass) {
        return isFormatDeadForVideo(videoId, formatClass)
                || isFormatDeadGlobally(formatClass);
    }

    /** This song's own format failed recently (30m) — even a
     *  fresh URL of it is suspect for this video. */
    public static boolean isFormatDeadForVideo(String videoId,
                                               String formatClass) {
        if (videoId == null || formatClass == null
                || formatClass.isEmpty()) return false;
        long now = System.currentTimeMillis();
        if (FORMAT_OPUS.equals(formatClass)) {
            return deadUntil(VIDEO_OPUS_DEAD_UNTIL.get(videoId), now);
        }
        if (FORMAT_M4A.equals(formatClass)) {
            return deadUntil(VIDEO_M4A_DEAD_UNTIL.get(videoId), now);
        }
        return false;
    }

    /** Some song's format failed recently (10m) — aged urls of
     *  that format are suspect everywhere; a fresh mint is not
     *  condemned by this alone. */
    public static boolean isFormatDeadGlobally(String formatClass) {
        if (formatClass == null || formatClass.isEmpty()) return false;
        long now = System.currentTimeMillis();
        if (FORMAT_OPUS.equals(formatClass)) {
            return now < sGlobalOpusDeadUntilMs;
        }
        if (FORMAT_M4A.equals(formatClass)) {
            return now < sGlobalM4aDeadUntilMs;
        }
        return false;
    }

    /**
     * Remember a failed format. failedClass "" = infer from the
     * last format chosen for this video (default opus, the old
     * ranking's first pick). globalScope=true is the real-2004
     * path (avoid the format everywhere for 10 min; caller purges
     * cached URLs of it); false is the extraction-retry path
     * (per-video flip only — an extraction failure is not proof
     * the format is dead globally). Returns the class marked, ""
     * when nothing was marked. NOT consumed on use any more.
     */
    public static String markStreamFailed(String videoId, String failedClass,
                                          boolean globalScope) {
        if (videoId == null || videoId.isEmpty()) return "";
        String cls = failedClass == null ? "" : failedClass;
        boolean inferred = false;
        if (cls.isEmpty()) {
            cls = LAST_CHOSEN_FORMAT.get(videoId);
            // Night hunt 2026-12-18: unknown class defaulted to opus,
            // so an m4a failure with no record poisoned opus for this
            // video and the next extraction re-picked the same dead
            // m4a. Unknown stays unknown — no mark.
            if (cls == null) return "";
            inferred = true;
        }
        if (!FORMAT_OPUS.equals(cls) && !FORMAT_M4A.equals(cls)) return "";
        // Extraction audit 2026-12-19: an INFERRED class (last
        // extraction choice — possibly a background prefetch that
        // never played, while the item that actually failed was an
        // InnerTube/download/unknown-class URL) is evidence for
        // this video only. It must never set the GLOBAL mark:
        // that punished every other song's format for 10m on a
        // guess. Lifecycle: ON per-video 30m here; global ON only
        // on an explicit failed class; both OFF on that class
        // reaching READY (markStreamSucceeded) or expiry.
        if (inferred && globalScope) {
            globalScope = false;
            DiagnosticsLog.log("ENGINE", "format health: inferred "
                    + cls + " for \"" + videoId
                    + "\" marked per-video only (no global mark on a guess)");
        }
        long now = System.currentTimeMillis();
        if (VIDEO_OPUS_DEAD_UNTIL.size() > 256
                || VIDEO_M4A_DEAD_UNTIL.size() > 256) {
            // Session bookkeeping must not grow unboundedly: drop
            // expired first, then earliest-expiring live marks
            // down to 192 (the old prune removed only expired, so
            // >256 distinct failures inside 30m grew the maps —
            // and every later mark rescanned them — forever).
            trimDeadMap(VIDEO_OPUS_DEAD_UNTIL, now);
            trimDeadMap(VIDEO_M4A_DEAD_UNTIL, now);
        }
        if (FORMAT_OPUS.equals(cls)) {
            VIDEO_OPUS_DEAD_UNTIL.put(videoId, now + VIDEO_FORMAT_DEAD_MS);
            if (globalScope) sGlobalOpusDeadUntilMs = now + GLOBAL_FORMAT_DEAD_MS;
        } else {
            VIDEO_M4A_DEAD_UNTIL.put(videoId, now + VIDEO_FORMAT_DEAD_MS);
            if (globalScope) sGlobalM4aDeadUntilMs = now + GLOBAL_FORMAT_DEAD_MS;
        }
        DiagnosticsLog.log("ENGINE", "format health: " + cls + " dead for \""
                + videoId + "\" 30m"
                + (globalScope ? ", avoided globally 10m" : " (per-video only)"));
        return cls;
    }

    public static void markStreamFailed(String videoId) {
        markStreamFailed(videoId, "", false);
    }

    private static void trimDeadMap(
            ConcurrentHashMap<String, Long> map, long nowMs) {
        map.entrySet().removeIf(e -> nowMs >= e.getValue());
        while (map.size() > 192) {
            String earliestKey = null;
            long earliestUntil = Long.MAX_VALUE;
            for (Map.Entry<String, Long> e : map.entrySet()) {
                if (e.getValue() < earliestUntil) {
                    earliestUntil = e.getValue();
                    earliestKey = e.getKey();
                }
            }
            if (earliestKey == null) break;
            map.remove(earliestKey);
        }
    }

    /** Stale-flag fix 2026-12-18 22:02 log: opus played fine
     *  (Holding On, NewPipe OK opus) yet both formats stayed
     *  marked dead, so every window refill backed off and
     *  nothing pre-buffered. A format that just reached
     *  READY/PLAYING has proved itself alive: clear its
     *  per-video AND global dead marks immediately. Only the
     *  played class clears — the other class keeps its mark. */
    public static void markStreamSucceeded(String videoId,
                                           String formatClass) {
        if (formatClass == null || formatClass.isEmpty()) return;
        long now = System.currentTimeMillis();
        boolean cleared = false;
        if (FORMAT_OPUS.equals(formatClass)) {
            if (videoId != null
                    && VIDEO_OPUS_DEAD_UNTIL.remove(videoId) != null) {
                cleared = true;
            }
            if (now < sGlobalOpusDeadUntilMs) {
                sGlobalOpusDeadUntilMs = 0;
                cleared = true;
            }
        } else if (FORMAT_M4A.equals(formatClass)) {
            if (videoId != null
                    && VIDEO_M4A_DEAD_UNTIL.remove(videoId) != null) {
                cleared = true;
            }
            if (now < sGlobalM4aDeadUntilMs) {
                sGlobalM4aDeadUntilMs = 0;
                cleared = true;
            }
        }
        if (cleared) {
            DiagnosticsLog.log("ENGINE", "format health: " + formatClass
                    + " played OK — dead flag cleared (video+global)");
        }
    }

    /** Audit Part B: record the format actually PLAYED after an
     *  instant-alternate swap — extraction had stamped the
     *  pre-swap class, so the next both-dead retry alternated
     *  away from the wrong class and re-picked the just-failed
     *  alternate. */
    /** Night hunt 2026-12-18: was clear()-all at >256, wiping live
     *  health memory for every video at once (which then fed the
     *  unknown-class default above). Drop an arbitrary subset down
     *  to ~192 instead. */
    private static void trimChosenFormatMap() {
        java.util.Iterator<String> it = LAST_CHOSEN_FORMAT.keySet().iterator();
        while (LAST_CHOSEN_FORMAT.size() > 192 && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    /** Evening hunt 2026-12-18 (Noormahal: tap 19:29:38, opus 403
     *  19:29:41, m4a only after a FULL re-extraction, PLAYING
     *  19:29:45): every extraction already computes the best
     *  other-format stream, but the first play discarded it, so a
     *  403 paid a second ~2s extraction for a URL already in hand.
     *  Stash the alternate per videoId at extraction time; the
     *  2004 handler swaps to it instantly (one-shot, freshness
     *  capped) and only re-extracts if it is absent/stale or also
     *  fails. */
    private static class StashedAlternate {
        String url; long bitrate; String mimeType; String formatName;
        String formatClass; int itag; long durationSec; long atMs;
        String userAgent; String source;
    }
    private static final ConcurrentHashMap<String, StashedAlternate>
            ALTERNATE_STASH = new ConcurrentHashMap<>();
    private static final long ALTERNATE_MAX_AGE_MS = 3 * 60 * 1000;
    /** Abyss Watchers 2026-12-18: an aged window item 403'd with
     *  no usable stash, so recovery paid extraction(s). Aged m4a
     *  urls routinely play minutes later (background neighbours
     *  are m4a-first for exactly that reason; cache TTL 8m), so
     *  an m4a alternate stays swappable longer; opus keeps 3m. */
    private static final long ALTERNATE_M4A_MAX_AGE_MS = 6 * 60 * 1000;

    private static void stashAlternate(String videoId, AudioResult out) {
        try {
            if (videoId == null || out == null
                    || out.url == null || out.url.isEmpty()
                    || out.alternateUrl == null || out.alternateUrl.isEmpty()
                    || out.alternateFormatClass == null
                    || out.alternateFormatClass.isEmpty()
                    || out.alternateFormatClass.equals(out.formatClass)) {
                return;
            }
            if (ALTERNATE_STASH.size() > 128) {
                long cutoff = System.currentTimeMillis()
                        - ALTERNATE_M4A_MAX_AGE_MS;
                ALTERNATE_STASH.entrySet().removeIf(e -> e.getValue().atMs < cutoff);
                // Extraction audit 2026-12-19: was clear()-all,
                // wiping the CURRENT song's fresh alternate too —
                // its next 403 paid the full re-extraction the
                // stash exists to avoid. Drop oldest down to 96.
                while (ALTERNATE_STASH.size() > 96) {
                    String oldestKey = null;
                    long oldestAt = Long.MAX_VALUE;
                    for (Map.Entry<String, StashedAlternate> e
                            : ALTERNATE_STASH.entrySet()) {
                        if (e.getValue().atMs < oldestAt) {
                            oldestAt = e.getValue().atMs;
                            oldestKey = e.getKey();
                        }
                    }
                    if (oldestKey == null) break;
                    ALTERNATE_STASH.remove(oldestKey);
                }
            }
            StashedAlternate s = new StashedAlternate();
            s.url = out.alternateUrl; s.bitrate = out.alternateBitrate;
            s.mimeType = out.alternateMimeType;
            s.formatName = out.alternateFormatName;
            s.formatClass = out.alternateFormatClass;
            s.itag = out.alternateItag; s.durationSec = out.durationSec;
            s.userAgent = out.userAgent; s.source = out.source;
            // Mint time, not stash time: the alternate URL was
            // minted by the same extraction as the primary, so its
            // age clock starts there (see AudioResult.mintedAtMs).
            s.atMs = out.mintedAtMs > 0 ? out.mintedAtMs
                    : System.currentTimeMillis();
            ALTERNATE_STASH.put(videoId, s);
        } catch (Throwable ignored) {}
    }

    /** One-shot: returns the stashed alternate as a playable result
     *  when it is fresh and of a different class than the one that
     *  just failed; null otherwise (caller re-extracts as before). */
    public static AudioResult takeFreshAlternate(String videoId,
                                                 String failedClass) {
        try {
            if (videoId == null) return null;
            StashedAlternate s = ALTERNATE_STASH.remove(videoId);
            if (s == null || s.url == null || s.url.isEmpty()) return null;
            long maxAgeMs = FORMAT_M4A.equals(s.formatClass)
                    ? ALTERNATE_M4A_MAX_AGE_MS : ALTERNATE_MAX_AGE_MS;
            if (System.currentTimeMillis() - s.atMs > maxAgeMs) {
                return null;
            }
            if (failedClass != null && !failedClass.isEmpty()
                    && failedClass.equals(s.formatClass)) return null;
            // E58 (evening hunt Run 7): per-video death only. The
            // stash is a FRESH url minted seconds ago by the same
            // extraction as the primary — the global window governs
            // aged/cached urls and background choice, and a fresh
            // urgent extraction deliberately ignores it (Some
            // Nights). Rejecting on global death (another song's
            // 2004 in the last 10m) destroyed the one-shot stash
            // and paid the full re-extraction E9 exists to avoid,
            // for a url the re-extraction would happily re-mint.
            long nowMs = System.currentTimeMillis();
            boolean altDeadForVideo = FORMAT_OPUS.equals(s.formatClass)
                    ? deadUntil(VIDEO_OPUS_DEAD_UNTIL.get(videoId), nowMs)
                    : FORMAT_M4A.equals(s.formatClass)
                            && deadUntil(VIDEO_M4A_DEAD_UNTIL.get(videoId), nowMs);
            if (altDeadForVideo) return null;
            // Extraction audit 2026-12-19: global death alone does
            // not condemn a FRESH stash (E58 above), but an AGED
            // stash (past the fresh-link stale threshold) minted
            // BEFORE another song marked this class globally dead
            // is exactly the aged shape the global mark condemns —
            // StreamUrlCache.get drops that entry, the stash must
            // not resurrect it. A stash minted after the mark is a
            // fresh mint and stays swappable. Rejecting here is
            // one-shot; the caller re-extracts (no dead-end).
            long staleMs = FORMAT_M4A.equals(s.formatClass)
                    ? StreamUrlCache.PREFETCH_M4A_STALE_MS
                    : StreamUrlCache.PREFETCH_OPUS_STALE_MS;
            long globalMarkAt = globalFormatDeadMarkAtMs(s.formatClass);
            if (globalMarkAt > 0 && s.atMs < globalMarkAt
                    && nowMs - s.atMs > staleMs) {
                DiagnosticsLog.log("ENGINE", "stashed alternate "
                        + s.formatClass + " for \"" + videoId + "\" is "
                        + ((nowMs - s.atMs) / 1000)
                        + "s old and predates the global dead mark — re-extracting");
                return null;
            }
            AudioResult r = new AudioResult();
            r.url = s.url; r.bitrate = s.bitrate; r.mimeType = s.mimeType;
            r.formatName = s.formatName; r.formatClass = s.formatClass;
            r.itag = s.itag; r.durationSec = s.durationSec;
            r.mintedAtMs = s.atMs;
            r.userAgent = s.userAgent == null ? "" : s.userAgent;
            r.source = s.source == null ? "" : s.source;
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void noteChosenFormat(String videoId, String formatClass) {
        if (videoId == null || videoId.isEmpty()
                || formatClass == null || formatClass.isEmpty()) return;
        if (LAST_CHOSEN_FORMAT.size() > 256) trimChosenFormatMap();
        LAST_CHOSEN_FORMAT.put(videoId, formatClass);
    }
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    public static class AudioResult {
        public String url = "";
        public long bitrate = 0;
        public String mimeType = "";
        public String formatName = "";
        /** v1.8.9: the chosen stream's audio-track name ("English
         *  (original)") and type (ORIGINAL/DUBBED/...) — surfaced to
         *  the web so Diagnostics shows which track was picked. */
        public String audioTrackName = "";
        public String audioTrackType = "";
        /** Format-health class of the chosen stream (opus/m4a/"")
         *  and its itag — logged with the choice reason. */
        public String formatClass = "";
        public int itag = 0;
        /** Extractor-known song duration (GMFU 000 fix): metadata
         *  duration is often 0 for radio picks, extraction knows. */
        public long durationSec = 0;
        /** Best stream of the OTHER format class from the SAME
         *  extraction (2026-12-17 Some Nights 15s loop): a 2004
         *  retry can play this instantly instead of paying a
         *  second ~2s extraction for the alternate format. */
        public String alternateUrl = "";
        public long alternateBitrate = 0;
        public String alternateMimeType = "";
        public String alternateFormatName = "";
        public String alternateFormatClass = "";
        public int alternateItag = 0;
        /** True only for a URL minted by THIS extraction (not a
         *  cache/download hit): a fresh mint may pre-buffer even
         *  when its format carries a stale dead mark. */
        public boolean freshExtraction = false;
        /** When this URL was minted (extraction audit 2026-12-19):
         *  set just before StreamInfo.getInfo for an extraction
         *  result (conservative — the player response lands after
         *  this), carried from the stash for an instant alternate,
         *  and from the cache entry for a cache hit. 0 = unknown
         *  (download hit / legacy caller). Age checks must use
         *  this, never the time a later put() happened to run —
         *  an alternate swapped in 5 minutes later is a 5-minute
         *  old URL, not a fresh mint. */
        public long mintedAtMs = 0;
        /** UA this URL was fetched with; "" = NewPipe's Chrome UA
         *  (= FlutePlaybackService.DEFAULT_UA). InnerTube fast-path
         *  URLs carry the ANDROID_VR/TVHTML5 UA and MUST be played /
         *  downloaded with that same UA or the CDN 403s (2004).
         *  The alternate shares the same extraction, hence same UA. */
        public String userAgent = "";
        /** "InnerTube/ANDROID_VR" etc; "" = NewPipe extraction. */
        public String source = "";
        public String error = "";
    }

    public interface AudioCallback {
        void onResult(AudioResult result);
    }

    /** Call once from MainActivity.onCreate (guarded — a failure here
     *  must never block launch; extraction just reports failure later). */
    public static synchronized void init() {
        if (initialized) return;
        try {
            NewPipe.init(new FluteDownloader());
            initialized = true;
        } catch (Throwable e) {
            Log.w(TAG, "NewPipe.init failed", e);
            initialized = false;
        }
    }

    public static boolean isInitialized() {
        return initialized;
    }

    /**
     * v1.8.9: prefer the ORIGINAL audio track. YouTube serves
     * AI-translated ("dubbed-auto") dubs as separate audio streams, and
     * the old sort (formatRank, then bitrate) picked whichever dub had
     * the higher bitrate — the user pasted a link and heard the AI voice
     * instead of the original. NewPipeExtractor 0.27.1 exposes the track
     * type on AudioStream (AudioStream.java:489 getAudioTrackType()),
     * parsed from the adaptive format's xtags "acont" tag
     * (YoutubeParsingHelper.extractAudioTrackType, :1380-1413:
     * "original" -> ORIGINAL, "dubbed"/"dubbed-auto" -> DUBBED,
     * "descriptive" -> DESCRIPTIVE, "secondary" -> SECONDARY; null when
     * the tag is absent, which is the normal single-language case).
     * Tier: ORIGINAL (0), unknown/null (1), SECONDARY (2), DESCRIPTIVE
     * (3), DUBBED (4). Within a tier the old ranking is unchanged
     * (opus 251 first, then bitrate) — a dub is only ever chosen when
     * nothing better exists.
     */
    private static int audioTrackTier(AudioStream s) {
        try {
            AudioTrackType t = s.getAudioTrackType();
            if (t == null) return 1;
            switch (t) {
                case ORIGINAL: return 0;
                case SECONDARY: return 2;
                case DESCRIPTIVE: return 3;
                case DUBBED: return 4;
                default: return 1;
            }
        } catch (Throwable ignored) {
            return 1;
        }
    }

    /** 0 = preferred format class, 1 = other known class,
     *  2 = unknown/other (vorbis...). */
    private static int classTier(AudioStream s, String preferClass) {
        String cls = formatClassOf(s.getItag(), mimeOf(s), "");
        if (preferClass.equals(cls)) return 0;
        return cls.isEmpty() ? 2 : 1;
    }

    // --- InnerTube fast-path state (see task body) ---
    private static final InnerTubeClient FAST_CLIENT = new InnerTubeClient();
    private static final long FAST_DEADLINE_MS = 1500;
    private static final long FAST_SKIP_MS = 10 * 60 * 1000;
    private static int sFastConsecutiveFailures = 0;
    private static long sFastSkipUntilMs = 0;

    private static synchronized boolean fastPathAllowed() {
        return System.currentTimeMillis() >= sFastSkipUntilMs;
    }

    private static synchronized void noteFastPathSuccess() {
        sFastConsecutiveFailures = 0;
        sFastSkipUntilMs = 0;
    }

    private static synchronized void noteFastPathFailure() {
        sFastConsecutiveFailures++;
        if (sFastConsecutiveFailures >= 2) {
            sFastConsecutiveFailures = 0;
            sFastSkipUntilMs = System.currentTimeMillis() + FAST_SKIP_MS;
            DiagnosticsLog.log("ENGINE", "InnerTube fast path skipped"
                    + " for 10m after 2 consecutive failures"
                    + " (NewPipe only meanwhile)");
        }
    }

    /**
     * Extract the best audio-only stream for a YouTube videoId.
     * "Best" = original audio track first (see audioTrackTier), then
     * highest bitrate, preferring opus (itag 251) then m4a
     * (itag 140) — the same ranking InnerTubeClient.formatRank uses.
     * Runs on a background thread; the callback fires on the main thread.
     */
    public static void extractAudio(final String videoId, final AudioCallback cb) {
        extractAudio(videoId, cb, true);
    }

    public static void extractAudio(final String videoId, final AudioCallback cb,
                                    boolean urgent) {
        // Audit (2026-12-16): null/empty id NPE'd on the
        // ConcurrentHashMap (bridge thread) and a null callback
        // orphaned the extraction. Report failure instead.
        if (cb == null) return;
        if (videoId == null || videoId.isEmpty()) {
            AudioResult failed = new AudioResult();
            failed.error = "no video id";
            mainHandler.post(() -> {
                try { cb.onResult(failed); } catch (Throwable ignored) {}
            });
            return;
        }
        final InFlight mine = new InFlight();
        mine.urgentRequested = urgent;
        mine.waiters.add(cb);
        Task task = new Task(urgent ? 0 : 1, () -> {
            final boolean effectiveUrgent;
            synchronized (mine) {
                if (mine.done) return; // watchdog already answered
                mine.started = true;
                // Read under the lock with started: an urgent
                // joiner either lands before this (seen here) or
                // after started flips (extraction already running).
                effectiveUrgent = mine.urgentRequested;
            }
            // Format preference decided at RUN time (not queue
            // time): a 2004 that lands while this sat queued still
            // flips the choice. Health is remembered, not consumed
            // (see markStreamFailed) — every extraction for this
            // video avoids the dead format until it expires.
            final long nowMs = System.currentTimeMillis();
            final boolean opusDeadVideo =
                    deadUntil(VIDEO_OPUS_DEAD_UNTIL.get(videoId), nowMs);
            final boolean m4aDeadVideo =
                    deadUntil(VIDEO_M4A_DEAD_UNTIL.get(videoId), nowMs);
            final boolean opusDeadGlobal = nowMs < sGlobalOpusDeadUntilMs;
            final boolean m4aDeadGlobal = nowMs < sGlobalM4aDeadUntilMs;
            // Fix 3+4 (2026-12-16 log loop): effective dead =
            // per-video OR global, the same test isFormatDead /
            // StreamUrlCache.put apply. The old branch chain tested
            // them separately, so both-global-dead (opus 2004 then
            // m4a 2004) fell through to background-prefer-m4a and
            // picked a format the cache then refused as dead —
            // every neighbour refill re-extracted it forever.
            // 2026-12-17 Some Nights: global dead windows trapped
            // fresh songs — one opus 2004 (Let Me Go) forced m4a
            // everywhere, that m4a 2004'd, then BOTH formats read
            // dead and ranking defaulted to opus again and again
            // (15s to play). A fresh URGENT extraction mints a
            // brand-new URL, so only PER-VIDEO death counts for
            // it; the global window still governs background
            // pre-resolve + cache serving (aged URLs, the shape
            // that actually 2004s).
            final boolean opusDead = effectiveUrgent ? opusDeadVideo
                    : (opusDeadVideo || opusDeadGlobal);
            final boolean m4aDead = effectiveUrgent ? m4aDeadVideo
                    : (m4aDeadVideo || m4aDeadGlobal);
            final String preferClass;
            final String preferReason;
            if (opusDead && !m4aDead) {
                preferClass = FORMAT_M4A; preferReason = "opus dead (video/global)";
            } else if (m4aDead && !opusDead) {
                preferClass = FORMAT_OPUS; preferReason = "m4a dead (video/global)";
            } else if (opusDead && m4aDead) {
                // Abyss Watchers 2026-12-18 21:32: both-globally-
                // dead (other songs' 403s) fell to default ranking
                // = opus, refill then backed off on the dead
                // format and prev/next/next2 stayed empty. A URL
                // minted now is fresh, so when at most one format
                // is dead FOR THIS VIDEO, background pre-buffers
                // the per-video-alive one (m4a when both are only
                // globally dead — it ages better in the window).
                // Both per-video dead keeps the old behaviour:
                // urgent alternates, background backs off.
                if (opusDeadVideo && !m4aDeadVideo) {
                    preferClass = FORMAT_M4A;
                    preferReason = "opus dead for video, m4a only globally dead — fresh m4a";
                } else if (m4aDeadVideo && !opusDeadVideo) {
                    preferClass = FORMAT_OPUS;
                    preferReason = "m4a dead for video, opus only globally dead — fresh opus";
                } else if (!opusDeadVideo && !m4aDeadVideo) {
                    preferClass = FORMAT_M4A;
                    preferReason = "both only globally dead — fresh m4a (background)";
                } else {
                // Both dead for this video: fresh URL either way,
                // but ALTERNATE away from the format chosen last
                // time — default ranking re-picked opus on every
                // retry (Some Nights: m4a fail, opus fail, opus
                // again). Background neighbour callers back off
                // on the dead-format result instead of looping.
                String last = LAST_CHOSEN_FORMAT.get(videoId);
                if (effectiveUrgent && FORMAT_OPUS.equals(last)) {
                    preferClass = FORMAT_M4A;
                    preferReason = "both formats dead, alternating to m4a";
                } else if (effectiveUrgent && FORMAT_M4A.equals(last)) {
                    preferClass = FORMAT_OPUS;
                    preferReason = "both formats dead, alternating to opus";
                } else if (!effectiveUrgent) {
                    // 22:02 log: background both-dead fell to
                    // default ranking = opus, refill then backed
                    // off on the dead flag. Pre-buffer fresh m4a
                    // instead (ages better in the window); the
                    // refill accepts a fresh mint (see
                    // freshExtraction) instead of backing off.
                    preferClass = FORMAT_M4A;
                    preferReason = "both formats dead, fresh m4a (background)";
                } else {
                    preferClass = "";
                    preferReason = "both formats dead, default ranking";
                }
                }
            } else if (!effectiveUrgent) {
                // Neighbour/pre-resolve/download: the URL will sit
                // cached and be played later — the exact shape
                // that 2004s as opus. m4a first; an urgent tap on
                // the same song joins/hits this and still starts
                // fast, just as m4a.
                preferClass = FORMAT_M4A; preferReason = "background pre-resolve (cache-hit-prone)";
            } else {
                preferClass = ""; preferReason = "default (opus first)";
            }
            AudioResult out = new AudioResult();
            // InnerTube fast path (2026-12-20): an URGENT extraction
            // (tap / advance / 2004 retry / mix — the unbuffered-song
            // case) first tries ONE direct /player POST, the
            // RiMusic shape, instead of full NewPipeExtractor.
            // Background neighbour/download extractions keep
            // NewPipe exactly as before (m4a-first aging rule +
            // download UA). Any fast failure falls through to the
            // unchanged NewPipe extraction below in the same task —
            // same in-flight join, watchdog, format preference and
            // alternate stash. Circuit breaker: 2 consecutive fast
            // failures skip the fast path for 10 minutes so a
            // blocked InnerTube can never tax every tap; a success
            // resets it. Lifecycle: ON at urgent task start, OFF on
            // success (reset) / 2nd failure (skip window) / expiry.
            if (effectiveUrgent && fastPathAllowed()) {
                long fastStartMs = System.currentTimeMillis();
                try {
                    InnerTubeClient.StreamResult fast =
                            FAST_CLIENT.getStreamFastSync(
                                    videoId, preferClass, FAST_DEADLINE_MS);
                    if (fast != null && fast.url != null
                            && !fast.url.isEmpty()) {
                        out.url = fast.url;
                        out.bitrate = fast.bitrate;
                        out.mimeType = fast.mimeType;
                        out.formatName = fast.mimeType != null
                                && fast.mimeType.contains("opus")
                                ? "WebM Opus" : "M4A";
                        out.audioTrackName = fast.audioTrackName;
                        out.itag = fast.itag;
                        out.formatClass = formatClassOf(
                                fast.itag, fast.mimeType, "");
                        out.durationSec = fast.durationSec;
                        out.alternateUrl = fast.alternateUrl;
                        out.alternateBitrate = fast.alternateBitrate;
                        out.alternateMimeType = fast.alternateMimeType;
                        out.alternateFormatName =
                                fast.alternateMimeType != null
                                && fast.alternateMimeType.contains("opus")
                                ? "WebM Opus" : "M4A";
                        out.alternateFormatClass = formatClassOf(
                                fast.alternateItag,
                                fast.alternateMimeType, "");
                        out.alternateItag = fast.alternateItag;
                        out.userAgent = fast.userAgent;
                        out.source = "InnerTube/" + fast.clientUsed;
                        out.mintedAtMs = fastStartMs;
                        out.freshExtraction = true;
                        noteFastPathSuccess();
                        DiagnosticsLog.log("ENGINE", "InnerTube fast OK \""
                                + videoId + "\": " + out.formatClass
                                + " itag=" + out.itag + " via "
                                + fast.clientUsed + " in "
                                + (System.currentTimeMillis() - fastStartMs)
                                + "ms (" + preferReason + ")");
                        finishExtraction(videoId, mine, out);
                        return;
                    }
                } catch (Throwable t) {
                    DiagnosticsLog.log("ENGINE",
                            "InnerTube fast path threw for \"" + videoId
                            + "\": " + t + " — NewPipe fallback");
                }
                noteFastPathFailure();
            }
            try {
                if (!initialized) init();
                if (!initialized) {
                    out.error = "NewPipe not initialized";
                } else {
                    out.mintedAtMs = System.currentTimeMillis();
                    StreamInfo info = StreamInfo.getInfo(
                            ServiceList.YouTube,
                            "https://www.youtube.com/watch?v=" + videoId);
                    // Ad/identity proof: extraction is keyed by the
                    // exact videoId and reads only that video's
                    // audio streams — an ad stream cannot be picked
                    // here. Log what the extractor says this video
                    // IS (title/duration/uploader) so diagnostics
                    // can prove stream == requested song, and flag
                    // ad-length videos resolved upstream. Reflection
                    // keeps this compile-safe across extractor
                    // versions; failure just skips the log.
                    try {
                        Object name = info.getClass().getMethod("getName").invoke(info);
                        Object dur = info.getClass().getMethod("getDuration").invoke(info);
                        Object up = info.getClass().getMethod("getUploaderName").invoke(info);
                        long durSec = dur instanceof Number ? ((Number) dur).longValue() : 0;
                        if (durSec > 0) out.durationSec = durSec;
                        DiagnosticsLog.log("ADGUARD", "extraction identity \"" + videoId
                                + "\": \"" + name + "\" by " + up + " (" + durSec + "s)");
                        if (durSec > 0 && durSec < 50) {
                            DiagnosticsLog.log("ADGUARD", "extraction WARNING: \"" + videoId
                                    + "\" is only " + durSec
                                    + "s — ad/promo-length video resolved upstream");
                        }
                    } catch (Throwable ignored) {}
                    List<AudioStream> streams = info.getAudioStreams();
                    if (streams == null || streams.isEmpty()) {
                        out.error = "no audio streams";
                    } else {
                        List<AudioStream> sorted = new ArrayList<>(streams);
                        Collections.sort(sorted, new Comparator<AudioStream>() {
                            @Override
                            public int compare(AudioStream a, AudioStream b) {
                                int ta = audioTrackTier(a);
                                int tb = audioTrackTier(b);
                                if (ta != tb) return Integer.compare(ta, tb);
                                if (!preferClass.isEmpty()) {
                                    // Preferred format class first
                                    // (all its itags), then the other
                                    // known class, then the rest.
                                    int ca = classTier(a, preferClass);
                                    int cb = classTier(b, preferClass);
                                    if (ca != cb) return Integer.compare(ca, cb);
                                }
                                int ra = InnerTubeClient.formatRank(
                                        a.getItag(), mimeOf(a));
                                int rb = InnerTubeClient.formatRank(
                                        b.getItag(), mimeOf(b));
                                if (ra != rb) return Integer.compare(ra, rb);
                                return Long.compare(b.getBitrate(), a.getBitrate());
                            }
                        });
                        // Extraction audit 2026-12-19: a stream can
                        // carry no URL (SABR/cipher-only shape).
                        // Picking it as best failed the whole
                        // extraction ("empty stream url" -> YT
                        // fallback) even when the alternate format
                        // in the same response was playable, and
                        // stashAlternate discarded that alternate
                        // because the primary URL was empty. Only
                        // url-bearing streams can be best/alternate.
                        sorted.removeIf(s -> s.getUrl() == null
                                || s.getUrl().isEmpty());
                        if (sorted.isEmpty()) {
                            out.error = "no playable audio streams";
                            finishExtraction(videoId, mine, out);
                            return;
                        }
                        AudioStream best = sorted.get(0);
                        out.url = best.getUrl() == null ? "" : best.getUrl();
                        out.bitrate = best.getBitrate();
                        out.mimeType = mimeOf(best);
                        try {
                            out.formatName = best.getFormat() == null
                                    ? "" : best.getFormat().getName();
                        } catch (Throwable ignored) {
                            out.formatName = "";
                        }
                        try {
                            out.audioTrackName = best.getAudioTrackName() == null
                                    ? "" : best.getAudioTrackName();
                        } catch (Throwable ignored) {
                            out.audioTrackName = "";
                        }
                        try {
                            AudioTrackType t = best.getAudioTrackType();
                            out.audioTrackType = t == null ? "" : t.name();
                        } catch (Throwable ignored) {
                            out.audioTrackType = "";
                        }
                        out.itag = best.getItag();
                        out.formatClass = formatClassOf(
                                out.itag, out.mimeType, out.formatName);
                        // LAST_CHOSEN_FORMAT is recorded in
                        // finishExtraction, not here (extraction
                        // audit 2026-12-19): a watchdog-timed-out
                        // zombie extraction finishing AFTER a newer
                        // extraction for the same video overwrote
                        // the newer choice, so both-dead alternation
                        // / failure inference used the stale class.
                        // Alternate format from the same extraction:
                        // first sorted stream of the other known
                        // class, same audio-track tier as best.
                        for (AudioStream s : sorted) {
                            String cls = formatClassOf(s.getItag(), mimeOf(s), "");
                            if (cls.isEmpty() || cls.equals(out.formatClass)) continue;
                            // Night hunt 2026-12-18: tier 1 = untagged
                            // (the normal case). Requiring exact tier
                            // equality skipped the m4a alternate when
                            // the opus best carried an "original" tag
                            // (tier 0) and the m4a was untagged.
                            int tierS = audioTrackTier(s);
                            int tierBest = audioTrackTier(best);
                            if (tierS != 1 && tierBest != 1 && tierS != tierBest) continue;
                            out.alternateUrl = s.getUrl() == null ? "" : s.getUrl();
                            out.alternateBitrate = s.getBitrate();
                            out.alternateMimeType = mimeOf(s);
                            try {
                                out.alternateFormatName = s.getFormat() == null
                                        ? "" : s.getFormat().getName();
                            } catch (Throwable ignored) {
                                out.alternateFormatName = "";
                            }
                            out.alternateFormatClass = cls;
                            out.alternateItag = s.getItag();
                            break;
                        }
                        DiagnosticsLog.log("ENGINE", "format choice \""
                                + videoId + "\": "
                                + (out.formatClass.isEmpty() ? "other" : out.formatClass)
                                + " itag=" + out.itag
                                + (effectiveUrgent ? " urgent" : " background")
                                + " (" + preferReason + ")");
                        if (out.url.isEmpty()) out.error = "empty stream url";
                        else out.freshExtraction = true;
                    }
                }
            } catch (ExtractionException e) {
                out.error = "extraction failed: " + e.getMessage();
                Log.w(TAG, "extractAudio " + videoId + " failed", e);
            } catch (IOException e) {
                out.error = "network failed: " + e.getMessage();
                Log.w(TAG, "extractAudio " + videoId + " network failed", e);
            } catch (Throwable e) {
                out.error = e.getMessage() == null ? "unknown error" : e.getMessage();
                Log.w(TAG, "extractAudio " + videoId + " failed", e);
            }
            finishExtraction(videoId, mine, out);
        });
        mine.task = task;
        InFlight existing = IN_FLIGHT.putIfAbsent(videoId, mine);
        if (existing != null) {
            // Joined the in-flight extraction for this videoId.
            AudioResult doneResult = null;
            AudioResult failedResult = null;
            synchronized (existing) {
                if (existing.done) {
                    doneResult = copyOf(existing.result);
                } else {
                    existing.waiters.add(cb);
                    if (urgent) existing.urgentRequested = true;
                    // Urgent joiner (tapped song / advance) on a
                    // still-queued BACKGROUND extraction (neighbour
                    // pre-resolve): promote it, or the tap waits
                    // behind every queued background task. Mutating
                    // priority alone does not re-heapify a
                    // PriorityBlockingQueue — remove + re-queue.
                    // remove() false = a worker already dequeued it
                    // (it runs next; started flips under this lock).
                    if (urgent && !existing.started && existing.task != null
                            && existing.task.priority > 0) {
                        if (!existing.queued) {
                            // Winner has not queued it yet — it will
                            // go in at the promoted priority.
                            existing.task.priority = 0;
                        } else if (executor.remove(existing.task)) {
                            existing.task.priority = 0;
                            try {
                                urgentExecutor.execute(existing.task);
                            } catch (Throwable t) {
                                failedResult = new AudioResult();
                                failedResult.error = "extraction queue failed: " + t;
                            }
                        }
                        // else: already dequeued by a worker — runs next.
                    }
                }
            }
            if (doneResult != null) {
                final AudioResult r = doneResult;
                mainHandler.post(() -> {
                    try { cb.onResult(r); } catch (Throwable ignored) {}
                });
            } else if (failedResult != null) {
                finishExtraction(videoId, existing, failedResult);
            }
            return;
        }
        try {
            // queued + execute under the lock: a joiner either sees
            // !queued (promotes pre-queue) or finds the task really
            // in the queue (remove + re-queue) — never in between.
            synchronized (mine) {
                mine.queued = true;
                // Arm the watchdog BEFORE executing, under the
                // holder lock: a fast extraction finishing first
                // would otherwise leave a stray watchdog posted
                // against an already-answered holder.
                mine.watchdog = () -> {
                    AudioResult timedOut = new AudioResult();
                    timedOut.error = "extraction timed out";
                    DiagnosticsLog.log("ENGINE", "extraction watchdog fired for \""
                            + videoId + "\" (" + EXTRACTION_WATCHDOG_MS + "ms)");
                    finishExtraction(videoId, mine, timedOut);
                };
                mainHandler.postDelayed(mine.watchdog, EXTRACTION_WATCHDOG_MS);
                // E59 (evening hunt Run 7): executor choice must
                // honour a promotion that landed between
                // putIfAbsent and this lock. The joiner set
                // task.priority=0 + urgentRequested, but the old
                // code chose by the creator's captured urgent
                // flag — a tap joining in that window still queued
                // on the background pool behind 3 running
                // neighbour extractions (the E10 hole, narrow race).
                boolean runUrgent = urgent || mine.urgentRequested
                        || task.priority == 0;
                (runUrgent ? urgentExecutor : executor).execute(task);
            }
        } catch (Throwable t) {
            // Never leak the IN_FLIGHT entry: every later request
            // for this videoId would join a task that never runs
            // and hang on the loading spinner with no error.
            AudioResult failed = new AudioResult();
            failed.error = "extraction queue failed: " + t;
            finishExtraction(videoId, mine, failed);
        }
    }

    /** Mark done + snapshot waiters under the holder lock BEFORE
     *  removing from IN_FLIGHT (see InFlight), then notify on the
     *  main thread. Idempotent: a second finish is a no-op. */
    private static AudioResult copyOf(AudioResult r) {
        if (r == null) return null;
        AudioResult c = new AudioResult();
        c.url = r.url; c.bitrate = r.bitrate; c.mimeType = r.mimeType;
        c.formatName = r.formatName; c.audioTrackName = r.audioTrackName;
        c.audioTrackType = r.audioTrackType; c.formatClass = r.formatClass;
        c.itag = r.itag; c.durationSec = r.durationSec;
        c.alternateUrl = r.alternateUrl; c.alternateBitrate = r.alternateBitrate;
        c.alternateMimeType = r.alternateMimeType;
        c.alternateFormatName = r.alternateFormatName;
        c.alternateFormatClass = r.alternateFormatClass;
        c.alternateItag = r.alternateItag; c.error = r.error;
        c.freshExtraction = r.freshExtraction;
        c.mintedAtMs = r.mintedAtMs;
        c.userAgent = r.userAgent; c.source = r.source;
        return c;
    }

    private static void finishExtraction(String videoId, InFlight holder,
                                         AudioResult out) {
        List<AudioCallback> copy;
        Runnable watchdog;
        synchronized (holder) {
            if (holder.done) return;
            holder.done = true;
            holder.result = out;
            copy = new ArrayList<>(holder.waiters);
            holder.waiters.clear();
            watchdog = holder.watchdog;
            holder.watchdog = null;
        }
        if (watchdog != null) mainHandler.removeCallbacks(watchdog);
        IN_FLIGHT.remove(videoId, holder);
        // Only the FIRST finisher records the chosen format (see
        // the task body): a zombie extraction that lost to the
        // watchdog returns at the done check above and can no
        // longer overwrite a newer extraction's choice. Failure
        // results record nothing — inference then stays unknown
        // instead of guessing from a failed attempt.
        if (out != null && out.url != null && !out.url.isEmpty()
                && out.formatClass != null && !out.formatClass.isEmpty()) {
            noteChosenFormat(videoId, out.formatClass);
        }
        stashAlternate(videoId, out);
        mainHandler.post(() -> {
            for (AudioCallback c : copy) {
                // Night hunt 2026-12-18: every waiter received the
                // SAME AudioResult instance, and the service mutates
                // it in place on an instant-alternate swap — the
                // first callback to run decided what later callbacks
                // (and the bridge's cache-put) saw. Each waiter gets
                // its own copy; holder.result keeps the pristine one.
                try { c.onResult(copyOf(out)); } catch (Throwable ignored) {}
            }
        });
    }

    private static String mimeOf(AudioStream s) {
        try {
            if (s.getFormat() != null && s.getFormat().getMimeType() != null) {
                return s.getFormat().getMimeType();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /**
     * Minimal HttpURLConnection Downloader for NewPipeExtractor.
     * Same timeouts / UA pattern as InnerTubeClient.postOnce — no new
     * Gradle dependency (no OkHttp). Only execute() is abstract in the
     * Downloader API; the rest (download helpers) is built on top of it.
     */
    private static class FluteDownloader extends Downloader {
        @Override
        public Response execute(Request request) throws IOException {
            String method = "GET";
            try {
                if (request.httpMethod() != null) method = request.httpMethod();
            } catch (Throwable ignored) {
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(request.url()).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestMethod(method);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
                Map<String, List<String>> headers = request.headers();
                if (headers != null) {
                    for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                        if (e.getKey() == null) continue;
                        for (String v : e.getValue()) conn.addRequestProperty(e.getKey(), v);
                    }
                }
                byte[] data = request.dataToSend();
                if (data != null && data.length > 0) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Length", String.valueOf(data.length));
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(data);
                    }
                }
                int code = conn.getResponseCode();
                String message = conn.getResponseMessage();
                Map<String, List<String>> respHeaders = conn.getHeaderFields() == null
                        ? new HashMap<String, List<String>>() : conn.getHeaderFields();
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String body = "";
                if (in != null) {
                    // Night hunt 2026-12-18: a mid-body read failure
                    // was swallowed and returned as HTTP 200 with an
                    // empty body — truncation looked like a legit
                    // empty response. Surface it as the IOException
                    // it is.
                    body = readAll(in, System.currentTimeMillis()
                            + BODY_DEADLINE_MS);
                }
                return new Response(code, message == null ? "" : message, respHeaders, body,
                        conn.getURL().toString());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        /** Extraction audit 2026-12-19: the read timeout is
         *  PER-READ, so a slow-drip body (a byte every few
         *  seconds) held this pool thread forever — the 25s
         *  extraction watchdog answered the waiters, but two
         *  zombie drips permanently occupied the 2-thread urgent
         *  pool and every later tap timed out to the YT fallback
         *  until process death. Absolute body deadline + size cap
         *  (InnerTubeClient.readAll got the same fix 2026-12-18);
         *  chunked reads so one endless line cannot grow memory
         *  before a cap check. ON at body start, OFF on complete /
         *  deadline / cap — all three free the thread. */
        private static final long BODY_DEADLINE_MS = 15000;
        private static final int BODY_MAX_CHARS = 32_000_000;

        private static String readAll(InputStream in, long deadlineMs)
                throws IOException {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                int n;
                while ((n = r.read(buf)) != -1) {
                    sb.append(buf, 0, n);
                    if (sb.length() > BODY_MAX_CHARS) {
                        throw new IOException("response too large");
                    }
                    if (System.currentTimeMillis() > deadlineMs) {
                        throw new IOException("read deadline exceeded");
                    }
                }
            }
            return sb.toString();
        }
    }
}
