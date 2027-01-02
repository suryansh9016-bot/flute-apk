package com.flute.music;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * WebView photo disk cache + asal photo bytes ginti
 * (2026-12-30, Baaki 34MB).
 *
 * Pehle: cover/avatar photo WebView khud lata tha. Cross-origin
 * hone se web counter ko size 0 milta tha (114 photo, 0 KB
 * gina), saara data "Baaki (unknown)" me girta tha. Upar se
 * onTrimMemory baar-baar RAM cache udata tha, wahi HD cover
 * (w544 / 600x600) dobara net se aati thi.
 *
 * Ab sirf photo host (ytimg / googleusercontent / ggpht /
 * mzstatic / dzcdn) ke GET intercept hote hain:
 *  - disk hit: cacheDir/flute-photo-cache se serve, 0 network,
 *    ginti cache-hit me. Ye disk cache onTrimMemory par
 *    KABHI nahi udta (trim sirf RAM saaf karta hai).
 *  - miss: native fetch, wire bytes host-wise gine jate hain
 *    (FluteDataUsage.notePhotoWebBytes), disk par save.
 *  - fail / ajeeb jawab: null return — WebView khud lata
 *    hai, photo dikhna kabhi is cache par nirbhar nahi.
 *  - 8MB se badi photo (2027-01-02 audit): Content-Length
 *    pehle check — body padhe bina null, WebView ek hi baar
 *    lata hai (pehle 8MB kha ke null hota tha, WebView phir
 *    pura dobara lata tha = double data). Chunked/undeclared
 *    oversized beech me pata chale to pass-through stream:
 *    padha hua hissa + baaki seedha WebView ko, bytes gin
 *    kar; disk cache me nahi jati.
 *
 * Playback/audio/search/sync/bundle intercept bilkul nahi
 * chhua jata. Cache cap ~64MB, purani file pehle udti hai.
 */
final class FlutePhotoCache {

    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final long PRUNE_TO_BYTES = 48L * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final int PRUNE_FILE_COUNT = 600;

    // GPT audit 2027-01-02: same photo ek saath kai jagah render ho
    // to pehle har request apna download chalati thi (aur ek hi
    // .tmp file par race bhi tha). 64 striped lock: same URL ek
    // hi download, baaki disk hit lete hain. Fail hua URL 30s tak
    // dobara try nahi hota (tooti photo baar-baar data na khaye);
    // tab tak null = WebView ka purana raasta, photo phir bhi
    // dikhne ki koshish hoti hai.
    private static final Object[] STRIPES = new Object[64];
    static {
        for (int i = 0; i < STRIPES.length; i++) STRIPES[i] = new Object();
    }
    private static final ConcurrentHashMap<String, Long> FAIL_UNTIL =
            new ConcurrentHashMap<>();
    private static final long FAIL_TTL_MS = 30_000L;

    private FlutePhotoCache() {}

    private static boolean isPhotoHost(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        return h.equals("i.ytimg.com") || h.endsWith(".ytimg.com")
                || h.endsWith(".googleusercontent.com")
                || h.endsWith(".ggpht.com")
                || h.endsWith(".mzstatic.com")
                || h.endsWith(".dzcdn.net");
    }

    private static String mimeFor(String url, String contentType) {
        if (contentType != null) {
            String ct = contentType.toLowerCase(java.util.Locale.ROOT);
            int semi = ct.indexOf(';');
            if (semi > 0) ct = ct.substring(0, semi).trim();
            if (ct.startsWith("image/")) return ct;
        }
        String u = url.toLowerCase(java.util.Locale.ROOT);
        if (u.contains(".png")) return "image/png";
        if (u.contains(".webp")) return "image/webp";
        if (u.contains(".gif")) return "image/gif";
        if (u.contains(".svg")) return "image/svg+xml";
        return "image/jpeg";
    }

    private static String cacheName(String url) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(url.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static WebResourceResponse response(String mime,
            InputStream body) {
        Map<String, String> headers = new HashMap<>();
        // Lambi cache + CORS: canvas crossOrigin (stats collage)
        // bhi chalega, dobara maang par WebView cache se lega.
        headers.put("Cache-Control", "public, max-age=604800, immutable");
        headers.put("Access-Control-Allow-Origin", "*");
        return new WebResourceResponse(mime, null, 200, "OK",
                headers, body);
    }

    /** shouldInterceptRequest se. Photo na ho / fail ho to
     *  null (WebView ka purana raasta). Kabhi throw nahi. */
    static WebResourceResponse intercept(Context ctx,
            WebResourceRequest request) {
        try {
            if (ctx == null || request == null) return null;
            if (!"GET".equalsIgnoreCase(request.getMethod())) return null;
            Uri uri = request.getUrl();
            if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) {
                return null;
            }
            if (!isPhotoHost(uri.getHost())) return null;
            String url = uri.toString();
            File dir = new File(ctx.getCacheDir(), "flute-photo-cache");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File file = new File(dir, cacheName(url));
            if (file.isFile() && file.length() > 0) {
                // Disk hit: 0 network. lastModified chhu do taaki
                // prune me haal me use hui photo pehle na ude.
                try { file.setLastModified(System.currentTimeMillis()); }
                catch (Throwable ignored) {}
                FluteDataUsage.notePhotoCacheHit(url);
                return response(mimeFor(url, null),
                        new FileInputStream(file));
            }
            synchronized (STRIPES[(url.hashCode() & 0x7fffffff)
                    % STRIPES.length]) {
                // Pehle wala download jeet gaya ho to disk hit.
                if (file.isFile() && file.length() > 0) {
                    FluteDataUsage.notePhotoCacheHit(url);
                    return response(mimeFor(url, null),
                            new FileInputStream(file));
                }
                Long failUntil = FAIL_UNTIL.get(url);
                if (failUntil != null
                        && failUntil > System.currentTimeMillis()) {
                    return null;
                }
                WebResourceResponse r;
                try {
                    r = downloadPhoto(dir, file, url);
                } catch (Throwable t) {
                    r = null;
                }
                if (r == null) {
                    if (FAIL_UNTIL.size() > 512) FAIL_UNTIL.clear();
                    FAIL_UNTIL.put(url,
                            System.currentTimeMillis() + FAIL_TTL_MS);
                } else {
                    FAIL_UNTIL.remove(url);
                }
                return r;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Chunked oversized photo ka pass-through: padha hua
     *  hissa pehle, baaki network stream seedha WebView ko.
     *  Kul wire bytes close/EOF par ek hi baar gine jate hain
     *  (notePhotoWebBytes miss bhi gin-ta hai, do baar nahi).
     *  Connection ki zimmedari ab is stream ki hai — close
     *  par disconnect, downloadPhoto finally me nahi. */
    private static final class PassThroughStream
            extends FilterInputStream {
        private final HttpURLConnection conn;
        private final String url;
        private long totalBytes;
        private boolean noted;

        PassThroughStream(InputStream in, HttpURLConnection conn,
                String url, long alreadyRead) {
            super(in);
            this.conn = conn;
            this.url = url;
            this.totalBytes = alreadyRead;
        }

        private void noteOnce() {
            if (noted) return;
            noted = true;
            FluteDataUsage.notePhotoWebBytes(url, totalBytes);
        }

        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0) totalBytes++;
            else noteOnce();
            return b;
        }

        @Override public int read(byte[] buf, int off, int len)
                throws IOException {
            int n = super.read(buf, off, len);
            if (n > 0) totalBytes += n;
            else if (n < 0) noteOnce();
            return n;
        }

        @Override public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            if (skipped > 0) totalBytes += skipped;
            return skipped;
        }

        @Override public void close() throws IOException {
            try {
                super.close();
            } finally {
                noteOnce();
                conn.disconnect();
            }
        }
    }

    /** Asal download (single-flight lock ke andar chalta hai).
     *  Fail / ajeeb jawab = null, WebView khud lata hai.
     *  Oversized: declared ho to body padhe bina null;
     *  chunked ho to pass-through (upar dekho). */
    private static WebResourceResponse downloadPhoto(
            File dir, File file, String url) throws Exception {
        HttpURLConnection conn =
                (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(10000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("Accept", "image/*");
        boolean handedOff = false;
        try {
            int code = conn.getResponseCode();
            if (code != 200) return null;
            String mime = mimeFor(url, conn.getContentType());
            // 2027-01-02 audit: declared size pehle dekho.
            // 8MB se badi hai to body chhue bina null — sirf
            // headers kharch hue, WebView photo ek hi baar
            // layega. (FAIL_UNTIL 30s tak ye header-check bhi
            // dobara nahi hoga, seedha WebView raasta.)
            if (conn.getContentLength() > MAX_IMAGE_BYTES) {
                return null;
            }
            byte[] bytes;
            InputStream in = conn.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_IMAGE_BYTES) {
                        // Chunked / declared size jhootha nikla:
                        // 8MB kha ke null = WebView pura dobara
                        // layega (double data). Pass-through:
                        // padha hissa + baaki stream WebView ko,
                        // disk par save nahi hoti.
                        handedOff = true;
                        return response(mime, new PassThroughStream(
                                new SequenceInputStream(
                                        new ByteArrayInputStream(
                                                out.toByteArray()),
                                        in),
                                conn, url, out.size()));
                    }
                }
                bytes = out.toByteArray();
            } finally {
                if (!handedOff) {
                    try { in.close(); } catch (Throwable ignored) {}
                }
            }
            if (bytes.length == 0) return null;
            // Asal download bytes — yahi Baaki se nikal kar
            // Photo + host bucket me jate hain.
            FluteDataUsage.notePhotoWebBytes(url, bytes.length);
            try {
                File tmp = new File(dir, file.getName() + ".tmp");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(bytes);
                }
                if (!tmp.renameTo(file)) {
                    // Dusri request pehle jeet gayi ho to wahi
                    // file sahi hai; tmp saaf kar do.
                    try { tmp.delete(); } catch (Throwable ignored) {}
                }
                prune(dir);
            } catch (Throwable ignored) {
                // Disk save fail = photo phir bhi dikhegi.
            }
            return response(mime, new ByteArrayInputStream(bytes));
        } finally {
            // Pass-through me connection stream ke paas hai,
            // uske close par disconnect hoga — yahan kaata to
            // WebView ko aadhi photo milegi.
            if (!handedOff) conn.disconnect();
        }
    }

    /** Cap se upar ho to sabse purani (kam use hui) pehle. */
    private static void prune(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length < PRUNE_FILE_COUNT) {
                long total = 0;
                if (files != null) {
                    for (File f : files) total += f.length();
                }
                if (total <= MAX_BYTES) return;
            }
            Arrays.sort(files, (a, b) -> Long.compare(
                    a.lastModified(), b.lastModified()));
            long total = 0;
            for (File f : files) total += f.length();
            for (File f : files) {
                if (total <= PRUNE_TO_BYTES) break;
                long len = f.length();
                if (f.delete()) total -= len;
            }
        } catch (Throwable ignored) {
        }
    }
}
