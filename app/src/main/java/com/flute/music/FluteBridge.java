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
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.Settings;
import android.webkit.JavascriptInterface;

import androidx.core.content.FileProvider;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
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
import java.util.concurrent.atomic.AtomicBoolean;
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
        // PoToken (2026-12-22): sirf context save hota hai, hidden
        // WebView pehli player request par banta hai.
        FlutePoTokenManager.initialize(this.appContext);
        // Data audit backup hooks (asal init FluteApplication
        // me hai; ye idempotent hain, baseline reset nahi hota).
        try { FluteDataUsage.init(this.appContext); } catch (Throwable ignored) {}
        try { InnerTubeClient.initContext(this.appContext); } catch (Throwable ignored) {}
        try { FluteStreamResolver.initContext(this.appContext); } catch (Throwable ignored) {}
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

    /** 40-audit bridge: JS numbers are doubles; a fractional
     *  durationMs into a Java long parameter makes the WebView
     *  bridge throw before native code runs (the cacheTrack
     *  lesson, 2026-12-16). Duration/position bridge params are
     *  therefore double and converted here: finite, >= 0. */
    private static long msFromDouble(double raw) {
        if (!Double.isFinite(raw) || raw <= 0) return 0;
        return Math.round(raw);
    }

    /** 40-audit bridge: last-resort callback answer built by hand
     *  (no JSONObject), so an answer path whose JSON building
     *  threw still answers exactly once instead of leaving the
     *  web promise to its full timeout (browse 15s, cache-list
     *  10s, advance 1.2s, state 2s). requestId is a web-generated
     *  id, JSON-escaped by hand below; jsString then escapes the
     *  whole JSON for the JS string literal. */
    private void answerMinimal(String callbackName, String requestId,
                               String extraJsonFields) {
        try {
            String id = requestId == null ? "" : requestId
                    .replace("\\", "\\\\").replace("\"", "\\\"")
                    .replace("\n", " ").replace("\r", " ");
            String json = "{\"requestId\":\"" + id + "\""
                    + (extraJsonFields == null ? "" : extraJsonFields)
                    + "}";
            callJs("window." + callbackName + " && window."
                    + callbackName + "(" + jsString(json) + ")");
        } catch (Exception ignored) {}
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
    /** Splash overlay (2026-12-23): web calls this after its
     *  first painted frame (double rAF post-mount) so the native
     *  logo overlay hides the instant Home/skeleton is on
     *  screen — no black gap, no artificial hold. Capability-
     *  checked web-side; old APKs simply don't have the method,
     *  old web never calls it (native fallbacks cover both). */
    @JavascriptInterface
    public void splashDone() {
        try {
            MainActivity a = activityRef.get();
            if (a != null) {
                mainHandler.post(() -> a.hideSplash("web-first-paint"));
            }
        } catch (Exception ignored) {
        }
    }

    @JavascriptInterface
    public String getNativeDiagnostics() {
        try {
            return DiagnosticsLog.toJson();
        } catch (Exception ignored) {
            return "[]";
        }
    }

    /** Data-usage diagnostics (2026-12-24 data audit): session
     *  TrafficStats delta + precache/download/artwork counters
     *  + extraction/song ginti, JSON string me. Naya method hai
     *  — purana web ise bulata hi nahi (capability-check web
     *  side), purane APK par naya web method na milne par
     *  andaaz par girta hai. Kabhi throw nahi karta. */
    @JavascriptInterface
    public String dataUsage() {
        try {
            return FluteDataUsage.snapshotJson(appContext);
        } catch (Exception ignored) {
            return "{}";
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

    /** Timings wala bridge (2026-12-24): web config timings
     *  (slot windows plan me, quiet/suppression/cooldown guard
     *  yahan) — timings web se badlo, bina APK update ke asar.
     *  Purana method upar waisa hi hai purane web ke liye. */
    @JavascriptInterface
    public void scheduleEngagementNotificationsV2(String planJson,
            boolean enabled, int perDay, String timingsJson) {
        try {
            EngagementNotifications.schedule(appContext, planJson,
                    enabled, perDay, timingsJson);
        } catch (Exception ignored) {
        }
    }

    /** Alert wala bridge (2026-12-24): plan + timings + alert
     *  config (badi alerting shape/heads-up/play label, sab
     *  web-config se — APK me hardcode sirf fallback default).
     *  Media card/heart isse bilkul alag hai. Purana web V2/V1
     *  par waisa hi chalega. */
    @JavascriptInterface
    public void scheduleEngagementNotificationsV3(String planJson,
            boolean enabled, int perDay, String timingsJson,
            String alertJson) {
        try {
            EngagementNotifications.schedule(appContext, planJson,
                    enabled, perDay, timingsJson, alertJson);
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
            boolean battery = false;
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

    /** Native search legs (FluteSearchNative: cache, in-flight
     *  dedupe, answer timeout). Payload arrives WITHOUT requestId;
     *  it is added here and the named web callback is invoked
     *  exactly once — including offline, bad payload and a throw
     *  from the search layer itself, so no web promise hangs to
     *  its timeout because the bridge failed. */
    private void searchNative(final String kind, final String query,
                              final String requestId,
                              final String callbackName) {
        final AtomicBoolean answered = new AtomicBoolean(false);
        final FluteSearchNative.Callback cb = payloadJson -> {
            if (!answered.compareAndSet(false, true)) return;
            try {
                JSONObject out = new JSONObject(payloadJson);
                out.put("requestId", requestId == null ? "" : requestId);
                callJs("window." + callbackName + " && window."
                        + callbackName + "(" + jsString(out.toString()) + ")");
            } catch (Exception parseFailed) {
                // `answered` is already claimed by this callback.
                answerSearchError(requestId, callbackName,
                        "native search: bad payload");
            }
        };
        try {
            boolean offline = isOfflineNow();
            switch (kind) {
                case FluteSearchNative.VIDEOS:
                    FluteSearchNative.searchVideos(query, offline, cb);
                    break;
                case FluteSearchNative.ARTISTS:
                    FluteSearchNative.searchArtists(query, offline, cb);
                    break;
                case FluteSearchNative.ARTISTS_FILTERED:
                    FluteSearchNative.searchArtistsFiltered(query, offline, cb);
                    break;
                case FluteSearchNative.ALBUMS_FILTERED:
                    FluteSearchNative.searchAlbumsFiltered(query, offline, cb);
                    break;
                case FluteSearchNative.SONGS:
                default:
                    FluteSearchNative.searchSongs(query, offline, cb);
                    break;
            }
        } catch (Throwable t) {
            // Claim first: a synchronous delivery followed by a
            // throw must not answer twice.
            if (answered.compareAndSet(false, true)) {
                answerSearchError(requestId, callbackName,
                        "native search: " + t.getMessage());
            }
        }
    }

    private void answerSearchError(String requestId,
                                   String callbackName, String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("requestId", requestId == null ? "" : requestId);
            out.put("clientUsed", "");
            out.put("error", error == null ? "native search: error" : error);
            out.put("tracks", new JSONArray());
            out.put("artists", new JSONArray());
            out.put("albums", new JSONArray());
            callJs("window." + callbackName + " && window."
                    + callbackName + "(" + jsString(out.toString()) + ")");
        } catch (Exception ignored) {}
    }

    /** Search YouTube Music directly (songs-filtered). Callback:
     *  __fluteInnerTubeSearchResult(json {requestId, clientUsed,
     *  error, tracks}). */
    @JavascriptInterface
    public void innerTubeSearch(final String query, final String requestId) {
        searchNative(FluteSearchNative.SONGS, query, requestId,
                "__fluteInnerTubeSearchResult");
    }

    /** Regular-YouTube search (no songs filter), same payload
     *  shape as innerTubeSearch. Callback:
     *  __fluteInnerTubeSearchVideosResult. */
    @JavascriptInterface
    public void innerTubeSearchVideos(final String query, final String requestId) {
        searchNative(FluteSearchNative.VIDEOS, query, requestId,
                "__fluteInnerTubeSearchVideosResult");
    }

    /** Artists shelf search (avatars + browseIds). Callback:
     *  __fluteInnerTubeSearchArtistsResult(json {requestId,
     *  clientUsed, error, artists}). The web side typeof-checks
     *  this method and falls back to its web leg on old APKs. */
    @JavascriptInterface
    public void innerTubeSearchArtists(final String query,
                                      final String requestId) {
        searchNative(FluteSearchNative.ARTISTS, query, requestId,
                "__fluteInnerTubeSearchArtistsResult");
    }

    /** Artists-FILTERED search (exact singer first, real avatar).
     *  Callback: __fluteInnerTubeSearchArtistsFilteredResult,
     *  same artists payload shape. */
    @JavascriptInterface
    public void innerTubeSearchArtistsFiltered(final String query,
                                              final String requestId) {
        searchNative(FluteSearchNative.ARTISTS_FILTERED, query, requestId,
                "__fluteInnerTubeSearchArtistsFilteredResult");
    }

    /** Albums-FILTERED search. Callback:
     *  __fluteInnerTubeSearchAlbumsFilteredResult(json {requestId,
     *  clientUsed, error, albums}). */
    @JavascriptInterface
    public void innerTubeSearchAlbumsFiltered(final String query,
                                             final String requestId) {
        searchNative(FluteSearchNative.ALBUMS_FILTERED, query, requestId,
                "__fluteInnerTubeSearchAlbumsFilteredResult");
    }

    /** Generic InnerTube /browse (charts etc.): raw browse JSON,
     *  parsed web-side with the same helpers as the web leg.
     *  Callback: __fluteInnerTubeBrowseResult(json {requestId,
     *  clientUsed, error, json}). Answered exactly once. */
    @JavascriptInterface
    public void innerTubeBrowse(final String browseId,
                                final String params,
                                final String requestId) {
        final AtomicBoolean answered = new AtomicBoolean(false);
        // 40-audit bridge: provably offline -> answer now. The
        // web browse leg is sequential (native, then web POST),
        // so a hanging native browse offline cost the full 15s
        // web timeout before the fallback even started (charts).
        if (isOfflineNow()) {
            if (answered.compareAndSet(false, true)) {
                answerMinimal("__fluteInnerTubeBrowseResult", requestId,
                        ",\"clientUsed\":\"\",\"error\":\"offline\"");
            }
            return;
        }
        try {
            innerTube.browse(browseId, params, (json, clientUsed, error) -> {
                if (!answered.compareAndSet(false, true)) return;
                try {
                    JSONObject out = new JSONObject();
                    out.put("requestId", requestId == null ? "" : requestId);
                    out.put("clientUsed", clientUsed == null ? "" : clientUsed);
                    String err = error == null ? "" : error;
                    if (json != null) {
                        out.put("json", json);
                    } else if (err.isEmpty()) {
                        err = "native browse: empty response";
                    }
                    out.put("error", err);
                    callJs("window.__fluteInnerTubeBrowseResult"
                            + " && window.__fluteInnerTubeBrowseResult("
                            + jsString(out.toString()) + ")");
                } catch (Exception jsonFailed) {
                    answerMinimal("__fluteInnerTubeBrowseResult",
                            requestId,
                            ",\"clientUsed\":\"\",\"error\":\"native browse: bad payload\"");
                }
            });
        } catch (Throwable t) {
            if (answered.compareAndSet(false, true)) {
                try {
                    JSONObject out = new JSONObject();
                    out.put("requestId", requestId == null ? "" : requestId);
                    out.put("clientUsed", "");
                    out.put("error", "native browse: " + t.getMessage());
                    callJs("window.__fluteInnerTubeBrowseResult"
                            + " && window.__fluteInnerTubeBrowseResult("
                            + jsString(out.toString()) + ")");
                } catch (Exception ignored) {}
            }
        }
    }

    /** Native artist-page data legs (FluteArtistNative: iTunes
     *  name/lookup/album legs + YT artist browse, cache,
     *  in-flight dedupe, iTunes cooldown, answer timeout).
     *  kind + argJson select the leg (see FluteArtistNative);
     *  payload arrives WITHOUT requestId, it is added here and
     *  __fluteArtistDataResult is invoked exactly once —
     *  including offline, bad payload and a throw from the data
     *  layer itself, so no web promise hangs to its timeout
     *  because the bridge failed. The web side typeof-checks
     *  this method: old APKs/browser have no artistData and run
     *  the web legs exactly as before (capability gate). */
    @JavascriptInterface
    public void artistData(final String kind, final String argJson,
                           final String requestId) {
        final AtomicBoolean answered = new AtomicBoolean(false);
        final FluteArtistNative.Callback cb = payloadJson -> {
            if (!answered.compareAndSet(false, true)) return;
            try {
                JSONObject out = new JSONObject(payloadJson);
                out.put("requestId",
                        requestId == null ? "" : requestId);
                callJs("window.__fluteArtistDataResult"
                        + " && window.__fluteArtistDataResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception parseFailed) {
                answerArtistDataError(kind, requestId,
                        "native artist: bad payload");
            }
        };
        try {
            FluteArtistNative.request(kind, argJson,
                    isOfflineNow(), cb);
        } catch (Throwable t) {
            // Claim first: a synchronous delivery followed by a
            // throw must not answer twice.
            if (answered.compareAndSet(false, true)) {
                answerArtistDataError(kind, requestId,
                        "native artist: " + t.getMessage());
            }
        }
    }

    private void answerArtistDataError(String kind, String requestId,
                                       String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("requestId", requestId == null ? "" : requestId);
            out.put("kind", kind == null ? "" : kind);
            out.put("error", error == null
                    ? "native artist: error" : error);
            out.put("status", 0);
            out.put("coolingDown", false);
            out.put("hits", new JSONArray());
            out.put("albums", new JSONArray());
            out.put("tracks", new JSONArray());
            out.put("artist", JSONObject.NULL);
            out.put("page", JSONObject.NULL);
            out.put("audience", JSONObject.NULL);
            callJs("window.__fluteArtistDataResult"
                    + " && window.__fluteArtistDataResult("
                    + jsString(out.toString()) + ")");
        } catch (Exception ignored) {}
    }

    /** Artist photo via native Deezer fetch (the web Deezer fetch
     *  is CORS-blocked in the WebView). Callback:
     *  __fluteNativeArtistImageResult(json {requestId, imageUrl,
     *  error}). Identity guard mirrors lib/deezer.ts +
     *  lib/artistSearch.ts exactly: channel suffixes stripped,
     *  exact normalized name first, then the narrow strong
     *  (near-spelling) match, placeholder pictures rejected —
     *  no strong match means imageUrl "" and the monogram stays,
     *  never a wrong singer's photo. */
    private static final ExecutorService sArtistImageExecutor =
            Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "flute-artist-image");
                t.setDaemon(true);
                return t;
            });

    @JavascriptInterface
    public void searchArtistImage(final String name,
                                  final String requestId) {
        final AtomicBoolean answered = new AtomicBoolean(false);
        final java.util.function.BiConsumer<String, String> answer =
                (imageUrl, error) -> {
            if (!answered.compareAndSet(false, true)) return;
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId == null ? "" : requestId);
                out.put("imageUrl", imageUrl == null ? "" : imageUrl);
                out.put("error", error == null ? "" : error);
                callJs("window.__fluteNativeArtistImageResult"
                        + " && window.__fluteNativeArtistImageResult("
                        + jsString(out.toString()) + ")");
            } catch (Exception ignored) {}
        };
        // 40-audit bridge: offline fast-fail (Deezer fetch would
        // burn its 4s+4s timeouts; the web leg is capped at 2s).
        if (isOfflineNow()) {
            answer.accept("", "offline");
            return;
        }
        try {
            sArtistImageExecutor.execute(() -> {
                try {
                    answer.accept(fetchDeezerArtistImage(name), "");
                } catch (Exception e) {
                    answer.accept("", "native artist image: "
                            + e.getMessage());
                }
            });
        } catch (Throwable t) {
            answer.accept("", "native artist image: " + t.getMessage());
        }
    }

    /** lib/deezer.ts fetchDeezerArtistImage, native. Returns ""
     *  for no-photo; throws only on network/parse failure so the
     *  web side can fall back to its own Deezer leg. */
    private static String fetchDeezerArtistImage(String name)
            throws Exception {
        if (name == null || name.trim().isEmpty()) return "";
        String cleanName = name
                .replaceAll("(?i)\\s*-\\s*topic\\s*$", "")
                .replaceAll("(?i)vevo\\s*$", "")
                .trim();
        if (cleanName.isEmpty()) cleanName = name;
        String url = "https://api.deezer.com/search/artist?q="
                + URLEncoder.encode(name, "UTF-8") + "&limit=10";
        HttpURLConnection conn =
                (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(4000);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        try {
            if (conn.getResponseCode() != 200) {
                throw new java.io.IOException(
                        "deezer http " + conn.getResponseCode());
            }
            StringBuilder body = new StringBuilder();
            FluteDataUsage.WireReader wire = FluteDataUsage.openWire(
                    conn, conn.getInputStream());
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(wire.stream,
                            java.nio.charset.StandardCharsets.UTF_8))) {
                char[] buf = new char[4096];
                int n;
                while ((n = reader.read(buf)) > 0) body.append(buf, 0, n);
            }
            FluteDataUsage.noteSearchHomeBytes(wire.wireBytes());
            FluteDataUsage.noteHostBytes(url, wire.wireBytes());
            JSONArray data = new JSONObject(body.toString())
                    .optJSONArray("data");
            if (data == null) return "";
            String cleanNorm = FluteDhunNative.normArtistName(cleanName);
            // Exact tier first, then strong tier; first real
            // picture wins (placeholder "/artist//" is no photo).
            for (int tier = 0; tier < 2; tier++) {
                for (int i = 0; i < data.length(); i++) {
                    JSONObject hit = data.optJSONObject(i);
                    if (hit == null) continue;
                    String hitName = hit.optString("name", "");
                    boolean match = tier == 0
                            ? !cleanNorm.isEmpty() && cleanNorm.equals(
                                    FluteDhunNative.normArtistName(hitName))
                            : strongArtistMatch(cleanName, hitName);
                    if (!match) continue;
                    String pic = hit.optString("picture_big", "");
                    if (pic.isEmpty()) pic = hit.optString("picture_medium", "");
                    if (!pic.isEmpty() && !pic.contains("/artist//")) {
                        return pic;
                    }
                }
            }
            return "";
        } finally {
            conn.disconnect();
        }
    }

    // lib/artistSearch.ts strongArtistMatch + helpers, verbatim
    // rules (edit distance with transposition, tokenNear,
    // tokenListNear). Narrow on purpose: a wrong photo is worse
    // than no photo.
    private static boolean strongArtistMatch(String query, String name) {
        String[] q = artistTokens(query);
        String[] n = artistTokens(name);
        if (q.length == 0 || n.length == 0) return false;
        if (tokenListNear(q, n)) return true;
        if (n.length >= 2 && q.length > n.length) {
            for (int start = 0; start + n.length <= q.length; start++) {
                String[] window = java.util.Arrays.copyOfRange(
                        q, start, start + n.length);
                if (tokenListNear(window, n)) return true;
            }
        }
        return false;
    }

    private static String[] artistTokens(String s) {
        String norm = FluteDhunNative.normArtistName(s == null ? "" : s);
        if (norm.isEmpty()) return new String[0];
        return norm.split(" ");
    }

    private static boolean tokenListNear(String[] q, String[] n) {
        if (q.length == 0 || q.length != n.length) return false;
        int exactTokens = 0;
        for (int i = 0; i < q.length; i++) {
            if (q[i].equals(n[i])) { exactTokens++; continue; }
            if (!tokenNear(q[i], n[i])) return false;
        }
        if (exactTokens > 0) return true;
        boolean allLong = true;
        for (String t : n) if (t.length() < 5) allLong = false;
        return allLong || (n.length == 1
                && Math.max(q[0].length(), n[0].length()) >= 5);
    }

    private static boolean tokenNear(String a, String b) {
        if (a.equals(b)) return true;
        int longest = Math.max(a.length(), b.length());
        if (longest <= 3) return false;
        int shortest = Math.min(a.length(), b.length());
        if (shortest >= 4 && longest - shortest <= 2
                && (a.startsWith(b) || b.startsWith(a))) return true;
        int allowed = longest >= 7 ? 2 : 1;
        if (editDistance(a, b, allowed) > allowed) return false;
        if (a.length() == b.length() && longest <= 5) {
            java.util.List<Integer> diff = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                if (a.charAt(i) != b.charAt(i)) diff.add(i);
            }
            boolean transposition = diff.size() == 2
                    && diff.get(1) == diff.get(0) + 1
                    && a.charAt(diff.get(0)) == b.charAt(diff.get(1))
                    && a.charAt(diff.get(1)) == b.charAt(diff.get(0));
            if (!transposition) return false;
        }
        return true;
    }

    private static int editDistance(String a, String b, int max) {
        if (a.equals(b)) return 0;
        if (Math.abs(a.length() - b.length()) > max) return max + 1;
        int[] prevPrev = null;
        int[] prev = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            cur[0] = i;
            int rowMin = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                int best = Math.min(prev[j] + 1,
                        Math.min(cur[j - 1] + 1, prev[j - 1] + cost));
                if (prevPrev != null && i > 1 && j > 1
                        && a.charAt(i - 1) == b.charAt(j - 2)
                        && a.charAt(i - 2) == b.charAt(j - 1)) {
                    best = Math.min(best, prevPrev[j - 2] + 1);
                }
                cur[j] = best;
                if (cur[j] < rowMin) rowMin = cur[j];
            }
            if (rowMin > max) return max + 1;
            prevPrev = prev;
            prev = cur;
        }
        return prev[b.length()];
    }

    /** Dhun ranking/tuning (FluteDhunNative): one synchronous
     *  JSON-in/JSON-out call — op rank/tunePool/queueCooldown/
     *  limitWeavePool/tuneMix/rotateOpeners/fatigueRefill/
     *  fatigueOutcome, returns track indices. Runs on the JS
     *  bridge thread; the web side typeof-checks this method and
     *  falls back to its original JS ranking on old APKs, in a
     *  browser, or on any {"ok":false} answer — playback never
     *  waits on a failure here. */
    @JavascriptInterface
    public String dhunRank(final String json) {
        try {
            return FluteDhunNative.handle(json);
        } catch (Throwable t) {
            return "{\"ok\":false}";
        }
    }

    /** Similar tracks (RDAMVM radio) for a seed videoId — the
     *  method useSimilarTracks.ts already expected but the bridge
     *  never had, so native radio silently never ran. Callback:
     *  __fluteInnerTubeSimilarResult(json) with {requestId,
     *  continuation, clientUsed, error, tracks:[{videoId, title,
     *  artist, duration, thumbnail, ...}]}; the first 12 tracks
     *  may carry enriched extras (enrichedTitle, enrichedArtist,
     *  album, artworkUrl, genre) from a strict-match iTunes lookup.
     *  Cache/dedupe/enrichment live in FluteSimilarNative; every
     *  call is answered exactly once, including offline/bad-id. */
    @JavascriptInterface
    public void innerTubeSimilar(final String videoId,
                                 final String requestId) {
        final AtomicBoolean answered = new AtomicBoolean(false);
        try {
            FluteSimilarNative.request(innerTube, videoId,
                    isOfflineNow(), payloadJson -> {
                        if (!answered.compareAndSet(false, true)) return;
                        try {
                            JSONObject out = new JSONObject(payloadJson);
                            out.put("requestId",
                                    requestId == null ? "" : requestId);
                            callJs("window.__fluteInnerTubeSimilarResult"
                                    + " && window.__fluteInnerTubeSimilarResult("
                                    + jsString(out.toString()) + ")");
                        } catch (Exception parseFailed) {
                            try {
                                JSONObject out = new JSONObject();
                                out.put("requestId",
                                        requestId == null ? "" : requestId);
                                out.put("continuation", "");
                                out.put("clientUsed", "");
                                out.put("error",
                                        "native radio: bad payload");
                                out.put("tracks", new JSONArray());
                                callJs("window.__fluteInnerTubeSimilarResult"
                                        + " && window.__fluteInnerTubeSimilarResult("
                                        + jsString(out.toString()) + ")");
                            } catch (Exception ignored) {}
                        }
                    });
        } catch (Throwable t) {
            // Never leave the web promise hanging to its 15s
            // timeout because the bridge itself threw.
            if (answered.compareAndSet(false, true)) {
                try {
                    JSONObject out = new JSONObject();
                    out.put("requestId",
                            requestId == null ? "" : requestId);
                    out.put("continuation", "");
                    out.put("clientUsed", "");
                    out.put("error", "native radio: " + t.getMessage());
                    out.put("tracks", new JSONArray());
                    callJs("window.__fluteInnerTubeSimilarResult"
                            + " && window.__fluteInnerTubeSimilarResult("
                            + jsString(out.toString()) + ")");
                } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Resolve a videoId via InnerTube /player and play it natively.
     * On success the web UI is told which backend served it
     * (__fluteInnerTubeServed); on failure __fluteInnerTubeFailed fires
     * and the web player walks its Piped/Invidious candidates instead.
     */
    @JavascriptInterface
    public void innerTubePlay(final String videoId, final String title, final String artist,
                              final String artworkUrl, final double durationMsRaw, final String requestId) {
        final long durationMs = msFromDouble(durationMsRaw);
        // Audit: same stale-play discipline as playNativeTrack.
        // This path had NO guard — a slow InnerTube resolve started
        // playing over a newer tap, and never cancelled a pending
        // native advance.
        currentNativeRequestId = requestId;
        FlutePlaybackService.noteExplicitPlayRequest();
        FlutePlaybackService.pauseForExplicitPlay(videoId);
        final long playStartedAtMs = System.currentTimeMillis();
        // 20-audit native: legacy entry, fast path. Web may still
        // call this, so it routes through resolveAudio (download/
        // cache/offline-fast, then the urgent InnerTube+NewPipe
        // parallel race) instead of the old sequential getStream
        // ladder with its 25s deadline.
        DiagnosticsLog.log("ENGINE",
                "legacy innerTubePlay routed via fast resolver \""
                + videoId + "\"");
        resolveAudio(videoId, result -> {
            if (requestId == null || !requestId.equals(currentNativeRequestId)) {
                DiagnosticsLog.log("ENGINE", "stale InnerTube extraction discarded for \"" + title + "\"");
                return;
            }
            if (FlutePlaybackService.explicitPlaySupersededSince(playStartedAtMs)) {
                DiagnosticsLog.log("ENGINE", "InnerTube play superseded by pause/next for \"" + title + "\"");
                return;
            }
            MainActivity a = activityRef.get();
            if (a == null) {
                // 40-audit bridge: was a silent return — a legacy
                // web caller waited out its whole timeout.
                callJs("window.__fluteInnerTubeFailed && window.__fluteInnerTubeFailed("
                        + jsString(requestId) + "," + jsString("activity gone") + ")");
                return;
            }
            if (result.url != null && !result.url.isEmpty()) {
                try {
                    JSONObject served = new JSONObject();
                    served.put("requestId", requestId);
                    served.put("backend", result.source != null
                            && !result.source.isEmpty()
                            ? result.source : "InnerTube");
                    served.put("itag", result.itag);
                    served.put("mimeType", result.mimeType);
                    served.put("bitrate", result.bitrate);
                    served.put("playabilityStatus", "OK");
                    callJs("window.__fluteInnerTubeServed && window.__fluteInnerTubeServed("
                            + jsString(served.toString()) + ")");
                } catch (Exception ignored) {}
                a.playNative(result.url, title, artist, artworkUrl, durationMs, videoId,
                        result.userAgent);
            } else {
                String reason = "InnerTube: no stream ("
                        + (result.error != null && !result.error.isEmpty()
                                ? result.error : "extraction failed") + ")";
                callJs("window.__fluteInnerTubeFailed && window.__fluteInnerTubeFailed("
                        + jsString(requestId) + "," + jsString(reason) + ")");
            }
        });
    }

    /** Resolve one stream URL and hand it to JS (for prefetch / download). */
    @JavascriptInterface
    public void innerTubeStreamUrl(final String videoId, final String requestId) {
        // 20-audit native: legacy entry routed via the fast
        // parallel resolver (see innerTubePlay), same JSON shape.
        DiagnosticsLog.log("ENGINE",
                "legacy innerTubeStreamUrl routed via fast resolver \""
                + videoId + "\"");
        resolveAudio(videoId, result -> {
            try {
                JSONObject out = new JSONObject();
                out.put("requestId", requestId);
                out.put("videoId", videoId);
                out.put("url", result.url == null ? "" : result.url);
                out.put("itag", result.itag);
                out.put("mimeType", result.mimeType);
                out.put("bitrate", result.bitrate);
                out.put("clientUsed", result.source == null
                        ? "" : result.source);
                out.put("playabilityStatus",
                        result.url != null && !result.url.isEmpty()
                                ? "OK" : "ERROR");
                out.put("sabrOnly", false);
                out.put("cipherOnly", false);
                out.put("error", result.error == null ? "" : result.error);
                // U4: URL without its fetch UA 403s if played
                // natively under the default UA.
                out.put("userAgent", result.userAgent == null ? "" : result.userAgent);
                callJs("window.__fluteInnerTubeStreamResult && window.__fluteInnerTubeStreamResult("
                        + jsString(out.toString()) + ")");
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
    // back to its YT.Player path for the same track. The native
    // timeline holds the whole queue; there are no neighbour hints.
    // ------------------------------------------------------------------

    /** v1.6: the newest playNativeTrack request wins. A user tapping
     *  track B while track A's extraction is still running must not
     *  have A start playing over B — the stale callback reports its
     *  result (JS ignores it by requestId) but never starts playback. */
    private volatile String currentNativeRequestId = null;

    /** v1.8.7: resolve a stream URL through the cache first. On a
     *  hit the callback fires on the main thread with the cached
     *  result (no network, no extraction); on a miss it extracts
     *  and stores the result for the next 15 minutes. The callback
     *  always runs on the main thread, exactly like
     *  FluteStreamResolver.extractAudio's own contract. */
    private void resolveAudio(final String videoId, final FluteStreamResolver.AudioCallback cb) {
        resolveAudio(videoId, cb, true);
    }

    private void resolveAudioBg(final String videoId, final FluteStreamResolver.AudioCallback cb) {
        resolveAudio(videoId, cb, false);
    }

    private void resolveAudio(final String videoId, final FluteStreamResolver.AudioCallback cb,
                              boolean urgent) {
        resolveAudio(videoId, cb, urgent, 0, false);
    }

    private void resolveAudio(final String videoId, final FluteStreamResolver.AudioCallback cb,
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
    private void resolveAudio(final String videoId, final FluteStreamResolver.AudioCallback cb,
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
                    final FluteStreamResolver.AudioResult hit = new FluteStreamResolver.AudioResult();
                    hit.url = dl.url;
                    hit.formatClass = FluteStreamResolver.formatClassOfUrl(dl.url);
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
        FluteStreamResolver.Cache.Entry cached = urgent
                ? FluteStreamResolver.Cache.getForUrgent(videoId)
                : FluteStreamResolver.Cache.get(videoId);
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
            final FluteStreamResolver.AudioResult hit = new FluteStreamResolver.AudioResult();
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
                hit.source = cached.source;
            mainHandler.post(() -> cb.onResult(hit));
            return;
        }
        // Offline fast-serve (20-audit native): provably offline,
        // extraction can only fail — serve the aged link when a
        // precached/downloaded head exists (or the link is still
        // unexpired), else fail fast instead of burning the race.
        // Download-complete and fresh-cache hits already returned
        // above; the caller's existing park/fallback owns no-cache.
        if (isOfflineNow()) {
            FluteStreamResolver.Cache.Entry aged =
                    FluteStreamResolver.Cache.peek(videoId);
            long head = 0;
            try {
                head = FluteAudioCache.cachedHeadBytes(
                        appContext, videoId, 512L * 1024L);
            } catch (Throwable ignored) {
            }
            if (aged != null && (head > 0
                    || !aged.isExpired(System.currentTimeMillis()))) {
                DiagnosticsLog.log("ENGINE",
                        "offline fast-serve aged link \"" + videoId
                        + "\" head=" + head
                        + "B — extraction skipped");
                final FluteStreamResolver.AudioResult hit =
                        new FluteStreamResolver.AudioResult();
                hit.url = aged.url;
                hit.bitrate = aged.bitrate;
                hit.mimeType = aged.mimeType;
                hit.formatName = aged.formatName;
                hit.formatClass = aged.formatClass;
                hit.itag = aged.itag;
                hit.durationSec = aged.durationSec;
                hit.mintedAtMs = aged.fetchedAtMs;
                hit.userAgent = aged.userAgent;
                hit.source = (aged.source == null
                        || aged.source.isEmpty()
                        ? "cache" : aged.source) + "/offline-fast";
                mainHandler.post(() -> cb.onResult(hit));
                return;
            }
            if (head > 0) {
                try {
                    FluteAudioCache.DownloadEntry dl =
                            FluteAudioCache.getDownload(appContext, videoId);
                    if (dl != null && dl.url != null
                            && !dl.url.isEmpty()) {
                        final FluteStreamResolver.AudioResult hit =
                                new FluteStreamResolver.AudioResult();
                        hit.url = dl.url;
                        hit.formatClass = FluteStreamResolver
                                .formatClassOfUrl(dl.url);
                        hit.source = "precached-head/offline-fast";
                        DiagnosticsLog.log("ENGINE",
                                "offline fast-serve precached head \""
                                + videoId + "\" head=" + head + "B");
                        mainHandler.post(() -> cb.onResult(hit));
                        return;
                    }
                } catch (Throwable ignored) {
                }
            }
            final FluteStreamResolver.AudioResult failed =
                    new FluteStreamResolver.AudioResult();
            failed.error = "offline-no-cache: provably offline and "
                    + "no downloaded/aged/precached head for " + videoId;
            DiagnosticsLog.log("ENGINE", failed.error
                    + " — extraction skipped");
            mainHandler.post(() -> cb.onResult(failed));
            return;
        }
        // Surviving entry after the urgent age guard = aged but
        // still inside TTL with a live format: only a fallback.
        // Same for a prefetch refresh: if the refresh extraction
        // fails, the aged link is still better than nothing.
        final FluteStreamResolver.Cache.Entry agedFallback = (urgent
                || refreshStaleForPrefetch)
                ? FluteStreamResolver.Cache.peek(videoId) : null;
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
                                 final FluteStreamResolver.AudioCallback cb,
                                 boolean urgent,
                                 final FluteStreamResolver.Cache.Entry agedFallback) {
        FluteStreamResolver.extractAudio(videoId, result -> {
            if (result.url != null && !result.url.isEmpty()) {
                FluteStreamResolver.Cache.putResult(videoId, result);
                cb.onResult(result);
                return;
            }
            // Fresh extraction failed: the aged cached link (kept
            // by getForUrgent) is a better last resort than no
            // song at all — if it 403s, the 2004 in-place retry
            // still owns recovery. Never served first any more.
            if (agedFallback != null
                    && result.error != null
                    && !result.error.contains("superseded")
                    && !result.error.contains("promoted to urgent")
                    && !result.error.contains("service destroyed")
                    && !agedFallback.isExpired(System.currentTimeMillis())
                    && !FluteStreamResolver.isFormatDead(videoId,
                            agedFallback.formatClass)) {
                DiagnosticsLog.log("ENGINE", "fresh extraction failed for \""
                        + videoId + "\" — aged cached link as last resort");
                final FluteStreamResolver.AudioResult hit =
                        new FluteStreamResolver.AudioResult();
                hit.url = agedFallback.url;
                hit.bitrate = agedFallback.bitrate;
                hit.mimeType = agedFallback.mimeType;
                hit.formatName = agedFallback.formatName;
                hit.formatClass = agedFallback.formatClass;
                hit.itag = agedFallback.itag;
                hit.durationSec = agedFallback.durationSec;
                hit.mintedAtMs = agedFallback.fetchedAtMs;
                hit.userAgent = agedFallback.userAgent;
                hit.source = agedFallback.source;
                cb.onResult(hit);
                return;
            }
            cb.onResult(result);
        }, urgent);
    }

    @JavascriptInterface
    public void playNativeTrack(final String videoId, final String title, final String artist,
                                final String artworkUrl, final double durationMsRaw,
                                final String requestId) {
        final long durationMs = msFromDouble(durationMsRaw);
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
        // First-song cold fix: player/session/cache build runs
        // in parallel with extraction, not after it. Warm-only:
        // no playback, no card until ACTION_PLAY lands.
        try {
            MainActivity warmAct = activityRef.get();
            if (warmAct != null) warmAct.warmNativePlayer();
        } catch (Throwable ignored) {}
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
                    out.put("backend", "InnerTube");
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
                    DiagnosticsLog.log("ENGINE", "tap-to-link "
                            + (System.currentTimeMillis() - playStartedAtMs)
                            + "ms for \"" + title + "\"");
                    DiagnosticsLog.log("ENGINE", (result.source != null
                            && !result.source.isEmpty() ? result.source : "InnerTube")
                            + " OK: " + (result.formatName == null ? "" : result.formatName)
                            + " bitrate=" + result.bitrate
                            + " track=" + (result.audioTrackName == null ? "" : result.audioTrackName)
                            + " (" + (result.audioTrackType == null ? "" : result.audioTrackType) + ")"
                            + " — handing to ExoPlayer");
                    MainActivity a = activityRef.get();
                    if (a == null) {
                        // 40-audit bridge: ok:true was sent with
                        // nothing playing (activity GC'd during
                        // extraction) — web showed native playing,
                        // silence. Answer ok:false so the web
                        // YT-fallback plays the song instead.
                        JSONObject fail = new JSONObject();
                        fail.put("requestId", requestId);
                        fail.put("ok", false);
                        fail.put("error", "activity gone");
                        callJs("window.__fluteNativePlayResult && window.__fluteNativePlayResult("
                                + jsString(fail.toString()) + ")");
                        return;
                    }
                    callJs("window.__fluteNativePlayResult && window.__fluteNativePlayResult("
                            + jsString(out.toString()) + ")");
                    a.playNative(result.url, title, artist, artworkUrl,
                            knownDurationMs, videoId, result.userAgent);
                } else if (result.error != null
                        && (result.error.contains("superseded")
                            || result.error.contains("promoted to urgent")
                            || result.error.contains("service destroyed"))) {
                    // Cancellation is not failure (2026-12-24):
                    // ok:false here made the web open the YT iframe
                    // for a song the user had already skipped past,
                    // and the iframe then owned the player. No
                    // failure report — the newer selection wins,
                    // exactly like the pause/next discard above.
                    DiagnosticsLog.log("ENGINE", "extraction cancelled for \"" + title
                            + "\" (" + result.error + ") — no failure report, no YT iframe");
                    return;
                } else {
                    out.put("ok", false);
                    out.put("error", result.error == null ? "extraction failed" : result.error);
                    DiagnosticsLog.log("ENGINE", "InnerTube FAILED: " + (result.error == null ? "extraction failed" : result.error) + " — falling back to YT.Player");
                    callJs("window.__fluteNativePlayResult && window.__fluteNativePlayResult("
                            + jsString(out.toString()) + ")");
                }
            } catch (Exception e) {
                // 40-audit bridge: a throw here (JSON build etc.)
                // left the web pending until its loading watchdog;
                // answer ok:false for the still-current request so
                // the YT fallback starts at once.
                if (requestId != null
                        && requestId.equals(currentNativeRequestId)) {
                    answerMinimal("__fluteNativePlayResult", requestId,
                            ",\"ok\":false,\"error\":\"native play: bridge error\"");
                }
            }
        });
    }

    /** #38: provably-offline check, same rule as the playback
     *  service (no default network / no INTERNET capability;
     *  NOT-validated alone still counts as online). Any read
     *  failure reads as online, so prefetch runs as before. */
    private boolean isOfflineNow() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    appContext.getSystemService(
                            Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active == null) return true;
            NetworkCapabilities caps =
                    cm.getNetworkCapabilities(active);
            return caps == null || !caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Search-tap speed (2026-12-18 report: search song ki duration
     *  dikh jati hai, awaaz der se aati hai): queue neighbours are
     *  pre-extracted so Next is instant, but a search result paid
     *  the full NewPipe extraction AFTER the tap, then buffering.
     *  The web now asks for the top search results' stream URLs
     *  while the user is still reading the list; resolveAudioBg
     *  stores them in FluteStreamResolver.Cache, so the tap is a cache hit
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
            // #38: offline prefetch sirf fail hogi aur radio/
            // battery khaegi — online hone par web dobara
            // maangega / tap urgent resolve karega.
            if (isOfflineNow()) return;
            // First-song cold fix: a prefetch hit makes the tap
            // instant-link, so the player build must already be
            // done or it becomes the serial delay after the tap.
            try {
                MainActivity warmAct = activityRef.get();
                if (warmAct != null) warmAct.warmNativePlayer();
            } catch (Throwable ignored) {}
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
    private static final java.util.Set<String> sCacheCancelled =
            new java.util.LinkedHashSet<>();
    /** Paused downloads (his 2026-12-16 ask: pause/resume in the
     *  Downloads three-dots menu). Pause cancels the CacheWriter;
     *  spans already on disk stay, resume = cacheTrack again and
     *  CacheWriter only fetches the missing tail. */
    private static final java.util.Set<String> sCachePaused =
            new java.util.LinkedHashSet<>();
    private static final Map<String, CacheWriter> sCacheWriters = new HashMap<>();
    /** Night hunt 2026-12-18: per-videoId download ATTEMPT generation.
     *  Pause→quick-resume let the dying thread answer the NEW
     *  attempt's waiters (and a resume joining the dying thread's
     *  waiter list got its failure). Pause bumps the generation;
     *  only the current generation may remove/answer waiters —
     *  stale threads finish silently. Guarded by sCacheLock. */
    private static final Map<String, Integer> sCacheGeneration =
            new java.util.LinkedHashMap<>();

    /** Leak hunt 2026-12-24: generation/cancelled/paused entries
     *  were put-only — every song ever downloaded/paused/cancelled
     *  stayed in these static sets for the process life. Cap each
     *  at 128, evicting oldest first, but NEVER an in-flight id
     *  (waiters/writer present): evicting a live generation would
     *  make its finish look stale and strand its waiters, and
     *  evicting a live pause/cancel mark would undo the user's
     *  pause/remove. Caller holds sCacheLock. */
    private static void pruneCacheMarksLocked(String keepVideoId) {
        pruneMarkSetLocked(sCacheCancelled, keepVideoId);
        pruneMarkSetLocked(sCachePaused, keepVideoId);
        if (sCacheGeneration.size() > 128) {
            java.util.Iterator<String> it =
                    sCacheGeneration.keySet().iterator();
            while (sCacheGeneration.size() > 128 && it.hasNext()) {
                String id = it.next();
                if (!id.equals(keepVideoId)
                        && !sCacheWaiters.containsKey(id)
                        && !sCacheWriters.containsKey(id)) {
                    it.remove();
                }
            }
        }
    }

    private static void pruneMarkSetLocked(
            java.util.Set<String> set, String keepVideoId) {
        if (set.size() <= 128) return;
        java.util.Iterator<String> it = set.iterator();
        while (set.size() > 128 && it.hasNext()) {
            String id = it.next();
            if (!id.equals(keepVideoId)
                    && !sCacheWaiters.containsKey(id)
                    && !sCacheWriters.containsKey(id)) {
                it.remove();
            }
        }
    }

    private static int bumpCacheGeneration(String videoId) {
        synchronized (sCacheLock) {
            int next = sCacheGeneration.getOrDefault(videoId, 0) + 1;
            // Remove+put refreshes insertion order: the actively
            // downloading song is newest, never the eviction head.
            sCacheGeneration.remove(videoId);
            sCacheGeneration.put(videoId, next);
            pruneCacheMarksLocked(videoId);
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
        boolean waiterOverflow = false;
        synchronized (sCacheLock) {
            sCacheCancelled.remove(videoId);
            sCachePaused.remove(videoId); // cacheTrack = start/resume
            List<String> waiters = sCacheWaiters.get(videoId);
            if (waiters != null) {
                // Leak hunt 2026-12-24: waiter list had no cap —
                // repeated taps/retries on one in-flight download
                // grew it without bound (Similar/Search cap theirs
                // at 16). Legit joins are a handful; past 32 answer
                // this requester at once instead of queueing it.
                if (waiters.size() >= 32) {
                    waiterOverflow = true;
                } else {
                    waiters.add(requestId);
                    DiagnosticsLog.log("CACHE", "cacheTrack joined in-flight download for " + videoId);
                }
                generation = -1;
            } else {
            List<String> list = new ArrayList<>();
            list.add(requestId);
            sCacheWaiters.put(videoId, list);
            generation = bumpCacheGeneration(videoId);
            }
        }
        if (generation == -1) { // joined (or overflow-answered) above
            if (waiterOverflow) {
                sendCacheResult(requestId, videoId, "cache", false, 0,
                        "download already in progress");
            }
            return;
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
            // Format-mix guard: a download writer must not add its
            // format's spans over a partial head of another format.
            // Evict mismatched/unknown partial spans first (a
            // complete download is exempt inside the guard), and
            // stop any neighbour precache writer on this key.
            FlutePlaybackService.cancelPrecacheFor(videoId,
                    "download writer");
            FluteAudioCache.guardPlaybackFormat(appCtx, videoId, url, "");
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
                        // Data-usage ginti: naye aaye bytes hi.
                        FluteDataUsage.noteDownloadBytes(newBytesCached);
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
            // Hunt 2026-12-23: download-writer 403/404/410/416 is
            // a dead link like precache/preload (Synergy) — evict
            // it (value-conditional) + dead-mark its format, or
            // the next play/download reopens the same corpse.
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof HttpDataSource
                        .InvalidResponseCodeException) {
                    int code = ((HttpDataSource
                            .InvalidResponseCodeException) t).responseCode;
                    if (code == 403 || code == 404
                            || code == 410 || code == 416) {
                        boolean wasCached = FluteStreamResolver.Cache
                                .invalidateIfUrl(videoId, url);
                        if (wasCached || FluteStreamResolver.Cache
                                .peek(videoId) == null) {
                            FluteStreamResolver.markStreamFailed(videoId,
                                    FluteStreamResolver
                                            .formatClassOfUrl(url));
                        }
                        DiagnosticsLog.log("CACHE", "download HTTP "
                                + code + " — dead link cache se hataya \""
                                + videoId + "\"");
                    }
                    break;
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
        } catch (Exception e) {
            // 40-audit bridge: was silent -> web waited the full
            // 10s timeout. Error answer resolves null web-side
            // (unknown, keep the existing list — never wipe it).
            answerMinimal("__fluteNativeCacheListResult", requestId,
                    ",\"error\":\"native cache list failed\",\"tracks\":null");
        }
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
            boolean ok = true;
            try {
                if (videoId != null && !videoId.isEmpty()) {
                    FluteAudioCache.removeDownload(appContext, videoId);
                    DiagnosticsLog.log("CACHE", "removed download " + videoId);
                }
            } catch (Exception e) {
                // 40-audit bridge: a throw left no "removed"
                // answer at all; answer ok:false instead.
                ok = false;
            }
            sendCacheResult(requestId, videoId, "removed", ok, 0,
                    ok ? null : "remove failed");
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
        try {
            if (videoId != null && !videoId.isEmpty()) {
                Context appCtx = appContext;
                FluteAudioCache.DownloadEntry e = FluteAudioCache.getDownload(appCtx, videoId);
                bytes = FluteAudioCache.getCachedBytes(appCtx, videoId);
                cached = e != null && FluteAudioCache.isFullyCached(appCtx, videoId, e.bytes);
            }
        } catch (Exception ignored) {
            // 40-audit bridge: registry/span reads sat OUTSIDE the
            // try — a throw meant no answer ever. cached=false
            // is the safe answer (web streams instead).
            cached = false;
            bytes = 0;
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
                                final String artworkUrl, final double durationMsRaw,
                                final String requestId) {
        final long durationMs = msFromDouble(durationMsRaw);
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
            } catch (Exception e) {
                // 40-audit bridge: was silent -> boot adopt waited
                // the full 2s web timeout. Answer empty at once.
                answerMinimal("__fluteNativeStateResult", requestId,
                        ",\"playing\":false,\"loaded\":false,\"videoId\":\"\",\"instanceId\":\"\",\"title\":\"\",\"artist\":\"\",\"artworkUrl\":\"\",\"durationMs\":0,\"positionMs\":0,\"queue\":[],\"index\":0");
            }
        });
    }

    /**
     * Gapless manual Next. Asks the service (main thread) to seek
     * the timeline to the exact queue index/instance; if so it seeks and
     * the transition is seamless because ExoPlayer pre-buffered it. The
     * answer comes back async through
     * window.__fluteNativeAdvanceResult(json {requestId, ok}) — the web
     * side wraps it in a Promise with a 3s timeout and falls back to the
     * normal resolve-and-play path when ok is false.
     */
    @JavascriptInterface
    public void advanceNativeNext(final int queueIndex, final String instanceId, final String requestId) {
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
                    ok = FlutePlaybackService.seekToQueueIndexIfQueued(queueIndex, instanceId, +1);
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
            } catch (Exception e) {
                // 40-audit bridge: answer ok:false at once; the
                // web Next/Prev fallback must not wait 1.2s.
                answerMinimal("__fluteNativeAdvanceResult", requestId,
                        ",\"ok\":false");
            }
        });
    }

    /**
     * Instant manual Prev — mirror of advanceNativeNext with the
     * exact queue index/instance; if so it seeks to it and
     * the transition is seamless because ExoPlayer pre-buffered it.
     * Answers through the SAME __fluteNativeAdvanceResult callback
     * (the web side shares the pending map — the requestId prefix
     * 'advp' keeps the two directions apart).
     */
    @JavascriptInterface
    public void advanceNativePrev(final int queueIndex, final String instanceId, final String requestId) {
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
                    ok = FlutePlaybackService.seekToQueueIndexIfQueued(queueIndex, instanceId, -1);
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
            } catch (Exception e) {
                // 40-audit bridge: answer ok:false at once; the
                // web Next/Prev fallback must not wait 1.2s.
                answerMinimal("__fluteNativeAdvanceResult", requestId,
                        ",\"ok\":false");
            }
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
        // 40-audit bridge: provably offline -> answer now. The
        // embed fetch timeouts are 15s and the web promise 20s;
        // offline import sat spinning for both.
        if (isOfflineNow()) {
            answerMinimal("__fluteSpotifyPlaylistResult", requestId,
                    ",\"ok\":false,\"error\":\"offline\"");
            return;
        }
        final AtomicBoolean answered = new AtomicBoolean(false);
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
                if (answered.compareAndSet(false, true)) {
                    callJs("window.__fluteSpotifyPlaylistResult && window.__fluteSpotifyPlaylistResult("
                            + jsString(out.toString()) + ")");
                }
            } catch (Exception e) {
                // 40-audit bridge: was silent -> web waited the
                // full 20s timeout on any throw here.
                if (answered.compareAndSet(false, true)) {
                    answerMinimal("__fluteSpotifyPlaylistResult",
                            requestId,
                            ",\"ok\":false,\"error\":\"spotify import failed\"");
                }
            }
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

    /** Shake to change song toggle (default OFF). */
    @JavascriptInterface
    public void setShakeNext(final boolean on) {
        mainHandler.post(() -> FlutePlaybackService.setShakeNext(appContext, on));
    }

    @JavascriptInterface
    public boolean getShakeNext() {
        return FlutePlaybackService.isShakeNext(appContext);
    }

    /** Audio quality (Settings): bajta gaana nahi rukta, agla
     *  gaana nayi quality par extract hota hai (link cache
     *  quality-stamped hai). */
    @JavascriptInterface
    public void setAudioQuality(final String quality) {
        FluteAudioQuality.set(appContext, quality);
    }

    @JavascriptInterface
    public String getAudioQuality() {
        return FluteAudioQuality.get(appContext);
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
     *  the native Repeat-2 Next rule (Prev normal, 2026-12-22)); 'all' is a
     *  web queue rule, the service never sees it as a repeat mode). Mirrors
     *  setVolumeNative: the bridge runs off the main thread, the
     *  service applies it there. No-op when the activity is gone. */
    @JavascriptInterface
    public void setRepeatMode(final String mode) {
        mainHandler.post(() -> FlutePlaybackService.setRepeatMode(mode));
    }

    /** Repeat 2 in-app double-tap gate (2026-12-22): the web's
     *  in-app Next/Prev asks the SAME native gate the notification
     *  and session/headphone taps use (FluteRepeatNative), so the
     *  5s window is one source of truth across surfaces instead
     *  of a web timer that could not see a notification first tap.
     *  Synchronous return like getSystemVolumePercent — the web
     *  must know single (restart) vs double (advance) before it
     *  acts. trackKey is the web's canonical "videoId#instanceId"
     *  (youtubeId + '#' + queueInstanceId), matching the native
     *  MediaItem.mediaId. Older APKs lack this method; the web
     *  feature-detects it and keeps its own timer there. */
    @JavascriptInterface
    public boolean repeat2Tap(final boolean next, final String trackKey) {
        try {
            return FluteRepeatNative.onTap(next, trackKey);
        } catch (Throwable t) {
            // Never silent: false here means every tap restarts
            // and Repeat 2 can never advance — log the reason.
            DiagnosticsLog.log("STATE", "repeat2Tap failed, treating as single: " + t);
            return false;
        }
    }

    // Last milli-speed forwarded this process. Older web builds
    // re-send the same speed on every track change + play start
    // (twice per player Next: log line + main-thread post queued
    // around the advance — 2026-12-25 player-tap delay). The
    // service persists the speed and re-asserts it on play/build,
    // so an unchanged re-send is dropped here before the log/post.
    // Process death resets this; a changed value always forwards.
    private static volatile int sLastSpeedMilliSent = -1;

    /** Playback speed for native playback (0.5x–3x, player
     *  three-dots menu). The web persists the choice and re-sends
     *  it on mount / track change / play start; the service also
     *  persists it so a notification play after process death
     *  keeps the speed. Bridge runs off the main thread — the
     *  service applies it there. Older web builds never call this. */
    @JavascriptInterface
    public void setPlaybackSpeed(final float speed) {
        int milli = Math.round(speed * 1000f);
        if (milli == sLastSpeedMilliSent) return;
        sLastSpeedMilliSent = milli;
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
        if (milliSpeed == sLastSpeedMilliSent) return;
        sLastSpeedMilliSent = milliSpeed;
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
     *  enqueued a second download onto the same file).
     *  Audit batch C: this used to be a plain volatile boolean set
     *  only AFTER dm.enqueue() on the UI thread, while the guard
     *  check ran on the bridge thread before runOnUiThread — a
     *  double-tap (or two bridge calls in one frame) both passed
     *  the check before either enqueue set the flag, so two
     *  downloads raced onto the same destination file. Now an
     *  AtomicBoolean CAS-acquired BEFORE posting/enqueueing (see
     *  tryAcquireUpdateDownload); every acquire path clears it on
     *  failure, and terminal handling clears it on completion. */
    private static final AtomicBoolean sUpdateDownloadInFlight = new AtomicBoolean(false);
    /** When the guard was acquired (elapsedRealtime). Only used to
     *  steal a guard whose start runnable was somehow lost before
     *  enqueue (no pending-download record after 60s) instead of
     *  wedging updates until process death. */
    private static volatile long sUpdateDownloadAcquiredAtMs = 0;

    /** CAS-acquire the one-download guard. True = caller owns the
     *  download slot and MUST clear it on every non-terminal exit
     *  (terminal handling clears it on completion). */
    private static boolean tryAcquireUpdateDownload() {
        if (!sUpdateDownloadInFlight.compareAndSet(false, true)) return false;
        sUpdateDownloadAcquiredAtMs = SystemClock.elapsedRealtime();
        return true;
    }

    private static void releaseUpdateDownload() {
        sUpdateDownloadInFlight.set(false);
    }
    /** Download id already terminally handled (receiver + progress
     *  poll can both report completion; handle exactly once). */
    private static volatile long sHandledDownloadId = -1;
    /** Fingerprint of the file currently being validated in the
     *  background, so 500ms progress polls don't queue duplicates. */
    private static volatile String sValidationInFlight = null;
    private static final String KEY_VALIDATED_FINGERPRINT = "validated_fingerprint";

    /** Link resolver native hai (2026-12-24): stream link
     *  nikaalna/garam rakhna/403 silent refresh/cache saafai/m4a
     *  preference aur id-less neighbour ka videoId match — sab
     *  native, web so jaye to bhi chalta hai. Web is capability
     *  ko dekh kar apna neighbour id search band kar deta hai
     *  (ek hi malik, do search nahi); purane APK par method hi
     *  nahi hai, web fallback waisa hi chalta hai. Dhun/UI web
     *  me hi hai — ye sirf link hisse ki capability hai. */
    @JavascriptInterface
    public boolean nativeLinkResolver() {
        return true;
    }

    /** Native trim (2027-01-02): queue payload ke per-entry
     *  trimStartMs/trimEndMs native samajhta hai — transition par
     *  trim-start seek, trim-end par background advance/repeat.
     *  Web is capability ko dekh kar apna foreground trim-end
     *  band kar deta hai (ek hi malik, double advance nahi);
     *  purane APK par method hi nahi, web enforce waisa hi. */
    @JavascriptInterface
    public boolean nativeTrimSupported() {
        return true;
    }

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
            int actual = apkArchiveVersionCodeCached(appContext, f);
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
    // 40-audit bridge: the web polls download progress every
    // 500ms and each poll called getDownloadedApkVersionCode
    // twice (directly + inside getUpdateDownloadProgress) —
    // two full APK archive parses per poll on the bridge
    // thread, queueing every other bridge call behind them.
    // Cache by file fingerprint (path+length+mtime); a changed
    // file re-parses. Only the version-code read is cached —
    // full validation still runs on its own path.
    private static volatile String sArchiveVersionKey;
    private static volatile int sArchiveVersionValue;

    private int apkArchiveVersionCodeCached(Context ctx, File apk) {
        try {
            if (apk == null || !apk.exists()) return 0;
            String key = apk.getAbsolutePath() + ":" + apk.length()
                    + ":" + apk.lastModified();
            if (key.equals(sArchiveVersionKey)) {
                return sArchiveVersionValue;
            }
            int value = apkArchiveVersionCode(ctx, apk);
            sArchiveVersionValue = value;
            sArchiveVersionKey = key;
            return value;
        } catch (Exception ignored) {
            return apkArchiveVersionCode(ctx, apk);
        }
    }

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
        // Audit batch C: mirror the web allowlist natively — the
        // bridge is callable by any JS in the WebView, so HTTPS
        // alone let any host serve the "update" APK. The installer
        // still enforces the signing cert; this keeps the download
        // itself on the project's own GitHub Pages host.
        try {
            Uri parsedUrl = Uri.parse(url);
            String host = parsedUrl.getHost();
            String path = parsedUrl.getPath();
            // 2026-12-25: version.json apkUrl raw.githubusercontent
            // par hai (swap aise likhta hai) — sirf apne repo path
            // ke liye allow, warna update dikhta/download hota hi nahi.
            boolean allowed = host != null && (host.equals("github.io")
                    || host.endsWith(".github.io")
                    || (host.equals("raw.githubusercontent.com") && path != null
                        && path.startsWith("/suryansh9016-bot/flute/")));
            if (!allowed) {
                sendUpdateResult("failed", "That update host is not allowed.");
                return;
            }
        } catch (Exception ignored) {
            sendUpdateResult("failed", "That update URL is not valid.");
            return;
        }
        if (versionCode > 0 && versionCode <= BuildConfig.VERSION_CODE) {
            sendUpdateResult("failed", "That update is not newer than the installed app.");
            return;
        }
        // Audit batch C: same sanity bound as web appUpdate.ts — a
        // typo'd/huge versionCode in version.json must never start
        // a download recorded under an impossible version.
        if (versionCode > 100_000) {
            sendUpdateResult("failed", "That update version is not valid.");
            return;
        }
        // Audit batch C: CAS-acquire BEFORE posting to the UI
        // thread / enqueueing. The old check-then-set-after-enqueue
        // let a double-tap enqueue twice onto the same file (the
        // second deleteDownloadedApk + enqueue raced the first and
        // overwrote the receiver id, losing completion).
        if (!tryAcquireUpdateDownload()) {
            // A download already owns the slot. If the recorded
            // download is actually terminal (lost receiver), handle
            // it now — that releases the guard — and retry the CAS
            // once instead of wedging forever.
            long pendingId = appContext.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                    .getLong(KEY_PENDING_DOWNLOAD_ID, -1);
            int st = pendingId >= 0 ? downloadStatus(pendingId) : -1;
            if (st == DownloadManager.STATUS_SUCCESSFUL
                    || st == DownloadManager.STATUS_FAILED) {
                handleDownloadComplete(appContext, pendingId);
            } else if (pendingId < 0
                    && SystemClock.elapsedRealtime() - sUpdateDownloadAcquiredAtMs > 60_000) {
                // Guard held >60s with no enqueue record: the start
                // runnable was lost before enqueue. Steal the slot.
                // (pendingId < 0 inside the first moments is just
                // the first tap not having enqueued yet — that is
                // the double-tap window and must NOT clear.)
                releaseUpdateDownload();
            }
            if (!tryAcquireUpdateDownload()) {
                sendUpdateResult("downloading", null);
                return;
            }
        }
        MainActivity a = activityRef.get();
        if (a == null) {
            releaseUpdateDownload();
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

    /** Enqueue the update download. Callers MUST already hold the
     *  sUpdateDownloadInFlight guard (tryAcquireUpdateDownload)
     *  before posting here — acquiring inside, after the UI-thread
     *  hop, is exactly the double-tap race batch C fixed. This
     *  method releases the guard on every failure exit; on success
     *  terminal handling (handleDownloadComplete /
     *  finishDownloadValidation) releases it. */
    private void startApkDownload(Context a, String url) {
        // Android 8+ (API 26): the per-source "Install unknown apps"
        // toggle gates every install. canRequestPackageInstalls() is
        // API 26+ so the SDK check is required (minSdk is 24).
        if (!canInstallPackages(a)) {
            releaseUpdateDownload();
            sendUpdateResult("needs-permission", null);
            // Settings screen may fail to open — the web already
            // shows the one-line explanation; the user can retry.
            openInstallPermissionSettings(a);
            return;
        }
        try {
            DownloadManager dm = (DownloadManager) a.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                // Audit batch C: release here too — with the guard
                // now acquired before enqueue, this exit would
                // otherwise wedge every later update tap.
                releaseUpdateDownload();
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
            // Guard already held since before the UI-thread hop
            // (batch C) — nothing to set after enqueue.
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
            releaseUpdateDownload();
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
                // Hunt 2026-12-23: this exit (and the catch below)
                // left the pending record in prefs while
                // sHandledDownloadId already claimed the id — the
                // progress poll could never re-handle it, and
                // getDownloadedApkVersionCode returns 0 while a
                // pending record exists, wedging the update card.
                // Clear the record like the terminal-failure path.
                releaseUpdateDownload();
                ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                        .remove(KEY_PENDING_DOWNLOAD_ID)
                        .remove(KEY_PENDING_VERSION).apply();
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
                releaseUpdateDownload();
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
            // Same wedge as the dm==null exit above: never leave a
            // pending record behind a claimed handled-id.
            releaseUpdateDownload();
            try {
                ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                        .remove(KEY_PENDING_DOWNLOAD_ID)
                        .remove(KEY_PENDING_VERSION).apply();
            } catch (Exception ignored) {
            }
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
                releaseUpdateDownload();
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
                    // Batch C: re-acquire before posting — between
                    // the release above and the UI-thread hop a
                    // user tap could otherwise enqueue a second
                    // download onto the same file.
                    if (!tryAcquireUpdateDownload()) {
                        sendUpdateResult("downloading", null);
                        return;
                    }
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
            releaseUpdateDownload();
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
            releaseUpdateDownload();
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
                if (url != null && tryAcquireUpdateDownload()) {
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
                        && tryAcquireUpdateDownload()) {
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
                if (!cursor.moveToFirst()) {
                    // Hunt 2026-12-23: DownloadManager has no row
                    // for the pending id (removed/cleared) — route
                    // through terminal handling so the pending
                    // record clears instead of wedging every poll.
                    handleDownloadComplete(appContext, id);
                    return "{\"status\":\"failed\"}";
                }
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
                sUpdateDownloadInFlight.set(true);
                sUpdateDownloadAcquiredAtMs = SystemClock.elapsedRealtime();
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
                     double durationMsRaw, String videoId) {
        final long durationMs = msFromDouble(durationMsRaw);
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.playNative(url, title, artist, artworkUrl, durationMs, videoId));
    }

    /** Native sleep timer (hunt 2026-12-23): the web hands its
     *  deadline here so the fire survives the activity/WebView
     *  being destroyed while native playback + card live on
     *  (recents-swipe). 0 / past / absurd = clear. Old web never
     *  calls this; old APK lacks it and the web call is optional. */
    @JavascriptInterface
    public void setSleepTimerDeadline(double deadlineMsRaw) {
        long deadline = Double.isFinite(deadlineMsRaw)
                ? Math.round(deadlineMsRaw) : 0;
        FlutePlaybackService.setSleepTimerDeadline(appContext, deadline);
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

    /** Native transport for the in-app player buttons
     *  (2026-12-25 user: "Kotlin me hi banao player ka background
     *  work — dabana/state native turant, web sirf dikhaye").
     *  Player Next/Prev/Play-Pause now run the EXACT native
     *  transport notification/headphone taps run
     *  (handleTransportCommand -> onNotificationNext/Prev/Toggle:
     *  repeat-one restart, Repeat-2 gate, repeat-all wrap,
     *  timeline seek+play, no pause flap, no web round-trip).
     *  The web only mirrors state from the native events
     *  (__fluteNativeTrackChanged / Playing / progress), same as
     *  a notification tap. Returns false when native is not the
     *  active engine — the web then runs its own path (YT
     *  fallback, id-less target search, queue-end Dhun refill,
     *  trim restart), so no rule is lost on those branches.
     *  Synchronous boolean like repeat2Tap: the web must know
     *  whether native took the tap before it decides to act. */
    @JavascriptInterface
    public boolean nativeNext() {
        try {
            return FlutePlaybackService.handleTransportCommand("next");
        } catch (Throwable t) {
            DiagnosticsLog.log("STATE", "nativeNext failed, web path: " + t);
            return false;
        }
    }

    @JavascriptInterface
    public boolean nativePrev() {
        try {
            return FlutePlaybackService.handleTransportCommand("prev");
        } catch (Throwable t) {
            DiagnosticsLog.log("STATE", "nativePrev failed, web path: " + t);
            return false;
        }
    }

    @JavascriptInterface
    public boolean nativePlayPause() {
        try {
            return FlutePlaybackService.handleTransportCommand("toggle");
        } catch (Throwable t) {
            DiagnosticsLog.log("STATE", "nativePlayPause failed, web path: " + t);
            return false;
        }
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
    public void seekTo(double positionMsRaw) {
        final long positionMs = msFromDouble(positionMsRaw);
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
    public void keepAliveStart(String title, String artist, String artworkUrl, double durationMsRaw) {
        final long durationMs = msFromDouble(durationMsRaw);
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
