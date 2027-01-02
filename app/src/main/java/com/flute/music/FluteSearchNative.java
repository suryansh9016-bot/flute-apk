package com.flute.music;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Native search backing (2026-12-22): per-query short cache +
 * in-flight dedupe + offline fast-fail + bounded answer time for
 * every InnerTube search kind the web side already expects from
 * the bridge:
 *
 *   songs            innerTubeSearch                 -> {tracks}
 *   videos           innerTubeSearchVideos           -> {tracks}
 *   artists          innerTubeSearchArtists          -> {artists}
 *   artists-filtered innerTubeSearchArtistsFiltered  -> {artists}
 *   albums-filtered  innerTubeSearchAlbumsFiltered   -> {albums}
 *
 * WHY THIS EXISTS (audit 2026-12-22): InnerTubeClient already had
 * searchArtists / searchArtistsFiltered / searchAlbumsFiltered
 * (exact Artists/Albums filter params inside InnerTubeClient),
 * and useYouTube.ts already calls the three bridge methods above
 * behind typeof guards — but FluteBridge never implemented them,
 * so on the phone the artist/album legs silently fell through to
 * the CORS-blocked web InnerTube fetch every time. Only songs +
 * videos were truly native, and those two share InnerTubeClient
 * .searchGen: the Search page fires songs + videos in parallel,
 * the videos call bumps the generation, and the songs callback
 * is then SUPPRESSED as "superseded while typing" — the web leg
 * hangs to its 15s timeout unless a web/Invidious leg wins.
 * This class fixes both once the bridge methods land (exact
 * snippet is in the batch report; FluteBridge.java is owned by
 * a parallel worker in this batch and was not touched):
 *
 *  1. SEPARATE InnerTubeClient per generation family — songs,
 *     videos, and artists/albums each own a client, so parallel
 *     songs+videos can never suppress each other. Filtered
 *     artists/albums have no generation gate in InnerTubeClient,
 *     and unfiltered artists gate only against themselves
 *     (artistGen), so they safely share the third client.
 *     visitorData is optional for /search (baseContext only
 *     attaches it when present), so a cold client searches
 *     exactly like a cold bridge client does today.
 *  2. Per-query cache: success 90 s, empty answer 20 s, error
 *     15 s (a failing query re-fired by tab switches / artist
 *     page triple-fire must not storm), offline fast-fail is
 *     NEVER cached (connectivity returns any second). Bounded
 *     64 entries, LRU evict. Repeat query / tab switch back =
 *     zero network, instant first paint.
 *  3. In-flight dedupe: parallel same kind+query callers share
 *     ONE fetch; every caller still gets its own callback (the
 *     bridge adds its requestId).
 *  4. Bounded answer: every caller is answered exactly once
 *     within ANSWER_TIMEOUT_MS (12 s < web 15 s timeout), even
 *     if InnerTubeClient's own 20 s search deadline or a
 *     generation suppression would otherwise leave it hanging.
 *     A late fetch result still fills the cache.
 *
 * Payload JSON has NO requestId (bridge adds it), mirroring
 * FluteSimilarNative: {clientUsed, error, tracks|artists|albums}.
 * Ranking stays on the web (searchRanking.ts / artistSearch.ts):
 * it needs play history + popularity legs that live there, it
 * costs microseconds, and shipping it native would need a new
 * bridge surface for zero speed gain. This class is fetch only.
 */
final class FluteSearchNative {

    interface Callback {
        /** Payload JSON WITHOUT requestId; the bridge adds it. */
        void onPayload(String payloadJson);
    }

    private FluteSearchNative() {}

    // ---- kinds (also the cache-key prefix + log label) ----
    static final String SONGS = "songs";
    static final String VIDEOS = "videos";
    static final String ARTISTS = "artists";
    static final String ARTISTS_FILTERED = "artists-filtered";
    static final String ALBUMS_FILTERED = "albums-filtered";

    // ---- bounds / TTLs ----
    private static final long SUCCESS_TTL_MS = 90L * 1000L;
    private static final long EMPTY_TTL_MS = 20L * 1000L;
    private static final long ERROR_TTL_MS = 15L * 1000L;
    private static final int CACHE_MAX = 64;
    private static final int MAX_WAITERS_PER_KEY = 16;
    private static final int MAX_QUERY_CHARS = 200;
    /** Web native-leg timeout is 15 s; answer inside it. */
    private static final long ANSWER_TIMEOUT_MS = 10_000L; // deadline 9s + 1s, web 9s ke aas-paas

    // One client per generation family (see class comment #1).
    private static final InnerTubeClient SONGS_CLIENT =
            new InnerTubeClient();
    private static final InnerTubeClient VIDEOS_CLIENT =
            new InnerTubeClient();
    private static final InnerTubeClient ARTIST_CLIENT =
            new InnerTubeClient();
    // Lazy-match alag client (2026-12-27): pehle neighbour
    // lazy-match user search wale SONGS/VIDEOS client par
    // chalta tha — uska searchGen badh kar user search ka
    // callback supersede kar deta tha, jawab kabhi aata hi
    // nahi, 12s watchdog timeout. Alag generation = user
    // search priority, lazy peeche apna kaam kare.
    private static final InnerTubeClient LAZY_SONGS_CLIENT =
            new InnerTubeClient();
    private static final InnerTubeClient LAZY_VIDEOS_CLIENT =
            new InnerTubeClient();
    static final String LAZY_SONGS = "lazy-songs";
    static final String LAZY_VIDEOS = "lazy-videos";

    /** Answer-timeout watchdog; one daemon thread is enough —
     *  tasks are tiny (drain + deliver an error payload). */
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "flute-search-watchdog");
                t.setDaemon(true);
                return t;
            });

    // ---- cache + in-flight (guarded by LOCK) ----
    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Entry> CACHE =
            new LinkedHashMap<>(16, 0.75f, true);
    private static final Map<String, Fetch> IN_FLIGHT =
            new HashMap<>();

    private static final class Entry {
        final String payloadJson;
        final boolean empty;
        final boolean error;
        final long atMs;
        /** When the fetch that produced this entry STARTED.
         *  A late result from an older fetch (watchdog already
         *  answered its waiters, a newer fetch has since
         *  cached) must not overwrite the newer entry. */
        final long fetchStartedAtMs;

        Entry(String payloadJson, boolean empty, boolean error,
              long atMs, long fetchStartedAtMs) {
            this.payloadJson = payloadJson;
            this.empty = empty;
            this.error = error;
            this.atMs = atMs;
            this.fetchStartedAtMs = fetchStartedAtMs;
        }

        boolean fresh(long nowMs) {
            long ttl = error ? ERROR_TTL_MS
                    : empty ? EMPTY_TTL_MS : SUCCESS_TTL_MS;
            return nowMs - atMs < ttl;
        }
    }

    private static final class Fetch {
        final List<Callback> waiters = new ArrayList<>();
        boolean answered = false; // guarded by LOCK
    }

    // ------------------------------------------------------------------
    // Entry points (bridge snippet calls these; offlineNow is the
    // bridge's provably-offline read, same as innerTubeSimilar)
    // ------------------------------------------------------------------

    static void searchSongs(String query, boolean offlineNow,
                            Callback cb) {
        request(SONGS, query, offlineNow, cb);
    }

    static void searchVideos(String query, boolean offlineNow,
                             Callback cb) {
        request(VIDEOS, query, offlineNow, cb);
    }

    static void searchSongsLazy(String query, Callback cb) {
        request(LAZY_SONGS, query, false, cb);
    }

    static void searchVideosLazy(String query, Callback cb) {
        request(LAZY_VIDEOS, query, false, cb);
    }

    static void searchArtists(String query, boolean offlineNow,
                              Callback cb) {
        request(ARTISTS, query, offlineNow, cb);
    }

    static void searchArtistsFiltered(String query,
                                      boolean offlineNow,
                                      Callback cb) {
        request(ARTISTS_FILTERED, query, offlineNow, cb);
    }

    static void searchAlbumsFiltered(String query,
                                     boolean offlineNow,
                                     Callback cb) {
        request(ALBUMS_FILTERED, query, offlineNow, cb);
    }

    // ------------------------------------------------------------------
    // Core
    // ------------------------------------------------------------------

    private static String normalizeQuery(String query) {
        if (query == null) return "";
        return query.trim().replaceAll("\\s+", " ");
    }

    private static String cacheKey(String kind, String query) {
        // Case/space-insensitive: "Karan  Aujla" and "karan aujla"
        // are the same YouTube search; the fetch itself still
        // sends the caller's original trimmed query.
        return kind + "\n" + query.toLowerCase(Locale.ROOT);
    }

    private static void request(String kind, String rawQuery,
                                boolean offlineNow, Callback cb) {
        if (cb == null) return;
        final String query = normalizeQuery(rawQuery);
        if (query.isEmpty() || query.length() > MAX_QUERY_CHARS) {
            deliverOne(cb, errorPayload(kind,
                    "native search: bad query"));
            return;
        }
        final String key = cacheKey(kind, query);

        // Exactly one of: cached / busy / joined / startFetch /
        // offline — decided atomically under LOCK.
        Entry cached = null;
        boolean busy = false;
        boolean joined = false;
        Fetch startFetch = null;
        synchronized (LOCK) {
            Entry e = CACHE.get(key);
            if (e != null && e.fresh(System.currentTimeMillis())) {
                cached = e;
            } else {
                if (e != null) CACHE.remove(key);
                Fetch f = IN_FLIGHT.get(key);
                if (f != null) {
                    if (f.waiters.size() >= MAX_WAITERS_PER_KEY) {
                        busy = true;
                    } else {
                        f.waiters.add(cb);
                        joined = true;
                    }
                } else if (!offlineNow) {
                    startFetch = new Fetch();
                    startFetch.waiters.add(cb);
                    IN_FLIGHT.put(key, startFetch);
                }
            }
        }

        if (cached != null) {
            DiagnosticsLog.log("SEARCH", "cache-hit kind=" + kind
                    + " query=\"" + query
                    + "\" (shared cache, network zero)"
                    + (cached.error ? " error-cached" : ""));
            deliverOne(cb, cached.payloadJson);
            return;
        }
        if (busy) {
            deliverOne(cb, errorPayload(kind, "native search: busy"));
            return;
        }
        if (joined) {
            DiagnosticsLog.log("SEARCH", "joined in-flight kind="
                    + kind + " query=\"" + query
                    + "\" (shared fetch, no second network call)");
            return;
        }
        if (startFetch == null) {
            // Offline + nothing cached: fast-fail, nothing cached,
            // web legs / played-before rows answer instead.
            DiagnosticsLog.log("SEARCH", "offline fast-fail kind="
                    + kind + " query=\"" + query + "\"");
            deliverOne(cb, errorPayload(kind, "native search: offline"));
            return;
        }

        final Fetch fetch = startFetch;
        final long startedAtMs = System.currentTimeMillis();
        DiagnosticsLog.log("SEARCH", "fetch kind=" + kind
                + " query=\"" + query + "\"");
        // Bounded answer: if InnerTubeClient never calls back
        // (generation suppression, deadline overrun), waiters get
        // an error inside the web 15 s timeout instead of hanging.
        try {
            WATCHDOG.schedule(() -> onFetchTimeout(kind, key, fetch),
                    ANSWER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            // Watchdog refused: fetch callback still answers.
        }
        try {
            startInnerTubeFetch(kind, query, (payload, empty, error) ->
                    onFetchResult(kind, key, fetch, payload, empty,
                            error, startedAtMs));
        } catch (Throwable t) {
            onFetchResult(kind, key, fetch,
                    errorPayload(kind, "native search: "
                            + t.getMessage()),
                    true, true, startedAtMs);
        }
    }

    private interface FetchDone {
        void onDone(String payloadJson, boolean empty, boolean error);
    }

    private static void startInnerTubeFetch(String kind, String query,
                                            FetchDone done) {
        switch (kind) {
            case LAZY_SONGS:
                LAZY_SONGS_CLIENT.search(query, (tracks, clientUsed, error) ->
                        done.onDone(tracksPayload(tracks, clientUsed,
                                        error),
                                tracks == null || tracks.isEmpty(),
                                error != null && !error.isEmpty()));
                break;
            case LAZY_VIDEOS:
                LAZY_VIDEOS_CLIENT.searchVideos(query,
                        (tracks, clientUsed, error) ->
                                done.onDone(tracksPayload(tracks,
                                                clientUsed, error),
                                        tracks == null
                                                || tracks.isEmpty(),
                                        error != null
                                                && !error.isEmpty()));
                break;
            case SONGS:
                SONGS_CLIENT.search(query, (tracks, clientUsed, error) ->
                        done.onDone(tracksPayload(tracks, clientUsed,
                                        error),
                                tracks == null || tracks.isEmpty(),
                                error != null && !error.isEmpty()));
                break;
            case VIDEOS:
                VIDEOS_CLIENT.searchVideos(query,
                        (tracks, clientUsed, error) ->
                                done.onDone(tracksPayload(tracks,
                                                clientUsed, error),
                                        tracks == null
                                                || tracks.isEmpty(),
                                        error != null
                                                && !error.isEmpty()));
                break;
            case ARTISTS:
                ARTIST_CLIENT.searchArtists(query,
                        (artists, clientUsed, error) ->
                                done.onDone(artistsPayload(artists,
                                                clientUsed, error),
                                        artists == null
                                                || artists.isEmpty(),
                                        error != null
                                                && !error.isEmpty()));
                break;
            case ARTISTS_FILTERED:
                ARTIST_CLIENT.searchArtistsFiltered(query,
                        (artists, clientUsed, error) ->
                                done.onDone(artistsPayload(artists,
                                                clientUsed, error),
                                        artists == null
                                                || artists.isEmpty(),
                                        error != null
                                                && !error.isEmpty()));
                break;
            case ALBUMS_FILTERED:
                ARTIST_CLIENT.searchAlbumsFiltered(query,
                        (albums, clientUsed, error) ->
                                done.onDone(albumsPayload(albums,
                                                clientUsed, error),
                                        albums == null
                                                || albums.isEmpty(),
                                        error != null
                                                && !error.isEmpty()));
                break;
            default:
                done.onDone(errorPayload(kind,
                        "native search: bad kind"), true, true);
                break;
        }
    }

    /** Fetch finished (main thread via InnerTubeClient). Cache it
     *  even if the watchdog already answered the waiters — the
     *  next identical query then hits the cache. */
    private static void onFetchResult(String kind, String key,
                                      Fetch fetch, String payload,
                                      boolean empty, boolean error,
                                      long startedAtMs) {
        List<Callback> waiters;
        synchronized (LOCK) {
            Entry existing = CACHE.get(key);
            if (existing == null
                    || existing.fetchStartedAtMs <= startedAtMs) {
                CACHE.put(key, new Entry(payload, empty, error,
                        System.currentTimeMillis(), startedAtMs));
            }
            while (CACHE.size() > CACHE_MAX) {
                Iterator<String> it = CACHE.keySet().iterator();
                if (!it.hasNext()) break;
                it.next();
                it.remove();
            }
            if (IN_FLIGHT.get(key) == fetch) IN_FLIGHT.remove(key);
            if (fetch.answered) {
                waiters = new ArrayList<>();
            } else {
                fetch.answered = true;
                waiters = new ArrayList<>(fetch.waiters);
                fetch.waiters.clear();
            }
        }
        DiagnosticsLog.log("SEARCH", "fetch done kind=" + kind
                + " empty=" + empty + " error=" + error
                + " waiters=" + waiters.size() + " in "
                + (System.currentTimeMillis() - startedAtMs) + "ms");
        deliverAll(waiters, payload);
    }

    private static void onFetchTimeout(String kind, String key,
                                       Fetch fetch) {
        List<Callback> waiters;
        synchronized (LOCK) {
            if (fetch.answered) return;
            fetch.answered = true;
            if (IN_FLIGHT.get(key) == fetch) IN_FLIGHT.remove(key);
            waiters = new ArrayList<>(fetch.waiters);
            fetch.waiters.clear();
        }
        // Not cached: a timeout is not an answer about the query;
        // the late fetch result (if any) still fills the cache.
        DiagnosticsLog.log("SEARCH", "fetch TIMEOUT "
                + ANSWER_TIMEOUT_MS + "ms kind=" + kind
                + " waiters=" + waiters.size()
                + " — error answer, web legs take over");
        deliverAll(waiters, errorPayload(kind,
                "native search: timeout " + ANSWER_TIMEOUT_MS + "ms"));
    }

    // ------------------------------------------------------------------
    // Payload compose — shapes the web handlers already parse
    // ------------------------------------------------------------------

    private static String tracksPayload(
            List<InnerTubeClient.Track> tracks, String clientUsed,
            String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("clientUsed", clientUsed == null ? "" : clientUsed);
            out.put("error", error == null ? "" : error);
            JSONArray arr = new JSONArray();
            if (tracks != null) {
                for (InnerTubeClient.Track t : tracks) {
                    if (t != null) arr.put(t.toJson());
                }
            }
            out.put("tracks", arr);
            return out.toString();
        } catch (Exception e) {
            return errorPayload(SONGS, "native search: compose failed");
        }
    }

    private static String artistsPayload(
            List<InnerTubeClient.Artist> artists, String clientUsed,
            String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("clientUsed", clientUsed == null ? "" : clientUsed);
            out.put("error", error == null ? "" : error);
            JSONArray arr = new JSONArray();
            if (artists != null) {
                for (InnerTubeClient.Artist a : artists) {
                    if (a != null) arr.put(a.toJson());
                }
            }
            out.put("artists", arr);
            return out.toString();
        } catch (Exception e) {
            return errorPayload(ARTISTS,
                    "native search: compose failed");
        }
    }

    private static String albumsPayload(
            List<InnerTubeClient.Album> albums, String clientUsed,
            String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("clientUsed", clientUsed == null ? "" : clientUsed);
            out.put("error", error == null ? "" : error);
            JSONArray arr = new JSONArray();
            if (albums != null) {
                for (InnerTubeClient.Album a : albums) {
                    if (a != null) arr.put(a.toJson());
                }
            }
            out.put("albums", arr);
            return out.toString();
        } catch (Exception e) {
            return errorPayload(ALBUMS_FILTERED,
                    "native search: compose failed");
        }
    }

    private static String errorPayload(String kind, String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("clientUsed", "");
            out.put("error",
                    error == null ? "native search: error" : error);
            // Carry every list key empty so whichever web handler
            // reads it sees a well-formed empty answer + error.
            out.put("tracks", new JSONArray());
            out.put("artists", new JSONArray());
            out.put("albums", new JSONArray());
            return out.toString();
        } catch (Exception e) {
            return "{\"clientUsed\":\"\",\"error\":"
                    + "\"native search: error\",\"tracks\":[],"
                    + "\"artists\":[],\"albums\":[]}";
        }
    }

    private static void deliverOne(Callback cb, String payload) {
        try {
            cb.onPayload(payload);
        } catch (Throwable ignored) {
            // A dead WebView callback must never kill the process.
        }
    }

    private static void deliverAll(List<Callback> waiters,
                                   String payload) {
        for (Callback cb : waiters) deliverOne(cb, payload);
    }
}
