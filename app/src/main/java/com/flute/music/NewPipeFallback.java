package com.flute.music;

import android.util.Log;

import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.AudioTrackType;
import org.schabi.newpipe.extractor.stream.StreamInfo;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Real NewPipeExtractor v0.27.1 fallback (restored 2026-12-21).
 * Runs ONLY after both InnerTube player clients fail, BEFORE the
 * YT iframe. This is the exact extraction the pre-Kotlin resolver
 * ran (checkpoint flute-checkpoint-pre-kotlin-engine-20261221):
 * StreamInfo.getInfo, original-track tier, preferClass, format
 * rank, alternate from the same extraction, Chrome UA forwarded.
 */
final class NewPipeFallback {
    private static final String TAG = "FluteNewPipe";
    static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";
    private static volatile boolean initialized = false;
    private static final ThreadLocal<String> ACTIVE_VIDEO_ID = new ThreadLocal<>();
    private static final Object ACTIVE_LOCK = new Object();
    private static final Map<String, Set<HttpURLConnection>> ACTIVE_CALLS = new HashMap<>();

    private NewPipeFallback() {}

    /** Disconnect active NewPipe downloader sockets for a superseded song. */
    static void cancel(String videoId) {
        if (videoId == null || videoId.isEmpty()) return;
        Set<HttpURLConnection> calls;
        synchronized (ACTIVE_LOCK) {
            Set<HttpURLConnection> found = ACTIVE_CALLS.remove(videoId);
            calls = found == null ? null : new HashSet<>(found);
        }
        if (calls != null) {
            for (HttpURLConnection call : calls) {
                try { call.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void register(String videoId, HttpURLConnection conn) {
        if (videoId == null || videoId.isEmpty()) return;
        synchronized (ACTIVE_LOCK) {
            Set<HttpURLConnection> calls = ACTIVE_CALLS.get(videoId);
            if (calls == null) {
                calls = new HashSet<>();
                ACTIVE_CALLS.put(videoId, calls);
            }
            calls.add(conn);
        }
    }

    private static void unregister(String videoId, HttpURLConnection conn) {
        if (videoId == null || videoId.isEmpty()) return;
        synchronized (ACTIVE_LOCK) {
            Set<HttpURLConnection> calls = ACTIVE_CALLS.get(videoId);
            if (calls != null) {
                calls.remove(conn);
                if (calls.isEmpty()) ACTIVE_CALLS.remove(videoId);
            }
        }
    }

    private static synchronized boolean init() {
        if (initialized) return true;
        try {
            NewPipe.init(new FluteDownloader());
            initialized = true;
        } catch (Throwable e) {
            Log.w(TAG, "NewPipe.init failed", e);
            initialized = false;
        }
        return initialized;
    }

    /** Blocking; call on a background thread. Never throws. */
    static FluteStreamResolver.AudioResult extract(String videoId, String preferClass) {
        FluteStreamResolver.AudioResult out = new FluteStreamResolver.AudioResult();
        long started = System.currentTimeMillis();
        ACTIVE_VIDEO_ID.set(videoId);
        try {
            if (!init()) {
                out.error = "NewPipeExtractor not initialized";
                DiagnosticsLog.log("ENGINE", "NewPipeExtractor FAILED for \""
                        + videoId + "\": " + out.error);
                return out;
            }
            DiagnosticsLog.log("ENGINE", "NewPipeExtractor v0.27.1 running for \""
                    + videoId + "\" (urgent race / fallback)");
            StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube,
                    "https://www.youtube.com/watch?v=" + videoId);
            try {
                Object name = info.getClass().getMethod("getName").invoke(info);
                Object dur = info.getClass().getMethod("getDuration").invoke(info);
                Object up = info.getClass().getMethod("getUploaderName").invoke(info);
                long durSec = dur instanceof Number ? ((Number) dur).longValue() : 0;
                if (durSec > 0) out.durationSec = durSec;
                DiagnosticsLog.log("ADGUARD", "extraction identity \"" + videoId
                        + "\": \"" + name + "\" by " + up + " (" + durSec + "s)");
            } catch (Throwable ignored) {}
            List<AudioStream> streams = info.getAudioStreams();
            if (streams == null || streams.isEmpty()) {
                out.error = "NewPipeExtractor: no audio streams";
                DiagnosticsLog.log("ENGINE", "NewPipeExtractor FAILED for \""
                        + videoId + "\": " + out.error);
                return out;
            }
            List<AudioStream> sorted = new ArrayList<>(streams);
            Collections.sort(sorted, new Comparator<AudioStream>() {
                @Override public int compare(AudioStream a, AudioStream b) {
                    int ta = audioTrackTier(a), tb = audioTrackTier(b);
                    if (ta != tb) return Integer.compare(ta, tb);
                    if (preferClass != null && !preferClass.isEmpty()) {
                        int ca = classTier(a, preferClass), cb = classTier(b, preferClass);
                        if (ca != cb) return Integer.compare(ca, cb);
                    }
                    int ra = InnerTubeClient.formatRank(a.getItag(), mimeOf(a));
                    int rb = InnerTubeClient.formatRank(b.getItag(), mimeOf(b));
                    if (ra != rb) return Integer.compare(ra, rb);
                    return Long.compare(b.getBitrate(), a.getBitrate());
                }
            });
            sorted.removeIf(s -> s.getUrl() == null || s.getUrl().isEmpty());
            if (sorted.isEmpty()) {
                out.error = "NewPipeExtractor: no playable audio streams";
                DiagnosticsLog.log("ENGINE", "NewPipeExtractor FAILED for \""
                        + videoId + "\": " + out.error);
                return out;
            }
            AudioStream best = sorted.get(0);
            out.url = best.getUrl();
            out.bitrate = best.getBitrate();
            out.mimeType = mimeOf(best);
            try { out.formatName = best.getFormat() == null ? "" : best.getFormat().getName(); }
            catch (Throwable ignored) { out.formatName = ""; }
            try { out.audioTrackName = best.getAudioTrackName() == null ? "" : best.getAudioTrackName(); }
            catch (Throwable ignored) { out.audioTrackName = ""; }
            try {
                AudioTrackType t = best.getAudioTrackType();
                out.audioTrackType = t == null ? "" : t.name();
            } catch (Throwable ignored) { out.audioTrackType = ""; }
            out.itag = best.getItag();
            out.formatClass = FluteStreamResolver.formatClassOf(out.itag, out.mimeType, out.formatName);
            for (AudioStream s : sorted) {
                String cls = FluteStreamResolver.formatClassOf(s.getItag(), mimeOf(s), "");
                if (cls.isEmpty() || cls.equals(out.formatClass)) continue;
                int tierS = audioTrackTier(s), tierBest = audioTrackTier(best);
                if (tierS != 1 && tierBest != 1 && tierS != tierBest) continue;
                out.alternateUrl = s.getUrl();
                out.alternateBitrate = s.getBitrate();
                out.alternateMimeType = mimeOf(s);
                try { out.alternateFormatName = s.getFormat() == null ? "" : s.getFormat().getName(); }
                catch (Throwable ignored) { out.alternateFormatName = ""; }
                out.alternateFormatClass = cls;
                out.alternateItag = s.getItag();
                break;
            }
            out.userAgent = USER_AGENT;
            out.source = "NewPipeExtractor";
            out.mintedAtMs = started;
            out.freshExtraction = true;
            DiagnosticsLog.log("ENGINE", "NewPipeExtractor OK \"" + videoId + "\": "
                    + out.formatClass + " itag=" + out.itag + " in "
                    + (System.currentTimeMillis() - started) + "ms");
            return out;
        } catch (Throwable e) {
            out.url = "";
            out.error = "NewPipeExtractor " + e.getClass().getSimpleName()
                    + ": " + (e.getMessage() == null ? "" : e.getMessage());
            DiagnosticsLog.log("ENGINE", "NewPipeExtractor FAILED for \""
                    + videoId + "\": " + out.error);
            Log.w(TAG, "extract " + videoId + " failed", e);
            return out;
        } finally {
            ACTIVE_VIDEO_ID.remove();
        }
    }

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
        } catch (Throwable ignored) { return 1; }
    }

    private static int classTier(AudioStream s, String preferClass) {
        String cls = FluteStreamResolver.formatClassOf(s.getItag(), mimeOf(s), "");
        if (preferClass.equals(cls)) return 0;
        return cls.isEmpty() ? 2 : 1;
    }

    private static String mimeOf(AudioStream s) {
        try {
            if (s.getFormat() != null && s.getFormat().getMimeType() != null) {
                return s.getFormat().getMimeType();
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static class FluteDownloader extends Downloader {
        @Override public Response execute(Request request) throws IOException {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("NewPipe request superseded");
            }
            final String videoId = ACTIVE_VIDEO_ID.get();
            String method = "GET";
            try { if (request.httpMethod() != null) method = request.httpMethod(); }
            catch (Throwable ignored) {}
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(request.url()).openConnection();
                register(videoId, conn);
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("NewPipe request superseded");
                }
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(8000);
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
                    try (OutputStream os = conn.getOutputStream()) { os.write(data); }
                }
                int code = conn.getResponseCode();
                String message = conn.getResponseMessage();
                Map<String, List<String>> respHeaders =
                        conn.getHeaderFields() == null ? new HashMap<>() : conn.getHeaderFields();
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String body = "";
                if (in != null) body = readAll(in, System.currentTimeMillis() + 15000);
                return new Response(code, message == null ? "" : message, respHeaders, body,
                        conn.getURL().toString());
            } finally {
                if (conn != null) {
                    unregister(videoId, conn);
                    conn.disconnect();
                }
            }
        }

        private static String readAll(InputStream in, long deadlineMs) throws IOException {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                int n;
                while ((n = r.read(buf)) != -1) {
                    sb.append(buf, 0, n);
                    if (sb.length() > 32_000_000) throw new IOException("response too large");
                    if (System.currentTimeMillis() > deadlineMs) {
                        throw new IOException("read deadline exceeded");
                    }
                }
            }
            return sb.toString();
        }
    }
}
