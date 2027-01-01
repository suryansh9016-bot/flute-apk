package com.flute.music;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.TrafficStats;
import android.os.Process;

import org.json.JSONObject;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;

/**
 * Data-usage diagnostics counters (2026-12-24 data audit).
 *
 * Sachhe number jahan nap sakte hain, wahi gine jate hain:
 *  - appRx/appTx: TrafficStats uid bytes (poori app, WebView
 *    samet), session delta = ab - process-start baseline. Ye
 *    asal network bytes hain, andaaz nahi.
 *  - precacheBytes/downloadBytes: CacheWriter ProgressListener
 *    ka newBytesCached — disk par naye aaye bytes (pehle se
 *    cached spans dobara nahi gine jate).
 *  - artworkBytes: sirf wahan jahan download bytes haath me
 *    hain (EngagementNotifications cover fetch). Notification
 *    artwork Media3 bitmap loader ke andar aata hai, uske bytes
 *    bahar nahi milte — uske liye artworkLoads ginti hai, web
 *    us par andaaz label karega.
 *  - extractionCount: resolver extraction jobs (joined waiters
 *    ek hi job; InnerTube+NewPipe race bhi ek job).
 *  - songsStarted: native player par asal shuru hue gaane
 *    (transition AUTO/SEEK/REPEAT ya isPlaying par naya item;
 *    ek hi gaana resume dobara nahi gina jata). Web-engine
 *    mode ke gaane isme nahi aate.
 *
 * Session = process. init() FluteApplication.onCreate se ek
 * baar; dobara call no-op (baseline kabhi reset nahi hota,
 * warna session delta jhootha chhota dikhega). Counters
 * process ke saath marte hain — web sessionStartMs dekh kar
 * samjhega ki ginti kab se hai.
 */
final class FluteDataUsage {

    private static volatile long sSessionStartMs = 0L;
    private static volatile long sBaselineRx = TrafficStats.UNSUPPORTED;
    private static volatile long sBaselineTx = TrafficStats.UNSUPPORTED;
    private static volatile Context sAppContext = null;

    private static final AtomicLong sPrecacheBytes = new AtomicLong();
    private static final AtomicLong sDownloadBytes = new AtomicLong();
    private static final AtomicLong sArtworkBytes = new AtomicLong();
    private static final AtomicLong sArtworkLoads = new AtomicLong();
    private static final AtomicLong sExtractionCount = new AtomicLong();
    private static final AtomicLong sAudioBytes = new AtomicLong();
    private static final AtomicLong sExtractionBytes = new AtomicLong();
    private static final AtomicLong sSongsStarted = new AtomicLong();
    // Baaki-32MB tracking (2026-12-25): pehle sirf audio/precache/
    // NewPipe-extraction gine jate the, isliye InnerTube /player,
    // radio/search/browse, bundle download aur WebView ka saara
    // traffic (Firestore/photo/search/bundle) "Baaki" me girta
    // tha. Ab har native HTTP leg apni category me ginta hai.
    // JSON/HTML legs wire bytes ginte hain (openWire —
    // caller Accept-Encoding: gzip bhejta hai, body yahin
    // khulta hai), isliye breakdown ka jod TrafficStats
    // total ke andar rehta hai (2026-12-28, pehle
    // decompressed ginne se radio 378% dikha tha).
    private static final AtomicLong sExtractionInnerTubeBytes = new AtomicLong();
    private static final AtomicLong sExtractionInnerTubeCount = new AtomicLong();
    private static final AtomicLong sExtractionNewPipeBytes = new AtomicLong();
    private static final AtomicLong sExtractionNewPipeCount = new AtomicLong();
    private static final AtomicLong sSearchHomeBytes = new AtomicLong();
    private static final AtomicLong sSearchHomeCount = new AtomicLong();
    private static final AtomicLong sRadioBytes = new AtomicLong();
    private static final AtomicLong sRadioCount = new AtomicLong();
    private static final AtomicLong sBundleBytes = new AtomicLong();
    private static final AtomicLong sBundleCount = new AtomicLong();
    private static final AtomicLong sVisitorBytes = new AtomicLong();
    private static final AtomicLong sOtherNativeBytes = new AtomicLong();
    // WebView request GINTI (bytes nahi milte intercept par):
    // kaunsi category kitni baar network ki taraf gayi, yehi
    // Baaki ka suraag hai. Category index neeche wale naam.
    private static final String[] WEBVIEW_CATS = {
        "audio", "photo", "searchHome", "extraction", "iframe",
        "sync", "bundle", "other"
    };
    private static final AtomicLong[] sWebViewRequests = new AtomicLong[WEBVIEW_CATS.length];
    static {
        for (int i = 0; i < sWebViewRequests.length; i++) {
            sWebViewRequests[i] = new AtomicLong();
        }
    }
    // Host/domain-wise hisaab (2026-12-30, Baaki 34MB): category
    // se pata nahi chalta tha data kis URL par gaya. Ab har
    // native leg + WebView photo intercept apne host bucket me
    // wire bytes ginta hai; WebView request ginti bhi host se.
    // Agle log me Baaki ka naam seedha dikhega: ytimg /
    // googleusercontent / mzstatic photo, googlevideo audio,
    // youtube extraction/search, github bundle, firestore sync.
    static final String[] HOST_BUCKETS = {
        "ytimg", "googleusercontent", "mzstatic", "googlevideo",
        "youtube", "github", "firestore", "itunes", "spotify",
        "other-host"
    };
    private static final AtomicLong[] sHostBytes = new AtomicLong[HOST_BUCKETS.length];
    private static final AtomicLong[] sHostCounts = new AtomicLong[HOST_BUCKETS.length];
    private static final AtomicLong[] sHostCacheHits = new AtomicLong[HOST_BUCKETS.length];
    static {
        for (int i = 0; i < HOST_BUCKETS.length; i++) {
            sHostBytes[i] = new AtomicLong();
            sHostCounts[i] = new AtomicLong();
            sHostCacheHits[i] = new AtomicLong();
        }
    }
    // WebView photo bytes jo FlutePhotoCache intercept par asal
    // download hue (disk hit = 0 network, alag ginti). Pehle
    // 114 photo ka size 0 gina jata tha (cross-origin
    // transferSize chhupa), saara Baaki me girta tha.
    private static final AtomicLong sPhotoWebBytes = new AtomicLong();
    private static final AtomicLong sPhotoCacheHits = new AtomicLong();
    private static final AtomicLong sPhotoCacheMisses = new AtomicLong();
    // Iframe video hisaab (2026-12-30): Chromium iframe ke andar
    // googlevideo stream karta hai, bytes kisi counter me nahi
    // aate, TrafficStats me aate hain = Baaki. Iframe kitni der
    // chala ye gin lo, web bacha hissa iframe line ko naam dega.
    private static final AtomicLong sIframeActiveMs = new AtomicLong();
    private static final AtomicLong sIframeSessions = new AtomicLong();
    private static volatile long sIframeSinceMs = 0L;
    static synchronized void noteIframeActive(boolean active) {
        long now = System.currentTimeMillis();
        if (active && sIframeSinceMs == 0L) {
            sIframeSinceMs = now; sIframeSessions.incrementAndGet();
        } else if (!active && sIframeSinceMs != 0L) {
            sIframeActiveMs.addAndGet(Math.max(0L, now - sIframeSinceMs));
            sIframeSinceMs = 0L;
        }
    }
    static long iframeActiveMsNow() {
        long v = sIframeActiveMs.get();
        if (sIframeSinceMs != 0L) v += Math.max(0L, System.currentTimeMillis() - sIframeSinceMs);
        return v;
    }

    /** URL/host -> bucket index. Kabhi throw nahi. */
    static int hostBucketIndex(String urlOrHost) {
        try {
            String u = urlOrHost == null ? ""
                    : urlOrHost.toLowerCase(java.util.Locale.ROOT);
            if (u.contains("ytimg.com")) return 0;
            if (u.contains("googleusercontent.com")
                    || u.contains("ggpht.com")) return 1;
            if (u.contains("mzstatic.com")) return 2;
            if (u.contains("googlevideo.com")
                    || u.contains("/videoplayback")) return 3;
            if (u.contains("youtube.com") || u.contains("youtubei")
                    || u.contains("youtu.be")) return 4;
            if (u.contains("github.io")
                    || u.contains("githubusercontent.com")) return 5;
            if (u.contains("firestore.googleapis.com")
                    || u.contains("firebaseio.com")
                    || u.contains("identitytoolkit.googleapis.com")
                    || u.contains("securetoken.googleapis.com")) return 6;
            if (u.contains("itunes.apple.com")
                    || u.contains("mzstatic")) return 7;
            if (u.contains("spotify.com")
                    || u.contains("scdn.co")) return 8;
            return 9;
        } catch (Throwable ignored) {
            return 9;
        }
    }

    /** Ek native leg ke wire bytes host bucket me. */
    static void noteHostBytes(String urlOrHost, long bytes) {
        if (bytes <= 0) return;
        int i = hostBucketIndex(urlOrHost);
        sHostBytes[i].addAndGet(bytes);
        sHostCounts[i].incrementAndGet();
    }

    /** Audio upstream jaise per-read ginne walo ke liye:
     *  count badhaye bina sirf bytes (request ginti open par). */
    static void noteHostBytesOnly(int bucket, long bytes) {
        if (bytes <= 0 || bucket < 0
                || bucket >= HOST_BUCKETS.length) return;
        sHostBytes[bucket].addAndGet(bytes);
    }

    static void noteHostRequest(String urlOrHost) {
        sHostCounts[hostBucketIndex(urlOrHost)].incrementAndGet();
    }

    static void noteHostCacheHit(String urlOrHost) {
        sHostCacheHits[hostBucketIndex(urlOrHost)].incrementAndGet();
    }

    /** WebView photo asal download (intercept miss). */
    static void notePhotoWebBytes(String url, long bytes) {
        if (bytes > 0) sPhotoWebBytes.addAndGet(bytes);
        sPhotoCacheMisses.incrementAndGet();
        // Request ginti noteWebViewRequest pehle hi kar chuka.
        noteHostBytesOnly(hostBucketIndex(url), bytes);
    }

    static void notePhotoCacheHit(String url) {
        sPhotoCacheHits.incrementAndGet();
        noteHostCacheHit(url);
    }

    // Ek hi gaana transition + isPlaying dono se na gina jaye:
    // aakhri gina mediaId yaad rakho. REPEAT (repeat-one restart)
    // force=true se phir gina jata hai — wo asal me naya start hai.
    private static String sLastCountedSongId = "";

    private FluteDataUsage() {}

    // Sachha hisaab (2026-12-28): JSON/HTML body pehle
    // DECOMPRESSED gina jata tha (transparent gzip) — radio
    // breakdown kul data ka 378% dikha. Ab caller khud
    // "Accept-Encoding: gzip" bhejta hai (transparent gzip
    // band), body yahan khulta hai aur counter me sirf
    // wire par aaye compressed bytes jate hain. Gzip na
    // mile to counting stream wahi bytes ginta hai jo aaye.
    static final class WireReader {
        final InputStream stream;
        private final CountingStream counting;
        WireReader(InputStream stream, CountingStream counting) {
            this.stream = stream;
            this.counting = counting;
        }
        long wireBytes() { return counting.count; }
    }
    private static final class CountingStream extends FilterInputStream {
        long count = 0;
        CountingStream(InputStream in) { super(in); }
        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count++;
            return b;
        }
        @Override public int read(byte[] buf, int off, int len)
                throws IOException {
            int n = super.read(buf, off, len);
            if (n > 0) count += n;
            return n;
        }
    }
    /** conn par Accept-Encoding: gzip pehle se set ho to
     *  Content-Encoding dekh kar gunzip; warna stream waisa
     *  hi (transparent gzip pehle hi khol chuka hoga). */
    static WireReader openWire(HttpURLConnection conn, InputStream raw)
            throws IOException {
        CountingStream counting = new CountingStream(raw);
        String enc = conn == null ? null : conn.getContentEncoding();
        InputStream stream = enc != null
                && enc.toLowerCase(java.util.Locale.ROOT).contains("gzip")
                ? new GZIPInputStream(counting) : counting;
        return new WireReader(stream, counting);
    }

    /** Process start par ek baar. Baseline yahi pakda jata hai. */
    static synchronized void init(Context ctx) {
        try {
            if (ctx != null && sAppContext == null) {
                sAppContext = ctx.getApplicationContext();
            }
            if (sSessionStartMs != 0L) return;
            sSessionStartMs = System.currentTimeMillis();
            int uid = Process.myUid();
            sBaselineRx = TrafficStats.getUidRxBytes(uid);
            sBaselineTx = TrafficStats.getUidTxBytes(uid);
        } catch (Throwable ignored) {
            if (sSessionStartMs == 0L) {
                sSessionStartMs = System.currentTimeMillis();
            }
        }
    }

    /** Metered network? (mobile data / metered Wi-Fi hotspot).
     *  Pata na chale to false — purana raasta chale, precache
     *  galti se band na ho. ACCESS_NETWORK_STATE pehle se hai. */
    static boolean isMetered(Context ctx) {
        try {
            Context c = ctx != null ? ctx : sAppContext;
            if (c == null) return false;
            ConnectivityManager cm = (ConnectivityManager)
                    c.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void notePrecacheBytes(long bytes) {
        if (bytes > 0) sPrecacheBytes.addAndGet(bytes);
    }

    static void noteDownloadBytes(long bytes) {
        if (bytes > 0) sDownloadBytes.addAndGet(bytes);
    }

    static void noteArtworkBytes(long bytes) {
        if (bytes > 0) sArtworkBytes.addAndGet(bytes);
    }

    static void noteArtworkLoad() {
        sArtworkLoads.incrementAndGet();
    }

    static void noteExtraction() {
        sExtractionCount.incrementAndGet();
    }

    /** Playback network audio bytes (CacheDataSource upstream
     *  read gin-ti; disk se baja hissa nahi gina — ye asal
     *  network audio hai, precache writer alag counter me). */
    static void noteAudioBytes(long bytes) {
        if (bytes > 0) sAudioBytes.addAndGet(bytes);
    }

    /** Extraction jawab bytes (NewPipe downloader body). */
    static void noteExtractionBytes(long bytes) {
        if (bytes > 0) sExtractionBytes.addAndGet(bytes);
    }

    /** InnerTube /player jawab bytes — pehle ye gina hi nahi
     *  jata tha, Baaki me girta tha (har urgent extraction me
     *  VR+IOS dono ke /player jawab). extractionBytes kul me
     *  bhi judta hai taaki purana web sahi kul dikhaye. */
    static void noteExtractionInnerTubeBytes(long bytes) {
        if (bytes <= 0) return;
        sExtractionInnerTubeBytes.addAndGet(bytes);
        sExtractionInnerTubeCount.incrementAndGet();
        sExtractionBytes.addAndGet(bytes);
    }

    /** NewPipe downloader ek request: bytes + ginti alag, taaki
     *  per-job page size nikal sake (9.22MB / kitne job). */
    static void noteExtractionNewPipeRequest(long bytes) {
        if (bytes > 0) {
            sExtractionNewPipeBytes.addAndGet(bytes);
            sExtractionBytes.addAndGet(bytes);
        }
        sExtractionNewPipeCount.incrementAndGet();
    }

    /** Search/browse/artist/album + iTunes/Deezer/Last.fm type
     *  native JSON legs. */
    static void noteSearchHomeBytes(long bytes) {
        if (bytes <= 0) return;
        sSearchHomeBytes.addAndGet(bytes);
        sSearchHomeCount.incrementAndGet();
    }

    /** Radio /next (similar/refill) — searchHome se alag, kyunki
     *  har gaane par refill yahi kharch karta hai. */
    static void noteRadioBytes(long bytes) {
        if (bytes <= 0) return;
        sRadioBytes.addAndGet(bytes);
        sRadioCount.incrementAndGet();
    }

    /** Offline web bundle download (FluteWebBundle) — WebView
     *  ke bundle load se ALAG duplicate download hai. */
    static void noteBundleBytes(long bytes) {
        if (bytes <= 0) return;
        sBundleBytes.addAndGet(bytes);
        sBundleCount.incrementAndGet();
    }

    /** visitorData scrape (music.youtube.com homepage HTML). */
    static void noteVisitorBytes(long bytes) {
        if (bytes > 0) sVisitorBytes.addAndGet(bytes);
    }

    /** Baaki native HTTP jo upar ki category me nahi aata. */
    static void noteOtherNativeBytes(long bytes) {
        if (bytes > 0) sOtherNativeBytes.addAndGet(bytes);
    }

    /** WebView ki har request ki category ginti. Bytes intercept
     *  par nahi milte (return null = WebView khud lata hai);
     *  ginti hi batati hai Baaki kis taraf gaya. Kabhi throw
     *  nahi, koi log nahi (har request par chalta hai). */
    static void noteWebViewRequest(String url) {
        try {
            if (url == null || url.isEmpty()) return;
            String u = url.toLowerCase(java.util.Locale.ROOT);
            int idx;
            if (u.contains("googlevideo.com") || u.contains("/videoplayback")) idx = 4; // iframe video
            else if (u.contains("firestore.googleapis.com")
                    || u.contains("firebaseio.com")
                    || u.contains("identitytoolkit.googleapis.com")
                    || u.contains("securetoken.googleapis.com")) idx = 5;
            // iframe_api sirf API script hai (har boot preload),
            // video nahi — iframe ginti me gaya to bina iframe
            // chale poora Baaki iframe ban jata tha. Other me jayega.
            else if (u.contains("youtube.com/iframe_api")
                    || u.contains("www-widgetapi")) idx = 7;
            else if (u.contains("youtube.com/embed")
                    || u.contains("youtube-nocookie.com/embed")) idx = 4;
            else if (u.contains("youtubei/v1/player")) idx = 3;
            else if (u.contains("i.ytimg.com")
                    || u.contains("googleusercontent.com")
                    || u.contains("ggpht.com")
                    || u.contains("mzstatic.com")
                    || u.contains("dzcdn.net")
                    || u.endsWith(".jpg") || u.endsWith(".jpeg")
                    || u.endsWith(".png") || u.endsWith(".webp")) idx = 1;
            else if (u.contains("suryansh9016-bot.github.io")) idx = 6;
            else if (u.contains("itunes.apple.com")
                    || u.contains("youtubei/v1/")
                    || u.contains("lrclib.net")
                    || u.contains("lyrics.ovh")
                    || u.contains("deezer.com")
                    || u.contains("lastfm")) idx = 2;
            else idx = 7;
            sWebViewRequests[idx].incrementAndGet();
            noteHostRequest(u);
        } catch (Throwable ignored) {
        }
    }

    /** Gaana asal me shuru hua. force = repeat-one restart
     *  (wahi mediaId phir se start). Bina force ke wahi mediaId
     *  dobara (resume / transition+isPlaying jodi) nahi gina. */
    static void noteSongStarted(String mediaId, boolean force) {
        try {
            if (mediaId == null || mediaId.isEmpty()) return;
            synchronized (FluteDataUsage.class) {
                if (!force && mediaId.equals(sLastCountedSongId)) return;
                sLastCountedSongId = mediaId;
            }
            sSongsStarted.incrementAndGet();
        } catch (Throwable ignored) {
        }
    }

    /** Bridge dataUsage() ka JSON. Kabhi throw nahi karta —
     *  purana web ise bulata hi nahi, naya web khaali {} par
     *  andaaz par gir sakta hai. */
    static String snapshotJson(Context ctx) {
        try {
            init(ctx);
            int uid = Process.myUid();
            long rxTotal = TrafficStats.getUidRxBytes(uid);
            long txTotal = TrafficStats.getUidTxBytes(uid);
            boolean trafficOk = rxTotal != TrafficStats.UNSUPPORTED
                    && txTotal != TrafficStats.UNSUPPORTED;
            long rxSession = trafficOk
                    && sBaselineRx != TrafficStats.UNSUPPORTED
                    ? Math.max(0L, rxTotal - sBaselineRx) : -1L;
            long txSession = trafficOk
                    && sBaselineTx != TrafficStats.UNSUPPORTED
                    ? Math.max(0L, txTotal - sBaselineTx) : -1L;
            JSONObject o = new JSONObject();
            o.put("sessionStartMs", sSessionStartMs);
            o.put("nowMs", System.currentTimeMillis());
            // Session delta (process start se). -1 = device par
            // TrafficStats uid bytes nahi milte, web andaaz kare.
            o.put("appRxBytes", rxSession);
            o.put("appTxBytes", txSession);
            // Boot se kul uid bytes (reboot par reset hote hain).
            o.put("appRxTotalBytes", trafficOk ? rxTotal : -1L);
            o.put("appTxTotalBytes", trafficOk ? txTotal : -1L);
            o.put("precacheBytes", sPrecacheBytes.get());
            o.put("downloadBytes", sDownloadBytes.get());
            o.put("artworkBytes", sArtworkBytes.get());
            o.put("artworkLoads", sArtworkLoads.get());
            o.put("extractionCount", sExtractionCount.get());
            o.put("audioBytes", sAudioBytes.get());
            o.put("extractionBytes", sExtractionBytes.get());
            o.put("extractionInnerTubeBytes", sExtractionInnerTubeBytes.get());
            o.put("extractionInnerTubeCount", sExtractionInnerTubeCount.get());
            o.put("extractionNewPipeBytes", sExtractionNewPipeBytes.get());
            o.put("extractionNewPipeCount", sExtractionNewPipeCount.get());
            o.put("searchHomeBytes", sSearchHomeBytes.get());
            o.put("searchHomeCount", sSearchHomeCount.get());
            o.put("radioBytes", sRadioBytes.get());
            o.put("radioCount", sRadioCount.get());
            o.put("bundleBytes", sBundleBytes.get());
            o.put("bundleCount", sBundleCount.get());
            o.put("visitorBytes", sVisitorBytes.get());
            o.put("otherNativeBytes", sOtherNativeBytes.get());
            JSONObject wv = new JSONObject();
            for (int i = 0; i < WEBVIEW_CATS.length; i++) {
                wv.put(WEBVIEW_CATS[i], sWebViewRequests[i].get());
            }
            o.put("webViewRequests", wv);
            JSONObject hb = new JSONObject();
            JSONObject hc = new JSONObject();
            JSONObject hh = new JSONObject();
            for (int i = 0; i < HOST_BUCKETS.length; i++) {
                if (sHostBytes[i].get() > 0) {
                    hb.put(HOST_BUCKETS[i], sHostBytes[i].get());
                }
                if (sHostCounts[i].get() > 0) {
                    hc.put(HOST_BUCKETS[i], sHostCounts[i].get());
                }
                if (sHostCacheHits[i].get() > 0) {
                    hh.put(HOST_BUCKETS[i], sHostCacheHits[i].get());
                }
            }
            o.put("hostBytes", hb);
            o.put("hostCounts", hc);
            o.put("hostCacheHits", hh);
            o.put("photoWebBytes", sPhotoWebBytes.get());
            o.put("photoCacheHits", sPhotoCacheHits.get());
            o.put("photoCacheMisses", sPhotoCacheMisses.get());
            o.put("iframeActiveMs", iframeActiveMsNow());
            o.put("iframeSessions", sIframeSessions.get());
            o.put("songsStarted", sSongsStarted.get());
            // Web parse contract (2026-12-24 Love Exit log: naam
            // alag the, web andaaz par gir gaya tha).
            o.put("totalBytes", rxSession >= 0 && txSession >= 0
                    ? rxSession + txSession : -1L);
            o.put("songsPlayed", sSongsStarted.get());
            // Photo kul = notification artwork + WebView photo
            // intercept download. Dono asal network bytes.
            o.put("photoBytes",
                    sArtworkBytes.get() + sPhotoWebBytes.get());
            o.put("metered", isMetered(ctx));
            return o.toString();
        } catch (Throwable ignored) {
            return "{}";
        }
    }
}
