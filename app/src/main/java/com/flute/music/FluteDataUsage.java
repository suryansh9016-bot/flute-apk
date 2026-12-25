package com.flute.music;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.TrafficStats;
import android.os.Process;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicLong;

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

    // Ek hi gaana transition + isPlaying dono se na gina jaye:
    // aakhri gina mediaId yaad rakho. REPEAT (repeat-one restart)
    // force=true se phir gina jata hai — wo asal me naya start hai.
    private static String sLastCountedSongId = "";

    private FluteDataUsage() {}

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
            o.put("songsStarted", sSongsStarted.get());
            // Web parse contract (2026-12-24 Love Exit log: naam
            // alag the, web andaaz par gir gaya tha).
            o.put("totalBytes", rxSession >= 0 && txSession >= 0
                    ? rxSession + txSession : -1L);
            o.put("songsPlayed", sSongsStarted.get());
            o.put("photoBytes", sArtworkBytes.get());
            o.put("metered", isMetered(ctx));
            return o.toString();
        } catch (Throwable ignored) {
            return "{}";
        }
    }
}
