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
    // Overall extract deadline (20-audit native): ON at extract()
    // entry (absolute epoch ms), reader is FluteDownloader before
    // every request + between read chunks, expiry aborts the leg
    // with a logged reason, cleared in extract()'s finally on
    // success AND failure so a pooled thread never inherits it.
    private static final ThreadLocal<Long> DEADLINE_AT_MS = new ThreadLocal<>();
    // Per-job kharch (2026-12-25): is extraction ne kitni
    // request, kitne bytes, sabse badi request kaunsi — page
    // size ka saboot log me, andaaz nahi.
    private static final ThreadLocal<long[]> JOB_STATS = new ThreadLocal<>();
    private static final ThreadLocal<String> JOB_BIGGEST = new ThreadLocal<>();
    static final long DEFAULT_DEADLINE_MS = 10_000L;
    private static final Object ACTIVE_LOCK = new Object();
    private static final Map<String, Set<HttpURLConnection>> ACTIVE_CALLS = new HashMap<>();
    // Extraction cache (2026-12-25 log): Co2 ek hi gaana 10s me
    // 4 baar extract hua, har baar /next page ~500KB. Streams
    // list 5min cache, reuse max 3 — alternate format wahi
    // info se, fir fresh extraction (dead URL loop na bane).
    private static final Map<String, Object[]> INFO_CACHE = new HashMap<>();

    private NewPipeFallback() {}

    /** 403 trap fix (2026-12-27 Drifter): cached page ke dono
     *  format 403 de chuke hon to retry cache-hit wahi mare
     *  URL deta tha — terminal loop. Stream-failed par page
     *  cache girao, agli extraction fresh page layegi. */
    static void invalidateInfoCache(String videoId) {
        if (videoId == null || videoId.isEmpty()) return;
        synchronized (INFO_CACHE) { INFO_CACHE.remove(videoId); }
    }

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

    /** First-song cold fix: idle init so the first urgent race
     *  does not pay NewPipe.init + class loading while competing
     *  with the InnerTube leg for CPU. Idempotent. */
    static boolean warmInit() {
        return init();
    }

    /** Blocking; call on a background thread. Never throws. */
    static FluteStreamResolver.AudioResult extract(String videoId, String preferClass) {
        return extract(videoId, preferClass, DEFAULT_DEADLINE_MS);
    }

    /** Bounded variant: the whole extraction (every downloader
     *  request StreamInfo makes, not just one socket) must finish
     *  inside deadlineMs. Per-request connect/read timeouts alone
     *  let a multi-request extraction run unbounded — a joined
     *  sequential background job then held the urgent waiter. */
    static FluteStreamResolver.AudioResult extract(String videoId, String preferClass,
                                                   long deadlineMs) {
        FluteStreamResolver.AudioResult out = new FluteStreamResolver.AudioResult();
        long started = System.currentTimeMillis();
        long boundedMs = Math.max(1_000L, deadlineMs);
        ACTIVE_VIDEO_ID.set(videoId);
        DEADLINE_AT_MS.set(started + boundedMs);
        JOB_STATS.set(new long[]{0L, 0L, 0L});
        JOB_BIGGEST.set("");
        try {
            if (!init()) {
                out.error = "NewPipeExtractor not initialized";
                DiagnosticsLog.log("ENGINE", "NewPipeExtractor FAILED for \""
                        + videoId + "\": " + out.error);
                return out;
            }
            DiagnosticsLog.log("ENGINE", "NewPipeExtractor v0.27.1 running for \""
                    + videoId + "\" (urgent race / fallback)");
            StreamInfo info = null;
            synchronized (INFO_CACHE) {
                Object[] c = INFO_CACHE.get(videoId);
                boolean bothDead = FluteStreamResolver.isFormatDeadForVideo(videoId, "opus")
                        && FluteStreamResolver.isFormatDeadForVideo(videoId, "m4a");
                if (c != null && !bothDead && System.currentTimeMillis() - (Long) c[1] < 5 * 60_000L
                        && (Integer) c[2] < 3) {
                    c[2] = (Integer) c[2] + 1;
                    info = (StreamInfo) c[0];
                    DiagnosticsLog.log("ENGINE", "NewPipeExtractor cache hit \"" + videoId + "\" — page dobara download nahi");
                } else if (c != null) {
                    INFO_CACHE.remove(videoId);
                }
            }
            if (info == null) {
                info = StreamInfo.getInfo(ServiceList.YouTube,
                        "https://www.youtube.com/watch?v=" + videoId);
                synchronized (INFO_CACHE) {
                    if (INFO_CACHE.size() > 32) INFO_CACHE.clear();
                    INFO_CACHE.put(videoId, new Object[]{info, System.currentTimeMillis(), 0});
                }
            }
            if (System.currentTimeMillis() > started + boundedMs) {
                out.error = "NewPipeExtractor overall deadline "
                        + boundedMs + "ms exceeded";
                DiagnosticsLog.log("ENGINE", "NewPipeExtractor FAILED for \""
                        + videoId + "\": " + out.error + " (late result discarded)");
                return out;
            }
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
                    // Dead-format hard avoid (Gerua 2026-12-22):
                    // preferClass=m4a (opus just 403'd) still
                    // returned opus because audioTrackTier ran
                    // first (opus original=0, m4a untagged=1).
                    // A format proven dead FOR THIS VIDEO sorts
                    // last, whatever its track tier; soft prefer
                    // below still ranks after track tier.
                    String ca0 = FluteStreamResolver.formatClassOf(
                            a.getItag(), mimeOf(a), "");
                    String cb0 = FluteStreamResolver.formatClassOf(
                            b.getItag(), mimeOf(b), "");
                    boolean da = FluteStreamResolver
                            .isFormatDeadForVideo(videoId, ca0);
                    boolean db = FluteStreamResolver
                            .isFormatDeadForVideo(videoId, cb0);
                    if (da != db) return da ? 1 : -1;
                    int ta = audioTrackTier(a), tb = audioTrackTier(b);
                    if (ta != tb) return Integer.compare(ta, tb);
                    if (preferClass != null && !preferClass.isEmpty()
                            && !FluteAudioQuality.ULTRA.equals(
                                    FluteAudioQuality.get(null))) {
                        int ca = classTier(a, preferClass), cb = classTier(b, preferClass);
                        if (ca != cb) return Integer.compare(ca, cb);
                    }
                    double ra = InnerTubeClient.qualityRank(
                            a.getItag(), a.getBitrate(), mimeOf(a));
                    double rb = InnerTubeClient.qualityRank(
                            b.getItag(), b.getBitrate(), mimeOf(b));
                    return Double.compare(ra, rb);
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
                    + out.formatClass + " itag=" + out.itag
                    + " bitrate=" + (out.bitrate / 1000) + "kbps quality="
                    + FluteAudioQuality.get(null)
                    + (FluteAudioQuality.ULTRA.equals(
                            FluteAudioQuality.get(null))
                            && out.bitrate <= 160_000
                            ? " (ultra source me nahi, actual yahi hai)" : "")
                    + " in "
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
            try {
                long[] st = JOB_STATS.get();
                if (st != null && st[0] > 0) {
                    DiagnosticsLog.log("ENGINE",
                            "NewPipe kharch \"" + videoId + "\": "
                            + st[0] + " request, " + st[1]
                            + " bytes (decompressed), sabse badi "
                            + st[2] + "B " + JOB_BIGGEST.get());
                }
            } catch (Throwable ignored) {}
            ACTIVE_VIDEO_ID.remove();
            DEADLINE_AT_MS.remove();
            JOB_STATS.remove();
            JOB_BIGGEST.remove();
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
            // Between-requests deadline check: StreamInfo may make
            // many sequential requests; each one re-checks the
            // overall budget instead of restarting its own clock.
            Long deadlineAt = DEADLINE_AT_MS.get();
            long remainingMs = deadlineAt == null
                    ? DEFAULT_DEADLINE_MS
                    : deadlineAt - System.currentTimeMillis();
            if (remainingMs <= 0) {
                DiagnosticsLog.log("ENGINE",
                        "NewPipe overall deadline exceeded before request"
                                + " videoId=\"" + ACTIVE_VIDEO_ID.get() + "\"");
                throw new InterruptedIOException(
                        "NewPipe overall deadline exceeded");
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
                conn.setConnectTimeout(
                        (int) Math.max(250L, Math.min(6000L, remainingMs)));
                conn.setReadTimeout(
                        (int) Math.max(250L, Math.min(8000L, remainingMs)));
                conn.setRequestMethod(method);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
                // Sachha hisaab (2026-12-28): khud gzip mango,
                // body openWire kholega, counter wire bytes
                // lega — decompressed page 500KB ginne se
                // extraction breakdown kul se upar jata tha.
                // Request ka apna Accept-Encoding ho to wahi
                // jeetega (neeche headers loop overwrite karega
                // nahi — addRequestProperty jodta hai, isliye
                // sirf tab lagao jab request me na ho).
                boolean reqHasEncoding = false;
                try {
                    Map<String, List<String>> rh = request.headers();
                    if (rh != null) {
                        for (String k : rh.keySet()) {
                            if (k != null && k.equalsIgnoreCase(
                                    "Accept-Encoding")) {
                                reqHasEncoding = true;
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                if (!reqHasEncoding) {
                    conn.setRequestProperty("Accept-Encoding", "gzip");
                }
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
                boolean fullyRead = false;
                if (in != null) {
                    long readDeadline = System.currentTimeMillis() + 15000;
                    Long overall = DEADLINE_AT_MS.get();
                    if (overall != null) {
                        readDeadline = Math.min(readDeadline, overall);
                    }
                    long[] wire = new long[1];
                    body = readAllWire(conn, in, readDeadline, wire);
                    long bodyBytes = wire[0];
                    FluteDataUsage.noteExtractionNewPipeRequest(bodyBytes);
                    FluteDataUsage.noteHostBytes("youtube.com", bodyBytes);
                    try {
                        long[] st = JOB_STATS.get();
                        if (st != null) {
                            st[0]++;
                            st[1] += bodyBytes;
                            if (bodyBytes > st[2]) {
                                st[2] = bodyBytes;
                                java.net.URL u = new java.net.URL(
                                        request.url());
                                JOB_BIGGEST.set(u.getHost()
                                        + u.getPath());
                            }
                        }
                    } catch (Throwable ignored) {}
                    fullyRead = true;
                } else {
                    fullyRead = true;
                }
                // First-song cold fix: a fully-read body returns
                // the socket to HttpURLConnection's keep-alive
                // pool (readAll closes the stream); disconnect()
                // here forced a fresh DNS+TLS on the next request
                // to the same host. Error/interrupted reads still
                // disconnect in finally. Cancel-by-disconnect for
                // a superseded song is untouched (cancel()).
                Response resp = new Response(code, message == null ? "" : message, respHeaders, body,
                        conn.getURL().toString());
                if (fullyRead) {
                    unregister(videoId, conn);
                    conn = null;
                }
                return resp;
            } finally {
                if (conn != null) {
                    unregister(videoId, conn);
                    conn.disconnect();
                }
            }
        }

        private static String readAllWire(HttpURLConnection conn,
                InputStream in, long deadlineMs, long[] wireOut)
                throws IOException {
            FluteDataUsage.WireReader wire =
                    FluteDataUsage.openWire(conn, in);
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            // try-with-resources closes the stream: required for
            // the keep-alive pool to reuse the socket.
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(wire.stream, StandardCharsets.UTF_8))) {
                int n;
                while ((n = r.read(buf)) != -1) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedIOException(
                                "NewPipe request superseded");
                    }
                    sb.append(buf, 0, n);
                    if (sb.length() > 32_000_000) throw new IOException("response too large");
                    if (System.currentTimeMillis() > deadlineMs) {
                        throw new IOException("read deadline exceeded");
                    }
                }
            }
            if (wireOut != null) wireOut[0] = wire.wireBytes();
            return sb.toString();
        }
    }
}
