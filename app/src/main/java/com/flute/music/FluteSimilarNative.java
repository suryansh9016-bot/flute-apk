package com.flute.music;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Native similar/radio bridge backing (2026-12-22).
 *
 * Web protocol (useSimilarTracks.ts): window.FluteNative
 * .innerTubeSimilar(videoId, requestId) calls back into
 * window.__fluteInnerTubeSimilarResult(jsonStr) with
 * {requestId, continuation, clientUsed, error, tracks:[{videoId,
 * title, artist, duration, thumbnail}]}. FluteBridge adds the
 * requestId; this class produces the rest of the payload and
 * guarantees every caller is answered exactly once.
 *
 * Why this class exists: the web side already expected the bridge
 * method, but FluteBridge never had it, so native radio silently
 * never ran and refill fell through to the CORS-blocked web radio
 * and then Last.fm. InnerTubeClient.getRadio (RDAMVM /next) already
 * existed — this wires it up with the pieces refill needs:
 *
 *  1. Per-seed cache (10 min, bounded 32 seeds). Radio for the same
 *     seed inside a listening session is the same mix; re-fetching
 *     it on every queue-end refill was pure delay. Errors get a
 *     SHORT negative cache (30 s): a failing seed is retried by
 *     refill/web in a loop otherwise, and 30 s is short enough
 *     that a transient failure heals on the next song. Offline
 *     fast-fail is NOT negative-cached — connectivity can return
 *     any second and the check itself is already cheap.
 *  2. In-flight dedupe: parallel callers for the same seed share
 *     ONE getRadio fetch; every caller still gets its own callback
 *     (its own requestId is added by the bridge).
 *  3. iTunes cover enrichment, native + parallel, for the first
 *     12 tracks (the cap the web enrich path uses). STRICT
 *     title+artist identity, mirroring web enrichedMatchesTrack /
 *     searchTrackEnriched exactly (normalized title exact or
 *     decoration-prefix, artist contains either way) — a wrong
 *     cover is never attached. Enriched fields ride as EXTRA keys
 *     (enrichedTitle, enrichedArtist, album, artworkUrl, genre);
 *     raw title/artist/thumbnail are never overwritten, so a web
 *     build that ignores the extras behaves exactly as before.
 *     Enrichment races a 2.5 s deadline: whatever finished is in,
 *     the rest keep their raw YouTube thumbnail — refill never
 *     stalls on iTunes. Late finishers still fill the enrich
 *     cache, so the next caller for the seed gets the covers.
 *  4. Own bounded executors (coordinator 2, enrich 4). Nothing
 *     here runs on, or blocks, extraction/playback threads; the
 *     getRadio callback arrives on the main thread and is handed
 *     straight to the coordinator before any waiting happens.
 *
 * iTunes rate limit: the web gate learned iTunes allows roughly
 * 20 req/min. Native enrichment is deduped per videoId, cached
 * (30 min; no-match too, errors 60 s), capped at 12 per seed and
 * 4 concurrent, and a 403/429 cools enrichment down for 45 s
 * (raw thumbnails meanwhile) instead of storming. If phone logs
 * still show 429s, drop ENRICH_THREADS to 2.
 */
final class FluteSimilarNative {

    interface Callback {
        /** Payload JSON WITHOUT requestId; the bridge adds it. */
        void onPayload(String payloadJson);
    }

    private FluteSimilarNative() {}

    // ---- bounds / TTLs ----
    private static final long RADIO_TTL_MS = 10L * 60L * 1000L;
    private static final long RADIO_ERROR_TTL_MS = 30L * 1000L;
    private static final int RADIO_CACHE_MAX = 32;
    private static final int MAX_WAITERS_PER_SEED = 32;

    private static final int ENRICH_CAP = 3; // GPT audit: 12 iTunes enrich/radio data waste, top3 hi
    // Radio deadline 6.5s + this 2s race = 8.5s < web 9s timeout.
    private static final long ENRICH_RACE_MS = 2000L;
    private static final long ENRICH_TTL_MS = 30L * 60L * 1000L;
    private static final long ENRICH_ERROR_TTL_MS = 60L * 1000L;
    private static final int ENRICH_CACHE_MAX = 256;
    private static final long ITUNES_COOLDOWN_MS = 45L * 1000L;
    private static final int ITUNES_CONNECT_MS = 1500;
    private static final int ITUNES_READ_MS = 2000;
    private static final int ITUNES_MAX_BODY_CHARS = 512 * 1024;

    // ---- executors (own, bounded, daemon) ----
    private static ThreadFactory daemonFactory(final String name) {
        final AtomicInteger seq = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /** Waits out the enrich race + composes + delivers. 2 threads:
     *  two seeds enriching at once is already unusual (dedupe). */
    private static final ExecutorService COORDINATOR =
            new ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(8),
                    daemonFactory("flute-similar-coord"),
                    new ThreadPoolExecutor.AbortPolicy());

    /** iTunes searches. 4 concurrent x 12 tracks = 3 waves, which
     *  fits the 2.5 s race at normal iTunes latency. */
    private static final ExecutorService ENRICH_EXECUTOR =
            new ThreadPoolExecutor(4, 4, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(48),
                    daemonFactory("flute-similar-enrich"),
                    new ThreadPoolExecutor.AbortPolicy());

    // ---- radio cache + in-flight (guarded by LOCK) ----
    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, RadioEntry> RADIO_CACHE =
            new LinkedHashMap<>(16, 0.75f, true);
    private static final Map<String, List<Waiter>> IN_FLIGHT =
            new HashMap<>();

    /** One waiting caller. wantEnrichRace: bridge similar callers
     *  wait up to ENRICH_RACE_MS for iTunes covers; queue-end
     *  refill callers do NOT (the song already ended / was paused
     *  by manual Next — covers warm in the background instead).
     *  Both share the same cache + in-flight fetch. */
    private static final class Waiter {
        final Callback cb;
        final boolean wantEnrichRace;
        final String origin;
        Waiter(Callback cb, boolean wantEnrichRace, String origin) {
            this.cb = cb;
            this.wantEnrichRace = wantEnrichRace;
            this.origin = origin;
        }
    }

    private static final class RadioEntry {
        final String continuation;
        final String clientUsed;
        final String error; // "" on success
        final List<String> trackJsons; // raw Track.toJson() strings
        final long atMs;

        RadioEntry(String continuation, String clientUsed, String error,
                   List<String> trackJsons, long atMs) {
            this.continuation = continuation;
            this.clientUsed = clientUsed;
            this.error = error;
            this.trackJsons = trackJsons;
            this.atMs = atMs;
        }

        boolean fresh(long nowMs) {
            long ttl = error.isEmpty() ? RADIO_TTL_MS : RADIO_ERROR_TTL_MS;
            return nowMs - atMs < ttl;
        }
    }

    // ---- enrich cache + in-flight (guarded by ENRICH_LOCK) ----
    private static final Object ENRICH_LOCK = new Object();
    private static final LinkedHashMap<String, EnrichEntry> ENRICH_CACHE =
            new LinkedHashMap<>(32, 0.75f, true);
    private static final Map<String, EnrichCall> ENRICH_IN_FLIGHT =
            new HashMap<>();
    private static volatile long itunesCooldownUntilMs = 0L;

    private static final class Enrichment {
        String title = "";
        String artist = "";
        String album = "";
        String artworkUrl = "";
        String genre = "";
    }

    private static final class EnrichEntry {
        final Enrichment value; // null = no strict match / error
        final boolean error;
        final long atMs;

        EnrichEntry(Enrichment value, boolean error, long atMs) {
            this.value = value;
            this.error = error;
            this.atMs = atMs;
        }

        boolean fresh(long nowMs) {
            long ttl = error ? ENRICH_ERROR_TTL_MS : ENRICH_TTL_MS;
            return nowMs - atMs < ttl;
        }
    }

    private static final class EnrichCall {
        final CountDownLatch done = new CountDownLatch(1);
    }

    // ------------------------------------------------------------------
    // Entry point
    // ------------------------------------------------------------------

    /**
     * Answer one similar request. offlineNow is the bridge's
     * provably-offline read: a cache hit still serves offline, an
     * in-flight fetch is still joined, only a fresh fetch is
     * refused fast (error payload, nothing cached).
     */
    static void request(InnerTubeClient client, String videoId,
                        boolean offlineNow, Callback cb) {
        request(client, videoId, offlineNow, cb,
                "similar-bridge", true);
    }

    /** Queue-end refill entry (2026-12-22 cache-share): same
     *  per-seed cache + in-flight dedupe as the bridge similar
     *  path, so refill and web similar for the same seed cost ONE
     *  RDAMVM fetch total. No enrich race — refill appends raw
     *  tracks immediately, covers fill in the background. */
    static void requestForRefill(InnerTubeClient client,
                                 String videoId,
                                 boolean offlineNow, Callback cb) {
        request(client, videoId, offlineNow, cb,
                "queue-end-refill", false);
    }

    /** True when a fresh cached radio OR an in-flight fetch exists
     *  for the seed — i.e. a request can be answered with zero new
     *  network. Queue-end refill uses this for its offline gate:
     *  offline + shared cache = refill still works; offline +
     *  nothing cached = fast-fail exactly as before. */
    static boolean hasFreshOrInFlight(String videoId) {
        if (videoId == null) return false;
        String seed = videoId.trim();
        if (seed.isEmpty()) return false;
        synchronized (LOCK) {
            RadioEntry e = RADIO_CACHE.get(seed);
            if (e != null && e.fresh(System.currentTimeMillis())
                    && e.error.isEmpty()) {
                return true;
            }
            return IN_FLIGHT.containsKey(seed);
        }
    }

    private static void request(InnerTubeClient client,
                                String videoId,
                                boolean offlineNow, Callback cb,
                                String origin,
                                boolean wantEnrichRace) {
        if (cb == null) return;
        final String seed = videoId == null ? "" : videoId.trim();
        if (seed.isEmpty() || seed.length() > 64) {
            deliverOne(cb, errorPayload("native radio: bad videoId"));
            return;
        }
        if (client == null) {
            deliverOne(cb, errorPayload("native radio: no client"));
            return;
        }

        // Exactly one of: cached / busy / joined / startFetch /
        // offline — decided atomically under LOCK so a fetch
        // completing concurrently can never double-answer a caller.
        RadioEntry cached = null;
        boolean busy = false;
        boolean joined = false;
        boolean startFetch = false;
        synchronized (LOCK) {
            RadioEntry e = RADIO_CACHE.get(seed);
            if (e != null && e.fresh(System.currentTimeMillis())) {
                cached = e;
            } else {
                if (e != null) RADIO_CACHE.remove(seed);
                List<Waiter> waiters = IN_FLIGHT.get(seed);
                if (waiters != null) {
                    if (waiters.size() >= MAX_WAITERS_PER_SEED) {
                        busy = true;
                    } else {
                        waiters.add(new Waiter(cb,
                                wantEnrichRace, origin));
                        joined = true;
                    }
                } else if (!offlineNow) {
                    List<Waiter> fresh = new ArrayList<>();
                    fresh.add(new Waiter(cb,
                            wantEnrichRace, origin));
                    IN_FLIGHT.put(seed, fresh);
                    startFetch = true;
                }
            }
        }

        if (cached != null) {
            // Serve immediately with whatever enrichment is cached;
            // warm the rest in the background for the next caller.
            // Cache-share proof line: origin names WHO was served
            // from the shared cache with zero network.
            DiagnosticsLog.log("SIMILAR", "cache-hit origin=" + origin
                    + " seed=\"" + seed + "\" tracks="
                    + cached.trackJsons.size()
                    + " (shared cache, network zero)"
                    + (cached.error.isEmpty() ? ""
                            : " error=" + cached.error));
            if (cached.error.isEmpty()) backgroundFillEnrich(cached);
            deliverOne(cb, compose(cached));
            return;
        }
        if (busy) {
            deliverOne(cb, errorPayload("native radio: busy"));
            return;
        }
        if (joined) {
            DiagnosticsLog.log("SIMILAR", "joined in-flight origin="
                    + origin + " seed=\"" + seed
                    + "\" (shared fetch, no second network call)");
            return; // the shared fetch answers this caller
        }
        if (!startFetch) {
            DiagnosticsLog.log("SIMILAR",
                    "offline fast-fail origin=" + origin
                            + " seed=\"" + seed + "\"");
            deliverOne(cb, errorPayload("native radio: offline"));
            return;
        }

        final long startedAtMs = System.currentTimeMillis();
        DiagnosticsLog.log("SIMILAR", "radio fetch origin=" + origin
                + " seed=\"" + seed + "\"");
        try {
            client.getRadio(seed, result ->
                    onRadioResult(seed, result, startedAtMs));
        } catch (Throwable t) {
            // getRadio itself refused (executor dead etc.) — every
            // waiter still gets an answer, nothing is cached.
            List<Waiter> waiters = drainWaiters(seed);
            deliverAll(waiters,
                    errorPayload("native radio: " + t.getMessage()));
        }
    }

    /** getRadio callback — arrives on the MAIN thread. Store +
     *  drain under lock, then hand the enrich race to the
     *  coordinator; never wait here. */
    private static void onRadioResult(String seed,
                                      InnerTubeClient.RadioResult result,
                                      long startedAtMs) {
        final RadioEntry entry;
        if (result == null || result.tracks == null
                || result.tracks.isEmpty()) {
            String err = result != null && result.error != null
                    && !result.error.isEmpty()
                    ? result.error : "native radio: 0 results";
            entry = new RadioEntry("", "", err,
                    new ArrayList<>(), System.currentTimeMillis());
        } else {
            List<String> jsons = new ArrayList<>();
            for (InnerTubeClient.Track t : result.tracks) {
                if (t == null || t.videoId == null
                        || t.videoId.isEmpty()) continue;
                jsons.add(t.toJson().toString());
            }
            if (jsons.isEmpty()) {
                entry = new RadioEntry("", "",
                        "native radio: 0 results",
                        new ArrayList<>(), System.currentTimeMillis());
            } else {
                entry = new RadioEntry(
                        result.continuation == null
                                ? "" : result.continuation,
                        result.clientUsed == null
                                ? "" : result.clientUsed,
                        "", jsons, System.currentTimeMillis());
            }
        }

        // Cache BEFORE enrichment: a caller arriving during the
        // enrich race gets the raw radio immediately (covers fill
        // in from the enrich cache on its next call) instead of
        // queueing behind iTunes.
        synchronized (LOCK) {
            RADIO_CACHE.put(seed, entry);
            evictLocked(RADIO_CACHE, RADIO_CACHE_MAX);
        }
        final List<Waiter> waiters = drainWaiters(seed);
        if (waiters.isEmpty()) return;

        if (!entry.error.isEmpty()) {
            DiagnosticsLog.log("SIMILAR", "radio failed seed=\"" + seed
                    + "\" in " + (System.currentTimeMillis() - startedAtMs)
                    + "ms: " + entry.error);
            deliverAll(waiters, compose(entry));
            return;
        }

        // Queue-end refill waiters never wait for covers: raw
        // radio now, enrichment warms in the background. Bridge
        // similar waiters keep the enrich race exactly as before.
        List<Waiter> immediate = new ArrayList<>();
        List<Waiter> racing = new ArrayList<>();
        for (Waiter w : waiters) {
            (w.wantEnrichRace ? racing : immediate).add(w);
        }
        if (!immediate.isEmpty()) {
            backgroundFillEnrich(entry);
            deliverAll(immediate, compose(entry));
        }
        if (racing.isEmpty()) {
            DiagnosticsLog.log("SIMILAR", "radio ok seed=\"" + seed
                    + "\" tracks=" + entry.trackJsons.size()
                    + " served-immediate=" + immediate.size()
                    + " (no enrich race) in "
                    + (System.currentTimeMillis() - startedAtMs)
                    + "ms");
            return;
        }
        try {
            COORDINATOR.execute(() -> {
                int enriched = enrichRace(entry);
                DiagnosticsLog.log("SIMILAR", "radio ok seed=\"" + seed
                        + "\" tracks=" + entry.trackJsons.size()
                        + " enriched=" + enriched + "/"
                        + Math.min(ENRICH_CAP, entry.trackJsons.size())
                        + " in "
                        + (System.currentTimeMillis() - startedAtMs)
                        + "ms");
                deliverAll(racing, compose(entry));
            });
        } catch (RejectedExecutionException rejected) {
            // Coordinator saturated: raw radio now, covers warm in
            // the background. Refill must not wait on us.
            backgroundFillEnrich(entry);
            deliverAll(racing, compose(entry));
        }
    }

    private static List<Waiter> drainWaiters(String seed) {
        synchronized (LOCK) {
            List<Waiter> waiters = IN_FLIGHT.remove(seed);
            return waiters == null ? new ArrayList<>() : waiters;
        }
    }

    private static void evictLocked(LinkedHashMap<String, ?> map,
                                    int max) {
        while (map.size() > max) {
            Iterator<String> it = map.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
    }

    // ------------------------------------------------------------------
    // Payload compose
    // ------------------------------------------------------------------

    private static String errorPayload(String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("continuation", "");
            out.put("clientUsed", "");
            out.put("error", error == null ? "native radio: error" : error);
            out.put("tracks", new JSONArray());
            return out.toString();
        } catch (Exception e) {
            return "{\"continuation\":\"\",\"clientUsed\":\"\","
                    + "\"error\":\"native radio: error\",\"tracks\":[]}";
        }
    }

    /** Raw track JSON + enriched extras for the first ENRICH_CAP
     *  tracks when a fresh strict-match enrichment is cached.
     *  Raw title/artist/thumbnail are never overwritten. */
    private static String compose(RadioEntry entry) {
        try {
            JSONObject out = new JSONObject();
            out.put("continuation", entry.continuation);
            out.put("clientUsed", entry.clientUsed);
            out.put("error", entry.error);
            JSONArray arr = new JSONArray();
            long nowMs = System.currentTimeMillis();
            for (int i = 0; i < entry.trackJsons.size(); i++) {
                JSONObject track =
                        new JSONObject(entry.trackJsons.get(i));
                if (i < ENRICH_CAP && entry.error.isEmpty()) {
                    Enrichment en = cachedEnrichment(
                            track.optString("videoId", ""), nowMs);
                    if (en != null) {
                        track.put("enrichedTitle", en.title);
                        track.put("enrichedArtist", en.artist);
                        if (!en.album.isEmpty()) {
                            track.put("album", en.album);
                        }
                        if (!en.artworkUrl.isEmpty()) {
                            track.put("artworkUrl", en.artworkUrl);
                        }
                        if (!en.genre.isEmpty()) {
                            track.put("genre", en.genre);
                        }
                    }
                }
                arr.put(track);
            }
            out.put("tracks", arr);
            return out.toString();
        } catch (Exception e) {
            return errorPayload("native radio: compose failed");
        }
    }

    private static Enrichment cachedEnrichment(String videoId,
                                               long nowMs) {
        if (videoId == null || videoId.isEmpty()) return null;
        synchronized (ENRICH_LOCK) {
            EnrichEntry e = ENRICH_CACHE.get(videoId);
            if (e == null || !e.fresh(nowMs)) return null;
            return e.value;
        }
    }

    private static void deliverOne(Callback cb, String payload) {
        try {
            cb.onPayload(payload);
        } catch (Throwable ignored) {
            // A dead WebView callback must never kill the process.
        }
    }

    private static void deliverAll(List<Waiter> waiters,
                                   String payload) {
        for (Waiter w : waiters) deliverOne(w.cb, payload);
    }

    // ------------------------------------------------------------------
    // iTunes enrichment
    // ------------------------------------------------------------------

    /** Submit enrich lookups for the first ENRICH_CAP tracks and
     *  wait at most ENRICH_RACE_MS total. Returns how many of the
     *  capped tracks have a strict-match enrichment afterwards. */
    private static int enrichRace(RadioEntry entry) {
        List<EnrichCall> calls = new ArrayList<>();
        int capped = Math.min(ENRICH_CAP, entry.trackJsons.size());
        for (int i = 0; i < capped; i++) {
            EnrichCall call = obtainEnrichCall(entry.trackJsons.get(i));
            if (call != null) calls.add(call);
        }
        long deadlineMs = System.currentTimeMillis() + ENRICH_RACE_MS;
        for (EnrichCall call : calls) {
            long remaining = deadlineMs - System.currentTimeMillis();
            if (remaining <= 0) break;
            try {
                call.done.await(remaining, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int enriched = 0;
        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < capped; i++) {
            try {
                String vid = new JSONObject(entry.trackJsons.get(i))
                        .optString("videoId", "");
                if (cachedEnrichment(vid, nowMs) != null) enriched++;
            } catch (Exception ignored) {}
        }
        return enriched;
    }

    /** Fire-and-forget enrich warm-up (cache hit / coordinator
     *  saturated). Dedupe + cache + cooldown inside obtain. */
    private static void backgroundFillEnrich(RadioEntry entry) {
        int capped = Math.min(ENRICH_CAP, entry.trackJsons.size());
        for (int i = 0; i < capped; i++) {
            obtainEnrichCall(entry.trackJsons.get(i));
        }
    }

    /**
     * Return the in-flight enrich call for this track, starting
     * one if needed; null when no lookup is needed/allowed (fresh
     * cache entry, cooldown, no title, executor saturated — the
     * track simply keeps its raw thumbnail).
     */
    private static EnrichCall obtainEnrichCall(String trackJson) {
        final String videoId;
        final String title;
        final String artist;
        try {
            JSONObject t = new JSONObject(trackJson);
            videoId = t.optString("videoId", "");
            title = t.optString("title", "");
            artist = t.optString("artist", "");
        } catch (Exception e) {
            return null;
        }
        if (videoId.isEmpty() || title.trim().isEmpty()) return null;
        if (System.currentTimeMillis() < itunesCooldownUntilMs) {
            return null;
        }

        final EnrichCall call;
        synchronized (ENRICH_LOCK) {
            EnrichEntry e = ENRICH_CACHE.get(videoId);
            if (e != null && e.fresh(System.currentTimeMillis())) {
                return null; // compose() reads it from cache
            }
            EnrichCall existing = ENRICH_IN_FLIGHT.get(videoId);
            if (existing != null) return existing;
            call = new EnrichCall();
            ENRICH_IN_FLIGHT.put(videoId, call);
        }

        try {
            ENRICH_EXECUTOR.execute(() -> runEnrich(videoId, title,
                    artist, call));
        } catch (RejectedExecutionException rejected) {
            synchronized (ENRICH_LOCK) {
                if (ENRICH_IN_FLIGHT.get(videoId) == call) {
                    ENRICH_IN_FLIGHT.remove(videoId);
                }
            }
            call.done.countDown();
            return null;
        }
        return call;
    }

    private static void runEnrich(String videoId, String title,
                                  String artist, EnrichCall call) {
        Enrichment value = null;
        boolean error = false;
        try {
            value = searchItunesStrict(title, artist);
        } catch (Exception e) {
            error = true;
        }
        synchronized (ENRICH_LOCK) {
            ENRICH_CACHE.put(videoId, new EnrichEntry(value, error,
                    System.currentTimeMillis()));
            evictLocked(ENRICH_CACHE, ENRICH_CACHE_MAX);
            if (ENRICH_IN_FLIGHT.get(videoId) == call) {
                ENRICH_IN_FLIGHT.remove(videoId);
            }
        }
        call.done.countDown();
    }

    /**
     * One iTunes song search, same term/entity/limit as web
     * searchTrackEnriched, same two-tier strict pick (exact title
     * + artist first, then decoration-prefix title + artist).
     * Returns null for "no strict match"; throws on network/HTTP
     * failure so the caller can negative-cache it briefly.
     */
    private static Enrichment searchItunesStrict(String title,
                                                 String artist)
            throws Exception {
        String term = URLEncoder.encode(title + " " + artist,
                StandardCharsets.UTF_8.name());
        URL url = new URL("https://itunes.apple.com/search?term="
                + term + "&entity=song&limit=10");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setConnectTimeout(ITUNES_CONNECT_MS);
            conn.setReadTimeout(ITUNES_READ_MS);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            // WebView-class UA: the web leg reaches iTunes from the
            // WebView with this shape; a bare Dalvik UA is the one
            // most likely to be rate-limit-rejected. Unverified on
            // phone — first log with enriched=0/N + cooldown says so.
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36"
                    + " (KHTML, like Gecko) Chrome/120.0.0.0"
                    + " Mobile Safari/537.36");
            int code = conn.getResponseCode();
            if (code == 403 || code == 429) {
                itunesCooldownUntilMs =
                        System.currentTimeMillis() + ITUNES_COOLDOWN_MS;
                DiagnosticsLog.log("SIMILAR", "iTunes HTTP " + code
                        + " — enrich cooldown 45s, raw thumbnails");
                throw new Exception("iTunes HTTP " + code);
            }
            if (code != 200) {
                throw new Exception("iTunes HTTP " + code);
            }
            long[] wire = new long[1];
            String body = readCappedWire(conn,
                    conn.getInputStream(), wire);
            FluteDataUsage.noteSearchHomeBytes(wire[0]);
            FluteDataUsage.noteHostBytes("itunes.apple.com", wire[0]);
            JSONArray results =
                    new JSONObject(body).optJSONArray("results");
            if (results == null) return null;

            String targetTitle = normalize(title);
            String targetArtist = normalize(artist);
            if (targetTitle.isEmpty()) return null;

            JSONObject exact = null;
            JSONObject loose = null;
            for (int i = 0; i < results.length(); i++) {
                JSONObject item = results.optJSONObject(i);
                if (item == null) continue;
                String ht = normalize(item.optString("trackName", ""));
                boolean artistOk = artistIdentityOk(
                        item.optString("artistName", ""), artist);
                if (exact == null && ht.equals(targetTitle)
                        && artistOk) {
                    exact = item;
                    break;
                }
                if (loose == null && titleIdentityOk(ht, targetTitle)
                        && (targetArtist.isEmpty() || artistOk)) {
                    loose = item;
                }
            }
            JSONObject hit = exact != null ? exact : loose;
            if (hit == null) return null;

            Enrichment en = new Enrichment();
            en.title = hit.optString("trackName", "");
            en.artist = hit.optString("artistName", "");
            en.album = hit.optString("collectionName", "");
            String artwork = hit.optString("artworkUrl100", "");
            // JS String.replace(str) = first occurrence only.
            en.artworkUrl = artwork.isEmpty() ? ""
                    : artwork.replaceFirst("100x100", "600x600");
            en.genre = hit.optString("primaryGenreName", "");
            return en;
        } finally {
            conn.disconnect();
        }
    }

    private static String readCappedWire(HttpURLConnection conn,
            InputStream in, long[] wireOut) throws Exception {
        FluteDataUsage.WireReader wire =
                FluteDataUsage.openWire(conn, in);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(wire.stream, StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) != -1) {
                sb.append(buf, 0, n);
                if (sb.length() > ITUNES_MAX_BODY_CHARS) {
                    throw new Exception("iTunes body too large");
                }
            }
        }
        if (wireOut != null) wireOut[0] = wire.wireBytes();
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Strict identity — mirror of web enrichedMatchesTrack /
    // normArtistName (useITunes.ts + lib/artistNames.ts). Keep the
    // two in sync: a looser native rule would staple a wrong cover
    // onto a fixed videoId (the 2026-12-15 Favors/PLAZA bug).
    // ------------------------------------------------------------------

    private static final Set<String> TITLE_DECORATION_WORDS =
            new HashSet<>();
    static {
        String[] words = {"feat", "ft", "featuring", "remix", "live",
                "official", "audio", "video", "lyric", "lyrics",
                "topic", "remaster", "remastered", "visualizer"};
        for (String w : words) TITLE_DECORATION_WORDS.add(w);
    }

    private static final Pattern COMBINING_MARKS =
            Pattern.compile("[\\u0300-\\u036f]");
    private static final Pattern ZERO_WIDTH =
            Pattern.compile("[\\u200c\\u200d]");
    private static final Pattern NON_WORD =
            Pattern.compile("[^\\p{L}\\p{N}\\p{M}]+");

    /** normArtistName mirror: NFD, strip combining marks + ZWJ/ZWNJ,
     *  lowercase, non letter/number/mark runs become one space.
     *  Unicode-aware so Devanagari/CJK titles survive (marks keep
     *  Indic vowel signs attached); accents fold. */
    static String normalize(String s) {
        if (s == null) return "";
        String nfd = Normalizer.normalize(s, Normalizer.Form.NFD);
        nfd = COMBINING_MARKS.matcher(nfd).replaceAll("");
        nfd = ZERO_WIDTH.matcher(nfd).replaceAll("");
        nfd = nfd.toLowerCase(Locale.ROOT);
        return NON_WORD.matcher(nfd).replaceAll(" ").trim();
    }

    /** Title identity: exact, or a word-prefix whose remainder
     *  starts with upload decoration ("Song" vs "Song Remix").
     *  Bare prefix ("Love" vs "Love Story") is a different song. */
    static boolean titleIdentityOk(String ht, String tt) {
        if (ht.isEmpty() || tt.isEmpty()) return false;
        if (ht.equals(tt)) return true;
        String shorter = ht.length() <= tt.length() ? ht : tt;
        String longer = ht.length() <= tt.length() ? tt : ht;
        if (!longer.startsWith(shorter + " ")) return false;
        String rest = longer.substring(shorter.length() + 1);
        int sp = rest.indexOf(' ');
        String first = sp >= 0 ? rest.substring(0, sp) : rest;
        return TITLE_DECORATION_WORDS.contains(first);
    }

    /** Artist identity (GPT audit 2027-01-02): credited-part
     *  exact match, never substring -- contains() passed
     *  "plaza" inside "tiioki plaza" (a different singer).
     *  A collaboration passes from either side ("PLAZA" vs
     *  "PLAZA & SHADOW" and the reverse); channel suffixes
     *  ("PLAZA - Topic", "PLAZAVEVO") are stripped. Web mirror
     *  is enrichedArtistMatches in useITunes.ts, which also
     *  allows the near-spelling rule; native stays exact-part
     *  only, so a miss here just keeps the raw thumbnail. */
    static boolean artistIdentityOk(String hitArtist,
                                    String artist) {
        String hit = normalize(stripChannelSuffix(hitArtist));
        String target = normalize(stripChannelSuffix(artist));
        if (hit.isEmpty() || target.isEmpty()) return false;
        if (hit.equals(target)) return true;
        for (String part : creditedParts(hitArtist)) {
            if (part.equals(target)) return true;
        }
        for (String part : creditedParts(artist)) {
            if (part.equals(hit)) return true;
        }
        return false;
    }

    private static String stripChannelSuffix(String name) {
        if (name == null) return "";
        return name.replaceAll("(?i)\\s*-\\s*topic\\s*$", "")
                .replaceAll("(?i)vevo\\s*$", "")
                .trim();
    }

    /** Normalized credited parts of a joined credit, split on
     *  the same separators as web splitArtistNames (comma, &,
     *  middle dot, x, semicolon, pipe, spaced slash,
     *  feat/ft/featuring/with). Protected band names with a
     *  separator inside ("Earth, Wind & Fire") still match
     *  via the whole-string equality above; a protected name
     *  inside a longer collab credit may miss natively and
     *  keep the raw thumbnail. */
    private static List<String> creditedParts(String credit) {
        List<String> out = new ArrayList<>();
        if (credit == null) return out;
        String[] raw = credit.split(
                "(?i),|&|\u2022|\u00d7|;|\\|"
                        + "|\\s+/\\s*|\\s*/\\s+"
                        + "|\\bfeat\\.?\\b|\\bft\\.?\\b"
                        + "|\\bfeaturing\\b|\\bwith\\b");
        for (String part : raw) {
            String norm = normalize(stripChannelSuffix(part));
            if (!norm.isEmpty() && !out.contains(norm)) {
                out.add(norm);
            }
        }
        return out;
    }
}
