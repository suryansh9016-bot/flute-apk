package com.flute.music;

import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.List;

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
            }
            // On failure: no next URL — native just ends the track and
            // the web radio path takes over, as in v1.2.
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
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.keepAliveStart(title, artist));
    }

    /** v1.4: artwork + duration so the media card shows the cover. */
    @JavascriptInterface
    public void keepAliveStart(String title, String artist, String artworkUrl, long durationMs) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.keepAliveStart(title, artist, artworkUrl, durationMs));
    }

    /** v1.4: pause (false) / resume (true) without killing the service,
     *  so the media card stays up while paused. */
    @JavascriptInterface
    public void keepAliveState(boolean playing) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.keepAliveState(playing));
    }

    @JavascriptInterface
    public void keepAliveStop() {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::keepAliveStop);
    }
}
