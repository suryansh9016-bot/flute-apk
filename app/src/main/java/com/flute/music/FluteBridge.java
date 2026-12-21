package com.flute.music;

import android.app.ActivityManager;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.Settings;
import android.webkit.JavascriptInterface;

import androidx.core.content.FileProvider;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheWriter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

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
    /** Audit: application context captured at construction.
     *  Heart/volume/queue-sync/neighbour/clear/pause commands used
     *  to be dropped when the activity was GC'd (background,
     *  WebView still alive) even though none of them need an
     *  activity — they only needed a Context / main thread. */
    private final Context appContext;
    private final android.os.Handler mainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    /** v2: direct InnerTube client (RiMusic style). One instance per bridge. */
    private final InnerTubeClient innerTube = new InnerTubeClient();

    FluteBridge(MainActivity activity) {
        this.activityRef = new WeakReference<>(activity);
        this.appContext = activity.getApplicationContext();
        // v1.8.15 (BUG 3): a download that outlived the process left
        // no receiver behind — recover it (see
        // recoverPendingUpdateDownload).
        recoverPendingUpdateDownload(activity);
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
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'")
                .replace("\n", " ").replace("\r", " ")
                .replace("\u2028", " ").replace("\u2029", " ") + "'";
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
            // appContext, not activityRef: a GC'd activity must not
            // make a real crash report read as "no crash recorded".
            return appContext.getSharedPreferences(MainActivity.CRASH_PREFS,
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
            // appContext, not activityRef: Clear must stick even if
            // the activity was GC'd (else the report resurrects).
            appContext.getSharedPreferences(MainActivity.CRASH_PREFS,
                    android.content.Context.MODE_PRIVATE)
                    .edit().remove(MainActivity.CRASH_KEY).apply();
        } catch (Exception ignored) {
        }
    }

    /**
     * Broadcast notification from the web Firestore listener
     * (2026-12-17): owner sends, every app-alive user gets a real
     * Android notification on the flute_broadcast_v1 channel.
     * Media card/channels untouched. Old APKs lack this method;
     * the web listener falls back to the in-app banner there.
     */
    @JavascriptInterface
    public void showBroadcastNotification(String title, String body) {
        try {
            // appContext, not activityRef: the broadcast must land
            // even when the activity is gone but the WebView/process
            // (and its Firestore listener) is still alive.
            BroadcastNotifications.show(appContext, title, body);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Engagement notifications (taste reminders, 2026-12-17). The web
    // app computes a 3-day plan from this phone's taste data and the
    // owner cap (Firestore fluteConfig/engagement); native persists
    // it and fires AlarmManager alarms even when the app is killed.
    // Media card/channels untouched. Old APKs lack these methods;
    // the web side falls back to alive-only timers there.
    // ------------------------------------------------------------------

    @JavascriptInterface
    public void scheduleEngagementNotifications(String planJson, boolean enabled, int perDay) {
        try {
            EngagementNotifications.schedule(appContext, planJson, enabled, perDay);
        } catch (Exception ignored) {
        }
    }

    @JavascriptInterface
    public void cancelEngagementNotifications() {
        try {
            EngagementNotifications.cancelAll(appContext);
        } catch (Exception ignored) {
        }
    }

    /** JSON: {enabled, perDay, scheduled, sentToday, nextAt, notifiedAt}. */
    @JavascriptInterface
    public String getEngagementStatus() {
        try {
            return EngagementNotifications.statusJson(appContext);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    /** Owner test button (Diagnostics): immediate, uncounted. */
    @JavascriptInterface
    public boolean showEngagementTestNotification() {
        try {
            return EngagementNotifications.showTest(appContext);
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Notification-tap payload stored by MainActivity; consumed
     *  once by the web manager, which plays the promised song. */
    @JavascriptInterface
    public String consumePendingEngagementTap() {
        try {
            return EngagementNotifications.consumePendingTap(appContext);
        } catch (Exception ignored) {
            return "";
        }
    }

    // ------------------------------------------------------------------
    // Permissions (Settings section + first-launch gentle prompt).
    // Flute never asked for battery exemption before, so OEM battery
    // savers could kill playback/notification controls on long locks
    // with no in-app way to fix it. These only ASK / open the system
    // screens — the user always decides there. Notification design
    // and buttons are untouched.
    // ------------------------------------------------------------------

    /** JSON: {notifications, batteryUnrestricted, installApps, sdk}.
     *  notifications = runtime permission (13+) AND notifications
     *  actually enabled for the app. installApps = "install unknown
     *  apps" for in-app updates. */
    @JavascriptInterface
    public String getPermissionStatus() {
        try {
            JSONObject out = new JSONObject();
            boolean notif = true;
            try {
                android.app.NotificationManager nm = (android.app.NotificationManager)
                        appContext.getSystemService(Context.NOTIFICATION_SERVICE);
                notif = nm != null && nm.areNotificationsEnabled();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notif = notif && appContext.checkSelfPermission(
                            android.Manifest.permission.POST_NOTIFICATIONS)
                            == PackageManager.PERMISSION_GRANTED;
                }
            } catch (Exception ignored) {
            }
            boolean battery = true;
            try {
                android.os.PowerManager pm = (android.os.PowerManager)
                        appContext.getSystemService(Context.POWER_SERVICE);
                battery = pm != null && pm.isIgnoringBatteryOptimizations(
                        appContext.getPackageName());
            } catch (Exception ignored) {
            }
            boolean install = true;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    install = appContext.getPackageManager()
                            .canRequestPackageInstalls();
                }
            } catch (Exception ignored) {
            }
            out.put("notifications", notif);
            out.put("batteryUnrestricted", battery);
            out.put("installApps", install);
            out.put("sdk", Build.VERSION.SDK_INT);
            return out.toString();
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private void startSettingsIntent(Intent intent) {
        mainHandler.post(() -> {
            try {
                MainActivity a = activityRef.get();
                if (a != null && !a.isDestroyed() && !a.isFinishing()) {
                    a.startActivity(intent);
                } else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    appContext.startActivity(intent);
                }
            } catch (Exception e) {
                try {
                    Intent fallback = new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + appContext.getPackageName()));
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    appContext.startActivity(fallback);
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** Allow notifications: system prompt, or notification settings
     *  when the prompt can no longer be shown. */
    @JavascriptInterface
    public void requestNotificationPermission() {
        try {
            MainActivity a = activityRef.get();
            if (a != null) {
                a.requestNotificationPermissionFromUi();
            } else {
                Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, appContext.getPackageName());
                startSettingsIntent(intent);
            }
        } catch (Exception ignored) {
        }
    }

    /** Battery: system "allow background / unrestricted" dialog for
     *  Flute; falls back to the battery-optimisation list, then app
     *  details (some OEMs block the direct dialog). */
    @JavascriptInterface
    public void openBatterySettings() {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + appContext.getPackageName()));
            mainHandler.post(() -> {
                try {
                    MainActivity a = activityRef.get();
                    if (a != null && !a.isDestroyed() && !a.isFinishing()) {
                        a.startActivity(intent);
                    } else {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        appContext.startActivity(intent);
                    }
                } catch (Exception e) {
                    startSettingsIntent(new Intent(
                            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
            });
        } catch (Exception ignored) {
        }
    }

    /** "Install unknown apps" screen for in-app updates. */
    @JavascriptInterface
    public void openInstallAppsSettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startSettingsIntent(new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + appContext.getPackageName())));
            }
        } catch (Exception ignored) {
        }
    }

    /** Plain app-details settings (last-resort door). */
    @JavascriptInterface
    public void openAppSettings() {
        startSettingsIntent(new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + appContext.getPackageName())));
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
        // Audit: same stale-play discipline as playNativeTrack.
        // This path had NO guard — a slow InnerTube resolve started
        // playing over a newer tap, and never cancelled a pending
        // native advance.
        currentNativeRequestId = requestId;
        FlutePlaybackService.noteExplicitPlayRequest();
        FlutePlaybackService.pauseForExplicitPlay(videoId);
        final long playStartedAtMs = System.currentTimeMillis();
        innerTube.getStream(videoId, result -> {
            if (requestId == null || !requestId.equals(currentNativeRequestId)) {
                DiagnosticsLog.log("ENGINE", "stale InnerTube extraction discarded for \"" + title + "\"");
                return;
            }
            if (FlutePlaybackService.explicitPlaySupersededSince(playStartedAtMs)) {
                // Notification/headphone pause or Next landed while
                // extracting — that newer action wins; do not start
                // playback over it (and do not report failure: the
                // web would YT-fallback and play anyway).
                DiagnosticsLog.log("ENGINE", "InnerTube play superseded by pause/next for \"" + title + "\"");
                return;
            }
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
                // U4: URL without its fetch UA 403s if played
                // natively under the default UA.
                out.put("userAgent", result.userAgent == null ? "" : result.userAgent);
                callJs("window.__fluteInnerTubeStreamResult && window.__fluteInnerTubeStreamResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /** Pre-resolve the next track natively so ExoPlayer can auto-advance. */
    @JavascriptInterface
    public void innerTubeSetNext(final String videoId, final String title, final String artist,
                                 final String artworkUrl, final long durationMs) {
        // Re-check (2026-12-16): same slot generation as
        // setNativeNextTrack (they compete for one slot), and a
        // failed/dead resolve CLEARS the slot — the old code left
        // the previous queue's next queued to auto-advance into.
        final long gen = nextGen.incrementAndGet();
        innerTube.getStream(videoId, result -> {
            if (gen != nextGen.get()) {
                DiagnosticsLog.log("ENGINE", "stale InnerTube SET_NEXT discarded for \"" + videoId + "\"");
                return;
            }
            MainActivity a = activityRef.get();
            // Per-video death only (audit 2026-12-19): this URL
            // was minted seconds ago by getStream; a GLOBAL-only
            // mark is evidence about other songs' aged urls and
            // must not clear the slot (Abyss rule, same as the
            // service refill). The service hint gate records the
            // age proof on acceptance.
            boolean deadFormat = result.url != null && !result.url.isEmpty()
                    && NewPipeAudio.isFormatDeadForVideo(videoId,
                            NewPipeAudio.formatClassOfUrl(result.url));
            if (a != null && result.url != null && !result.url.isEmpty() && !deadFormat) {
                a.setNativeNext(result.url, title, artist, artworkUrl, durationMs, videoId,
                        result.userAgent);
            } else {
                if (a != null) a.clearNativeNext();
                else FlutePlaybackService.startClearNext(appContext);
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

    /** v1.9.30 (APK 1.8.18): Artists-filtered search — same callback
     *  shape as innerTubeSearchArtists, different window:
     *  __fluteInnerTubeSearchArtistsFilteredResult(json {requestId,
     *  clientUsed, error, artists}). */
    @JavascriptInterface
    public void innerTubeSearchArtistsFiltered(final String query, final String requestId) {
        innerTube.searchArtistsFiltered(query, (artists, clientUsed, error) -> {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("clientUsed", clientUsed);
                out.put("error", error == null ? "" : error);
                JSONArray arr = new JSONArray();
                for (InnerTubeClient.Artist a : artists) arr.put(a.toJson());
                out.put("artists", arr);
                callJs("window.__fluteInnerTubeSearchArtistsFilteredResult && window.__fluteInnerTubeSearchArtistsFilteredResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /** v1.9.30 (APK 1.8.18): Albums-filtered search. Callback:
     *  __fluteInnerTubeSearchAlbumsFilteredResult(json {requestId,
     *  clientUsed, error, albums: [{browseId, title, artist, year,
     *  thumbnail}]}). */
    @JavascriptInterface
    public void innerTubeSearchAlbumsFiltered(final String query, final String requestId) {
        innerTube.searchAlbumsFiltered(query, (albums, clientUsed, error) -> {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("clientUsed", clientUsed);
                out.put("error", error == null ? "" : error);
                JSONArray arr = new JSONArray();
                for (InnerTubeClient.Album a : albums) arr.put(a.toJson());
                out.put("albums", arr);
                callJs("window.__fluteInnerTubeSearchAlbumsFilteredResult && window.__fluteInnerTubeSearchAlbumsFilteredResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        });
    }

    /** v1.9.28 (APK 1.8.17): artist photo via Deezer, fetched natively.
     *  The web Deezer fetch is CORS-blocked in the WebView (no
     *  Access-Control-Allow-Origin, verified live 2026-12-07), so the
     *  phone only gets artist photos through this bridge — iTunes
     *  musicArtist results carry no artwork at all. Exact-name match
     *  only (same rule as the web fallback in lib/deezer.ts): a
     *  near-miss would be a wrong photo. Callback:
     *  __fluteNativeArtistImageResult(json {requestId, imageUrl,
     *  error}). Runs on its own single thread, never the JS thread,
     *  and never touches playback, notification, queue or cache. */
    private static final ExecutorService sArtistImageExecutor =
            Executors.newSingleThreadExecutor();

    private static String normArtistName(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    @JavascriptInterface
    public void searchArtistImage(final String name, final String requestId) {
        sArtistImageExecutor.execute(() -> {
            String imageUrl = "";
            String error = "";
            HttpURLConnection conn = null;
            try {
                String url = "https://api.deezer.com/search/artist?q="
                        + URLEncoder.encode(name, "UTF-8") + "&limit=5";
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("Accept", "application/json");
                int code = conn.getResponseCode();
                if (code != 200) {
                    error = "deezer http " + code;
                } else {
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                    r.close();
                    JSONArray data = new JSONObject(sb.toString()).optJSONArray("data");
                    String target = normArtistName(name);
                    if (data != null) {
                        for (int i = 0; i < data.length(); i++) {
                            JSONObject a = data.optJSONObject(i);
                            if (a == null) continue;
                            if (!normArtistName(a.optString("name", "")).equals(target)) continue;
                            imageUrl = a.optString("picture_big", "");
                            if (imageUrl.isEmpty()) imageUrl = a.optString("picture_medium", "");
                            // Deezer's no-photo placeholder (empty hash
                            // segment) is not a real face — report no
                            // photo so fallbacks/monogram win.
                            if (imageUrl.contains("/artist//")) imageUrl = "";
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                error = e.getMessage() == null ? "deezer fetch failed" : e.getMessage();
            } finally {
                if (conn != null) conn.disconnect();
            }
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("imageUrl", imageUrl);
                out.put("error", error);
                callJs("window.__fluteNativeArtistImageResult && window.__fluteNativeArtistImageResult("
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
        resolveAudio(videoId, cb, true);
    }

    private void resolveAudioBg(final String videoId, final NewPipeAudio.AudioCallback cb) {
        resolveAudio(videoId, cb, false);
    }

    private void resolveAudio(final String videoId, final NewPipeAudio.AudioCallback cb,
                              boolean urgent) {
        resolveAudio(videoId, cb, urgent, 0, false);
    }

    private void resolveAudio(final String videoId, final NewPipeAudio.AudioCallback cb,
                              boolean urgent, int deferrals) {
        resolveAudio(videoId, cb, urgent, deferrals, false);
    }

    /** refreshStaleForPrefetch (search prefetch only, extraction
     *  audit 2026-12-19): a background cache hit aged past the
     *  fresh-link stale threshold (opus 100s / m4a 240s) is NOT
     *  tap-ready — the urgent tap path rejects opus >120s /
     *  m4a >300s and pays a full extraction, so prefetching it
     *  logged "link taiyaar" while doing nothing. Refresh it in
     *  the background instead; the aged entry stays as the
     *  last-resort fallback if the refresh extraction fails.
     *  Neighbour resolves keep the full-TTL hit exactly as
     *  before (the service's fresh-link tick owns their age). */
    private void resolveAudio(final String videoId, final NewPipeAudio.AudioCallback cb,
                              boolean urgent, int deferrals,
                              boolean refreshStaleForPrefetch) {
        // Audit fix (item 12): a fully-downloaded track resolves
        // from disk (stored URL + videoId cache key) with no
        // extraction — neighbour pre-resolve / play work offline.
        try {
            if (videoId != null && !videoId.isEmpty()) {
                Context appCtx = appContext;
                FluteAudioCache.DownloadEntry dl =
                        FluteAudioCache.getDownload(appCtx, videoId);
                if (dl != null && dl.url != null && !dl.url.isEmpty()
                        && FluteAudioCache.isFullyCached(appCtx, videoId, dl.bytes)) {
                    DiagnosticsLog.log("ENGINE", "download cache hit for \"" + videoId
                            + "\" — no extraction");
                    final NewPipeAudio.AudioResult hit = new NewPipeAudio.AudioResult();
                    hit.url = dl.url;
                    hit.formatClass = NewPipeAudio.formatClassOfUrl(dl.url);
                    mainHandler.post(() -> cb.onResult(hit));
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        // Fresh-link guard (2026-12-18 evening): an URGENT play
        // must not gamble on an aged cached link (opus >120s /
        // m4a >300s — those are the ones that 403 on tap and burn
        // seconds on the alternate-format retry). It extracts
        // fresh; the aged entry stays cached for background
        // resolve (full TTL) and as a last-resort fallback below
        // if the fresh extraction fails. Background neighbour
        // resolve keeps the full TTL exactly as before.
        StreamUrlCache.Entry cached = urgent
                ? StreamUrlCache.getForUrgent(videoId)
                : StreamUrlCache.get(videoId);
        if (cached != null && refreshStaleForPrefetch
                && cached.isStaleForPrefetch(System.currentTimeMillis())) {
            DiagnosticsLog.log("ENGINE", "search prefetch refreshing stale cached link for \""
                    + videoId + "\" (" + (cached.ageMs(System.currentTimeMillis()) / 1000)
                    + "s old, " + cached.formatClass
                    + ") — tap would have re-extracted");
            cached = null;
        }
        if (cached != null) {
            DiagnosticsLog.log("ENGINE", "stream URL cache hit for \"" + videoId + "\"");
            final NewPipeAudio.AudioResult hit = new NewPipeAudio.AudioResult();
            hit.url = cached.url;
            hit.bitrate = cached.bitrate;
            hit.mimeType = cached.mimeType;
            hit.formatName = cached.formatName;
            // Complete result (extraction audit 2026-12-19): the
            // hit used to carry no formatClass/itag/duration/mint
            // time, so callers guessed the format from the URL
            // and a metadata-0 song showed 0:00 on a cache hit.
            hit.formatClass = cached.formatClass;
            hit.itag = cached.itag;
            hit.durationSec = cached.durationSec;
            hit.mintedAtMs = cached.fetchedAtMs;
            hit.userAgent = cached.userAgent;
            mainHandler.post(() -> cb.onResult(hit));
            return;
        }
        // Surviving entry after the urgent age guard = aged but
        // still inside TTL with a live format: only a fallback.
        // Same for a prefetch refresh: if the refresh extraction
        // fails, the aged link is still better than nothing.
        final StreamUrlCache.Entry agedFallback = (urgent
                || refreshStaleForPrefetch)
                ? StreamUrlCache.peek(videoId) : null;
        // Load-path fix (2026-12-16): background neighbour
        // extraction must not compete with the tapped song still
        // buffering (log 20:28:16-18). Cache/download hits above
        // already returned; a real extraction waits 2s, by which
        // time the current load has READY or a head start. The
        // callers' generation guards discard it if the pointer
        // moved meanwhile. Urgent (tap/advance/retry) never waits.
        if (!urgent && deferrals < 3 && FlutePlaybackService.isBufferingCurrent()) {
            DiagnosticsLog.log("ENGINE", "background resolve deferred 2s for \""
                    + videoId + "\" — current still buffering");
            // Re-enter resolveAudio (not extractAndCache directly):
            // after 2s the URL may be cached by another resolve, the
            // track may be downloaded, or the current song may STILL
            // be buffering (defer again, bounded at 3 x 2s).
            mainHandler.postDelayed(
                    () -> resolveAudio(videoId, cb, false, deferrals + 1,
                            refreshStaleForPrefetch), 2000);
            return;
        }
        extractAndCache(videoId, cb, urgent, agedFallback);
    }

    private void extractAndCache(final String videoId,
                                 final NewPipeAudio.AudioCallback cb,
                                 boolean urgent,
                                 final StreamUrlCache.Entry agedFallback) {
        NewPipeAudio.extractAudio(videoId, result -> {
            if (result.url != null && !result.url.isEmpty()) {
                StreamUrlCache.putResult(videoId, result);
                cb.onResult(result);
                return;
            }
            // Fresh extraction failed: the aged cached link (kept
            // by getForUrgent) is a better last resort than no
            // song at all — if it 403s, the 2004 in-place retry
            // still owns recovery. Never served first any more.
            if (agedFallback != null
                    && !agedFallback.isExpired(System.currentTimeMillis())
                    && !NewPipeAudio.isFormatDead(videoId,
                            agedFallback.formatClass)) {
                DiagnosticsLog.log("ENGINE", "fresh extraction failed for \""
                        + videoId + "\" — aged cached link as last resort");
                final NewPipeAudio.AudioResult hit =
                        new NewPipeAudio.AudioResult();
                hit.url = agedFallback.url;
                hit.bitrate = agedFallback.bitrate;
                hit.mimeType = agedFallback.mimeType;
                hit.formatName = agedFallback.formatName;
                hit.formatClass = agedFallback.formatClass;
                hit.itag = agedFallback.itag;
                hit.durationSec = agedFallback.durationSec;
                hit.mintedAtMs = agedFallback.fetchedAtMs;
                hit.userAgent = agedFallback.userAgent;
                cb.onResult(hit);
                return;
            }
            cb.onResult(result);
        }, urgent);
    }

    @JavascriptInterface
    public void playNativeTrack(final String videoId, final String title, final String artist,
                                final String artworkUrl, final long durationMs,
                                final String requestId) {
        currentNativeRequestId = requestId;
        // Audit fix (item 2): cancel a pending native advance
        // NOW, before extraction — not only when ACTION_PLAY
        // lands ~1s later and the advance may already have won.
        FlutePlaybackService.noteExplicitPlayRequest();
        // Old song stops NOW, not when extraction lands (~2s of
        // the previous song under the new title otherwise).
        FlutePlaybackService.pauseForExplicitPlay(videoId);
        final long playStartedAtMs = System.currentTimeMillis();
        DiagnosticsLog.log("ENGINE", "native requested: \"" + title + "\" (" + videoId + ")");
        resolveAudio(videoId, result -> {
            try {
                // v1.8.7: stale check FIRST — the old code fired
                // __fluteNativePlayResult and only then checked the
                // guard, so a stale extraction still reached the web
                // (the web ignored it by requestId, but the log made
                // every rapid tap look like a double-load).
                if (requestId == null || !requestId.equals(currentNativeRequestId)) {
                    DiagnosticsLog.log("ENGINE", "stale extraction discarded for \"" + title + "\" (" + videoId + ")");
                    return;
                }
                if (FlutePlaybackService.explicitPlaySupersededSince(playStartedAtMs)) {
                    // Re-check (2026-12-16): notification/headphone
                    // pause (or Next/Prev) during the ~1s extraction
                    // used to be overridden when this landed and
                    // ACTION_PLAY started the tapped song anyway.
                    // The newer action wins. No failure report —
                    // ok:false would make the web YT-fallback-play.
                    DiagnosticsLog.log("ENGINE", "native play superseded by pause/next (" + FlutePlaybackService.explicitPlaySupersededReason() + ") for \"" + title + "\" (" + videoId + ")");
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
                    // Audit Part B: extraction duration is truth —
                    // it must WIN over metadata, not only fill a
                    // metadata 0 (a wrong non-zero metadata duration
                    // otherwise rode into PlayResult + media card).
                    long knownDurationMs = result.durationSec > 0
                            ? result.durationSec * 1000
                            : Math.max(0, durationMs);
                    out.put("durationMs", knownDurationMs);
                    DiagnosticsLog.log("ENGINE", (result.source != null
                            && !result.source.isEmpty() ? result.source : "NewPipe")
                            + " OK: " + (result.formatName == null ? "" : result.formatName)
                            + " bitrate=" + result.bitrate
                            + " track=" + (result.audioTrackName == null ? "" : result.audioTrackName)
                            + " (" + (result.audioTrackType == null ? "" : result.audioTrackType) + ")"
                            + " — handing to ExoPlayer");
                    callJs("window.__fluteNativePlayResult && window.__fluteNativePlayResult("
                            + jsString(out.toString()) + ")");
                    MainActivity a = activityRef.get();
                    if (a != null) {
                        a.playNative(result.url, title, artist, artworkUrl,
                                knownDurationMs, videoId, result.userAgent);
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

    /** Search-tap speed (2026-12-18 report: search song ki duration
     *  dikh jati hai, awaaz der se aati hai): queue neighbours are
     *  pre-extracted so Next is instant, but a search result paid
     *  the full NewPipe extraction AFTER the tap, then buffering.
     *  The web now asks for the top search results' stream URLs
     *  while the user is still reading the list; resolveAudioBg
     *  stores them in StreamUrlCache, so the tap is a cache hit
     *  and only buffering remains. Cache-only: no playback, no
     *  queue/window slot, no notification/session touch. A tap
     *  during the prefetch joins the same in-flight extraction
     *  and promotes it urgent (extractAudio join), never a second
     *  extraction. Failure is silent here — the tap retries urgent
     *  exactly as before. Background resolve already defers while
     *  the current song is buffering, so this never steals the
     *  pipe from a song that is still loading. */
    @JavascriptInterface
    public void prefetchStreamUrl(final String videoId, final String title) {
        try {
            if (videoId == null || videoId.isEmpty()) return;
            // refreshStaleForPrefetch: an already-cached but aged
            // link is refreshed now, or the tap re-extracts and
            // this prefetch was a no-op (see resolveAudio).
            resolveAudio(videoId, result -> {
                if (result.url != null && !result.url.isEmpty()) {
                    DiagnosticsLog.log("ENGINE", "search prefetch ready: \""
                            + (title == null ? videoId : title)
                            + "\" — link taiyaar, tap par sirf buffering lagegi");
                } else {
                    DiagnosticsLog.log("ENGINE", "search prefetch failed for \""
                            + (title == null ? videoId : title)
                            + "\" — tap par dobara try hoga");
                }
            }, false, 0, true);
        } catch (Throwable ignored) {
            // Prefetch is best-effort; it must never throw across
            // the bridge or disturb playback.
        }
    }

    // ------------------------------------------------------------------
    // v1.8.12 — offline auto-cache (Downloads). A song the web has
    // played 5 times is saved to disk by cacheTrack() and listed by
    // getCachedTracks(); playCachedTrack() plays it with NO network
    // extraction. All three share FluteAudioCache's SimpleCache with
    // normal playback (same keys, same directory), so a song that was
    // fully streamed is already on disk and a download only fetches
    // the missing spans. Callbacks:
    //  __fluteNativeCacheResult(json {requestId, videoId, action,
    //    ok, bytes?, error?, cached?}) — cache / removed / is-cached
    //  __fluteNativeCacheProgress(json {requestId, videoId,
    //    bytesCached, totalBytes}) — throttled to ~2/s while
    //    downloading; requestId = latest waiter (E41)
    //  __fluteNativeCacheListResult(json {requestId, tracks:[...]})
    //  __fluteNativePlayResult(json {requestId, ok, backend:"Cache",
    //    error?}) — the cached-play answer, same callback as
    //  playNativeTrack so the web's pending map is shared.
    // ------------------------------------------------------------------

    /** One background download at a time (serial: a phone on mobile
     *  data should not fetch two songs at once). CacheWriter.cache()
     *  blocks, so it always runs here, never on the JS thread. */
    private static final ExecutorService sCacheExecutor =
            Executors.newSingleThreadExecutor();

    /** In-flight cacheTrack downloads: videoId -> requestIds waiting
     *  on it. A second cacheTrack for the same videoId while one is
     *  running JOINS the first (no second download, no second
     *  extraction) and is answered with the same result. */
    private static final Object sCacheLock = new Object();
    private static final Map<String, List<String>> sCacheWaiters = new HashMap<>();
    /** Audit: removeCachedTrack during an in-flight download was
     *  undone when the download finished and re-recorded the song.
     *  Marked here (synchronously, on the JS thread); the download
     *  checks before recording. */
    private static final java.util.Set<String> sCacheCancelled = new HashSet<>();
    /** Paused downloads (his 2026-12-16 ask: pause/resume in the
     *  Downloads three-dots menu). Pause cancels the CacheWriter;
     *  spans already on disk stay, resume = cacheTrack again and
     *  CacheWriter only fetches the missing tail. */
    private static final java.util.Set<String> sCachePaused = new HashSet<>();
    private static final Map<String, CacheWriter> sCacheWriters = new HashMap<>();
    /** Night hunt 2026-12-18: per-videoId download ATTEMPT generation.
     *  Pause→quick-resume let the dying thread answer the NEW
     *  attempt's waiters (and a resume joining the dying thread's
     *  waiter list got its failure). Pause bumps the generation;
     *  only the current generation may remove/answer waiters —
     *  stale threads finish silently. Guarded by sCacheLock. */
    private static final Map<String, Integer> sCacheGeneration = new HashMap<>();

    private static int bumpCacheGeneration(String videoId) {
        synchronized (sCacheLock) {
            int next = sCacheGeneration.getOrDefault(videoId, 0) + 1;
            sCacheGeneration.put(videoId, next);
            return next;
        }
    }

    private static boolean isCurrentCacheGeneration(String videoId, int generation) {
        synchronized (sCacheLock) {
            return sCacheGeneration.getOrDefault(videoId, 0) == generation;
        }
    }
    /** Cache list/remove/is-cached do disk + SimpleCache work;
     *  they ran on the JS bridge thread, stalling every other
     *  bridge call behind cache-lock contention with playback.
     *  Own thread (not sCacheExecutor: a list request must not
     *  queue behind a multi-MB download). */
    private static final ExecutorService sCacheQueryExecutor =
            Executors.newSingleThreadExecutor();

    private void sendCacheResult(String requestId, String videoId, String action,
                                 boolean ok, long bytes, String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("requestId", requestId);
            out.put("videoId", videoId);
            out.put("action", action);
            out.put("ok", ok);
            out.put("bytes", bytes);
            if (error != null) out.put("error", error);
            callJs("window.__fluteNativeCacheResult && window.__fluteNativeCacheResult("
                    + jsString(out.toString()) + ")");
        } catch (Exception ignored) {}
    }

    private void sendCacheProgress(String videoId, long bytesCached, long totalBytes,
                                   int generation) {
        // E41: generation-guard the send itself. The progress
        // listener had no guard at all, so a paused attempt's
        // dying CacheWriter kept reporting while its resume was
        // already pending — and progress carried no requestId,
        // so the web painted the stale near-complete count onto
        // the fresh row. Stamp the LATEST waiter's requestId
        // (a joined re-download is the latest waiter and the
        // download it joined is genuinely continuing) so the
        // web's E31-style stale guard can drop the rest
        // (remove -> re-download).
        String latestWaiter = null;
        synchronized (sCacheLock) {
            if (sCacheGeneration.getOrDefault(videoId, 0) != generation) return;
            List<String> waiters = sCacheWaiters.get(videoId);
            if (waiters != null && !waiters.isEmpty()) {
                latestWaiter = waiters.get(waiters.size() - 1);
            }
        }
        try {
            JSONObject out = new JSONObject();
            if (latestWaiter != null) out.put("requestId", latestWaiter);
            out.put("videoId", videoId);
            out.put("bytesCached", bytesCached);
            out.put("totalBytes", totalBytes);
            callJs("window.__fluteNativeCacheProgress && window.__fluteNativeCacheProgress("
                    + jsString(out.toString()) + ")");
        } catch (Exception ignored) {}
    }

    /** Save a song to disk in the background. Fast-paths when the
     *  registry already has it AND the spans are all present (a song
     *  fully streamed earlier is already cached — no re-download).
     *  Otherwise resolves the stream URL exactly like playNativeTrack
     *  (same NewPipe extraction, same 15-min URL cache) and fills the
     *  shared SimpleCache with a CacheWriter on a worker thread.
     *  On success the registry records the stream URL so offline play
     *  can build its MediaItem later; on failure ok:false with the
     *  error, partial spans left in place (they are usable for later
     *  streaming) but NOT recorded as a download. */
    @JavascriptInterface
    public void cacheTrack(final String videoId, final String title, final String artist,
                           final String artworkUrl, final double durationMsRaw,
                           final String requestId) {
        // Master batch 2026-12-18: his log still showed
        // "cacheTrack bridge threw (Java exception was raised
        // during method invocation)" — ANY throw inside this
        // @JavascriptInterface method surfaces in JS as that
        // opaque line, with the real cause lost. The bridge
        // entry must never throw: null-safe params, finite
        // duration, whole body guarded, exact exception logged
        // to Diagnostics and answered as a failed cache result
        // (the web row then shows failed, not a bridge crash).
        try {
            cacheTrackImpl(videoId,
                    title == null ? "" : title,
                    artist == null ? "" : artist,
                    artworkUrl == null ? "" : artworkUrl,
                    durationMsRaw,
                    requestId == null ? "" : requestId);
        } catch (Throwable t) {
            DiagnosticsLog.log("CACHE", "cacheTrack failed for " + videoId
                    + ": " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " — " + t.getMessage()));
            // A throw after waiter registration must not leak the
            // waiter: a retry would join a download that will
            // never answer. Drop only THIS requestId; a joined
            // in-flight download keeps its other waiters.
            try {
                synchronized (sCacheLock) {
                    List<String> waiters = sCacheWaiters.get(videoId);
                    if (waiters != null) {
                        waiters.remove(requestId == null ? "" : requestId);
                        if (waiters.isEmpty()) sCacheWaiters.remove(videoId);
                    }
                }
            } catch (Throwable ignored) {}
            try {
                sendCacheResult(requestId == null ? "" : requestId,
                        videoId == null ? "" : videoId, "cache", false, 0,
                        "cacheTrack failed: " + t.getClass().getSimpleName());
            } catch (Throwable ignored) {}
        }
    }

    private void cacheTrackImpl(final String videoId, final String title,
                                final String artist, final String artworkUrl,
                                final double durationMsRaw,
                                final String requestId) {
        // double, not long: a fractional JS number (duration 271.234s
        // * 1000) cannot convert to Java long across the WebView
        // bridge and the call threw synchronously in JS — the
        // "Couldn't save — bridge call failed" rows. Round here;
        // web also rounds now, belt and braces. NaN/Infinity from
        // a bad duration must not become Long.MAX_VALUE either.
        final long durationMs = Double.isFinite(durationMsRaw)
                ? Math.max(0, Math.min(Math.round(durationMsRaw),
                        24L * 60 * 60 * 1000))
                : 0;
        final Context appCtx = appContext;
        if (videoId == null || videoId.isEmpty()) {
            sendCacheResult(requestId, videoId, "cache", false, 0, "No video id.");
            return;
        }
        FluteAudioCache.DownloadEntry existing = FluteAudioCache.getDownload(appCtx, videoId);
        if (existing != null
                && FluteAudioCache.isFullyCached(appCtx, videoId, existing.bytes)) {
            DiagnosticsLog.log("CACHE", "already cached \"" + title + "\" (" + videoId + ")");
            sendCacheResult(requestId, videoId, "cache", true, existing.bytes, null);
            return;
        }
        final int generation;
        synchronized (sCacheLock) {
            sCacheCancelled.remove(videoId);
            sCachePaused.remove(videoId); // cacheTrack = start/resume
            List<String> waiters = sCacheWaiters.get(videoId);
            if (waiters != null) {
                waiters.add(requestId);
                DiagnosticsLog.log("CACHE", "cacheTrack joined in-flight download for " + videoId);
                return;
            }
            List<String> list = new ArrayList<>();
            list.add(requestId);
            sCacheWaiters.put(videoId, list);
            generation = bumpCacheGeneration(videoId);
        }
        DiagnosticsLog.log("CACHE", "download start \"" + title + "\" (" + videoId + ")");
        resolveAudioBg(videoId, result -> {
            if (!isCurrentCacheGeneration(videoId, generation)) return; // superseded attempt
            if (result.url == null || result.url.isEmpty()) {
                String err = result.error == null || result.error.isEmpty()
                        ? "extraction failed" : result.error;
                DiagnosticsLog.log("CACHE", "download extract FAILED for " + videoId + " (" + err + ")");
                finishCacheDownload(videoId, generation, false, 0, err);
                return;
            }
            synchronized (sCacheLock) {
                if (sCacheCancelled.contains(videoId)) {
                    finishCacheDownload(videoId, generation, false, 0, "removed");
                    return;
                }
                if (sCachePaused.contains(videoId)) {
                    finishCachePaused(videoId);
                    return;
                }
            }
            final String url = result.url;
            final String urlUa = result.userAgent;
            sCacheExecutor.execute(() -> downloadToCache(
                    appCtx, videoId, url, title, artist, artworkUrl, durationMs, generation, urlUa));
        });
    }

    /** The worker-thread half of cacheTrack: CacheWriter fills the
     *  shared SimpleCache under key = videoId (see
     *  FluteAudioCache.buildDownloadDataSpec). Media3 1.4.1, verified
     *  against the real sources: CacheWriter(CacheDataSource,
     *  DataSpec, byte[] tempBuffer, ProgressListener) CacheWriter.
     *  java:71-84; ProgressListener.onProgress(requestLength,
     *  bytesCached, newBytesCached) :34-45; cache() :111 skips spans
     *  already cached, so a half-streamed song only fetches its tail.
     *  The upstream stamps the UA the URL was fetched with
     *  (NewPipe's Chrome UA = DEFAULT_UA, or the InnerTube
     *  fast-path UA for a cached urgent result) — the CDN 403s a
     *  mismatched UA. */
    private void downloadToCache(Context appCtx, String videoId, String url,
                                 String title, String artist, String artworkUrl,
                                 long durationMs, int generation,
                                 String userAgent) {
        if (!isCurrentCacheGeneration(videoId, generation)) return; // superseded attempt
        synchronized (sCacheLock) {
            if (sCachePaused.contains(videoId)) { finishCachePaused(videoId); return; }
            if (sCacheCancelled.contains(videoId)) { finishCacheDownload(videoId, generation, false, 0, "removed"); return; }
        }
        CacheDataSource cds = null;
        try {
            cds = FluteAudioCache.buildCacheDataSourceForDownload(
                    appCtx, userAgent != null && !userAgent.isEmpty()
                            ? userAgent
                            : FlutePlaybackService.getDefaultUserAgent());
            DataSpec spec = FluteAudioCache.buildDownloadDataSpec(url, videoId);
            if (spec == null) {
                finishCacheDownload(videoId, generation, false, 0, "bad download url");
                return;
            }
            final long[] lastReportMs = {0};
            CacheWriter writer = new CacheWriter(cds, spec, null,
                    (requestLength, bytesCached, newBytesCached) -> {
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastReportMs[0] >= 500) {
                            lastReportMs[0] = now;
                            sendCacheProgress(videoId, bytesCached, requestLength, generation);
                        }
                    });
            synchronized (sCacheLock) { sCacheWriters.put(videoId, writer); }
            try {
                writer.cache();
            } finally {
                // Value-conditional: a stale thread must not evict
                // the CURRENT attempt's writer registration.
                synchronized (sCacheLock) { sCacheWriters.remove(videoId, writer); }
            }
            if (!isCurrentCacheGeneration(videoId, generation)) return; // superseded (paused→resumed)
            synchronized (sCacheLock) {
                if (sCachePaused.contains(videoId)) {
                    DiagnosticsLog.log("CACHE", "download paused " + videoId + " (spans kept)");
                    finishCachePaused(videoId);
                    return;
                }
            }
            long bytes = FluteAudioCache.getCachedBytes(appCtx, videoId);
            sendCacheProgress(videoId, bytes, bytes, generation);
            // Night hunt 2026-12-18: completeness against the
            // cache-recorded content length, NOT against the byte
            // count just measured (that comparison was a tautology
            // and recorded partial downloads as complete forever).
            if (!FluteAudioCache.isDownloadComplete(appCtx, videoId)) {
                DiagnosticsLog.log("CACHE", "download incomplete for " + videoId
                        + " (" + bytes + " bytes, spans missing)");
                finishCacheDownload(videoId, generation, false, bytes, "incomplete download");
                return;
            }
            synchronized (sCacheLock) {
                if (sCacheCancelled.contains(videoId)) {
                    FluteAudioCache.removeDownload(appCtx, videoId);
                    DiagnosticsLog.log("CACHE", "download discarded — removed while downloading " + videoId);
                    finishCacheDownload(videoId, generation, false, 0, "removed");
                    return;
                }
            }
            FluteAudioCache.recordDownload(appCtx, videoId, url, title, artist,
                    artworkUrl, durationMs, bytes);
            DiagnosticsLog.log("CACHE", "downloaded \"" + title + "\" (" + videoId
                    + ") " + bytes + " bytes");
            finishCacheDownload(videoId, generation, true, bytes, null);
        } catch (Throwable e) {
            if (!isCurrentCacheGeneration(videoId, generation)) return; // superseded attempt
            synchronized (sCacheLock) {
                if (sCachePaused.contains(videoId)) {
                    DiagnosticsLog.log("CACHE", "download paused " + videoId + " (spans kept)");
                    finishCachePaused(videoId);
                    return;
                }
            }
            String err = e.getMessage() == null ? "download failed" : e.getMessage();
            DiagnosticsLog.log("CACHE", "download FAILED for " + videoId + " ("
                    + e.getClass().getSimpleName() + ": " + err + ")");
            finishCacheDownload(videoId, generation, false, 0, err);
        } finally {
            if (cds != null) {
                try {
                    cds.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** Answer every requestId that joined this videoId's download.
     *  Generation-guarded (night hunt 2026-12-18): a superseded
     *  attempt must not remove or answer the current attempt's
     *  waiters. */
    private void finishCacheDownload(String videoId, int generation, boolean ok, long bytes, String error) {
        List<String> waiters;
        synchronized (sCacheLock) {
            if (sCacheGeneration.getOrDefault(videoId, 0) != generation) return;
            waiters = sCacheWaiters.remove(videoId);
            sCacheCancelled.remove(videoId);
        }
        if (waiters == null) return;
        for (String reqId : waiters) {
            sendCacheResult(reqId, videoId, "cache", ok, bytes, error);
        }
    }

    /** Answer waiters with action "paused" (row stays, not failed). */
    private void finishCachePaused(String videoId) {
        List<String> waiters;
        synchronized (sCacheLock) {
            waiters = sCacheWaiters.remove(videoId);
            sCachePaused.remove(videoId);
        }
        if (waiters == null) return;
        for (String reqId : waiters) sendCacheResult(reqId, videoId, "paused", true, 0, null);
    }

    /** Pause an in-flight (or queued/extracting) download. Spans stay
     *  on disk; resume is a fresh cacheTrack call. */
    @JavascriptInterface
    public void pauseCacheTrack(final String videoId, final String requestId) {
        if (videoId == null || videoId.isEmpty()) return;
        CacheWriter writer;
        List<String> waiters;
        synchronized (sCacheLock) {
            sCachePaused.add(videoId);
            // Night hunt 2026-12-18: pause supersedes the running
            // attempt. Bumping the generation makes its finish paths
            // silent, so a quick resume's waiters can never be
            // answered (or stolen) by the dying thread.
            bumpCacheGeneration(videoId);
            writer = sCacheWriters.get(videoId);
            waiters = sCacheWaiters.remove(videoId);
        }
        if (writer != null) {
            try { writer.cancel(); } catch (Exception ignored) {}
        }
        DiagnosticsLog.log("CACHE", "pause requested " + videoId + (waiters != null ? "" : " (not in flight)"));
        if (waiters != null) {
            for (String reqId : waiters) sendCacheResult(reqId, videoId, "paused", true, 0, null);
        } else {
            sendCacheResult(requestId, videoId, "paused", true, 0, null);
        }
    }

    /** The Downloads list: registry entries verified against the real
     *  spans, newest first. An entry whose spans were LRU-evicted (or
     *  deleted some other way) is PURGED from the registry and left
     *  out of the list, so Downloads never shows a song that cannot
     *  actually play offline. */
    @JavascriptInterface
    public void getCachedTracks(final String requestId) {
        sCacheQueryExecutor.execute(() -> getCachedTracksImpl(requestId));
    }

    private void getCachedTracksImpl(final String requestId) {
        final Context appCtx = appContext;
        try {
            JSONArray arr = new JSONArray();
            for (FluteAudioCache.DownloadEntry e : FluteAudioCache.getDownloads(appCtx)) {
                if (FluteAudioCache.isFullyCached(appCtx, e.videoId, e.bytes)) {
                    arr.put(e.toJson());
                } else {
                    // Night hunt 2026-12-18: never purge spans of a
                    // download that is in flight right now — the
                    // CacheWriter may be writing them this second
                    // (re-download after partial eviction). Leave
                    // the entry for the next list call.
                    boolean inFlight;
                    synchronized (sCacheLock) {
                        inFlight = sCacheWaiters.containsKey(e.videoId)
                                || sCacheWriters.containsKey(e.videoId);
                    }
                    if (inFlight) {
                        DiagnosticsLog.log("CACHE", "list: skipped purge for in-flight " + e.videoId);
                        continue;
                    }
                    FluteAudioCache.removeDownload(appCtx, e.videoId);
                    DiagnosticsLog.log("CACHE", "purged stale download " + e.videoId
                            + " (spans gone — evicted)");
                }
            }
            JSONObject out = new JSONObject();
            out.put("requestId", requestId);
            out.put("tracks", arr);
            callJs("window.__fluteNativeCacheListResult && window.__fluteNativeCacheListResult("
                    + jsString(out.toString()) + ")");
        } catch (Exception ignored) {}
    }

    /** Delete a download: its spans AND its registry entry (see
     *  FluteAudioCache.removeDownload). Answers action "removed". */
    @JavascriptInterface
    public void removeCachedTrack(final String videoId, final String requestId) {
        // Mark cancellation synchronously so an in-flight download
        // cannot re-record the song after this returns.
        if (videoId != null && !videoId.isEmpty()) {
            CacheWriter writer;
            List<String> waiters;
            synchronized (sCacheLock) {
                sCachePaused.remove(videoId);
                if (sCacheWaiters.containsKey(videoId)) {
                    sCacheCancelled.add(videoId);
                }
                // E61 (evening hunt Run 7): supersede the dying
                // attempt exactly like pause does. Without the
                // generation bump + waiter removal, a remove ->
                // immediate re-download joined the CANCELLED
                // attempt's waiter list (cacheTrack clears the
                // cancelled flag, then joins) and was answered
                // "removed"/failed by the dying thread instead of
                // downloading. Answer the old waiters now with the
                // same false/"removed" finishCacheDownload would
                // have sent; the cancelled flag stays set so a
                // download thread that already passed its
                // generation check still stops at its lock check
                // (a fresh cacheTrack clears it).
                bumpCacheGeneration(videoId);
                writer = sCacheWriters.get(videoId);
                waiters = sCacheWaiters.remove(videoId);
            }
            if (writer != null) {
                try { writer.cancel(); } catch (Exception ignored) {}
            }
            if (waiters != null) {
                for (String reqId : waiters) {
                    sendCacheResult(reqId, videoId, "cache", false, 0, "removed");
                }
            }
        }
        sCacheQueryExecutor.execute(() -> {
            if (videoId != null && !videoId.isEmpty()) {
                FluteAudioCache.removeDownload(appContext, videoId);
                DiagnosticsLog.log("CACHE", "removed download " + videoId);
            }
            sendCacheResult(requestId, videoId, "removed", true, 0, null);
        });
    }

    /** Is this song in Downloads AND fully on disk? "Cached" here
     *  means the registry entry exists and its spans verify — the
     *  same definition getCachedTracks uses, so the badge and the
     *  list can never disagree. A song merely half-streamed (spans
     *  but no registry entry) reports false: it is not a download
     *  yet, and playCachedTrack could not play it without a stored
     *  URL. Answers action "is-cached" with cached + bytes. */
    @JavascriptInterface
    public void isTrackCached(final String videoId, final String requestId) {
        sCacheQueryExecutor.execute(() -> isTrackCachedImpl(videoId, requestId));
    }

    private void isTrackCachedImpl(final String videoId, final String requestId) {
        boolean cached = false;
        long bytes = 0;
        if (videoId != null && !videoId.isEmpty()) {
            Context appCtx = appContext;
            FluteAudioCache.DownloadEntry e = FluteAudioCache.getDownload(appCtx, videoId);
            bytes = FluteAudioCache.getCachedBytes(appCtx, videoId);
            cached = e != null && FluteAudioCache.isFullyCached(appCtx, videoId, e.bytes);
        }
        try {
            JSONObject out = new JSONObject();
            out.put("requestId", requestId);
            out.put("videoId", videoId);
            out.put("action", "is-cached");
            out.put("ok", true);
            out.put("cached", cached);
            out.put("bytes", bytes);
            callJs("window.__fluteNativeCacheResult && window.__fluteNativeCacheResult("
                    + jsString(out.toString()) + ")");
        } catch (Exception ignored) {}
    }

    /** Play a downloaded song OFFLINE. NO NewPipe extraction — that
     *  needs network, which is the whole point: the registry holds
     *  the stream URL from download time, and the MediaItem's custom
     *  cache key (videoId, set in FlutePlaybackService.toMediaItem)
     *  makes CacheDataSource serve the bytes from disk without
     *  opening upstream. The stored URL is very likely EXPIRED by
     *  now — that does not matter: for a fully-cached key
     *  CacheDataSource never issues the upstream request, so the
     *  expired URL is never fetched (it is only the MediaItem's uri).
     *  If the entry is missing or its spans are incomplete, answer
     *  ok:false error "not-cached" (backend "Cache") and play
     *  nothing — the web falls back to streaming. Same
     *  currentNativeRequestId stale-check discipline as
     *  playNativeTrack, and the same ACTION_PLAY path via
     *  MainActivity.playNative (run on the UI thread: this method
     *  runs on a JS bridge thread, and ExoPlayer calls must be on
     *  the main thread). */
    @JavascriptInterface
    public void playCachedTrack(final String videoId, final String title, final String artist,
                                final String artworkUrl, final long durationMs,
                                final String requestId) {
        MainActivity a = activityRef.get();
        if (a == null) {
            sendCachedPlayResult(requestId, false, "not-cached");
            return;
        }
        final Context appCtx = a.getApplicationContext();
        FluteAudioCache.DownloadEntry entry = FluteAudioCache.getDownload(appCtx, videoId);
        if (entry == null || entry.url == null || entry.url.isEmpty()
                || !FluteAudioCache.isFullyCached(appCtx, videoId, entry.bytes)) {
            DiagnosticsLog.log("CACHE", "cached play refused for " + videoId
                    + " (not fully cached — web falls back to streaming)");
            sendCachedPlayResult(requestId, false, "not-cached");
            return;
        }
        currentNativeRequestId = requestId;
        FlutePlaybackService.noteExplicitPlayRequest(); // item 2, as playNativeTrack
        FlutePlaybackService.pauseForExplicitPlay(videoId);
        DiagnosticsLog.log("CACHE", "playing from cache \"" + title + "\" (" + videoId
                + ") — no extraction, stored URL may be expired, CacheDataSource serves disk");
        sendCachedPlayResult(requestId, true, null);
        final String storedUrl = entry.url;
        a.runOnUiThread(() -> {
            // A newer explicit play superseded this one while the
            // runnable was queued — do not blip the old song.
            if (requestId == null || !requestId.equals(currentNativeRequestId)) return;
            a.playNative(storedUrl, title, artist, artworkUrl,
                    durationMs, videoId);
        });
    }

    private void sendCachedPlayResult(String requestId, boolean ok, String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("requestId", requestId);
            out.put("ok", ok);
            out.put("backend", "Cache");
            if (error != null) out.put("error", error);
            callJs("window.__fluteNativePlayResult && window.__fluteNativePlayResult("
                    + jsString(out.toString()) + ")");
        } catch (Exception ignored) {}
    }

    /** Pre-resolve the next track's audio URL so ExoPlayer auto-advances.
     *  Silent on failure — the web side advances itself on
     *  __fluteNativeEnded when no next track was queued.
     *  v1.8.7: generation-guarded + cached — a stale extraction (the
     *  pointer moved on while it was running) is discarded instead
     *  of overwriting the next slot with the wrong track, and a
     *  recently-resolved URL skips the ~1s extraction entirely.
     *  v1.8.13: optional 6th arg — the web queue entry's instance id,
     *  threaded to the service so the MediaItem carries
     *  videoId#instanceId (stacked copies of one song stay distinct). */
    @JavascriptInterface
    public void setNativeNextTrack(final String videoId, final String title, final String artist,
                                   final String artworkUrl, final long durationMs, final String instanceId) {
        final long gen = nextGen.incrementAndGet();
        resolveAudioBg(videoId, result -> {
            if (gen != nextGen.get()) {
                DiagnosticsLog.log("ENGINE", "stale SET_NEXT discarded for \"" + videoId + "\"");
                return;
            }
            MainActivity a = activityRef.get();
            if (result.url != null && !result.url.isEmpty()) {
                // Audit: apply via appContext when the activity is
                // gone — background auto-advance needs the slot even
                // if the WebView/activity died during extraction.
                if (a != null) {
                    a.setNativeNext(result.url, title, artist, artworkUrl,
                            durationMs, videoId, result.userAgent, instanceId);
                } else {
                    FlutePlaybackService.startSetNext(appContext, result.url, title,
                            artist, artworkUrl, videoId, result.userAgent, instanceId);
                }
            } else {
                // Audit: resolve failed — clear the slot, or the
                // previous queue's next auto-advances at song end.
                if (a != null) a.clearNativeNext();
                else FlutePlaybackService.startClearNext(appContext);
            }
        });
    }

    /** v1.8.5: mirror of setNativeNextTrack for the PREVIOUS track —
     *  the [prev, current, next] window that makes Prev instant
     *  instead of a ~1s re-extract. v1.8.7: same generation guard +
     *  cache as setNativeNextTrack. v1.8.13: 6th arg instanceId, same
     *  as setNativeNextTrack. */
    @JavascriptInterface
    public void setNativePrevTrack(final String videoId, final String title, final String artist,
                                   final String artworkUrl, final long durationMs, final String instanceId) {
        final long gen = prevGen.incrementAndGet();
        resolveAudioBg(videoId, result -> {
            if (gen != prevGen.get()) {
                DiagnosticsLog.log("ENGINE", "stale SET_PREV discarded for \"" + videoId + "\"");
                return;
            }
            MainActivity a = activityRef.get();
            if (result.url != null && !result.url.isEmpty()) {
                // Audit: apply via appContext when the activity is
                // gone — background auto-advance needs the slot even
                // if the WebView/activity died during extraction.
                if (a != null) {
                    a.setNativePrev(result.url, title, artist, artworkUrl,
                            durationMs, videoId, result.userAgent, instanceId);
                } else {
                    FlutePlaybackService.startSetPrev(appContext, result.url, title,
                            artist, artworkUrl, videoId, result.userAgent, instanceId);
                }
            } else {
                if (a != null) a.clearNativePrev();
                else FlutePlaybackService.startClearPrev(appContext);
            }
        });
    }

    /** v1.8.7: mirror of setNativeNextTrack for the SECOND-next
     *  track — the [prev, current, next, next2] window. A rapid
     *  second Next tap seeks to an already-queued item instead of
     *  falling back to a full re-extract + ACTION_PLAY teardown. v1.8.13: 6th arg instanceId, same as setNativeNextTrack. */
    @JavascriptInterface
    public void setNativeNext2Track(final String videoId, final String title, final String artist,
                                    final String artworkUrl, final long durationMs, final String instanceId) {
        final long gen = next2Gen.incrementAndGet();
        resolveAudioBg(videoId, result -> {
            if (gen != next2Gen.get()) {
                DiagnosticsLog.log("ENGINE", "stale SET_NEXT2 discarded for \"" + videoId + "\"");
                return;
            }
            MainActivity a = activityRef.get();
            if (result.url != null && !result.url.isEmpty()) {
                // Audit: apply via appContext when the activity is
                // gone — background auto-advance needs the slot even
                // if the WebView/activity died during extraction.
                if (a != null) {
                    a.setNativeNext2(result.url, title, artist, artworkUrl,
                            durationMs, videoId, result.userAgent, instanceId);
                } else {
                    FlutePlaybackService.startSetNext2(appContext, result.url, title,
                            artist, artworkUrl, videoId, result.userAgent, instanceId);
                }
            } else {
                if (a != null) a.clearNativeNext2();
                else FlutePlaybackService.startClearNext2(appContext);
            }
        });
    }

    /** v1.8.5: drop the queued next / previous item (the track there
     *  was removed or reordered away on the web side). */
    @JavascriptInterface
    public void clearNativeNextTrack() {
        // Audit (2026-12-16): bump the generation — a neighbour
        // extraction still in flight used to land AFTER the clear
        // and re-add the removed track to the window.
        nextGen.incrementAndGet();
        MainActivity a = activityRef.get();
        if (a != null) a.clearNativeNext();
        else FlutePlaybackService.startClearNext(appContext);
    }

    @JavascriptInterface
    public void clearNativePrevTrack() {
        // Audit (2026-12-16): bump the generation — a neighbour
        // extraction still in flight used to land AFTER the clear
        // and re-add the removed track to the window.
        prevGen.incrementAndGet();
        MainActivity a = activityRef.get();
        if (a != null) a.clearNativePrev();
        else FlutePlaybackService.startClearPrev(appContext);
    }

    /** v1.8.7: drop the queued second-next item. */
    @JavascriptInterface
    public void clearNativeNext2Track() {
        // Audit (2026-12-16): bump the generation — a neighbour
        // extraction still in flight used to land AFTER the clear
        // and re-add the removed track to the window.
        next2Gen.incrementAndGet();
        MainActivity a = activityRef.get();
        if (a != null) a.clearNativeNext2();
        else FlutePlaybackService.startClearNext2(appContext);
    }

    /**
     * v1.8.14: NATIVE QUEUE OWNERSHIP — the web sends its full queue
     * + pointer here whenever the queue or the pointer changes.
     * Exposed as window.FluteNative.syncNativeQueue (MainActivity
     * registers this bridge under the name "FluteNative"). Payload
     * shape (contract): {"queue":[{"videoId","instanceId","title",
     * "artist","artworkUrl","durationMs"}],"index":n,
     * "positionMs":ms}. Runs on the JS bridge thread, so the store
     * is posted to the main thread — it must order against the
     * service's ACTION_PLAY index updates, which run there. Fire and
     * forget: the service logs the sync; the web reads the result
     * back through getNativeState.
     */
    @JavascriptInterface
    public void syncNativeQueue(final String json) {
        // Audit: queue sync must land even if the activity was
        // GC'd — background advance/refill reads this queue.
        mainHandler.post(() -> FlutePlaybackService.syncNativeQueue(appContext, json));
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
                out.put("instanceId", "");
                out.put("title", "");
                out.put("artist", "");
                out.put("artworkUrl", "");
                out.put("durationMs", 0);
                out.put("positionMs", 0);
                out.put("queue", new JSONArray());
                out.put("index", 0);
                callJs("window.__fluteNativeStateResult && window.__fluteNativeStateResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
            return;
        }
        a.runOnUiThread(() -> {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                // Night hunt (notification blink): in unified
                // web-engine mode (YT fallback/downloaded audio in
                // the WebView) getCurrentStateJson falls through
                // to the queue-only branch — playing:false,
                // loaded:false, position 0 — and the web's
                // unlock/boot adopt then flipped a PLAYING web
                // song to paused + native-owned and re-synced the
                // queue over the live card. Web owns playback in
                // this mode; there is nothing native to adopt.
                // Answer empty (adopt returns false, boot resume
                // still runs after a reload) and say why.
                if (FlutePlaybackService.isWebEngineActive()) {
                    out.put("playing", false);
                    out.put("loaded", false);
                    out.put("webEngine", true);
                    out.put("videoId", "");
                    out.put("instanceId", "");
                    out.put("title", "");
                    out.put("artist", "");
                    out.put("artworkUrl", "");
                    out.put("durationMs", 0);
                    out.put("positionMs", 0);
                    out.put("queue", new JSONArray());
                    out.put("index", 0);
                    callJs("window.__fluteNativeStateResult && window.__fluteNativeStateResult("
                            + jsString(out.toString()) + ")");
                    return;
                }
                JSONObject state = FlutePlaybackService.getCurrentStateJson();
                if (state != null) {
                    out.put("playing", state.optBoolean("playing", false));
                    out.put("loaded", state.optBoolean("loaded", true));
                    out.put("videoId", state.optString("videoId", ""));
                    out.put("instanceId", state.optString("instanceId", ""));
                    out.put("title", state.optString("title", ""));
                    out.put("artist", state.optString("artist", ""));
                    out.put("artworkUrl", state.optString("artworkUrl", ""));
                    out.put("durationMs", state.optLong("durationMs", 0));
                    out.put("positionMs", state.optLong("positionMs", 0));
                    // v1.8.14: sync-back — the full native queue +
                    // pointer, same shape as the sync payload. The
                    // web's sync-back branch engages on these two
                    // fields; without them the restored queue would
                    // never reach the web.
                    if (state.has("queue")) out.put("queue", state.optJSONArray("queue"));
                    out.put("index", state.optInt("index", 0));
                    // Stage 1 owner protocol echo: the service
                    // provides these and the web reads
                    // native.queueRevision as its next sync's base
                    // — dropping them here left baseNativeRevision
                    // stuck at 0, so every web sync looked
                    // stale-based to native. Pass through verbatim.
                    if (state.has("queueRevision")) out.put("queueRevision", state.optLong("queueRevision", 0));
                    if (state.has("queueOwnerStage")) out.put("queueOwnerStage", state.optString("queueOwnerStage", ""));
                    if (state.has("queueStage2Enabled")) out.put("queueStage2Enabled", state.optBoolean("queueStage2Enabled", false));
                    if (state.has("queueStage2Active")) out.put("queueStage2Active", state.optBoolean("queueStage2Active", false));
                    if (state.has("queueWebRevision")) out.put("queueWebRevision", state.optLong("queueWebRevision", 0));
                    out.put("supersededAtMs", state.optLong("supersededAtMs", 0));
                    out.put("supersededReason", state.optString("supersededReason", ""));
                } else {
                    out.put("playing", false);
                    out.put("videoId", "");
                    out.put("instanceId", "");
                    out.put("title", "");
                    out.put("artist", "");
                    out.put("artworkUrl", "");
                    out.put("durationMs", 0);
                    out.put("positionMs", 0);
                    out.put("queue", new JSONArray());
                    out.put("index", 0);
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
        // Evening hunt Run 6: web advance timeout is 1.2s — if this
        // runnable sat on a busy main thread past it, the web has
        // already fallen back to resolve-and-play; seeking now
        // would double-start (advance play + extraction ACTION_PLAY
        // restart/buffer). Answer false without seeking instead.
        final long advanceRequestedAtMs = System.currentTimeMillis();
        a.runOnUiThread(() -> {
            boolean ok = false;
            try {
                if (System.currentTimeMillis() - advanceRequestedAtMs <= 1100) {
                    ok = FlutePlaybackService.advanceToNextIfQueued(videoId);
                } else {
                    DiagnosticsLog.log("ENGINE", "advanceNativeNext answer too late (>1.1s main-thread queue) — not seeking, web fallback owns it");
                }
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
        // Evening hunt Run 6: web advance timeout is 1.2s — if this
        // runnable sat on a busy main thread past it, the web has
        // already fallen back to resolve-and-play; seeking now
        // would double-start (advance play + extraction ACTION_PLAY
        // restart/buffer). Answer false without seeking instead.
        final long advanceRequestedAtMs = System.currentTimeMillis();
        a.runOnUiThread(() -> {
            boolean ok = false;
            try {
                if (System.currentTimeMillis() - advanceRequestedAtMs <= 1100) {
                    ok = FlutePlaybackService.advanceToPreviousIfQueued(videoId);
                } else {
                    DiagnosticsLog.log("ENGINE", "advanceNativePrev answer too late (>1.1s main-thread queue) — not seeking, web fallback owns it");
                }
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
    //     tracks:[{title,artist,album,duration,artworkUrl}], coverImage,
    //     error}). "liked" has no public embed page and is rejected here — it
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
                        // v1.9.27: forward the playlist's own cover when
                        // the embed page had an og:image — the web side
                        // carries it into the Library playlist's coverImage.
                        if (data.has("coverImage")) {
                            out.put("coverImage", data.optString("coverImage"));
                        }
                        DiagnosticsLog.log("SPOTIFY", "link import OK: \"" + data.optString("name", "") + "\"");
                    }
                }
                callJs("window.__fluteSpotifyPlaylistResult && window.__fluteSpotifyPlaylistResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        }).start();
    }

    /** Volume for native (ExoPlayer) playback, 0..1. No-op in YT mode.
     *  Mix Song guard: while a mix is active the mix owns the main
     *  gain (duck under the second song), so a web repin of
     *  setVolumeNative(1) must not clobber it — the mix gain is
     *  re-applied instead. Checked inside the UI runnable, at
     *  execution time, so a repin queued just before mixStop /
     *  mixStart still lands on the right side of the transition.
     *  mixStop restores 1 itself. */
    @JavascriptInterface
    public void setVolumeNative(final float volume) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> {
            MixSongPlayer mix = MixSongPlayer.peek();
            if (mix != null && mix.isActive()) {
                a.setNativeVolume(mix.effectiveMainGain());
            } else {
                a.setNativeVolume(volume);
            }
        });
    }

    // ------------------------------------------------------------------
    // Mix Song (native only) — a second song over the main one.
    // All logic lives in MixSongPlayer (separate, deletable: this
    // block + that file + the guard above). The second player has
    // no MediaSession / notification / receiver and never requests
    // audio focus; the only main-player touch is its gain, applied
    // here through MainActivity.setNativeVolume and restored to 1
    // by mixStop / error / natural end. Queue, window, session,
    // notification and headphone paths are untouched.
    // ------------------------------------------------------------------

    private MixSongPlayer mixPlayer() {
        return MixSongPlayer.get(appContext, gain -> {
            MainActivity a = activityRef.get();
            if (a == null) return;
            // MixSongPlayer calls this on the main thread; only
            // hop if that ever changes, so gain ordering against
            // setVolumeNative posts stays FIFO.
            if (android.os.Looper.myLooper()
                    == android.os.Looper.getMainLooper()) {
                a.setNativeVolume(gain);
            } else {
                a.runOnUiThread(() -> a.setNativeVolume(gain));
            }
        });
    }

    @JavascriptInterface
    public void mixStart(String videoId, String title, String artist,
                         String artworkUrl) {
        mixPlayer().start(videoId, title, artist, artworkUrl);
    }

    @JavascriptInterface
    public void mixStop() {
        mixPlayer().stop();
    }

    @JavascriptInterface
    public void mixSetVolumes(float main01, float second01) {
        mixPlayer().setVolumes(main01, second01);
    }

    /** balance01: 0 = main only, 0.5 = both full, 1 = second only. */
    @JavascriptInterface
    public void mixSetCrossfade(float balance01) {
        mixPlayer().setCrossfade(balance01);
    }

    @JavascriptInterface
    public void mixSeekSecond(float sec) {
        mixPlayer().seekSecond(sec);
    }

    /** Loop segment startSec..endSec; endSec <= 0 = full track.
     *  Persists across mixStart until changed (0, 0 clears). */
    @JavascriptInterface
    public void mixSetSecondRange(float startSec, float endSec) {
        mixPlayer().setSecondRange(startSec, endSec);
    }

    @JavascriptInterface
    public void mixPauseSecond() {
        mixPlayer().pauseSecond();
    }

    @JavascriptInterface
    public void mixResumeSecond() {
        mixPlayer().resumeSecond();
    }

    /** JSON {active, playing, positionSec, durationSec, error}. */
    @JavascriptInterface
    public String mixStatus() {
        MixSongPlayer mix = MixSongPlayer.peek();
        return mix != null ? mix.statusJson()
                : MixSongPlayer.inactiveStatusJson();
    }

    /** Parallel Play (Settings toggle): ON = Flute neither
     *  requests audio focus nor pauses/ducks when YouTube, a
     *  browser or any other app plays — everything plays
     *  together. Persisted natively; applied to the live player
     *  immediately. Bridge runs off the main thread. */
    @JavascriptInterface
    public void setParallelPlay(final boolean on) {
        DiagnosticsLog.log("FOCUS", "bridge setParallelPlay: " + on);
        mainHandler.post(() -> FlutePlaybackService.setParallelPlay(appContext, on));
    }

    /** Persisted Parallel Play state, so Settings shows the
     *  native truth even if web storage was cleared. */
    @JavascriptInterface
    public boolean getParallelPlay() {
        return FlutePlaybackService.isParallelPlay(appContext);
    }

    /** Stage 2 full-queue timeline flag (separate checkpoint,
     *  default OFF, not live). Persisted natively; applies at
     *  player build, or immediately when the live player was
     *  built with the resolver factory. No UI toggle yet —
     *  bridge-only until Suryansh approves enabling it. */
    @JavascriptInterface
    public void setQueueOwnerStage2(final boolean on) {
        DiagnosticsLog.log("STATE", "bridge setQueueOwnerStage2: " + on);
        mainHandler.post(() ->
                FlutePlaybackService.setQueueOwnerStage2(appContext, on));
    }

    @JavascriptInterface
    public boolean getQueueOwnerStage2() {
        return FlutePlaybackService.isQueueOwnerStage2(appContext);
    }

    /** Half Volume toggle: persist + reapply live gains. */
    @JavascriptInterface
    public void setHalfVolume(final boolean on) {
        mainHandler.post(() -> {
            FlutePlaybackService.setHalfVolume(appContext, on);
            MainActivity a = activityRef.get();
            if (a != null) a.reapplyNativeVolume();
            MixSongPlayer mix = MixSongPlayer.peek();
            if (mix != null) mix.refreshGains();
        });
    }
    @JavascriptInterface
    public boolean getHalfVolume() {
        return FlutePlaybackService.isHalfVolume(appContext);
    }

    /** Half Volume ruler: level 10..50% while ON (50 = half).
     *  Persist + reapply live gains (main + Mix second song). */
    @JavascriptInterface
    public void setHalfVolumeLevel(final int percent) {
        mainHandler.post(() -> {
            FlutePlaybackService.setHalfVolumeLevel(appContext, percent);
            MainActivity a = activityRef.get();
            if (a != null) a.reapplyNativeVolume();
            MixSongPlayer mix = MixSongPlayer.peek();
            if (mix != null) mix.refreshGains();
        });
    }
    @JavascriptInterface
    public int getHalfVolumeLevel() {
        return FlutePlaybackService.getHalfVolumeLevel(appContext);
    }

    /** v1.8.29: Android system media volume (STREAM_MUSIC), like
     *  the hardware buttons — cover drag controls this now, not
     *  ExoPlayer gain. Percent 0..100. No FLAG_SHOW_UI: the web
     *  already flashes its own % pill, system UI would double it. */
    @JavascriptInterface
    public void setSystemVolume(final int percent) {
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    appContext.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) return;
            int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            int target = Math.round(Math.max(0, Math.min(100, percent)) / 100f * max);
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0);
        } catch (Throwable ignored) {
        }
    }

    /** Current system media volume as percent 0..100 (-1 unknown). */
    @JavascriptInterface
    public int getSystemVolumePercent() {
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    appContext.getSystemService(android.content.Context.AUDIO_SERVICE);
            if (am == null) return -1;
            int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
            if (max <= 0) return -1;
            int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
            return Math.round(cur * 100f / max);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** v1.8.9: repeat mode for native playback ('one' / 'two' /
     *  'off' / 'all' — 'one'/'two' set REPEAT_MODE_ONE ('two' adds
     *  the native double-tap Next/Prev rule, v1.8.33); 'all' is a
     *  web queue rule, the service never sees it as a repeat mode). Mirrors
     *  setVolumeNative: the bridge runs off the main thread, the
     *  service applies it there. No-op when the activity is gone. */
    @JavascriptInterface
    public void setRepeatMode(final String mode) {
        mainHandler.post(() -> FlutePlaybackService.setRepeatMode(mode));
    }

    /** Playback speed for native playback (0.5x–3x, player
     *  three-dots menu). The web persists the choice and re-sends
     *  it on mount / track change / play start; the service also
     *  persists it so a notification play after process death
     *  keeps the speed. Bridge runs off the main thread — the
     *  service applies it there. Older web builds never call this. */
    @JavascriptInterface
    public void setPlaybackSpeed(final float speed) {
        mainHandler.post(() -> FlutePlaybackService.setPlaybackSpeed(speed));
    }

    /** Playback speed as int milli-speed (500–3000 = 0.5x–3x).
     *  PRIMARY web leg (2026-12-17 user report: speed menu showed
     *  the pick, native songs stayed 1x). int is a proven bridge
     *  type here (setSystemVolume); a JS number into a Java float
     *  is the same conversion class that silently refused the
     *  fractional-duration long call. The web prefers this and
     *  only falls back to the float method above. Logged on
     *  receipt so diagnostics prove the call landed. */
    @JavascriptInterface
    public void setPlaybackSpeedMilli(final int milliSpeed) {
        DiagnosticsLog.log("STATE", "bridge setPlaybackSpeedMilli: " + milliSpeed);
        mainHandler.post(() -> FlutePlaybackService.setPlaybackSpeed(milliSpeed / 1000f));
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
    /** v1.8.15 (BUG 3): the DownloadManager id + version of a download
     *  still in flight, persisted at enqueue time. A dynamic receiver
     *  dies with the process, so without this record a download that
     *  finished while the app was dead could never be offered for
     *  install (see recoverPendingUpdateDownload). Cleared once the
     *  download reaches a terminal state in handleDownloadComplete. */
    private static final String KEY_PENDING_DOWNLOAD_ID = "pending_download_id";
    private static final String KEY_PENDING_VERSION = "pending_version_code";
    private static final String KEY_UPDATE_URL = "update_url";
    private static final String APK_FILE_NAME = "flute-latest.apk";
    private static final String FILE_PROVIDER_AUTHORITY = "com.flute.music.fileprovider";

    private long updateDownloadId = -1;
    private int pendingUpdateVersionCode = 0;
    private BroadcastReceiver updateDownloadReceiver = null;
    /** v1.8.26: stale-APK guard. The URL of the user-initiated update
     *  download + whether the one automatic fresh re-download has
     *  already been used, so a server file that is not actually
     *  newer can never loop download -> install -> fail. */
    private String updateDownloadUrl = null;
    private boolean updateRetryUsed = false;
    /** Audit: full validation (zip CRC over the whole APK) ran on
     *  the UI thread in installDownloadedApk and in the download
     *  receiver — seconds of jank/ANR risk on a multi-MB file.
     *  All validation now runs here; results post back. */
    private static final ExecutorService sUpdateExecutor =
            Executors.newSingleThreadExecutor();
    /** One update download at a time, across bridge instances
     *  (activity recreation made a fresh bridge that happily
     *  enqueued a second download onto the same file). */
    private static volatile boolean sUpdateDownloadInFlight = false;
    /** Download id already terminally handled (receiver + progress
     *  poll can both report completion; handle exactly once). */
    private static volatile long sHandledDownloadId = -1;
    /** Fingerprint of the file currently being validated in the
     *  background, so 500ms progress polls don't queue duplicates. */
    private static volatile String sValidationInFlight = null;
    private static final String KEY_VALIDATED_FINGERPRINT = "validated_fingerprint";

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
     *  the latest versionCode. v1.9.33: a downloaded file whose
     *  saved version is not newer than the running build is STALE
     *  (the user installed the update from the file manager and
     *  reopened the app, or the file is older than the app) — it is
     *  deleted here and the record cleared, so the update card can
     *  never offer Install for an update that is already done. */
    @JavascriptInterface
    public int getDownloadedApkVersionCode() {
        try {
            SharedPreferences prefs = appContext.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE);
            // Audit: while a download is pending the destination
            // file is PARTIAL. The old code archive-parsed it on
            // every 500ms progress poll and DELETED it when the
            // partial manifest didn't parse as newer — deleting the
            // file out from under DownloadManager mid-download.
            // Never touch the file until the download is terminal.
            if (prefs.getLong(KEY_PENDING_DOWNLOAD_ID, -1) >= 0) return 0;
            File f = downloadedApkFile(appContext);
            if (f == null || !f.exists()) return 0;
            // v1.8.26: trust the FILE, not the saved record. The old
            // code stored the versionCode version.json advertised,
            // so a stale flute-latest.apk downloaded before the
            // server file was swapped was recorded as the new
            // version and offered for install again and again
            // (2026-12-14: update kept "installing" the old APK).
            // Read the archive's real versionCode; anything not
            // newer than the running build is deleted on sight.
            int actual = apkArchiveVersionCode(appContext, f);
            if (actual <= BuildConfig.VERSION_CODE) {
                deleteDownloadedApk(appContext);
                return 0;
            }
            // Audit: version alone is not validity — a truncated
            // file can parse its manifest. Only offer Install for a
            // file whose full validation (package/version/cert/zip
            // CRC) passed for THIS exact file (fingerprint). An
            // unvalidated file (recovered after process death, or
            // from an older APK) validates in the background and
            // reports "downloaded" when it passes; a corrupt one is
            // deleted silently so the card offers a fresh download.
            if (!isFingerprintValidated(prefs, f, actual)) {
                validateDownloadedFileAsync(f, actual);
                return 0;
            }
            if (prefs.getInt(KEY_DOWNLOADED_VERSION, 0) != actual) {
                prefs.edit().putInt(KEY_DOWNLOADED_VERSION, actual).apply();
            }
            return actual;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static String apkFingerprint(File f, int versionCode) {
        return versionCode + ":" + f.length() + ":" + f.lastModified();
    }

    private boolean isFingerprintValidated(SharedPreferences prefs, File f, int actual) {
        return apkFingerprint(f, actual).equals(
                prefs.getString(KEY_VALIDATED_FINGERPRINT, null));
    }

    private void markValidated(Context ctx, File f, int actual) {
        try {
            ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_VALIDATED_FINGERPRINT, apkFingerprint(f, actual))
                    .putInt(KEY_DOWNLOADED_VERSION, actual).apply();
        } catch (Exception ignored) {
        }
    }

    /** Background full-validation of an already-downloaded file.
     *  Success: record + tell the web Install is ready. Failure:
     *  delete (only if the file is still the one we validated). */
    private void validateDownloadedFileAsync(final File f, final int actual) {
        final String fp = apkFingerprint(f, actual);
        if (fp.equals(sValidationInFlight)) return;
        sValidationInFlight = fp;
        sUpdateExecutor.execute(() -> {
            try {
                if (isValidUpdateApk(appContext, f)) {
                    markValidated(appContext, f, actual);
                    sendUpdateResult("downloaded", null);
                } else if (f.exists() && fp.equals(apkFingerprint(f, actual))) {
                    DiagnosticsLog.log("UPDATE", "downloaded APK failed full validation — deleted");
                    deleteDownloadedApk(appContext);
                }
            } finally {
                if (fp.equals(sValidationInFlight)) sValidationInFlight = null;
            }
        });
    }

    /** Real versionCode inside an APK file, or 0 when the file is
     *  unreadable / not an APK / a different package. */
    @SuppressWarnings("deprecation")
    private int apkArchiveVersionCode(Context ctx, File apk) {
        try {
            if (apk == null || !apk.exists()) return 0;
            PackageInfo info = ctx.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (info == null || !ctx.getPackageName().equals(info.packageName)) return 0;
            long code = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? info.getLongVersionCode() : info.versionCode;
            return code > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) code;
        } catch (Exception ignored) {
            return 0;
        }
    }

    /** Full pre-install validation. Archive-manifest parsing alone
     *  is NOT enough: a truncated/corrupt download can still parse
     *  its manifest (so the version guard passes) while the system
     *  installer rejects the package with a bare "App not
     *  installed." (2026-12-16, 1.8.32 banner). Verify: package +
     *  newer version, signing cert matches the installed app, and
     *  every zip entry actually reads (CRC) — a partial file fails
     *  here, where we can delete + re-download, instead of in the
     *  installer, where the user gets a dead end. */
    @SuppressWarnings("deprecation")
    private boolean isValidUpdateApk(Context ctx, File apk) {
        try {
            if (apk == null || !apk.exists() || apk.length() < 100_000) return false;
            if (apkArchiveVersionCode(ctx, apk) <= BuildConfig.VERSION_CODE) return false;
            PackageManager pm = ctx.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            PackageInfo installed = pm.getPackageInfo(ctx.getPackageName(), flags);
            if (archive == null) return false;
            Set<String> archiveCerts = certDigests(archive);
            Set<String> installedCerts = certDigests(installed);
            if (archiveCerts.isEmpty() || installedCerts.isEmpty()) return false;
            boolean certMatch = false;
            for (String d : archiveCerts) if (installedCerts.contains(d)) certMatch = true;
            if (!certMatch) return false;
            try (ZipFile zip = new ZipFile(apk)) {
                if (zip.getEntry("AndroidManifest.xml") == null
                        || zip.getEntry("classes.dex") == null) return false;
                byte[] buf = new byte[64 * 1024];
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry e = entries.nextElement();
                    if (e.isDirectory()) continue;
                    try (InputStream in = zip.getInputStream(e)) {
                        if (in == null) return false;
                        while (in.read(buf) != -1) { /* CRC checked by ZipFile */ }
                    }
                }
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private Set<String> certDigests(PackageInfo info) {
        Set<String> out = new HashSet<>();
        try {
            java.util.List<Signature> all = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    && info.signingInfo != null) {
                // Audit: contents-signers only rejected a valid
                // update after a signing-cert rotation (archive =
                // new cert, installed = old cert). The history
                // carries the lineage; the installer still enforces
                // the real rules.
                Signature[] history = info.signingInfo.getSigningCertificateHistory();
                if (history != null) java.util.Collections.addAll(all, history);
                Signature[] contents = info.signingInfo.getApkContentsSigners();
                if (contents != null) java.util.Collections.addAll(all, contents);
            }
            if (all.isEmpty() && info.signatures != null) {
                java.util.Collections.addAll(all, info.signatures);
            }
            if (all.isEmpty()) return out;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Signature s : all) {
                byte[] digest = md.digest(s.toByteArray());
                StringBuilder hex = new StringBuilder();
                for (byte b : digest) hex.append(String.format(Locale.US, "%02x", b));
                out.add(hex.toString());
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Delete the downloaded update file (and any DownloadManager
     *  numbered variants like flute-latest-1.apk left by an enqueue
     *  onto an existing destination) + its saved version record. */
    private void deleteDownloadedApk(Context ctx) {
        try {
            File f = downloadedApkFile(ctx);
            if (f != null) {
                f.delete();
                File dir = f.getParentFile();
                File[] siblings = dir == null ? null : dir.listFiles(
                        (d, name) -> name.startsWith("flute-latest") && name.endsWith(".apk"));
                if (siblings != null) {
                    for (File s : siblings) s.delete();
                }
            }
            ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_DOWNLOADED_VERSION)
                    .remove(KEY_VALIDATED_FINGERPRINT).apply();
        } catch (Exception ignored) {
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
        if (versionCode > 0 && versionCode <= BuildConfig.VERSION_CODE) {
            sendUpdateResult("failed", "That update is not newer than the installed app.");
            return;
        }
        if (sUpdateDownloadInFlight) {
            // Double-tap / recreated bridge: a second enqueue
            // deleted the file under the first download and the
            // receiver id was overwritten, losing completion.
            // If the recorded download is actually terminal (lost
            // receiver), handle it now instead of wedging forever.
            long pendingId = appContext.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                    .getLong(KEY_PENDING_DOWNLOAD_ID, -1);
            int st = pendingId >= 0 ? downloadStatus(pendingId) : -1;
            if (st == DownloadManager.STATUS_SUCCESSFUL
                    || st == DownloadManager.STATUS_FAILED) {
                handleDownloadComplete(appContext, pendingId);
            } else if (pendingId < 0) {
                sUpdateDownloadInFlight = false;
            } else {
                sendUpdateResult("downloading", null);
                return;
            }
            if (sUpdateDownloadInFlight) {
                sendUpdateResult("downloading", null);
                return;
            }
        }
        MainActivity a = activityRef.get();
        if (a == null) {
            sendUpdateResult("failed", "Flute is not running.");
            return;
        }
        pendingUpdateVersionCode = versionCode;
        updateDownloadUrl = url;
        updateRetryUsed = false;
        a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_UPDATE_URL, url).apply();
        a.runOnUiThread(() -> startApkDownload(a, url));
    }

    private int downloadStatus(long id) {
        try {
            DownloadManager dm = (DownloadManager) appContext.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return -1;
            Cursor cursor = dm.query(new DownloadManager.Query().setFilterById(id));
            if (cursor == null) return -1;
            try {
                if (!cursor.moveToFirst()) return -1;
                return cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
            } finally {
                cursor.close();
            }
        } catch (Exception ignored) {
            return -1;
        }
    }

    private boolean canInstallPackages(Context ctx) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || ctx.getPackageManager().canRequestPackageInstalls();
    }

    private void openInstallPermissionSettings(Context ctx) {
        try {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.getPackageName()));
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(settings);
        } catch (Exception ignored) {
        }
    }

    private void startApkDownload(Context a, String url) {
        // Android 8+ (API 26): the per-source "Install unknown apps"
        // toggle gates every install. canRequestPackageInstalls() is
        // API 26+ so the SDK check is required (minSdk is 24).
        if (!canInstallPackages(a)) {
            sUpdateDownloadInFlight = false;
            sendUpdateResult("needs-permission", null);
            // Settings screen may fail to open — the web already
            // shows the one-line explanation; the user can retry.
            openInstallPermissionSettings(a);
            return;
        }
        try {
            DownloadManager dm = (DownloadManager) a.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                sendUpdateResult("failed", "Downloads are unavailable on this device.");
                return;
            }
            // v1.8.26: never download onto a stale file. An existing
            // flute-latest.apk (downloaded before the server swap)
            // made DownloadManager write a numbered variant while
            // the installer kept opening the OLD file at the
            // expected path. Delete first, and cache-bust the URL
            // with the target version + timestamp so no HTTP/CDN
            // cache can serve the previous APK either.
            deleteDownloadedApk(a);
            String bust = (url.contains("?") ? "&" : "?")
                    + "v=" + pendingUpdateVersionCode + "&t=" + System.currentTimeMillis();
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url + bust));
            req.setTitle("Flute update");
            req.setDescription("Downloading the latest Flute");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalFilesDir(a, Environment.DIRECTORY_DOWNLOADS, APK_FILE_NAME);
            req.setMimeType("application/vnd.android.package-archive");
            updateDownloadId = dm.enqueue(req);
            sUpdateDownloadInFlight = true;
            // v1.8.15 (BUG 3): persist the id + version BEFORE the
            // download can outlive us. The dynamic receiver below dies
            // with the process (swipe-away, low-memory kill); only
            // this record lets the next launch find the finished file
            // and offer Install instead of a second download.
            a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                    .putLong(KEY_PENDING_DOWNLOAD_ID, updateDownloadId)
                    .putInt(KEY_PENDING_VERSION, pendingUpdateVersionCode).apply();
            registerUpdateReceiver(a.getApplicationContext());
            sendUpdateResult("downloading", null);
        } catch (Exception e) {
            sUpdateDownloadInFlight = false;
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
        // Exactly once per download id: the receiver, the progress
        // poll and a re-tap can all report the same completion.
        synchronized (FluteBridge.class) {
            if (id == sHandledDownloadId) return;
            sHandledDownloadId = id;
        }
        try {
            DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                sUpdateDownloadInFlight = false;
                sendUpdateResult("failed", "Downloads are unavailable on this device.");
                return;
            }
            DownloadManager.Query query = new DownloadManager.Query().setFilterById(id);
            Cursor cursor = dm.query(query);
            int status = DownloadManager.STATUS_FAILED;
            long totalBytes = -1;
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                        totalBytes = cursor.getLong(cursor.getColumnIndexOrThrow(
                                DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                    }
                } finally {
                    cursor.close();
                }
            }
            if (status != DownloadManager.STATUS_SUCCESSFUL) {
                // Terminal state (failed / cancelled) — drop the
                // pending record so a later launch does not try to
                // recover a download that will never finish.
                sUpdateDownloadInFlight = false;
                ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                        .remove(KEY_PENDING_DOWNLOAD_ID)
                        .remove(KEY_PENDING_VERSION).apply();
                sendUpdateResult("failed", "The download did not finish. Check your connection and try again.");
                return;
            }
            // Full validation off the main thread (zip CRC over the
            // whole APK used to run in the receiver's onReceive).
            final long total = totalBytes;
            sUpdateExecutor.execute(() -> finishDownloadValidation(ctx, total));
        } catch (Exception e) {
            sUpdateDownloadInFlight = false;
            sendUpdateResult("failed", e.getMessage() == null ? "Download failed." : e.getMessage());
        }
    }

    /** Worker-thread half of handleDownloadComplete: verify the
     *  downloaded FILE (length vs DownloadManager total, package,
     *  newer version, cert, every zip entry CRC) before recording
     *  or installing anything. The advertised versionCode is not
     *  proof — the server file may not have been swapped yet when
     *  version.json went live (2026-12-14 stale install). */
    private void finishDownloadValidation(Context ctx, long totalBytes) {
        try {
            int actual = apkArchiveVersionCode(ctx, downloadedApkFile(ctx));
            File downloaded = downloadedApkFile(ctx);
            boolean sizeOk = totalBytes <= 0
                    || (downloaded != null && downloaded.length() == totalBytes);
            if (!sizeOk || !isValidUpdateApk(ctx, downloaded)) {
                deleteDownloadedApk(ctx);
                ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                        .remove(KEY_PENDING_DOWNLOAD_ID)
                        .remove(KEY_PENDING_VERSION).apply();
                sUpdateDownloadInFlight = false;
                String url = updateDownloadUrl != null ? updateDownloadUrl
                        : ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                                .getString(KEY_UPDATE_URL, null);
                if (!updateRetryUsed && url != null) {
                    // One automatic fresh re-download (new cache-bust
                    // timestamp) in case a cache served the old file.
                    // Audit: via appContext — the old code required a
                    // live activity, so a corrupt download completing
                    // in the background (or after process-death
                    // recovery, where the URL was never restored)
                    // never retried.
                    updateRetryUsed = true;
                    updateDownloadUrl = url;
                    mainHandler.post(() -> startApkDownload(appContext, url));
                    return;
                }
                sendUpdateResult("failed",
                        "The downloaded update was incomplete, so it was deleted. Tap Download & install to try again.");
                return;
            }
            // Remember the file's REAL version + validation
            // fingerprint, so a later boot can offer "Install"
            // without re-downloading or re-validating. Clear the
            // pending record too — this download is done.
            sUpdateDownloadInFlight = false;
            ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_PENDING_DOWNLOAD_ID)
                    .remove(KEY_PENDING_VERSION).apply();
            markValidated(ctx, downloaded, actual);
            // Fire the installer only when the app is in the
            // foreground and the unknown-sources toggle is still on.
            // From the background Android 10+ SILENTLY drops
            // startActivity() — no exception — so reporting
            // "installing" there left the web on "Opening
            // installer…" with no way back. Report "downloaded"
            // instead: the card then offers Install, a foreground
            // gesture that always works (and prompts for the toggle
            // if it was revoked mid-download).
            if (!isAppInForeground(ctx) || !canInstallPackages(ctx)) {
                sendUpdateResult("downloaded", null);
                return;
            }
            if (!fireInstallIntent(ctx)) {
                sendUpdateResult("downloaded", null);
            } else {
                sendUpdateResult("installing", null);
            }
        } catch (Exception e) {
            sUpdateDownloadInFlight = false;
            sendUpdateResult("failed", e.getMessage() == null ? "Download failed." : e.getMessage());
        }
    }

    /** Fire the system installer for an already-downloaded update
     *  (the "Install" button — a foreground user gesture). */
    @JavascriptInterface
    public void installDownloadedApk() {
        // Full validation on the worker thread — it used to run
        // the whole zip CRC on the UI thread (jank/ANR risk).
        sUpdateExecutor.execute(() -> {
            File apk = downloadedApkFile(appContext);
            if (apk == null || !apk.exists()) {
                // Old APKs (<=1.8.30) could delete the partial file
                // via progress poll; never dead-end: re-download fresh
                // from stored URL automatically.
                String url = appContext.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                        .getString(KEY_UPDATE_URL, null);
                DiagnosticsLog.log("UPDATE", "install tapped but downloaded APK missing — auto re-download");
                if (url != null && !sUpdateDownloadInFlight) {
                    updateDownloadUrl = url;
                    sendUpdateResult("downloading", null);
                    mainHandler.post(() -> startApkDownload(appContext, url));
                } else {
                    sendUpdateResult("failed", "The downloaded update is gone. Tap Install now to download it again.");
                }
                return;
            }
            if (!isValidUpdateApk(appContext, apk)) {
                // Corrupt/truncated/wrong-signed file: never hand it
                // to the installer ("App not installed." dead end).
                // Delete and re-download fresh once from the stored
                // URL; only if that is impossible, say so clearly.
                int wanted = appContext.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                        .getInt(KEY_DOWNLOADED_VERSION, 0);
                String url = appContext.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                        .getString(KEY_UPDATE_URL, null);
                deleteDownloadedApk(appContext);
                if (url != null && wanted > BuildConfig.VERSION_CODE
                        && !sUpdateDownloadInFlight) {
                    pendingUpdateVersionCode = wanted;
                    updateDownloadUrl = url;
                    updateRetryUsed = true;
                    sendUpdateResult("downloading", null);
                    mainHandler.post(() -> startApkDownload(appContext, url));
                } else {
                    sendUpdateResult("failed",
                            "That downloaded file was incomplete, so it was deleted. Tap Download & install to get the update fresh.");
                }
                return;
            }
            markValidated(appContext, apk, apkArchiveVersionCode(appContext, apk));
            // Audit: the unknown-sources toggle can be revoked
            // after download; firing anyway got a silent system
            // block. Prompt for it like the download path does.
            if (!canInstallPackages(appContext)) {
                sendUpdateResult("needs-permission", null);
                openInstallPermissionSettings(appContext);
                return;
            }
            if (!fireInstallIntent(appContext)) {
                sendUpdateResult("failed", "The installer didn't open. Tap Install again.");
            } else {
                sendUpdateResult("installing", null);
            }
        });
    }

    /** v1.9.32 — live download progress for the web's progress bar.
     *  DownloadManager reports bytes downloaded so far + total size;
     *  the web polls this every 500ms while downloading so the user
     *  sees a real moving line instead of a stuck "Downloading…".
     *  JSON: {"status":"downloading|downloaded|failed|none",
     *  "downloadedBytes":N,"totalBytes":M}. "none" = no download was
     *  ever started (or its record is gone) and no file is on disk —
     *  the web treats a persistent "none" while downloading as a
     *  died-without-a-callback download and offers a retry instead
     *  of hanging. Never throws. */
    @JavascriptInterface
    public String getUpdateDownloadProgress() {
        try {
            MainActivity a = activityRef.get();
            if (a == null) return "{\"status\":\"none\"}";
            if (getDownloadedApkVersionCode() > 0) {
                File f = downloadedApkFile(a);
                long total = f != null && f.exists() ? f.length() : 0;
                return "{\"status\":\"downloaded\",\"downloadedBytes\":" + total
                        + ",\"totalBytes\":" + total + "}";
            }
            SharedPreferences prefs = a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE);
            long id = prefs.getLong(KEY_PENDING_DOWNLOAD_ID, -1);
            if (id < 0) return "{\"status\":\"none\"}";
            DownloadManager dm = (DownloadManager) a.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return "{\"status\":\"failed\"}";
            Cursor cursor = dm.query(new DownloadManager.Query().setFilterById(id));
            if (cursor == null) return "{\"status\":\"failed\"}";
            try {
                if (!cursor.moveToFirst()) return "{\"status\":\"failed\"}";
                int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                if (status == DownloadManager.STATUS_FAILED) {
                    // Audit: if the completion receiver was lost,
                    // nothing cleared the pending record and every
                    // later tap wedged on "downloading". Handle the
                    // terminal state here too (deduped by id).
                    handleDownloadComplete(appContext, id);
                    return "{\"status\":\"failed\"}";
                }
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    handleDownloadComplete(appContext, id);
                    return "{\"status\":\"downloaded\",\"downloadedBytes\":0,\"totalBytes\":0}";
                }
                long downloaded = cursor.getLong(cursor.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                long total = cursor.getLong(cursor.getColumnIndexOrThrow(
                        DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                return "{\"status\":\"downloading\",\"downloadedBytes\":" + downloaded
                        + ",\"totalBytes\":" + total + "}";
            } finally {
                cursor.close();
            }
        } catch (Exception ignored) {
            return "{\"status\":\"none\"}";
        }
    }

    /** ACTION_VIEW + FileProvider URI: the system installer opens
     *  and verifies the APK itself — a build signed with a different
     *  key is refused by Android, not by us. Returns false when the
     *  file is missing or the launch was refused. */
    @SuppressWarnings("deprecation")
    private boolean fireInstallIntent(Context ctx) {
        try {
            File apk = downloadedApkFile(ctx);
            if (apk == null || !apk.exists()) return false;
            Uri uri = FileProvider.getUriForFile(ctx, FILE_PROVIDER_AUTHORITY, apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            // v1.8.15 (BUG 3): Android 11+ package visibility — without
            // the <queries> entry for this intent in the manifest the
            // system installer is invisible to Flute, so startActivity
            // throws ActivityNotFoundException on API 30+ (the user's
            // phone). Check resolution first and fail as "not fired":
            // the caller then reports "downloaded" and the card offers
            // Install, instead of the old silent loss. With the
            // <queries> entry this resolves on every installer.
            if (intent.resolveActivity(ctx.getPackageManager()) == null) return false;
            ctx.startActivity(intent);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** True only while our process has a resumed, visible activity.
     *  A foreground service alone (music playing with the screen
     *  locked) does NOT count — Android 10+ blocks activity launches
     *  from that state just the same. Used by handleDownloadComplete
     *  so a backgrounded completion never reports a phantom
     *  "installing". */
    private static boolean isAppInForeground(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return false;
            int pid = android.os.Process.myPid();
            for (ActivityManager.RunningAppProcessInfo p : procs) {
                if (p.pid == pid) {
                    return p.importance
                            == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** v1.8.15 (BUG 3): recover a download that outlived the process.
     *  Runs from the constructor (every cold start). If the persisted
     *  download finished while we were dead, record its version so the
     *  web offers Install; if it failed, drop the record; if it is
     *  still running, re-arm the completion receiver for that id —
     *  the old receiver died with the process and the broadcast would
     *  otherwise go nowhere. */
    private void recoverPendingUpdateDownload(MainActivity a) {
        try {
            SharedPreferences prefs = a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE);
            long id = prefs.getLong(KEY_PENDING_DOWNLOAD_ID, -1);
            int version = prefs.getInt(KEY_PENDING_VERSION, 0);
            if (id < 0) return;
            DownloadManager dm = (DownloadManager) a.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return;
            Cursor cursor = dm.query(new DownloadManager.Query().setFilterById(id));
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
            // Audit: restore the URL too — without it a corrupt
            // recovered download could not auto-retry.
            updateDownloadUrl = prefs.getString(KEY_UPDATE_URL, null);
            SharedPreferences.Editor ed = prefs.edit();
            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                ed.remove(KEY_PENDING_DOWNLOAD_ID).remove(KEY_PENDING_VERSION).apply();
                // Audit: recovery used to record the version on
                // manifest-parse alone, offering Install for a
                // truncated file. Full-validate in the background;
                // getDownloadedApkVersionCode also gates on the
                // validation fingerprint.
                int actual = apkArchiveVersionCode(a, downloadedApkFile(a));
                File f = downloadedApkFile(a);
                if (actual > BuildConfig.VERSION_CODE && f != null && f.exists()) {
                    if (isFingerprintValidated(prefs, f, actual)) {
                        ed.putInt(KEY_DOWNLOADED_VERSION, actual).apply();
                    } else {
                        validateDownloadedFileAsync(f, actual);
                    }
                } else {
                    deleteDownloadedApk(a);
                }
            } else if (status == DownloadManager.STATUS_FAILED) {
                ed.remove(KEY_PENDING_DOWNLOAD_ID).remove(KEY_PENDING_VERSION).apply();
            } else {
                // Still running / pending / paused — re-arm the
                // receiver for this id (the old one died with the
                // process) so completion still fires the installer.
                updateDownloadId = id;
                pendingUpdateVersionCode = version;
                sUpdateDownloadInFlight = true;
                registerUpdateReceiver(a.getApplicationContext());
            }
        } catch (Exception ignored) {
            // A failed recovery must never block launch; the user can
            // just tap Download again.
        }
    }

    /** MainActivity.onStart nudge: if an update APK is downloaded but
     *  the install never fired (backgrounded completion, or the user
     *  cancelled the installer and came back), tell the web the file
     *  is ready so the card offers Install again instead of sitting
     *  on "Opening installer…" with a disabled button. No-op unless a
     *  downloaded version newer than the installed one is on disk. */
    void notifyDownloadedUpdateIfReady() {
        try {
            MainActivity a = activityRef.get();
            if (a == null) return;
            if (getDownloadedApkVersionCode() <= BuildConfig.VERSION_CODE) return;
            sendUpdateResult("downloaded", null);
        } catch (Exception ignored) {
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
        // Audit fix (item 9): pause (incl. web sleep timer)
        // cancels a pending extraction — its callback must not
        // start playback after the pause. Service ACTION_PAUSE
        // cancels the native-advance side.
        currentNativeRequestId = null;
        MainActivity a = activityRef.get();
        if (a != null) a.runOnUiThread(a::pauseNative);
        else FlutePlaybackService.startPause(appContext);
    }

    /** Tap-silence pause (2026-12-17 Love You Right 45s bug):
     *  the web pauses the OLD song the instant a new song is
     *  tapped, then starts the new extraction. Routing that
     *  through pause() -> ACTION_PAUSE -> cancelPendingLoad
     *  stamped explicitPlaySuperseded AFTER the new extraction
     *  had started (intent processed late on a busy main
     *  thread), so the tapped song's own extraction was
     *  discarded as "superseded by pause/next" and the UI sat
     *  loading until the 45s watchdog. This pauses the player
     *  directly: no request-id clear, no superseded stamp, no
     *  pending-load cancel. A real user pause still uses
     *  pause() and still wins. */
    @JavascriptInterface
    public void pauseForTap() {
        FlutePlaybackService.pauseForTapSilence();
    }

    @JavascriptInterface
    public void resume() {
        MainActivity a = activityRef.get();
        if (a != null) a.runOnUiThread(a::resumeNative);
        else FlutePlaybackService.startResume(appContext);
    }

    /** v1.9.46: web syncs notification heart colour (red when the
     *  current song is liked / in its source playlist). */
    @JavascriptInterface
    public void setNotificationLiked(final boolean liked) {
        // Audit: heart sync dropped when activity GC'd left the
        // notification heart stale for the next song.
        mainHandler.post(() -> FlutePlaybackService.setNotificationHeartRed(appContext, liked));
    }

    /** v1.9.47: web syncs the full hearted videoId set (Liked ∪
     *  source playlist) so native can show filled/outline for the
     *  current song even with the WebView dead / after restart. */
    @JavascriptInterface
    public void setNotificationHeartedIds(final String json) {
        mainHandler.post(() -> FlutePlaybackService.setNotificationHeartedIds(appContext, json));
    }

    @JavascriptInterface
    public void seekTo(long positionMs) {
        MainActivity a = activityRef.get();
        if (a != null) a.runOnUiThread(() -> a.seekNative(positionMs));
        else FlutePlaybackService.startSeek(appContext, positionMs);
    }

    @JavascriptInterface
    public void stop() {
        currentNativeRequestId = null; // item 9, as pause()
        MainActivity a = activityRef.get();
        if (a != null) a.runOnUiThread(a::stopNative);
        else FlutePlaybackService.startStop(appContext);
    }

    /**
     * A downloaded song is playing in the WebView (ExoPlayer cannot read
     * IndexedDB blob: URLs). Hold a foreground service open so the process
     * — and the WebView audio — survives the lock screen.
     */
    @JavascriptInterface
    public void keepAliveStart(String title, String artist) {
        DiagnosticsLog.log("NOTIFY", "keepAliveStart \"" + title
                + "\" (YT engine, unified card)");
        MainActivity a = activityRef.get();
        if (a != null) a.runOnUiThread(() -> a.keepAliveStart(title, artist));
        else FlutePlaybackService.startWebEngine(
                appContext, title, artist, "", 0);
    }

    /** v1.4: artwork + duration so the media card shows the cover. */
    @JavascriptInterface
    public void keepAliveStart(String title, String artist, String artworkUrl, long durationMs) {
        DiagnosticsLog.log("NOTIFY", "keepAliveStart \"" + title
                + "\" (YT engine, unified card)");
        MainActivity a = activityRef.get();
        if (a != null) {
            a.runOnUiThread(() -> a.keepAliveStart(
                    title, artist, artworkUrl, durationMs));
        } else {
            FlutePlaybackService.startWebEngine(
                    appContext, title, artist, artworkUrl, durationMs);
        }
    }

    /** v1.4: pause (false) / resume (true) without killing the service,
     *  so the media card stays up while paused. */
    @JavascriptInterface
    public void keepAliveState(boolean playing) {
        // Item 9: a keep-alive pause is still a pause — cancel a
        // pending native extraction (sleep timer on YT engine).
        if (!playing) currentNativeRequestId = null;
        DiagnosticsLog.log("NOTIFY", "keepAliveState " + (playing ? "PLAYING" : "paused"));
        MainActivity a = activityRef.get();
        if (a != null) a.runOnUiThread(() -> a.keepAliveState(playing));
        else FlutePlaybackService.startWebEngineState(appContext, playing);
    }

    @JavascriptInterface
    public void keepAliveStop() {
        DiagnosticsLog.log("NOTIFY", "keepAliveStop");
        MainActivity a = activityRef.get();
        if (a != null) a.runOnUiThread(a::keepAliveStop);
        else FlutePlaybackService.startWebEngineStop(appContext);
    }
}
