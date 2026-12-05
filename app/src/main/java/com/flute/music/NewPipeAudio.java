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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 15000;

    private static volatile boolean initialized = false;
    private static final ExecutorService executor = Executors.newCachedThreadPool();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    public static class AudioResult {
        public String url = "";
        public long bitrate = 0;
        public String mimeType = "";
        public String formatName = "";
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
     * Extract the best audio-only stream for a YouTube videoId.
     * "Best" = highest bitrate, preferring opus (itag 251) then m4a
     * (itag 140) — the same ranking InnerTubeClient.formatRank uses.
     * Runs on a background thread; the callback fires on the main thread.
     */
    public static void extractAudio(final String videoId, final AudioCallback cb) {
        executor.execute(() -> {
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
                                int ra = InnerTubeClient.formatRank(
                                        a.getItag(), mimeOf(a));
                                int rb = InnerTubeClient.formatRank(
                                        b.getItag(), mimeOf(b));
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
            final AudioResult fOut = out;
            mainHandler.post(() -> cb.onResult(fOut));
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
