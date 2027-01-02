package com.flute.music;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.Manifest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.MessageQueue;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.ValueCallback;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Flute — thin shell around the hosted Flute web app.
 *
 * Fast-development rule (same as Chaturanga): the app loads the live site,
 * so web edits go live with no new APK. The APK only changes when the
 * native shell itself changes (name, icon, permissions, playback).
 *
 * Audio is NOT played by the WebView. When the web app starts a streamed
 * song it hands the stream URL to the native player through the
 * "FluteNative" Javascript bridge (see FluteBridge + web/flute-native-bridge.js).
 * The native player is ExoPlayer inside FlutePlaybackService, so music keeps
 * playing with the screen off and the lock screen shows real controls.
 * Downloaded/YT songs keep playing in the WebView while the same
 * FlutePlaybackService session/card holds foreground in web mode.
 */
public class MainActivity extends Activity {

    /**
     * The hosted Flute site. This repo (flute-apk) and the web repo (flute)
     * are separate on purpose: push a web fix to the flute repo and this app
     * picks it up at once. If the web repo is ever renamed, change this one
     * line — and the same string in README.md.
     */
    static final String SITE_URL = "https://suryansh9016-bot.github.io/flute/";

    /** Seed copy of the web app in assets/www (current build at APK
     *  build time). Since 2026-12-22 it is served through
     *  FluteWebBundle under the real site origin — never loaded as
     *  file:// any more (that ancient copy had its own empty
     *  localStorage). Kept only so onPageFinished can still
     *  recognise an old restored history entry. */
    private static final String FALLBACK_URL = "file:///android_asset/www/index.html";

    // v1.4: BackgroundWebView reports VISIBLE while music is playing so
    // the YouTube iframe does not pause itself on lock/minimize.
    private BackgroundWebView webView;
    private boolean triedFallback = false;

    /** v1.8.15 (BUG 3): keep the bridge so onStart can nudge the web
     *  when a downloaded update is waiting (installer cancelled, or
     *  the download finished while backgrounded). */
    private FluteBridge fluteBridge;

    /** v1.7.5: the site gets up to 3 automatic retries (1s / 2s / 3s
     *  backoff) before the app admits defeat. A single transient
     *  main-frame failure on slow mobile data used to swap straight to
     *  the ancient bundled copy — that is the 2026-12-05 screenshot
     *  (green v2.7 UI, "Loading trending music..."). The retry count
     *  resets on every successful main-frame load. */
    private static final int MAX_SITE_RETRIES = 3;
    private int siteLoadAttempts = 0;
    private int rendererGoneCount = 0;
    private long rendererGoneWindowStartMs = 0;
    private final Handler retryHandler = new Handler(Looper.getMainLooper());

    /** v1.7.5: native offline screen (view_offline.xml), shown over the
     *  WebView only after the retries are exhausted. The bundled copy
     *  is offered there as an explicit choice, never loaded silently. */
    private View offlineView;
    private boolean offlineShown = false;

    /** Splash overlay (2026-12-23, user: "splash screen ke bad ek
     *  aur black screen ati h jo long time Tak rahti h"): the
     *  window-background splash only lives until the first frame,
     *  and the first frame is this activity's opaque black layout
     *  + an empty WebView — so the logo vanished instantly and
     *  pure black sat there until the web shell downloaded,
     *  parsed (1.6MB JS) and React painted Home. The overlay is
     *  the same splash_background drawable as a real view over
     *  the WebView, so splash -> logo -> Home is one continuous
     *  screen with no black gap and NO artificial hold: it hides
     *  the moment the web signals first paint (bridge
     *  splashDone), with bounded fallbacks so it can never stick:
     *  ON at cold launch (layout default visible) and on
     *  renderer-gone reload; clear-on-success = web splashDone;
     *  clear-on-failure = offline screen shown / main-frame
     *  error; expiry = #root-painted poll after onPageFinished (old
     *  web without the signal) and a hard 20s cap from arming; reader =
     *  hideSplash() only, idempotent; proof-clear = Diagnostics
     *  "splash hide reason=... after Xms" line. In-app reloads
     *  (reconnect, retry) do NOT reshow it — a painted page is
     *  already on screen then. */
    private View splashOverlay;
    private long splashArmedAtMs = 0;

    // Warm-up after first paint (2026-12-24 audit): pehle
    // onCreate+2.5s par disk-cache + NewPipe warm-up chalta
    // tha — slow phone par wahi samay first paint ka tha,
    // dono compete karte the. Ab hideSplash (web-first-paint
    // / page-finished-painted / offline / hard-cap — jo bhi
    // pehle paint ka saboot de) ke ~800ms baad, main thread
    // idle hone par. Idle kabhi na mile to 4s fallback —
    // warm-up khoye nahi. Ek hi baar per activity; onDestroy
    // callbacks + idle handler saaf karta hai. Warm-up khud
    // background thread par hai (FluteStreamResolver.warmUp).
    private boolean warmUpScheduled = false;
    private boolean warmUpDone = false;
    private final Handler warmUpHandler = new Handler(Looper.getMainLooper());
    private MessageQueue.IdleHandler warmUpIdleHandler = null;

    private void scheduleWarmUpAfterFirstPaint(String reason) {
        if (warmUpScheduled || warmUpDone) return;
        warmUpScheduled = true;
        DiagnosticsLog.log("ENGINE",
                "warm-up first-paint ke baad schedule (" + reason
                + ") — ~800ms + idle, first paint se compete nahi");
        warmUpHandler.postDelayed(() -> {
            warmUpIdleHandler = () -> {
                runWarmUpOnce("idle");
                return false; // ek baar, phir handler hata
            };
            try {
                Looper.myQueue().addIdleHandler(warmUpIdleHandler);
            } catch (Throwable ignored) {
                runWarmUpOnce("idle-register-fail");
            }
        }, 800);
        // Idle fallback: main thread lagatar busy rahe to bhi
        // warm-up 4s par chal jaye (first tap se pehle kaafi).
        warmUpHandler.postDelayed(
                () -> runWarmUpOnce("idle-fallback-4s"), 4800);
    }

    private void runWarmUpOnce(String how) {
        if (warmUpDone) return;
        warmUpDone = true;
        warmUpHandler.removeCallbacksAndMessages(null);
        if (warmUpIdleHandler != null) {
            try { Looper.myQueue().removeIdleHandler(warmUpIdleHandler); }
            catch (Throwable ignored) {
            }
            warmUpIdleHandler = null;
        }
        DiagnosticsLog.log("ENGINE", "warm-up chal raha hai (" + how + ")");
        try { FluteStreamResolver.warmUp(getApplicationContext()); }
        catch (Throwable ignored) {
        }
    }
    private final Handler splashHandler = new Handler(Looper.getMainLooper());
    private final Runnable splashHardCap =
            () -> hideSplash("hard-cap-20s");

    /** v1.7: Spotify imports queued until the web page is ready.
     *  A share / CSV intent can arrive before the site has loaded (or
     *  while it is still loading after a cold start); the web app's
     *  __fluteImport* handlers don't exist yet, so the payload waits
     *  here and is flushed from onPageFinished. */
    private boolean pageReady = false;
    /** Set by a main-frame onReceivedError, cleared on the next
     *  onPageStarted: the error page's onPageFinished must not
     *  mark the page ready (queued commands/imports would be
     *  delivered into the error page and lost). */
    private boolean mainFrameLoadFailed = false;
    private String pendingSpotifyUrl = null;
    private String pendingSpotifyTracksJson = null;
    private String pendingExternalLink = null;

    /** Engagement notifications: true while the activity is started
     *  (on screen / unlocked). An alarm due while Flute is on screen
     *  defers instead of interrupting (EngagementNotifications). */
    private static volatile boolean sForeground = false;

    static boolean isForeground() {
        return sForeground;
    }

    /** Android 13+ (targetSdk 34): notifications are off by default for a
     *  fresh install until the user grants POST_NOTIFICATIONS. Without it
     *  the KeepAlive foreground service still runs, but its notification
     *  is silently hidden from the drawer — exactly the "no notification
     *  at all" symptom. Asked once on launch and again on first play. */
    private static final int REQUEST_NOTIFICATIONS = 1001;

    /** v1.8.16 (item 3): request code for the WebView file chooser
     *  (playlist "Change cover" / Spotify CSV picker). 1001 is already
     *  taken by REQUEST_NOTIFICATIONS; no onActivityResult existed
     *  before this, so 1002 cannot collide with anything. */
    private static final int REQUEST_FILE_CHOOSER = 1002;

    /** v1.8.16 (item 3): pending WebView file-chooser callback — set
     *  in onShowFileChooser, delivered (or nulled on cancel) in
     *  onActivityResult. */
    private ValueCallback<Uri[]> pendingFileChooserCallback;

    /** True once the system notification-permission prompt has been
     *  shown at least once. shouldShowRequestPermissionRationale() is
     *  false BOTH before the first ask and after a permanent denial, so
     *  this flag is what tells the two apart. */
    private boolean notificationPermissionAsked = false;
    private boolean notificationOffToastShown = false;

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) return;
        // Permanently denied ("Don't ask again" / denied twice): the
        // system silently ignores further requests, so point the user at
        // Settings instead of failing silently — this is the "it never
        // asked me" symptom (2026-12-04).
        if (notificationPermissionAsked
                && !shouldShowRequestPermissionRationale(
                        Manifest.permission.POST_NOTIFICATIONS)) {
            // Audit: once per activity — this ran on every
            // keepAliveStart, toasting over every downloaded song.
            if (notificationOffToastShown) return;
            notificationOffToastShown = true;
            Toast.makeText(this,
                    "Notifications are off — enable them in Settings > Apps > Flute > Notifications",
                    Toast.LENGTH_LONG).show();
            return;
        }
        notificationPermissionAsked = true;
        try {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        } catch (Exception ignored) {
            // e.g. called while backgrounded — the service still runs,
            // its notification just stays hidden until the user grants it
            // in Settings.
        }
    }

    /** Settings / first-launch prompt entry (web bridge): the user
     *  tapped "Allow" explicitly, so if the system prompt can no
     *  longer be shown (permanent denial / pre-13 notifications
     *  off) open the app notification settings instead of a toast
     *  that goes nowhere. */
    void requestNotificationPermissionFromUi() {
        runOnUiThread(() -> {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                                != PackageManager.PERMISSION_GRANTED
                        && !(notificationPermissionAsked
                                && !shouldShowRequestPermissionRationale(
                                        Manifest.permission.POST_NOTIFICATIONS))) {
                    notificationPermissionAsked = true;
                    requestPermissions(
                            new String[]{Manifest.permission.POST_NOTIFICATIONS},
                            REQUEST_NOTIFICATIONS);
                    return;
                }
                // Granted already, permanently denied, or pre-13:
                // the settings screen is the only place left to change it.
                Intent intent = new Intent(
                        android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                intent.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,
                        getPackageName());
                try {
                    startActivity(intent);
                } catch (Exception e) {
                    Intent fallback = new Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(fallback);
                }
            } catch (Exception ignored) {
            }
        });
    }

    // Volatile: isControllerConnected() may read these off the
    // main thread; every WRITE happens on the main thread only
    // (connect/disconnect are main-confined, 2026-12-23).
    private volatile ListenableFuture<MediaController> controllerFuture;
    private volatile MediaController mediaController;

    private final Handler progressHandler = new Handler(Looper.getMainLooper());
    private final Runnable progressRunnable = new Runnable() {
        @Override
        public void run() {
            reportProgress();
            // Hunt 2026-12-23: onStop keeps this loop while native
            // plays, but it reposted unconditionally — pause/end
            // from the notification while backgrounded left a 1s
            // main-thread timer running until the next onStart.
            // Stop when backgrounded and nothing is sounding;
            // onStart reposts, and the service heartbeat owns the
            // persisted position meanwhile.
            boolean sounding = false;
            try {
                sounding = FlutePlaybackService.isNativePlaying()
                        || FlutePlaybackService.isWebEnginePlaying();
            } catch (Throwable ignored) {
            }
            if (sForeground || sounding) {
                progressHandler.postDelayed(this, 1000);
            }
        }
    };

    /** Lets FluteActionReceiver (notification buttons, keep-alive mode) reach us. */
    private static WeakReference<MainActivity> currentInstance = new WeakReference<>(null);

    static MainActivity getCurrent() {
        MainActivity a = currentInstance.get();
        // Audit (2026-12-16): a destroyed/finishing activity was
        // still returned, so notification/heart commands were
        // "delivered" into a dead WebView instead of taking the
        // queue-and-relaunch path. Treat it as gone.
        if (a == null || a.isDestroyed() || a.isFinishing()) return null;
        return a;
    }

    /** v1.7.1: version-gated WebView cache bust (see clearCacheOnUpdate). */
    private static final String UPDATE_PREFS = "flute_update";
    private static final String KEY_LAST_VERSION_CODE = "last_version_code";

    /** Crash reports: where the uncaught-exception handler saves the
     *  last trace, and the key the web Diagnostics section reads back
     *  through FluteBridge.getLastCrash(). */
    static final String CRASH_PREFS = "flute_crash";
    static final String CRASH_KEY = "flute_last_crash";
    private static boolean crashCatcherInstalled = false;

    /**
     * Crash catcher (2026-12-04): the app kept dying on song tap on the
     * user's Android 11 phone with no logcat available, so every fix so
     * far was a guess. This handler — installed FIRST, before anything
     * else in onCreate — saves the full stack trace + time + thread into
     * SharedPreferences (synchronous commit, so the write survives the
     * process dying a moment later) and then chains to the previous
     * default handler so the app still dies visibly. It must never
     * itself throw: everything is wrapped, and a failed save just means
     * no report, never a second crash.
     *
     * Static + idempotent (2026-12-17): FluteApplication installs it
     * at process start so cold starts that never create MainActivity
     * (FCM wake, media-button resumption, playback service) still
     * leave a crash report; MainActivity.onCreate calls it again as
     * a no-op. The guard stops handler-chaining onto itself.
     */
    static synchronized void installCrashCatcher(Context context) {
        if (crashCatcherInstalled || context == null) return;
        crashCatcherInstalled = true;
        final Context appContext = context.getApplicationContext();
        try {
            final Thread.UncaughtExceptionHandler prev =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                try {
                    StringWriter sw = new StringWriter();
                    PrintWriter pw = new PrintWriter(sw);
                    try {
                        throwable.printStackTrace(pw);
                    } catch (Throwable ignored) {
                    }
                    pw.flush();
                    String when;
                    try {
                        when = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                                .format(new Date());
                    } catch (Throwable ignored) {
                        when = "unknown time";
                    }
                    String trace = "Flute " + BuildConfig.VERSION_NAME
                            + " (code " + BuildConfig.VERSION_CODE + ") · "
                            + when + " · thread " + thread.getName() + "\n"
                            + sw.toString();
                    if (trace.length() > 12000) trace = trace.substring(0, 12000);
                    try {
                        appContext.getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                                .edit().putString(CRASH_KEY, trace).commit();
                    } catch (Throwable ignored) {
                    }
                } catch (Throwable ignored) {
                }
                if (prev != null) {
                    try {
                        prev.uncaughtException(thread, throwable);
                    } catch (Throwable ignored) {
                    }
                } else {
                    try {
                        android.os.Process.killProcess(android.os.Process.myPid());
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * v1.7.1: the WebView HTTP cache survives app updates (same app data
     * dir), so an updated APK can keep showing the previous web build.
     * That is exactly the 1.7 report — no Sources toggle, no Browse My
     * Spotify, songs stopping after ~1 second — which is the stale v1.5
     * bundle (1px YT container, no toggle, no importer). On a version
     * change, clear the HTTP cache once so the fresh site loads.
     * clearCache(true) touches ONLY the HTTP cache — localStorage and
     * IndexedDB (likes, playlists, downloads) are left alone.
     * Note: this does not clear the service worker's Cache Storage —
     * the worker is network-first for navigations, so once the HTTP
     * cache is gone the next load fetches fresh and re-caches that.
     */
    /** #35: memory pressure — drop the WebView RAM cache ONLY
     *  (clearCache(false): disk HTTP cache + FlutePhotoCache
     *  disk photo cache dono rehte hain, page/playback
     *  untouched). UI thread only.
     *  Baaki-34MB (2026-12-30): log me 6 minute me 15+ trim
     *  aaye, Application + Service dono yahi bulate the — RAM
     *  cache baar-baar udne se wahi cover photo dobara decode/
     *  download hoti thi. Ab 5 minute me ek baar se zyada
     *  nahi; disk cache trim par KABHI nahi udta (sirf
     *  clearCacheOnUpdate, version badalne par ek baar). */
    private static volatile long sLastTrimCacheDropMs = 0L;
    void dropWebViewCacheForTrim(int level) {
        // Click-restart guard (2027-01-01): foreground me gaana/
        // station/mini click ke pal trim aaye aur WebView RAM
        // cache ud jaye to cover/JS dobara decode hota hai —
        // memory spike, renderer death, site reload, queue
        // restart jaisa lagta tha. Foreground me sirf CRITICAL
        // (15+) par; background/UI-hidden par pehle jaisa.
        // Artist/alternate cache caller pehle hi saaf kar chuka
        // hota hai, woh halka hai aur waisa hi raha.
        if (sForeground && level < 15) {
            DiagnosticsLog.log("STATE",
                    "trim level=" + level + " foreground — WebView"
                    + " cache nahi udaya (click/reload guard)");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - sLastTrimCacheDropMs < 5 * 60_000L) {
            return;
        }
        sLastTrimCacheDropMs = now;
        try {
            DiagnosticsLog.log("STATE",
                    "trim: WebView RAM cache saaf (disk/photo"
                    + " disk cache untouched, 5min throttle)");
            runOnUiThread(() -> {
                try {
                    if (webView != null) webView.clearCache(false);
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void clearCacheOnUpdate() {
        try {
            int lastVersion = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE)
                    .getInt(KEY_LAST_VERSION_CODE, -1);
            if (lastVersion != -1 && lastVersion != BuildConfig.VERSION_CODE) {
                if (webView != null) webView.clearCache(true);
                // Downloaded web bundle purane APK ka ho sakta hai
                // aur naye seed ko shadow karta tha (2026-12-23).
                // SW Cache Storage web taraf v4 cache naam se
                // flush hota hai; yahan bundle saaf karo.
                FluteWebBundle.invalidateDownloadedBundle(this);
            }
            if (lastVersion != BuildConfig.VERSION_CODE) {
                getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE)
                        .edit().putInt(KEY_LAST_VERSION_CODE, BuildConfig.VERSION_CODE).apply();
            }
        } catch (Exception ignored) {
            // A failed cache check must never block launch.
        }
    }

    /**
     * v1.7.5: site loading with retries + a native offline screen.
     * loadSite() is the only way the hosted site is (re)loaded: it
     * resets the retry counter and hides the offline screen first, so
     * a pending retry Runnable from an older attempt can tell it has
     * been superseded (it captures the attempt count and no-ops when
     * the count no longer matches).
     */
    private void loadSite() {
        siteLoadAttempts = 0;
        // Audit: triedFallback was never reset — after choosing
        // the bundled copy once, every later site load (Retry /
        // reconnect) had its main-frame errors swallowed by the
        // triedFallback guard and showed the raw Android error
        // page with no offline screen. A site load is a site load.
        triedFallback = false;
        // A site load means network first again — the offline
        // bundle only serves when offline or explicitly forced.
        FluteWebBundle.setForceLocal(false);
        FluteWebBundle.clearServedLocalShell();
        // A pending auto-retry from the previous load must not
        // reload over this one (its attempt number can collide
        // with the new load's first retry).
        retryHandler.removeCallbacksAndMessages(null);
        pageReady = false;
        hideOfflineView();
        try {
            if (webView != null) webView.loadUrl(SITE_URL);
        } catch (Exception ignored) {
        }
    }

    /** Reload guard (audit 2026-12-24): automatic site reloads
     *  (connectivity wapas, foreground par force-local chhodna,
     *  main-frame HTTP error) bina playing-check ke chalte the.
     *  Native gaana adopt ho jata tha, par web-engine (iframe)
     *  gaana reload par ruk kar boot-resume se dobara extract
     *  hota tha — beech me khamoshi + UI reset. Ab bajte/buffer
     *  hote gaane par auto-reload SKIP: caller ke flags
     *  (offlineShown / servedLocalShell / forceLocal) waise ke
     *  waise rehte hain kyunki loadSite() hi unhe saaf karta
     *  hai, to agla foreground/connectivity trigger paused par
     *  load kar dega. User ka Retry button aur renderer-gone
     *  recovery is guard se bahar hain (ek user ki marzi, dusre
     *  me renderer pehle hi mar chuka hai). Fail-closed:
     *  state padhne me gadbad = playing maano, reload nahi. */
    private boolean loadSiteIfNotPlaying(String why) {
        boolean playing;
        try {
            playing = FlutePlaybackService.isActuallyPlaying()
                    || FlutePlaybackService.isBufferingCurrent();
        } catch (Throwable t) {
            playing = true;
        }
        if (playing) {
            DiagnosticsLog.log("WEB", "auto site reload SKIP (" + why
                    + ") — gaana baj/buffer raha hai, agle trigger par hoga");
            return false;
        }
        loadSite();
        return true;
    }

    /** Inflate the offline overlay (view_offline.xml) on top of the
     *  WebView and wire its two buttons. Called once in onCreate. */
    private void setupOfflineView() {
        try {
            offlineView = getLayoutInflater().inflate(R.layout.view_offline, null);
            offlineView.setVisibility(View.GONE);
            ViewGroup root = findViewById(android.R.id.content);
            if (root != null) root.addView(offlineView);
            offlineView.findViewById(R.id.offline_retry)
                    .setOnClickListener(v -> loadSite());
            offlineView.findViewById(R.id.offline_use_bundled)
                    .setOnClickListener(v -> useBundledCopy());
        } catch (Exception ignored) {
            // No offline screen is better than a crash at launch;
            // the old toast-only path still applies below.
            offlineView = null;
        }
    }

    /** v1.8.25: when connectivity returns while the offline
     *  screen is up, reload the site automatically. */
    private android.net.ConnectivityManager.NetworkCallback netCallback;

    private void watchConnectivity() {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null || netCallback != null) return;
            netCallback = new android.net.ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(android.net.Network network) {
                    // Connectivity back: refresh the downloaded
                    // offline copy too, so the next offline launch
                    // is the latest web.
                    FluteWebBundle.maybeRefresh(MainActivity.this);
                    // servedLocalShell: the offline shell was served
                    // silently at cold launch (no error, no offline
                    // screen), so neither flag above is set — without
                    // this, that page (home shelves fetched with no
                    // network = blank homepage) sticks even after
                    // connectivity returns. loadSite() clears it, so
                    // a later network flap does not reload again.
                    if (offlineShown || triedFallback
                            || FluteWebBundle.servedLocalShell()) {
                        runOnUiThread(() -> {
                            // Also leave the bundled copy behind
                            // when connectivity returns — otherwise
                            // the ancient app sticks until restart.
                            if (offlineShown || triedFallback
                                    || FluteWebBundle.servedLocalShell()) {
                                loadSiteIfNotPlaying(
                                        "connectivity wapas");
                            }
                        });
                    }
                }
            };
            cm.registerDefaultNetworkCallback(netCallback);
        } catch (Exception ignored) {
            // Night hunt 2026-12-17: the field was assigned BEFORE
            // register, so one transient register failure left a
            // non-null netCallback whose callback was never
            // registered — every later watchConnectivity() call
            // early-returned on the null check and offline-recovery
            // auto-reload stayed dead for the process lifetime (and
            // onDestroy later unregistered a never-registered
            // callback). Null it so the next call can retry.
            netCallback = null;
        }
    }

    /** Arm the splash overlay hard cap. Called at cold launch
     *  (overlay already visible from the layout) and when the
     *  renderer dies and the site reloads from black. */
    private void armSplashOverlay() {
        splashArmedAtMs = System.currentTimeMillis();
        splashHandler.removeCallbacks(splashHardCap);
        // 20s, not 8s (2026-12-23 "no black screen afterwards"):
        // a slow first launch (no cached shell, slow network)
        // could still be painting at 8s, and hiding then revealed
        // an empty black WebView. The overlay stays until real
        // paint; offline/error screens replace it sooner, and
        // 20s is the never-stick bound.
        splashHandler.postDelayed(splashHardCap, 20000);
    }

    /** Hide the splash overlay exactly once per arming. Reasons:
     *  web-first-paint (bridge splashDone, the normal path),
     *  page-finished (old web without the signal), offline/error
     *  (offline screen takes over), hard-cap-20s (never stick). */
    void hideSplash(String reason) {
        splashHandler.removeCallbacks(splashHardCap);
        // First paint ka saboot yahi hai (web-first-paint /
        // painted poll / offline screen / hard-cap): warm-up
        // ab iske baad idle par, paint se compete kiye bina.
        scheduleWarmUpAfterFirstPaint(reason);
        final View overlay = splashOverlay;
        if (overlay == null || overlay.getVisibility() != View.VISIBLE) return;
        DiagnosticsLog.log("WEB", "splash hide reason=" + reason
                + " after " + (System.currentTimeMillis() - splashArmedAtMs)
                + "ms");
        // Smooth handover (2026-12-23 "splash screen smooth
        // banana" + "no black screen afterwards"): Home is
        // already painted underneath (hide only fires on first
        // paint), so a short alpha crossfade is logo -> Home in
        // one motion — no snap, no black frame between. The
        // logo itself never moves/scales. Taps pass through
        // from the first fade frame.
        overlay.setClickable(false);
        overlay.setFocusable(false);
        overlay.animate().cancel();
        overlay.animate().alpha(0f).setDuration(200)
                .withEndAction(() -> {
                    overlay.setVisibility(View.GONE);
                    overlay.setAlpha(1f);
                    overlay.setClickable(true);
                    overlay.setFocusable(true);
                }).start();
    }

    /** Old-web splash fallback: hide only once #root has real
     *  committed content (never onto empty black), polling every
     *  120ms. Stops when the overlay is gone (splashDone won) or
     *  the hard cap fires. */
    private void checkSplashPainted() {
        final View overlay = splashOverlay;
        if (overlay == null || overlay.getVisibility() != View.VISIBLE) return;
        try {
            webView.evaluateJavascript(
                    "(function(){var r=document.getElementById('root');"
                            + "return !!(r&&r.childElementCount>0);})()",
                    value -> {
                        if ("true".equals(value)) {
                            hideSplash("page-finished-painted");
                        } else {
                            splashHandler.postDelayed(
                                    this::checkSplashPainted, 120);
                        }
                    });
        } catch (Exception ignored) {
            // WebView gone mid-check; hard cap still bounds it.
        }
    }

    /** Renderer died: the WebView is black again, so the logo
     *  comes back while the site reloads (bounded by the cap). */
    private void reshowSplashOverlay() {
        if (splashOverlay != null) {
            splashOverlay.animate().cancel();
            splashOverlay.setAlpha(1f);
            splashOverlay.setClickable(true);
            splashOverlay.setFocusable(true);
            splashOverlay.setVisibility(View.VISIBLE);
        }
        armSplashOverlay();
    }

    private void showOfflineView() {
        offlineShown = true;
        // The offline screen replaces the splash — never stack
        // the logo over its Retry buttons.
        hideSplash("offline-screen");
        try {
            if (offlineView != null) offlineView.setVisibility(View.VISIBLE);
        } catch (Exception ignored) {
        }
    }

    private void hideOfflineView() {
        offlineShown = false;
        try {
            if (offlineView != null) offlineView.setVisibility(View.GONE);
        } catch (Exception ignored) {
        }
    }

    /** Offline copy (2026-12-22): NOT the ancient bundled app any
     *  more. The latest web shell downloaded into the phone
     *  (FluteWebBundle; seed copy in assets/www before the first
     *  download) is served under the real site origin, so library,
     *  liked, downloads and queue are the same as online. Reached
     *  from the offline screen's button, or automatically once
     *  site retries are exhausted — offline cold launch never
     *  reaches here at all, the intercept serves the shell
     *  directly with no error and no offline screen. */
    private void useBundledCopy() {
        triedFallback = true;
        hideOfflineView();
        try {
            FluteWebBundle.setForceLocal(true);
            if (webView != null) webView.loadUrl(SITE_URL);
            Toast.makeText(this,
                    "Offline — latest downloaded copy chal rahi hai",
                    Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashCatcher(this);
        // v1.6: NewPipeExtractor for ad-free native audio. Guarded — a
        // failed init must never block launch; extraction just reports
        // failure later and the web falls back to the YT.Player path.
        try {
            FluteStreamResolver.init();
            // Warm-up yahan NAHI (2026-12-24 audit): onCreate+2.5s
            // wala warm-up slow phone par first paint se compete
            // karta tha. Ab hideSplash (first paint) ke baad
            // ~800ms + idle par — scheduleWarmUpAfterFirstPaint.
            // First tap phir bhi garam cache/NewPipe payega,
            // kyunki paint ke baad idle aam taur par tap se
            // pehle mil jata hai; 4s fallback bhi hai.
        } catch (Throwable ignored) {
        }
        currentInstance = new WeakReference<>(this);
        setContentView(R.layout.activity_main);

        // v1.7.6: system navigation bar must match the app's black theme
        // (it rendered white with dark icons). The theme sets the colour
        // too; this re-asserts it at runtime and clears the light-nav
        // flag so the 3-button icons render light on black.
        // setNavigationBarColor is API 21+ (minSdk 24); the light-nav
        // flag is API 26+, hence the guard — both apply on API 30.
        getWindow().setNavigationBarColor(0xFF000000);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                    & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }

        ensureNotificationPermission();

        webView = findViewById(R.id.webview);
        // Splash overlay is visible from the layout (cold launch);
        // arm its 20s hard cap now. Hides on web first-paint
        // signal, page-finished fallback, or offline screen.
        splashOverlay = findViewById(R.id.splash_overlay);
        armSplashOverlay();

        // v1.7.5: offline screen overlay (Retry / Use offline copy).
        setupOfflineView();
        watchConnectivity();

        // v1.7.1: clear the WebView HTTP cache once when the app was
        // updated, before the site loads (see clearCacheOnUpdate).
        clearCacheOnUpdate();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // Lightweight (2026-12-24): WebSQL (setDatabaseEnabled)
        // Chrome 119+ me hai hi nahi, app use bhi nahi karta —
        // band. Form-data save + geolocation bhi band: app ko
        // dono nahi chahiye, WebView ka bojh/disk kam.
        // DOM storage (localStorage library/queue) waisa hi ON.
        settings.setDatabaseEnabled(false);
        settings.setSaveFormData(false);
        settings.setGeolocationEnabled(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        // Let the site play audio without needing a first tap.
        settings.setMediaPlaybackRequiresUserGesture(false);
        // v1.2: streams are https, but be explicit — never block mixed
        // content from a stream host. A WebChromeClient keeps media
        // playback from being silently dropped by the WebView.
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        // v1.8.16 (item 3): onShowFileChooser — the plain
        // new WebChromeClient() here had NO override, so the base
        // implementation returned false and the WebView never showed a
        // file chooser for ANY <input type=file>. That is why tapping
        // "Change cover" on a playlist (and the CSV picker in
        // SpotifyImportDialog, which uses the identical hidden-input +
        // .click() pattern) silently did nothing. The override below
        // launches a system picker and hands the chosen Uri(s) back
        // through the callback in onActivityResult.
        webView.setWebChromeClient(new WebChromeClient() {
            @SuppressWarnings("deprecation") // startActivityForResult:
            // the Activity Result API would need a launcher registered
            // before onCreate; the classic call still works on API 34.
            @Override
            public boolean onShowFileChooser(WebView webView,
                                             ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                // A second tap while a chooser is already open must not
                // leak the first callback — resolve it with null first,
                // or its page would hang forever waiting for a result
                // that never comes.
                if (pendingFileChooserCallback != null) {
                    pendingFileChooserCallback.onReceiveValue(null);
                    pendingFileChooserCallback = null;
                }
                pendingFileChooserCallback = filePathCallback;

                // The web app's two uses: accept="image/*" (playlist
                // cover) and accept=".csv" (Spotify CSV import). Take
                // the first non-empty accept type; a ".csv"-style
                // extension accept is not a MIME type, so map it to
                // text/csv instead of passing it to the intent.
                String type = "*/*";
                if (fileChooserParams != null) {
                    String[] acceptTypes = fileChooserParams.getAcceptTypes();
                    if (acceptTypes != null) {
                        for (String a : acceptTypes) {
                            if (a != null && !a.isEmpty()) {
                                type = a;
                                break;
                            }
                        }
                    }
                }
                if (type.startsWith(".")) {
                    type = ".csv".equalsIgnoreCase(type) ? "text/csv" : "*/*";
                }
                boolean multiple = fileChooserParams != null
                        && fileChooserParams.getMode()
                                == FileChooserParams.MODE_OPEN_MULTIPLE;

                Intent intent;
                // Android 13+ (API 33): the standard photo picker for
                // images — no storage permission, no file-manager
                // detour. On API 30 (the user's Android 11 phone) the
                // picker does not exist, so ACTION_GET_CONTENT is the
                // path there AND for non-image types (CSV) on every
                // version. Both return a content:// Uri the WebView can
                // read through the grant — no READ_EXTERNAL_STORAGE /
                // READ_MEDIA_IMAGES permission is needed on any API
                // level, which is why the manifest is untouched.
                if (type.startsWith("image/")
                        && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent = new Intent(MediaStore.ACTION_PICK_IMAGES);
                    intent.setType("image/*");
                    if (multiple) {
                        intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 10);
                    }
                } else {
                    intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType(type);
                    if (multiple) {
                        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    intent = Intent.createChooser(intent, "Choose a file");
                }
                try {
                    startActivityForResult(intent, REQUEST_FILE_CHOOSER);
                } catch (ActivityNotFoundException e) {
                    pendingFileChooserCallback = null;
                    filePathCallback.onReceiveValue(null);
                    return false;
                }
                return true;
            }
        });

        // The bridge the web app talks to: window.FluteNative.play(...) etc.
        // Only exists inside this APK — in a browser the same site just
        // plays through <audio> as before.
        fluteBridge = new FluteBridge(this);
        webView.addJavascriptInterface(fluteBridge, "FluteNative");

        // Direct-download escape hatch (2026-12-17): the update
        // banner's Direct download link bypasses the bridge
        // updater; hand .apk downloads to DownloadManager so the
        // WebView does not navigate to a blank page. User taps
        // the downloaded file to install.
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            try {
                android.app.DownloadManager.Request req =
                        new android.app.DownloadManager.Request(android.net.Uri.parse(url));
                req.setMimeType("application/vnd.android.package-archive");
                req.setNotificationVisibility(
                        android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                req.setDestinationInExternalPublicDir(
                        android.os.Environment.DIRECTORY_DOWNLOADS, "flute-latest.apk");
                android.app.DownloadManager dm = (android.app.DownloadManager)
                        getSystemService(android.content.Context.DOWNLOAD_SERVICE);
                if (dm != null) dm.enqueue(req);
            } catch (Throwable ignored) {}
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                // Offline shell: latest web downloaded into the
                // phone, served under the site origin. Online this
                // answers NOTHING (network + service worker run as
                // before 1.8.74 — see FluteWebBundle class doc,
                // blank-homepage report); offline/forced-local it
                // serves the whole shell, version.json never.
                // Data-usage ginti sirf (bytes yahan nahi milte):
                // Baaki kis category me gaya, iska suraag.
                try {
                    FluteDataUsage.noteWebViewRequest(
                            request.getUrl() == null ? ""
                                    : request.getUrl().toString());
                } catch (Throwable ignored) {}
                WebResourceResponse local =
                        FluteWebBundle.intercept(MainActivity.this, request);
                if (local != null) return local;
                // Photo disk cache (2026-12-30 Baaki 34MB): cover/
                // avatar photo native disk cache se, bytes host-
                // wise gine jate hain, trim par disk nahi udta —
                // wahi HD photo baar-baar net nahi khaati. Fail
                // par null = WebView khud lata hai, photo dikhegi.
                WebResourceResponse photo =
                        FlutePhotoCache.intercept(MainActivity.this, request);
                return photo != null ? photo
                        : super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageStarted(WebView view, String url,
                                      android.graphics.Bitmap favicon) {
                mainFrameLoadFailed = false;
                // Night hunt: a reload that does not go through
                // loadSite() (404.html redirect, restoreState, JS
                // location reload) left pageReady=true from the
                // old page, so drainPendingNativeCommand consumed
                // the queued lockscreen tap and evaluated it into
                // a page with no __fluteNativeCommand handler yet
                // — tap silently lost. Not ready until the new
                // page finishes. (SPA pushState does not fire
                // onPageStarted, so in-app navigation is safe.)
                pageReady = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // Audit: only the app root (or the bundled copy)
                // counts as ready. A 404.html SPA-redirect page and
                // the raw error page also fire onPageFinished under
                // the site URL — marking ready there drained queued
                // lockscreen commands / Spotify imports into a page
                // with no handlers, losing them.
                boolean appPage = url != null && (url.equals(SITE_URL)
                        || url.startsWith(SITE_URL + "?")
                        || url.startsWith(SITE_URL + "#")
                        || url.startsWith(SITE_URL + "index.html")
                        || url.equals(FALLBACK_URL));
                if (!appPage || mainFrameLoadFailed) return;
                // Splash fallback for web builds without the
                // first-paint signal: poll until React has actually
                // committed into #root, then hide. The old blind
                // page-finished+600ms could hide onto an empty
                // black page on a slow phone ("no black screen
                // afterwards"). New web hides earlier via
                // splashDone; the poll then no-ops (already GONE).
                // Bounded by the 20s hard cap.
                checkSplashPainted();
                // v1.7: a share / CSV intent that arrived while the app
                // was cold is queued until the page — and its
                // __fluteImport* handlers — actually exists.
                pageReady = true;
                // v1.7.5: the site loaded — a retry (or the offline
                // screen's Retry) worked, so the failure loop is over.
                if (url != null && url.startsWith(SITE_URL)) {
                    siteLoadAttempts = 0;
                    hideOfflineView();
                }
                // Site is up: make sure the offline copy on the
                // phone is this latest web (throttled inside, one
                // small index check when unchanged).
                if (url != null && url.startsWith(SITE_URL)) {
                    FluteWebBundle.maybeRefresh(MainActivity.this);
                }
                deliverPendingSpotifyImports();
                deliverPendingEngagementTap();
                // v1.8.13 (BUG 1): a lockscreen command that arrived
                // while the activity was gone was queued in the
                // service — deliver it now that the web handlers
                // exist. Only 'next' / 'prev-back' / 'toggle' ever
                // land here (see FlutePlaybackService).
                drainPendingNativeCommand();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                // v1.7.5: the main-frame guard was ALREADY here — a
                // subresource failure never triggered the fallback, so
                // the 2026-12-05 incident was a genuine main-frame
                // failure (transient DNS / connect / timeout on slow
                // mobile data) met with ZERO retries: the first error
                // swapped straight to the ancient bundled copy and
                // triedFallback never reset. Now: retry the site up to
                // 3 times (1s / 2s / 3s backoff), and only then show
                // the native offline screen. The bundled copy is never
                // loaded from here any more — only the user can choose
                // it, from that screen (see useBundledCopy).
                if (!request.isForMainFrame() || triedFallback) return;
                // Audit: offlineShown used to be in the guard above,
                // so the FIRST error showed the offline screen and
                // every auto-retry's error was swallowed — only one
                // of the three retries ever ran.
                mainFrameLoadFailed = true;
                pageReady = false;
                // v1.8.25: show the Flute offline screen IMMEDIATELY —
                // the raw Android "Web page not available" error page
                // must never be visible while retries run behind it.
                showOfflineView();
                if (siteLoadAttempts < MAX_SITE_RETRIES) {
                    siteLoadAttempts++;
                    if (siteLoadAttempts == 1) {
                        Toast.makeText(MainActivity.this,
                                "Connection hiccup — retrying…",
                                Toast.LENGTH_SHORT).show();
                    }
                    final int attempt = siteLoadAttempts;
                    retryHandler.postDelayed(() -> {
                        // Superseded by a newer load (Retry button,
                        // successful load) — don't reload over it.
                        if (siteLoadAttempts != attempt || triedFallback) return;
                        try {
                            if (webView != null) webView.loadUrl(SITE_URL);
                        } catch (Exception ignored) {
                        }
                    }, 1000L * attempt);
                } else if (FluteWebBundle.hasLocalShell(MainActivity.this)) {
                    // Retries exhausted and a latest copy is on the
                    // phone: open it instead of parking the user on
                    // the offline screen (2026-12-22). It is the
                    // same app/origin, just served locally.
                    DiagnosticsLog.log("WEB", "site unreachable after retries "
                            + "— opening downloaded offline copy");
                    useBundledCopy();
                } else {
                    showOfflineView();
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                            WebResourceResponse errorResponse) {
                // v1.7.7: native safety net for a stale deep link after
                // the process was killed (e.g. /flute/search restored
                // from recents after a long idle): Pages has no SPA
                // fallback, so the user gets a raw GitHub 404 page.
                // A main-frame HTTP error on any URL other than the app
                // root reloads the root instead. Same guard discipline
                // as onReceivedError: main frame only, never while the
                // offline screen is up or the bundled copy is in use,
                // and never redirect the root onto itself (that would
                // loop if the site itself is down — a root 404 just
                // stays on screen, same as before). loadSite() resets
                // the retry counter, so a flaky root gets the normal
                // retry/offline treatment from there.
                // v1.9.12: a 404 on a VALID in-app route (e.g.
                // /flute/queue) is NOT a stale link — GitHub Pages
                // serves 404.html with a 404 status for every deep
                // link, and 404.html saves the route to sessionStorage
                // and redirects to /flute/ so the app restores it.
                // The old code reloaded the root BEFORE that redirect
                // could run, which also wiped the in-memory queue
                // (the 2026-12-05 "Fill The Void" loop: reload → queue
                // forgotten → radio replayed the one song it knew).
                // So: a main-frame 404 under the site root is left
                // alone for 404.html to handle; anything else (5xx,
                // errors outside the site) still reloads the root.
                if (request == null || !request.isForMainFrame()
                        || triedFallback || offlineShown) return;
                String url = request.getUrl() != null ? request.getUrl().toString() : "";
                if (url.isEmpty() || SITE_URL.equals(url)) return;
                int status = errorResponse != null ? errorResponse.getStatusCode() : -1;
                if (status == 404 && url.startsWith(SITE_URL)) {
                    DiagnosticsLog.log("WEB", "main-frame 404 on " + url
                            + " — SPA route, letting 404.html redirect");
                    return;
                }
                DiagnosticsLog.log("WEB", "main-frame HTTP error "
                        + (status < 0 ? "?" : status)
                        + " on " + url + " — reloading site root");
                loadSiteIfNotPlaying("main-frame HTTP error");
            }

            @Override
            public boolean onRenderProcessGone(WebView view,
                                               android.webkit.RenderProcessGoneDetail detail) {
                // v1.9.12: when the WebView renderer dies (low memory
                // on the phone kills it), the view stays BLACK forever
                // with no callback — the "unable to see queue though
                // black screen" report, while the notification (a
                // separate service) kept going. Recover by loading
                // the site again on the SAME WebView — it spawns a
                // fresh renderer for the new navigation (do NOT
                // destroy() it first; a destroyed WebView cannot load
                // anything). Returning true means the crash is handled
                // (the activity is not killed). The queue is restored
                // from localStorage by the web boot path, and the
                // native service is re-synced, so the reload does not
                // lose the session.
                long nowMs = System.currentTimeMillis();
                if (nowMs - rendererGoneWindowStartMs > 60_000) {
                    rendererGoneWindowStartMs = nowMs;
                    rendererGoneCount = 0;
                }
                rendererGoneCount++;
                DiagnosticsLog.log("WEB", "WebView renderer gone (crashed="
                        + detail.didCrash() + ", count=" + rendererGoneCount
                        + "/60s) — " + (rendererGoneCount > 3
                        ? "reload roka, loop band" : "reloading site"));
                if (rendererGoneCount > 3) {
                    // Cap ke baad kaali screen hamesha latki rehti
                    // thi (app restart hi raasta). Ek der-wali
                    // recovery: 65s baad, foreground ho tabhi, ek
                    // baar load — loop nahi, count reset ke saath.
                    retryHandler.postDelayed(() -> {
                        if (!sForeground || webView == null) return;
                        rendererGoneCount = 0;
                        rendererGoneWindowStartMs = System.currentTimeMillis();
                        DiagnosticsLog.log("WEB",
                                "renderer recovery: cap ke baad ek load");
                        reshowSplashOverlay();
                        loadSite();
                    }, 65_000);
                    return true;
                }
                pageReady = false;
                // Black WebView again — logo back while it reloads.
                reshowSplashOverlay();
                loadSite();
                return true;
            }
        });

        if (savedInstanceState != null) {
            // Crash audit (2026-12-04): a stale/corrupt saved state must
            // fall back to a fresh load, never kill the launch.
            try {
                // restoreState returns null when there is no usable
                // history — that left a permanently blank WebView.
                if (webView.restoreState(savedInstanceState) == null) {
                    loadSite();
                }
            } catch (Exception ignored) {
                loadSite();
            }
        } else {
            loadSite();
        }

        logNotificationCardTap(getIntent());
        // v1.7: launched from Share → Flute or "Open with Flute" (.csv).
        handleIncomingIntent(getIntent());
    }

    /** Notification card body tap -> app khula (click ledger).
     *  Logging only; the extra is set by both card PendingIntents. */
    private void logNotificationCardTap(Intent intent) {
        try {
            if (intent != null && "notification-card".equals(
                    intent.getStringExtra("flute_open_from"))) {
                DiagnosticsLog.log("NOTIF", "notification card body tapped — app khula "
                        + DiagnosticsLog.clickSurface(this));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        logNotificationCardTap(intent);
        // launchMode singleTask: a share while the app is already
        // running arrives here, not in a fresh onCreate.
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    // v1.8.16 (item 3): result of the WebView file chooser launched
    // from onShowFileChooser. parseResult handles both the single
    // Uri (data.getData()) and multi-select ClipData, and returns
    // null when the user cancelled (or the result was not OK) — the
    // callback MUST be resolved either way, or the page's input
    // promise hangs. The callback is cleared after delivery so a
    // stale one can never be resolved twice.
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_FILE_CHOOSER) {
            if (pendingFileChooserCallback != null) {
                Uri[] result = WebChromeClient.FileChooserParams
                        .parseResult(resultCode, data);
                pendingFileChooserCallback.onReceiveValue(result);
                pendingFileChooserCallback = null;
            }
        }
    }

    // ------------------------------------------------------------------
    // Native playback: called from FluteBridge (main thread) and from the
    // web UI through it. The service owns the player; this activity owns
    // the MediaController that watches it and reports back to the web UI.
    // ------------------------------------------------------------------

    /** Start (or switch to) a streamed track in the native player. */
    void playNative(String url, String title, String artist, String artworkUrl,
                    long durationMs, String videoId) {
        playNative(url, title, artist, artworkUrl, durationMs, videoId, null);
    }

    /** v2.7: same, with the exact User-Agent that fetched the stream —
     *  ExoPlayer sends that UA so YouTube's CDN does not 403 it (code 2004). */
    void playNative(String url, String title, String artist, String artworkUrl,
                    long durationMs, String videoId, String userAgent) {
        stopKeepAlive();
        // v1.8.13 (BUG 1): keep the WebView reporting VISIBLE while
        // native is the engine — without this, JS timers (queue save,
        // progress, unlock re-sync) throttle on lock in native mode
        // and the web loses track of the queue.
        try {
            if (webView != null) webView.setKeepVisible(true);
        } catch (Exception ignored) {
        }
        FlutePlaybackService.startPlay(this, url, title, artist, artworkUrl, videoId, userAgent);
        connectController();
    }

    /** First-song cold fix: build service/player/session/cache
     *  and bind the controller WHILE extraction runs (tap or
     *  search prefetch), instead of serially after it lands.
     *  No playback and no card from this alone. */
    void warmNativePlayer() {
        try {
            FlutePlaybackService.startWarmUp(this);
            connectController();
        } catch (Throwable ignored) {
        }
    }

    void pauseNative() {
        FlutePlaybackService.startPause(this);
    }

    void resumeNative() {
        FlutePlaybackService.startResume(this);
    }

    void seekNative(long positionMs) {
        FlutePlaybackService.startSeek(this, positionMs);
    }

    /** v1.6: volume for native (ExoPlayer) playback, 0..1. The
     *  MediaController is null until a native play connects it, so a
     *  volume call before any native play is a silent no-op. */
    private float lastRequestedNativeVolume = 1f;
    void setNativeVolume(float volume) {
        try {
            float v = Float.isNaN(volume) ? 1f
                    : Math.max(0f, Math.min(1f, volume));
            lastRequestedNativeVolume = v;
            if (mediaController != null) {
                // Half Volume choke point: web repin(1)/mix gains
                // all land here, factor can never be clobbered.
                mediaController.setVolume(v * FlutePlaybackService.halfGainFactor(this));
            }
        } catch (Exception ignored) {
        }
    }
    void reapplyNativeVolume() { setNativeVolume(lastRequestedNativeVolume); }

    void stopNative() {
        // Crash fix (2026-12-04): a bridge call must never kill the app.
        try {
            FlutePlaybackService.startStop(this);
        } catch (Exception ignored) {
        }
        // v1.8.13 (BUG 1): native engine stopping — the WebView no
        // longer needs to report VISIBLE (mirror of playNative).
        try {
            if (webView != null) webView.setKeepVisible(false);
        } catch (Exception ignored) {
        }
    }

    /** Downloaded/YT song playing in the WebView: unified
     *  FlutePlaybackService foreground card/session holds the
     *  process open. No second service, channel or card. */
    void keepAliveStart(String title, String artist) {
        keepAliveStart(title, artist, "", 0);
    }

    /** v1.4: artwork + duration for the media card; also tells the
     *  BackgroundWebView to keep reporting VISIBLE while playing. */
    void keepAliveStart(String title, String artist, String artworkUrl, long durationMs) {
        // Crash fix (2026-12-04): called from the JS bridge on every
        // play, including auto-advance while the phone is locked. Any
        // throw here kills the whole app process mid-song.
        try {
            // Unified card (2026-12-20): do NOT disconnect the
            // controller, hard-stop ExoPlayer or post a second
            // silent-channel card. The same Media3 session stays
            // foreground; ExoPlayer pauses silently underneath
            // and native landing reuses this exact card.
            if (webView != null) webView.setKeepVisible(true);
            FlutePlaybackService.startWebEngine(
                    this, title, artist, artworkUrl, durationMs);
            connectController();
        } catch (Exception ignored) {
        }
    }

    /** v1.4: pause/resume without stopping the service (media card stays). */
    void keepAliveState(boolean playing) {
        try {
            if (webView != null) webView.setKeepVisible(playing);
            FlutePlaybackService.startWebEngineState(this, playing);
        } catch (Exception ignored) {
        }
    }

    void keepAliveStop() {
        try {
            if (webView != null) webView.setKeepVisible(false);
            FlutePlaybackService.startWebEngineStop(this);
        } catch (Exception ignored) {
        }
    }

    private void stopKeepAlive() {
        // Unified card: playNative/ACTION_PLAY clears web-engine
        // mode when the native item lands, on the same session
        // and notification. Stopping anything here would bring
        // back the card blink this fix removes.
    }

    // ------------------------------------------------------------------
    // MediaController: watches the native player and mirrors its state
    // back into the web UI through the bridge's JS callbacks.
    // ------------------------------------------------------------------

    /** Audit (2026-12-16): generation for controller binds. A bind
     *  that completes after disconnect/destroy (or after a newer
     *  bind replaced it) must release itself instead of attaching
     *  a listener to a dead activity and leaking the connection —
     *  the leaked unbind is the "Service not registered" crash. */
    private volatile int controllerGeneration = 0;

    /** Main-thread confinement (2026-12-23, outside crash trace
     *  verified in code): warmNativePlayer() is called straight
     *  from @JavascriptInterface playNativeTrack/prefetchStreamUrl,
     *  i.e. the WebView JavaBridge thread, and connectController's
     *  stale path calls disconnectController -> releaseFuture ->
     *  MediaControllerImplBase.release -> unbindService. Media3
     *  expects release on the main thread; off-thread (or after
     *  the service already disconnected) unbind throws
     *  IllegalArgumentException "Service not registered" and the
     *  process dies mid-song with the card. Every connect and
     *  disconnect now hops to the main thread first. */
    private void connectController() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            progressHandler.post(this::connectController);
            return;
        }
        connectControllerOnMain();
    }

    private void connectControllerOnMain() {
        // Audit: a completed-but-disconnected controller (service
        // hard-stopped for an engine switch, then restarted) used
        // to block reconnect forever (controllerFuture != null),
        // so progress/TrackChanged/volume silently died for the
        // rest of the activity's life. Release it and rebind. A
        // bind still in flight is kept.
        if (controllerFuture != null) {
            boolean stale = mediaController != null
                    && !mediaController.isConnected();
            boolean failed = controllerFuture.isDone()
                    && mediaController == null;
            if (!stale && !failed) return;
            disconnectController();
        }
        // Crash fix (2026-12-04): building the controller binds the
        // MediaSessionService; if that fails the app must carry on
        // without native progress reporting, not die.
        try {
            SessionToken token = new SessionToken(this,
                    new ComponentName(this, FlutePlaybackService.class));
            final ListenableFuture<MediaController> future =
                    new MediaController.Builder(this, token).buildAsync();
            controllerFuture = future;
            final int gen = ++controllerGeneration;
            // Activity.getMainExecutor() needs API 28; minSdk is 24, so post
            // through the main-thread Handler instead.
            future.addListener(() -> {
                try {
                    MediaController controller = future.get();
                    if (gen != controllerGeneration || isDestroyed()) {
                        // Superseded/destroyed while binding: release
                        // the connection we just registered, attach
                        // nothing.
                        try { MediaController.releaseFuture(future); }
                        catch (Throwable ignored) {}
                        return;
                    }
                    mediaController = controller;
                    mediaController.addListener(controllerListener);
                } catch (Throwable e) {
                    if (gen == controllerGeneration) mediaController = null;
                }
            }, command -> progressHandler.post(command));
        } catch (Throwable ignored) {
            controllerFuture = null;
        }
    }

    /** v1.8.3: true while the MediaController is bound to the session.
     *  FlutePlaybackService's ENDED backstop uses this to decide
     *  whether the controller path will already advance the web —
     *  firing both would double-advance (the web reads its queue from
     *  stateRef, which only updates on re-render). */
    static boolean isControllerConnected() {
        try {
            MainActivity a = getCurrent();
            return a != null && a.mediaController != null && a.mediaController.isConnected();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** v1.8.30: wired from onDestroy (it was dead code — nothing
     *  called it, so the controller was never released in order and
     *  Media3's internal unbind threw IllegalArgumentException
     *  "Service not registered" on teardown: 2026-12-13, 12-14,
     *  and again on 1.8.29 2026-12-15 18:45). Order: drop our
     *  listener, release a controller that was actually obtained
     *  (connected or not — see disconnectController), null both
     *  refs. Playback service is NOT stopped: background audio and
     *  its notification outlive the activity, as before. */
    private void disconnectController() {
        // Invalidate any bind still in flight FIRST, on whatever
        // thread asked: its completion listener (main thread)
        // then releases itself instead of attaching (see
        // connectController). The actual release below is
        // main-thread only (2026-12-23 JavaBridge crash).
        controllerGeneration++;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            progressHandler.post(this::disconnectControllerOnMain);
            return;
        }
        disconnectControllerOnMain();
    }

    /** Main thread only. Idempotent: both refs are nulled before
     *  release, so a second call (double disconnect, destroy
     *  after stale-rebind) finds nothing and unbinds nothing —
     *  release happens exactly once per obtained controller. */
    private void disconnectControllerOnMain() {
        // Invalidate again here: a connect posted before this
        // disconnect may have run (and bumped the generation)
        // after the off-thread increment above; its completion
        // must still see a stale generation and release itself.
        controllerGeneration++;
        MediaController controller = mediaController;
        mediaController = null;
        ListenableFuture<MediaController> future = controllerFuture;
        controllerFuture = null;
        if (controller != null) {
            try {
                controller.removeListener(controllerListener);
            } catch (Throwable ignored) {
            }
        }
        if (future != null && controller != null) {
            // Audit (2026-12-16): release whenever a controller was
            // actually obtained, connected or not. The old
            // isConnected() gate leaked the registered connection
            // of a disconnected controller (service died / hard
            // stop) — that registration is exactly what later
            // throws "Service not registered" on unbind. A future
            // whose controller was never obtained is handled by
            // the generation check in its completion listener.
            try {
                MediaController.releaseFuture(future);
            } catch (Throwable ignored) {
            }
        }
    }

    private final Player.Listener controllerListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            if (FlutePlaybackService.isWebEngineActive()) return;
            if (state == Player.STATE_ENDED) {
                // Audit fix (item 7): when a queue is synced the
                // service owns ENDED (native advance / radio
                // refill) — forwarding here too double-advanced /
                // double-refilled from the web. Only forward when
                // native has no queue to advance from.
                if (FlutePlaybackService.nativeOwnsEnded()) {
                    DiagnosticsLog.log("STATE",
                            "controller ENDED suppressed — service owns auto-advance");
                    return;
                }
                callJs("window.__fluteNativeEnded && window.__fluteNativeEnded()");
            }
        }

        private String lastTransitionReason = "";

        @Override
        public void onMediaItemTransition(MediaItem mediaItem, int reason) {
            // 2026-12-27: AUTO = gaana poora baj kar agla —
            // web ko reason mile to taste 'finished' gine,
            // skipped-early nahi. Metadata callback iske
            // turant baad aata hai, wahi reason bhejta hai.
            lastTransitionReason = reason
                    == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ? "AUTO"
                    : reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                    ? "SEEK" : "";
        }

        @Override
        public void onMediaMetadataChanged(MediaMetadata metadata) {
            if (FlutePlaybackService.isWebEngineActive()) return;
            MediaItem item = mediaController != null
                    ? mediaController.getCurrentMediaItem() : null;
            if (item != null && item.mediaId != null) {
                // v1.8.13: mediaId may be "videoId#instanceId" — strip
                // it and pass the instance as the 2nd arg so the web
                // lands on the right copy of a stacked song.
                String vid = FlutePlaybackService.videoIdOf(item.mediaId);
                String inst = FlutePlaybackService.instanceIdOf(item.mediaId);
                // Item 7: single delivery vs service backstop race.
                if (!FlutePlaybackService.claimTrackChangedDelivery(item.mediaId)) return;
                int idx = mediaController != null
                        ? mediaController.getCurrentMediaItemIndex() : -1;
                callJs("window.__fluteNativeTrackChanged && window.__fluteNativeTrackChanged('"
                        + vid + "', '" + inst + "', " + idx + ", '"
                        + lastTransitionReason + "')");
                lastTransitionReason = "";
            }
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            // Unified web mode: paused ExoPlayer events are not
            // web playback truth and must not pause/adopt in UI.
            if (FlutePlaybackService.isWebEngineActive()) return;
            callJs("window.__fluteNativePlaying && window.__fluteNativePlaying("
                    + isPlaying + ")");
            reportProgress();
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            // Mini kai-click fix (2026-12-25): manual pause/play
            // ka reason web ko bhejo. Buffering me pause par
            // onIsPlayingChanged aata hi nahi (isPlaying pehle se
            // false), web icon Pause par atka rehta tha aur tap
            // ulta toggle padta tha. reason 1=user 4=remote manual
            // hai — web flap guard bypass karke icon turant
            // badalta hai. Notification card untouched: ye sirf
            // web mirror ko event hai, card layout/buttons nahi.
            if (FlutePlaybackService.isWebEngineActive()) return;
            boolean playing = false;
            try {
                playing = mediaController != null
                        && mediaController.isPlaying();
            } catch (Exception ignored) {
            }
            callJs("window.__fluteNativePlaying && window.__fluteNativePlaying("
                    + playing + "," + reason + "," + playWhenReady + ")");
            reportProgress();
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            // Audit fix (item 7): do NOT forward here. The service
            // listener is the sole __fluteNativeError deliverer —
            // this plain copy raced it and defeated its 2004
            // "retry-fresh:" prefix (web fell to the YT iframe
            // instead of retrying natively), and double-delivered
            // every other error.
            DiagnosticsLog.log("ERROR", "controller error observed (service delivers): code "
                    + error.errorCode);
        }
    };

    // Night hunt: last paused-duration JS call ("videoId:durMs").
    // The progress loop survives onStop while native plays, so a
    // song paused from the notification while backgrounded got
    // __fluteNativeDuration evaluated into the WebView every
    // second forever. Send once per (song, duration); a track
    // change or a real duration change re-sends.
    private String lastDurationSentKey = "";
    // Paused/buffering/ended position dedupe (progress 30.3 par
    // atki thi: tick sirf playing me jaata tha, aakhri position
    // kabhi land nahi hoti thi). Ek baar per (song,pos,dur).
    private String lastPositionSentKey = "";

    private void reportProgress() {
        if (FlutePlaybackService.isWebEngineActive()) return;
        // Crash audit (2026-12-04): this runs every second from the
        // progress loop — a dead controller throws here, and a throw in
        // the Runnable kills the main thread. Never throw.
        try {
            if (mediaController == null) return;
            long dur = mediaController.getDuration();
            if (dur == C.TIME_UNSET) dur = 0;
            if (!mediaController.isPlaying()) {
                // GMFU 000: duration must land while buffering/paused
                // too — progress ticks only ran while playing, so a
                // metadata-duration-0 song sat at 0:00/0:00.
                // Duration WITH its videoId (2026-12-17 Some
                // Nights): the bare duration of the PREVIOUS song
                // (Let Me Go 220s) was adopted by the tapped song
                // whose metadata duration was 0. Web now only
                // accepts a duration naming its current song.
                MediaItem item = mediaController.getCurrentMediaItem();
                String vid = item != null && item.mediaId != null
                        ? FlutePlaybackService.videoIdOf(item.mediaId) : "";
                if (dur > 0) {
                    String key = vid + ":" + dur;
                    if (!key.equals(lastDurationSentKey)) {
                        lastDurationSentKey = key;
                        callJs("window.__fluteNativeDuration && window.__fluteNativeDuration("
                                + dur + ", '" + vid + "')");
                    }
                }
                // Aakhri position bhi land karo (alag callback:
                // purani cached web ise playing nahi samjhegi).
                long pos = mediaController.getCurrentPosition();
                if (pos < 0) pos = 0;
                String posKey = vid + ":" + pos + ":" + dur;
                if (!posKey.equals(lastPositionSentKey)) {
                    lastPositionSentKey = posKey;
                    callJs("window.__fluteNativePosition && window.__fluteNativePosition("
                            + pos + "," + dur + ",'" + vid + "')");
                }
                return;
            }
            long pos = mediaController.getCurrentPosition();
            callJs("window.__fluteNativeProgress && window.__fluteNativeProgress("
                    + pos + "," + dur + ")");
        } catch (Exception ignored) {
        }
    }

    /** v1.8.13: deliver a lockscreen command queued while the activity
     *  was gone (FlutePlaybackService.queuePendingWebCommand). Only
     *  runs once the page is ready — the web's __fluteNativeCommand
     *  handler must exist, or the tap would vanish a second time. */
    void drainPendingNativeCommand() {
        try {
            if (!pageReady) return;
            String action = FlutePlaybackService.takePendingWebCommand();
            if (action != null && !action.isEmpty()) {
                DiagnosticsLog.log("NOTIF", "delivering queued lockscreen command: " + action);
                onNotificationAction(action);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Called from FluteActionReceiver when a keep-alive notification
     *  button is pressed (downloaded song playing in the WebView). */
    void onNotificationAction(String command) {
        callJs("window.__fluteNativeCommand && window.__fluteNativeCommand('"
                + command + "')");
    }

    void callJs(String script) {
        try {
            runOnUiThread(() -> {
                try {
                    // Crash audit (2026-12-04): evaluateJavascript on a
                    // destroyed WebView throws IllegalStateException on
                    // the main thread — an uncaught throw here kills the
                    // whole process. This runs right when a native search
                    // result comes back ("just as the song is about to
                    // play"), so it must never throw.
                    if (webView != null && !isDestroyed()) {
                        webView.evaluateJavascript(script, null);
                    }
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------
    // v1.7 — "Import from Spotify": share sheet, CSV open, in-app
    // browser. No API key, no Premium — see SpotifyImport.
    // ------------------------------------------------------------------

    /** Open Spotify in its own in-app browser (Browse & Grab). */
    void openSpotifyBrowser() {
        try {
            startActivity(new Intent(this, SpotifyBrowserActivity.class));
        } catch (Exception ignored) {
        }
    }

    /** Queue a Spotify playlist URL (share sheet) for the web app. */
    void deliverSpotifyUrl(String url) {
        pendingSpotifyUrl = url;
        deliverPendingSpotifyImports();
    }

    /** Queue already-resolved tracks (browser scrape / CSV) for the web app. */
    void deliverSpotifyTracks(String json) {
        pendingSpotifyTracksJson = json;
        deliverPendingSpotifyImports();
    }

    /** Queue an external YouTube/Spotify link for the web app. */
    void deliverExternalLink(String url) {
        pendingExternalLink = url;
        deliverPendingSpotifyImports();
    }

    private static boolean isExternalMusicLink(String text) {
        if (text == null) return false;
        String t = text.toLowerCase();
        return t.contains("youtube.com/watch") || t.contains("youtube.com/shorts/")
                || t.contains("youtube.com/live/") || t.contains("youtu.be/")
                || t.contains("open.spotify.com/track/")
                || t.contains("open.spotify.com/playlist/")
                || t.contains("open.spotify.com/album/")
                || t.contains("spotify:track:") || t.contains("spotify:playlist:")
                || t.contains("spotify:album:");
    }

    /** Flush queued Spotify imports once the page (and its
     *  __fluteImport* handlers) exists. Safe to call any time. */
    private void deliverPendingSpotifyImports() {
        if (!pageReady) return;
        if (pendingSpotifyUrl != null) {
            String url = pendingSpotifyUrl;
            pendingSpotifyUrl = null;
            callJs("window.__fluteImportSpotifyUrl && window.__fluteImportSpotifyUrl("
                    + jsSingleQuoted(url) + ")");
        }
        if (pendingExternalLink != null) {
            String url = pendingExternalLink;
            pendingExternalLink = null;
            callJs("window.__fluteOpenExternalLink && window.__fluteOpenExternalLink("
                    + jsSingleQuoted(url) + ")");
        }
        if (pendingSpotifyTracksJson != null) {
            String json = pendingSpotifyTracksJson;
            pendingSpotifyTracksJson = null;
            callJs("window.__fluteImportSpotifyTracks && window.__fluteImportSpotifyTracks("
                    + jsSingleQuoted(json) + ")");
        }
    }

    /** Nudge the web manager to consume a stored engagement tap.
     *  Safe before the page is ready: the payload stays in prefs
     *  and onPageFinished nudges again. */
    private void deliverPendingEngagementTap() {
        try {
            if (!pageReady) return;
            if (EngagementNotifications.hasPendingTap(this)) {
                callJs("window.__fluteEngagementTap && window.__fluteEngagementTap()");
            }
        } catch (Throwable ignored) {
        }
    }

    private static String jsSingleQuoted(String s) {
        if (s == null) return "''";
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'")
                .replace("\n", " ").replace("\r", " ")
                .replace("\u2028", " ").replace("\u2029", " ") + "'";
    }

    /** Handle the intent that launched (or re-launched) the app:
     *  ACTION_SEND text/plain from Share → Flute, or ACTION_VIEW of a
     *  .csv file opened with Flute. Anything that isn't a Spotify
     *  playlist link / CSV is ignored with a toast, never a crash. */
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        try {
            // Engagement notification tap: store the payload where
            // the web manager can consume it once the page exists
            // (cold start) or immediately (warm, via callJs). The
            // extra is removed so a recreate cannot replay it.
            String engagementPayload =
                    intent.getStringExtra(EngagementNotifications.EXTRA_PAYLOAD);
            if (engagementPayload != null && !engagementPayload.isEmpty()) {
                intent.removeExtra(EngagementNotifications.EXTRA_PAYLOAD);
                EngagementNotifications.storePendingTap(this, engagementPayload);
                DiagnosticsLog.log("ENGAGE", "notification tap received");
                deliverPendingEngagementTap();
                return;
            }
            String action = intent.getAction();
            if (Intent.ACTION_SEND.equals(action)
                    && "text/plain".equals(intent.getType())) {
                String text = intent.getStringExtra(Intent.EXTRA_TEXT);
                if (text == null || text.isEmpty()) return;
                if (!isExternalMusicLink(text)) {
                    Toast.makeText(this,
                            "That doesn't look like a YouTube or Spotify link",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                deliverExternalLink(text);
            } else if (Intent.ACTION_VIEW.equals(action)) {
                Uri uri = intent.getData();
                if (uri == null) return;
                if (isExternalMusicLink(uri.toString())) {
                    deliverExternalLink(uri.toString());
                    return;
                }
                String type = intent.getType();
                if (type == null) {
                    try { type = getContentResolver().getType(uri); } catch (Exception ignored) {}
                }
                boolean looksCsv = type != null
                        && (type.startsWith("text/") || type.contains("csv"));
                if (!looksCsv) {
                    // Some file managers send no mime type at all —
                    // trust the .csv suffix instead.
                    String seg = uri.getLastPathSegment();
                    if (seg == null || !seg.toLowerCase().endsWith(".csv")) return;
                }
                final String fileName = fileNameFromUri(uri);
                new Thread(() -> {
                    String csv = "";
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in != null) csv = SpotifyImport.readStream(in);
                    } catch (Exception ignored) {
                    }
                    final org.json.JSONObject data =
                            SpotifyImport.parseCsv(csv, fileName);
                    runOnUiThread(() -> {
                        if (isDestroyed() || isFinishing()) return;
                        if (data == null) {
                            Toast.makeText(MainActivity.this,
                                    "No songs found in that file",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        deliverSpotifyTracks(data.toString());
                    });
                }).start();
            }
        } catch (Exception ignored) {
        }
    }

    private String fileNameFromUri(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null) return name.replaceAll("(?i)\\.csv$", "");
            }
        } catch (Exception ignored) {
        }
        String seg = uri.getLastPathSegment();
        return seg != null ? seg.replaceAll("(?i)\\.csv$", "") : "Spotify CSV";
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    protected void onStart() {
        super.onStart();
        sForeground = true;
        EngagementNotifications.noteAppOpened(this);
        // Forced-local session-stick khatm (2026-12-23): site
        // fail par local copy chal padi aur network wapas aane
        // par callback fire nahi hua to online hote hue bhi
        // purana UI poora session chalta tha. Foreground aate
        // hi online hon to live web load karo.
        try {
            if (FluteWebBundle.isForceLocal()
                    && FluteWebBundle.isOnline(this)) {
                loadSiteIfNotPlaying("foreground, force-local chhodna");
            }
        } catch (Throwable ignored) {
        }
        // Reconnect after the app was stopped (e.g. screen locked and then
        // unlocked): v1.8.13 onStop no longer disconnects the controller
        // at all, but a destroyed activity still needs a fresh bind here.
        // But ONLY when native playback is actually in use — binding the
        // controller starts FlutePlaybackService, and the current web app
        // never plays natively, so an unconditional bind would pointlessly
        // start ExoPlayer + MediaSession on every app launch (crash fix,
        // 2026-12-04: that start is what killed the app on song tap).
        // v1.7.9: this whole block is wrapped in Throwable, not just
        // Exception. isNativePlaying() LOADS FlutePlaybackService — in
        // 1.7.8 its static initializers threw (null Bundle in
        // SessionCommand), surfacing as ExceptionInInitializerError,
        // an Error that a catch (Exception) can never catch. A future
        // class-init failure must degrade to "no controller", never
        // kill the launch.
        try {
            if (FlutePlaybackService.isNativePlaying()) {
                connectController();
            }
        } catch (Throwable ignored) {
        }
        // Audit: remove first — onStart runs on every unlock and
        // onStop keeps the loop while native plays, so loops
        // stacked up (N progress callbacks per second).
        progressHandler.removeCallbacks(progressRunnable);
        progressHandler.post(progressRunnable);
        // v1.8.13 (BUG 1): a relaunch with SINGLE_TOP reuses the
        // existing activity, so onPageFinished does NOT fire again —
        // drain any queued lockscreen command here too (pageReady
        // guards it: the page must already be loaded).
        drainPendingNativeCommand();
        deliverPendingEngagementTap();
        // v1.8.15 (BUG 3): returning from the installer (cancelled)
        // or from a backgrounded download — offer Install again
        // instead of leaving the update card stuck on "Opening
        // installer…". pageReady guards it: on a cold start the
        // boot check reads the same state from prefs instead.
        try {
            if (pageReady && fluteBridge != null) {
                fluteBridge.notifyDownloadedUpdateIfReady();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        sForeground = false;
        // v1.8.13 (BUG 1): NEVER disconnect the controller on lock.
        // The v1.8.3 rule kept it only while sNativePlaying was true,
        // but that flag is false during the ~1s extraction window, so
        // a lock in that window still dropped the controller and the
        // ENDED / TrackChanged events fired into the void. The bind is
        // harmless while the service is alive, and onStart reconnects
        // in the cases where the activity was truly destroyed.
        // Progress callbacks are likewise kept while native is playing
        // (removing them stopped position reports on lock).
        boolean nativePlaying = false;
        try {
            nativePlaying = FlutePlaybackService.isNativePlaying();
        } catch (Throwable ignored) {
        }
        if (!nativePlaying) {
            progressHandler.removeCallbacks(progressRunnable);
        }
    }

    @Override
    protected void onDestroy() {
        // v1.8.30: release the MediaController FIRST, while the
        // activity (and its service connection registration) is
        // still intact — releasing after teardown is the "Service
        // not registered" crash. disconnectController is fully
        // guarded; it must never block or break destruction.
        try {
            disconnectController();
        } catch (Throwable ignored) {
        }
        try {
            // Leak hunt 2026-12-24: progressHandler also carries
            // queued connect/disconnect posts capturing this
            // activity — drop ALL of them, not just the ticker.
            progressHandler.removeCallbacksAndMessages(null);
        } catch (Throwable ignored) {
        }
        try {
            retryHandler.removeCallbacksAndMessages(null);
            splashHandler.removeCallbacksAndMessages(null);
            warmUpHandler.removeCallbacksAndMessages(null);
            if (warmUpIdleHandler != null) {
                Looper.myQueue().removeIdleHandler(warmUpIdleHandler);
                warmUpIdleHandler = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (netCallback != null) {
                // Night hunt 2026-12-17: null the field BEFORE
                // unregister — if unregister throws (never
                // registered / already unregistered, the classic
                // "Service not registered"), the old order left a
                // stale ref behind.
                android.net.ConnectivityManager.NetworkCallback cb = netCallback;
                netCallback = null;
                android.net.ConnectivityManager cm =
                        (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(cb);
            }
        } catch (Throwable ignored) {
        }
        try {
            // Night hunt 2026-12-17: the WebView was never destroyed
            // on teardown — it holds the Activity context and its
            // renderer keeps running across recreate/rotation,
            // leaking the whole activity each time. Detach + destroy
            // guarded. The playback service is independent and
            // outlives the activity by design (background audio), so
            // this does not stop music; callJs already guards
            // isDestroyed() before evaluateJavascript.
            if (webView != null) {
                try {
                    android.view.ViewParent parent = webView.getParent();
                    if (parent instanceof android.view.ViewGroup) {
                        ((android.view.ViewGroup) parent).removeView(webView);
                    }
                } catch (Throwable ignored) {
                }
                try { webView.stopLoading(); } catch (Throwable ignored) {}
                try { webView.destroy(); } catch (Throwable ignored) {}
                webView = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            // Resolve a dangling file-chooser callback or the
            // page's input promise hangs forever.
            if (pendingFileChooserCallback != null) {
                pendingFileChooserCallback.onReceiveValue(null);
                pendingFileChooserCallback = null;
            }
        } catch (Throwable ignored) {
        }
        if (currentInstance.get() == this) {
            currentInstance = new WeakReference<>(null);
        }
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        // Crash audit (2026-12-04): a null or half-torn-down WebView here
        // used to NPE on rotation/backgrounding. A failed save is harmless
        // (the site just reloads); a crash is not.
        try {
            if (webView != null) {
                webView.saveState(outState);
            }
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (offlineShown) {
            finish();
            return;
        }
        // v1.9.46: Spotify-style back — the web decides (overlay
        // close / Home / previous screen) via __fluteBackButton;
        // false (or no web handler, e.g. offline screen) exits.
        // The old WebView-history walk landed on stale screens.
        if (webView != null) {
            try {
                webView.evaluateJavascript(
                        "(window.__fluteBackButton && window.__fluteBackButton()) ? '1' : '0'",
                        value -> {
                            if (!"\"1\"".equals(value)) {
                                // Not consumed — exit like Spotify
                                // on Home. finish() not
                                // super.onBackPressed(): we are
                                // already past the dispatch.
                                finish();
                            }
                        });
                return;
            } catch (Throwable ignored) {
            }
        }
        super.onBackPressed();
    }
}
