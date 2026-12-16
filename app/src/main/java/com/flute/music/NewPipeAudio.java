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
        boolean done;
        AudioResult result;
    }
    private static final ConcurrentHashMap<String, InFlight> IN_FLIGHT =
            new ConcurrentHashMap<>();
    /** videoIds whose last stream URL 403'd (2004): next extraction
     *  prefers the alternate format (m4a) instead of re-picking the
     *  same opus URL shape that just failed. Consumed on use. */
    private static final java.util.Set<String> ALTERNATE_NEXT =
            ConcurrentHashMap.newKeySet();
    public static void markStreamFailed(String videoId) {
        if (videoId != null && !videoId.isEmpty()) ALTERNATE_NEXT.add(videoId);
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
        final InFlight mine = new InFlight();
        mine.waiters.add(cb);
        Task task = new Task(urgent ? 0 : 1, () -> {
            synchronized (mine) { mine.started = true; }
            // Consumed by the WINNING extraction at run time (a
            // joiner must not eat the flag, and a failure that
            // lands while this sat queued still alternates).
            final boolean alternate = ALTERNATE_NEXT.remove(videoId);
            AudioResult out = new AudioResult();
            try {
                if (!initialized) init();
                if (!initialized) {
                    out.error = "NewPipe not initialized";
                } else {
                    StreamInfo info = StreamInfo.getInfo(
                            ServiceList.YouTube,
                            "https://www.youtube.com/watch?v=" + videoId);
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
                                int ra = InnerTubeClient.formatRank(
                                        a.getItag(), mimeOf(a));
                                int rb = InnerTubeClient.formatRank(
                                        b.getItag(), mimeOf(b));
                                if (alternate) {
                                    // 140 (m4a) first, then 251, rest as-is:
                                    // the opus URL shape just 403'd.
                                    ra = ra == 1 ? 0 : ra == 0 ? 1 : ra;
                                    rb = rb == 1 ? 0 : rb == 0 ? 1 : rb;
                                }
                                if (ra != rb) return Integer.compare(ra, rb);
                                return Long.compare(b.getBitrate(), a.getBitrate());
                            }
                        });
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
                        if (out.url.isEmpty()) out.error = "empty stream url";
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
                    doneResult = existing.result;
                } else {
                    existing.waiters.add(cb);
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
                                executor.execute(existing.task);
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
                executor.execute(task);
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
    private static void finishExtraction(String videoId, InFlight holder,
                                         AudioResult out) {
        List<AudioCallback> copy;
        synchronized (holder) {
            if (holder.done) return;
            holder.done = true;
            holder.result = out;
            copy = new ArrayList<>(holder.waiters);
            holder.waiters.clear();
        }
        IN_FLIGHT.remove(videoId, holder);
        mainHandler.post(() -> {
            for (AudioCallback c : copy) {
                try { c.onResult(out); } catch (Throwable ignored) {}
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
                    try {
                        body = readAll(in);
                    } catch (Throwable ignored) {
                    }
                }
                return new Response(code, message == null ? "" : message, respHeaders, body,
                        conn.getURL().toString());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        private static String readAll(InputStream in) throws IOException {
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        }
    }
}
