package com.flute.music;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native artist-page data legs (2026-12-24): the Artist page's
 * iTunes legs and the YouTube artist-browse fallback fetch +
 * parse here instead of in the WebView, on the FluteSearchNative
 * pattern (per-leg cache + in-flight dedupe + offline fast-fail
 * + bounded answer). The web side only displays: every payload
 * carries the exact shape the web hooks already return, so
 * ArtistPage / Dhun / play see no change.
 *
 *   itunes-artist-search      {hits:[{id,name,genre}]}
 *   itunes-artist-lookup      {artist, albums, tracks}
 *   itunes-albums-artist-term {albums}   (album fallback leg)
 *   itunes-album-search       {albums}   (direct album leg)
 *   yt-artist-browse          {page:{name,banner,tracks,albums},
 *                              audience:{value,kind}|null}
 *
 * Identity stays in ONE place — the web lib (artistSearch.ts
 * exact/near rule, itunesAlbums.ts pick/rank) — exactly like
 * FluteSearchNative leaves ranking on the web. This class never
 * decides WHO the artist is; it returns the same hit/album rows
 * the web fetch returned and the same web code picks. That is
 * what keeps the exact/near rule identical: there is no second
 * copy of it to drift. (Avatar/audience identity likewise runs
 * the web strong-match over the native search hits; the Deezer
 * photo leg already has its native strong-match port in
 * FluteBridge.searchArtistImage.)
 *
 * iTunes discipline mirrors hooks/useITunes.ts gate-for-gate:
 * success cached 10 min, max 2 concurrent with 200 ms start
 * spacing, one 5xx retry after 800 ms (403/429 fail fast), and
 * the circuit breaker — 3 straight network/429 failures cool
 * iTunes down for 45 s, during which legs fail fast with
 * status 429 + coolingDown (cached answers still serve) so the
 * YouTube fallback runs instead of a retry storm. Error text
 * is the web text ("iTunes HTTP 429", "iTunes cooling down
 * (rate limit)") because ArtistPage pattern-matches it.
 * NOTE: the remaining web iTunes legs (enrichment / genre /
 * cover / Home shelves) still run through the web gate, so two
 * gates share one rate limit until those legs move too.
 *
 * YT browse reuses InnerTubeClient.browse + its parseSearch /
 * parseAlbums (same parsers the native search legs use); the
 * header name/banner and the audience line are parsed here,
 * mirroring loadYouTubeArtistPageOnce / audienceFromBrowseHeader
 * in useYouTube.ts. Success cached 5 min (the page browse and
 * the audience browse of one open share it), an empty page
 * 30 s, errors never cached (the web retry must re-fetch).
 *
 * Cache is memory-only and dropped on trim (clearCaches, wired
 * in FluteApplication.onTrimMemory); the cooldown is NOT
 * cleared on trim — it is rate-limit state, and clearing it
 * under memory pressure would re-storm iTunes.
 *
 * Payload JSON has NO requestId (bridge adds it), mirroring
 * FluteSearchNative. No sped-up/slowed filtering anywhere:
 * rows pass through in source order, exactly as the web legs
 * returned them.
 */
final class FluteArtistNative {

    interface Callback {
        /** Payload JSON WITHOUT requestId; the bridge adds it. */
        void onPayload(String payloadJson);
    }

    private FluteArtistNative() {}

    // ---- kinds (also the cache-key prefix + log label) ----
    static final String ITUNES_ARTIST_SEARCH = "itunes-artist-search";
    static final String ITUNES_ARTIST_LOOKUP = "itunes-artist-lookup";
    static final String ITUNES_ALBUMS_ARTIST_TERM =
            "itunes-albums-artist-term";
    static final String ITUNES_ALBUM_SEARCH = "itunes-album-search";
    static final String YT_ARTIST_BROWSE = "yt-artist-browse";

    private static final String API_BASE = "https://itunes.apple.com";

    // ---- bounds / TTLs (web gate values, see class comment) ----
    private static final long ITUNES_CACHE_TTL_MS = 10L * 60L * 1000L;
    private static final long BROWSE_CACHE_TTL_MS = 5L * 60L * 1000L;
    private static final long BROWSE_EMPTY_TTL_MS = 30L * 1000L;
    private static final int CACHE_MAX = 48;
    private static final int MAX_WAITERS_PER_KEY = 16;
    private static final int MAX_QUERY_CHARS = 200;
    private static final long COOLDOWN_MS = 45_000L;
    private static final int COOLDOWN_FAIL_STREAK = 3;
    private static final int ITUNES_MAX_CONCURRENT = 2;
    private static final long ITUNES_SPACING_MS = 200L;

    // Leg deadlines = the web legs' fetchITunesRetry caps.
    private static final int SEARCH_LEG_MS = 6000;
    private static final int ALBUM_LEG_MS = 5000;
    private static final int LOOKUP_LEG_MS = 5000;

    /** Own browse client: browse() has no generation gate, and a
     *  cold client browses exactly like the bridge's does. */
    private static final InnerTubeClient BROWSE_CLIENT =
            new InnerTubeClient();

    private static final ExecutorService EXECUTOR =
            Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "flute-artist-native");
                t.setDaemon(true);
                return t;
            });

    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "flute-artist-watchdog");
                t.setDaemon(true);
                return t;
            });

    // ---- cache + in-flight + cooldown (guarded by LOCK) ----
    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Entry> CACHE =
            new LinkedHashMap<>(16, 0.75f, true);
    private static final Map<String, Fetch> IN_FLIGHT =
            new HashMap<>();
    private static int itunesFailStreak = 0;
    private static long itunesCooldownUntil = 0L;

    // ---- iTunes HTTP gate (guarded by GATE_LOCK) ----
    private static final Object GATE_LOCK = new Object();
    private static int gateActive = 0;
    private static long gateLastStart = 0L;

    private static final class Entry {
        final String payloadJson;
        final long ttlMs;
        final long atMs;
        /** When the fetch that produced this entry STARTED:
         *  a late result from an older fetch must not
         *  overwrite a newer fetch's cached entry. */
        final long fetchStartedAtMs;

        Entry(String payloadJson, long ttlMs, long atMs,
              long fetchStartedAtMs) {
            this.payloadJson = payloadJson;
            this.ttlMs = ttlMs;
            this.atMs = atMs;
            this.fetchStartedAtMs = fetchStartedAtMs;
        }

        boolean fresh(long nowMs) {
            return nowMs - atMs < ttlMs;
        }
    }

    private static final class Fetch {
        final List<Callback> waiters = new ArrayList<>();
        boolean answered = false; // guarded by LOCK
    }

    /** One iTunes failure with the web leg's status semantics. */
    private static final class ITunesException extends Exception {
        final int status;
        final boolean coolingDown;

        ITunesException(String message, int status,
                        boolean coolingDown) {
            super(message);
            this.status = status;
            this.coolingDown = coolingDown;
        }
    }

    // ------------------------------------------------------------------
    // Entry point (bridge calls this; offlineNow is the bridge's
    // provably-offline read, same as the search legs)
    // ------------------------------------------------------------------

    static void request(String kind, String argJson,
                        boolean offlineNow, Callback cb) {
        if (cb == null) return;
        final JSONObject arg;
        try {
            arg = new JSONObject(argJson == null ? "{}" : argJson);
        } catch (Exception bad) {
            deliverOne(cb, errorPayload(kind,
                    "native artist: bad arg", 0, false));
            return;
        }
        final String key;
        final long answerTimeoutMs;
        switch (kind == null ? "" : kind) {
            case ITUNES_ARTIST_SEARCH: {
                String q = normalize(arg.optString("query", ""));
                if (!validQuery(q)) { badQuery(kind, cb); return; }
                key = kind + "\n" + q.toLowerCase(Locale.ROOT)
                        + "\n" + clampLimit(arg, 25);
                answerTimeoutMs = 9_500L;
                break;
            }
            case ITUNES_ALBUMS_ARTIST_TERM:
            case ITUNES_ALBUM_SEARCH: {
                String q = normalize(arg.optString("query", ""));
                if (!validQuery(q)) { badQuery(kind, cb); return; }
                key = kind + "\n" + q.toLowerCase(Locale.ROOT)
                        + "\n" + clampLimit(arg, 25);
                answerTimeoutMs = 8_500L;
                break;
            }
            case ITUNES_ARTIST_LOOKUP: {
                long id = arg.optLong("artistId", 0L);
                if (id <= 0) { badQuery(kind, cb); return; }
                key = kind + "\n" + id;
                answerTimeoutMs = 8_500L;
                break;
            }
            case YT_ARTIST_BROWSE: {
                String browseId = arg.optString("browseId", "").trim();
                if (browseId.isEmpty()
                        || browseId.length() > MAX_QUERY_CHARS) {
                    badQuery(kind, cb);
                    return;
                }
                key = kind + "\n" + browseId;
                answerTimeoutMs = 12_000L;
                break;
            }
            default:
                deliverOne(cb, errorPayload(kind,
                        "native artist: bad kind", 0, false));
                return;
        }

        // Exactly one of: cached / busy / joined / startFetch /
        // offline — decided atomically under LOCK (search pattern).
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
            DiagnosticsLog.log("ARTIST", "native cache-hit kind="
                    + kind + " (network zero)");
            deliverOne(cb, cached.payloadJson);
            return;
        }
        if (busy) {
            deliverOne(cb, errorPayload(kind,
                    "native artist: busy", 0, false));
            return;
        }
        if (joined) {
            DiagnosticsLog.log("ARTIST", "native joined in-flight"
                    + " kind=" + kind
                    + " (shared fetch, no second network call)");
            return;
        }
        if (startFetch == null) {
            // Offline + nothing cached: fast-fail, nothing cached.
            DiagnosticsLog.log("ARTIST", "native offline fast-fail"
                    + " kind=" + kind);
            deliverOne(cb, errorPayload(kind,
                    "native artist: offline", 0, false));
            return;
        }

        final Fetch fetch = startFetch;
        final long startedAtMs = System.currentTimeMillis();
        DiagnosticsLog.log("ARTIST", "native fetch kind=" + kind);
        try {
            WATCHDOG.schedule(
                    () -> onFetchTimeout(kind, key, fetch),
                    answerTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            // Watchdog refused: fetch callback still answers.
        }
        try {
            EXECUTOR.execute(() -> runFetch(kind, arg, key, fetch,
                    startedAtMs));
        } catch (Throwable t) {
            onFetchResult(kind, key, fetch,
                    errorPayload(kind, "native artist: "
                            + t.getMessage(), 0, false),
                    0L, startedAtMs);
        }
    }

    /** Drop every cached artist payload (trim). In-flight
     *  fetches still answer + refill; cooldown stays (above). */
    static void clearCaches() {
        int dropped;
        synchronized (LOCK) {
            dropped = CACHE.size();
            CACHE.clear();
        }
        if (dropped > 0) {
            DiagnosticsLog.log("ARTIST", "native artist cache"
                    + " cleared on trim (" + dropped + " entries)");
        }
    }

    // ------------------------------------------------------------------
    // Fetch orchestration
    // ------------------------------------------------------------------

    private static void runFetch(String kind, JSONObject arg,
                                 String key, Fetch fetch,
                                 long startedAtMs) {
        try {
            switch (kind) {
                case ITUNES_ARTIST_SEARCH: {
                    String q = normalize(arg.optString("query", ""));
                    int limit = clampLimit(arg, 25);
                    JSONObject res = fetchITunesRetry(
                            API_BASE + "/search?term=" + enc(q)
                                    + "&entity=musicArtist&limit="
                                    + limit,
                            SEARCH_LEG_MS);
                    JSONObject out = okPayload(kind);
                    out.put("hits", parseArtistSearch(res));
                    onFetchResult(kind, key, fetch, out.toString(),
                            ITUNES_CACHE_TTL_MS, startedAtMs);
                    break;
                }
                case ITUNES_ALBUMS_ARTIST_TERM: {
                    String q = normalize(arg.optString("query", ""));
                    int limit = clampLimit(arg, 25);
                    JSONObject res = fetchITunesRetry(
                            API_BASE + "/search?term=" + enc(q)
                                    + "&entity=album"
                                    + "&attribute=artistTerm&limit="
                                    + limit,
                            ALBUM_LEG_MS);
                    JSONObject out = okPayload(kind);
                    out.put("albums", parseAlbums(res));
                    onFetchResult(kind, key, fetch, out.toString(),
                            ITUNES_CACHE_TTL_MS, startedAtMs);
                    break;
                }
                case ITUNES_ALBUM_SEARCH: {
                    String q = normalize(arg.optString("query", ""));
                    int limit = clampLimit(arg, 25);
                    JSONObject res = fetchITunesRetry(
                            API_BASE + "/search?term=" + enc(q)
                                    + "&entity=album&limit=" + limit,
                            ALBUM_LEG_MS);
                    JSONObject out = okPayload(kind);
                    out.put("albums", parseAlbums(res));
                    onFetchResult(kind, key, fetch, out.toString(),
                            ITUNES_CACHE_TTL_MS, startedAtMs);
                    break;
                }
                case ITUNES_ARTIST_LOOKUP:
                    runLookup(arg.optLong("artistId", 0L), kind, key,
                            fetch, startedAtMs);
                    break;
                case YT_ARTIST_BROWSE:
                    runBrowse(arg.optString("browseId", "").trim(),
                            kind, key, fetch, startedAtMs);
                    break;
                default:
                    onFetchResult(kind, key, fetch,
                            errorPayload(kind,
                                    "native artist: bad kind",
                                    0, false),
                            0L, startedAtMs);
                    break;
            }
        } catch (ITunesException e) {
            // Errors are never cached (web gate rule); the
            // cooldown, not a cached error, stops the storm.
            onFetchResult(kind, key, fetch,
                    errorPayload(kind, e.getMessage(), e.status,
                            e.coolingDown),
                    0L, startedAtMs);
        } catch (Throwable t) {
            onFetchResult(kind, key, fetch,
                    errorPayload(kind, "native artist: "
                            + t.getMessage(), 0, false),
                    0L, startedAtMs);
        }
    }

    /** Lookup: albums + songs legs in parallel, settled
     *  independently — a failed songs leg no longer kills the
     *  albums (or vice versa); error only when BOTH fail, and
     *  then it is the albums leg's error, exactly as
     *  useITunesArtist throws albumsLeg.reason. */
    private static void runLookup(final long artistId, String kind,
                                  String key, Fetch fetch,
                                  long startedAtMs) {
        final JSONObject[] legs = new JSONObject[2];
        final ITunesException[] legErrors = new ITunesException[2];
        Thread albumsThread = new Thread(() -> {
            try {
                legs[0] = fetchITunesRetry(
                        API_BASE + "/lookup?id=" + artistId
                                + "&entity=album&limit=200",
                        LOOKUP_LEG_MS);
            } catch (ITunesException e) {
                legErrors[0] = e;
            } catch (Throwable t) {
                legErrors[0] = new ITunesException(
                        "native artist: " + t.getMessage(),
                        0, false);
            }
        }, "flute-artist-lookup-albums");
        albumsThread.setDaemon(true);
        albumsThread.start();
        try {
            legs[1] = fetchITunesRetry(
                    API_BASE + "/lookup?id=" + artistId
                            + "&entity=song&limit=200",
                    LOOKUP_LEG_MS);
        } catch (ITunesException e) {
            legErrors[1] = e;
        } catch (Throwable t) {
            legErrors[1] = new ITunesException(
                    "native artist: " + t.getMessage(), 0, false);
        }
        try {
            // Bounded join: each leg is deadline-capped, so this
            // only guards a wedged socket past its own timeout.
            albumsThread.join(LOOKUP_LEG_MS + 4_000L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        if (legs[0] == null && legs[1] == null) {
            ITunesException e = legErrors[0] != null
                    ? legErrors[0] : legErrors[1];
            onFetchResult(kind, key, fetch,
                    errorPayload(kind,
                            e != null ? e.getMessage()
                                    : "Artist lookup failed",
                            e != null ? e.status : 0,
                            e != null && e.coolingDown),
                    0L, startedAtMs);
            return;
        }
        try {
            JSONObject out = parseLookup(legs[0], legs[1]);
            out.put("kind", kind);
            out.put("error", "");
            out.put("status", 0);
            // Partial failure stays visible in diagnostics; the
            // page still opens with the leg that answered.
            String legError = legErrors[0] != null
                    ? "albums: " + legErrors[0].getMessage()
                    : legErrors[1] != null
                            ? "songs: " + legErrors[1].getMessage()
                            : "";
            out.put("legError", legError);
            onFetchResult(kind, key, fetch, out.toString(),
                    ITUNES_CACHE_TTL_MS, startedAtMs);
        } catch (Throwable t) {
            onFetchResult(kind, key, fetch,
                    errorPayload(kind, "native artist: "
                            + t.getMessage(), 0, false),
                    0L, startedAtMs);
        }
    }

    /** YT artist browse: InnerTubeClient.browse reused, parse
     *  native (header/banner/tracks/albums/audience). */
    private static void runBrowse(String browseId, String kind,
                                  String key, Fetch fetch,
                                  long startedAtMs) {
        BROWSE_CLIENT.browse(browseId, "", (json, clientUsed,
                error) -> {
            if (json == null) {
                String err = error == null || error.isEmpty()
                        ? "native artist browse: empty response"
                        : error;
                // Not cached: loadYouTubeArtistPage retries a
                // fast failure once and must really re-fetch.
                onFetchResult(kind, key, fetch,
                        errorPayload(kind, err, 0, false),
                        0L, startedAtMs);
                return;
            }
            try {
                JSONObject out = parseArtistBrowse(json);
                out.put("kind", kind);
                out.put("error", "");
                out.put("status", 0);
                out.put("clientUsed",
                        clientUsed == null ? "" : clientUsed);
                JSONObject page = out.optJSONObject("page");
                boolean empty = page == null
                        || (page.optString("name", "").isEmpty()
                                && page.optJSONArray("tracks")
                                        .length() == 0
                                && page.optJSONArray("albums")
                                        .length() == 0);
                onFetchResult(kind, key, fetch, out.toString(),
                        empty ? BROWSE_EMPTY_TTL_MS
                                : BROWSE_CACHE_TTL_MS,
                        startedAtMs);
            } catch (Throwable t) {
                onFetchResult(kind, key, fetch,
                        errorPayload(kind, "native artist: "
                                + t.getMessage(), 0, false),
                        0L, startedAtMs);
            }
        });
    }

    /** Fetch finished. Cache it (ttlMs > 0) even if the watchdog
     *  already answered the waiters — the next identical leg
     *  then hits the cache. */
    private static void onFetchResult(String kind, String key,
                                      Fetch fetch, String payload,
                                      long ttlMs, long startedAtMs) {
        List<Callback> waiters;
        synchronized (LOCK) {
            if (ttlMs > 0) {
                Entry existing = CACHE.get(key);
                if (existing == null
                        || existing.fetchStartedAtMs
                                <= startedAtMs) {
                    CACHE.put(key, new Entry(payload, ttlMs,
                            System.currentTimeMillis(),
                            startedAtMs));
                }
                while (CACHE.size() > CACHE_MAX) {
                    Iterator<String> it =
                            CACHE.keySet().iterator();
                    if (!it.hasNext()) break;
                    it.next();
                    it.remove();
                }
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
        DiagnosticsLog.log("ARTIST", "native fetch done kind="
                + kind + " waiters=" + waiters.size() + " in "
                + (System.currentTimeMillis() - startedAtMs)
                + "ms");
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
        // Not cached: a timeout is not an answer about the
        // artist; the late fetch result still fills the cache.
        DiagnosticsLog.log("ARTIST", "native fetch TIMEOUT kind="
                + kind + " waiters=" + waiters.size()
                + " — error answer, web fallback legs take over");
        deliverAll(waiters, errorPayload(kind,
                "native artist: timeout", 0, false));
    }

    // ------------------------------------------------------------------
    // iTunes transport — useITunes.ts gate, native
    // ------------------------------------------------------------------

    /** fetchITunesRetry mirror: one retry for a transient 5xx
     *  after 800 ms; 403/429 fail fast (more calls only deepen
     *  the rate limit); no retry in cooldown, after a slow
     *  failure, or on a network error. */
    private static JSONObject fetchITunesRetry(String url, int ms)
            throws ITunesException {
        long start = System.currentTimeMillis();
        try {
            return fetchITunes(url, ms);
        } catch (ITunesException e) {
            long elapsed = System.currentTimeMillis() - start;
            boolean transient5xx = e.status >= 500;
            if (!transient5xx || e.coolingDown
                    || elapsed >= 2500L) {
                throw e;
            }
            DiagnosticsLog.log("ARTIST", "iTunes " + e.getMessage()
                    + " in " + elapsed
                    + "ms — retrying once after 800ms");
            try {
                Thread.sleep(800L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                throw e;
            }
            return fetchITunes(url, ms);
        }
    }

    private static JSONObject fetchITunes(String url, int ms)
            throws ITunesException {
        synchronized (LOCK) {
            if (System.currentTimeMillis() < itunesCooldownUntil) {
                throw new ITunesException(
                        "iTunes cooling down (rate limit)",
                        429, true);
            }
        }
        // GPT audit 2027-01-02: the leg deadline (ms) covers
        // the gate queue too. The gate used to wait up to 15s
        // against an 8.5-9.5s watchdog, then open a connection
        // whose answer nobody was still waiting for.
        long deadlineMs = System.currentTimeMillis() + ms;
        gateAcquire(deadlineMs);
        try {
            long remainingMs =
                    deadlineMs - System.currentTimeMillis();
            if (remainingMs <= 0) {
                throw new ITunesException(
                        "iTunes timeout (gate queue)", 0, false);
            }
            return fetchITunesNetwork(url,
                    (int) Math.max(1L, remainingMs));
        } finally {
            gateRelease();
        }
    }

    /** Max 2 concurrent, 200 ms between starts (web gate). All
     *  artist legs are the web gate's priority 0, so FIFO among
     *  themselves is the whole rule here. */
    private static void gateAcquire(long deadline)
            throws ITunesException {
        synchronized (GATE_LOCK) {
            while (true) {
                long now = System.currentTimeMillis();
                long spacingWait =
                        ITUNES_SPACING_MS - (now - gateLastStart);
                if (gateActive < ITUNES_MAX_CONCURRENT
                        && spacingWait <= 0) {
                    gateActive++;
                    gateLastStart = now;
                    return;
                }
                long waitMs = gateActive >= ITUNES_MAX_CONCURRENT
                        ? 100L : Math.max(1L, spacingWait);
                if (now + waitMs > deadline) {
                    throw new ITunesException(
                            "iTunes timeout (gate queue)", 0, false);
                }
                try {
                    GATE_LOCK.wait(waitMs);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    throw new ITunesException(
                            "iTunes aborted", 0, false);
                }
            }
        }
    }

    private static void gateRelease() {
        synchronized (GATE_LOCK) {
            if (gateActive > 0) gateActive--;
            GATE_LOCK.notifyAll();
        }
    }

    private static JSONObject fetchITunesNetwork(String url, int ms)
            throws ITunesException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(Math.min(ms, 4000));
            conn.setReadTimeout(ms);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            int status = conn.getResponseCode();
            // Overall leg deadline, not just per-read: a slow-
            // drip body must not outlive the web leg's abort.
            long deadline = System.currentTimeMillis() + ms;
            // Wire bytes gino (2026-12-30 Baaki audit): ye leg
            // pehle gina hi nahi jata tha.
            FluteDataUsage.WireReader wire = FluteDataUsage.openWire(conn,
                    status >= 400 ? conn.getErrorStream()
                            : conn.getInputStream());
            String body;
            try {
                body = readBody(wire.stream, deadline);
            } finally {
                FluteDataUsage.noteSearchHomeBytes(wire.wireBytes());
            FluteDataUsage.noteHostBytes(url, wire.wireBytes());
            }
            if (status < 200 || status >= 300) {
                // An HTTP error is a FAILURE, not an empty result
                // (web rule): a 429 body parsed as JSON has no
                // results array and would settle as "no artist".
                if (status == 429) noteITunesFailure();
                throw new ITunesException(
                        "iTunes HTTP " + status, status, false);
            }
            synchronized (LOCK) {
                itunesFailStreak = 0;
            }
            return new JSONObject(body);
        } catch (ITunesException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            // Web: a timeout abort does not feed the fail streak.
            throw new ITunesException(
                    "iTunes timeout " + ms + "ms", 0, false);
        } catch (IOException e) {
            // Web TypeError ("Failed to fetch") feeds the streak:
            // on iTunes that is the rate limiter answering
            // without CORS headers.
            noteITunesFailure();
            throw new ITunesException(
                    "iTunes network: " + e.getMessage(), 0, false);
        } catch (Exception e) {
            throw new ITunesException(
                    "iTunes parse: " + e.getMessage(), 0, false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void noteITunesFailure() {
        synchronized (LOCK) {
            itunesFailStreak++;
            if (itunesFailStreak >= COOLDOWN_FAIL_STREAK
                    && System.currentTimeMillis()
                            >= itunesCooldownUntil) {
                itunesCooldownUntil =
                        System.currentTimeMillis() + COOLDOWN_MS;
                itunesFailStreak = 0;
                DiagnosticsLog.log("NETWORK",
                        "iTunes rate-limit cooldown 45s (native)"
                        + " — legs fail fast, cached answers +"
                        + " YouTube fallback carry the page");
            }
        }
    }

    private static String readBody(InputStream in, long deadlineMs)
            throws IOException {
        if (in == null) return "";
        StringBuilder body = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) > 0) {
                if (System.currentTimeMillis() > deadlineMs) {
                    throw new SocketTimeoutException(
                            "iTunes body deadline");
                }
                body.append(buf, 0, n);
                // Lookup limit=200 answers are well under this;
                // the cap only stops a hostile endless body.
                if (body.length() > 4_000_000) break;
            }
        }
        return body.toString();
    }

    // ------------------------------------------------------------------
    // Parse — shapes the web hooks already return. Package-private
    // statics so a parser test can drive them with fixtures.
    // ------------------------------------------------------------------

    /** searchITunesArtists rows: {id, name, genre}. */
    static JSONArray parseArtistSearch(JSONObject res)
            throws Exception {
        JSONArray out = new JSONArray();
        JSONArray results = res == null ? null
                : res.optJSONArray("results");
        if (results == null) return out;
        for (int i = 0; i < results.length(); i++) {
            JSONObject a = results.optJSONObject(i);
            if (a == null) continue;
            long id = a.optLong("artistId", 0L);
            String name = a.optString("artistName", "");
            if (id == 0 || name.isEmpty()) continue;
            JSONObject hit = new JSONObject();
            hit.put("id", id);
            hit.put("name", name);
            String genre = a.optString("primaryGenreName", "");
            hit.put("genre", genre.isEmpty() ? "Artist" : genre);
            out.put(hit);
        }
        return out;
    }

    /** Album rows (ITunesAlbum shape), collection rows only,
     *  deduped by collectionId — the web collect() rule. */
    static JSONArray parseAlbums(JSONObject res) throws Exception {
        JSONArray out = new JSONArray();
        JSONArray results = res == null ? null
                : res.optJSONArray("results");
        if (results == null) return out;
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < results.length(); i++) {
            JSONObject r = results.optJSONObject(i);
            if (r == null) continue;
            if (!"collection".equals(r.optString("wrapperType", ""))) {
                continue;
            }
            long collectionId = r.optLong("collectionId", 0L);
            if (collectionId == 0 || seen.contains(collectionId)) {
                continue;
            }
            seen.add(collectionId);
            out.put(albumJson(r));
        }
        return out;
    }

    private static JSONObject albumJson(JSONObject r)
            throws Exception {
        JSONObject a = new JSONObject();
        a.put("wrapperType", "collection");
        a.put("collectionType",
                r.optString("collectionType", "Album"));
        a.put("artistId", r.optLong("artistId", 0L));
        a.put("collectionId", r.optLong("collectionId", 0L));
        a.put("artistName", r.optString("artistName", ""));
        a.put("collectionName", r.optString("collectionName", ""));
        a.put("artworkUrl100", r.optString("artworkUrl100", ""));
        a.put("artworkUrl60", r.optString("artworkUrl60", ""));
        a.put("releaseDate", r.optString("releaseDate", ""));
        a.put("trackCount", r.optInt("trackCount", 0));
        a.put("primaryGenreName",
                r.optString("primaryGenreName", ""));
        a.put("collectionViewUrl",
                r.optString("collectionViewUrl", ""));
        a.put("artistViewUrl", r.optString("artistViewUrl", ""));
        return a;
    }

    /** useITunesArtist result: {artist, albums, tracks}. Either
     *  leg may be null (settled independently, above). */
    static JSONObject parseLookup(JSONObject albumsRes,
                                  JSONObject tracksRes)
            throws Exception {
        JSONObject out = new JSONObject();
        JSONObject artist = findWrapper(albumsRes, "artist");
        if (artist == null) artist = findWrapper(tracksRes, "artist");
        if (artist != null) {
            JSONObject a = new JSONObject();
            a.put("wrapperType", "artist");
            a.put("artistId", artist.optLong("artistId", 0L));
            a.put("artistName",
                    artist.optString("artistName", ""));
            a.put("primaryGenreName",
                    artist.optString("primaryGenreName", ""));
            a.put("artistLinkUrl",
                    artist.optString("artistLinkUrl", ""));
            out.put("artist", a);
        } else {
            out.put("artist", JSONObject.NULL);
        }
        out.put("albums", parseAlbums(albumsRes));
        JSONArray tracks = new JSONArray();
        JSONArray results = tracksRes == null ? null
                : tracksRes.optJSONArray("results");
        if (results != null) {
            for (int i = 0; i < results.length(); i++) {
                JSONObject r = results.optJSONObject(i);
                if (r == null) continue;
                if (!"track".equals(r.optString("wrapperType", ""))) {
                    continue;
                }
                tracks.put(trackJson(r));
            }
        }
        out.put("tracks", tracks);
        return out;
    }

    private static JSONObject findWrapper(JSONObject res,
                                          String wrapperType) {
        JSONArray results = res == null ? null
                : res.optJSONArray("results");
        if (results == null) return null;
        for (int i = 0; i < results.length(); i++) {
            JSONObject r = results.optJSONObject(i);
            if (r != null && wrapperType.equals(
                    r.optString("wrapperType", ""))) {
                return r;
            }
        }
        return null;
    }

    /** transformTrack (useITunes.ts), field for field. */
    private static JSONObject trackJson(JSONObject item)
            throws Exception {
        JSONObject t = new JSONObject();
        t.put("id", String.valueOf(item.optLong("trackId", 0L)));
        t.put("title", item.optString("trackName", ""));
        t.put("artist", item.optString("artistName", ""));
        t.put("album", item.optString("collectionName", ""));
        t.put("artworkUrl", item.optString("artworkUrl100", "")
                .replace("100x100", "600x600"));
        t.put("previewUrl", item.optString("previewUrl", ""));
        t.put("duration",
                item.optLong("trackTimeMillis", 0L) / 1000L);
        t.put("trackId", item.optLong("trackId", 0L));
        t.put("artistId", item.optLong("artistId", 0L));
        t.put("collectionId", item.optLong("collectionId", 0L));
        String genre = item.optString("primaryGenreName", "");
        if (!genre.isEmpty()) t.put("genre", genre);
        String releaseDate = item.optString("releaseDate", "");
        if (!releaseDate.isEmpty()) {
            t.put("releaseDate", releaseDate);
        }
        return t;
    }

    /** YouTubeArtistPage (minus avatar — the avatar chain stays
     *  web-side over its own native legs) + audience.
     *  Tracks/albums reuse InnerTubeClient's parsers, the same
     *  ones behind the native search legs. */
    static JSONObject parseArtistBrowse(JSONObject res)
            throws Exception {
        String name = "";
        String banner = "";
        for (JSONObject header : collectHeaders(res)) {
            String title = runsText(header.optJSONObject("title"));
            if (!title.isEmpty()) name = title;
            JSONObject thumb = header.optJSONObject("thumbnail");
            JSONObject renderer = thumb == null ? null
                    : thumb.optJSONObject("musicThumbnailRenderer");
            String url = widestThumb(renderer == null ? null
                    : renderer.optJSONObject("thumbnail"));
            if (!url.isEmpty()) banner = url;
            if (!name.isEmpty()) break;
        }
        JSONArray tracks = new JSONArray();
        List<InnerTubeClient.Track> parsedTracks =
                InnerTubeClient.parseSearch(res);
        for (int i = 0; i < parsedTracks.size() && i < 10; i++) {
            tracks.put(parsedTracks.get(i).toJson());
        }
        JSONArray albums = new JSONArray();
        for (InnerTubeClient.Album a
                : InnerTubeClient.parseAlbums(res)) {
            albums.put(a.toJson());
        }
        JSONObject page = new JSONObject();
        page.put("name", name);
        page.put("banner", banner);
        page.put("tracks", tracks);
        page.put("albums", albums);
        JSONObject out = new JSONObject();
        out.put("page", page);
        JSONObject audience = audienceFromBrowseHeader(res);
        out.put("audience",
                audience == null ? JSONObject.NULL : audience);
        return out;
    }

    private static List<JSONObject> collectHeaders(JSONObject res) {
        List<JSONObject> headers = new ArrayList<>();
        collect(res, "musicImmersiveHeaderRenderer", headers);
        collect(res, "musicVisualHeaderRenderer", headers);
        collect(res, "musicHeaderRenderer", headers);
        return headers;
    }

    /** audienceFromBrowseHeader (useYouTube.ts): labelled figure
     *  only, bio description subtree skipped, monthly wins over
     *  subscribers. Null when no labelled figure exists — a
     *  number is never invented or mislabelled. */
    static JSONObject audienceFromBrowseHeader(JSONObject res) {
        JSONObject[] subscribers = new JSONObject[1];
        for (JSONObject header : collectHeaders(res)) {
            JSONObject hit = scanAudience(header, 0, subscribers);
            if (hit != null) return hit;
        }
        return subscribers[0];
    }

    private static JSONObject scanAudience(Object node, int depth,
                                           JSONObject[] subscribers) {
        if (node == null || depth > 8) return null;
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject hit =
                        scanAudience(arr.opt(i), depth + 1,
                                subscribers);
                if (hit != null) return hit;
            }
            return null;
        }
        if (!(node instanceof JSONObject)) return null;
        JSONObject rec = (JSONObject) node;
        String text = runsText(rec);
        if (!text.isEmpty()) {
            JSONObject hit = parseAudienceLine(text);
            if (hit != null && "monthly".equals(
                    hit.optString("kind", ""))) {
                return hit;
            }
            if (hit != null && subscribers[0] == null) {
                subscribers[0] = hit;
            }
        }
        JSONArray names = rec.names();
        if (names == null) return null;
        for (int i = 0; i < names.length(); i++) {
            String k = names.optString(i);
            if ("description".equals(k)) continue;
            JSONObject hit =
                    scanAudience(rec.opt(k), depth + 1, subscribers);
            if (hit != null) return hit;
        }
        return null;
    }

    private static final Pattern AUDIENCE_LINE = Pattern.compile(
            "([\\d][\\d,.]*\\s*[KMB]?)\\s+"
                    + "(monthly\\s+(?:listeners|audience)"
                    + "|subscribers)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern AUDIENCE_NUM = Pattern.compile(
            "([\\d,.]+)\\s*([KMB])?\\b",
            Pattern.CASE_INSENSITIVE);

    /** parseAudienceLine (useYouTube.ts). */
    static JSONObject parseAudienceLine(String text) {
        if (text == null) return null;
        Matcher m = AUDIENCE_LINE.matcher(text);
        if (!m.find()) return null;
        long value = parseAudience(m.group(1));
        if (value == 0) return null;
        try {
            JSONObject out = new JSONObject();
            out.put("value", value);
            out.put("kind", m.group(2).toLowerCase(Locale.ROOT)
                    .startsWith("monthly")
                    ? "monthly" : "subscribers");
            return out;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** parseAudience (useYouTube.ts). */
    static long parseAudience(String text) {
        if (text == null) return 0L;
        Matcher m = AUDIENCE_NUM.matcher(text);
        if (!m.find()) return 0L;
        try {
            double num = Double.parseDouble(
                    m.group(1).replace(",", ""));
            if (!Double.isFinite(num)) return 0L;
            double mult = 1.0;
            if (m.group(2) != null) {
                switch (m.group(2).toUpperCase(Locale.ROOT)) {
                    case "K": mult = 1e3; break;
                    case "M": mult = 1e6; break;
                    case "B": mult = 1e9; break;
                    default: break;
                }
            }
            return Math.round(num * mult);
        } catch (Exception ignored) {
            return 0L;
        }
    }

    // ---- small JSON helpers (InnerTubeClient mirrors) ----

    private static void collect(Object node, String key,
                                List<JSONObject> out) {
        collect(node, key, out, 0);
    }

    private static void collect(Object node, String key,
                                List<JSONObject> out, int depth) {
        if (depth > 48) return;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            if (o.has(key) && o.opt(key) instanceof JSONObject) {
                out.add(o.optJSONObject(key));
            }
            JSONArray names = o.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    collect(o.opt(names.optString(i)), key, out,
                            depth + 1);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                collect(a.opt(i), key, out, depth + 1);
            }
        }
    }

    private static String runsText(JSONObject textObj) {
        if (textObj == null) return "";
        JSONArray runs = textObj.optJSONArray("runs");
        if (runs == null) return textObj.optString("simpleText", "");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject run = runs.optJSONObject(i);
            if (run != null) sb.append(run.optString("text", ""));
        }
        return sb.toString().trim();
    }

    /** Banner thumb: widest URL, RAW — never square-cropped or
     *  size-rewritten (the header thumbnail is the wide banner,
     *  up to 2880x1200; InnerTubeClient.lastThumb would square
     *  it, which is why this is not that helper). */
    private static String widestThumb(JSONObject thumbObj) {
        if (thumbObj == null) return "";
        JSONArray thumbs = thumbObj.optJSONArray("thumbnails");
        if (thumbs == null) return "";
        String best = "";
        int bestW = -1;
        for (int i = 0; i < thumbs.length(); i++) {
            JSONObject t = thumbs.optJSONObject(i);
            if (t == null) continue;
            String url = t.optString("url", "");
            if (url.isEmpty()) continue;
            int w = t.optInt("width", 0);
            if (w >= bestW) {
                bestW = w;
                best = url;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------
    // Payload compose + misc
    // ------------------------------------------------------------------

    private static JSONObject okPayload(String kind)
            throws Exception {
        JSONObject out = new JSONObject();
        out.put("kind", kind);
        out.put("error", "");
        out.put("status", 0);
        return out;
    }

    private static String errorPayload(String kind, String error,
                                       int status,
                                       boolean coolingDown) {
        try {
            JSONObject out = new JSONObject();
            out.put("kind", kind == null ? "" : kind);
            out.put("error", error == null
                    ? "native artist: error" : error);
            out.put("status", status);
            out.put("coolingDown", coolingDown);
            // Every list key empty so whichever web handler reads
            // it sees a well-formed empty answer + the error.
            out.put("hits", new JSONArray());
            out.put("albums", new JSONArray());
            out.put("tracks", new JSONArray());
            out.put("artist", JSONObject.NULL);
            out.put("page", JSONObject.NULL);
            out.put("audience", JSONObject.NULL);
            return out.toString();
        } catch (Exception e) {
            return "{\"kind\":\"\",\"error\":"
                    + "\"native artist: error\",\"status\":0,"
                    + "\"coolingDown\":false,\"hits\":[],"
                    + "\"albums\":[],\"tracks\":[],\"artist\":null,"
                    + "\"page\":null,\"audience\":null}";
        }
    }

    private static void badQuery(String kind, Callback cb) {
        deliverOne(cb, errorPayload(kind,
                "native artist: bad query", 0, false));
    }

    private static String normalize(String query) {
        if (query == null) return "";
        return query.trim().replaceAll("\\s+", " ");
    }

    private static boolean validQuery(String q) {
        return !q.isEmpty() && q.length() <= MAX_QUERY_CHARS;
    }

    private static int clampLimit(JSONObject arg, int fallback) {
        int limit = arg.optInt("limit", fallback);
        if (limit < 1) limit = fallback;
        return Math.min(limit, 200);
    }

    private static String enc(String q) throws Exception {
        // URLEncoder is form encoding (space -> +); iTunes
        // accepts it, and the Deezer native leg already uses it.
        return URLEncoder.encode(q, "UTF-8");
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
