package com.flute.music;

import android.content.Context;
import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheEvictor;
import androidx.media3.datasource.cache.CacheSpan;
import androidx.media3.datasource.cache.ContentMetadata;
import androidx.media3.datasource.cache.ContentMetadataMutations;
import androidx.media3.datasource.cache.SimpleCache;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * v1.8.12: offline audio cache — one shared ExoPlayer disk cache for the
 * whole app, plus a registry of which songs were deliberately saved.
 *
 * Two writers feed the SAME cache, under the SAME key (the videoId):
 *  1. Normal playback — FlutePlaybackService wraps its HTTP factory in
 *     the CacheDataSource.Factory built here, so every streamed song is
 *     written to disk as it plays (see newCacheDataSourceFactory).
 *  2. Background download — FluteBridge.cacheTrack resolves the stream
 *     URL once (NewPipe) and fills the cache with a CacheWriter, so a
 *     song the user played 5 times is on disk before they go offline.
 *
 * The cache key is ALWAYS the videoId, never the googlevideo URL:
 * those URLs are signed and expire after hours, so a key built from
 * one could never be found again. The key choice is what makes
 * offline play work — see the setCustomCacheKey citation in
 * FlutePlaybackService.toMediaItem and buildDownloadDataSpec below.
 *
 * All access is synchronized on LOCK (the bridge calls from JS threads,
 * the service from the main thread, the downloader from a worker
 * thread) and never throws: a cache failure degrades to "not cached",
 * never to a crash.
 *
 * Media3 1.4.1 APIs verified against the real sources jars
 * (dl.google.com, media3-datasource / media3-database 1.4.1):
 *  - SimpleCache(File, CacheEvictor, DatabaseProvider):
 *    SimpleCache.java:160 (3-arg ctor; the 2-arg ctor :141 is
 *    @Deprecated and uses the legacy index — the database index is
 *    the documented preferred path).
 *  - StandaloneDatabaseProvider(Context):
 *    StandaloneDatabaseProvider.java:50 (implements DatabaseProvider,
 *    DatabaseProvider.java:27).
 *  - LeastRecentlyUsedCacheEvictor(long maxBytes):
 *    LeastRecentlyUsedCacheEvictor.java:31. (2027-01-02 se
 *    uski jagah apna ProtectedLruEvictor hai — wahi LRU
 *    hisaab, par complete download + haal me chala/baja
 *    gaana evict nahi hota. CacheEvictor interface:
 *    onCacheInitialized / onStartFile(cache,key,position,
 *    length) / requiresCacheSpanTouches + Cache.Listener ke
 *    onSpanAdded/onSpanRemoved/onSpanTouched; evict =
 *    cache.removeSpan(span). Evictor runtime-only hai,
 *    disk index/format waisa hi — purana cache rewrite
 *    nahi hota.)
 *  - CacheDataSource.Factory.setCache :93,
 *    .setUpstreamDataSourceFactory :171, .setFlags :236,
 *    FLAG_IGNORE_CACHE_ON_ERROR = 1 << 1 :373,
 *    .createDataSourceForDownloading :274 (FLAG_BLOCK_ON_CACHE +
 *    C.PRIORITY_DOWNLOAD — the instance CacheWriter wants).
 *  - Cache.getCachedBytes(key, position, length): Cache.java:297;
 *    Cache.getContentMetadata(key): Cache.java:319;
 *    ContentMetadata.getContentLength: ContentMetadata.java:76-77;
 *    SimpleCache.removeResource(key): SimpleCache.java:444.
 *  - DataSpec.Builder(): DataSpec.java:64, .setUri(Uri):107,
 *    .setKey(String):195, .build().
 */
public final class FluteAudioCache {

    /**
     * 500 MB cap. A song is ~3-6 MB (opus ~128-160 kbps, 3-4 min), so
     * 500 MB holds roughly 100-150 songs. The evictor is LRU
     * (ProtectedLruEvictor below): when the cap is reached the
     * least-recently-used STREAMING spans are deleted first to make
     * room. A complete registry download and a recently-active
     * (playing/writing) track are never evicted by streaming — if
     * only protected spans remain, the cache may sit over the cap
     * until the user deletes a download or activity ages out,
     * rather than silently eating a download. Partial spans that
     * do get evicted disappear from Downloads automatically —
     * getCachedTracks() purges any registry entry whose spans are
     * gone, so the list always reflects reality.
     */
    public static final long MAX_CACHE_BYTES = 500L * 1024 * 1024;

    /** Directory under getFilesDir() — NOT getCacheDir(): the system
     *  may clear getCacheDir() when storage runs low, which would
     *  silently delete the user's downloads. Files in getFilesDir()
     *  survive until the app is uninstalled or the user clears data. */
    private static final String CACHE_DIR_NAME = "audio-cache";

    /** SharedPreferences registry: videoId -> JSON {url, title,
     *  artist, artworkUrl, durationMs, cachedAtMs, bytes}. The cache
     *  itself knows only keys and spans; the registry is what turns a
     *  key back into a playable track (title/artist for the list, and
     *  the stored stream URL so offline play can build its MediaItem
     *  without a network extraction — see FluteBridge.playCachedTrack).
     *  The stored URL may be EXPIRED by play time: that is fine,
     *  because CacheDataSource serves fully-cached content from disk
     *  without opening upstream (the URL is only the MediaItem's uri;
     *  the custom cache key is what the cache looks up). */
    private static final String PREFS_NAME = "flute_downloads";

    /** Format-class registry (20-audit native): videoId -> "opus"/
     *  "m4a" of the spans actually on disk under that key. Spans are
     *  keyed by bare videoId, so an m4a neighbour head + an opus
     *  urgent URL would otherwise serve m4a head bytes then fetch
     *  an opus tail into the same key — mixed-format corruption.
     *  ON: noteHeadFormat at precache/download/playback-open.
     *  Clear: removeDownload, guard eviction. Expiry: none (spans
     *  outlive process death, so the record must too); capped at
     *  256 entries, arbitrary others pruned. Reader:
     *  guardPlaybackFormat / precacheFormatOk only. */
    private static final String PREFS_FORMAT_NAME = "flute_cache_format";

    private static final Object LOCK = new Object();
    private static SimpleCache sCache;

    private FluteAudioCache() {
    }

    /** One registry entry — a downloaded song. */
    public static final class DownloadEntry {
        public final String videoId;
        public final String url;
        public final String title;
        public final String artist;
        public final String artworkUrl;
        public final long durationMs;
        public final long cachedAtMs;
        public final long bytes;

        public DownloadEntry(String videoId, String url, String title, String artist,
                             String artworkUrl, long durationMs, long cachedAtMs, long bytes) {
            this.videoId = videoId == null ? "" : videoId;
            this.url = url == null ? "" : url;
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.artworkUrl = artworkUrl == null ? "" : artworkUrl;
            this.durationMs = durationMs;
            this.cachedAtMs = cachedAtMs;
            this.bytes = bytes;
        }

        public JSONObject toJson() {
            try {
                JSONObject o = new JSONObject();
                o.put("videoId", videoId);
                o.put("url", url);
                o.put("title", title);
                o.put("artist", artist);
                o.put("artworkUrl", artworkUrl);
                o.put("durationMs", durationMs);
                o.put("cachedAtMs", cachedAtMs);
                o.put("bytes", bytes);
                return o;
            } catch (Exception ignored) {
                return new JSONObject();
            }
        }

        static DownloadEntry fromJson(String videoId, String json) {
            try {
                JSONObject o = new JSONObject(json);
                return new DownloadEntry(
                        videoId,
                        o.optString("url", ""),
                        o.optString("title", ""),
                        o.optString("artist", ""),
                        o.optString("artworkUrl", ""),
                        o.optLong("durationMs", 0),
                        o.optLong("cachedAtMs", 0),
                        o.optLong("bytes", 0));
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /**
     * LRU evictor with two exemptions (2027-01-02 audit; pehle
     * stock LeastRecentlyUsedCacheEvictor tha, jise registry
     * download aur bajte gaane me koi farak nahi pata tha —
     * streaming writes cap par pahunche to complete manual
     * download bhi chup-chaap evict ho sakta tha):
     *
     *  1. Complete registry download (recordDownload sirf
     *     isDownloadComplete ke baad hota hai; native registry
     *     me manual/auto ka alag nishan nahi hai, isliye har
     *     complete Downloads entry surakshit hai) streaming se
     *     KABHI evict nahi hota. User khud delete kare
     *     (removeDownload) ya web auto-save expiry hataye,
     *     tabhi jata hai.
     *  2. Haal me active key — baj raha / likha ja raha gaana.
     *     Playback core chhue bina pehchan cache activity se
     *     hai: span touch (disk se baja), span add (stream
     *     likha gaya), file start (writer). ACTIVE_WINDOW_MS
     *     ke andar activity wala key evict nahi hota; bajte
     *     gaane ke span lagatar touch/add hote rehte hain.
     *     Isi pass me likhi ja rahi file ka key hamesha
     *     surakshit hai.
     *
     * Baaki hisaab stock LRU jaisa hi hai: onSpanAdded par
     * size jodo (SimpleCache init par purane span bhi isi se
     * replay hote hain), onSpanRemoved par ghatao, touch par
     * kram badlo, onStartFile par cap se upar ho to sabse
     * purana unprotected span removeSpan karo. Sirf
     * unprotected span hi na bache to cache cap se upar baith
     * sakta hai — download khane se behtar hai.
     *
     * Locking: stock evictor ki tarah koi apna lock nahi —
     * callbacks SimpleCache ke lock ke andar serial aate hain,
     * aur removeSpan/getCachedBytes usi lock me re-entrant
     * hain (stock LRU bhi onStartFile se removeSpan karta
     * hai). Isiliye protection check LOCK/getCache ko haath
     * NAHI lagata (LOCK wala thread cache lock maang sakta
     * hai — ulta kram deadlock banega): registry seedha
     * prefs se, completeness diye gaye Cache se.
     */
    private static final class ProtectedLruEvictor
            implements CacheEvictor {
        private static final long ACTIVE_WINDOW_MS = 15L * 60 * 1000;

        private final Context appCtx;
        private final long maxBytes;
        private long currentSize;
        private final PriorityQueue<CacheSpan> lru =
                new PriorityQueue<>((a, b) -> {
                    int byTouch = Long.compare(
                            a.lastTouchTimestamp, b.lastTouchTimestamp);
                    if (byTouch != 0) return byTouch;
                    int byKey = a.key.compareTo(b.key);
                    return byKey != 0 ? byKey
                            : Long.compare(a.position, b.position);
                });
        private final Map<String, Long> lastActivityMs =
                new HashMap<>();

        ProtectedLruEvictor(Context appCtx, long maxBytes) {
            this.appCtx = appCtx;
            this.maxBytes = maxBytes;
        }

        private void noteActivity(String key, long whenMs) {
            if (key == null || key.isEmpty() || whenMs <= 0) return;
            Long prev = lastActivityMs.get(key);
            if (prev == null || whenMs > prev) {
                lastActivityMs.put(key, whenMs);
            }
            if (lastActivityMs.size() > 512) {
                long cutoff = System.currentTimeMillis()
                        - ACTIVE_WINDOW_MS;
                lastActivityMs.values().removeIf(t -> t < cutoff);
            }
        }

        @Override public void onCacheInitialized() {
            // Purane span onSpanAdded se replay ho chuke hote
            // hain; yahan kuch nahi karna (stock LRU bhi khaali).
        }

        @Override public void onSpanAdded(Cache cache,
                CacheSpan span) {
            lru.add(span);
            currentSize += span.length;
            // Init replay par span ka apna purana timestamp —
            // process start par sab kuch "abhi baja" na ban jaye.
            noteActivity(span.key, span.lastTouchTimestamp);
        }

        @Override public void onSpanRemoved(Cache cache,
                CacheSpan span) {
            lru.remove(span);
            currentSize -= span.length;
        }

        @Override public void onSpanTouched(Cache cache,
                CacheSpan oldSpan, CacheSpan newSpan) {
            lru.remove(oldSpan);
            lru.add(newSpan);
            // Disk se baja = abhi active.
            noteActivity(newSpan.key, System.currentTimeMillis());
        }

        @Override public boolean requiresCacheSpanTouches() {
            return true;
        }

        /** Registry me complete download wale key. Sirf
         *  eviction pass me, prefs seedha padh kar (LOCK nahi,
         *  upar locking note dekho). */
        private Set<String> completeDownloadKeys(Cache cache) {
            Set<String> out = new HashSet<>();
            try {
                Map<String, ?> all = appCtx.getSharedPreferences(
                        PREFS_NAME, Context.MODE_PRIVATE).getAll();
                for (Map.Entry<String, ?> e : all.entrySet()) {
                    if (!(e.getValue() instanceof String)) continue;
                    DownloadEntry d = DownloadEntry.fromJson(
                            e.getKey(), (String) e.getValue());
                    if (d == null || d.bytes <= 0) continue;
                    if (cache.getCachedBytes(e.getKey(), 0, d.bytes)
                            >= d.bytes) {
                        out.add(e.getKey());
                    }
                }
            } catch (Throwable ignored) {
                // Prefs na padhe to is pass me download
                // protection nahi — eviction phir bhi LRU hi
                // rahega, crash kabhi nahi.
            }
            return out;
        }

        private boolean isProtected(String spanKey,
                String writingKey, Set<String> downloads, long now) {
            if (spanKey.equals(writingKey)) return true;
            if (downloads.contains(spanKey)) return true;
            Long active = lastActivityMs.get(spanKey);
            return active != null
                    && now - active <= ACTIVE_WINDOW_MS;
        }

        @Override public void onStartFile(Cache cache, String key,
                long position, long length) {
            noteActivity(key, System.currentTimeMillis());
            if (length == C.LENGTH_UNSET) return;
            if (currentSize + length <= maxBytes) return;
            Set<String> downloads = completeDownloadKeys(cache);
            long now = System.currentTimeMillis();
            List<CacheSpan> skipped = new ArrayList<>();
            try {
                while (currentSize + length > maxBytes
                        && !lru.isEmpty()) {
                    CacheSpan span = lru.poll();
                    if (isProtected(span.key, key, downloads, now)) {
                        skipped.add(span);
                        continue;
                    }
                    long before = currentSize;
                    try {
                        // onSpanRemoved currentSize ghata dega;
                        // span queue se pehle hi nikal chuka hai,
                        // isliye wahan remove() no-op rahega.
                        cache.removeSpan(span);
                    } catch (Throwable t) {
                        DiagnosticsLog.log("CACHE",
                                "evict removeSpan failed \""
                                + span.key + "\": " + t);
                    }
                    if (currentSize == before) {
                        // Callback nahi aaya (span pehle se gaya
                        // / remove fail) — hisaab yahin theek
                        // karo, warna loop ghumta rahega.
                        currentSize -= span.length;
                    }
                }
            } finally {
                lru.addAll(skipped);
            }
        }
    }

    /** The singleton SimpleCache for the whole app. Created lazily on
     *  first use (playback, download or query) so a cache failure at
     *  launch can never block the app — getCache is only ever called
     *  from code paths that already tolerate failure. */
    public static SimpleCache getCache(Context ctx) {
        synchronized (LOCK) {
            if (sCache == null) {
                try {
                    Context appCtx = ctx.getApplicationContext();
                    File dir = new File(appCtx.getFilesDir(), CACHE_DIR_NAME);
                    sCache = new SimpleCache(
                            dir,
                            new ProtectedLruEvictor(appCtx,
                                    MAX_CACHE_BYTES),
                            new StandaloneDatabaseProvider(appCtx));
                } catch (Throwable t) {
                    // Night hunt 2026-12-18: SimpleCache construction
                    // can throw (dir locked by another instance) —
                    // it propagated into player-factory creation and
                    // crashed it, contradicting the never-block
                    // contract above. Degrade to null (callers fall
                    // back to plain network / honest failure).
                    DiagnosticsLog.log("CACHE", "audio cache unavailable: " + t);
                    return null;
                }
            }
            return sCache;
        }
    }

    /** The CacheDataSource.Factory over a known-live cache. */
    private static CacheDataSource.Factory cacheFactory(
            SimpleCache cache, DataSource.Factory upstreamFactory) {
        return new CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

    /**
     * The DataSource.Factory the player uses: a CacheDataSource.Factory
     * wrapping the given upstream factory — the player's per-request-UA
     * httpFactory — so reads hit disk first and only go to the network
     * for missing spans, and writes go to the shared SimpleCache.
     * FLAG_IGNORE_CACHE_ON_ERROR means a corrupt cache entry degrades
     * to a plain network stream instead of failing playback. If the
     * cache itself is unavailable (getCache null, night hunt
     * 2026-12-18) the plain upstream factory is returned instead —
     * playback streams uncached rather than crashing — which is why
     * the return type is the DataSource.Factory supertype, not
     * CacheDataSource.Factory (1.8.43 compile fix: returning the
     * upstream lambda as CacheDataSource.Factory did not compile,
     * and wrapping it cache-less would NPE in Media3's
     * createDataSourceInternal checkNotNull(cache)).
     */
    public static DataSource.Factory newCacheDataSourceFactory(
            Context ctx, DataSource.Factory upstreamFactory) {
        SimpleCache cache = getCache(ctx);
        // Playback network audio gin-ti (2026-12-25: breakdown
        // audio 0 dikhta tha kyunki counter hi nahi tha).
        // Upstream sirf network span kholta hai, disk hit
        // yahan aata hi nahi — gin-ti asal network audio hai.
        DataSource.Factory counting = () -> new CountingDataSource(
                upstreamFactory.createDataSource());
        if (cache == null) return counting;
        return cacheFactory(cache, counting);
    }

    /** Upstream read bytes ginne wala patla wrapper. */
    private static final class CountingDataSource implements DataSource {
        private int hostBucket = 3; // googlevideo default
        private final DataSource upstream;
        CountingDataSource(DataSource upstream) { this.upstream = upstream; }
        @Override public void addTransferListener(
                TransferListener transferListener) {
            upstream.addTransferListener(transferListener);
        }
        @Override public long open(DataSpec dataSpec)
                throws java.io.IOException {
            try {
                String u = dataSpec.uri == null ? ""
                        : dataSpec.uri.toString();
                hostBucket = FluteDataUsage.hostBucketIndex(u);
                FluteDataUsage.noteHostRequest(u);
            } catch (Throwable ignored) {}
            return upstream.open(dataSpec);
        }
        @Override public int read(byte[] buffer, int offset, int length)
                throws java.io.IOException {
            int n = upstream.read(buffer, offset, length);
            if (n > 0) {
                FluteDataUsage.noteAudioBytes(n);
                FluteDataUsage.noteHostBytesOnly(hostBucket, n);
            }
            return n;
        }
        @Override public Uri getUri() { return upstream.getUri(); }
        @Override public java.util.Map<String, java.util.List<String>>
                getResponseHeaders() {
            return upstream.getResponseHeaders();
        }
        @Override public void close() throws java.io.IOException {
            upstream.close();
        }
    }

    /** A CacheDataSource ready for CacheWriter: same cache and UA as
     *  playback, FLAG_BLOCK_ON_CACHE + download priority (see the
     *  createDataSourceForDownloading citation above). The UA must be
     *  FlutePlaybackService.DEFAULT_UA — the stream URL was extracted
     *  with NewPipe's Chrome UA, which is that same string
     *  (FluteStreamResolver.Cache), and YouTube's CDN 403s a mismatched UA. */
    public static CacheDataSource buildCacheDataSourceForDownload(Context ctx, String userAgent) {
        SimpleCache cache = getCache(ctx);
        if (cache == null) {
            // CacheWriter needs a real cache; fail honestly (the
            // bridge catches Exception and reports the download
            // failed) instead of crashing on a null cache.
            throw new IllegalStateException("audio cache unavailable");
        }
        DataSource.Factory upstream = () -> new DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(15000)
                .createDataSource();
        // cacheFactory directly (not newCacheDataSourceFactory, whose
        // widened DataSource.Factory return has no
        // createDataSourceForDownloading) — same cache/flags config.
        return cacheFactory(cache, upstream).createDataSourceForDownloading();
    }

    /**
     * The DataSpec CacheWriter downloads. Key = videoId (see the class
     * header — the URL expires, the videoId does not). Length is unset
     * so the writer reads to the end of the stream; CacheWriter skips
     * spans that are already cached, so re-downloading a half-streamed
     * song only fetches the missing tail. CacheWriter derives its own
     * cache key from this spec via the factory's CacheKeyFactory
     * (CacheWriter.java:71-84: buildCacheKey(dataSpec)) — with the
     * default factory that is dataSpec.key when set, else the URI
     * (CacheKeyFactory.java DEFAULT) — so the key set here is exactly
     * the key playback looks up later.
     */
    public static DataSpec buildDownloadDataSpec(String url, String videoId) {
        // Night hunt 2026-12-18: Uri.parse(null) NPE'd, and a null
        // key makes CacheWriter fall back to the signed expiring
        // URI — bytes orphaned under a key playback never looks up.
        if (url == null || url.isEmpty() || videoId == null || videoId.isEmpty()) {
            return null;
        }
        return new DataSpec.Builder()
                .setUri(Uri.parse(
                        FluteStreamResolver.withRangeParam(url)))
                .setKey(videoId)
                .build();
    }

    /** Cached bytes inside [0, length) — head-of-song check for
     *  neighbour bytes pre-cache (2026-12-22). 0 on any failure. */
    public static long cachedHeadBytes(Context ctx, String videoId,
                                       long length) {
        if (videoId == null || videoId.isEmpty() || length <= 0) return 0;
        try {
            Cache cache = getCache(ctx);
            if (cache == null) return 0;
            return cache.getCachedBytes(videoId, 0, length);
        } catch (Exception ignored) {
            return 0;
        }
    }

    /** Spans on disk hain? Cache abhi bana hi nahi (cold process,
     *  warm-up se pehle pehla tap) to true — recorded format par
     *  bharosa karo, SimpleCache/SQLite index banana extraction
     *  (Next) ke raaste me mat ghusao; warm-up use peeche bana
     *  deta hai aur tab se ye asal spans gin-ta hai. Reader:
     *  resolver format-prefer + silent-refresh gate only. */
    public static boolean hasSpansOrColdCache(Context ctx, String videoId) {
        if (videoId == null || videoId.isEmpty()) return false;
        synchronized (LOCK) {
            if (sCache == null) return true;
        }
        return getCachedBytes(ctx, videoId) > 0;
    }

    /** Bytes actually on disk for this key (0 when nothing cached). */
    public static long getCachedBytes(Context ctx, String videoId) {
        if (videoId == null || videoId.isEmpty()) return 0;
        try {
            Cache cache = getCache(ctx);
            if (cache == null) return 0;
            return cache.getCachedBytes(videoId, 0, C.LENGTH_UNSET);
        } catch (Exception ignored) {
            return 0;
        }
    }

    /**
     * Is the whole track on disk? With a known size (the registry's
     * recorded bytes, or the CacheWriter's final count) the cached
     * bytes in [0, expected) must cover it. Without one, the content
     * length the cache recorded when the stream was first opened is
     * the size — a fully-streamed song has that metadata, a never-
     * touched key has LENGTH_UNSET and is not cached. Partial spans
     * (a song streamed halfway, or LRU-evicted mid-track) return
     * false: the web must stream, not claim an offline copy exists.
     */
    public static boolean isFullyCached(Context ctx, String videoId, long expectedBytes) {
        if (videoId == null || videoId.isEmpty()) return false;
        try {
            Cache cache = getCache(ctx);
            if (cache == null) return false;
            if (expectedBytes > 0) {
                return cache.getCachedBytes(videoId, 0, expectedBytes) >= expectedBytes;
            }
            long len = ContentMetadata.getContentLength(cache.getContentMetadata(videoId));
            return len != C.LENGTH_UNSET && len > 0
                    && cache.getCachedBytes(videoId, 0, len) >= len;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Night hunt 2026-12-18: completeness check for a JUST-FINISHED
     *  download. The old call site passed the just-measured byte
     *  count as expectedBytes, so isFullyCached compared the cache
     *  against itself — always true, and partial downloads (early
     *  CDN close, spans evicted mid-write) were recorded as complete
     *  forever. This uses the length the cache recorded from the
     *  response when known; only for chunked streams with no known
     *  length does it fall back to "some bytes on disk". */
    public static boolean isDownloadComplete(Context ctx, String videoId) {
        if (videoId == null || videoId.isEmpty()) return false;
        try {
            Cache cache = getCache(ctx);
            if (cache == null) return false;
            long len = ContentMetadata.getContentLength(cache.getContentMetadata(videoId));
            if (len != C.LENGTH_UNSET && len > 0) {
                return cache.getCachedBytes(videoId, 0, len) >= len;
            }
            return cache.getCachedBytes(videoId, 0, C.LENGTH_UNSET) > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String classOf(String url, String formatClass) {
        if (formatClass != null && !formatClass.isEmpty()) {
            return formatClass;
        }
        return FluteStreamResolver.formatClassOfUrl(url);
    }

    public static String recordedHeadFormat(Context ctx, String videoId) {
        if (videoId == null || videoId.isEmpty()) return "";
        try {
            String v = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_FORMAT_NAME,
                            Context.MODE_PRIVATE)
                    .getString(videoId, "");
            if (v == null) return "";
            int colon = v.indexOf(':');
            return colon > 0 ? v.substring(0, colon) : v;
        } catch (Exception ignored) {
            return "";
        }
    }

    /** Disk spans kis itag ke hain (0 = pata nahi, purana
     *  record sirf class rakhta tha). Quality badalne par
     *  ek hi class ke alag itag (249 vs 251) ke spans mix
     *  na hon, isliye itag bhi yaad rakha jata hai. */
    public static int recordedHeadItag(Context ctx, String videoId) {
        if (videoId == null || videoId.isEmpty()) return 0;
        try {
            String v = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_FORMAT_NAME,
                            Context.MODE_PRIVATE)
                    .getString(videoId, "");
            if (v == null) return 0;
            int colon = v.indexOf(':');
            if (colon < 0) return 0;
            return Integer.parseInt(v.substring(colon + 1));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static int itagOfUrl(String url) {
        if (url == null) return 0;
        try {
            String v = android.net.Uri.parse(url)
                    .getQueryParameter("itag");
            return v == null ? 0 : Integer.parseInt(v);
        } catch (Exception ignored) {
            return 0;
        }
    }

    public static void noteHeadFormat(Context ctx, String videoId,
                                      String url, String formatClass) {
        String cls = classOf(url, formatClass);
        if (videoId == null || videoId.isEmpty() || cls.isEmpty()) return;
        try {
            android.content.SharedPreferences prefs =
                    ctx.getApplicationContext().getSharedPreferences(
                            PREFS_FORMAT_NAME, Context.MODE_PRIVATE);
            int itag = itagOfUrl(url);
            String stored = itag > 0 ? cls + ":" + itag : cls;
            if (stored.equals(prefs.getString(videoId, ""))) return;
            android.content.SharedPreferences.Editor ed = prefs.edit();
            java.util.Map<String, ?> allFormats = prefs.getAll();
            if (allFormats.size() > 256
                    && !prefs.contains(videoId)) {
                int prune = 64;
                for (String k : allFormats.keySet()) {
                    if (prune-- <= 0) break;
                    if (!k.equals(videoId)) ed.remove(k);
                }
            }
            ed.putString(videoId, stored).apply();
        } catch (Exception ignored) {
        }
    }

    private static void clearHeadFormat(Context ctx, String videoId) {
        try {
            ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_FORMAT_NAME,
                            Context.MODE_PRIVATE)
                    .edit().remove(videoId).apply();
        } catch (Exception ignored) {
        }
    }

    /** May a precache writer add spans for this URL? No when a
     *  partial head of a different (or unknown legacy) format is
     *  already on disk — writing would mix formats under one key.
     *  Skipping is safest here: the existing spans stay playable
     *  and the playback guard decides at open time. */
    public static boolean precacheFormatOk(Context ctx, String videoId,
                                           String url) {
        try {
            String cls = classOf(url, "");
            if (cls.isEmpty()) return false;
            // Fast path (40-audit): recorded format already matches
            // — no SimpleCache index query needed. If spans were
            // evicted the writer simply rewrites the same format.
            if (cls.equals(recordedHeadFormat(ctx, videoId))) {
                int recItag = recordedHeadItag(ctx, videoId);
                int urlItag = itagOfUrl(url);
                if (recItag == 0 || urlItag == 0 || recItag == urlItag) {
                    return true;
                }
                // Alag itag ke spans par likhna mix karega —
                // precache skip, playback guard faisla karega.
                if (getCachedBytes(ctx, videoId) > 0) return false;
                noteHeadFormat(ctx, videoId, url, cls);
                return true;
            }
            // Hunt 2026-12-23: head-only check missed tail spans
            // left after LRU evicted the head — writing the other
            // format over them mixed formats under one key.
            long head = getCachedBytes(ctx, videoId);
            if (head <= 0) {
                noteHeadFormat(ctx, videoId, url, cls);
                return true;
            }
            String recorded = recordedHeadFormat(ctx, videoId);
            if (cls.equals(recorded)) return true;
            DiagnosticsLog.log("CACHE", "precache skipped format-mix \""
                    + videoId + "\" head=" + head + "B recorded="
                    + (recorded.isEmpty() ? "unknown" : recorded)
                    + " precache=" + cls);
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Playback-open guard: never serve a partial head whose
     *  format class differs from (or is unknown vs) the playback
     *  URL — evict those spans first, then playback streams the
     *  one format cleanly. A fully-downloaded track is exempt:
     *  its spans are one coherent format and are served whole,
     *  the tail is never fetched, and a user download must never
     *  be evicted by a format guess. Returns true when cached
     *  spans may be served as-is. */
    public static boolean guardPlaybackFormat(Context ctx, String videoId,
                                              String url,
                                              String formatClass) {
        if (videoId == null || videoId.isEmpty()) return true;
        try {
            String cls = classOf(url, formatClass);
            if (cls.isEmpty()) return true;
            // Fast path (40-audit): recorded head format matches the
            // playback format — spans (if any) are coherent, skip the
            // disk index queries on the playback-open path. Evicted
            // spans just stream the same format and re-note it.
            if (cls.equals(recordedHeadFormat(ctx, videoId))) {
                int recItag = recordedHeadItag(ctx, videoId);
                int urlItag = itagOfUrl(url);
                if (recItag == 0 || urlItag == 0
                        || recItag == urlItag) return true;
                // Quality badli: partial spans purane itag ke,
                // playback naye itag ka — neeche evict raasta.
            }
            synchronized (LOCK) {
                long cached = getCachedBytes(ctx, videoId);
                if (cached <= 0) {
                    noteHeadFormat(ctx, videoId, url, cls);
                    return true;
                }
                DownloadEntry dl = getDownload(ctx, videoId);
                if (dl != null && isFullyCached(ctx, videoId, dl.bytes)) {
                    return true;
                }
                String recorded = recordedHeadFormat(ctx, videoId);
                int recItag2 = recordedHeadItag(ctx, videoId);
                int urlItag2 = itagOfUrl(url);
                if (cls.equals(recorded)
                        && (recItag2 == 0 || urlItag2 == 0
                            || recItag2 == urlItag2)) return true;
                Cache cache = getCache(ctx);
                if (cache != null) cache.removeResource(videoId);
                clearHeadFormat(ctx, videoId);
                noteHeadFormat(ctx, videoId, url, cls);
                DiagnosticsLog.log("CACHE", "format-mix head evicted \""
                        + videoId + "\" cached=" + cached + "B recorded="
                        + (recorded.isEmpty() ? "unknown" : recorded)
                        + " playback=" + cls
                        + " — mixed spans never served");
                return false;
            }
        } catch (Exception ignored) {
            return true;
        }
    }

    /** Record a finished download in the registry. */
    public static void recordDownload(Context ctx, String videoId, String url, String title,
                                      String artist, String artworkUrl, long durationMs,
                                      long bytes) {
        if (videoId == null || videoId.isEmpty()) return;
        try {
            DownloadEntry e = new DownloadEntry(videoId, url, title, artist, artworkUrl,
                    durationMs, System.currentTimeMillis(), bytes);
            noteHeadFormat(ctx, videoId, url, "");
            JSONObject o = e.toJson();
            o.put("url", e.url);
            ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(videoId, o.toString()).commit();
        } catch (Exception ignored) {
        }
    }

    /** One registry entry, or null when never downloaded. */
    public static DownloadEntry getDownload(Context ctx, String videoId) {
        if (videoId == null || videoId.isEmpty()) return null;
        try {
            String json = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(videoId, null);
            if (json == null) return null;
            return DownloadEntry.fromJson(videoId, json);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** All registry entries, newest first. Malformed entries are
     *  skipped (never dropped from the prefs here — the caller
     *  decides; getCachedTracks purges entries whose spans are gone). */
    public static List<DownloadEntry> getDownloads(Context ctx) {
        List<DownloadEntry> out = new ArrayList<>();
        try {
            Map<String, ?> all = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getAll();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                if (!(e.getValue() instanceof String)) continue;
                DownloadEntry d = DownloadEntry.fromJson(e.getKey(), (String) e.getValue());
                if (d != null) out.add(d);
            }
        } catch (Exception ignored) {
        }
        Collections.sort(out, new Comparator<DownloadEntry>() {
            @Override
            public int compare(DownloadEntry a, DownloadEntry b) {
                return Long.compare(b.cachedAtMs, a.cachedAtMs);
            }
        });
        return out;
    }

    /** Premature-EOF repair (2026-12-27 auto-jump): a neighbour
     *  precache head (128KB/64KB) must never be served as the
     *  whole song. If the cache content-length metadata was
     *  recorded from a bounded head response, playback EOFs at
     *  ~2-9s and ExoPlayer AUTO-advances mid-song with no error.
     *  Pin the metadata to the stream's real clen after a head
     *  write, and evict a partial head (never a full download)
     *  when a premature AUTO proves the spans/metadata poisoned.
     *  Guard ON: precache write / premature AUTO; clear: metadata
     *  = clen / spans gone, next open resolves fresh upstream. */
    public static void pinContentLength(Context ctx, String videoId,
                                        long contentLength) {
        if (videoId == null || videoId.isEmpty()
                || contentLength <= 0) return;
        try {
            SimpleCache cache = getCache(ctx);
            if (cache == null) return;
            long recorded = ContentMetadata.getContentLength(
                    cache.getContentMetadata(videoId));
            if (recorded == contentLength) return;
            ContentMetadataMutations mutations =
                    new ContentMetadataMutations();
            ContentMetadataMutations.setContentLength(
                    mutations, contentLength);
            cache.applyContentMetadataMutations(videoId, mutations);
        } catch (Exception ignored) {
        }
    }

    /** Evict partial spans for a premature-EOF song. A fully
     *  downloaded song is never evicted (its EOF is real). */
    public static boolean evictPartialHead(Context ctx,
                                           String videoId) {
        if (videoId == null || videoId.isEmpty()) return false;
        synchronized (LOCK) {
            try {
                DownloadEntry dl = getDownload(ctx, videoId);
                if (dl != null && isFullyCached(ctx, videoId, dl.bytes)) {
                    return false;
                }
                long cached = getCachedBytes(ctx, videoId);
                SimpleCache cache = getCache(ctx);
                if (cache == null || cached <= 0) return false;
                cache.removeResource(videoId);
                clearHeadFormat(ctx, videoId);
                DiagnosticsLog.log("CACHE",
                        "premature-EOF partial head evicted \""
                        + videoId + "\" cached=" + cached
                        + "B — fresh upstream resolve hoga");
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }
    }

    /** Remove a download: its spans from the cache AND its registry
     *  entry. The cache is the source of truth for bytes, the
     *  registry for metadata — both go, or a ghost entry would keep
     *  claiming a deleted song exists. */
    public static void removeDownload(Context ctx, String videoId) {
        if (videoId == null || videoId.isEmpty()) return;
        synchronized (LOCK) {
            try {
                SimpleCache cache = getCache(ctx);
                if (cache != null) cache.removeResource(videoId);
            } catch (Exception ignored) {
            }
            try {
                ctx.getApplicationContext()
                        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().remove(videoId).commit();
            } catch (Exception ignored) {
            }
            clearHeadFormat(ctx, videoId);
        }
    }
}
