package com.flute.music;

import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.webkit.JavascriptInterface;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The "FluteNative" object the web app sees as window.FluteNative.
 * The web side (web/flute-native-bridge.js) only calls these when the
 * object exists — in a normal browser it does not, and the site plays
 * through <audio> exactly as before.
 *
 * NOTE: @JavascriptInterface methods are called on a background thread,
 * never the main thread, so every method posts its work to the activity.
 * Keep the signatures to types the JS bridge supports (String / long).
 */
public class FluteBridge {

    private final WeakReference<MainActivity> activityRef;
    /** v2: direct InnerTube client (RiMusic style). One instance per bridge. */
    private final InnerTubeClient innerTube = new InnerTubeClient();

    FluteBridge(MainActivity activity) {
        this.activityRef = new WeakReference<>(activity);
    }

    // ------------------------------------------------------------------
    // v2 — InnerTube (direct YouTube Music, no Piped / Invidious).
    // All three methods are async: they return at once and call back
    // into the page (window.__fluteInnerTube*Result / Served / Failed)
    // with a JSON string. The web side wraps them in Promises with a
    // timeout (see web/flute-native-bridge.js). If InnerTube fails, the
    // web player falls back to its v1.2 Piped/Invidious candidate list
    // and logs which backend served the song in Diagnostics.
    // ------------------------------------------------------------------

    private static String jsString(String s) {
        if (s == null) return "''";
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ") + "'";
    }

    private void callJs(String script) {
        try {
            MainActivity a = activityRef.get();
            if (a != null) a.callJs(script);
        } catch (Exception ignored) {
            // Crash audit (2026-12-04): a bridge callback must never kill
            // the process — the native search result comes back right as
            // a song is about to play.
        }
    }

    /**
     * v1.7.2: live playback diagnostics. Returns the native event log
     * (audio focus, notification posts, NewPipe extraction results,
     * ExoPlayer errors) as a JSON array of {t, tag, msg}. The web
     * Playback Diagnostics panel polls this and merges it with the web
     * log. Called from JS on a background thread — the ring buffer is
     * synchronized, so this is safe there.
     */
    @JavascriptInterface
    public String getNativeDiagnostics() {
        try {
            return DiagnosticsLog.toJson();
        } catch (Exception ignored) {
            return "[]";
        }
    }

    /**
     * Crash catcher read-back (2026-12-04): the last uncaught-exception
     * trace saved by MainActivity's handler, or "" when the app has
     * never crashed (or the report was cleared). The web Diagnostics
     * section in Library pulls this and shows it so the user can
     * screenshot the real stack trace. Called from JS on a background
     * thread — SharedPreferences reads are safe there.
     */
    @JavascriptInterface
    public String getLastCrash() {
        try {
            MainActivity a = activityRef.get();
            if (a == null) return "";
            return a.getSharedPreferences(MainActivity.CRASH_PREFS,
                    android.content.Context.MODE_PRIVATE)
                    .getString(MainActivity.CRASH_KEY, "");
        } catch (Exception ignored) {
            return "";
        }
    }

    /** Clear the saved crash report (Diagnostics "Clear" button). */
    @JavascriptInterface
    public void clearLastCrash() {
        try {
            MainActivity a = activityRef.get();
            if (a == null) return;
            a.getSharedPreferences(MainActivity.CRASH_PREFS,
                    android.content.Context.MODE_PRIVATE)
                    .edit().remove(MainActivity.CRASH_KEY).apply();
        } catch (Exception ignored) {
        }
    }

    /** Search YouTube Music directly. Callback: __fluteInnerTubeSearchResult(id, json). */
    @JavascriptInterface
    public void innerTubeSearch(final String query, final String requestId) {
        innerTube.search(query, (tracks, clientUsed, error) -> {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("clientUsed", clientUsed);
                out.put("error", error == null ? "" : error);
                JSONArray arr = new JSONArray();
                for (InnerTubeClient.Track t : tracks) arr.put(t.toJson());
                out.put("tracks", arr);
                callJs("window.__fluteInnerTubeSearchResult && window.__fluteInnerTubeSearchResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /** v1.5: regular-YouTube search (no songs filter). Callback:
     *  __fluteInnerTubeSearchVideosResult(json) with the SAME shape as
     *  innerTubeSearch ({requestId, clientUsed, error, tracks}) — the
     *  web side's videos leg and embed-fallback use this first on the
     *  phone, where web InnerTube / Invidious fail on mobile data.
     *  innerTubeSearch is untouched (still songs-filtered). */
    @JavascriptInterface
    public void innerTubeSearchVideos(final String query, final String requestId) {
        innerTube.searchVideos(query, (tracks, clientUsed, error) -> {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("clientUsed", clientUsed);
                out.put("error", error == null ? "" : error);
                JSONArray arr = new JSONArray();
                for (InnerTubeClient.Track t : tracks) arr.put(t.toJson());
                out.put("tracks", arr);
                callJs("window.__fluteInnerTubeSearchVideosResult && window.__fluteInnerTubeSearchVideosResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /**
     * Resolve a videoId via InnerTube /player and play it natively.
     * On success the web UI is told which backend served it
     * (__fluteInnerTubeServed); on failure __fluteInnerTubeFailed fires
     * and the web player walks its Piped/Invidious candidates instead.
     */
    @JavascriptInterface
    public void innerTubePlay(final String videoId, final String title, final String artist,
                              final String artworkUrl, final long durationMs, final String requestId) {
        innerTube.getStream(videoId, result -> {
            MainActivity a = activityRef.get();
            if (a == null) return;
            if (result.url != null && !result.url.isEmpty()) {
                try {
                    JSONObject served = new JSONObject();
                    served.put("requestId", requestId);
                    served.put("backend", "InnerTube/" + result.clientUsed);
                    served.put("itag", result.itag);
                    served.put("mimeType", result.mimeType);
                    served.put("bitrate", result.bitrate);
                    served.put("playabilityStatus", result.playabilityStatus);
                    callJs("window.__fluteInnerTubeServed && window.__fluteInnerTubeServed("
                            + jsString(served.toString()) + ")");
                } catch (Exception ignored) {}
                a.playNative(result.url, title, artist, artworkUrl, durationMs, videoId,
                        result.userAgent);
            } else {
                String reason = "InnerTube: no stream (" + result.playabilityStatus
                        + (result.sabrOnly ? " SABR-only" : "")
                        + (result.cipherOnly ? " cipher-only" : "")
                        + (result.error != null && !result.error.isEmpty() ? " " + result.error : "") + ")";
                callJs("window.__fluteInnerTubeFailed && window.__fluteInnerTubeFailed("
                        + jsString(requestId) + "," + jsString(reason) + ")");
            }
        });
    }

    /** Resolve one stream URL and hand it to JS (for prefetch / download). */
    @JavascriptInterface
    public void innerTubeStreamUrl(final String videoId, final String requestId) {
        innerTube.getStream(videoId, result -> {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("videoId", videoId);
                out.put("url", result.url == null ? "" : result.url);
                out.put("itag", result.itag);
                out.put("mimeType", result.mimeType);
                out.put("bitrate", result.bitrate);
                out.put("clientUsed", result.clientUsed);
                out.put("playabilityStatus", result.playabilityStatus);
                out.put("sabrOnly", result.sabrOnly);
                out.put("cipherOnly", result.cipherOnly);
                out.put("error", result.error == null ? "" : result.error);
                callJs("window.__fluteInnerTubeStreamResult && window.__fluteInnerTubeStreamResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /** Pre-resolve the next track natively so ExoPlayer can auto-advance. */
    @JavascriptInterface
    public void innerTubeSetNext(final String videoId, final String title, final String artist,
                                 final String artworkUrl, final long durationMs) {
        innerTube.getStream(videoId, result -> {
            MainActivity a = activityRef.get();
            if (a != null && result.url != null && !result.url.isEmpty()) {
                a.setNativeNext(result.url, title, artist, artworkUrl, durationMs, videoId,
                        result.userAgent);
            } else {
                // v1.8.3: this was silent — a failed pre-resolve just
                // meant "native ends the track and the web radio takes
                // over", with nothing in Diagnostics to tell a failed
                // extraction apart from a track that was never queued.
                String why = (result.error != null && !result.error.isEmpty())
                        ? result.error : result.playabilityStatus;
                DiagnosticsLog.log("ENGINE", "SET_NEXT extract FAILED for \"" + videoId + "\" (" + why + ")");
            }
            // On failure: no next URL — native just ends the track and
            // the web radio path takes over, as in v1.2.
        });
    }

    /** v1.6: YouTube Music artist search — real profile avatars +
     *  browseIds for the Artists tab. Callback:
     *  __fluteInnerTubeSearchArtistsResult(json {requestId, clientUsed,
     *  error, artists: [{browseId, name, thumbnail}]}). */
    @JavascriptInterface
    public void innerTubeSearchArtists(final String query, final String requestId) {
        innerTube.searchArtists(query, (artists, clientUsed, error) -> {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("clientUsed", clientUsed);
                out.put("error", error == null ? "" : error);
                JSONArray arr = new JSONArray();
                for (InnerTubeClient.Artist a : artists) arr.put(a.toJson());
                out.put("artists", arr);
                callJs("window.__fluteInnerTubeSearchArtistsResult && window.__fluteInnerTubeSearchArtistsResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /** v1.8.0: generic InnerTube /browse — the web side needs the raw
     *  browse JSON (YT Music charts FEmusic_charts → "Trending 20"
     *  playlist) and parses it itself with the same collectKey /
     *  parseSearchList helpers as the web leg, so no parsing is
     *  duplicated natively. Callback:
     *  __fluteInnerTubeBrowseResult(json {requestId, clientUsed,
     *  error, json: <raw browse response>}). params is the browse
     *  params string ("" when the page needs none — the charts page
     *  takes none). Ladder is WEB_REMIX first, ANDROID_MUSIC fallback,
     *  same as search(). */
    @JavascriptInterface
    public void innerTubeBrowse(final String browseId, final String params, final String requestId) {
        innerTube.browse(browseId, params, (json, clientUsed, error) -> {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("clientUsed", clientUsed);
                out.put("error", error == null ? "" : error);
                if (json != null) out.put("json", json);
                callJs("window.__fluteInnerTubeBrowseResult && window.__fluteInnerTubeBrowseResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /** Similar / radio tracks via InnerTube /next (RDAMVM). Callback:
     *  __fluteInnerTubeSimilarResult. v2.4: the JSON also carries the
     *  RDAMVM continuation token so the web side can top the queue up. */
    @JavascriptInterface
    public void innerTubeSimilar(final String videoId, final String requestId) {
        innerTube.getRadio(videoId, result -> {
            try {
                JSONObject out = result.toJson();
                out.put("requestId", requestId);
                callJs("window.__fluteInnerTubeSimilarResult && window.__fluteInnerTubeSimilarResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /** v2.4: spend a saved RDAMVM continuation token for the next radio
     *  batch. Callback: __fluteInnerTubeRadioNextResult(json). */
    @JavascriptInterface
    public void innerTubeRadioNext(final String continuation, final String requestId) {
        innerTube.getRadioContinuation(continuation, result -> {
            try {
                JSONObject out = result.toJson();
                out.put("requestId", requestId);
                callJs("window.__fluteInnerTubeRadioNextResult && window.__fluteInnerTubeRadioNextResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /** Which backend served the last song — used by Diagnostics. No-op if unused. */
    @JavascriptInterface
    public void innerTubeRefreshVisitorData() {
        innerTube.refreshVisitorData();
    }

    /** v2.2: native connection probe for Diagnostics. Callback:
     *  __fluteInnerTubeProbeResult(json {requestId, reachable, ms, detail}).
     *  Asks the native InnerTube client directly — if this works while the
     *  web fetch is blocked, the phone's WebView/network is the problem,
     *  not YouTube. */
    @JavascriptInterface
    public void innerTubeProbe(final String requestId) {
        innerTube.probe(result -> {
            try {
                result.put("requestId", requestId);
                callJs("window.__fluteInnerTubeProbeResult && window.__fluteInnerTubeProbeResult("
                        + jsString(result.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    // ------------------------------------------------------------------
    // v1.6 — NewPipeExtractor native playback (ad-free, no 1-sec stop).
    // The web side calls playNativeTrack(videoId, ...) instead of
    // resolving a video through the YT iframe: NewPipe extracts the raw
    // audio-only URL on a background thread and the result comes back
    // through window.__fluteNativePlayResult(json {requestId, ok,
    // backend, bitrate, mimeType, error}). On ok:false the web falls
    // back to its YT.Player path for the same track. setNativeNextTrack
    // pre-resolves the next track so ExoPlayer can auto-advance.
    // ------------------------------------------------------------------

    /** v1.6: the newest playNativeTrack request wins. A user tapping
     *  track B while track A's extraction is still running must not
     *  have A start playing over B — the stale callback reports its
     *  result (JS ignores it by requestId) but never starts playback. */
    private volatile String currentNativeRequestId = null;

    /** v1.8.7: generation guards for the neighbour slots + the
     *  stream-URL cache (see StreamUrlCache). NewPipe extraction is
     *  a ~1s network call with no cancellation (NewPipeAudio uses a
     *  cached thread pool), so rapid Next/Prev taps launch several
     *  extractions in parallel and the SLOWEST one used to win: a
     *  stale SET_NEXT/SET_PREV result landed after the pointer had
     *  moved and overwrote the neighbour slot with the wrong track
     *  (2026-12-06 log: "advance PREV miss: expected eqQRPRcoIYo
     *  but slot holds 9jdLnFYQh4s"). Each neighbour write captures
     *  its generation; the callback applies only when it is still
     *  the latest. playNativeTrack already had a requestId guard —
     *  it just ran AFTER the JS callback; now it runs BEFORE it, so
     *  a stale result never reaches the web at all. */
    private final AtomicLong nextGen = new AtomicLong(0);
    private final AtomicLong prevGen = new AtomicLong(0);
    private final AtomicLong next2Gen = new AtomicLong(0);

    /** v1.8.7: resolve a stream URL through the cache first. On a
     *  hit the callback fires on the main thread with the cached
     *  result (no network, no extraction); on a miss it extracts
     *  and stores the result for the next 15 minutes. The callback
     *  always runs on the main thread, exactly like
     *  NewPipeAudio.extractAudio's own contract. */
    private void resolveAudio(final String videoId, final NewPipeAudio.AudioCallback cb) {
        StreamUrlCache.Entry cached = StreamUrlCache.get(videoId);
        if (cached != null) {
            DiagnosticsLog.log("ENGINE", "stream URL cache hit for \"" + videoId + "\"");
            final NewPipeAudio.AudioResult hit = new NewPipeAudio.AudioResult();
            hit.url = cached.url;
            hit.bitrate = cached.bitrate;
            hit.mimeType = cached.mimeType;
            hit.formatName = cached.formatName;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> cb.onResult(hit));
            return;
        }
        NewPipeAudio.extractAudio(videoId, result -> {
            if (result.url != null && !result.url.isEmpty()) {
                StreamUrlCache.put(videoId, result.url, result.bitrate,
                        result.mimeType, result.formatName);
            }
            cb.onResult(result);
        });
    }

    @JavascriptInterface
    public void playNativeTrack(final String videoId, final String title, final String artist,
                                final String artworkUrl, final long durationMs,
                                final String requestId) {
        currentNativeRequestId = requestId;
        DiagnosticsLog.log("ENGINE", "native requested: \"" + title + "\" (" + videoId + ")");
        resolveAudio(videoId, result -> {
            try {
                // v1.8.7: stale check FIRST — the old code fired
                // __fluteNativePlayResult and only then checked the
                // guard, so a stale extraction still reached the web
                // (the web ignored it by requestId, but the log made
                // every rapid tap look like a double-load).
                if (!requestId.equals(currentNativeRequestId)) {
                    DiagnosticsLog.log("ENGINE", "stale extraction discarded for \"" + title + "\" (" + videoId + ")");
                    return;
                }
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                if (result.url != null && !result.url.isEmpty()) {
                    out.put("ok", true);
                    out.put("backend", "NewPipe");
                    out.put("bitrate", result.bitrate);
                    out.put("mimeType", result.mimeType == null ? "" : result.mimeType);
                    out.put("format", result.formatName == null ? "" : result.formatName);
                    // v1.8.9: which audio track was picked (original vs
                    // dubbed) — the web logs it so the user can see
                    // from Diagnostics that the original voice won.
                    out.put("audioTrack", result.audioTrackName == null ? "" : result.audioTrackName);
                    out.put("audioTrackType", result.audioTrackType == null ? "" : result.audioTrackType);
                    DiagnosticsLog.log("ENGINE", "NewPipe OK: " + (result.formatName == null ? "" : result.formatName)
                            + " bitrate=" + result.bitrate
                            + " track=" + (result.audioTrackName == null ? "" : result.audioTrackName)
                            + " (" + (result.audioTrackType == null ? "" : result.audioTrackType) + ")"
                            + " — handing to ExoPlayer");
                    callJs("window.__fluteNativePlayResult && window.__fluteNativePlayResult("
                            + jsString(out.toString()) + ")");
                    MainActivity a = activityRef.get();
                    if (a != null) {
                        a.playNative(result.url, title, artist, artworkUrl,
                                durationMs, videoId);
                    }
                } else {
                    out.put("ok", false);
                    out.put("error", result.error == null ? "extraction failed" : result.error);
                    DiagnosticsLog.log("ENGINE", "NewPipe FAILED: " + (result.error == null ? "extraction failed" : result.error) + " — falling back to YT.Player");
                    callJs("window.__fluteNativePlayResult && window.__fluteNativePlayResult("
                            + jsString(out.toString()) + ")");
                }
            } catch (Exception ignored) {}
        });
    }

    /** Pre-resolve the next track's audio URL so ExoPlayer auto-advances.
     *  Silent on failure — the web side advances itself on
     *  __fluteNativeEnded when no next track was queued.
     *  v1.8.7: generation-guarded + cached — a stale extraction (the
     *  pointer moved on while it was running) is discarded instead
     *  of overwriting the next slot with the wrong track, and a
     *  recently-resolved URL skips the ~1s extraction entirely. */
    @JavascriptInterface
    public void setNativeNextTrack(final String videoId, final String title, final String artist,
                                   final String artworkUrl, final long durationMs) {
        final long gen = nextGen.incrementAndGet();
        resolveAudio(videoId, result -> {
            if (gen != nextGen.get()) {
                DiagnosticsLog.log("ENGINE", "stale SET_NEXT discarded for \"" + videoId + "\"");
                return;
            }
            MainActivity a = activityRef.get();
            if (a != null && result.url != null && !result.url.isEmpty()) {
                a.setNativeNext(result.url, title, artist, artworkUrl,
                        durationMs, videoId);
            }
        });
    }

    /** v1.8.5: mirror of setNativeNextTrack for the PREVIOUS track —
     *  the [prev, current, next] window that makes Prev instant
     *  instead of a ~1s re-extract. v1.8.7: same generation guard +
     *  cache as setNativeNextTrack. */
    @JavascriptInterface
    public void setNativePrevTrack(final String videoId, final String title, final String artist,
                                   final String artworkUrl, final long durationMs) {
        final long gen = prevGen.incrementAndGet();
        resolveAudio(videoId, result -> {
            if (gen != prevGen.get()) {
                DiagnosticsLog.log("ENGINE", "stale SET_PREV discarded for \"" + videoId + "\"");
                return;
            }
            MainActivity a = activityRef.get();
            if (a != null && result.url != null && !result.url.isEmpty()) {
                a.setNativePrev(result.url, title, artist, artworkUrl,
                        durationMs, videoId);
            }
        });
    }

    /** v1.8.7: mirror of setNativeNextTrack for the SECOND-next
     *  track — the [prev, current, next, next2] window. A rapid
     *  second Next tap seeks to an already-queued item instead of
     *  falling back to a full re-extract + ACTION_PLAY teardown. */
    @JavascriptInterface
    public void setNativeNext2Track(final String videoId, final String title, final String artist,
                                    final String artworkUrl, final long durationMs) {
        final long gen = next2Gen.incrementAndGet();
        resolveAudio(videoId, result -> {
            if (gen != next2Gen.get()) {
                DiagnosticsLog.log("ENGINE", "stale SET_NEXT2 discarded for \"" + videoId + "\"");
                return;
            }
            MainActivity a = activityRef.get();
            if (a != null && result.url != null && !result.url.isEmpty()) {
                a.setNativeNext2(result.url, title, artist, artworkUrl,
                        durationMs, videoId);
            }
        });
    }

    /** v1.8.5: drop the queued next / previous item (the track there
     *  was removed or reordered away on the web side). */
    @JavascriptInterface
    public void clearNativeNextTrack() {
        MainActivity a = activityRef.get();
        if (a != null) a.clearNativeNext();
    }

    @JavascriptInterface
    public void clearNativePrevTrack() {
        MainActivity a = activityRef.get();
        if (a != null) a.clearNativePrev();
    }

    /** v1.8.7: drop the queued second-next item. */
    @JavascriptInterface
    public void clearNativeNext2Track() {
        MainActivity a = activityRef.get();
        if (a != null) a.clearNativeNext2();
    }

    /**
     * v1.9.12: what the native player is doing RIGHT NOW. The web's
     * boot re-sync calls this once on load: the service may have
     * outlived the WebView reload (it owns the notification and the
     * audio), so instead of guessing, the web adopts the service's
     * live track + position. Answers through
     * window.__fluteNativeStateResult(json {requestId, playing,
     * videoId, title, artist, artworkUrl, durationMs, positionMs}).
     * playing:false (with empty fields) when there is no player or no
     * current item — the web then falls back to the persisted-queue
     * resume decision. Must read the player on the main thread.
     */
    @JavascriptInterface
    public void getNativeState(final String requestId) {
        MainActivity a = activityRef.get();
        if (a == null) {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("playing", false);
                out.put("videoId", "");
                out.put("title", "");
                out.put("artist", "");
                out.put("artworkUrl", "");
                out.put("durationMs", 0);
                out.put("positionMs", 0);
                callJs("window.__fluteNativeStateResult && window.__fluteNativeStateResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
            return;
        }
        a.runOnUiThread(() -> {
            try {
                JSONObject state = FlutePlaybackService.getCurrentStateJson();
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                if (state != null) {
                    out.put("playing", state.optBoolean("playing", false));
                    out.put("videoId", state.optString("videoId", ""));
                    out.put("title", state.optString("title", ""));
                    out.put("artist", state.optString("artist", ""));
                    out.put("artworkUrl", state.optString("artworkUrl", ""));
                    out.put("durationMs", state.optLong("durationMs", 0));
                    out.put("positionMs", state.optLong("positionMs", 0));
                } else {
                    out.put("playing", false);
                    out.put("videoId", "");
                    out.put("title", "");
                    out.put("artist", "");
                    out.put("artworkUrl", "");
                    out.put("durationMs", 0);
                    out.put("positionMs", 0);
                }
                callJs("window.__fluteNativeStateResult && window.__fluteNativeStateResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /**
     * v1.8.2: gapless manual Next. Asks the service (on the main thread
     * — ExoPlayer verifies the application thread) whether the requested
     * videoId is already the queued next item; if so it seeks to it and
     * the transition is seamless because ExoPlayer pre-buffered it. The
     * answer comes back async through
     * window.__fluteNativeAdvanceResult(json {requestId, ok}) — the web
     * side wraps it in a Promise with a 3s timeout and falls back to the
     * normal resolve-and-play path when ok is false.
     */
    @JavascriptInterface
    public void advanceNativeNext(final String videoId, final String requestId) {
        MainActivity a = activityRef.get();
        if (a == null) {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("ok", false);
                callJs("window.__fluteNativeAdvanceResult && window.__fluteNativeAdvanceResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
            return;
        }
        a.runOnUiThread(() -> {
            boolean ok = false;
            try {
                ok = FlutePlaybackService.advanceToNextIfQueued(videoId);
            } catch (Throwable ignored) {
                ok = false;
            }
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("ok", ok);
                callJs("window.__fluteNativeAdvanceResult && window.__fluteNativeAdvanceResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /**
     * v1.8.5: instant manual Prev — mirror of advanceNativeNext.
     * Asks the service (main thread) whether the requested videoId
     * is already the queued PREVIOUS item; if so it seeks to it and
     * the transition is seamless because ExoPlayer pre-buffered it.
     * Answers through the SAME __fluteNativeAdvanceResult callback
     * (the web side shares the pending map — the requestId prefix
     * 'advp' keeps the two directions apart).
     */
    @JavascriptInterface
    public void advanceNativePrev(final String videoId, final String requestId) {
        MainActivity a = activityRef.get();
        if (a == null) {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("ok", false);
                callJs("window.__fluteNativeAdvanceResult && window.__fluteNativeAdvanceResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
            return;
        }
        a.runOnUiThread(() -> {
            boolean ok = false;
            try {
                ok = FlutePlaybackService.advanceToPreviousIfQueued(videoId);
            } catch (Throwable ignored) {
                ok = false;
            }
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("ok", ok);
                callJs("window.__fluteNativeAdvanceResult && window.__fluteNativeAdvanceResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    // ------------------------------------------------------------------
    // v1.7 — "Import from Spotify". No API key, no Premium.
    //   openSpotifyBrowser() opens SpotifyBrowserActivity (its own
    //     WebView with persistent cookies); the scrape result comes
    //     back through MainActivity.deliverSpotifyTracks, NOT through
    //     this bridge, because the browser Activity outlives the call.
    //   fetchSpotifyPlaylist(id, requestId) fetches the public embed
    //     page natively (no CORS on the native side) and reports
    //     __fluteSpotifyPlaylistResult(json {requestId, ok, name,
    //     tracks:[{title,artist,album,duration,artworkUrl}], error}).
    //     "liked" has no public embed page and is rejected here — it
    //     can only come in through the in-app browser scrape or a CSV.
    // ------------------------------------------------------------------

    /** Open Spotify in its own in-app browser (Browse & Grab). */
    @JavascriptInterface
    public void openSpotifyBrowser() {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::openSpotifyBrowser);
    }

    /** Resolve one public playlist via the native embed fetch. */
    @JavascriptInterface
    public void fetchSpotifyPlaylist(final String playlistIdOrUrl, final String requestId) {
        new Thread(() -> {
            try {
                String id = SpotifyImport.extractPlaylistId(playlistIdOrUrl);
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                if (id == null) {
                    out.put("ok", false);
                    out.put("error", "That does not look like a Spotify playlist link.");
                } else if ("liked".equals(id)) {
                    out.put("ok", false);
                    out.put("error", "Liked Songs has no public page — open it in \"Browse My Spotify\" or import a CSV export instead.");
                } else {
                    JSONObject data = SpotifyImport.fetchEmbedPlaylist(id);
                    if (data == null) {
                        out.put("ok", false);
                        out.put("error", "Spotify did not share this playlist (it may be private).");
                        DiagnosticsLog.log("SPOTIFY", "link import failed for " + id + " — embed page empty (private playlist?)");
                    } else {
                        out.put("ok", true);
                        out.put("name", data.optString("name", "Spotify Playlist"));
                        out.put("tracks", data.optJSONArray("tracks"));
                        DiagnosticsLog.log("SPOTIFY", "link import OK: \"" + data.optString("name", "") + "\"");
                    }
                }
                callJs("window.__fluteSpotifyPlaylistResult && window.__fluteSpotifyPlaylistResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        }).start();
    }

    /** Volume for native (ExoPlayer) playback, 0..1. No-op in YT mode. */
    @JavascriptInterface
    public void setVolumeNative(final float volume) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.setNativeVolume(volume));
    }

    /** v1.8.9: repeat mode for native playback ('one' / 'off' / 'all'
     *  — only 'one' changes the native player; 'all' is a web queue
     *  rule, the service never sees it as a repeat mode). Mirrors
     *  setVolumeNative: the bridge runs off the main thread, the
     *  service applies it there. No-op when the activity is gone. */
    @JavascriptInterface
    public void setRepeatMode(final String mode) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> FlutePlaybackService.setRepeatMode(mode));
    }

    // ------------------------------------------------------------------
    // v1.9.17 — in-app updates. The site already updates itself (the
    // app loads it), but the APK needs a download + install.
    // version.json on the site is the source of truth; the web side
    // only calls downloadAndInstallApk after verifying the file is
    // reachable (HEAD 200 / ranged GET). DownloadManager does the
    // download (system-managed, survives the app being backgrounded);
    // the system installer does the install, which refuses a
    // mismatched signature by itself — no own signature check needed.
    // HTTPS only. The web side never blocks boot on this: every call
    // here is async and every failure reports back through
    // __fluteApkUpdateResult instead of throwing.
    // ------------------------------------------------------------------

    private static final String UPDATE_PREFS = "flute_update";
    private static final String KEY_DOWNLOADED_VERSION = "downloaded_version_code";
    private static final String APK_FILE_NAME = "flute-latest.apk";
    private static final String FILE_PROVIDER_AUTHORITY = "com.flute.music.fileprovider";

    private long updateDownloadId = -1;
    private int pendingUpdateVersionCode = 0;
    private BroadcastReceiver updateDownloadReceiver = null;

    /** Installed APK version, from BuildConfig (buildConfig = true
     *  in build.gradle). The web compares it with version.json. */
    @JavascriptInterface
    public int getVersionCode() {
        return BuildConfig.VERSION_CODE;
    }

    @JavascriptInterface
    public String getVersionName() {
        return BuildConfig.VERSION_NAME;
    }

    /** versionCode of an already-downloaded update APK, or 0 when
     *  none is downloaded (or the file is gone). The web offers
     *  "Install" instead of "Download & install" when this matches
     *  the latest versionCode. */
    @JavascriptInterface
    public int getDownloadedApkVersionCode() {
        try {
            MainActivity a = activityRef.get();
            if (a == null) return 0;
            int code = a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                    .getInt(KEY_DOWNLOADED_VERSION, 0);
            File f = downloadedApkFile(a);
            return (code > 0 && f != null && f.exists()) ? code : 0;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private File downloadedApkFile(Context ctx) {
        File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        return dir == null ? null : new File(dir, APK_FILE_NAME);
    }

    /** Download the update APK and install it. Progress comes back
     *  through window.__fluteApkUpdateResult(json {stage, error?}).
     *  The unknown-sources gate is checked BEFORE downloading: on
     *  Android 8+ the install is refused without it, so downloading
     *  5 MB first would just waste the user's data. */
    @JavascriptInterface
    public void downloadAndInstallApk(final String url, final int versionCode) {
        if (url == null || !url.toLowerCase(Locale.US).startsWith("https://")) {
            sendUpdateResult("failed", "Only HTTPS downloads are allowed.");
            return;
        }
        MainActivity a = activityRef.get();
        if (a == null) {
            sendUpdateResult("failed", "Flute is not running.");
            return;
        }
        pendingUpdateVersionCode = versionCode;
        a.runOnUiThread(() -> startApkDownload(a, url));
    }

    private void startApkDownload(MainActivity a, String url) {
        // Android 8+ (API 26): the per-source "Install unknown apps"
        // toggle gates every install. canRequestPackageInstalls() is
        // API 26+ so the SDK check is required (minSdk is 24).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !a.getPackageManager().canRequestPackageInstalls()) {
            sendUpdateResult("needs-permission", null);
            try {
                Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + a.getPackageName()));
                settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                a.startActivity(settings);
            } catch (Exception ignored) {
                // Settings screen failed to open — the web already
                // shows the one-line explanation; the user can retry.
            }
            return;
        }
        try {
            DownloadManager dm = (DownloadManager) a.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                sendUpdateResult("failed", "Downloads are unavailable on this device.");
                return;
            }
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setTitle("Flute update");
            req.setDescription("Downloading the latest Flute");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalFilesDir(a, Environment.DIRECTORY_DOWNLOADS, APK_FILE_NAME);
            req.setMimeType("application/vnd.android.package-archive");
            updateDownloadId = dm.enqueue(req);
            registerUpdateReceiver(a.getApplicationContext());
            sendUpdateResult("downloading", null);
        } catch (Exception e) {
            sendUpdateResult("failed", e.getMessage() == null ? "Download failed." : e.getMessage());
        }
    }

    private void registerUpdateReceiver(final Context appCtx) {
        if (updateDownloadReceiver != null) return;
        updateDownloadReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                if (id != updateDownloadId) return;
                unregisterUpdateReceiver(appCtx);
                handleDownloadComplete(appCtx, id);
            }
        };
        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        try {
            // API 33+: dynamic receivers must declare an export flag.
            // The DownloadManager broadcast is a system broadcast, so
            // RECEIVER_NOT_EXPORTED is correct — it can still receive
            // broadcasts from the system and from this app.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(updateDownloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appCtx.registerReceiver(updateDownloadReceiver, filter);
            }
        } catch (Exception ignored) {
            updateDownloadReceiver = null;
        }
    }

    private void unregisterUpdateReceiver(Context ctx) {
        if (updateDownloadReceiver == null) return;
        try {
            ctx.unregisterReceiver(updateDownloadReceiver);
        } catch (Exception ignored) {
        }
        updateDownloadReceiver = null;
    }

    private void handleDownloadComplete(Context ctx, long id) {
        try {
            DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                sendUpdateResult("failed", "Downloads are unavailable on this device.");
                return;
            }
            DownloadManager.Query query = new DownloadManager.Query().setFilterById(id);
            Cursor cursor = dm.query(query);
            int status = DownloadManager.STATUS_FAILED;
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                    }
                } finally {
                    cursor.close();
                }
            }
            if (status != DownloadManager.STATUS_SUCCESSFUL) {
                sendUpdateResult("failed", "The download did not finish. Check your connection and try again.");
                return;
            }
            // Remember which version this file is, so a later boot can
            // offer "Install" without re-downloading.
            MainActivity a = activityRef.get();
            if (a != null && pendingUpdateVersionCode > 0) {
                a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                        .edit().putInt(KEY_DOWNLOADED_VERSION, pendingUpdateVersionCode).apply();
            }
            // Fire the installer now when the app is in the
            // foreground. From the background Android 10+ may block
            // the launch (no visible window) — the failure falls
            // through to "downloaded" and the user taps Install
            // instead, which is a foreground gesture and always works.
            if (!fireInstallIntent(ctx)) {
                sendUpdateResult("downloaded", null);
            } else {
                sendUpdateResult("installing", null);
            }
        } catch (Exception e) {
            sendUpdateResult("failed", e.getMessage() == null ? "Download failed." : e.getMessage());
        }
    }

    /** Fire the system installer for an already-downloaded update
     *  (the "Install" button — a foreground user gesture). */
    @JavascriptInterface
    public void installDownloadedApk() {
        MainActivity a = activityRef.get();
        if (a == null) {
            sendUpdateResult("failed", "Flute is not running.");
            return;
        }
        a.runOnUiThread(() -> {
            if (!fireInstallIntent(a)) {
                sendUpdateResult("failed", "The downloaded update is gone. Try downloading again.");
            } else {
                sendUpdateResult("installing", null);
            }
        });
    }

    /** ACTION_VIEW + FileProvider URI: the system installer opens
     *  and verifies the APK itself — a build signed with a different
     *  key is refused by Android, not by us. Returns false when the
     *  file is missing or the launch was refused. */
    private boolean fireInstallIntent(Context ctx) {
        try {
            File apk = downloadedApkFile(ctx);
            if (apk == null || !apk.exists()) return false;
            Uri uri = FileProvider.getUriForFile(ctx, FILE_PROVIDER_AUTHORITY, apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void sendUpdateResult(String stage, String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("stage", stage);
            if (error != null) out.put("error", error);
            callJs("window.__fluteApkUpdateResult && window.__fluteApkUpdateResult("
                    + jsString(out.toString()) + ")");
        } catch (Exception ignored) {
        }
    }

    /** Play a resolved stream URL natively (ExoPlayer + foreground service). */
    @JavascriptInterface
    public void play(String url, String title, String artist, String artworkUrl,
                     long durationMs, String videoId) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.playNative(url, title, artist, artworkUrl, durationMs, videoId));
    }

    /** Give the native player the next track so it can auto-advance. */
    @JavascriptInterface
    public void setNext(String url, String title, String artist, String artworkUrl,
                        long durationMs, String videoId) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.setNativeNext(url, title, artist, artworkUrl, durationMs, videoId));
    }

    @JavascriptInterface
    public void pause() {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::pauseNative);
    }

    @JavascriptInterface
    public void resume() {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::resumeNative);
    }

    @JavascriptInterface
    public void seekTo(long positionMs) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.seekNative(positionMs));
    }

    @JavascriptInterface
    public void stop() {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::stopNative);
    }

    /**
     * A downloaded song is playing in the WebView (ExoPlayer cannot read
     * IndexedDB blob: URLs). Hold a foreground service open so the process
     * — and the WebView audio — survives the lock screen.
     */
    @JavascriptInterface
    public void keepAliveStart(String title, String artist) {
        DiagnosticsLog.log("NOTIFY", "keepAliveStart \"" + title + "\" (YT engine)");
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.keepAliveStart(title, artist));
    }

    /** v1.4: artwork + duration so the media card shows the cover. */
    @JavascriptInterface
    public void keepAliveStart(String title, String artist, String artworkUrl, long durationMs) {
        DiagnosticsLog.log("NOTIFY", "keepAliveStart \"" + title + "\" (YT engine)");
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.keepAliveStart(title, artist, artworkUrl, durationMs));
    }

    /** v1.4: pause (false) / resume (true) without killing the service,
     *  so the media card stays up while paused. */
    @JavascriptInterface
    public void keepAliveState(boolean playing) {
        DiagnosticsLog.log("NOTIFY", "keepAliveState " + (playing ? "PLAYING" : "paused"));
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.keepAliveState(playing));
    }

    @JavascriptInterface
    public void keepAliveStop() {
        DiagnosticsLog.log("NOTIFY", "keepAliveStop");
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::keepAliveStop);
    }
}
