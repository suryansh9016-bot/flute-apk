package com.flute.music;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Latest web app, downloaded INTO the phone for offline use
 * (2026-12-22, user: "offline me ek ancient copy chalti hai ...
 * ye hi download ho jaye apk me taki log offline bhi chala paye").
 *
 * Root cause of the ancient offline copy: the only offline shell
 * was assets/www/index.html — a v1.2-era single file frozen in the
 * APK. The current web app was never stored on the phone (the web
 * service worker cannot be relied on inside Android WebView), so
 * offline cold launch either showed the native offline screen or,
 * on "Use offline copy", that ancient UI — on a file:// origin,
 * so even the library/localStorage was a different, empty one.
 *
 * How it works now:
 *  - While online, maybeRefresh() downloads the live shell
 *    (index.html + every same-origin asset it references: hashed
 *    JS/CSS, manifest, icons) into filesDir/webbundle/. The index
 *    hash is checked first, so an unchanged web costs one ~2 KB
 *    fetch; a changed web re-downloads the bundle (~1.7 MB).
 *    Download goes to a temp dir and swaps atomically — a half
 *    download never replaces a working bundle.
 *  - shouldInterceptRequest serves that bundle under the REAL
 *    site origin (https://suryansh9016-bot.github.io/flute/), so
 *    localStorage, library, downloads list and queue are the same
 *    ones the online app uses. ONLY offline, or when the
 *    user/site-failure path forces local — online the intercept
 *    answers NOTHING and the proven network/service-worker path
 *    runs exactly as before this feature existed. (1.8.74 also
 *    served hashed JS/CSS locally while online; first phone
 *    report on that build was a blank homepage, and that online
 *    intercept was the one brand-new surface in the load path —
 *    an intercepted module-script/stylesheet response carries no
 *    server headers, so it is the prime suspect. Offline serving
 *    stays, now with explicit CORS headers, see intercept().)
 *  - Before the first download ever completes (fresh install,
 *    first launch offline), the seed copy bundled in assets/www
 *    (current web build at APK build time, no longer ancient) is
 *    served the same way.
 *  - version.json is NEVER intercepted: the in-app updater must
 *    see it fresh or miss releases. Search/stream APIs are other
 *    origins/paths and are never touched.
 *
 * Flag lifecycle: sForceLocal ON = useBundledCopy() (user tap or
 * site retries exhausted); OFF = loadSite() (Retry / reconnect /
 * fresh launch). sRefreshing ON = maybeRefresh thread start;
 * cleared in its finally on success AND failure. Refresh throttle
 * timestamp lives in SharedPreferences, written only after a
 * completed check, so a killed check retries next launch.
 * sServedLocalShell ON = intercept() served index.html locally
 * (silent offline cold launch — no error, no offline screen, so
 * nothing else knows the page on screen is the offline copy);
 * OFF = loadSite() via clearServedLocalShell(). Reader:
 * MainActivity's connectivity callback — when the network comes
 * back, a silently-offline-served shell reloads from the site,
 * otherwise its home shelves fetched with no network stay empty
 * forever (blank-homepage report, 2026-12-22).
 */
final class FluteWebBundle {

    private static final String SITE_HOST = "suryansh9016-bot.github.io";
    private static final String SITE_PATH = "/flute/";
    private static final String SITE_URL = "https://" + SITE_HOST + SITE_PATH;
    private static final String PREFS = "flute_web_bundle";
    private static final String KEY_LAST_CHECK_MS = "last_check_ms";
    private static final String KEY_INDEX_HASH = "index_hash";
    private static final String KEY_INDEX_ETAG = "index_etag";
    private static final String KEY_BUNDLE_NOTES = "bundle_notes";
    /** Re-check the live index at most this often — throttle
     *  persisted hai (last_check_ms), isliye fresh launch bhi
     *  30m ke andar dobara fetch nahi karta jab bundle maujood
     *  ho; ETag 304 uske baad body bytes bhi bacha deta hai. */
    private static final long CHECK_THROTTLE_MS = 30L * 60L * 1000L;
    private static final int MAX_FILE_BYTES = 6 * 1024 * 1024;
    private static final int MAX_TOTAL_BYTES = 10 * 1024 * 1024;
    private static final Pattern REF_PATTERN =
            Pattern.compile("(?:src|href)=\"(/flute/[^\"]+)\"");

    private static final AtomicBoolean sRefreshing = new AtomicBoolean(false);
    private static volatile boolean sForceLocal = false;
    private static volatile boolean sServedLocalShell = false;
    private static volatile long sLastCheckThisProcessMs = 0L;
    private static volatile boolean sLoggedOfflineServe = false;

    private FluteWebBundle() {}

    static void setForceLocal(boolean force) {
        sForceLocal = force;
        if (force) sLoggedOfflineServe = false;
    }

    static boolean isForceLocal() {
        return sForceLocal;
    }

    /** True while the page on screen is a locally served shell
     *  (see flag lifecycle in the class doc). */
    static boolean servedLocalShell() {
        return sServedLocalShell;
    }

    static void clearServedLocalShell() {
        sServedLocalShell = false;
    }

    // ---------------------------------------------------------------
    // Download / refresh
    // ---------------------------------------------------------------

    /**
     * Background check: fetch the live index, and if it changed
     * since the stored bundle, download the whole shell. Safe to
     * call from any thread, any number of times — single-flight
     * and throttled inside. Never blocks the caller.
     */
    static void maybeRefresh(Context ctx) {
        if (ctx == null) return;
        long now = System.currentTimeMillis();
        if (now - sLastCheckThisProcessMs < CHECK_THROTTLE_MS
                && bundleDir(ctx).isDirectory()) {
            return;
        }
        // Persisted throttle (2026-12-24 data audit): pehle har
        // process start bina shart index fetch karta tha, jabki
        // last_check prefs me likha ja raha tha par padha nahi.
        // Ab wahi 30m throttle process ke paar bhi lagta hai —
        // offline bundle zyada se zyada 30m purana reh sakta
        // hai, online raasta (network/SW) isse chhuta hi nahi.
        // Bundle hi na ho to check hamesha chalega (pehla
        // download late na ho). Clock peeche gaya ho (last
        // check future me) to throttle nahi lagta.
        try {
            long lastCheck = ctx.getSharedPreferences(PREFS,
                    Context.MODE_PRIVATE).getLong(KEY_LAST_CHECK_MS, 0L);
            if (lastCheck > 0L && lastCheck <= now
                    && now - lastCheck < CHECK_THROTTLE_MS
                    && bundleDir(ctx).isDirectory()) {
                return;
            }
        } catch (Throwable ignored) {
        }
        if (!isOnline(ctx)) return;
        if (!sRefreshing.compareAndSet(false, true)) return;
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                refreshNow(app);
            } catch (Throwable t) {
                DiagnosticsLog.log("WEB", "offline bundle refresh failed: " + t);
            } finally {
                sRefreshing.set(false);
            }
        }, "Flute-WebBundle").start();
    }

    private static void refreshNow(Context ctx) throws Exception {
        android.content.SharedPreferences prefs =
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // ETag conditional fetch (2026-12-24 data audit): bundle
        // maujood ho aur pichla ETag rakha ho to If-None-Match
        // bhejo — index na badla ho to server 304 deta hai, body
        // bytes zero. Hash check neeche backup ke roop me waisa
        // hi hai (ETag na mile / server na de to purana raasta).
        String knownEtag = prefs.getString(KEY_INDEX_ETAG, "");
        boolean haveBundle = bundleDir(ctx).isDirectory()
                && !prefs.getString(KEY_INDEX_HASH, "").isEmpty();
        IndexFetch fetched = fetchIndex(
                haveBundle && knownEtag != null && !knownEtag.isEmpty()
                        ? knownEtag : null);
        if (fetched == null) return;
        sLastCheckThisProcessMs = System.currentTimeMillis();
        if (fetched.notModified) {
            prefs.edit().putLong(KEY_LAST_CHECK_MS,
                    sLastCheckThisProcessMs).apply();
            return; // 304 — index wahi, body aaya hi nahi
        }
        byte[] index = fetched.body;
        if (index == null || index.length == 0) return;
        String hash = sha256Hex(index);
        if (hash.equals(prefs.getString(KEY_INDEX_HASH, ""))
                && bundleDir(ctx).isDirectory()) {
            // Hash wahi: naya ETag (agar aaya) rakh lo taaki
            // agli baar 304 mile, bundle dobara nahi utrega.
            android.content.SharedPreferences.Editor ed = prefs.edit()
                    .putLong(KEY_LAST_CHECK_MS, sLastCheckThisProcessMs);
            if (fetched.etag != null && !fetched.etag.isEmpty()) {
                ed.putString(KEY_INDEX_ETAG, fetched.etag);
            }
            ed.apply();
            return; // already the latest — one small fetch was the whole cost
        }

        // Every same-origin file the shell references.
        String html = new String(index, StandardCharsets.UTF_8);
        Set<String> refs = new LinkedHashSet<>();
        Matcher m = REF_PATTERN.matcher(html);
        while (m.find()) refs.add(m.group(1));
        // Shell extras the page asks for at runtime.
        refs.add("/flute/manifest.json");
        refs.add("/flute/icon-192.png");
        refs.add("/flute/icon-512.png");
        refs.add("/flute/favicon.svg");
        refs.add("/flute/sw.js");

        File tmp = new File(ctx.getFilesDir(), "webbundle.tmp");
        deleteRecursively(tmp);
        if (!tmp.mkdirs()) return;
        int total = index.length;
        writeFile(new File(tmp, "index.html"), index);
        boolean haveJs = false;
        boolean haveCss = false;
        for (String ref : refs) {
            String rel = ref.substring(SITE_PATH.length());
            if (rel.isEmpty() || rel.contains("..")) continue;
            byte[] body = fetch("https://" + SITE_HOST + ref);
            if (body == null || body.length == 0) {
                // A missing icon must not kill the bundle; a missing
                // JS/CSS bundle must — that shell would open blank.
                if (rel.endsWith(".js") || rel.endsWith(".css")) {
                    DiagnosticsLog.log("WEB", "offline bundle aborted — "
                            + rel + " download failed, old bundle kept");
                    deleteRecursively(tmp);
                    return;
                }
                continue;
            }
            total += body.length;
            if (total > MAX_TOTAL_BYTES) {
                DiagnosticsLog.log("WEB", "offline bundle aborted — too big ("
                        + total + " bytes), old bundle kept");
                deleteRecursively(tmp);
                return;
            }
            File out = new File(tmp, rel);
            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            writeFile(out, body);
            if (rel.endsWith(".js")) haveJs = true;
            if (rel.endsWith(".css")) haveCss = true;
        }
        if (!haveJs || !haveCss) {
            DiagnosticsLog.log("WEB", "offline bundle aborted — index references "
                    + "no JS/CSS, old bundle kept");
            deleteRecursively(tmp);
            return;
        }

        // Lightweight code-split (2026-12-24): lazy page +
        // Firebase chunk index.html me referenced nahi hote —
        // unke naam main JS ke andar likhe hote hain. Offline
        // bundle me woh na hon to offline Search/Library/auth
        // chunk-load fail karega. BFS: downloaded JS scan karo,
        // jo assets/*.js naam mile aur disk par na ho, woh bhi
        // download karo (bounded: wahi MAX_TOTAL_BYTES cap).
        // Chunk fail = bundle abort, purana bundle rehta hai
        // (aadha naya shell offline blank se bura hai).
        try {
            Pattern chunkPat = Pattern.compile(
                    "([A-Za-z0-9_.-]+\\.js)");
            java.util.ArrayDeque<File> scanQueue =
                    new java.util.ArrayDeque<>();
            File assetsTmp = new File(tmp, "assets");
            File[] seedJs = assetsTmp.listFiles(
                    (d, name) -> name.endsWith(".js"));
            if (seedJs != null) {
                for (File f : seedJs) scanQueue.add(f);
            }
            Set<String> scanned = new LinkedHashSet<>();
            while (!scanQueue.isEmpty()) {
                File jsFile = scanQueue.poll();
                if (jsFile == null
                        || !scanned.add(jsFile.getName())) continue;
                String jsText = new String(
                        java.nio.file.Files.readAllBytes(
                                jsFile.toPath()),
                        StandardCharsets.UTF_8);
                Matcher cm = chunkPat.matcher(jsText);
                while (cm.find()) {
                    String name = cm.group(1);
                    // Sirf hashed chunk naam: chhote tukde
                    // (a.js, sw.js, version.js) asal file nahi.
                    if (name.length() < 12
                            || !name.contains("-")) continue;
                    File out = new File(assetsTmp, name);
                    if (out.exists()) continue;
                    byte[] body = fetch("https://" + SITE_HOST
                            + SITE_PATH + "assets/" + name);
                    if (body == null || body.length == 0) {
                        DiagnosticsLog.log("WEB",
                                "offline bundle aborted — chunk "
                                + name + " download failed, "
                                + "old bundle kept");
                        deleteRecursively(tmp);
                        return;
                    }
                    total += body.length;
                    if (total > MAX_TOTAL_BYTES) {
                        DiagnosticsLog.log("WEB",
                                "offline bundle aborted — too big ("
                                + total + " bytes), old bundle kept");
                        deleteRecursively(tmp);
                        return;
                    }
                    writeFile(out, body);
                    scanQueue.add(out);
                }
            }
        } catch (Exception chunkErr) {
            DiagnosticsLog.log("WEB",
                    "offline bundle chunk scan failed: "
                    + chunkErr + " — old bundle kept");
            deleteRecursively(tmp);
            return;
        }

        // Atomic swap: old bundle stays live until the new one is
        // complete on disk.
        File live = bundleDir(ctx);
        File old = new File(ctx.getFilesDir(), "webbundle.old");
        deleteRecursively(old);
        if (live.exists()) live.renameTo(old);
        if (!tmp.renameTo(live)) {
            // Roll back rather than leave no bundle at all.
            if (old.exists()) old.renameTo(live);
            deleteRecursively(tmp);
            return;
        }
        deleteRecursively(old);

        String notes = "";
        try {
            byte[] v = fetch(SITE_URL + "version.json");
            if (v != null) {
                Matcher nm = Pattern.compile("\"notes\"\\s*:\\s*\"([^\"]*)\"")
                        .matcher(new String(v, StandardCharsets.UTF_8));
                if (nm.find()) notes = nm.group(1);
            }
        } catch (Throwable ignored) {
        }
        android.content.SharedPreferences.Editor doneEd = prefs.edit()
                .putString(KEY_INDEX_HASH, hash)
                .putString(KEY_BUNDLE_NOTES, notes)
                .putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis());
        if (fetched.etag != null && !fetched.etag.isEmpty()) {
            doneEd.putString(KEY_INDEX_ETAG, fetched.etag);
        } else {
            doneEd.remove(KEY_INDEX_ETAG);
        }
        doneEd.apply();
        DiagnosticsLog.log("WEB", "offline bundle downloaded — latest web "
                + (notes.isEmpty() ? "" : "(" + notes + ") ")
                + total + " bytes, offline ab yehi chalega");
    }

    // ---------------------------------------------------------------
    // Serving
    // ---------------------------------------------------------------

    /**
     * Serve the stored shell for site-origin requests ONLY when
     * offline or forced local. Online this returns null for
     * everything — hashed assets included — so the network +
     * service-worker path that worked before 1.8.74 is untouched
     * (see class doc: blank homepage on the first 1.8.74 phone
     * report, online intercept was the new surface). Returns null
     * to let the WebView use the network.
     */
    static WebResourceResponse intercept(Context ctx, WebResourceRequest request) {
        try {
            if (ctx == null || request == null) return null;
            if (!"GET".equalsIgnoreCase(request.getMethod())) return null;
            Uri uri = request.getUrl();
            if (uri == null || !SITE_HOST.equals(uri.getHost())) return null;
            String path = uri.getPath();
            if (path == null || !path.startsWith(SITE_PATH)) return null;
            String rel = path.substring(SITE_PATH.length());
            if (rel.isEmpty() || rel.equals("index.html")) rel = "index.html";
            // Updater + APK downloads must always hit the network.
            if (rel.equals("version.json") || rel.endsWith(".apk")) return null;
            if (rel.contains("..")) return null;

            boolean local = sForceLocal || !isOnline(ctx);
            if (!local) return null;

            // SPA deep link offline (/flute/queue, 404.html): the
            // shell itself is the answer, same as Pages' redirect.
            if (rel.equals("404.html") || !rel.contains(".")) {
                rel = "index.html";
            }
            byte[] body = readBundleFile(ctx, rel);
            if (body == null) return null;
            if (rel.equals("index.html")) sServedLocalShell = true;
            if (!sLoggedOfflineServe) {
                sLoggedOfflineServe = true;
                String notes = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getString(KEY_BUNDLE_NOTES, "");
                DiagnosticsLog.log("WEB", "offline — phone me download ki hui "
                        + "latest copy chal rahi hai"
                        + (notes.isEmpty() ? " (seed copy)" : " (" + notes + ")"));
            }
            // The shell's JS/CSS are <script type="module" crossorigin>
            // and <link crossorigin> — CORS-mode requests. A bare
            // WebResourceResponse has NO headers, and WebView can
            // refuse such a response for a CORS-mode module/style
            // load (blank root, black page) even same-origin; the
            // real server (GitHub Pages) sends Access-Control-Allow-
            // Origin, so the local copy must too. Same header
            // AndroidX WebViewAssetLoader sets for exactly this.
            // Charset only for text types — "UTF-8" on a PNG is
            // meaningless and some WebViews dislike it.
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Access-Control-Allow-Methods", "GET");
            headers.put("Cache-Control", "no-cache");
            String mime = mimeFor(rel);
            String encoding = (mime.startsWith("text/")
                    || mime.equals("application/json")
                    || mime.equals("image/svg+xml")) ? "UTF-8" : null;
            return new WebResourceResponse(mime, encoding, 200, "OK",
                    headers, new ByteArrayInputStream(body));
        } catch (Throwable t) {
            return null; // never break a load over the offline shell
        }
    }

    /** Downloaded bundle first, APK seed copy (assets/www) second. */
    private static byte[] readBundleFile(Context ctx, String rel) {
        File f = new File(bundleDir(ctx), rel);
        if (f.isFile()) {
            try (InputStream in = new FileInputStream(f)) {
                return readAll(in, MAX_FILE_BYTES);
            } catch (Throwable ignored) {
            }
        }
        try (InputStream in = ctx.getAssets().open("www/" + rel)) {
            return readAll(in, MAX_FILE_BYTES);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** APK update par downloaded bundle invalidate (2026-12-23
     *  "kuch change nahi dikha"): purane APK ka download kiya
     *  web bundle naye APK ke seed ko shadow kar deta tha —
     *  readBundleFile downloaded pehle padhta hai. Update ke
     *  baad seed (naya web) jeete, fir maybeRefresh live web
     *  dobara download karega. Web-first: live > seed > purana
     *  downloaded, kabhi ulta nahi. */
    static void invalidateDownloadedBundle(Context ctx) {
        try {
            deleteRecursively(bundleDir(ctx));
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().remove(KEY_INDEX_HASH).remove(KEY_BUNDLE_NOTES)
                    .remove(KEY_LAST_CHECK_MS).remove(KEY_INDEX_ETAG).apply();
            sLastCheckThisProcessMs = 0L;
            DiagnosticsLog.log("WEB",
                    "APK update — purana downloaded web bundle saaf, seed/live jeetega");
        } catch (Throwable ignored) {
        }
    }

    static boolean hasLocalShell(Context ctx) {
        if (new File(bundleDir(ctx), "index.html").isFile()) return true;
        try (InputStream in = ctx.getAssets().open("www/index.html")) {
            return in.available() > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------

    private static File bundleDir(Context ctx) {
        return new File(ctx.getFilesDir(), "webbundle");
    }

    static boolean isOnline(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true; // unknown — let network decide
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            // Hunt 2026-12-23: INTERNET capability alone is true on
            // a captive-portal Wi-Fi (hotel/airport login page), so
            // the intercept stayed out and the shell load failed
            // into retries instead of serving the offline copy.
            // A captive portal is not usable internet for the site.
            return caps != null
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && !caps.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
        } catch (Throwable t) {
            return true;
        }
    }

    /** Index fetch ka natija: 304 (notModified, body null) ya
     *  200 body + server ka ETag (ho to). */
    private static final class IndexFetch {
        final boolean notModified;
        final byte[] body;
        final String etag;
        IndexFetch(boolean notModified, byte[] body, String etag) {
            this.notModified = notModified;
            this.body = body;
            this.etag = etag;
        }
    }

    /** Index ke liye conditional GET. ifNoneMatch null = aam
     *  fetch. Fail par null (purana bundle waisa hi chalta hai,
     *  throttle stamp nahi lagta taaki agli baar phir try ho). */
    private static IndexFetch fetchIndex(String ifNoneMatch) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(SITE_URL + "index.html")
                    .openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            conn.setUseCaches(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            if (ifNoneMatch != null && !ifNoneMatch.isEmpty()) {
                conn.setRequestProperty("If-None-Match", ifNoneMatch);
            }
            int code = conn.getResponseCode();
            if (code == 304) {
                return new IndexFetch(true, null, ifNoneMatch);
            }
            if (code != 200) return null;
            String etag = conn.getHeaderField("ETag");
            try (InputStream in = conn.getInputStream()) {
                byte[] body = readAll(in, MAX_FILE_BYTES);
                if (body == null) return null;
                FluteDataUsage.noteBundleBytes(body.length);
                FluteDataUsage.noteHostBytes("github.io", body.length);
                return new IndexFetch(false, body, etag);
            }
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] fetch(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            conn.setUseCaches(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            if (conn.getResponseCode() != 200) return null;
            try (InputStream in = conn.getInputStream()) {
                byte[] body = readAll(in, MAX_FILE_BYTES);
                if (body != null) {
                    FluteDataUsage.noteBundleBytes(body.length);
                FluteDataUsage.noteHostBytes("github.io", body.length);
                }
                return body;
            }
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream in, int cap) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > cap) return null;
        }
        return out.toByteArray();
    }

    private static void writeFile(File f, byte[] body) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(body);
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursively(k);
        f.delete();
    }

    private static String sha256Hex(byte[] body) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String mimeFor(String rel) {
        if (rel.endsWith(".html")) return "text/html";
        if (rel.endsWith(".js")) return "text/javascript";
        if (rel.endsWith(".css")) return "text/css";
        if (rel.endsWith(".json")) return "application/json";
        if (rel.endsWith(".png")) return "image/png";
        if (rel.endsWith(".svg")) return "image/svg+xml";
        if (rel.endsWith(".jpg") || rel.endsWith(".jpeg")) return "image/jpeg";
        if (rel.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }
}
