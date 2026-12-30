package com.flute.music;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Flute v2 — direct InnerTube client (RiMusic / Kreate style).
 *
 * RiMusic does NOT go through Piped or Invidious. It talks straight to
 * YouTube Music's own private API (InnerTube):
 *   POST https://music.youtube.com/youtubei/v1/{search,player,next}
 * with a JSON body { context: { client: {...} }, ... } and the
 * X-YouTube-Client-Name / X-YouTube-Client-Version headers, and it reads
 * the audio stream URL straight out of the /player response's
 * streamingData.adaptiveFormats, then hands that URL to ExoPlayer.
 *
 * NO API KEY IS BUNDLED HERE. The ?key= param is optional: yt-dlp and
 * NewPipe currently send no key at all — the request is authenticated by
 * the context.client block + the X-YouTube-Client-* headers (see the
 * MeeTube InnerTube reference, cross-verified against yt-dlp 2026-06).
 * INNER_TUBE_API_KEY is therefore "" and is only appended if someone
 * later sets it to the public WEB_REMIX key published in yt-dlp's
 * source. Never invent a key, never paste a redacted one.
 *
 * v2.7 player ladder (Diagnostics proved the old one was blocked:
 * the plain ANDROID client payload returns HTTP 400 / LOGIN_REQUIRED
 * from YouTube's bot/PO-Token check, so ANDROID is OUT of the ladder
 * entirely). /player clients, tried in this order until one returns a
 * DIRECT url (no signatureCipher):
 *   1. ANDROID_VR 1.60.19 — the exact Oculus Quest 3 payload from the
 *      prompt (deviceMake Oculus, deviceModel Quest 3, osVersion 12L,
 *      androidSdkVersion 32, X-YouTube-Client-Name 28, the
 *      com.google.android.apps.youtube.vr.oculus UA). ANDROID_VR does
 *      not require a PO Token and returns direct unencrypted itag 251
 *      Opus / 140 M4A most reliably.
 *   2. IOS — direct URLs (X-YouTube-Client-Name 5, version 19.29.1).
 *   3. ANDROID_MUSIC — historically still returns direct audio URLs
 *      (googlevideo.com, no SABR).
 * WEB_REMIX is NOT in the player ladder: modern WEB clients most often
 * return SABR-only formats (adaptiveFormats with no direct url) — see
 * StreamResult.sabrOnly. StreamResult now also carries the exact
 * User-Agent that fetched the stream, so ExoPlayer can send the SAME
 * UA (fix for ExoPlayer code 2004 / HTTP 403). If every client fails
 * we fall through to the web player's retry chain, which logs which
 * backend served each song.
 *
 * poToken: Kreate's PlayerBody includes a hardcoded
 * serviceIntegrityDimensions.poToken. We do NOT bundle one (it is a
 * proof-of-origin token from their repo, not ours to copy). Tokens are
 * minted at runtime by the BotGuard module (FlutePoTokenManager) and
 * sent only on the matching WEB_REMIX leg — never on VR/IOS. (The old
 * empty settable poToken field was removed 2026-12-22: dead trap, a
 * stale value would have ridden every legacy-ladder request.)
 *
 * All network work runs on a single background thread; results are
 * delivered on the main thread via the Callback. Uses only
 * HttpURLConnection + org.json (both built into Android) — no new
 * Gradle dependency.
 *
 * LIVE-TEST STATUS (2026-12-03, this VM): NOT verified live. A curl
 * to music.youtube.com from this VM returned HTTP 000 (connection
 * never established; the approval for that network call timed out),
 * so no InnerTube response has been observed from here yet. The
 * parsing below is written against the documented InnerTube shapes
 * (yt-dlp / Kreate / MeeTube reference) and is unit-tested against
 * canned fixtures in tools/InnerTubeParserTest — but the first real
 * proof must be a phone test: search + play 8 songs in the new APK
 * and read Diagnostics ("InnerTube / ANDROID_MUSIC · itag 251" etc).
 */
public class InnerTubeClient {

    private static final String TAG = "FluteInnerTube";

    /** Empty on purpose — see the class comment. Do not invent a key. */
    private static final String INNER_TUBE_API_KEY = "";

    private static final String[] HOSTS = {
            "https://music.youtube.com/youtubei/v1/",
            "https://www.youtube.com/youtubei/v1/",
            "https://youtubei.googleapis.com/youtubei/v1/"
    };

    /* v2.2 ("server not connect" fix): timeouts were 12s connect + 15s
       read PER HOST, tried serially across 3 hosts × 2-3 clients — a
       blocked music.youtube.com could hold a search/play for 2-4 minutes.
       Now 5s/8s per host with an OVERALL deadline per call (see post()).
       Also the executor was a SINGLE thread: a call that outlived the
       web bridge's 15s timeout kept running and queued every later
       InnerTube call behind it, so the app looked dead for minutes after
       one slow request. Cached pool = each call runs on its own thread. */
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 8000;
    private static final long SEARCH_DEADLINE_MS = 9000; // 2026-12-27: 20s deadline 12s watchdog se bada tha — jawab hamesha timeout. 9s = ladder dono client, watchdog ke andar asal jawab/error.
    private static final long PLAYER_DEADLINE_MS = 25000;
    // Native-bacha batch: web similar timeout is 9s and native
    // iTunes enrich races 2s after radio, so radio itself must
    // finish inside ~6.5s or the result lands after web gave up.
    // Queue-end native refill watchdog is 12s, still covered.
    private static final long SIMILAR_DEADLINE_MS = 6500;

    /** Song filter params for /search (music_songs). From RiMusic/Kreate. */
    private static final String SEARCH_SONG_PARAMS = "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D";

    /** v1.9.30 (APK 1.8.18): Artists / Albums filter params for
     *  /search (music_artists / music_albums). Same family as
     *  SEARCH_SONG_PARAMS. Verified live 2026-12-08: the Artists
     *  filter returns the exact singer first ("Anuv Jain" -> Anuv
     *  Jain #1, "Karan" -> Karan Aujla #1) where the unfiltered
     *  search returns bigger names instead and buries the match. */
    private static final String SEARCH_ARTIST_PARAMS = "EgWKAQIgAWoKEAkQBRAKEAMQBA%3D%3D";
    private static final String SEARCH_ALBUM_PARAMS = "EgWKAQIYAWoKEAkQBRAKEAMQBA%3D%3D";

    /** Optional visitorData (from a music.youtube.com page fetch).
     *  TTL ke saath: purana visitorData token rejection ki wajah
     *  banta tha, isliye expiry par re-scrape hota hai. */
    private volatile String visitorData = "";
    private volatile long visitorFetchedAtMs = 0L;
    // Token-session jod (2026-12-22): visitorData jis page se
    // scrape hua, usi page ka clientVersion + signatureTimestamp
    // (STS) + cookie bhi rakho. Pehle WEB_REMIX leg hardcoded
    // purana version (1.20250407) + STS 20110 bhejti thi jabki
    // visitorData/token aaj ke session ke the — "page needs to
    // be reloaded" UNPLAYABLE ki ek asal wajah ye mismatch hai.
    private volatile String scrapedWebClientVersion = "";
    private volatile long scrapedSts = 0L;
    private volatile String visitorCookie = "";
    private static final long VISITOR_DATA_TTL_MS = 6L * 60L * 60L * 1000L;

    // Visitor session persist (2026-12-24 data audit): homepage
    // scrape 150-400KB har process start par hota tha, jabki
    // visitorData 6h TTL ke andar waisa hi chalta hai. Poora
    // session (VD+version+STS+cookie+fetchedAt) private prefs me
    // rakho; naya process TTL ke andar wahi utha le, scrape sirf
    // expiry ya token-rejection (invalidate) par. fetchedAt
    // asal scrape ka samay hi rehta hai — load par reset kiya
    // to TTL kabhi khatm hi nahi hota aur purana VD token
    // rejection ki wajah banta. Context FluteApplication se
    // ek baar; na mile to purana in-memory raasta.
    private static final String VISITOR_PREFS = "flute_visitor_session";
    private static volatile Context sAppContext = null;

    public static void initContext(Context ctx) {
        if (ctx != null && sAppContext == null) {
            sAppContext = ctx.getApplicationContext();
        }
    }

    private static SharedPreferences visitorPrefs() {
        Context ctx = sAppContext;
        if (ctx == null) return null;
        try {
            return ctx.getSharedPreferences(VISITOR_PREFS,
                    Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // Session hygiene (20-audit native): VD + clientVersion + STS
    // + cookie are ONE session, committed atomically under this
    // lock only on scrape success (VD actually scraped), and
    // cleared together on set/invalidate. Before, a failed scrape
    // could leave a new cookie/version paired with the old VD —
    // the exact mismatch behind "page needs to be reloaded".
    // ON: commitVisitorSession. Clear: setVisitorData /
    // invalidateVisitorData. Expiry: VISITOR_DATA_TTL_MS freshness
    // on visitorFetchedAtMs. Reader: snapshotVisitorSession.
    private final Object visitorSessionLock = new Object();

    private static final class VisitorSession {
        final String visitorData;
        final String clientVersion;
        final long sts;
        final String cookie;
        VisitorSession(String vd, String version, long sts, String cookie) {
            this.visitorData = vd;
            this.clientVersion = version;
            this.sts = sts;
            this.cookie = cookie;
        }
    }

    private VisitorSession snapshotVisitorSession() {
        synchronized (visitorSessionLock) {
            return new VisitorSession(visitorData,
                    scrapedWebClientVersion, scrapedSts, visitorCookie);
        }
    }

    private void commitVisitorSession(String vd, String version,
                                      long sts, String cookie) {
        commitVisitorSession(vd, version, sts, cookie,
                System.currentTimeMillis(), true);
    }

    private void commitVisitorSession(String vd, String version,
                                      long sts, String cookie,
                                      long fetchedAtMs, boolean persist) {
        synchronized (visitorSessionLock) {
            visitorData = vd == null ? "" : vd;
            scrapedWebClientVersion = version == null ? "" : version;
            scrapedSts = sts;
            visitorCookie = cookie == null ? "" : cookie;
            visitorFetchedAtMs = visitorData.isEmpty() ? 0L : fetchedAtMs;
        }
        if (!persist) return;
        try {
            SharedPreferences prefs = visitorPrefs();
            if (prefs == null) return;
            if (vd == null || vd.isEmpty()) {
                prefs.edit().clear().apply();
            } else {
                prefs.edit()
                        .putString("vd", vd)
                        .putString("version",
                                version == null ? "" : version)
                        .putLong("sts", sts)
                        .putString("cookie",
                                cookie == null ? "" : cookie)
                        .putLong("fetchedAtMs", fetchedAtMs)
                        .apply();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Persisted session TTL ke andar ho aur is instance ke
     *  session se naya ho to utha lo — homepage scrape bacha.
     *  True = ab fresh VD haath me hai. */
    private boolean loadPersistedVisitorSession() {
        try {
            SharedPreferences prefs = visitorPrefs();
            if (prefs == null) return false;
            String vd = prefs.getString("vd", "");
            long fetchedAt = prefs.getLong("fetchedAtMs", 0L);
            if (vd == null || vd.isEmpty() || fetchedAt <= 0L) return false;
            long age = System.currentTimeMillis() - fetchedAt;
            if (age < 0L || age >= VISITOR_DATA_TTL_MS) return false;
            if (fetchedAt <= visitorFetchedAtMs
                    && !visitorData.isEmpty()) {
                return isVisitorDataFresh();
            }
            commitVisitorSession(vd,
                    prefs.getString("version", ""),
                    prefs.getLong("sts", 0L),
                    prefs.getString("cookie", ""),
                    fetchedAt, false);
            DiagnosticsLog.log("POTOKEN",
                    "visitor session prefs se utha (age "
                            + (age / 60000L) + "m) — homepage scrape bacha");
            return isVisitorDataFresh();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void setVisitorData(String v) {
        // Externally-set VD has no scraped session partners — clear
        // version/STS/cookie so they can never pair with it.
        commitVisitorSession(v == null ? "" : v, "", 0L, "");
    }

    private boolean isVisitorDataFresh() {
        return !visitorData.isEmpty()
                && System.currentTimeMillis() - visitorFetchedAtMs < VISITOR_DATA_TTL_MS;
    }

    // Leak hunt 2026-12-24: named daemon threads (was the default
    // non-daemon unnamed factory). Pool shape unchanged — burst
    // threads still spawn per concurrent leg and die after 60s
    // idle, so typing/search concurrency is exactly as before;
    // a bridge/activity recreate can no longer leave unnamed
    // non-daemon threads holding the old client alive.
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "flute-innertube");
        t.setDaemon(true);
        return t;
    });
    // Prevent every rapid song request from launching another homepage
    // visitorData fetch when the first fetch is still running/failing.
    private final AtomicBoolean visitorRefreshInFlight = new AtomicBoolean(false);
    private volatile long visitorRefreshAttemptAtMs = 0L;
    private static final long VISITOR_REFRESH_RETRY_MS = 30_000L;

    // Keep handles for direct /player HTTP calls so a superseded Next
    // request can disconnect its actual socket, not merely interrupt its
    // waiting Future. Search/artist requests are deliberately not tracked.
    private final Object playerCallsLock = new Object();
    private final Map<String, Set<HttpURLConnection>> activePlayerCalls = new HashMap<>();
    // GPT audit: purani search query ki HTTP asal me cancel ho,
    // sirf callback suppress nahi. Har client apna set rakhta hai
    // (songs/videos/artist alag client, parallel safe).
    private final Set<HttpURLConnection> activeSearchCalls =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    // Typing cancellation: a newer search/artist/browse request
    // supersedes older in-flight ones; stale results never callback.
    private final AtomicInteger searchGen = new AtomicInteger();
    private final AtomicInteger artistGen = new AtomicInteger();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // UNPLAYABLE negative-cache saboot (2026-12-30): fast path
    // fail par null deta tha, playability status sirf log me
    // reh jata tha — resolver ko pata hi nahi chalta tha ki
    // video UNPLAYABLE hai ya network mara, isliye har
    // neighbour/prefetch/repeat wahi extraction dobara
    // hammer karta tha. Ab aakhri fast failure per-video
    // yahan rakho; resolver consume karke 20m negative cache
    // lagata hai (sirf tab jab NewPipe bhi fail ho). ON:
    // getStreamFastSync/token leg failure, clear: consume ya
    // agli koshish ki shuruaat, reader: FluteStreamResolver.
    private final ConcurrentHashMap<String, String>
            lastStreamFailureByVideo = new ConcurrentHashMap<>();

    /** Aakhri fast-path failure padho aur hatao (ek baar). */
    public String consumeStreamFailure(String videoId) {
        if (videoId == null) return "";
        String err = lastStreamFailureByVideo.remove(videoId);
        return err == null ? "" : err;
    }

    private void noteStreamFailure(String videoId, String err) {
        if (videoId == null || videoId.isEmpty()
                || err == null || err.isEmpty()) return;
        if (lastStreamFailureByVideo.size() > 128) {
            lastStreamFailureByVideo.clear();
        }
        lastStreamFailureByVideo.merge(videoId, err,
                (oldErr, newErr) -> oldErr.contains("UNPLAYABLE")
                        ? oldErr : newErr);
    }

    // ------------------------------------------------------------------
    // Data
    // ------------------------------------------------------------------

    public static class Track {
        public String videoId = "";
        public String title = "";
        public String artist = "";
        /** v1.6: album + artist browseId, split out of the flex-column
         *  subtitle — never store the whole "PLAZA • SHADOW • 4:29"
         *  line as the artist (that is what made tapping an artist
         *  search for a literal "PLAZA • SHADOW • 4:29"). */
        public String album = "";
        public String artistBrowseId = "";
        public long durationSec = 0;
        public String thumbnail = "";
        public String source = "InnerTube"; // filled by caller if needed

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("videoId", videoId);
                o.put("title", title);
                o.put("artist", artist);
                o.put("album", album);
                o.put("artistBrowseId", artistBrowseId);
                o.put("uploader", artist);
                o.put("duration", durationSec);
                o.put("thumbnail", thumbnail);
                o.put("src", source);
            } catch (Exception ignored) {}
            return o;
        }
    }

    /** v1.6: a YouTube Music artist (Artists shelf) — real profile
     *  avatar + browseId, instead of guessing a photo from a random
     *  iTunes album cover. */
    public static class Artist {
        public String browseId = "";
        public String name = "";
        public String thumbnail = "";
        /** v1.9.28: monthly listeners / subscribers, parsed from the
         *  row's second column ("Artist • 41.2M monthly listeners").
         *  0 when the row carried no number. */
        public long audience = 0;

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("browseId", browseId);
                o.put("name", name);
                o.put("thumbnail", thumbnail);
                o.put("audience", audience);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public interface ArtistCallback {
        void onResult(List<Artist> artists, String clientUsed, String error);
    }

    /** v1.9.30 (APK 1.8.18): one album row from the Albums-filtered
     *  /search — musicTwoRowItemRenderer items. browseId is the album
     *  page id ("MPREb_..."), used to open the album's tracklist.
     *  year is parsed from the subtitle ("Album • Artist • 2023");
     *  0 when the subtitle carries no year. */
    public static class Album {
        public String browseId = "";
        public String title = "";
        public String artist = "";
        public String year = "";
        public String thumbnail = "";

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("browseId", browseId);
                o.put("title", title);
                o.put("artist", artist);
                o.put("year", year);
                o.put("thumbnail", thumbnail);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public interface AlbumCallback {
        void onResult(List<Album> albums, String clientUsed, String error);
    }

    public static class StreamResult {
        public String url = "";
        public int itag = 0;
        public String mimeType = "";
        public long bitrate = 0;
        public String clientUsed = "";
        /** e.g. "OK", "LOGIN_REQUIRED", "UNPLAYABLE", "ERROR" */
        public String playabilityStatus = "";
        public String playabilityReason = "";
        /** True when adaptiveFormats existed but none had a direct url. */
        public boolean sabrOnly = false;
        /** True when formats only had signatureCipher (needs deciphering). */
        public boolean cipherOnly = false;
        public String error = "";
        /** v2.7: the exact User-Agent that fetched this stream — ExoPlayer
         *  MUST send this same UA, or YouTube's CDN rejects it with 403
         *  (ExoPlayer code 2004). */
        public String userAgent = "";
        /** Fast-path parity with FluteStreamResolver.AudioResult: best
         *  other-format stream from the SAME /player response, so a
         *  2004 can swap instantly instead of re-extracting. */
        public String alternateUrl = "";
        public int alternateItag = 0;
        public String alternateMimeType = "";
        public long alternateBitrate = 0;
        public long durationSec = 0;
        public String audioTrackName = "";

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("url", url);
                o.put("itag", itag);
                o.put("mimeType", mimeType);
                o.put("bitrate", bitrate);
                o.put("clientUsed", clientUsed);
                o.put("playabilityStatus", playabilityStatus);
                o.put("playabilityReason", playabilityReason);
                o.put("sabrOnly", sabrOnly);
                o.put("cipherOnly", cipherOnly);
                o.put("error", error);
                o.put("userAgent", userAgent);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public interface SearchCallback {
        void onResult(List<Track> tracks, String clientUsed, String error);
    }

    public interface StreamCallback {
        void onResult(StreamResult result);
    }

    public interface SimilarCallback {
        void onResult(List<Track> tracks, String clientUsed, String error);
    }

    /** v2.4 RDAMVM Song Radio result: the radio tracks PLUS the
     *  continuation token for the next batch. The web side stores the
     *  token per videoId (radioCont) and spends it on /next
     *  {continuation} when the queue runs low, for infinite playback. */
    public static class RadioResult {
        public List<Track> tracks = new ArrayList<>();
        public String continuation = "";
        public String clientUsed = "";
        public String error = "";

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("continuation", continuation);
                o.put("clientUsed", clientUsed);
                o.put("error", error);
                JSONArray arr = new JSONArray();
                for (Track t : tracks) arr.put(t.toJson());
                o.put("tracks", arr);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public interface RadioCallback {
        void onResult(RadioResult result);
    }

    /** v2.2: native connection probe for Diagnostics. Result JSON:
     *  {reachable, ms, detail} — reachable means a real InnerTube search
     *  answered; detail names the failure (HTTP code / timeout / DNS). */
    public interface ProbeCallback {
        void onResult(JSONObject result);
    }

    public void probe(final ProbeCallback cb) {
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            JSONObject out = new JSONObject();
            try {
                JSONObject body = baseContext(WEB_REMIX);
                body.put("query", "test");
                body.put("params", SEARCH_SONG_PARAMS);
                JSONObject res = post("search", body, WEB_REMIX, 8000);
                List<Track> tracks = parseSearch(res);
                out.put("reachable", tracks != null && !tracks.isEmpty());
                out.put("ms", System.currentTimeMillis() - start);
                out.put("detail", tracks != null && !tracks.isEmpty()
                        ? "WEB_REMIX · " + tracks.size() + " results"
                        : "WEB_REMIX answered but 0 results");
            } catch (Exception e) {
                try {
                    out.put("reachable", false);
                    out.put("ms", System.currentTimeMillis() - start);
                    out.put("detail", e.getMessage());
                } catch (Exception ignored) {}
            }
            final JSONObject fOut = out;
            mainHandler.post(() -> cb.onResult(fOut));
        });
    }

    // ------------------------------------------------------------------
    // Clients
    // ------------------------------------------------------------------

    private static class ClientDef {
        final String name;          // InnerTube clientName
        final String version;       // clientVersion
        final String clientNameHeader; // X-YouTube-Client-Name
        final String userAgent;
        final String referer;
        final String platform;      // DESKTOP for web clients, MOBILE otherwise
        // Optional device fields, sent in context.client when present
        // (ANDROID_VR needs the full Oculus payload or YouTube 400s).
        final String deviceMake, deviceModel, osName, osVersion;
        final int androidSdkVersion;

        ClientDef(String n, String v, String h, String ua) {
            this(n, v, h, ua, "MOBILE", "", "", "", "", 0);
        }
        ClientDef(String n, String v, String h, String ua, String platform,
                  String deviceMake, String deviceModel, String osName,
                  String osVersion, int androidSdkVersion) {
            name = n; version = v; clientNameHeader = h; userAgent = ua;
            this.platform = platform;
            this.deviceMake = deviceMake; this.deviceModel = deviceModel;
            this.osName = osName; this.osVersion = osVersion;
            this.androidSdkVersion = androidSdkVersion;
            referer = "https://music.youtube.com/";
        }
    }

    // Player ladder: ANDROID_VR 1.60.19 (exact Oculus Quest 3
    // payload) first, then IOS. ANDROID_MUSIC left the PLAYER
    // ladder 2026-12-21: LOGIN_REQUIRED with no streamingData
    // wasted ~755ms inside 403 recovery (search/next keep it).
    // The stale
    // embedded-player profile was removed 2026-12-20 after it
    // returned HTTP 403 in the phone log; no invented replacement
    // version is used — these are the profiles already in the repo.
    // The plain ANDROID client is GONE from the ladder: its payload
    // returns HTTP 400 / LOGIN_REQUIRED (Diagnostics, 2026-12-03).
    // WEB_REMIX is out of the player ladder: most likely SABR-only.
    private static final ClientDef ANDROID_VR = new ClientDef(
            "ANDROID_VR", "1.60.19", "28",
            "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            "MOBILE", "Oculus", "Quest 3", "Android", "12L", 32);
    private static final ClientDef ANDROID_MUSIC = new ClientDef(
            "ANDROID_MUSIC", "6.42.55", "71",
            "com.google.android.apps.youtube.music/6.42.55 (Linux; U; Android 13; Pixel 7) gzip");
    private static final ClientDef IOS = new ClientDef(
            "IOS", "19.29.1", "5",
            "com.google.ios.youtube/19.29.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X;)",
            "MOBILE", "Apple", "iPhone16,2", "iOS", "17.5.1", 0);
    private static final ClientDef WEB_REMIX = new ClientDef(
            "WEB_REMIX", "1.20250407.01.00", "67",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36",
            "DESKTOP", "", "", "", "", 0);
    /** v1.5: plain-YouTube web client (NOT YouTube Music) — for the
     *  regular-YouTube search leg. Same values as the web side's IT_WEB:
     *  regular videos (remixes, dubstep edits, non-label uploads) only
     *  exist here, and they are the embeddable uploads the v1.5
     *  fallback needs. Search responses carry videoRenderer items. */
    private static final ClientDef WEB = new ClientDef(
            "WEB", "2.20250407.01.00", "1",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36",
            "DESKTOP", "", "", "", "", 0);

    private static final ClientDef[] SEARCH_CLIENTS = {WEB_REMIX, ANDROID_MUSIC};
    private static final ClientDef[] PLAYER_CLIENTS = {ANDROID_VR, IOS};
    private static final ClientDef[] NEXT_CLIENTS = {WEB_REMIX, ANDROID_MUSIC};

    // Only hard, repeatable rejection states are cooled down. A transient
    // timeout is NOT cached as a client failure. This avoids spending the
    // same 2.2s + remaining budget on profiles already returning 400/403 or
    // LOGIN_REQUIRED for every song on the current network.
    private static final long PLAYER_CLIENT_COOLDOWN_MS = 120_000L;
    private static final Map<String, Long> PLAYER_CLIENT_COOLDOWN_UNTIL =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, String> PLAYER_CLIENT_LAST_HARD_VIDEO =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, String> PLAYER_CLIENT_LAST_HARD_CATEGORY =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Long> PLAYER_CLIENT_LAST_HARD_AT =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean isPlayerClientCoolingDown(ClientDef c, long nowMs) {
        Long until = PLAYER_CLIENT_COOLDOWN_UNTIL.get(c.name);
        if (until == null) return false;
        if (until <= nowMs) {
            PLAYER_CLIENT_COOLDOWN_UNTIL.remove(c.name, until);
            return false;
        }
        return true;
    }

    // Aakhri jeetne wala player client + samay: agla extraction
    // usi ko pehle akele mauka deta hai (stagger neeche), taaki
    // har gaane par VR+IOS dono ke /player jawab na utrein.
    private static volatile String sLastPlayerWinner = "";
    private static volatile long sLastPlayerWinnerAtMs = 0L;

    private static void noteClientSuccess(ClientDef c) {
        sLastPlayerWinner = c.name;
        sLastPlayerWinnerAtMs = System.currentTimeMillis();
        PLAYER_CLIENT_COOLDOWN_UNTIL.remove(c.name);
        PLAYER_CLIENT_LAST_HARD_VIDEO.remove(c.name);
        PLAYER_CLIENT_LAST_HARD_CATEGORY.remove(c.name);
        PLAYER_CLIENT_LAST_HARD_AT.remove(c.name);
    }

    private static void noteClientFailure(ClientDef c,
                                          String videoId,
                                          String reason) {
        String upper = reason == null ? "" : reason.toUpperCase(Locale.ROOT);
        String category = null;
        if (upper.contains("LOGIN_REQUIRED") || upper.contains("SIGN IN TO CONFIRM")
                || upper.contains("BOT")) category = "AUTH_BLOCK";
        else if (upper.contains("HTTP 400")) category = "HTTP_400";
        else if (upper.contains("HTTP 403")) category = "HTTP_403";

        if (category != null) {
            long now = System.currentTimeMillis();
            String previousVideo = PLAYER_CLIENT_LAST_HARD_VIDEO.get(c.name);
            String previousCategory = PLAYER_CLIENT_LAST_HARD_CATEGORY.get(c.name);
            Long previousAt = PLAYER_CLIENT_LAST_HARD_AT.get(c.name);
            boolean repeatedAcrossSongs = previousVideo != null
                    && !previousVideo.equals(videoId)
                    && category.equals(previousCategory)
                    && previousAt != null
                    && now - previousAt <= PLAYER_CLIENT_COOLDOWN_MS;
            PLAYER_CLIENT_LAST_HARD_VIDEO.put(c.name, videoId);
            PLAYER_CLIENT_LAST_HARD_CATEGORY.put(c.name, category);
            PLAYER_CLIENT_LAST_HARD_AT.put(c.name, now);
            if (repeatedAcrossSongs) {
                PLAYER_CLIENT_COOLDOWN_UNTIL.put(c.name,
                        now + PLAYER_CLIENT_COOLDOWN_MS);
                DiagnosticsLog.log("ENGINE", "InnerTube " + c.name
                        + " cooldown 120s after repeated " + category
                        + " across songs (latest=\"" + videoId + "\")");
            } else {
                DiagnosticsLog.log("ENGINE", "InnerTube " + c.name
                        + " hard rejection on \"" + videoId
                        + "\" (" + category + "); confirming on another song before cooldown");
            }
        } else {
            DiagnosticsLog.log("ENGINE", "InnerTube " + c.name
                    + " failed for \"" + videoId + "\" (" + reason
                    + ") — transient; no cooldown");
        }
    }

    // ------------------------------------------------------------------
    // Public API (async, main-thread callbacks)
    // ------------------------------------------------------------------

    public void search(final String query, final SearchCallback cb) {
        final int gen = searchGen.incrementAndGet(); cancelActiveSearchCalls();
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            List<Track> out = null;
            String used = "", lastErr = "";
            for (ClientDef c : SEARCH_CLIENTS) {
                if (System.currentTimeMillis() - start > SEARCH_DEADLINE_MS) {
                    lastErr = "deadline " + SEARCH_DEADLINE_MS + "ms exceeded";
                    break;
                }
                try {
                    JSONObject body = baseContext(c);
                    body.put("query", query);
                    body.put("params", SEARCH_SONG_PARAMS);
                    JSONObject res = post("search", body, c, SEARCH_DEADLINE_MS - (System.currentTimeMillis() - start));
                    out = parseSearch(res);
                    if (out != null && !out.isEmpty()) { used = c.name; break; }
                    lastErr = c.name + ": 0 results";
                } catch (Exception e) {
                    lastErr = c.name + ": " + e.getMessage();
                    Log.w(TAG, "search " + c.name + " failed", e);
                }
            }
            if (gen != searchGen.get()) return; // superseded while typing
            final List<Track> fOut = out;
            final String fUsed = used, fErr = lastErr;
            mainHandler.post(() -> { if (gen == searchGen.get()) cb.onResult(
                    fOut == null ? new ArrayList<>() : fOut, fUsed, fOut != null && !fOut.isEmpty() ? "" : fErr); });
        });
    }

    /** v1.5: regular-YouTube search — the SAME search machinery as
     *  search(), but WITHOUT the songs filter, so Videos/remixes and
     *  non-label uploads come back. Client order:
     *    1. WEB (plain YouTube, www.youtube.com) — true regular-video
     *       results (videoRenderer): remixes, dubstep edits, lyric
     *       uploads. This is the leg the v1.5 embed-fallback needs,
     *       because regular uploads allow embedding while YT Music
     *       Art Tracks often do not (errors 101/150).
     *    2. WEB_REMIX unfiltered (music.youtube.com) — mixed Songs +
     *       Videos shelves, parsed by the existing parseSearch.
     *    3. ANDROID_MUSIC unfiltered — same, other client.
     *  First non-empty list wins; the callback shape is identical to
     *  search() (tracks, clientUsed, error). The existing search()
     *  is untouched — the web side still uses it for Songs. */
    public void searchVideos(final String query, final SearchCallback cb) {
        final int gen = searchGen.incrementAndGet(); cancelActiveSearchCalls();
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            List<Track> out = null;
            String used = "", lastErr = "";
            // {client, host, plainYouTube}
            Object[][] legs = {
                    {WEB, "https://www.youtube.com/youtubei/v1/", Boolean.TRUE},
                    {WEB_REMIX, "https://music.youtube.com/youtubei/v1/", Boolean.FALSE},
                    {ANDROID_MUSIC, "https://music.youtube.com/youtubei/v1/", Boolean.FALSE},
            };
            for (Object[] leg : legs) {
                if (System.currentTimeMillis() - start > SEARCH_DEADLINE_MS) {
                    lastErr = "deadline " + SEARCH_DEADLINE_MS + "ms exceeded";
                    break;
                }
                ClientDef c = (ClientDef) leg[0];
                String host = (String) leg[1];
                boolean plain = (Boolean) leg[2];
                try {
                    JSONObject body = baseContext(c);
                    body.put("query", query);
                    // No "params": unfiltered search, mixed results.
                    JSONObject res = postOnce(host, "search", body, c,
                            SEARCH_DEADLINE_MS - (System.currentTimeMillis() - start));
                    out = plain ? parseYouTubeSearch(res) : parseSearch(res);
                    if (out != null && !out.isEmpty()) { used = c.name; break; }
                    lastErr = c.name + ": 0 results";
                } catch (Exception e) {
                    lastErr = c.name + ": " + e.getMessage();
                    Log.w(TAG, "searchVideos " + c.name + " failed", e);
                }
            }
            if (gen != searchGen.get()) return; // superseded while typing
            final List<Track> fOut = out;
            final String fUsed = used, fErr = lastErr;
            mainHandler.post(() -> { if (gen == searchGen.get()) cb.onResult(
                    fOut == null ? new ArrayList<>() : fOut, fUsed, fOut != null && !fOut.isEmpty() ? "" : fErr); });
        });
    }

    /** v1.6: YouTube Music artist search — real profile avatars +
     *  browseIds for the Artists tab, instead of guessing a photo from
     *  a random iTunes album cover. Posts an UNFILTERED search (no
     *  songs params) and reads the "Artists" shelf: each row carries a
     *  navigationEndpoint browseId ("UC...") and a thumbnail. First
     *  non-empty shelf wins; same callback shape as search(). */
    public void searchArtists(final String query, final ArtistCallback cb) {
        final int gen = artistGen.incrementAndGet(); cancelActiveSearchCalls();
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            List<Artist> out = null;
            String used = "", lastErr = "";
            for (ClientDef c : SEARCH_CLIENTS) {
                if (System.currentTimeMillis() - start > SEARCH_DEADLINE_MS) {
                    lastErr = "deadline " + SEARCH_DEADLINE_MS + "ms exceeded";
                    break;
                }
                try {
                    JSONObject body = baseContext(c);
                    body.put("query", query);
                    // No "params": unfiltered search returns the shelves
                    // (Songs, Videos, Artists, Albums) — parseArtists
                    // picks the Artists shelf out of them.
                    JSONObject res = post("search", body, c, SEARCH_DEADLINE_MS - (System.currentTimeMillis() - start));
                    out = parseArtists(res);
                    if (out != null && !out.isEmpty()) { used = c.name; break; }
                    lastErr = c.name + ": 0 results";
                } catch (Exception e) {
                    lastErr = c.name + ": " + e.getMessage();
                    Log.w(TAG, "searchArtists " + c.name + " failed", e);
                }
            }
            if (gen != artistGen.get()) return;
            final List<Artist> fOut = out;
            final String fUsed = used, fErr = lastErr;
            mainHandler.post(() -> { if (gen == artistGen.get()) cb.onResult(
                    fOut == null ? new ArrayList<Artist>() : fOut, fUsed, fOut != null && !fOut.isEmpty() ? "" : fErr); });
        });
    }

    /** v1.9.30 (APK 1.8.18): Artists-filtered search — same ladder as
     *  searchArtists, but with SEARCH_ARTIST_PARAMS so YouTube Music
     *  returns its dedicated Artists results: the exact singer first,
     *  with a real profile thumbnail and browseId. The old unfiltered
     *  search is untouched (still used for the All-tab shelf). Rows
     *  are parsed by parseArtists with a 20 cap — the filter returns
     *  up to 20 artists ("Karan" -> 20 rows) and the web side dedupes
     *  by normalized name ("Shubh" vs "Shubh."). */
    public void searchArtistsFiltered(final String query, final ArtistCallback cb) {
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            List<Artist> out = null;
            String used = "", lastErr = "";
            for (ClientDef c : SEARCH_CLIENTS) {
                if (System.currentTimeMillis() - start > SEARCH_DEADLINE_MS) {
                    lastErr = "deadline " + SEARCH_DEADLINE_MS + "ms exceeded";
                    break;
                }
                try {
                    JSONObject body = baseContext(c);
                    body.put("query", query);
                    body.put("params", SEARCH_ARTIST_PARAMS);
                    JSONObject res = post("search", body, c, SEARCH_DEADLINE_MS - (System.currentTimeMillis() - start));
                    out = parseArtists(res, 20);
                    if (out != null && !out.isEmpty()) { used = c.name; break; }
                    lastErr = c.name + ": 0 results";
                } catch (Exception e) {
                    lastErr = c.name + ": " + e.getMessage();
                    Log.w(TAG, "searchArtistsFiltered " + c.name + " failed", e);
                }
            }
            final List<Artist> fOut = out;
            final String fUsed = used, fErr = lastErr;
            mainHandler.post(() -> cb.onResult(
                    fOut == null ? new ArrayList<Artist>() : fOut, fUsed, fOut != null && !fOut.isEmpty() ? "" : fErr));
        });
    }

    /** v1.9.30 (APK 1.8.18): Albums-filtered search — same ladder,
     *  SEARCH_ALBUM_PARAMS, rows parsed by parseAlbums (two-row items
     *  with MPREb_ browseId, title, artist, year, cover). This is what
     *  makes the Albums tab show real YouTube Music albums instead of
     *  only iTunes-derived ones. */
    public void searchAlbumsFiltered(final String query, final AlbumCallback cb) {
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            List<Album> out = null;
            String used = "", lastErr = "";
            for (ClientDef c : SEARCH_CLIENTS) {
                if (System.currentTimeMillis() - start > SEARCH_DEADLINE_MS) {
                    lastErr = "deadline " + SEARCH_DEADLINE_MS + "ms exceeded";
                    break;
                }
                try {
                    JSONObject body = baseContext(c);
                    body.put("query", query);
                    body.put("params", SEARCH_ALBUM_PARAMS);
                    JSONObject res = post("search", body, c, SEARCH_DEADLINE_MS - (System.currentTimeMillis() - start));
                    out = parseAlbums(res);
                    if (out != null && !out.isEmpty()) { used = c.name; break; }
                    lastErr = c.name + ": 0 results";
                } catch (Exception e) {
                    lastErr = c.name + ": " + e.getMessage();
                    Log.w(TAG, "searchAlbumsFiltered " + c.name + " failed", e);
                }
            }
            final List<Album> fOut = out;
            final String fUsed = used, fErr = lastErr;
            mainHandler.post(() -> cb.onResult(
                    fOut == null ? new ArrayList<Album>() : fOut, fUsed, fOut != null && !fOut.isEmpty() ? "" : fErr));
        });
    }

    /** v1.8.0: generic InnerTube /browse — returns the RAW browse JSON
     *  to the caller (the web side parses it with its own
     *  collectKey/parseSearchList helpers, so no parsing is duplicated
     *  natively). Used by the "Trending on YouTube Music" section:
     *  browse FEmusic_charts, find the "Trending 20" playlist
     *  browseId, browse that playlist. params is the browse params
     *  string ("" when the page needs none — the charts page takes
     *  none); it is only sent when non-empty. Ladder is the same as
     *  search(): WEB_REMIX first, ANDROID_MUSIC fallback, same
     *  deadline. A 200 with valid JSON counts as success — the web
     *  side decides whether the payload has what it needs. */
    public interface BrowseCallback {
        void onResult(JSONObject json, String clientUsed, String error);
    }

    public void browse(final String browseId, final String params, final BrowseCallback cb) {
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            JSONObject out = null;
            String used = "", lastErr = "";
            for (ClientDef c : SEARCH_CLIENTS) {
                if (System.currentTimeMillis() - start > SEARCH_DEADLINE_MS) {
                    lastErr = "deadline " + SEARCH_DEADLINE_MS + "ms exceeded";
                    break;
                }
                try {
                    JSONObject body = baseContext(c);
                    body.put("browseId", browseId);
                    if (params != null && !params.isEmpty()) body.put("params", params);
                    JSONObject res = post("browse", body, c, SEARCH_DEADLINE_MS - (System.currentTimeMillis() - start));
                    if (res != null) { out = res; used = c.name; break; }
                    lastErr = c.name + ": empty response";
                } catch (Exception e) {
                    lastErr = c.name + ": " + e.getMessage();
                    Log.w(TAG, "browse " + c.name + " failed", e);
                }
            }
            final JSONObject fOut = out;
            final String fUsed = used, fErr = lastErr;
            mainHandler.post(() -> cb.onResult(fOut, fUsed, fOut != null ? "" : fErr));
        });
    }

    /** Parse the "Artists" shelf of an unfiltered /search response.
     *  Shelf title is a runs object ("Artists"); rows are
     *  musicResponsiveListItemRenderer items with a browseEndpoint
     *  browseId and a thumbnail. First Artists shelf wins, 10 cap.
     *
     *  v1.8.16: the live unfiltered search has NO musicShelfRenderer
     *  at all — artists arrive as bare itemSectionRenderer rows, one
     *  musicResponsiveListItemRenderer each, with flex column 2 reading
     *  "Artist • N subscribers" (verified live on web 2026-12-07 by
     *  v1.9.26: "Shubh" -> AP Dhillon / Shubh rows with real browseIds
     *  + avatars, zero shelves). When no shelf answers, scan those
     *  rows instead, keeping only rows whose second column starts
     *  with "Artist" — songs, albums, videos, playlists, profiles
     *  and episodes are skipped by that prefix, never by guessing.
     *  Mirrors web parseArtistsShelf (useYouTube.ts).
     *
     *  v1.9.30: cap is a parameter — the unfiltered search caps at 10,
     *  the Artists-filtered search at 20 (the filter returns up to 20
     *  rows; the web side dedupes by normalized name). */
    static List<Artist> parseArtists(JSONObject res) {
        return parseArtists(res, 10);
    }

    static List<Artist> parseArtists(JSONObject res, int cap) {
        List<Artist> out = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        try {
            List<JSONObject> shelves = new ArrayList<>();
            collect(res, "musicShelfRenderer", shelves);
            for (JSONObject shelf : shelves) {
                String title = runsText(shelf.optJSONObject("title")).toLowerCase(Locale.ROOT);
                if (!title.contains("artist")) continue;
                List<JSONObject> items = new ArrayList<>();
                collect(shelf, "musicResponsiveListItemRenderer", items);
                for (JSONObject it : items) {
                    Artist a = artistFromListItem(it);
                    if (a == null) continue;
                    String key = !a.browseId.isEmpty()
                            ? a.browseId : "name:" + a.name.toLowerCase(Locale.ROOT);
                    if (seen.contains(key)) continue;
                    seen.add(key);
                    out.add(a);
                    if (out.size() >= cap) break;
                }
                if (!out.isEmpty()) break;
            }
            if (out.isEmpty()) {
                // Fallback leg: bare itemSectionRenderer rows (no shelf).
                List<JSONObject> items = new ArrayList<>();
                collect(res, "musicResponsiveListItemRenderer", items);
                for (JSONObject it : items) {
                    String col1Text = "";
                    JSONArray cols = it.optJSONArray("flexColumns");
                    if (cols != null && cols.length() > 1) {
                        JSONObject col1 = deep(cols.optJSONObject(1),
                                "musicResponsiveListItemFlexColumnRenderer", "text");
                        col1Text = runsText(col1);
                    }
                    // Composer/topic channels (Lena Raine): col1 is a
                    // bare audience line ("1.2M monthly listeners"),
                    // no "Artist" prefix — accept UC channel rows
                    // with an audience line and no videoId. Mirrors web.
                    String col1Lower = col1Text.toLowerCase(Locale.ROOT);
                    boolean artistPrefix = col1Lower.startsWith("artist");
                    Artist a = artistFromListItem(it);
                    if (!artistPrefix) {
                        boolean audience = col1Lower.contains("monthly")
                                || col1Lower.contains("subscribers")
                                || col1Lower.contains("audience");
                        // Audit fix: the no-videoId half of the rule
                        // above was never actually checked — a song/
                        // video row whose byline mentions subscribers
                        // could pass as a composer channel. A watch
                        // endpoint anywhere on the row disqualifies it.
                        if (a == null || !a.browseId.startsWith("UC")
                                || !audience || rowHasWatchEndpoint(it)) continue;
                    }
                    if (a == null) continue;
                    String key = !a.browseId.isEmpty()
                            ? a.browseId : "name:" + a.name.toLowerCase(Locale.ROOT);
                    if (seen.contains(key)) continue;
                    seen.add(key);
                    out.add(a);
                    if (out.size() >= cap) break;
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** v1.9.30 (APK 1.8.18): parse album rows from an Albums-filtered
     *  /search response. Two shapes, verified live 2026-12-08:
     *  (1) the filtered search returns musicResponsiveListItemRenderer
     *  rows inside an "Albums" shelf — col0 title, col1 "Single •
     *  Artist • 2020", browseId MPREb_... on the row's
     *  navigationEndpoint; (2) carousel two-row items
     *  (musicTwoRowItemRenderer) on artist pages. The first version
     *  only scanned two-row items and found nothing on a filtered
     *  search — the list leg is what actually answers. Deduped by
     *  browseId (then title+artist), 20 cap. Mirrors the web
     *  parseAlbumsFromSearch in useYouTube.ts. */
    static List<Album> parseAlbums(JSONObject res) {
        List<Album> out = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        try {
            // Leg 1: carousel two-row items (artist page).
            List<JSONObject> twoRow = new ArrayList<>();
            collect(res, "musicTwoRowItemRenderer", twoRow);
            for (JSONObject it : twoRow) {
                Album a = albumFromTwoRow(it);
                if (a == null) continue;
                String key = !a.browseId.isEmpty()
                        ? a.browseId : "title:" + (a.title + "|" + a.artist).toLowerCase(Locale.ROOT);
                if (seen.contains(key)) continue;
                seen.add(key);
                out.add(a);
                if (out.size() >= 20) break;
            }
            // Leg 2: list rows inside an "Albums" shelf (filtered
            // search). Restricted to that shelf so other shelves'
            // rows are never mistaken for albums.
            if (out.size() < 20) {
                List<JSONObject> shelves = new ArrayList<>();
                collect(res, "musicShelfRenderer", shelves);
                for (JSONObject shelf : shelves) {
                    String title = runsText(shelf.optJSONObject("title")).toLowerCase(Locale.ROOT);
                    if (!title.contains("album")) continue;
                    List<JSONObject> items = new ArrayList<>();
                    collect(shelf, "musicResponsiveListItemRenderer", items);
                    for (JSONObject it : items) {
                        Album a = albumFromListItem(it);
                        if (a == null) continue;
                        String key = !a.browseId.isEmpty()
                                ? a.browseId : "title:" + (a.title + "|" + a.artist).toLowerCase(Locale.ROOT);
                        if (seen.contains(key)) continue;
                        seen.add(key);
                        out.add(a);
                        if (out.size() >= 20) break;
                    }
                    if (!out.isEmpty()) break;
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static Album albumFromTwoRow(JSONObject it) {
        Album a = new Album();
        a.title = runsText(it.optJSONObject("title"));
        String subText = runsText(it.optJSONObject("subtitle"));
        String[] parts = subText.split(" • ");
        if (parts.length >= 2) {
            String seg = parts[1].trim();
            // Night hunt 2026-12-18: "Album • 2023" made the year the artist.
            if (!seg.matches("\\d{4}") && !seg.matches("\\d+:\\d+(:\\d+)?")) {
                a.artist = seg;
            }
        }
        for (String p : parts) {
            String t = p.trim();
            if (t.matches("\\d{4}")) { a.year = t; break; }
        }
        JSONObject nav = it.optJSONObject("navigationEndpoint");
        if (nav != null) {
            JSONObject be = nav.optJSONObject("browseEndpoint");
            if (be != null) a.browseId = be.optString("browseId", "");
        }
        JSONObject thumb = deep(it, "thumbnail", "musicThumbnailRenderer", "thumbnail");
        a.thumbnail = lastThumb(thumb);
        if (a.title.isEmpty()) return null;
        return a;
    }

    private static Album albumFromListItem(JSONObject it) {
        Album a = new Album();
        JSONArray cols = it.optJSONArray("flexColumns");
        if (cols == null || cols.length() == 0) return null;
        JSONObject col0TextObj = deep(cols.optJSONObject(0),
                "musicResponsiveListItemFlexColumnRenderer", "text");
        a.title = firstRunText(col0TextObj);
        if (a.title.isEmpty()) return null;
        if (cols.length() > 1) {
            JSONObject col1TextObj = deep(cols.optJSONObject(1),
                    "musicResponsiveListItemFlexColumnRenderer", "text");
            String subText = runsText(col1TextObj);
            String[] parts = subText.split(" • ");
            if (parts.length >= 2) {
                String seg = parts[1].trim();
                if (!seg.matches("\\d{4}") && !seg.matches("\\d+:\\d+(:\\d+)?")) {
                    a.artist = seg;
                }
            }
            for (String p : parts) {
                String t = p.trim();
                if (t.matches("\\d{4}")) { a.year = t; break; }
            }
        }
        JSONObject nav = it.optJSONObject("navigationEndpoint");
        if (nav != null) {
            JSONObject be = nav.optJSONObject("browseEndpoint");
            if (be != null) a.browseId = be.optString("browseId", "");
        }
        JSONObject thumb = deep(it, "thumbnail", "musicThumbnailRenderer", "thumbnail");
        a.thumbnail = lastThumb(thumb);
        return a;
    }

    /** v1.9.28: "41.2M monthly listeners" / "254M monthly audience" /
     *  "1.2M subscribers" / "12.5K subscribers" -> 41200000 /
     *  254000000 / 1200000 / 12500. Plain "1,234 subscribers" works
     *  too. 0 when no number is present. Mirrors web parseAudience
     *  (useYouTube.ts). */
    static long parseAudience(String text) {
        if (text == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(\\d[\\d,]*(?:\\.\\d+)?)\\s*([KMB])?\\b",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(text);
        if (!m.find()) return 0;
        try {
            double num = Double.parseDouble(m.group(1).replace(",", ""));
            String suf = m.group(2);
            double mult = 1;
            if (suf != null) {
                if (suf.equalsIgnoreCase("K")) mult = 1e3;
                else if (suf.equalsIgnoreCase("M")) mult = 1e6;
                else if (suf.equalsIgnoreCase("B")) mult = 1e9;
            }
            return Math.round(num * mult);
        } catch (Exception ignored) {
            return 0;
        }
    }

    /** One artist row -> Artist, or null when it has no name. Mirrors
     *  web artistFromListItem (useYouTube.ts): browseId from
     *  navigationEndpoint.browseEndpoint (falling back to the first
     *  run of flex column 0), name from the first run of column 0,
     *  thumbnail from thumbnail.musicThumbnailRenderer.thumbnail
     *  (lastThumb = largest). Shared by both parseArtists legs so the
     *  shelf and the bare-row fallback read identical fields. */
    /** True when the row itself (or its title run) navigates to a
     *  watch page — i.e. it is a song/video row, never an artist
     *  channel row. Used by the Lena Raine composer-channel leg of
     *  parseArtists. */
    private static boolean rowHasWatchEndpoint(JSONObject it) {
        try {
            JSONObject nav = it.optJSONObject("navigationEndpoint");
            if (nav != null && nav.has("watchEndpoint")) return true;
            JSONArray cols = it.optJSONArray("flexColumns");
            if (cols != null && cols.length() > 0) {
                JSONObject col0 = deep(cols.optJSONObject(0),
                        "musicResponsiveListItemFlexColumnRenderer", "text");
                JSONArray runs = col0 != null ? col0.optJSONArray("runs") : null;
                if (runs != null) {
                    for (int i = 0; i < runs.length(); i++) {
                        JSONObject runNav = deep(runs.optJSONObject(i),
                                "navigationEndpoint");
                        if (runNav != null && runNav.has("watchEndpoint")) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static Artist artistFromListItem(JSONObject it) {
        if (it == null) return null;
        Artist a = new Artist();
        JSONObject nav = it.optJSONObject("navigationEndpoint");
        if (nav != null) {
            JSONObject be = nav.optJSONObject("browseEndpoint");
            if (be != null) a.browseId = be.optString("browseId", "");
        }
        JSONArray cols = it.optJSONArray("flexColumns");
        if (cols != null && cols.length() > 0) {
            JSONObject col0TextObj = deep(cols.optJSONObject(0),
                    "musicResponsiveListItemFlexColumnRenderer", "text");
            a.name = firstRunText(col0TextObj);
            if (a.browseId.isEmpty()) a.browseId = firstRunBrowseId(col0TextObj);
        }
        // v1.9.28: the row's second column carries the popularity
        // signal ("Artist • 41.2M monthly listeners") — capture it so
        // the web side can rank the exact singer above the bigger
        // names YT Music returns instead.
        if (cols != null && cols.length() > 1) {
            JSONObject col1TextObj = deep(cols.optJSONObject(1),
                    "musicResponsiveListItemFlexColumnRenderer", "text");
            a.audience = parseAudience(runsText(col1TextObj));
        }
        JSONObject thumb = deep(it, "thumbnail", "musicThumbnailRenderer", "thumbnail");
        a.thumbnail = lastThumb(thumb);
        if (a.name.isEmpty()) return null;
        return a;
    }

    public void getStream(final String videoId, final StreamCallback cb) {
        if (cb == null) return;
        if (videoId == null || videoId.isEmpty()) {
            StreamResult failed = new StreamResult();
            failed.error = "no video id";
            mainHandler.post(() -> cb.onResult(failed));
            return;
        }
        // 20-audit native: legacy ladder is dead. The bridge
        // entries (innerTubePlay/innerTubeStreamUrl) route via
        // FluteBridge.resolveAudio; any other caller landing here
        // gets the same fast parallel resolver, mapped back to
        // StreamResult, instead of the sequential 25s ladder
        // below (kept only as unreachable reference — see
        // getStreamLegacyLadder).
        DiagnosticsLog.log("ENGINE",
                "legacy getStream routed via fast resolver \""
                + videoId + "\"");
        FluteStreamResolver.extractAudio(videoId, result -> {
            StreamResult mapped = new StreamResult();
            if (result != null) {
                mapped.url = result.url == null ? "" : result.url;
                mapped.itag = result.itag;
                mapped.mimeType = result.mimeType == null
                        ? "" : result.mimeType;
                mapped.bitrate = result.bitrate;
                mapped.clientUsed = result.source == null
                        ? "" : result.source;
                mapped.playabilityStatus = mapped.url.isEmpty()
                        ? "ERROR" : "OK";
                mapped.error = result.error == null ? "" : result.error;
                mapped.userAgent = result.userAgent == null
                        ? "" : result.userAgent;
                mapped.alternateUrl = result.alternateUrl == null
                        ? "" : result.alternateUrl;
                mapped.alternateItag = result.alternateItag;
                mapped.alternateMimeType = result.alternateMimeType == null
                        ? "" : result.alternateMimeType;
                mapped.alternateBitrate = result.alternateBitrate;
                mapped.durationSec = result.durationSec;
                mapped.audioTrackName = result.audioTrackName == null
                        ? "" : result.audioTrackName;
            }
            mainHandler.post(() -> cb.onResult(mapped));
        }, true);
    }

    /** Unreachable legacy sequential ladder, kept for reference
     *  only — no caller may use it (see getStream above). */
    @SuppressWarnings("unused")
    private void getStreamLegacyLadder(final String videoId,
                                       final StreamCallback cb) {
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            StreamResult best = null;
            String lastErr = "";
            for (ClientDef c : PLAYER_CLIENTS) {
                if (System.currentTimeMillis() - start > PLAYER_DEADLINE_MS) {
                    lastErr = "deadline " + PLAYER_DEADLINE_MS + "ms exceeded";
                    break;
                }
                try {
                    JSONObject body = baseContext(c);
                    body.put("videoId", videoId);
                    body.put("contentCheckOk", true);
                    body.put("racyCheckOk", true);
                    JSONObject playback = new JSONObject();
                    playback.put("html5Preference", "HTML5_PREF_WANTS");
                    playback.put("signatureTimestamp", 20110);
                    JSONObject contentCtx = new JSONObject();
                    contentCtx.put("contentPlaybackContext", playback);
                    // playbackContext is a sibling of context, per Kreate.
                    body.put("playbackContext", contentCtx);
                    JSONObject res = post("player", body, c, PLAYER_DEADLINE_MS - (System.currentTimeMillis() - start));
                    StreamResult r = parsePlayer(res, c.name, videoId);
                    r.userAgent = c.userAgent;
                    if (r.url != null && !r.url.isEmpty()) {
                        // Night hunt 2026-12-18: a LOGIN_REQUIRED /
                        // UNPLAYABLE response can still carry a stale
                        // url — accepting it immediately skipped every
                        // remaining client. Break only on playable;
                        // keep the first url-bearing result as fallback.
                        boolean playable = r.playabilityStatus == null
                                || r.playabilityStatus.isEmpty()
                                || "OK".equals(r.playabilityStatus);
                        if (playable) {
                            best = r;
                            break;
                        }
                        if (best == null
                                || best.url == null || best.url.isEmpty()) {
                            best = r;
                        }
                    }
                    // Remember the most informative failure (e.g.
                    // LOGIN_REQUIRED) — but never overwrite a
                    // url-bearing fallback with a url-less result
                    // (extraction audit 2026-12-19: client 1
                    // UNPLAYABLE-with-url, client 2 LOGIN_REQUIRED
                    // without one discarded the only playable URL
                    // and the caller fell back for nothing).
                    if (best == null) best = r;
                    else if ((best.url == null || best.url.isEmpty())
                            && !"OK".equals(r.playabilityStatus)) best = r;
                    lastErr = c.name + ": " + r.playabilityStatus
                        + (r.playabilityReason != null
                                && !r.playabilityReason.isEmpty()
                                ? " reason=\"" + r.playabilityReason + "\"" : "")
                        + " visitorData=" + (visitorData.isEmpty() ? "missing" : "present")
                            + (r.sabrOnly ? " SABR-only" : "")
                            + (r.cipherOnly ? " cipher-only" : "");
                    noteClientFailure(c, videoId, lastErr);
                } catch (Exception e) {
                    lastErr = c.name + ": " + e.getMessage();
                    noteClientFailure(c, videoId, lastErr);
                    Log.w(TAG, "player " + c.name + " failed", e);
                }
            }
            final StreamResult fBest = best == null ? new StreamResult() : best;
            if (fBest.url == null || fBest.url.isEmpty()) fBest.error = lastErr;
            mainHandler.post(() -> cb.onResult(fBest));
        });
    }

    /** Fast path (2026-12-20, RiMusic-style): ONE direct /player
     *  POST on the caller's (background) thread — no executor hop,
     *  no 3-host ladder. ANDROID_VR -> IOS,
     *  skipping only a profile in its own cooldown. Each early
     *  profile is capped so a slow first answer cannot consume
     *  the whole urgent budget. Returns null on any failure
     *  so the caller reports resolve failure.
     *  preferClass is the resolver's format decision
     *  ("" = default opus-first); it is honoured exactly, including
     *  the urgent fresh-mint rule that ignores GLOBAL dead marks. */
    public StreamResult getStreamFastSync(String videoId,
                                          String preferClass,
                                          long deadlineMs) {
        long start = System.currentTimeMillis();
        // 1) Bina-token VR/IOS pehle (2026-12-22 fix): web-minted
        // PoToken in mobile legs par LOGIN_REQUIRED / HTTP 400
        // precondition de raha tha — token client-bound hota hai,
        // web token sirf web client ke saath valid hai. Token wait
        // har song par lagne se Next bhi 650ms+ dheema tha.
        // Normal budget me token leg ke liye slice reserve rakho,
        // warna ladder poora deadline kha kar token leg ko budget
        // ke bahar dhakel deti thi. Degraded (chhota) budget me
        // reserve nahi — wahan fail-fast hi sahi hai.
        lastStreamFailureByVideo.remove(videoId);
        long ladderDeadlineMs = deadlineMs >= 2500
                ? deadlineMs - TOKEN_LEG_RESERVE_MS : deadlineMs;
        StringBuilder err = new StringBuilder();
        StreamResult r = runPlayerLadder(videoId, preferClass, ladderDeadlineMs,
                start, err);
        if (r != null) return r;
        if (Thread.currentThread().isInterrupted()) return null;
        // 2) Token leg sirf matching WEB_REMIX client par, sirf
        // VR/IOS fail hone ke baad, aur sirf bache hue deadline
        // budget ke andar (degraded budget me aksar skip).
        StreamResult withToken = runTokenLegWithinBudget(
                videoId, preferClass, deadlineMs, start, false);
        if (withToken != null) return withToken;
        noteStreamFailure(videoId, err.toString());
        DiagnosticsLog.log("ENGINE", "InnerTube fast path failed for \""
                + videoId + "\" (" + err + ") in "
                + (System.currentTimeMillis() - start) + "ms");
        return null;
    }

    private static final long TOKEN_LEG_RESERVE_MS = 1000L;
    // Delay fix 2026-12-22: WEB_REMIX UNPLAYABLE ("page needs
    // reload") ke baad token leg har gaane par mint wait +
    // leg time khaati thi aur fail hoti thi (log: token minted
    // fir UNPLAYABLE, token timeout 599ms leg skipped). Ek
    // UNPLAYABLE ke baad 10 min token leg band — playback
    // NewPipe race par seedha, token bekaar time nahi lega.
    private static volatile long tokenLegBackoffUntilMs = 0L;
    private static final long TOKEN_LEG_BACKOFF_MS = 10 * 60 * 1000L;
    private static final long TOKEN_LEG_MIN_BUDGET_MS = 500L;

    /** Token mint + WEB_REMIX leg, deadline budget ke andar bandha.
     *  Rejected token par cache evict + visitorData invalidate karke
     *  ek baar re-scrape + fresh mint try hota hai (retried=true par
     *  dusri baar nahi). Budget khatm ho to leg skip, log ke saath. */
    private StreamResult runTokenLegWithinBudget(String videoId,
                                                 String preferClass,
                                                 long deadlineMs,
                                                 long start,
                                                 boolean retried) {
        return runTokenLegWithinBudget(videoId, preferClass,
                deadlineMs, start, retried, false);
    }

    /** #17: bypassBackoff=true sirf ek fresh-visitorData retry
     *  ke liye hai. Pehle UNPLAYABLE par backoff set karke
     *  recursive fresh retry hota tha, aur woh retry khud
     *  backoff check par mar jata tha — fresh attempt kabhi
     *  chalta hi nahi tha. Ab: pehla UNPLAYABLE backoff NAHI
     *  lagata (fresh retry ko mauka), backoff tab lagta hai
     *  jab fresh attempt bhi UNPLAYABLE de (ya retry ka raasta
     *  hi na bache). */
    private StreamResult runTokenLegWithinBudget(String videoId,
                                                 String preferClass,
                                                 long deadlineMs,
                                                 long start,
                                                 boolean retried,
                                                 boolean bypassBackoff) {
        if (!bypassBackoff
                && System.currentTimeMillis() < tokenLegBackoffUntilMs) {
            DiagnosticsLog.log("POTOKEN", "token leg skipped — UNPLAYABLE"
                    + " backoff chal raha hai videoId=\"" + videoId + "\"");
            return null;
        }
        long remaining = deadlineMs - (System.currentTimeMillis() - start);
        if (remaining < TOKEN_LEG_MIN_BUDGET_MS) {
            DiagnosticsLog.log("POTOKEN", "token leg skipped — budget "
                    + remaining + "ms baki (deadline " + deadlineMs
                    + "ms) videoId=\"" + videoId + "\"");
            return null;
        }
        if (!isVisitorDataFresh()) {
            refreshVisitorData();
            awaitVisitorData(Math.min(350L, remaining / 4));
        }
        if (visitorData.isEmpty()) {
            DiagnosticsLog.log("POTOKEN", "visitorData missing — token leg skipped"
                    + " videoId=\"" + videoId + "\"");
            return null;
        }
        String usedVisitorData = visitorData;
        remaining = deadlineMs - (System.currentTimeMillis() - start);
        if (remaining < TOKEN_LEG_MIN_BUDGET_MS) {
            DiagnosticsLog.log("POTOKEN", "token leg skipped — visitorData "
                    + "wait ke baad budget " + remaining + "ms videoId=\""
                    + videoId + "\"");
            return null;
        }
        // Mint wait budget ka aadha se zyada nahi, leg ke liye bache.
        long waitMs = Math.min(650L, remaining / 2);
        long tokenStart = System.currentTimeMillis();
        FlutePoTokenResult tokens =
                FlutePoTokenManager.getTokens(videoId, usedVisitorData, waitMs);
        if (tokens == null) {
            DiagnosticsLog.log("POTOKEN", "token null/unavailable videoId=\""
                    + videoId + "\" wait=" + waitMs + "ms — leg skipped");
            return null;
        }
        if (!isPlausiblePoToken(tokens.getPlayerRequestPoToken())
                || !isPlausiblePoToken(tokens.getStreamingDataPoToken())) {
            FlutePoTokenManager.evict(videoId, usedVisitorData);
            DiagnosticsLog.log("POTOKEN", "token format invalid videoId=\""
                    + videoId + "\" playerLen="
                    + tokens.getPlayerRequestPoToken().length()
                    + " streamingLen=" + tokens.getStreamingDataPoToken().length()
                    + " — evict, bheja nahi");
            return null;
        }
        DiagnosticsLog.log("POTOKEN", "token minted (generation OK, usage unproven)"
                + " videoId=\"" + videoId + "\" wait="
                + (System.currentTimeMillis() - tokenStart)
                + "ms playerLen=" + tokens.getPlayerRequestPoToken().length()
                + " streamingLen=" + tokens.getStreamingDataPoToken().length()
                + " leg=WEB_REMIX (VR/IOS par web token nahi bheja)");
        remaining = deadlineMs - (System.currentTimeMillis() - start);
        if (remaining < 250) {
            DiagnosticsLog.log("POTOKEN", "token leg skipped — mint ke baad "
                    + "budget " + remaining + "ms videoId=\"" + videoId + "\"");
            return null;
        }
        StringBuilder tokenErr = new StringBuilder();
        StreamResult withToken = runWebRemixTokenLeg(videoId, preferClass,
                tokens, Math.min(2200L, remaining), tokenErr,
                usedVisitorData);
        if (withToken != null) {
            DiagnosticsLog.log("POTOKEN", "token ACCEPTED via WEB_REMIX"
                    + " videoId=\"" + videoId + "\" itag=" + withToken.itag);
            return withToken;
        }
        boolean unplayable =
                tokenErr.toString().contains("UNPLAYABLE");
        if (unplayable) {
            noteStreamFailure(videoId,
                    "WEB_REMIX: " + tokenErr.toString());
        }
        // #17: backoff abhi nahi — pehle fresh retry ko ek
        // mauka (neeche). Backoff wahi lagta hai jahan retry
        // khatm hota hai aur result phir bhi UNPLAYABLE hai.
        if (unplayable && retried) {
            tokenLegBackoffUntilMs =
                    System.currentTimeMillis() + TOKEN_LEG_BACKOFF_MS;
            DiagnosticsLog.log("POTOKEN", "fresh token retry bhi "
                    + "UNPLAYABLE — token leg backoff ON 10m");
        }
        DiagnosticsLog.log("POTOKEN", "token rejected/unusable via WEB_REMIX"
                + " videoId=\"" + videoId + "\" (" + tokenErr
                + ") — NewPipe/iframe fallback bacha hai");
        // Rejected token cache me pada rahe to har retry wahi marega.
        FlutePoTokenManager.evict(videoId, usedVisitorData);
        if (retried || Thread.currentThread().isInterrupted()) {
            return null;
        }
        // Ek baar: visitorData hi stale/rejected ho sakta hai —
        // invalidate + re-scrape, naya VD mile to fresh mint + leg.
        // 429/5xx par retry nahi (negative cache Manager me lag chuka).
        String errText = tokenErr.toString();
        if (errText.contains("HTTP 429") || errText.contains("HTTP 5")) {
            if (unplayable) {
                tokenLegBackoffUntilMs = System.currentTimeMillis()
                        + TOKEN_LEG_BACKOFF_MS;
            }
            return null;
        }
        invalidateVisitorData(usedVisitorData);
        refreshVisitorData();
        long retryRemaining = deadlineMs - (System.currentTimeMillis() - start);
        awaitVisitorData(Math.min(350L, Math.max(0L, retryRemaining / 4)));
        if (visitorData.isEmpty() || visitorData.equals(usedVisitorData)) {
            DiagnosticsLog.log("POTOKEN", "visitorData re-scrape par naya "
                    + "nahi mila — token retry nahi videoId=\"" + videoId + "\"");
            // #17: fresh retry ka raasta nahi bacha — UNPLAYABLE
            // par backoff ab lagta hai.
            if (unplayable) {
                tokenLegBackoffUntilMs = System.currentTimeMillis()
                        + TOKEN_LEG_BACKOFF_MS;
                DiagnosticsLog.log("POTOKEN", "UNPLAYABLE + fresh "
                        + "retry unavailable — token leg backoff ON 10m");
            }
            return null;
        }
        DiagnosticsLog.log("POTOKEN", "visitorData refreshed after token "
                + "rejection — ek fresh token retry videoId=\"" + videoId + "\"");
        // #17: bypassBackoff=true — yeh ek fresh attempt backoff
        // check par nahi marega; iske UNPLAYABLE par upar
        // retried=true wala backoff lagega.
        return runTokenLegWithinBudget(videoId, preferClass, deadlineMs,
                start, true, true);
    }

    /** Stale/rejected visitorData hatao: us session ke cached token
     *  bhi evict, aur refresh throttle reset taaki re-scrape turant ho. */
    private void invalidateVisitorData(String expected) {
        // Persisted copy bhi hatao, warna agla process (ya dusra
        // instance) wahi rejected VD utha kar phir marega. Sirf
        // tab jab persisted VD wahi rejected wala ho — kisi aur
        // instance ka naya session na ude.
        try {
            SharedPreferences prefs = visitorPrefs();
            if (prefs != null && expected != null
                    && expected.equals(prefs.getString("vd", ""))) {
                prefs.edit().clear().apply();
            }
        } catch (Throwable ignored) {
        }
        synchronized (visitorSessionLock) {
            if (expected != null && expected.equals(visitorData)) {
                // Whole session goes, not just the VD: a leftover
                // cookie/version/STS must not pair with the next
                // scrape's VD.
                visitorData = "";
                scrapedWebClientVersion = "";
                scrapedSts = 0L;
                visitorCookie = "";
                visitorFetchedAtMs = 0L;
            }
        }
        visitorRefreshAttemptAtMs = 0L;
        if (expected != null) FlutePoTokenManager.invalidateSession(expected);
    }

    /** Token format sanity: base64url-ish, makool length. String
     *  banna hi success nahi — asal ACCEPTED log player response
     *  playable hone par hi aata hai. */
    private static boolean isPlausiblePoToken(String t) {
        if (t == null || t.length() < 40 || t.length() > 4096) return false;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            boolean ok = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9') || ch == '-' || ch == '_'
                    || ch == '=' || ch == '+' || ch == '/';
            if (!ok) return false;
        }
        return true;
    }

    /** Web token ka matching leg: WEB_REMIX + visitorData (music
     *  host se scraped) + serviceIntegrityDimensions.poToken +
     *  streaming pot=. Sirf direct playable 251/140 accept;
     *  SABR/cipher-only reject (log me wajah). Cooldown nahi —
     *  token failure kisi client ko bench nahi karega. */
    private StreamResult runWebRemixTokenLeg(String videoId, String preferClass,
                                             FlutePoTokenResult tokens,
                                             long budgetMs,
                                             StringBuilder lastErrOut,
                                             String usedVisitorData) {
        try {
            // Session snapshot: version/STS/cookie only count when
            // they belong to the VD the token was minted under. A
            // refresh between mint and leg must not re-pair them.
            VisitorSession session = snapshotVisitorSession();
            boolean sessionMatches = usedVisitorData != null
                    && usedVisitorData.equals(session.visitorData);
            String webVersion = sessionMatches
                    && !session.clientVersion.isEmpty()
                    ? session.clientVersion : WEB_REMIX.version;
            long sessionSts = sessionMatches ? session.sts : 0L;
            String sessionCookie = sessionMatches ? session.cookie : "";
            JSONObject body = baseContext(WEB_REMIX,
                    usedVisitorData, webVersion);
            body.put("videoId", videoId);
            body.put("contentCheckOk", true);
            body.put("racyCheckOk", true);
            JSONObject playback = new JSONObject();
            playback.put("html5Preference", "HTML5_PREF_WANTS");
            playback.put("signatureTimestamp",
                    sessionSts > 0 ? sessionSts : 20110);
            JSONObject contentCtx = new JSONObject();
            contentCtx.put("contentPlaybackContext", playback);
            body.put("playbackContext", contentCtx);
            JSONObject sid = new JSONObject();
            sid.put("poToken", tokens.getPlayerRequestPoToken());
            body.put("serviceIntegrityDimensions", sid);
            DiagnosticsLog.log("POTOKEN", "token leg session: clientVersion="
                    + webVersion + " sts="
                    + (sessionSts > 0 ? sessionSts : 20110)
                    + " cookie=" + (!sessionCookie.isEmpty())
                    + " sessionMatch=" + sessionMatches
                    + " vd=usedVisitorData (mint wala hi)");
            JSONObject res = postOnce(HOSTS[0], "player", body, WEB_REMIX,
                    Math.max(250L, budgetMs), videoId,
                    usedVisitorData, webVersion, sessionCookie);
            StreamResult r = parsePlayer(res, WEB_REMIX.name, videoId,
                    preferClass == null ? "" : preferClass);
            r.userAgent = WEB_REMIX.userAgent;
            appendStreamingPoToken(r, tokens.getStreamingDataPoToken());
            boolean playable = r.playabilityStatus == null
                    || r.playabilityStatus.isEmpty()
                    || "OK".equals(r.playabilityStatus);
            boolean directAudio = r.url != null && !r.url.isEmpty()
                    && isDirectAudioItag(r.itag)
                    && !r.sabrOnly && !r.cipherOnly;
            if (playable && directAudio) return r;
            lastErrOut.append("WEB_REMIX: ").append(r.playabilityStatus)
                    .append(r.playabilityReason != null
                            && !r.playabilityReason.isEmpty()
                            ? " reason=\"" + r.playabilityReason + "\"" : "")
                    .append(r.sabrOnly ? " SABR-only" : "")
                    .append(r.cipherOnly ? " cipher-only" : "")
                    .append(!directAudio && r.url != null && !r.url.isEmpty()
                            ? " unsupported itag " + r.itag : "")
                    .append(r.error != null && !r.error.isEmpty()
                            ? " " + r.error : "");
            return null;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            lastErrOut.append("WEB_REMIX: ").append(msg);
            // 429/5xx: chhota negative cache — rate-limit par
            // har gaane ke saath mint+leg dobara mat maro.
            if (msg.contains("HTTP 429")) FlutePoTokenManager.noteHttpFailure(429);
            else if (msg.contains("HTTP 5")) FlutePoTokenManager.noteHttpFailure(503);
            return null;
        }
    }

    /** ANDROID_VR -> IOS ladder, ek pass, bina token ke. (Purane
     *  requestPoToken/streamPoToken/tokenPass params 2026-12-22 ko
     *  hataye: web token mobile legs par bhejna dead trap tha,
     *  koi caller token pass nahi karta tha.) */
    private StreamResult runPlayerLadder(String videoId, String preferClass,
                                         long deadlineMs, long start,
                                         StringBuilder lastErrOut) {
        // Link turant fast (2026-12-22, user voice): VR aur IOS
        // pehle ek ke baad ek chalte the — VR dheema fail ho to
        // IOS uske baad shuru hota tha (attempt cap 2.2s tak).
        // Ab dono eligible client SAATH daudte hain, pehla direct
        // link jeet-ta hai, haarnewala socket band. Ek hi eligible
        // ho (dusra cooldown) to purana single raasta. Cooldown
        // note sirf asal fail par — race haarne/cancel par nahi.
        List<ClientDef> eligible = new ArrayList<>();
        String lastErr = "";
        for (ClientDef c : new ClientDef[]{ANDROID_VR, IOS}) {
            if (isPlayerClientCoolingDown(c, System.currentTimeMillis())) {
                lastErr = c.name + ": cooling down after recent hard rejection";
                DiagnosticsLog.log("ENGINE", "InnerTube " + c.name
                        + " skipped for \"" + videoId + "\" — client cooldown");
            } else {
                eligible.add(c);
            }
        }
        if (eligible.isEmpty()) { lastErrOut.append(lastErr); return null; }
        long remaining = deadlineMs - (System.currentTimeMillis() - start);
        if (remaining < 250) { lastErrOut.append(lastErr); return null; }
        if (eligible.size() == 1) {
            StringBuilder err = new StringBuilder();
            StreamResult r = attemptPlayerClient(eligible.get(0), videoId,
                    preferClass, remaining, err, null);
            if (r != null) return r;
            lastErrOut.append(err);
            return null;
        }
        AtomicBoolean decided = new AtomicBoolean(false);
        java.util.concurrent.ExecutorCompletionService<StreamResult> race =
                new java.util.concurrent.ExecutorCompletionService<>(executor);
        List<java.util.concurrent.Future<StreamResult>> legs = new ArrayList<>();
        final StringBuilder[] errs = {new StringBuilder(), new StringBuilder()};
        // Data bachat stagger (2026-12-25): aakhri jeetne wala
        // client 10m ke andar jeeta ho to use 450ms akele mauka —
        // aksar wahi jeet-ta hai aur dusre client ka poora
        // /player jawab download hi nahi hota. Fail ho to dusra
        // TURANT shuru (450ms intezaar nahi), 450ms me jawab na
        // aaye to dusra race me jud jata hai (purani race waisi
        // hi). Jeetne wala yaad na ho / purana ho to dono saath
        // — pehla gaana aur bimaar haal bilkul purana raasta.
        // Risk sirf itna: jeetne wala dheema-fail ho to dusra
        // 450ms late shuru; never-stop par asar nahi (deadline,
        // token leg, NewPipe race sab waise hi peeche hain).
        int firstIdx = 0;
        boolean stagger = false;
        long winnerAgeMs = System.currentTimeMillis()
                - sLastPlayerWinnerAtMs;
        if (sLastPlayerWinnerAtMs > 0 && winnerAgeMs < 10 * 60_000L) {
            for (int i = 0; i < eligible.size(); i++) {
                if (eligible.get(i).name.equals(sLastPlayerWinner)) {
                    firstIdx = i;
                    stagger = true;
                    break;
                }
            }
        }
        final int[] order = stagger
                ? new int[]{firstIdx, 1 - firstIdx}
                : new int[]{0, 1};
        try {
            int submitted = 0;
            int done = 0;
            while (done < eligible.size()) {
                if (submitted == 0
                        || (!stagger && submitted < eligible.size())
                        || (stagger && submitted == 1 && done >= 1)
                        || (stagger && submitted == 1 && done == 0
                            && System.currentTimeMillis() - start
                                >= 450L)) {
                    // Upar ki shartein: pehla hamesha; bina stagger
                    // dusra turant; stagger me dusra pehle ke fail
                    // par ya 450ms baad. Budget har submit par
                    // taaza — dusre ko bacha hua hi samay mile.
                    while (submitted < eligible.size()
                            && (!stagger || submitted == 0
                                || done >= 1
                                || System.currentTimeMillis() - start
                                    >= 450L)) {
                        final int idx = order[submitted];
                        final ClientDef c = eligible.get(idx);
                        final StringBuilder err = errs[idx];
                        final long budget = Math.max(250L,
                                deadlineMs - (System.currentTimeMillis()
                                        - start));
                        legs.add(race.submit(() -> attemptPlayerClient(
                                c, videoId, preferClass, budget, err,
                                decided)));
                        submitted++;
                        if (stagger) break;
                    }
                }
                long waitMs = deadlineMs
                        - (System.currentTimeMillis() - start);
                if (waitMs <= 0) break;
                if (stagger && submitted == 1 && done == 0) {
                    // 450ms par jaag kar dusra leg shuru karna hai.
                    long untilStagger = 450L
                            - (System.currentTimeMillis() - start);
                    if (untilStagger > 0) {
                        waitMs = Math.min(waitMs, untilStagger);
                    }
                }
                java.util.concurrent.Future<StreamResult> f =
                        race.poll(waitMs,
                                java.util.concurrent.TimeUnit.MILLISECONDS);
                if (f == null) {
                    // Stagger jaag: dusra leg abhi shuru karo,
                    // warna deadline khatm.
                    if (stagger && submitted == 1 && done == 0
                            && deadlineMs - (System.currentTimeMillis()
                                    - start) > 250L) {
                        continue;
                    }
                    break;
                }
                done++;
                StreamResult r = null;
                try { r = f.get(); } catch (Throwable ignored) {}
                if (r != null) {
                    decided.set(true);
                    DiagnosticsLog.log("ENGINE", "InnerTube parallel ladder winner in "
                            + (System.currentTimeMillis() - start) + "ms \"" + videoId + "\""
                            + (stagger && submitted == 1
                                    ? " (stagger: dusra client download hi nahi hua)"
                                    : ""));
                    return r;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            decided.set(true);
            for (java.util.concurrent.Future<StreamResult> f : legs) {
                if (!f.isDone()) f.cancel(true);
            }
            cancelPlayerRequests(videoId);
        }
        String joined = (errs[0].length() > 0 ? errs[0].toString() : "")
                + (errs[1].length() > 0 ? " | " + errs[1] : "");
        lastErrOut.append(joined.isEmpty() ? lastErr : joined);
        return null;
    }

    private StreamResult attemptPlayerClient(ClientDef c, String videoId,
                                             String preferClass,
                                             long attemptBudgetMs,
                                             StringBuilder errOut,
                                             AtomicBoolean decided) {
        try {
            JSONObject body = baseContext(c);
            body.put("videoId", videoId);
            body.put("contentCheckOk", true);
            body.put("racyCheckOk", true);
            JSONObject playback = new JSONObject();
            playback.put("html5Preference", "HTML5_PREF_WANTS");
            playback.put("signatureTimestamp", 20110);
            JSONObject contentCtx = new JSONObject();
            contentCtx.put("contentPlaybackContext", playback);
            body.put("playbackContext", contentCtx);
            JSONObject res = postOnce(HOSTS[2], "player", body, c,
                    attemptBudgetMs, videoId);
            StreamResult r = parsePlayer(res, c.name, videoId,
                    preferClass == null ? "" : preferClass);
            r.userAgent = c.userAgent;
            boolean playable = r.playabilityStatus == null
                    || r.playabilityStatus.isEmpty()
                    || "OK".equals(r.playabilityStatus);
            boolean directAudio = r.url != null && !r.url.isEmpty()
                    && isDirectAudioItag(r.itag)
                    && !r.sabrOnly && !r.cipherOnly;
            if (playable && directAudio) {
                noteClientSuccess(c);
                return r;
            }
            String lastErr = c.name + ": " + r.playabilityStatus
                    + (r.playabilityReason != null
                            && !r.playabilityReason.isEmpty()
                            ? " reason=\"" + r.playabilityReason + "\"" : "")
                    + " visitorData=" + (visitorData.isEmpty() ? "missing" : "present")
                    + (r.sabrOnly ? " SABR-only" : "")
                    + (r.cipherOnly ? " cipher-only" : "")
                    + (!directAudio && r.url != null && !r.url.isEmpty()
                            ? " unsupported itag " + r.itag : "")
                    + (r.error != null && !r.error.isEmpty()
                            ? " " + r.error : "");
            errOut.append(lastErr);
            if (decided == null || !decided.get()) {
                noteClientFailure(c, videoId, lastErr);
            }
        } catch (Exception e) {
            String lastErr = c.name + ": " + e.getMessage();
            errOut.append(lastErr);
            boolean cancelled = Thread.currentThread().isInterrupted()
                    || (decided != null && decided.get());
            if (!cancelled) noteClientFailure(c, videoId, lastErr);
        }
        return null;
    }

    /** Streaming-data PoToken direct audio URLs par pot= jodta hai. */
    private static void appendStreamingPoToken(StreamResult result, String token) {
        if (result == null || token == null || token.isEmpty()) return;
        try {
            String enc = java.net.URLEncoder.encode(token, "UTF-8");
            if (result.url != null && !result.url.isEmpty() && !result.url.contains("pot="))
                result.url += (result.url.contains("?") ? "&" : "?") + "pot=" + enc;
            if (result.alternateUrl != null && !result.alternateUrl.isEmpty()
                    && !result.alternateUrl.contains("pot="))
                result.alternateUrl += (result.alternateUrl.contains("?") ? "&" : "?") + "pot=" + enc;
        } catch (Throwable ignored) {}
    }

    /** Already-scheduled visitorData refresh ko thoda wait karo. */
    private void awaitVisitorData(long maxWaitMs) {
        long until = System.currentTimeMillis() + Math.max(0L, maxWaitMs);
        while (!isVisitorDataFresh() && visitorRefreshInFlight.get()
                && System.currentTimeMillis() < until) {
            if (Thread.currentThread().isInterrupted()) return;
            try { Thread.sleep(20L); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** v2.4 RDAMVM Song Radio (RiMusic/Kreate method): POST /next with
     *  clientName WEB_REMIX, videoId AND playlistId "RDAMVM"+videoId, parse
     *  playlistPanelRenderer.contents, skip the currently playing song,
     *  and keep the continuation token for the next batch. */
    public void getSimilar(final String videoId, final SimilarCallback cb) {
        getRadio(videoId, result -> cb.onResult(
                result.tracks, result.clientUsed,
                result.tracks != null && !result.tracks.isEmpty() ? "" : result.error));
    }

    public void getRadio(final String videoId, final RadioCallback cb) {
        executor.execute(() -> {
            RadioResult result = fetchRadio(videoId);
            final RadioResult fResult = result;
            mainHandler.post(() -> cb.onResult(fResult));
        });
    }

    private RadioResult fetchRadio(final String videoId) {
        long start = System.currentTimeMillis();
        RadioResult result = new RadioResult();
        String lastErr = "";
        for (ClientDef c : NEXT_CLIENTS) {
            if (System.currentTimeMillis() - start > SIMILAR_DEADLINE_MS) {
                lastErr = "deadline " + SIMILAR_DEADLINE_MS + "ms exceeded";
                break;
            }
            try {
                JSONObject body = baseContext(c);
                body.put("videoId", videoId);
                // playlistId "RDAMVM<videoId>" = radio/autoplay mix.
                body.put("playlistId", "RDAMVM" + videoId);
                JSONObject res = post("next", body, c, SIMILAR_DEADLINE_MS - (System.currentTimeMillis() - start));
                List<Track> tracks = parseNext(res);
                // Skip the currently playing song.
                List<Track> filtered = new ArrayList<>();
                for (Track t : tracks) {
                    if (!videoId.equals(t.videoId)) filtered.add(t);
                }
                if (!filtered.isEmpty()) {
                    result.tracks = filtered;
                    result.continuation = parseNextContinuation(res);
                    result.clientUsed = c.name;
                    return result;
                }
                lastErr = c.name + ": 0 results";
            } catch (Exception e) {
                lastErr = c.name + ": " + e.getMessage();
                Log.w(TAG, "next " + c.name + " failed", e);
            }
        }
        result.error = lastErr;
        return result;
    }

    /** v2.4: spend a saved RDAMVM continuation token — POST /next with
     *  just {continuation}. The response carries more
     *  playlistPanelVideoRenderer items under
     *  onResponseReceivedActions[].appendContinuationItemsAction
     *  .continuationItems, plus a fresh continuation token. */
    public void getRadioContinuation(final String continuation, final RadioCallback cb) {
        executor.execute(() -> {
            long start = System.currentTimeMillis();
            RadioResult result = new RadioResult();
            String lastErr = "";
            for (ClientDef c : NEXT_CLIENTS) {
                if (System.currentTimeMillis() - start > SIMILAR_DEADLINE_MS) {
                    lastErr = "deadline " + SIMILAR_DEADLINE_MS + "ms exceeded";
                    break;
                }
                try {
                    JSONObject body = baseContext(c);
                    body.put("continuation", continuation);
                    JSONObject res = post("next", body, c, SIMILAR_DEADLINE_MS - (System.currentTimeMillis() - start));
                    List<Track> tracks = parseNext(res);
                    if (tracks != null && !tracks.isEmpty()) {
                        result.tracks = tracks;
                        result.continuation = parseNextContinuation(res);
                        result.clientUsed = c.name;
                        break;
                    }
                    lastErr = c.name + ": 0 results";
                } catch (Exception e) {
                    lastErr = c.name + ": " + e.getMessage();
                    Log.w(TAG, "next-continuation " + c.name + " failed", e);
                }
            }
            if ((result.tracks == null || result.tracks.isEmpty()) && result.error.isEmpty()) {
                result.error = lastErr;
            }
            final RadioResult fResult = result;
            mainHandler.post(() -> cb.onResult(fResult));
        });
    }

    /** Best-effort visitorData fetch (GET music.youtube.com, scrape it).
     *  A single guarded refresh is shared by all song requests; otherwise
     *  every empty visitorData check can create another homepage request. */
    public void refreshVisitorData() {
        if (isVisitorDataFresh()) return;
        // Pehle persisted session: TTL ke andar ho to scrape
        // bilkul nahi (150-400KB homepage bacha). Scrape sirf
        // expiry / kabhi-na-mila / rejection-invalidate par.
        if (loadPersistedVisitorSession()) return;
        long now = System.currentTimeMillis();
        if (now - visitorRefreshAttemptAtMs < VISITOR_REFRESH_RETRY_MS) return;
        if (!visitorRefreshInFlight.compareAndSet(false, true)) return;
        visitorRefreshAttemptAtMs = now;
        try {
            executor.execute(() -> {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection)
                            new URL("https://music.youtube.com/").openConnection();
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setRequestProperty("User-Agent", WEB_REMIX.userAgent);
                    conn.setRequestProperty("Accept-Encoding", "gzip");
                    if (conn.getResponseCode() == 200) {
                        // Scrape into LOCALS first: nothing is
                        // committed unless the VD itself scrapes,
                        // then VD+version+STS+cookie commit as one
                        // session (commitVisitorSession).
                        String scrapedCookie = "";
                        String scrapedVersion = "";
                        long scrapedStsLocal = 0L;
                        // Session cookie usi response se — token leg
                        // par wahi cookie jayegi jis session ka
                        // visitorData hai.
                        try {
                            java.util.List<String> setCookies =
                                    conn.getHeaderFields().get("Set-Cookie");
                            if (setCookies != null) {
                                StringBuilder jar = new StringBuilder();
                                for (String sc : setCookies) {
                                    String pair = sc.split(";", 2)[0].trim();
                                    if (pair.contains("=")) {
                                        if (jar.length() > 0) jar.append("; ");
                                        jar.append(pair);
                                    }
                                }
                                if (jar.length() > 0) {
                                    scrapedCookie = jar.toString();
                                }
                            }
                        } catch (Throwable ignored) {}
                        long[] visitorWire = new long[1];
                        String html = readAllWire(conn,
                                conn.getInputStream(),
                                System.currentTimeMillis() + 60_000,
                                visitorWire);
                        FluteDataUsage.noteVisitorBytes(visitorWire[0]);
                        FluteDataUsage.noteHostBytes("youtube.com", visitorWire[0]);
                        // Fully read+closed: keep-alive pool reuse
                        // instead of disconnect in finally.
                        conn = null;
                        try {
                            Matcher vm = Pattern.compile(
                                    "\"(?:INNERTUBE_CLIENT_VERSION|INNERTUBE_CONTEXT_CLIENT_VERSION)\"\\s*:\\s*\"(1\\.[0-9.]+)\"")
                                    .matcher(html);
                            if (vm.find()) {
                                scrapedVersion = vm.group(1);
                            }
                            Matcher sm = Pattern.compile(
                                    "\"(?:STS|signatureTimestamp)\"\\s*:\\s*(\\d{4,6})")
                                    .matcher(html);
                            if (sm.find()) {
                                scrapedStsLocal =
                                        Long.parseLong(sm.group(1));
                            }
                        } catch (Throwable ignored) {}
                        Matcher m = Pattern.compile("\"visitorData\"\\s*:\\s*\"([^\"]+)\"")
                                .matcher(html);
                        if (m.find()) {
                            // Page JSON me \u003d jaise escapes hote
                            // hain — raw scraped value header/body me
                            // mismatch karti thi, unescape karke rakho.
                            String scraped = unescapeJsonString(m.group(1));
                            if (!scraped.isEmpty()) {
                                commitVisitorSession(scraped,
                                        scrapedVersion, scrapedStsLocal,
                                        scrapedCookie);
                                DiagnosticsLog.log("POTOKEN",
                                        "visitor session committed atomically"
                                        + " version="
                                        + (scrapedVersion.isEmpty()
                                                ? "default" : scrapedVersion)
                                        + " sts=" + scrapedStsLocal
                                        + " cookie="
                                        + (!scrapedCookie.isEmpty()));
                            } else {
                                DiagnosticsLog.log("POTOKEN",
                                        "visitor scrape VD empty — "
                                        + "session NOT committed");
                            }
                        } else {
                            DiagnosticsLog.log("POTOKEN",
                                    "visitor scrape no VD in page — "
                                    + "session NOT committed");
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "visitorData refresh failed", e);
                } finally {
                    if (conn != null) conn.disconnect();
                    visitorRefreshInFlight.set(false);
                }
            });
        } catch (Throwable t) {
            visitorRefreshInFlight.set(false);
            Log.w(TAG, "visitorData refresh could not be scheduled", t);
        }
    }

    /** JSON string escapes (\\uXXXX, \/, \\, \") kholo. JSONObject
     *  parser hi istemal karo taaki har escape sahi khule; fail ho
     *  to raw value wapas. */
    private static String unescapeJsonString(String raw) {
        if (raw == null || raw.indexOf('\\') < 0) return raw == null ? "" : raw;
        try {
            return new JSONObject("{\"v\":\"" + raw + "\"}").getString("v");
        } catch (Exception e) {
            return raw;
        }
    }

    /** Cancel active /player sockets for a superseded song. */
    public void cancelPlayerRequests(String videoId) {
        if (videoId == null || videoId.isEmpty()) return;
        Set<HttpURLConnection> calls;
        synchronized (playerCallsLock) {
            Set<HttpURLConnection> found = activePlayerCalls.remove(videoId);
            calls = found == null ? null : new HashSet<>(found);
        }
        if (calls != null) {
            for (HttpURLConnection call : calls) {
                try { call.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private void registerPlayerCall(String videoId, HttpURLConnection call) {
        if (videoId == null || videoId.isEmpty()) return;
        synchronized (playerCallsLock) {
            Set<HttpURLConnection> calls = activePlayerCalls.get(videoId);
            if (calls == null) {
                calls = new HashSet<>();
                activePlayerCalls.put(videoId, calls);
            }
            calls.add(call);
        }
    }

    private void unregisterPlayerCall(String videoId, HttpURLConnection call) {
        if (videoId == null || videoId.isEmpty()) return;
        synchronized (playerCallsLock) {
            Set<HttpURLConnection> calls = activePlayerCalls.get(videoId);
            if (calls != null) {
                calls.remove(call);
                if (calls.isEmpty()) activePlayerCalls.remove(videoId);
            }
        }
    }

    // ------------------------------------------------------------------
    // HTTP + context
    // ------------------------------------------------------------------

    private JSONObject baseContext(ClientDef c) throws Exception {
        return baseContext(c, null, null);
    }

    /** vdOverride/versionOverride: token leg ke liye — body me
     *  WAHI visitorData + clientVersion jaye jis session par
     *  token mint hua tha, beech me refresh hua naya VD nahi. */
    private JSONObject baseContext(ClientDef c, String vdOverride,
                                   String versionOverride) throws Exception {
        JSONObject client = new JSONObject();
        client.put("clientName", c.name);
        client.put("clientVersion",
                versionOverride != null && !versionOverride.isEmpty()
                        ? versionOverride : c.version);
        client.put("hl", "en");
        client.put("gl", "US");
        client.put("platform", c.platform);
        if (c.deviceMake != null && !c.deviceMake.isEmpty()) client.put("deviceMake", c.deviceMake);
        if (c.deviceModel != null && !c.deviceModel.isEmpty()) client.put("deviceModel", c.deviceModel);
        if (c.osName != null && !c.osName.isEmpty()) client.put("osName", c.osName);
        if (c.osVersion != null && !c.osVersion.isEmpty()) client.put("osVersion", c.osVersion);
        if (c.androidSdkVersion > 0) client.put("androidSdkVersion", c.androidSdkVersion);
        // Web-scraped visitorData sirf web (DESKTOP) clients ko:
        // VR/IOS payload me web visitorData mismatch precondition
        // 400 / LOGIN_REQUIRED ki ek wajah ban sakta hai.
        String vd = vdOverride != null ? vdOverride : visitorData;
        if (!vd.isEmpty() && "DESKTOP".equals(c.platform)) {
            client.put("visitorData", vd);
        }
        JSONObject context = new JSONObject();
        context.put("client", client);
        JSONObject body = new JSONObject();
        body.put("context", context);
        return body;
    }

    private void cancelActiveSearchCalls() {
        synchronized (activeSearchCalls) {
            for (HttpURLConnection c : activeSearchCalls) {
                try { c.disconnect(); } catch (Throwable ignored) {}
            }
            activeSearchCalls.clear();
        }
    }

    private JSONObject post(String endpoint, JSONObject body, ClientDef c, long deadlineMs) throws Exception {
        long start = System.currentTimeMillis();
        Exception last = null;
        for (String host : HOSTS) {
            long remaining = deadlineMs - (System.currentTimeMillis() - start);
            if (remaining <= 0) throw new Exception("deadline " + deadlineMs + "ms exceeded");
            try {
                return postOnce(host, endpoint, body, c, remaining);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last != null ? last : new Exception("InnerTube unreachable");
    }

    /** v1.5: one POST to one host — the per-host attempt extracted
     *  from post() unchanged, so searchVideos can pin the WEB client
     *  to www.youtube.com (posting it to music.youtube.com first would
     *  return a 200 with an unusable payload and hide the real host). */
    private JSONObject postOnce(String host, String endpoint, JSONObject body,
                                ClientDef c, long deadlineMs) throws Exception {
        return postOnce(host, endpoint, body, c, deadlineMs, null);
    }

    private JSONObject postOnce(String host, String endpoint, JSONObject body,
                                ClientDef c, long deadlineMs,
                                String playerVideoId) throws Exception {
        return postOnce(host, endpoint, body, c, deadlineMs,
                playerVideoId, null, null);
    }

    private JSONObject postOnce(String host, String endpoint, JSONObject body,
                                ClientDef c, long deadlineMs,
                                String playerVideoId, String vdOverride,
                                String versionOverride) throws Exception {
        return postOnce(host, endpoint, body, c, deadlineMs,
                playerVideoId, vdOverride, versionOverride, null);
    }

    private JSONObject postOnce(String host, String endpoint, JSONObject body,
                                ClientDef c, long deadlineMs,
                                String playerVideoId, String vdOverride,
                                String versionOverride,
                                String cookieOverride) throws Exception {
        long remaining = deadlineMs;
        if (remaining <= 0) throw new Exception("deadline " + deadlineMs + "ms exceeded");
        final long deadlineAbsMs = System.currentTimeMillis() + remaining;
        String urlStr = host + endpoint;
        if (!INNER_TUBE_API_KEY.isEmpty()) urlStr += "?key=" + INNER_TUBE_API_KEY;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            if ("search".equals(endpoint)) activeSearchCalls.add(conn);
            if (playerVideoId != null) {
                registerPlayerCall(playerVideoId, conn);
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("player request superseded");
                }
            }
            conn.setConnectTimeout((int) Math.min(CONNECT_TIMEOUT_MS, remaining));
            conn.setReadTimeout((int) Math.min(READ_TIMEOUT_MS, remaining));
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");
            conn.setRequestProperty("User-Agent", c.userAgent);
            conn.setRequestProperty("X-YouTube-Client-Name", c.clientNameHeader);
            conn.setRequestProperty("X-YouTube-Client-Version",
                    versionOverride != null && !versionOverride.isEmpty()
                            ? versionOverride : c.version);
            if (!INNER_TUBE_API_KEY.isEmpty()) {
                conn.setRequestProperty("X-Goog-Api-Key", INNER_TUBE_API_KEY);
            }
            // Mobile player clients (ANDROID_VR/IOS) must not carry a
            // web Origin/Referer: music.youtube.com Origin on an IOS
            // /player POST is HTTP 400, VR answers LOGIN_REQUIRED.
            // Only DESKTOP web clients send them, matched to the host.
            if ("DESKTOP".equals(c.platform)) {
                String vd = vdOverride != null ? vdOverride : visitorData;
                if (!vd.isEmpty()) {
                    conn.setRequestProperty("X-Goog-Visitor-Id", vd);
                }
                // Cookie only from the mint session snapshot
                // (cookieOverride), never the live field — a
                // refresh between mint and leg must not re-pair.
                if (vdOverride != null && cookieOverride != null
                        && !cookieOverride.isEmpty()) {
                    conn.setRequestProperty("Cookie", cookieOverride);
                }
                conn.setRequestProperty("Origin",
                        host.contains("music.youtube.com")
                                ? "https://music.youtube.com"
                                : "https://www.youtube.com");
                conn.setRequestProperty("Referer", c.referer);
            }
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setRequestProperty("Content-Length", String.valueOf(bytes.length));
            try (OutputStream os = conn.getOutputStream()) { os.write(bytes); }
            int code = conn.getResponseCode();
            if (code != 200) {
                String errBody = "";
                try {
                    InputStream es = conn.getErrorStream();
                    long[] errWire = new long[1];
                    if (es != null) errBody = readAllWire(conn, es,
                            deadlineAbsMs, errWire);
                    noteEndpointBytes(endpoint, errWire[0]);
                    // Error body fully read+closed: socket can go
                    // back to the keep-alive pool (see success path).
                    if (playerVideoId != null) unregisterPlayerCall(playerVideoId, conn);
                    activeSearchCalls.remove(conn);
                    conn = null;
                } catch (Exception ignored) {}
                if (errBody.length() > 200) errBody = errBody.substring(0, 200);
                throw new Exception("HTTP " + code + " from " + host + endpoint
                        + " client=" + c.name + "/" + c.version
                        + (errBody.isEmpty() ? "" : " body=" + errBody.replace('\n', ' ')));
            }
            // Absolute deadline from postOnce entry (extraction
            // audit 2026-12-19): now+remaining here re-granted the
            // full budget after connect/write/response-code had
            // already spent part of it, so a slow host could hold
            // the call past its overall deadline.
            long[] wire = new long[1];
            String responseBody = readAllWire(conn,
                    conn.getInputStream(), deadlineAbsMs, wire);
            noteEndpointBytes(endpoint, wire[0]);
            JSONObject parsed = new JSONObject(responseBody);
            // First-song cold fix: body fully read + stream closed
            // (readAll), so do NOT disconnect — the socket returns
            // to HttpURLConnection's keep-alive pool and the next
            // request to this host skips fresh DNS+TLS (the token
            // leg / next song used to pay it every time).
            // Interrupted/error reads still disconnect in finally;
            // cancelPlayerRequests disconnect is untouched.
            if (playerVideoId != null) unregisterPlayerCall(playerVideoId, conn);
            activeSearchCalls.remove(conn);
            conn = null;
            return parsed;
        } finally {
            if (conn != null) {
                if (playerVideoId != null) unregisterPlayerCall(playerVideoId, conn);
                activeSearchCalls.remove(conn);
                conn.disconnect();
            }
        }
    }

    /** Data-usage ginti endpoint se (2026-12-25 Baaki audit):
     *  player=extraction, next=radio, search/browse=searchHome.
     *  Bytes WIRE hain (2026-12-28 openWire) — decompressed
     *  body nahi, warna breakdown kul se 378% ho jata tha. */
    private static void noteEndpointBytes(String endpoint, long bytes) {
        try {
            if (bytes <= 0) return;
            if ("player".equals(endpoint)) {
                FluteDataUsage.noteExtractionInnerTubeBytes(bytes);
            } else if ("next".equals(endpoint)) {
                FluteDataUsage.noteRadioBytes(bytes);
            } else {
                FluteDataUsage.noteSearchHomeBytes(bytes);
            }
            FluteDataUsage.noteHostBytes("youtube.com", bytes);
        } catch (Throwable ignored) {
        }
    }

    private static String readAll(InputStream in) throws Exception {
        return readAll(in, System.currentTimeMillis() + 60_000);
    }

    /** Night hunt 2026-12-18: HttpURLConnection's read timeout is
     *  PER-READ, so a slow-drip response (1 byte every few seconds)
     *  kept readAll alive forever — every caller deadline was only
     *  checked between hosts/clients. The read now stops at the
     *  absolute deadline and at an 8M-char body cap. */
    private static String readAll(InputStream in, long deadlineMs) throws Exception {
        return readAllWire(null, in, deadlineMs, null);
    }

    /** readAll + wire ginti: conn par Accept-Encoding: gzip
     *  set ho to body yahin khulta hai aur wireOut[0] me
     *  compressed bytes aate hain (sachha hisaab). */
    private static String readAllWire(HttpURLConnection conn,
            InputStream in, long deadlineMs, long[] wireOut)
            throws Exception {
        FluteDataUsage.WireReader wire =
                FluteDataUsage.openWire(conn, in);
        StringBuilder sb = new StringBuilder();
        // First-song cold fix: close the stream (it never was) —
        // a fully-read + closed body returns the socket to the
        // keep-alive pool instead of disconnect() forcing fresh
        // DNS+TLS on the next request to the same host.
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(wire.stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("request superseded");
                }
                sb.append(line).append('\n');
                if (sb.length() > 8_000_000) throw new Exception("response too large");
                if (System.currentTimeMillis() > deadlineMs) {
                    throw new Exception("read deadline exceeded");
                }
            }
        }
        if (wireOut != null) wireOut[0] = wire.wireBytes();
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Parsing (static where possible, so the Node fixture test can
    // mirror the same shapes — see tools/InnerTubeParserTest.js)
    // ------------------------------------------------------------------

    /** Audio-only format preference: opus 251, aac 140, then bitrate. */
    /** v1.8.9: tier for InnerTube adaptive audio formats — the same
     *  rule as FluteStreamResolver.audioTrackTier on the live path. This is
     *  the legacy path (innerTubePlay / innerTubeStreamUrl — currently uncalled by the web, which plays
     *  through playNativeTrack/NewPipe), fixed for the same bug class:
     *  the old formatRank/bitrate sort let a higher-bitrate AI-dubbed
     *  track win. The player response marks each format's audioTrack
     *  {displayName, audioIsDefault}: the original is "… (original)"
     *  and/or audioIsDefault. 0 = original, 1 = no audioTrack object
     *  (single-language video), 2 = anything else (a dub). */
    static int audioTrackTier(JSONObject f) {
        try {
            JSONObject at = f.optJSONObject("audioTrack");
            if (at == null) return 1;
            String name = at.optString("displayName", "");
            if (name.toLowerCase(java.util.Locale.ROOT).contains("original")) return 0;
            if (at.optBoolean("audioIsDefault", false)) return 0;
            return 2;
        } catch (Throwable ignored) {
            return 1;
        }
    }

    /** Quality rank (2026-12-25): chhota = behtar. High =
     *  purana rank bilkul waisa (251,140,250,249,139 — default
     *  ab wali quality). Low/medium cap ke andar sabse bada,
     *  cap ke upar sabse chhota (na mile to available hi
     *  bajega, rukega nahi). Ultra = sabse bada bitrate jo
     *  source de; na mile to actual hi sach hai, jhooth nahi.
     *  Web lib/audioQuality.ts qualityRank ka mirror. */
    static double qualityRank(int itag, long bitrate, String mime) {
        String q = FluteAudioQuality.get(null);
        double kbps = bitrate > 0 ? bitrate / 1000.0 : 0;
        if (FluteAudioQuality.ULTRA.equals(q)) return -kbps;
        if (FluteAudioQuality.HIGH.equals(q)) {
            return formatRank(itag, mime) * 1000.0 - kbps;
        }
        double cap = FluteAudioQuality.LOW.equals(q) ? 64 : 96;
        if (kbps > 0 && kbps <= cap) return -kbps;
        if (kbps > cap) return 1000 + kbps;
        double guess;
        switch (itag) {
            case 139: guess = 48; break;
            case 249: guess = 50; break;
            case 250: guess = 70; break;
            case 140: guess = 128; break;
            case 251: guess = 140; break;
            default: guess = 999; break;
        }
        return guess <= cap ? -guess : 1000 + guess;
    }

    /** Direct audio itag jo baj sakta hai. Pehle sirf 251/140
     *  accept hota tha — low/medium/ultra format milne par bhi
     *  leg fail ho jata. Ab saare audio itag accept; chunav
     *  qualityRank karta hai, high par purana hi jeet-ta hai. */
    static boolean isDirectAudioItag(int itag) {
        switch (itag) {
            case 139: case 140: case 171:
            case 249: case 250: case 251:
            case 256: case 258: case 774: case 775:
                return true;
            default:
                return false;
        }
    }

    static int formatRank(int itag, String mime) {
        if (itag == 251) return 0;
        if (itag == 140) return 1;
        if (itag == 250) return 2;
        if (itag == 249) return 3;
        if (itag == 139) return 4;
        if (itag == 171) return 5;
        if (mime != null && mime.contains("opus")) return 6;
        if (mime != null && mime.contains("mp4")) return 7;
        return 8;
    }

    static StreamResult parsePlayer(JSONObject res, String clientName) {
        return parsePlayer(res, clientName, "");
    }

    static StreamResult parsePlayer(JSONObject res, String clientName,
                                    String videoId) {
        return parsePlayer(res, clientName, videoId, null);
    }

    /** preferClass null = legacy getStream ranking (dead-format
     *  aware). Non-null (fast path) = FluteStreamResolver already decided
     *  from format health; honour it exactly and do NOT re-apply
     *  the global dead marks the urgent fresh-mint rule ignores. */
    static StreamResult parsePlayer(JSONObject res, String clientName,
                                    String videoId, String preferClass) {
        StreamResult r = new StreamResult();
        r.clientUsed = clientName;
        try {
            JSONObject ps = res.optJSONObject("playabilityStatus");
            if (ps != null) {
                r.playabilityStatus = ps.optString("status", "");
                r.playabilityReason = ps.optString("reason", "");
            }
            // Ad proof: a /player response can carry adPlacements/
            // playerAds — extraction reads ONLY streamingData for
            // the requested videoId, so those can never become the
            // stream. Log their presence + the video identity the
            // response actually describes, so diagnostics can prove
            // stream == requested song (or catch a mismatch).
            try {
                boolean hasAds = res.has("adPlacements") || res.has("playerAds")
                        || res.has("adBreakHeartbeatParams");
                JSONObject vd = res.optJSONObject("videoDetails");
                String vdId = vd != null ? vd.optString("videoId", "") : "";
                String vdTitle = vd != null ? vd.optString("title", "") : "";
                long vdLen = vd != null ? vd.optLong("lengthSeconds", 0) : 0;
                if (vdLen > 0) r.durationSec = vdLen;
                DiagnosticsLog.log("ADGUARD", "player response for \"" + videoId
                        + "\": videoDetails=\"" + vdTitle + "\" (" + vdId + ", "
                        + vdLen + "s), adPlacements "
                        + (hasAds ? "PRESENT but ignored (streamingData only)" : "absent"));
                if (!vdId.isEmpty() && !videoId.isEmpty() && !vdId.equals(videoId)) {
                    DiagnosticsLog.log("ADGUARD", "player identity MISMATCH: asked "
                            + videoId + ", response describes " + vdId);
                    // Night hunt 2026-12-18: the mismatch was logged but
                    // the wrong video's stream was still played under
                    // the requested title. Refuse it; caller tries the
                    // next client.
                    r.error = "player identity mismatch";
                    r.playabilityStatus = "MISMATCH";
                    return r;
                }
            } catch (Throwable ignored) {}
            JSONObject sd = res.optJSONObject("streamingData");
            if (sd == null) { r.error = "no streamingData"; return r; }
            JSONArray fmts = sd.optJSONArray("adaptiveFormats");
            if (fmts == null || fmts.length() == 0) {
                // Progressive-only fallback (itag 18/22, video+audio).
                JSONArray prog = sd.optJSONArray("formats");
                if (prog != null) fmts = prog; else { r.sabrOnly = true; return r; }
            }
            List<JSONObject> audio = new ArrayList<>();
            boolean sawCipher = false, sawSabr = false;
            for (int i = 0; i < fmts.length(); i++) {
                JSONObject f = fmts.optJSONObject(i);
                if (f == null) continue;
                String mime = f.optString("mimeType", "");
                if (!mime.startsWith("audio/")) continue;
                if (f.has("url")) audio.add(f);
                else if (f.has("signatureCipher")) sawCipher = true;
                else sawSabr = true;
            }
            r.cipherOnly = sawCipher && audio.isEmpty();
            r.sabrOnly = sawSabr && audio.isEmpty() && !sawCipher;
            if (audio.isEmpty()) return r;
            Collections.sort(audio, new Comparator<JSONObject>() {
                @Override public int compare(JSONObject a, JSONObject b) {
                    // Dead-format hard avoid before track tier
                    // (Gerua 2026-12-22, same as NewPipeFallback):
                    // a per-video-dead format must not win on
                    // original-track tier over the live alternate.
                    String ca0 = FluteStreamResolver.formatClassOf(
                            a.optInt("itag", 0),
                            a.optString("mimeType", ""), "");
                    String cb0 = FluteStreamResolver.formatClassOf(
                            b.optInt("itag", 0),
                            b.optString("mimeType", ""), "");
                    boolean da0 = FluteStreamResolver
                            .isFormatDeadForVideo(videoId, ca0);
                    boolean db0 = FluteStreamResolver
                            .isFormatDeadForVideo(videoId, cb0);
                    if (da0 != db0) return da0 ? 1 : -1;
                    int ta = audioTrackTier(a);
                    int tb = audioTrackTier(b);
                    if (ta != tb) return Integer.compare(ta, tb);
                    // Re-check (2026-12-16): format health applies
                    // here too — this legacy path used to re-pick
                    // the opus shape that just 2004'd (per-video /
                    // global dead window) and burn the in-place
                    // retry budget on a known-dead format.
                    String ca = FluteStreamResolver.formatClassOf(a.optInt("itag", 0),
                            a.optString("mimeType", ""), "");
                    String cb2 = FluteStreamResolver.formatClassOf(b.optInt("itag", 0),
                            b.optString("mimeType", ""), "");
                    if (preferClass != null) {
                        // Ultra par class prefer nahi: sabse bada
                        // bitrate jis class me ho wahi jeete (dead
                        // class upar wali tier se pehle hi bahar).
                        if (!preferClass.isEmpty()
                                && !FluteAudioQuality.ULTRA.equals(
                                        FluteAudioQuality.get(null))) {
                            int pa = preferClass.equals(ca) ? 0
                                    : ca.isEmpty() ? 2 : 1;
                            int pb = preferClass.equals(cb2) ? 0
                                    : cb2.isEmpty() ? 2 : 1;
                            if (pa != pb) return Integer.compare(pa, pb);
                        }
                        double ra2 = qualityRank(a.optInt("itag", 0),
                                a.optLong("bitrate", 0), a.optString("mimeType", ""));
                        double rb2 = qualityRank(b.optInt("itag", 0),
                                b.optLong("bitrate", 0), b.optString("mimeType", ""));
                        return Double.compare(ra2, rb2);
                    }
                    boolean da = FluteStreamResolver.isFormatDead(videoId, ca);
                    boolean db = FluteStreamResolver.isFormatDead(videoId, cb2);
                    if (da != db) return da ? 1 : -1;
                    // Both dead (extraction audit 2026-12-19): this
                    // fresh mint is the last native try and may sit
                    // in the cache — m4a ages better there
                    // (same rule as FluteStreamResolver background
                    // both-dead), instead of default ranking
                    // re-picking opus.
                    if (da && db) {
                        boolean aM4a = FluteStreamResolver.FORMAT_M4A.equals(ca);
                        boolean bM4a = FluteStreamResolver.FORMAT_M4A.equals(cb2);
                        if (aM4a != bM4a) return aM4a ? -1 : 1;
                    }
                    double ra = qualityRank(a.optInt("itag", 0),
                            a.optLong("bitrate", 0), a.optString("mimeType", ""));
                    double rb = qualityRank(b.optInt("itag", 0),
                            b.optLong("bitrate", 0), b.optString("mimeType", ""));
                    return Double.compare(ra, rb);
                }
            });
            JSONObject best = audio.get(0);
            r.url = best.optString("url", "");
            r.itag = best.optInt("itag", 0);
            r.mimeType = best.optString("mimeType", "");
            r.bitrate = best.optLong("bitrate", 0);
            try {
                JSONObject at = best.optJSONObject("audioTrack");
                if (at != null) r.audioTrackName = at.optString("displayName", "");
            } catch (Throwable ignored) {}
            // Alternate other-format stream, same response (2004
            // instant swap parity with NewPipe extraction). Same
            // audio-track tier rule as FluteStreamResolver: untagged (1)
            // matches anything, a dub never becomes the alternate
            // for an original best.
            String bestClass = FluteStreamResolver.formatClassOf(
                    r.itag, r.mimeType, "");
            for (JSONObject f : audio) {
                String cls = FluteStreamResolver.formatClassOf(
                        f.optInt("itag", 0), f.optString("mimeType", ""), "");
                if (cls.isEmpty() || cls.equals(bestClass)) continue;
                int tierF = audioTrackTier(f);
                int tierBest = audioTrackTier(best);
                if (tierF != 1 && tierBest != 1 && tierF != tierBest) continue;
                r.alternateUrl = f.optString("url", "");
                r.alternateItag = f.optInt("itag", 0);
                r.alternateMimeType = f.optString("mimeType", "");
                r.alternateBitrate = f.optLong("bitrate", 0);
                break;
            }
            if (r.url.isEmpty() && best.has("signatureCipher")) {
                // signatureCipher holds a url= param; the "s" signature
                // needs the player JS to decipher, which we do NOT do in
                // v2 — report it instead of serving a broken URL.
                r.cipherOnly = true;
            }
        } catch (Exception e) {
            r.error = e.getMessage();
        }
        return r;
    }

    /** Parse a signatureCipher value into its url= part (no deciphering). */
    static String cipherUrl(String cipher) {
        try {
            for (String part : cipher.split("&")) {
                int eq = part.indexOf('=');
                if (eq > 0 && "url".equals(URLDecoder.decode(part.substring(0, eq), "UTF-8"))) {
                    return URLDecoder.decode(part.substring(eq + 1), "UTF-8");
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    // ---- Ad guard (2026-12-16, user heard an ad) ----
    // Mirror of web lib/adGuard.ts. Paid-placement renderers
    // (promoted*/adSlot/searchPyv/...) and Sponsored badges never
    // become tracks; radio (auto-pick) additionally drops
    // known-duration items under 50s. Search rows are explicit
    // and visible, so no duration drop there. Every drop logs
    // ADGUARD so Playback Diagnostics proves it.
    private static boolean isAdKey(String key) {
        return key != null && (key.toLowerCase(java.util.Locale.ROOT).contains("promoted")
                || key.startsWith("adSlot") || key.startsWith("searchPyv")
                || key.startsWith("inStreamAd") || key.startsWith("adPlacement")
                || key.equals("playerAds"));
    }

    private static boolean isAdLabel(String v) {
        if (v == null) return false;
        String s = v.trim().toLowerCase(java.util.Locale.ROOT);
        return s.equals("sponsored") || s.equals("promoted") || s.equals("ad")
                || s.equals("advertisement") || s.startsWith("sponsored ");
    }

    /** Paid-placement marker anywhere inside this renderer. */
    private static boolean hasAdMarker(Object node, int depth) {
        if (node == null || depth > 14) return false;
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                if (hasAdMarker(a.opt(i), depth + 1)) return true;
            }
            return false;
        }
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONArray names = o.names();
            if (names == null) return false;
            for (int i = 0; i < names.length(); i++) {
                String k = names.optString(i);
                if (isAdKey(k)) return true;
                if (("label".equals(k) || "accessibilityLabel".equals(k)
                        || "style".equals(k)) && isAdLabel(o.optString(k, ""))) {
                    return true;
                }
                if (hasAdMarker(o.opt(k), depth + 1)) return true;
            }
        }
        return false;
    }

    /** Every videoId inside a paid-placement renderer in res —
     *  the flat row collect loses the parent ad shelf. */
    private static java.util.Set<String> collectAdVideoIds(JSONObject res) {
        java.util.Set<String> out = new java.util.HashSet<>();
        collectAdVideoIds(res, 0, false, out);
        return out;
    }

    private static void collectAdVideoIds(Object node, int depth,
                                          boolean inAd, java.util.Set<String> out) {
        if (node == null || depth > 16) return;
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                collectAdVideoIds(a.opt(i), depth + 1, inAd, out);
            }
            return;
        }
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            if (inAd) {
                String id = o.optString("videoId", "");
                if (!id.isEmpty()) out.add(id);
            }
            JSONArray names = o.names();
            if (names == null) return;
            for (int i = 0; i < names.length(); i++) {
                String k = names.optString(i);
                collectAdVideoIds(o.opt(k), depth + 1, inAd || isAdKey(k), out);
            }
        }
    }

    private static boolean sponsoredTitle(String title, String artist) {
        String t = (title == null ? "" : title) + " " + (artist == null ? "" : artist);
        String low = t.toLowerCase(java.util.Locale.ROOT);
        return low.contains(" sponsored") || low.startsWith("sponsored")
                || low.contains(" promoted") || low.contains("advertisement")
                || low.contains("#ad ") || low.endsWith("#ad");
    }

    private static void logAdDrop(String source, Track t, String reason) {
        DiagnosticsLog.log("ADGUARD", "dropped " + source + " item \""
                + (t.title == null ? "" : t.title) + "\" by "
                + (t.artist == null ? "" : t.artist) + " (" + t.videoId + ", "
                + (t.durationSec > 0 ? t.durationSec + "s" : "dur?") + ") — " + reason);
    }

    static List<Track> parseSearch(JSONObject res) {
        List<Track> out = new ArrayList<>();
        try {
            java.util.Set<String> adIds = collectAdVideoIds(res);
            List<JSONObject> items = new ArrayList<>();
            collect(res, "musicResponsiveListItemRenderer", items);
            for (JSONObject it : items) {
                Track t = trackFromListItem(it);
                if (t == null || t.videoId.isEmpty()) continue;
                if (adIds.contains(t.videoId) || hasAdMarker(it, 0)) {
                    logAdDrop("search", t, "sponsored-renderer");
                    continue;
                }
                if (sponsoredTitle(t.title, t.artist)) {
                    logAdDrop("search", t, "sponsored-title");
                    continue;
                }
                out.add(t);
                if (out.size() >= 20) break;
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** v1.5: parse a plain-YouTube /search response — hits are
     *  videoRenderer items (not musicResponsiveListItemRenderer).
     *  Same Track shape and 20-item cap as parseSearch, so the bridge
     *  and the web side treat both legs identically. Artist is the
     *  channel name (first run of longBylineText/shortBylineText). */
    static List<Track> parseYouTubeSearch(JSONObject res) {
        List<Track> out = new ArrayList<>();
        try {
            java.util.Set<String> adIds = collectAdVideoIds(res);
            List<JSONObject> items = new ArrayList<>();
            collect(res, "videoRenderer", items);
            for (JSONObject it : items) {
                Track t = new Track();
                t.videoId = it.optString("videoId", "");
                t.title = runsText(it.optJSONObject("title"));
                String byline = runsText(it.optJSONObject("longBylineText"));
                if (byline.isEmpty()) byline = runsText(it.optJSONObject("shortBylineText"));
                // Channel name is the first run ("Channel • 1.2M views"
                // style lines aside, byline runs are channel names).
                t.artist = byline;
                String len = "";
                JSONObject lt = it.optJSONObject("lengthText");
                if (lt != null) len = lt.optString("simpleText", "");
                t.durationSec = parseDuration(len);
                t.thumbnail = lastThumb(it.optJSONObject("thumbnail"));
                if (t.videoId.isEmpty()) continue;
                if (adIds.contains(t.videoId) || hasAdMarker(it, 0)) {
                    logAdDrop("yt-search", t, "sponsored-renderer");
                    continue;
                }
                if (sponsoredTitle(t.title, t.artist)) {
                    logAdDrop("yt-search", t, "sponsored-title");
                    continue;
                }
                out.add(t);
                if (out.size() >= 20) break;
            }
        } catch (Exception ignored) {}
        return out;
    }

    static List<Track> parseNext(JSONObject res) {
        List<Track> out = new ArrayList<>();
        try {
            java.util.Set<String> adIds = collectAdVideoIds(res);
            List<JSONObject> items = new ArrayList<>();
            collect(res, "playlistPanelVideoRenderer", items);
            for (JSONObject it : items) {
                Track t = new Track();
                t.videoId = it.optString("videoId", "");
                t.title = runsText(it.optJSONObject("title"));
                t.artist = runsText(it.optJSONObject("shortBylineText"));
                String len = "";
                JSONObject lt = it.optJSONObject("lengthText");
                if (lt != null) len = lt.optString("simpleText", "");
                t.durationSec = parseDuration(len);
                t.thumbnail = lastThumb(it.optJSONObject("thumbnail"));
                if (t.videoId.isEmpty()) continue;
                // Radio = auto-pick (queue refill/mixes): sponsored
                // items and ad-length items never enter. Unknown
                // duration (0) keeps — YT Music omits it for songs.
                if (adIds.contains(t.videoId) || hasAdMarker(it, 0)) {
                    logAdDrop("radio", t, "sponsored-renderer");
                    continue;
                }
                if (sponsoredTitle(t.title, t.artist)) {
                    logAdDrop("radio", t, "sponsored-title");
                    continue;
                }
                if (t.durationSec > 0 && t.durationSec < 50) {
                    logAdDrop("radio", t, "short-" + t.durationSec + "s");
                    continue;
                }
                out.add(t);
                if (out.size() >= 20) break;
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** v2.4: pull the RDAMVM continuation token out of a /next response —
     *  playlistPanelRenderer.continuations[0].nextContinuationData
     *  .continuation, or the same shape under appendContinuationItemsAction
     *  in a continuation response. "" when there is no next batch. */
    static String parseNextContinuation(JSONObject res) {
        try {
            List<JSONObject> cds = new ArrayList<>();
            collect(res, "nextContinuationData", cds);
            for (JSONObject c : cds) {
                String token = c.optString("continuation", "");
                if (!token.isEmpty()) return token;
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static Track trackFromListItem(JSONObject it) {
        Track t = new Track();
        try {
            t.videoId = findVideoId(it);
            String col1Text = "";
            JSONObject col1TextObj = null;
            JSONArray cols = it.optJSONArray("flexColumns");
            if (cols != null && cols.length() > 0) {
                t.title = runsText(deep(cols.optJSONObject(0), "musicResponsiveListItemFlexColumnRenderer", "text"));
                if (cols.length() > 1) {
                    // v1.6: column 2 is "Artist • Album • 3:24" — the
                    // artist is ONLY the first run. The old code joined
                    // every run, so the web stored (and searched for)
                    // an artist literally named "PLAZA • SHADOW • 4:29".
                    col1TextObj = deep(cols.optJSONObject(1), "musicResponsiveListItemFlexColumnRenderer", "text");
                    col1Text = runsText(col1TextObj);
                    t.artist = firstRunText(col1TextObj);
                    t.artistBrowseId = firstRunBrowseId(col1TextObj);
                    // Album is the segment after the artist, when it is
                    // not a duration ("PLAZA • SHADOW • 4:29" -> SHADOW).
                    String[] segs = col1Text.split(" • ");
                    if (segs.length > 1 && !segs[1].matches("\\d+:\\d+(:\\d+)?")
                            && !segs[1].trim().matches("\\d{4}")) {
                        t.album = segs[1].trim();
                    }
                }
            }
            JSONObject thumb = deep(it, "thumbnail", "musicThumbnailRenderer", "thumbnail");
            t.thumbnail = lastThumb(thumb);
            String len = "";
            JSONObject fixed = it.optJSONObject("fixedColumns");
            if (fixed != null) {
                // duration lives in a fixed column's text runs.
                List<JSONObject> texts = new ArrayList<>();
                collect(fixed, "text", texts);
                for (JSONObject tx : texts) {
                    String s = runsText(tx);
                    if (s.matches("\\d+:\\d+")) { len = s; break; }
                }
            }
            // v1.5 (web parity): YT Music usually puts the length at
            // the end of the "Artist • Album • 3:24" line instead of a
            // fixed column — without this most rows parse to 0:00.
            if (len.isEmpty() && !col1Text.isEmpty()) {
                String[] parts = col1Text.split(" • ");
                String last = parts[parts.length - 1].trim();
                if (last.matches("\\d+:\\d+(:\\d+)?")) len = last;
            }
            t.durationSec = parseDuration(len);
        } catch (Exception ignored) {}
        return t;
    }

    /** First run of a runs/simpleText object ("Artist" from
     *  "Artist • Album • 3:24"). Mirrors the web firstRunText. */
    private static String firstRunText(JSONObject textObj) {
        if (textObj == null) return "";
        JSONArray runs = textObj.optJSONArray("runs");
        if (runs != null && runs.length() > 0) {
            JSONObject run0 = runs.optJSONObject(0);
            return run0 == null ? "" : run0.optString("text", "").trim();
        }
        return textObj.optString("simpleText", "").trim();
    }

    /** browseId of the first run's navigationEndpoint, e.g. the artist
     *  channel id ("UC...") — "" when the run has no endpoint. */
    private static String firstRunBrowseId(JSONObject textObj) {
        if (textObj == null) return "";
        JSONArray runs = textObj.optJSONArray("runs");
        if (runs != null && runs.length() > 0 && runs.optJSONObject(0) != null) {
            JSONObject nav = runs.optJSONObject(0).optJSONObject("navigationEndpoint");
            if (nav != null) {
                JSONObject be = nav.optJSONObject("browseEndpoint");
                if (be != null) return be.optString("browseId", "");
            }
        }
        return "";
    }

    // --- small JSON helpers ---

    private static void collect(Object node, String key, List<JSONObject> out) {
        collect(node, key, out, 0);
    }

    private static void collect(Object node, String key, List<JSONObject> out, int depth) {
        // Night hunt 2026-12-18: unbounded recursion — a deeply
        // nested payload StackOverflowed (an Error, escaping every
        // catch(Exception)) and the callback never fired. Real
        // payloads nest far shallower than this.
        if (depth > 48) return;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            if (o.has(key) && o.opt(key) instanceof JSONObject) out.add(o.optJSONObject(key));
            JSONArray names = o.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    collect(o.opt(names.optString(i)), key, out, depth + 1);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) collect(a.opt(i), key, out, depth + 1);
        }
    }

    private static JSONObject deep(JSONObject o, String... path) {
        JSONObject cur = o;
        for (String p : path) {
            if (cur == null) return null;
            cur = cur.optJSONObject(p);
        }
        return cur;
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

    private static String findVideoId(JSONObject o) {
        List<JSONObject> eps = new ArrayList<>();
        collect(o, "watchEndpoint", eps);
        for (JSONObject ep : eps) {
            String id = ep.optString("videoId", "");
            if (!id.isEmpty()) return id;
        }
        // navigationEndpoint.watchEndpoint is the same shape; collect()
        // above already walks into it.
        return o.optString("videoId", "");
    }

    private static String lastThumb(JSONObject thumbObj) {
        if (thumbObj == null) return "";
        JSONArray thumbs = thumbObj.optJSONArray("thumbnails");
        if (thumbs == null || thumbs.length() == 0) return "";
        // v1.9.30: pick by WIDTH, not position. YT arrays are ascending
        // today, so "last" and "largest" agree now — but the order is a
        // server detail, and a 60px thumb in last place used to be a
        // blurry cover. Name kept: callers read it as "the best thumb".
        String best = "";
        int bestW = -1;
        for (int i = 0; i < thumbs.length(); i++) {
            JSONObject t = thumbs.optJSONObject(i);
            if (t == null) continue;
            String url = t.optString("url", "");
            if (url.isEmpty()) continue;
            int w = t.optInt("width", 0);
            int h = t.optInt("height", 0);
            // Prefer square art over a wider 16:9 frame.
            int score = (h > 0 && w == h) ? w + 100000 : w;
            if (score >= bestW) { bestW = score; best = url; }
        }
        if ((best.contains("lh3.googleusercontent.com") || best.contains("yt3.googleusercontent.com"))
                && best.contains("=w")) {
            best = best.replaceAll("=w\\d+-h\\d+[^/]*", "=w544-h544-l90-rj");
        }
        return best;
    }

    static long parseDuration(String s) {
        if (s == null || s.isEmpty()) return 0;
        String[] p = s.trim().split(":");
        try {
            if (p.length == 2) return Long.parseLong(p[0]) * 60 + Long.parseLong(p[1]);
            if (p.length == 3) return Long.parseLong(p[0]) * 3600 + Long.parseLong(p[1]) * 60 + Long.parseLong(p[2]);
            return Long.parseLong(p[0]);
        } catch (Exception ignored) { return 0; }
    }

    /** Exposed for tests: parse a raw player JSON string. */
    public static StreamResult parsePlayerJson(String json, String client) {
        try { return parsePlayer(new JSONObject(json), client); }
        catch (Exception e) {
            StreamResult r = new StreamResult();
            r.clientUsed = client; r.error = e.getMessage(); return r;
        }
    }

    public static List<Track> parseSearchJson(String json) {
        try { return parseSearch(new JSONObject(json)); }
        catch (Exception e) { return new ArrayList<>(); }
    }

    /** Exposed for tests: parse the Artists shelf of a raw /search JSON string. */
    public static List<Artist> parseArtistsJson(String json) {
        try { return parseArtists(new JSONObject(json)); }
        catch (Exception e) { return new ArrayList<>(); }
    }

    /** Exposed for tests: parse a raw plain-YouTube search JSON string. */
    public static List<Track> parseYouTubeSearchJson(String json) {
        try { return parseYouTubeSearch(new JSONObject(json)); }
        catch (Exception e) { return new ArrayList<>(); }
    }

    public static List<Track> parseNextJson(String json) {
        try { return parseNext(new JSONObject(json)); }
        catch (Exception e) { return new ArrayList<>(); }
    }

    /** Exposed for tests: pull the RDAMVM continuation token from a raw
     *  /next JSON string. */
    public static String parseNextContinuationJson(String json) {
        try { return parseNextContinuation(new JSONObject(json)); }
        catch (Exception e) { return ""; }
    }
}
