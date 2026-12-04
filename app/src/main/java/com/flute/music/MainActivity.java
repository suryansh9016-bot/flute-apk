package com.flute.music;

import android.app.Activity;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.Manifest;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;

import com.google.common.util.concurrent.ListenableFuture;

import java.lang.ref.WeakReference;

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
 * Downloaded songs (IndexedDB blobs) cannot be handed to ExoPlayer, so they
 * keep playing in the WebView while KeepAliveService holds a foreground
 * service open for them.
 */
public class MainActivity extends Activity {

    /**
     * The hosted Flute site. This repo (flute-apk) and the web repo (flute)
     * are separate on purpose: push a web fix to the flute repo and this app
     * picks it up at once. If the web repo is ever renamed, change this one
     * line — and the same string in README.md.
     */
    static final String SITE_URL = "https://suryansh9016-bot.github.io/flute/";

    /** Bundled copy of the web app, used only when the hosted site is unreachable. */
    private static final String FALLBACK_URL = "file:///android_asset/www/index.html";

    private WebView webView;
    private boolean triedFallback = false;

    /** Android 13+ (targetSdk 34): notifications are off by default for a
     *  fresh install until the user grants POST_NOTIFICATIONS. Without it
     *  the KeepAlive foreground service still runs, but its notification
     *  is silently hidden from the drawer — exactly the "no notification
     *  at all" symptom. Asked once on launch and again on first play. */
    private static final int REQUEST_NOTIFICATIONS = 1001;

    /** True once the system notification-permission prompt has been
     *  shown at least once. shouldShowRequestPermissionRationale() is
     *  false BOTH before the first ask and after a permanent denial, so
     *  this flag is what tells the two apart. */
    private boolean notificationPermissionAsked = false;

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

    private ListenableFuture<MediaController> controllerFuture;
    private MediaController mediaController;

    private final Handler progressHandler = new Handler(Looper.getMainLooper());
    private final Runnable progressRunnable = new Runnable() {
        @Override
        public void run() {
            reportProgress();
            progressHandler.postDelayed(this, 1000);
        }
    };

    /** Lets FluteActionReceiver (notification buttons, keep-alive mode) reach us. */
    private static WeakReference<MainActivity> currentInstance = new WeakReference<>(null);

    static MainActivity getCurrent() {
        return currentInstance.get();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        currentInstance = new WeakReference<>(this);
        setContentView(R.layout.activity_main);
        ensureNotificationPermission();

        webView = findViewById(R.id.webview);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        // Let the site play audio without needing a first tap.
        settings.setMediaPlaybackRequiresUserGesture(false);
        // v1.2: streams are https, but be explicit — never block mixed
        // content from a stream host. A WebChromeClient keeps media
        // playback from being silently dropped by the WebView.
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        webView.setWebChromeClient(new WebChromeClient());

        // The bridge the web app talks to: window.FluteNative.play(...) etc.
        // Only exists inside this APK — in a browser the same site just
        // plays through <audio> as before.
        webView.addJavascriptInterface(new FluteBridge(this), "FluteNative");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                // Hosted site unreachable (offline / Pages down): fall back to
                // the bundled copy instead of showing a dead error page.
                if (request.isForMainFrame() && !triedFallback) {
                    triedFallback = true;
                    view.loadUrl(FALLBACK_URL);
                    Toast.makeText(MainActivity.this,
                            "Flute site unreachable — using the bundled copy",
                            Toast.LENGTH_LONG).show();
                }
            }
        });

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(SITE_URL);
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
        FlutePlaybackService.startPlay(this, url, title, artist, artworkUrl, videoId, userAgent);
        connectController();
    }

    /** Hand the next track to the native player so it can auto-advance. */
    void setNativeNext(String url, String title, String artist, String artworkUrl,
                       long durationMs, String videoId) {
        setNativeNext(url, title, artist, artworkUrl, durationMs, videoId, null);
    }

    void setNativeNext(String url, String title, String artist, String artworkUrl,
                       long durationMs, String videoId, String userAgent) {
        FlutePlaybackService.startSetNext(this, url, title, artist, artworkUrl, videoId, userAgent);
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

    void stopNative() {
        // Crash fix (2026-12-04): a bridge call must never kill the app.
        try {
            FlutePlaybackService.startStop(this);
        } catch (Exception ignored) {
        }
    }

    /** Downloaded song playing in the WebView: hold a foreground service
     *  open so the process (and the WebView audio) survives the lock. */
    void keepAliveStart(String title, String artist) {
        // Crash fix (2026-12-04): called from the JS bridge on every
        // play, including auto-advance while the phone is locked. Any
        // throw here kills the whole app process mid-song.
        try {
            stopNative();
            ensureNotificationPermission();
            KeepAliveService.start(this, title, artist);
        } catch (Exception ignored) {
        }
    }

    void keepAliveStop() {
        try {
            KeepAliveService.stop(this);
        } catch (Exception ignored) {
        }
    }

    private void stopKeepAlive() {
        try {
            KeepAliveService.stop(this);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------
    // MediaController: watches the native player and mirrors its state
    // back into the web UI through the bridge's JS callbacks.
    // ------------------------------------------------------------------

    private void connectController() {
        if (controllerFuture != null) return;
        // Crash fix (2026-12-04): building the controller binds the
        // MediaSessionService; if that fails the app must carry on
        // without native progress reporting, not die.
        try {
            SessionToken token = new SessionToken(this,
                    new ComponentName(this, FlutePlaybackService.class));
            controllerFuture = new MediaController.Builder(this, token).buildAsync();
            // Activity.getMainExecutor() needs API 28; minSdk is 24, so post
            // through the main-thread Handler instead.
            controllerFuture.addListener(() -> {
                try {
                    mediaController = controllerFuture.get();
                    mediaController.addListener(controllerListener);
                } catch (Exception e) {
                    mediaController = null;
                }
            }, command -> progressHandler.post(command));
        } catch (Exception ignored) {
            controllerFuture = null;
        }
    }

    private void disconnectController() {
        if (mediaController != null) {
            mediaController.removeListener(controllerListener);
            mediaController = null;
        }
        if (controllerFuture != null) {
            MediaController.releaseFuture(controllerFuture);
            controllerFuture = null;
        }
    }

    private final Player.Listener controllerListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_ENDED) {
                // Playlist ran out (no next track was queued).
                callJs("window.__fluteNativeEnded && window.__fluteNativeEnded()");
            }
        }

        @Override
        public void onMediaMetadataChanged(MediaMetadata metadata) {
            MediaItem item = mediaController != null
                    ? mediaController.getCurrentMediaItem() : null;
            if (item != null && item.mediaId != null) {
                callJs("window.__fluteNativeTrackChanged && window.__fluteNativeTrackChanged('"
                        + item.mediaId + "')");
            }
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            callJs("window.__fluteNativePlaying && window.__fluteNativePlaying("
                    + isPlaying + ")");
            reportProgress();
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            // v1.2: pass the real error through instead of the literal
            // 'stream' — the web player logs it and walks the candidates.
            String msg = error.getMessage() != null ? error.getMessage() : "playback error";
            String detail = (msg + " (code " + error.errorCode + ")")
                    .replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ");
            callJs("window.__fluteNativeError && window.__fluteNativeError('"
                    + detail + "')");
        }
    };

    private void reportProgress() {
        if (mediaController == null || !mediaController.isPlaying()) return;
        long pos = mediaController.getCurrentPosition();
        long dur = mediaController.getDuration();
        if (dur == C.TIME_UNSET) dur = 0;
        callJs("window.__fluteNativeProgress && window.__fluteNativeProgress("
                + pos + "," + dur + ")");
    }

    /** Called from FluteActionReceiver when a keep-alive notification
     *  button is pressed (downloaded song playing in the WebView). */
    void onNotificationAction(String command) {
        callJs("window.__fluteNativeCommand && window.__fluteNativeCommand('"
                + command + "')");
    }

    void callJs(String script) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    protected void onStart() {
        super.onStart();
        // Reconnect after the app was stopped (e.g. screen locked and then
        // unlocked): onStop disconnects the controller, so reconnect here.
        // But ONLY when native playback is actually in use — binding the
        // controller starts FlutePlaybackService, and the current web app
        // never plays natively, so an unconditional bind would pointlessly
        // start ExoPlayer + MediaSession on every app launch (crash fix,
        // 2026-12-04: that start is what killed the app on song tap).
        if (FlutePlaybackService.isNativePlaying()) {
            connectController();
        }
        progressHandler.post(progressRunnable);
    }

    @Override
    protected void onStop() {
        super.onStop();
        progressHandler.removeCallbacks(progressRunnable);
        disconnectController();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
