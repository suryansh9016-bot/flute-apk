package com.flute.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.ResolvingDataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheWriter;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.session.CommandButton;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionResult;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The real audio player. ExoPlayer inside a MediaSessionService is the
 * canonical Android pattern for background music: Media3 turns the session
 * into a foreground service and builds the lock-screen / notification
 * controls (play, pause, next, previous, seek) by itself. Nothing here
 * depends on the WebView staying awake, which is exactly why a plain
 * WebView wrapper pauses on lock and this one does not.
 *
 * Strict Stage 1 (2026-12-21): ExoPlayer is the single queue
 * owner. The timeline holds EVERY queue entry as one MediaItem
 * with a flute-queue:// resolver URI, resolved just-in-time by
 * ResolvingDataSource (download cache, then stream cache, then
 * extraction). There is no sliding neighbour window, no slot
 * hints and no pointer repair: Next/Prev/auto-advance are
 * timeline seeks, queue edits diff the timeline without
 * reloading the current item, repeat-all is REPEAT_MODE_ALL,
 * and the web is a passive mirror of the native index.
 * Web syncs carry session+revision (stale same-session syncs
 * are rejected); native mutations bump a persisted revision.
 */
public class FlutePlaybackService extends MediaSessionService {

    public static final String ACTION_PLAY = "com.flute.music.PLAY";
    public static final String ACTION_PAUSE = "com.flute.music.PAUSE";
    public static final String ACTION_RESUME = "com.flute.music.RESUME";
    public static final String ACTION_SEEK = "com.flute.music.SEEK";
    public static final String ACTION_STOP = "com.flute.music.STOP";
    /** Engine switch only (WebView/KeepAlive taking over): the one
     *  in-process path allowed to tear the session down, because the
     *  other engine posts its own card. Everything user-facing —
     *  sleep timer, dismiss, notification swipe, headset stop —
     *  is ACTION_STOP = pause-and-keep (2026-12-16 requirement:
     *  controls never turn off while the app is running). */
    public static final String ACTION_HARD_STOP = "com.flute.music.HARD_STOP";
    /** Unified web-engine mode (2026-12-20): YT iframe fallback /
     *  downloaded WebView playback uses THIS service, session,
     *  channel and notification id. ExoPlayer is paused silently;
     *  it is never released/cleared and no second card is posted. */
    public static final String ACTION_WEB_ENGINE_START =
            "com.flute.music.WEB_ENGINE_START";
    public static final String ACTION_WEB_ENGINE_STATE =
            "com.flute.music.WEB_ENGINE_STATE";
    public static final String ACTION_WEB_ENGINE_STOP =
            "com.flute.music.WEB_ENGINE_STOP";
    /** First-song cold fix (2026-12-22): build service/player/
     *  session/cache WHILE the first extraction runs, not after
     *  it lands. No playback, no card, no state change — onCreate
     *  does the build, this action only logs. Started on an
     *  explicit tap (or search prefetch), never at app open. */
    public static final String ACTION_WARM_UP =
            "com.flute.music.WARM_UP";

    public static final String EXTRA_URL = "url";
    /** v2.7: the exact User-Agent that fetched this stream — ExoPlayer
     *  must send the SAME UA or YouTube's CDN rejects it with HTTP 403
     *  (ExoPlayer code 2004). */
    public static final String EXTRA_USER_AGENT = "userAgent";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";
    public static final String EXTRA_ARTWORK = "artwork";
    public static final String EXTRA_VIDEO_ID = "videoId";
    /** v1.8.13: the web queue ENTRY's instance id (one per placement —
     *  the same song queued N times gets N ids). Carried in the
     *  MediaItem.mediaId as "videoId#instanceId" (see toMediaItem) so
     *  a TrackChanged can tell stacked copies apart; the bare videoId
     *  is still the cache key and the advance-match key (see
     *  videoIdOf). */
    public static final String EXTRA_INSTANCE_ID = "instanceId";
    public static final String EXTRA_POSITION_MS = "positionMs";
    public static final String EXTRA_DURATION_MS = "durationMs";
    public static final String EXTRA_PLAYING = "playing";

    /** v1.8.13: split a "videoId#instanceId" mediaId back into its
     *  parts. Bare videoIds (old APKs, ACTION_PLAY items) pass
     *  through unchanged. */
    public static String videoIdOf(@Nullable String mediaId) {
        if (mediaId == null) return "";
        int hash = mediaId.indexOf('#');
        return hash >= 0 ? mediaId.substring(0, hash) : mediaId;
    }

    public static String instanceIdOf(@Nullable String mediaId) {
        if (mediaId == null) return "";
        int hash = mediaId.indexOf('#');
        return hash >= 0 ? mediaId.substring(hash + 1) : "";
    }

    /** v1.8.13: the mediaId an intent SHOULD produce — videoId, plus
     *  #instanceId when the web supplied one. The explicit-play dedup compares against this (not the bare videoId). */
    private static String expectedMediaId(Intent intent) {
        String videoId = intent.getStringExtra(EXTRA_VIDEO_ID);
        if (videoId == null) return "";
        String inst = intent.getStringExtra(EXTRA_INSTANCE_ID);
        return (inst != null && !inst.isEmpty()) ? videoId + "#" + inst : videoId;
    }

    /** v1.8.13: a lockscreen command (Prev/Next/toggle) that arrived
     *  while the activity was gone — queued here, the activity is
     *  (re)launched, and MainActivity drains it from onPageFinished
     *  once the web handlers exist. Without this the tap was silently
     *  dropped (a forwardToWeb call just returned with nowhere to
     *  go). */
    private static volatile String sPendingWebCommand = null;
    private static volatile long sPendingWebCommandAtMs = 0;

    public static void queuePendingWebCommand(String action) {
        sPendingWebCommand = action;
        sPendingWebCommandAtMs = System.currentTimeMillis();
    }

    public static String takePendingWebCommand() {
        String action = sPendingWebCommand;
        sPendingWebCommand = null;
        // Hunt 2026-12-23: no expiry — a lockscreen tap whose
        // relaunch was blocked by background-activity rules sat
        // here and fired as a stale next/toggle when the user
        // opened Flute hours later. Two minutes is generous for
        // a relaunch + page load; older is not the user's intent.
        if (action != null
                && System.currentTimeMillis() - sPendingWebCommandAtMs
                        > 120_000L) {
            DiagnosticsLog.log("NOTIF",
                    "queued web command \"" + action
                            + "\" expired — dropped, not fired stale");
            return null;
        }
        return action;
    }

    // ---- Native sleep timer (hunt 2026-12-23) ----
    // The timer was web-only (1s setInterval in usePlayerTrackers):
    // recents-swipe now keeps native playback + card alive while
    // the activity/WebView is destroyed, so the deadline passed
    // with nobody to fire it and music played all night. The web
    // now also hands the deadline here (bridge
    // setSleepTimerDeadline, optional on old APKs); native owns
    // the fire. Pause-and-keep exactly like ACTION_STOP: session,
    // card, queue and position survive. The web interval still
    // runs when alive and does its state/toast cleanup — both
    // firing is idempotent (second pause is a no-op).
    private static final String KEY_SLEEP_DEADLINE_MS = "sleep_deadline_ms";
    private final Runnable sleepTimerRunnable = this::fireSleepTimer;

    public static void setSleepTimerDeadline(Context ctx, long deadlineMs) {
        try {
            long now = System.currentTimeMillis();
            // Same sanity bound as web validSleepDeadline: dialog
            // max 999 min + slack; past/corrupt = clear, never fire.
            boolean valid = deadlineMs > now
                    && deadlineMs - now < 1005L * 60 * 1000;
            ctx.getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_SLEEP_DEADLINE_MS, valid ? deadlineMs : 0)
                    .apply();
            FlutePlaybackService s = sInstance;
            if (s != null) {
                s.mainHandler.post(s::scheduleSleepTimerFromPrefs);
            }
            DiagnosticsLog.log("STATE", valid
                    ? "native sleep timer armed, fires in "
                            + ((deadlineMs - now) / 1000) + "s"
                    : "native sleep timer cleared");
        } catch (Throwable ignored) {
        }
    }

    private void scheduleSleepTimerFromPrefs() {
        try {
            mainHandler.removeCallbacks(sleepTimerRunnable);
            long deadline = getSharedPreferences(
                    NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                    .getLong(KEY_SLEEP_DEADLINE_MS, 0);
            long delay = deadline - System.currentTimeMillis();
            if (deadline <= 0) return;
            if (delay <= 0) {
                // Deadline passed while the process was dead:
                // drop it, never fire late on a fresh open.
                getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                        .edit().putLong(KEY_SLEEP_DEADLINE_MS, 0).apply();
                return;
            }
            mainHandler.postDelayed(sleepTimerRunnable, delay);
        } catch (Throwable ignored) {
        }
    }

    private void fireSleepTimer() {
        try {
            getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                    .edit().putLong(KEY_SLEEP_DEADLINE_MS, 0).apply();
            DiagnosticsLog.log("STATE",
                    "native sleep timer fired — pause-and-keep");
            MixSongPlayer.stopIfActive("sleep timer");
            if (sWebEngineActive) {
                // Web audio: soft-stop the card state; if the
                // WebView is alive its own interval stops the
                // iframe within a second, if it is dead the audio
                // is already gone with it.
                setUserPaused(true, "sleep timer web");
                setWebEnginePlaying(false, true);
                return;
            }
            cancelPendingLoad("sleep timer");
            setUserPaused(true, "sleep timer");
            if (player != null) player.pause();
            syncWifiLock("sleep timer");
            persistPlaybackIntentFromPlayer();
            schedulePausedForegroundHold(true);
        } catch (Throwable ignored) {
        }
    }

    // Declared before warmupIdleStopRunnable: its lambda reads
    // `player`, and a field initializer may not forward-reference
    // a field declared below it (illegal forward reference,
    // 1.8.81 build fail).
    private ExoPlayer player;

    private final Runnable warmupIdleStopRunnable = () -> {
        try {
            if (sInstance != this) return;
            boolean loaded = sWebEngineActive
                    || sPendingAdvanceIndex >= 0
                    || (player != null
                            && player.getCurrentMediaItem() != null);
            if (loaded) return;
            DiagnosticsLog.log("ENGINE",
                    "warm-up idle 90s, nothing loaded — stopping empty service");
            stopSelf();
        } catch (Throwable ignored) {
        }
    };

    private MediaSession mediaSession;
    /** Session build tier: 2 = full (callback + activity + custom
     *  layout), 1 = callback + activity (custom layout failed —
     *  the notification provider still builds the buttons itself,
     *  and session commands/headset routing work), 0 = plain or
     *  none. Only tier 0 is retried on the next play; rebuilding
     *  a working tier-1 session every play would churn every
     *  connected controller for a cosmetic layout. */
    private int mediaSessionTier = 0;

    /** v2.7: the UA for the CURRENT track, read by the DataSource
     *  factory at request time. The factory is fixed at player creation,
     *  but the UA it stamps on each request is volatile — so a track
     *  fetched with the ANDROID_VR Oculus UA is played with that SAME UA
     *  (YouTube's CDN 403s a mismatched UA with ExoPlayer code 2004),
     *  without rebuilding the player or breaking the MediaSession /
     *  MediaController binding. Defaults to Chrome mobile (v1.2 fix:
     *  Piped's proxy 500s ExoPlayer's default "ExoPlayerLib/..." UA). */
    private volatile String currentUserAgent =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";
    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36";
    /** UA each window item's URL was fetched with, by mediaId.
     *  currentUserAgent is one volatile for every request, so a
     *  neighbour fetched via InnerTube (ANDROID_VR UA) that
     *  auto-advances into play must switch the UA at transition
     *  time or the CDN 403s it (2004). Items with no entry were
     *  fetched with DEFAULT_UA (NewPipe/download/queue paths).
     *  Capped by clear-on-overflow; main-thread writes, volatile
     *  reads from the data-source factory are not needed (the
     *  factory reads currentUserAgent, set on transition). */
    private static final java.util.Map<String, String> sUserAgentByMediaId =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** v1.8.12: the UA background downloads must use. The stream URL
     *  was extracted with NewPipe's Chrome UA, which is this same
     *  string (FluteStreamResolver.Cache), and YouTube's CDN 403s a mismatched
     *  UA — so the CacheWriter's upstream stamps DEFAULT_UA, exactly
     *  as the player does for a NewPipe track (no explicit UA is ever
     *  passed for those). */
    public static String getDefaultUserAgent() {
        return DEFAULT_UA;
    }

    /**
     * Crash fix (2026-12-04): whether native (ExoPlayer) playback is
     * actually in use. The current web app plays streamed songs in the
     * WebView (YouTube iframe) and NEVER calls playNative — yet every
     * song tap used to call startStop() here, which STARTED this whole
     * service (ExoPlayer + MediaSession creation in onCreate) just to
     * stop a player that was never playing. On the user's Android 11
     * phone that pointless start is what kills the app the instant a
     * song plays — a throw inside the service's onCreate kills the
     * whole process, and no try/catch around startService() can stop
     * it. So the stop/pause/seek/set-next entry points below are now
     * no-ops unless a PLAY actually started native playback. Only the
     * old bundled web app (assets/www) still uses native playback, and
     * it always plays first, so it is unaffected.
     */
    private static volatile boolean sNativePlaying = false;

    /** True once a PLAY has started native playback (until STOP/destroy). */
    public static boolean isNativePlaying() {
        return sNativePlaying;
    }

    /** Asal baj raha hai ya nahi (pause par false) — ENGAGE
     *  suppression ke liye; sNativePlaying pause par bhi true
     *  rehta hai, usse hook hamesha dab jata tha. */
    public static boolean isActuallyPlaying() {
        try {
            FlutePlaybackService svc = sInstance;
            if (svc != null && svc.player != null
                    && svc.player.getPlayWhenReady()) return true;
        } catch (Throwable ignored) {}
        return isWebEnginePlaying();
    }

    // ---- Unified web-engine notification mode ----
    // ON: keepAliveStart from the web (YT fallback/downloaded).
    // OFF: a native item actually lands (ACTION_PLAY, advance,
    // window seek, restart/resumption), hard stop, task removal
    // or destroy. Soft web stop only flips playing=false; the
    // same Media3 card/session/foreground service stay up.
    // Readers: SessionPlayer, notification provider, transport
    // routing, foreground hold and FluteActionReceiver.
    private static volatile boolean sWebEngineActive = false;
    private static volatile boolean sWebEnginePlaying = false;
    private String webEngineTitle = "";
    private String webEngineArtist = "";
    private String webEngineArtworkUrl = "";
    private long webEngineDurationMs = 0;
    private long webEnginePositionBaseMs = 0;
    private long webEnginePositionUpdatedAtMs = 0;
    private MediaMetadata webEngineMetadata = null;
    private PowerManager.WakeLock webEngineWakeLock = null;
    private long webEngineWakeLockAcquiredAtMs = 0;
    private static final String KEY_WEB_ACTIVE = "web_engine_active";
    private static final String KEY_WEB_TITLE = "web_engine_title";
    private static final String KEY_WEB_ARTIST = "web_engine_artist";
    private static final String KEY_WEB_ARTWORK = "web_engine_artwork";
    private static final String KEY_WEB_DURATION = "web_engine_duration_ms";

    public static boolean isWebEngineActive() {
        return sWebEngineActive;
    }

    public static boolean isWebEnginePlaying() {
        return sWebEngineActive && sWebEnginePlaying;
    }

    @Nullable
    MediaMetadata webEngineMetadata() {
        return sWebEngineActive ? webEngineMetadata : null;
    }

    long webEnginePositionMs() {
        long pos = webEnginePositionBaseMs;
        if (sWebEnginePlaying && webEnginePositionUpdatedAtMs > 0) {
            pos += Math.max(0,
                    System.currentTimeMillis() - webEnginePositionUpdatedAtMs);
        }
        if (webEngineDurationMs > 0) {
            pos = Math.min(pos, webEngineDurationMs);
        }
        return Math.max(0, pos);
    }

    long cardPlaybackStartTimeMs() {
        if (!isWebEnginePlaying()) return C.TIME_UNSET;
        return System.currentTimeMillis() - webEnginePositionMs();
    }

    // Method reference, not a lambda: the body re-posts itself, and a
    // lambda field initializer cannot reference its own field
    // (self-reference in initializer — 1.8.59 CI compile failure).
    private final Runnable webEngineWakeRenewRunnable =
            this::renewWebEngineWakeLock;

    private void renewWebEngineWakeLock() {
        try {
            if (!isWebEnginePlaying()) return;
            if (webEngineWakeLock == null || !webEngineWakeLock.isHeld()
                    || System.currentTimeMillis()
                            - webEngineWakeLockAcquiredAtMs
                            > 3 * 60 * 60 * 1000L) {
                releaseWebEngineWakeLock(false);
                acquireWebEngineWakeLock();
            } else {
                mainHandler.removeCallbacks(webEngineWakeRenewRunnable);
                mainHandler.postDelayed(webEngineWakeRenewRunnable,
                        30 * 60 * 1000L);
            }
        } catch (Throwable ignored) {
        }
    }

    private void acquireWebEngineWakeLock() {
        try {
            if (webEngineWakeLock == null) {
                PowerManager pm = getSystemService(PowerManager.class);
                if (pm != null) {
                    webEngineWakeLock = pm.newWakeLock(
                            PowerManager.PARTIAL_WAKE_LOCK,
                            "Flute::UnifiedWebEngine");
                    webEngineWakeLock.setReferenceCounted(false);
                }
            }
            if (webEngineWakeLock != null
                    && !webEngineWakeLock.isHeld()) {
                // Bounded like the old KeepAlive lock; the renew
                // runnable re-acquires before the 4h expiry while
                // web audio is still playing.
                webEngineWakeLock.acquire(4 * 60 * 60 * 1000L);
                webEngineWakeLockAcquiredAtMs =
                        System.currentTimeMillis();
            }
            mainHandler.removeCallbacks(webEngineWakeRenewRunnable);
            mainHandler.postDelayed(webEngineWakeRenewRunnable,
                    30 * 60 * 1000L);
        } catch (Throwable ignored) {
        }
    }

    private void releaseWebEngineWakeLock(boolean cancelRenew) {
        try {
            if (cancelRenew) {
                mainHandler.removeCallbacks(webEngineWakeRenewRunnable);
            }
            webEngineWakeLockAcquiredAtMs = 0;
            if (webEngineWakeLock != null
                    && webEngineWakeLock.isHeld()) {
                webEngineWakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- WifiLock (2026-12-24 audit, HIGH-MED) ----
    // Manifest me ACCESS_WIFI_STATE tha par WifiLock code zero
    // tha: WAKE_MODE_NETWORK CPU jagata hai, wifi radio nahi —
    // screen-off par wifi sleep me jaakar stream stall kar
    // sakta tha (buffer khatm, gaana beech me ruka). Wahi
    // lifecycle jo wake lock ka hai: playing/buffering
    // (playWhenReady) par acquire, pause/stop/idle/ended par
    // release. Extraction chal raha ho (pending advance /
    // 2004 retry, player IDLE) tab bhi rakho — wahi network
    // kaam hai jiske liye lock hai. Reference-counted NAHI
    // (wake lock jaisa): desired-flag + isHeld guard se double
    // acquire/release impossible. Clear paths: pause
    // (onPlayWhenReadyChanged), ENDED/IDLE
    // (onPlaybackStateChanged), web pause/stop, ACTION_STOP,
    // sleep timer (pause listener), hard stop, task-removed
    // empty, onDestroy, aur 15/30s heartbeat sync backstop —
    // koi transition miss ho jaye to heartbeat sahi kar deta
    // hai. Process kill par system khud chhod deta hai.
    // WIFI_MODE_FULL (LOW_LATENCY nahi): low-latency mode
    // sirf foreground+screen-on me asar karta hai, screen-off
    // streaming ke liye FULL hi radio jagata hai.
    private WifiManager.WifiLock wifiLock = null;
    private boolean wifiLockDesired = false;

    @SuppressWarnings("deprecation") // WIFI_MODE_FULL, compileSdk 34
    private void syncWifiLock(String reason) {
        try {
            long nowMs = System.currentTimeMillis();
            // Age cap: atka hua pending/retry flag lock ko
            // hamesha na rakhe (extraction watchdog 25-30s hai,
            // advance skip par atMs refresh hota hai).
            boolean advanceInFlight = sPendingAdvanceIndex >= 0
                    && sPendingAdvanceAtMs > 0
                    && nowMs - sPendingAdvanceAtMs < 90_000L;
            boolean retryInFlight = !sErrorRetryInFlightMediaId.isEmpty()
                    && sErrorRetryStartedAtMs > 0
                    && nowMs - sErrorRetryStartedAtMs < 60_000L;
            // User-pause latch ON = lock turant chhute
            // (2026-12-28 log: pause ke baad pending-advance
            // flag WifiLock 86s tak rakhe raha — battery/radio
            // bina wajah jaga). Advance/retry landing latch
            // par pehle se gated hai, lock rakhne ka kaam nahi.
            boolean desired = !sUserPaused
                    && (isWebEnginePlaying()
                    || advanceInFlight
                    || retryInFlight
                    || (player != null && player.getPlayWhenReady()
                            && (player.getPlaybackState()
                                    == Player.STATE_READY
                                || player.getPlaybackState()
                                    == Player.STATE_BUFFERING)));
            if (desired == wifiLockDesired
                    && (!desired
                        || (wifiLock != null && wifiLock.isHeld()))) {
                return; // pehle se sahi haal — double acquire/release nahi
            }
            wifiLockDesired = desired;
            if (desired) {
                if (wifiLock == null) {
                    WifiManager wm = (WifiManager) getApplicationContext()
                            .getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        wifiLock = wm.createWifiLock(
                                WifiManager.WIFI_MODE_FULL,
                                "Flute::PlaybackWifi");
                        wifiLock.setReferenceCounted(false);
                    }
                }
                if (wifiLock != null && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                    DiagnosticsLog.log("NETWORK",
                            "WifiLock ON (" + reason
                            + ") — screen-off wifi sleep stall band, acquire #"
                            + DiagnosticsLog.count("wifi-lock-acquire"));
                }
            } else if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
                DiagnosticsLog.log("NETWORK",
                        "WifiLock OFF (" + reason
                        + ") — pause/stop/idle, radio so sakta hai");
            }
        } catch (Throwable t) {
            // CHANGE_WIFI_STATE manifest me hai; phir bhi OEM
            // throw kare to playback kabhi na mare — sirf sach
            // diagnostics me dikhe.
            // Audit hissa-1: desired=false blindly likhne se
            // release-throw ke baad lock held rehta tha aur
            // agla sync "pehle se sahi" maan kar kabhi dobara
            // release try hi nahi karta tha (leak). Asal held
            // haal likho — heartbeat agle tick par phir try
            // karega; acquire-throw par held=false, retry hoga.
            try {
                wifiLockDesired = wifiLock != null && wifiLock.isHeld();
            } catch (Throwable ignored) {
                wifiLockDesired = false;
            }
            DiagnosticsLog.log("NETWORK",
                    "WifiLock failed (" + reason + "): " + t
                    + " — screen-off wifi stall ka risk bana hai");
        }
    }

    private void releaseWifiLock(String reason) {
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
                DiagnosticsLog.log("NETWORK",
                        "WifiLock OFF (" + reason + ")");
            }
            wifiLockDesired = false;
        } catch (Throwable t) {
            // Release throw = lock abhi held hai; desired sach
            // rakho taaki heartbeat sync dobara try kare
            // (audit hissa-1 leak fix, syncWifiLock jaisa).
            try {
                wifiLockDesired = wifiLock != null && wifiLock.isHeld();
            } catch (Throwable ignored) {
                wifiLockDesired = false;
            }
            DiagnosticsLog.log("NETWORK",
                    "WifiLock release failed (" + reason + "): " + t
                    + " — heartbeat dobara try karega");
        }
    }

    private void persistWebEngineCard() {
        try {
            getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_WEB_ACTIVE, true)
                    .putString(KEY_WEB_TITLE, webEngineTitle)
                    .putString(KEY_WEB_ARTIST, webEngineArtist)
                    .putString(KEY_WEB_ARTWORK, webEngineArtworkUrl)
                    .putLong(KEY_WEB_DURATION, webEngineDurationMs)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private void clearPersistedWebEngineCard() {
        try {
            getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_WEB_ACTIVE, false)
                    .remove(KEY_WEB_TITLE)
                    .remove(KEY_WEB_ARTIST)
                    .remove(KEY_WEB_ARTWORK)
                    .remove(KEY_WEB_DURATION)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private MediaMetadata buildWebEngineMetadata() {
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .setTitle(webEngineTitle.isEmpty() ? "Flute" : webEngineTitle)
                .setArtist(webEngineArtist);
        if (!webEngineArtworkUrl.isEmpty()) {
            meta.setArtworkUri(Uri.parse(webEngineArtworkUrl));
        }
        if (webEngineDurationMs > 0) {
            meta.setDurationMs(webEngineDurationMs);
        }
        return meta.build();
    }

    /** Enter/update web-engine mode without tearing down the
     *  player, session, foreground service or card. Main thread. */
    private void enterWebEngine(String title, String artist,
                                String artworkUrl, long durationMs,
                                boolean playing) {
        try {
            try { buildPlayer(null); } catch (Throwable ignored) {}
            String nextTitle = title != null && !title.isEmpty()
                    ? title : "Flute";
            // Hunt: title-only identity merged two different
            // songs sharing a title — position/duration of the
            // old song rode into the new one (seekbar reset).
            boolean sameTrack = sWebEngineActive
                    && nextTitle.equals(webEngineTitle)
                    && (artist != null ? artist : "").equals(webEngineArtist)
                    && (artworkUrl != null ? artworkUrl : "")
                            .equals(webEngineArtworkUrl);
            // Duplicate keepAliveStart (web fires it on every play
            // event): same track already PLAYING = no re-enter, no
            // card re-post, no second foreground promotion.
            if (sameTrack && playing && sWebEnginePlaying) return;
            long now = System.currentTimeMillis();
            if (!sameTrack) {
                webEnginePositionBaseMs = 0;
            } else if (sWebEnginePlaying) {
                webEnginePositionBaseMs = webEnginePositionMs();
            }
            webEngineTitle = nextTitle;
            webEngineArtist = artist != null ? artist : "";
            webEngineArtworkUrl = artworkUrl != null ? artworkUrl : "";
            if (durationMs > 0) webEngineDurationMs = durationMs;
            else if (!sameTrack) webEngineDurationMs = 0;
            webEngineMetadata = buildWebEngineMetadata();
            webEnginePositionUpdatedAtMs = now;
            sWebEngineActive = true;
            // GPT audit 2027-01-02 D-1: iframe active-time sirf
            // bajte hue gine — paused card ghanto rahe to Baaki
            // galat "Iframe video" naam pa jata tha.
            FluteDataUsage.noteIframeActive(playing);
            sWebEnginePlaying = playing;
            sNativePlaying = false;
            persistPlaybackIntent(false, false, 0);
            persistWebEngineCard();
            // A late native advance/retry must not fight the web
            // audio. Cancelling the load is not a teardown: the
            // player/session/card all stay exactly where they are.
            cancelErrorRetry("web engine fallback");
            clearRecoveryIntent("web engine fallback");
            cancelPendingLoad("web engine fallback");
            clearOptimisticCard();
            try { disarmStallWatchdog(false); } catch (Throwable ignored) {}
            if (player != null) {
                try { player.pause(); } catch (Throwable ignored) {}
                if (player.getCurrentMediaItem() == null) {
                    // Media3 will not post a card for an empty
                    // timeline. This metadata-only placeholder is
                    // never prepared/played; SessionPlayer feeds
                    // the real web state to the one session.
                    MediaItem placeholder = new MediaItem.Builder()
                            .setMediaId("flute-web-engine")
                            .setMediaMetadata(webEngineMetadata)
                            .build();
                    try { player.setMediaItem(placeholder); }
                    catch (Throwable t) { logCardStepFailure("placeholder", t); }
                    player.pause();
                }
            }
            if (playing) acquireWebEngineWakeLock();
            else releaseWebEngineWakeLock(true);
            syncWifiLock("web engine enter");
            // Each card step isolated (2026-12-21 NPE): one step
            // throwing must not abort the rest of the card update
            // or the success log — that abort was the missing card.
            try { updateCustomLayout(playing); }
            catch (Throwable t) { logCardStepFailure("updateCustomLayout", t); }
            // ExoPlayer sits IDLE/paused under web mode, so Media3
            // may never post a card (user: card not appearing).
            // Post/promote explicitly with the same channel/id;
            // Media3 replaces it in place when it does post.
            // Dedupe: ACTION handler already promoted a transient
            // card this same second — do not post a second one.
            if (lastMediaNotification == null
                    && resurrectionNotification == null) {
                try { promoteResurrectionForeground(true); }
                catch (Throwable t) { logCardStepFailure("promote", t); }
            }
            schedulePausedForegroundHold(true);
            DiagnosticsLog.log("NOTIFY",
                    "unified media card — web engine \"" + webEngineTitle
                    + "\" " + (playing ? "PLAYING" : "paused")
                    + " on flute_media_playback_v2 id=1001"
                    + " (same session, no channel swap)");
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIFY",
                    "unified web-engine card failed: " + t
                    + " at " + firstStackFrame(t));
        }
    }

    private static String firstStackFrame(Throwable t) {
        try {
            StackTraceElement[] st = t.getStackTrace();
            return st != null && st.length > 0 ? st[0].toString() : "?";
        } catch (Throwable ignored) { return "?"; }
    }

    private static void logCardStepFailure(String step, Throwable t) {
        DiagnosticsLog.log("NOTIFY", "unified card step " + step
                + " failed: " + t + " at " + firstStackFrame(t)
                + " — card update continues");
    }

    private void setWebEnginePlaying(boolean playing, boolean softStop) {
        if (sWebEngineActive && playing == sWebEnginePlaying && !softStop) {
            return; // duplicate state intent — no card re-post
        }
        if (!sWebEngineActive) {
            // State/stop can arrive after a process restart before
            // the start intent: restore the persisted card paused
            // rather than starting a second service/card.
            if (!restorePersistedWebEngineCard()) return;
        }
        webEnginePositionBaseMs = webEnginePositionMs();
        webEnginePositionUpdatedAtMs = System.currentTimeMillis();
        sWebEnginePlaying = playing;
        FluteDataUsage.noteIframeActive(playing);
        sNativePlaying = false;
        if (player != null) {
            try { player.pause(); } catch (Throwable ignored) {}
        }
        if (playing) acquireWebEngineWakeLock();
        else releaseWebEngineWakeLock(true);
        syncWifiLock("web engine state");
        try { updateCustomLayout(playing); }
        catch (Throwable t) { logCardStepFailure("updateCustomLayout(state)", t); }
        schedulePausedForegroundHold(true);
        DiagnosticsLog.log("NOTIFY",
                "unified media card updated ("
                + (playing ? "PLAYING" : "paused")
                + ") — same session/channel"
                + (softStop ? ", soft stop kept card" : ""));
    }

    /** Native audio is landing: web mode ends, same card/session
     *  immediately starts describing the native item. */
    private void clearWebEngineMode(String reason) {
        if (!sWebEngineActive) return;
        sWebEngineActive = false;
        FluteDataUsage.noteIframeActive(false);
        sWebEnginePlaying = false;
        releaseWebEngineWakeLock(true);
        syncWifiLock("web engine clear: " + reason);
        clearPersistedWebEngineCard();
        DiagnosticsLog.log("NOTIFY",
                "unified media card — native engine resumed ("
                + reason + "), same session/channel");
    }

    private boolean restorePersistedWebEngineCard() {
        try {
            SharedPreferences prefs = getSharedPreferences(
                    NATIVE_QUEUE_PREFS, MODE_PRIVATE);
            if (!prefs.getBoolean(KEY_WEB_ACTIVE, false)
                    || persistedNativeActive()) return false;
            enterWebEngine(
                    prefs.getString(KEY_WEB_TITLE, "Flute"),
                    prefs.getString(KEY_WEB_ARTIST, ""),
                    prefs.getString(KEY_WEB_ARTWORK, ""),
                    prefs.getLong(KEY_WEB_DURATION, 0),
                    false);
            return sWebEngineActive;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean persistedWebEngineActive() {
        try {
            return getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                    .getBoolean(KEY_WEB_ACTIVE, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void routeWebTransport(String cmd) {
        DiagnosticsLog.log("NOTIF",
                "unified web-engine transport " + cmd
                + " -> web queue (same card/session)");
        MainActivity a = MainActivity.getCurrent();
        if (a != null) a.onNotificationAction(cmd);
        else queueWebCommandAndRelaunch(getApplicationContext(), cmd);
    }

    // ---- Disconnect audit (2026-12-16): paused foreground hold +
    // restart restore. Media3 1.4.1's MediaNotificationManager only
    // runs the service in the foreground while playWhenReady &&
    // (READY || BUFFERING) (shouldRunInForeground); the moment the
    // user pauses — or the sleep timer pauses — it demotes the
    // service (stopForeground DETACH, card stays posted). The
    // process is then an ordinary background process: on a long
    // lock / Doze / OEM battery management it gets killed, and the
    // detached card's buttons, the session and the headphone target
    // all die with it ("controls disconnected after 1 hour").
    // (Media3 only added a 10-minute paused grace in a later
    // release; 1.4.1 demotes immediately.) The never-off rule
    // therefore needs our own hold: shortly after Media3 demotes,
    // re-promote with the EXACT notification it just posted
    // (stashed by FluteNotificationProvider — same design, same
    // buttons, same PendingIntents). Media3's internal
    // startedInForeground flag stays false after its demote, so its
    // later notification updates notify() in place and do not
    // demote us again; on resume it promotes itself as usual.
    // No wake lock is held by this: a paused foreground service
    // lets the CPU sleep, and a button tap wakes the process.
    // Hard stop (engine switch) / task removal / destroy cancel
    // the hold and clear the persisted intent below, so controls
    // still end exactly where they always did.
    private volatile Notification lastMediaNotification;
    private volatile Notification resurrectionNotification;
    // Resurrection cutoff (2026-12-24 audit, MED-HIGH): 20s
    // placeholder cleanup extraction chalte hue service ko
    // stopSelf kar deta tha — load land hone se pehle hi
    // mar gaya. Ab cleanup pehle in-flight check karta hai
    // aur 20s re-arm karta hai, kul cap ~90s (20 + 3x20 +
    // aakhri) — loop nahi ban sakta. ON: naya placeholder
    // post (promoteResurrectionForeground). Clear: item land
    // / web engine / cleanup terminal / hard stop / destroy
    // (cancelPausedForegroundHold callbacks kaat deta hai).
    private int resurrectionCleanupRearms = 0;
    private long resurrectionPostedAtMs = 0;
    private static final int MAX_RESURRECTION_REARMS = 3;
    // Blink audit (2026-12-20 night): the exact notification
    // object this service last promoted itself with. ON in
    // startForegroundWith on success; OFF in
    // cancelPausedForegroundHold (hard stop / task removal /
    // destroy), when Media3 owns foreground again, and whenever
    // the card is found missing (cancel/swipe) before a re-post.
    // Readers: startForegroundWith + runPausedForegroundHold,
    // which skip a redundant notify/startForeground re-post of
    // the identical, still-posted card — every pause/web-state
    // used to post the same card 2-3x (manager update, hold,
    // verify), which OEM media cards animate as a blink. A new
    // card build is a new object, so a Media3 demote (which
    // builds first) or a cancel (card missing) always re-runs
    // the hold for real; expiry is the next build/cancel.
    private volatile Notification foregroundHeldNotification;
    private volatile String foregroundHeldSignature = "";
    // Audit batch B: the hold signature was title|text|sub|when
    // only — a pause<->play flip on the same song builds a card
    // with identical extras (only the icon/action changes), so
    // the hold skipped its re-post and the stale play/pause icon
    // stayed posted. The signature now also carries the play
    // state plus a counter that bumps on every play-state flip
    // seen in noteMediaNotification: same-state re-posts still
    // dedupe (no blink), a flip always re-posts for real.
    private volatile long foregroundHoldStateCounter = 0;
    private volatile String foregroundHoldLastPlayState = "";
    private String holdPlayState() {
        try {
            if (sWebEngineActive) return "web:" + sWebEnginePlaying;
            if (player == null) return "noplayer";
            // playWhenReady + ENDED only: BUFFERING<->READY
            // flaps must not bump the counter (blink).
            return "native:" + player.getPlayWhenReady()
                    + ":" + (player.getPlaybackState()
                            == Player.STATE_ENDED);
        } catch (Throwable ignored) {
            return "unknown";
        }
    }
    private String notificationSignature(Notification n) {
        if (n == null || n.extras == null) return "";
        CharSequence t = n.extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence x = n.extras.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence sub = n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        // Photo in signature (2026-12-22 blink): art/no-art
        // builds of the same song had identical signatures, so
        // the hold could skip the with-photo re-post (or keep a
        // photo-less card promoted) — photo gayab/blink.
        boolean hasArt = n.extras.get(Notification.EXTRA_LARGE_ICON) != null
                || n.extras.get("android.largeIcon.big") != null;
        return String.valueOf(t) + "|" + String.valueOf(x)
                + "|" + String.valueOf(sub) + "|" + n.when
                + "|" + (hasArt ? "art" : "noart")
                + "|" + holdPlayState()
                + "|" + foregroundHoldStateCounter;
    }
    private boolean foregroundHoldRepost = false;
    private boolean foregroundHoldVerifyArmed = false;

    /** Called by FluteNotificationProvider on every card build.
     *  Track-end fix (2026-12-16, live report: song ended, card
     *  vanished ~3s, came back with the next song): Media3's
     *  demote/cancel update is not always the ENDED event itself
     *  — a late artwork callback or a custom-layout refresh
     *  during the advance extraction re-runs its update in the
     *  ENDED/IDLE state and can cancel the card AFTER the hold
     *  already re-posted it, leaving nothing to bring it back
     *  until the next song loads. Every card build in a demote
     *  state therefore re-arms the hold, so the re-post always
     *  lands after Media3's last update. Hard stop / task
     *  removal clear sNativePlaying first, so this can never
     *  resurrect a deliberately ended card. */
    void noteMediaNotification(Notification notification) {
        if (notification == null) return;
        lastMediaNotification = notification;
        // Play-state flip counter for the hold signature (see
        // foregroundHoldStateCounter): bumped here, on every
        // card build whose play state differs from the last.
        String playStateNow = holdPlayState();
        if (!playStateNow.equals(foregroundHoldLastPlayState)) {
            foregroundHoldLastPlayState = playStateNow;
            foregroundHoldStateCounter++;
        }
        try {
            if (sWebEngineActive) {
                schedulePausedForegroundHold(false);
                return;
            }
            if (!sNativePlaying || player == null
                    || player.getCurrentMediaItem() == null) return;
            int state = player.getPlaybackState();
            if (state == Player.STATE_ENDED
                    || state == Player.STATE_IDLE) {
                schedulePausedForegroundHold(true);
            } else if (!player.getPlayWhenReady()) {
                schedulePausedForegroundHold(false);
            }
        } catch (Throwable ignored) {
        }
    }

    // Declaration yahan, foregroundHold* runnables se PEHLE:
    // foregroundHoldVerifyRunnable ke lambda initializer me
    // mainHandler simple-name se padha jata hai — declaration
    // baad me (purani jagah ~5181) ho to javac illegal forward
    // reference deta hai (run #175 / 51582652834 build fail,
    // Verify2 ko pehle rakhne ke baad bhi). Handler banne ka
    // koi side effect nahi, pehle init hona surakshit hai.
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Runnable foregroundHoldRunnable = () -> {
        boolean repost = foregroundHoldRepost;
        foregroundHoldRepost = false;
        runPausedForegroundHold(repost, true);
    };

    // Doosri verify ~4s par (2026-12-24 Sweater Weather:
    // hold log aaya par card phir gayab — Media3 ka cancel
    // update hold+750ms verify ke BAAD bhi land ho sakta
    // hai, fir 15/30s heartbeat tak card nahi). Ye check
    // sirf card missing ho tab re-post karta hai
    // (runPausedForegroundHold dedupe), blink nahi. Clear:
    // cancelPausedForegroundHold callbacks kaat deta hai;
    // ek hi extra run, loop nahi.
    // Declaration verifyRunnable se PEHLE hai: uske lambda
    // initializer ke andar baad me declare hua final field
    // padhna javac me illegal forward reference hai (wahi
    // 1.8.83 wala build-fail pattern).
    private final Runnable foregroundHoldVerify2Runnable = () -> {
        if (cardShouldBePosted() && !isCardPosted()) {
            DiagnosticsLog.log("NOTIF",
                    "card hold verify2: card gayab mila — re-post");
            foregroundHeldNotification = null;
            foregroundHeldSignature = "";
            runPausedForegroundHold(true, false);
        }
    };

    /** One verification re-post ~750ms after the hold: if Media3's
     *  demote/cancel update landed after our (now earlier) hold,
     *  this puts the exact card back and re-promotes. Runs once
     *  per hold — the re-post is a direct notify(), which builds
     *  no new card, so it cannot loop. */
    private final Runnable foregroundHoldVerifyRunnable = () -> {
        foregroundHoldVerifyArmed = false;
        runPausedForegroundHold(true, false);
        mainHandler.postDelayed(foregroundHoldVerify2Runnable, 4_000);
    };

    /** Re-promote after Media3's pause demote. Short delay so
     *  Media3's own notification update (which performs the
     *  demote) lands first — that update rides the same main-
     *  thread player event, so 250ms is ample; the old 750ms was
     *  a visible card disappearance at every track end that
     *  needed an extraction (window miss / radio / 2004 retry).
     *  The verify re-post above covers a demote update that
     *  lands later than the hold. repost=true also re-posts the
     *  card (swipe-dismiss / ENDED / error paths where Media3
     *  may have removed it). */
    private void schedulePausedForegroundHold(boolean repost) {
        try {
            if (repost) foregroundHoldRepost = true;
            mainHandler.removeCallbacks(foregroundHoldRunnable);
            mainHandler.postDelayed(foregroundHoldRunnable, 250);
            // Card watchdog (2026-12-24 audit, HIGH): paused-
            // loaded gaane me bhi heartbeat chalega taaki card
            // gayab ho to pakda jaye. Hold schedule hona hi
            // "card loaded hai" ka signal hai; heartbeat khud
            // loaded-check karke ruk jata hai jab kuch loaded
            // na ho, aur hard stop/task-removed/destroy
            // cancelPausedForegroundHold se use kaat dete hain.
            armPositionHeartbeat();
        } catch (Throwable ignored) {
        }
    }

    private void cancelPausedForegroundHold() {
        try {
            foregroundHeldNotification = null;
                foregroundHeldSignature = "";
            foregroundHoldRepost = false;
            foregroundHoldVerifyArmed = false;
            mainHandler.removeCallbacks(foregroundHoldRunnable);
            mainHandler.removeCallbacks(foregroundHoldVerifyRunnable);
            mainHandler.removeCallbacks(foregroundHoldVerify2Runnable);
            mainHandler.removeCallbacks(positionHeartbeatRunnable);
            mainHandler.removeCallbacks(resurrectionCleanupRunnable);
        } catch (Throwable ignored) {
        }
    }

    private void runPausedForegroundHold(boolean repost, boolean armVerify) {
        try {
            if (sInstance != this || player == null
                    || (!sWebEngineActive
                            && (!sNativePlaying
                                    || player.getCurrentMediaItem() == null))) {
                return;
            }
            int state = player.getPlaybackState();
            // In web mode ExoPlayer is deliberately paused, so
            // Media3 may demote even though web audio is playing.
            // Re-promote with the exact same card instead.
            boolean media3Foreground = !sWebEngineActive
                    && player.getPlayWhenReady()
                    && (state == Player.STATE_READY
                            || state == Player.STATE_BUFFERING
                            || errorMaskActive());
            if (media3Foreground) {
                foregroundHeldNotification = null;
                foregroundHeldSignature = "";
                return; // Media3 owns foreground now
            }
            Notification notification = lastMediaNotification != null
                    ? lastMediaNotification : resurrectionNotification;
            if (notification == null) {
                // Paused restore: Media3 card nahi banata, hold
                // khud banayega — warna card kabhi nahi aayega.
                promoteResurrectionForeground(true);
                return;
            }
            if ((notification == foregroundHeldNotification
                    || (!foregroundHeldSignature.isEmpty()
                            && foregroundHeldSignature.equals(
                                    notificationSignature(notification))))
                    && isCardPosted()) {
                // Identical card already posted and promoted by
                // us, and no new build/cancel since (either would
                // change the object or remove the card): the
                // verify/hold re-post would only blink it.
                if (armVerify && !foregroundHoldVerifyArmed) {
                    foregroundHoldVerifyArmed = true;
                    mainHandler.postDelayed(
                            foregroundHoldVerifyRunnable, 750);
                }
                return;
            }
            if (!isCardPosted()) {
                // Cancelled/swiped since our promotion: the
                // held marker must not let startForegroundWith
                // skip the re-promotion after the re-post below.
                foregroundHeldNotification = null;
                foregroundHeldSignature = "";
            }
            if (repost) {
                NotificationManager nm =
                        getSystemService(NotificationManager.class);
                if (nm != null) {
                    nm.notify(DefaultMediaNotificationProvider
                            .DEFAULT_NOTIFICATION_ID, notification);
                }
            }
            if (startForegroundWith(notification)) {
                resurrectionNotification = null;
                mainHandler.removeCallbacks(resurrectionCleanupRunnable);
                DiagnosticsLog.log("NOTIF",
                        "paused foreground hold — service kept foreground, card+controls stay");
            }
            if (armVerify && !foregroundHoldVerifyArmed) {
                foregroundHoldVerifyArmed = true;
                mainHandler.postDelayed(foregroundHoldVerifyRunnable, 750);
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF", "paused foreground hold failed: " + t);
        }
    }

    /** True while our media card (id 1001) is actually posted.
     *  Own-app active notifications need no permission. Any
     *  failure reads as not-posted, so callers re-post (the
     *  pre-audit behaviour) rather than skip. */
    private boolean isCardPosted() {
        try {
            NotificationManager nm =
                    getSystemService(NotificationManager.class);
            if (nm == null) return false;
            for (android.service.notification.StatusBarNotification sbn
                    : nm.getActiveNotifications()) {
                if (sbn != null && sbn.getId()
                        == DefaultMediaNotificationProvider
                                .DEFAULT_NOTIFICATION_ID) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean startForegroundWith(Notification notification) {
        // Blink audit: re-promoting with the identical, still-
        // posted card (web-engine state intents did this on
        // every call, before the real update) is a visible
        // re-post on OEM media cards and changes nothing: a
        // Media3 demote builds a NEW card object first, and a
        // cancel/swipe makes isCardPosted() false, so either
        // one defeats this skip and promotion runs for real.
        // The foreground-start deadline is already met while
        // this marker holds; hard stop/task removal/destroy
        // clear it via cancelPausedForegroundHold.
        if (notification != null
                && (notification == foregroundHeldNotification
                        || (!foregroundHeldSignature.isEmpty()
                                && foregroundHeldSignature.equals(
                                        notificationSignature(notification))))
                && isCardPosted()) {
            foregroundHeldNotification = notification;
            foregroundHeldSignature = notificationSignature(notification);
            return true;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                        DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(
                        DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                        notification);
            }
            foregroundHeldNotification = notification;
            foregroundHeldSignature = notificationSignature(notification);
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF", "startForeground failed: " + t);
            return false;
        }
    }

    /** Night hunt 2026-12-20: foreground-start deadline guard.
     *  safeStartService retries ACTION_PLAY / RESUME / WEB_ENGINE_*
     *  as startForegroundService when the background start is
     *  refused; Android then crashes the app
     *  (ForegroundServiceDidNotStartInTimeException, API 31+) if
     *  startForeground is not called within ~5s. The success paths
     *  rely on Media3 promoting on BUFFERING/READY, but the
     *  failure paths (player build failed, empty URL, nothing to
     *  resume) never promoted at all. Call this on those paths:
     *  re-promote with the exact last card when there is one,
     *  else post the transient same-channel/id placeholder and
     *  let its cleanup remove it + stop the empty service. */
    private void meetForegroundDeadlineOnFailure() {
        if (lastMediaNotification != null) {
            startForegroundWith(lastMediaNotification);
        } else if (promoteResurrectionForeground(true)) {
            mainHandler.removeCallbacks(resurrectionCleanupRunnable);
            mainHandler.postDelayed(resurrectionCleanupRunnable, 4000);
        }
    }

    // Persisted playback intent (same prefs file as the queue):
    // was native the active engine, was it playing, and where.
    // A sticky restart / media-button resurrection after a process
    // kill uses this to restore the card (paused) or resume
    // (was playing) instead of coming back empty with dead
    // controls. Cleared only on hard stop / task removal.
    private static final String KEY_NATIVE_ACTIVE = "native_active";
    private static final String KEY_WAS_PLAYING = "was_playing";
    private static final String KEY_POSITION_MS = "position_ms";

    private void persistPlaybackIntent(boolean active, boolean wasPlaying,
                                       long positionMs) {
        try {
            getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_NATIVE_ACTIVE, active)
                    .putBoolean(KEY_WAS_PLAYING, wasPlaying)
                    .putLong(KEY_POSITION_MS, Math.max(0, positionMs))
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private void persistPlaybackIntentFromPlayer() {
        try {
            if (player == null || player.getCurrentMediaItem() == null) return;
            int state = player.getPlaybackState();
            boolean wasPlaying = !sUserPaused
                    && ((player.getPlayWhenReady()
                    && state != Player.STATE_ENDED
                    && state != Player.STATE_IDLE)
                    // Error/IDLE pal me kill ho to bhi sach
                    // was-playing hai — restart wahi se resume.
                    || recoveryIntentActiveFor(
                            player.getCurrentMediaItem().mediaId));
            long position = state == Player.STATE_ENDED
                    ? 0 : player.getCurrentPosition();
            persistPlaybackIntent(sNativePlaying, wasPlaying, position);
        } catch (Throwable ignored) {
        }
    }

    /** Card watchdog counter (diagnostics): kitni baar card
     *  gayab mila aur wahi card dobara post karna pada. */
    private int cardWatchdogReposts = 0;
    // Breach fix (2026-12-24): permission/channel band ho to
    // card kabhi dikhega nahi — har 30s notify+log bina seema
    // ke chalta tha. Lagatar 5 fail ke baad repost har 10th
    // heartbeat (~5 min) par, taaki permission on hote hi card
    // wapas aa jaye par spam/battery band rahe. Card dikhte
    // hi counter reset.
    private int cardWatchdogConsecutiveFails = 0;

    /** Loaded = card hona chahiye: native item current hai ya
     *  web engine card active hai. Playing ho ya paused-loaded,
     *  dono me card gayab hona bug hai (2026-12-24 audit). */
    private boolean cardShouldBePosted() {
        try {
            if (sWebEngineActive) return true;
            return sNativePlaying && player != null
                    && player.getCurrentMediaItem() != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Card watchdog check — heartbeat ke saath, alag timer
     *  nahi. Card missing ho to WAHI lastMediaNotification
     *  object (design/buttons/heart bilkul same) same id 1001
     *  par re-post + foreground re-promote. Card maujood ho to
     *  kuch nahi — blink nahi. */
    private void runCardWatchdog() {
        try {
            if (!cardShouldBePosted()) return;
            Notification card = lastMediaNotification != null
                    ? lastMediaNotification : resurrectionNotification;
            if (card == null) {
                // Love Exit 2026-12-24: paused restore ke baad
                // Media3 card build hi nahi karta (paused IDLE),
                // resurrection cleanup object null kar deta tha,
                // watchdog sirf intezaar karta raha count #15 tak.
                // Ab watchdog khud card banata hai (wahi channel/
                // id/title, placeholder photo) — intezaar nahi.
                boolean built = promoteResurrectionForeground(true);
                DiagnosticsLog.log("NOTIF",
                        "card watchdog: card object nahi tha — khud"
                        + " banaya=" + built + ", count #"
                        + DiagnosticsLog.count("card-watchdog-nocard"));
                return;
            }
            if (isCardPosted()) {
                cardWatchdogConsecutiveFails = 0;
                return;
            }
            cardWatchdogConsecutiveFails++;
            if (cardWatchdogConsecutiveFails > 5
                    && cardWatchdogConsecutiveFails % 10 != 0) {
                return; // backoff, upar wala comment dekho
            }
            cardWatchdogReposts++;
            // Held marker saaf: dedupe skip re-promotion na roke.
            foregroundHeldNotification = null;
            foregroundHeldSignature = "";
            NotificationManager nm =
                    getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.notify(DefaultMediaNotificationProvider
                        .DEFAULT_NOTIFICATION_ID, card);
            }
            boolean promoted = startForegroundWith(card);
            DiagnosticsLog.log("NOTIF",
                    "card watchdog #" + cardWatchdogReposts
                    + ": card gayab tha — wahi card id=1001 dobara post"
                    + (promoted ? " + foreground re-promote" : " (promote fail)")
                    + " state=" + holdPlayState());
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF", "card watchdog failed: " + t);
        }
    }

    /** Buffer check 2026-12-24: resume kabhi bina card ke na
     *  baje. Watchdog heartbeat 15/30s par hai — buffering/
     *  error ke pal OEM/system card hata de to gaana dobara
     *  bajne aur card wapas aane ke beech 15s tak bina
     *  notification baj sakta tha (user report: "fir bajte
     *  hai without notification"). Ye synchronous guard har
     *  resume/buffering raaste par play se PEHLE chalta hai:
     *  card missing ho to wahi last card same id par turant
     *  re-post + foreground, card maujood ho to kuch nahi
     *  (blink nahi). Heartbeat bhi arm, taaki aage ka
     *  watchdog zinda rahe. Design/buttons same object. */
    private void ensureCardPosted(String reason) {
        try {
            if (!cardShouldBePosted()) return;
            armPositionHeartbeat();
            if (isCardPosted()) return;
            Notification card = lastMediaNotification != null
                    ? lastMediaNotification : resurrectionNotification;
            if (card == null) {
                boolean built = promoteResurrectionForeground(true);
                DiagnosticsLog.log("NOTIF",
                        "ensureCardPosted (" + reason + "): card"
                        + " object nahi tha — khud banaya=" + built
                        + ", count #"
                        + DiagnosticsLog.count("card-ensure-nocard"));
                return;
            }
            foregroundHeldNotification = null;
            foregroundHeldSignature = "";
            NotificationManager nm =
                    getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.notify(DefaultMediaNotificationProvider
                        .DEFAULT_NOTIFICATION_ID, card);
            }
            boolean promoted = startForegroundWith(card);
            DiagnosticsLog.log("NOTIF",
                    "ensureCardPosted (" + reason + "): card gayab"
                    + " tha — play se pehle wahi card id=1001"
                    + " re-post" + (promoted
                            ? " + foreground" : " (promote fail)"));
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF",
                    "ensureCardPosted failed (" + reason + "): " + t);
        }
    }

    private void armPositionHeartbeat() {
        try {
            mainHandler.removeCallbacks(positionHeartbeatRunnable);
            mainHandler.postDelayed(positionHeartbeatRunnable, 15000);
        } catch (Throwable ignored) {
        }
    }

    /** While playing, refresh the persisted position so a kill
     *  mid-song resumes near the kill point, not at 0:00.
     *  2026-12-24 audit: yahi heartbeat ab card watchdog +
     *  WifiLock sync bhi hai, aur paused-loaded gaane me bhi
     *  chalta hai (30s cadence — card check ke liye kaafi,
     *  battery halki; playing me 15s jaisa tha). Kuch loaded
     *  na ho to khud ruk jata hai — loop nahi. Clear paths:
     *  cancelPausedForegroundHold (hard stop / task-removed
     *  empty / onDestroy) + loaded khatm hona. */
    private final Runnable positionHeartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            boolean playing = false;
            try {
                if (sInstance != FlutePlaybackService.this) return;
                playing = player != null && player.isPlaying();
                // Trim watcher backstop: koi arm point miss ho
                // gaya ho to heartbeat (15s) use zinda kar de;
                // trimmed gaana na ho to watcher pehle tick par
                // khud ruk jata hai.
                armTrimEndWatcher();
                checkPausedCardExpiry("heartbeat");
                if (playing) persistPlaybackIntentFromPlayer();
                syncWifiLock("heartbeat");
                runCardWatchdog();
            } catch (Throwable t) {
                // Audit hissa-1: ek throw poori heartbeat chain
                // (card watchdog + WifiLock sync) chup-chaap
                // maar deta tha. Log karo, chain finally me
                // dobara arm hogi jab tak gaana loaded hai.
                DiagnosticsLog.log("NOTIF",
                        "heartbeat tick failed, chain jaari: " + t);
            } finally {
                try {
                    if (sInstance == FlutePlaybackService.this
                            && (playing || cardShouldBePosted())) {
                        mainHandler.removeCallbacks(this);
                        mainHandler.postDelayed(this,
                                playing ? 15000 : 30000);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    };

    // ---- Trim segment native enforcement (2027-01-02) ----
    // Jad: trim sirf web me tha; native queue owner background me
    // khud advance karta hai, web tick band ho to trimmed gaana
    // poora bajta tha (start bhi 0 se, end bhi asal end). Ab har
    // queue entry ke saath trimStartMs/trimEndMs aata hai (web
    // getTrim(track, currentPlaylistId), validated). Native:
    // transition par position segment se pehle ho to trim-start
    // seek; playing me trim-end par natural-end jaisa
    // advance/repeat. ClippingConfiguration NAHI — timeline/
    // duration/card waisa hi, sirf seek + end-check.
    // Fences: playWhenReady kabhi set nahi hota yahan (paused
    // gaana khud nahi bajega), end-check sirf isPlaying me,
    // notification design untouched, queue songs-only waisi hi.
    // Web parity (enforceTrim): segment >= ~5s, end asal end ke
    // 0.4s andar ho to natural ENDED malik hai, armed/two-tick
    // confirm, 3s cooldown — stale position naye gaane ko skip
    // nahi kar sakta.
    private static final long TRIM_WATCH_MS = 500;
    private String trimWatchKey = "";
    private boolean trimArmed = false;
    private long trimPendingEndPosMs = -1;
    private long trimPendingEndAtMs = 0;
    private long trimLastEndedAtMs = 0;

    /** Current media item ki queue entry (copy), instanceId match
     *  pehle, timeline index fallback sirf videoId match par
     *  (singleton ACTION_PLAY timeline me index queue index nahi
     *  hota). Null = entry nahi mili / placeholder. */
    private JSONObject currentTrimEntry(MediaItem item) {
        try {
            if (item == null || item.mediaId == null
                    || FluteQueueTimeline.isPlaceholderMediaId(
                            item.mediaId)) {
                return null;
            }
            String vid = videoIdOf(item.mediaId);
            String inst = instanceIdOf(item.mediaId);
            synchronized (sNativeQueueLock) {
                int idx = indexOfQueueEntryLocked(vid, inst);
                if (idx < 0 && player != null) {
                    int ti = player.getCurrentMediaItemIndex();
                    if (ti >= 0 && ti < sNativeQueue.size()
                            && vid.equals(sNativeQueue.get(ti)
                                    .optString("videoId", ""))) {
                        idx = ti;
                    }
                }
                if (idx < 0 || idx >= sNativeQueue.size()) return null;
                return copyQueueEntry(sNativeQueue.get(idx));
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Entry ka valid trim segment {startMs, endMs} ya null.
     *  Duration maloom ho to web wala validation: start duration
     *  ke andar, end duration par clamp, segment >= 4.95s.
     *  Duration na maloom ho to payload par bharosa (web ne
     *  metadata duration se validate kiya tha); asal end pehle
     *  aaya to ENDED waisa hi chalega. */
    private long[] validTrimSegmentMs(JSONObject entry, long durationMs) {
        try {
            if (entry == null) return null;
            long start = entry.optLong("trimStartMs", 0);
            long end = entry.optLong("trimEndMs", 0);
            if (start < 0 || end <= 0 || end - start < 4950) return null;
            if (durationMs > 0) {
                if (durationMs < 5000 || start >= durationMs) return null;
                end = Math.min(end, durationMs);
                if (end - start < 4950) return null;
                // End asal end par ho tab bhi segment valid hai —
                // trim-start seek lagega; sirf trim-end watcher
                // wahan rukta hai (natural ENDED malik, checkTrimEnd).
            }
            return new long[]{start, end};
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Transition landing: position segment se pehle hai to
     *  trim-start seek (AUTO gapless advance, REPEAT loop,
     *  SEEK/PLAYLIST_CHANGED landing — sab). Segment ke andar
     *  resume/restore position chhua nahi jata (1.5s tolerance,
     *  web jaisa). playWhenReady set NAHI hota: paused landing
     *  paused hi rehta hai, sirf position segment start par.
     *  Preview seek transition nahi hai, isliye trim preview
     *  isse nahi ladta. */
    private void applyTrimStartOnTransition(MediaItem item) {
        try {
            if (player == null || sWebEngineActive) return;
            JSONObject entry = currentTrimEntry(item);
            long[] seg = validTrimSegmentMs(entry,
                    player.getDuration());
            if (seg == null || seg[0] <= 750) return;
            long pos = Math.max(0, player.getCurrentPosition());
            if (pos < seg[0] - 1500) {
                DiagnosticsLog.log("STATE", "trim: transition pos="
                        + pos + "ms trim start=" + seg[0]
                        + "ms — seek to segment start");
                player.seekTo(seg[0]);
            }
        } catch (Throwable ignored) {
        }
    }

    private void armTrimEndWatcher() {
        try {
            mainHandler.removeCallbacks(trimEndWatcherRunnable);
            mainHandler.postDelayed(trimEndWatcherRunnable, 0);
        } catch (Throwable ignored) {
        }
    }

    private final Runnable trimEndWatcherRunnable = new Runnable() {
        @Override
        public void run() {
            boolean keep = false;
            try {
                if (sInstance != FlutePlaybackService.this) return;
                keep = checkTrimEnd();
            } catch (Throwable t) {
                DiagnosticsLog.log("STATE",
                        "trim watcher tick failed: " + t);
            } finally {
                try {
                    if (keep
                            && sInstance == FlutePlaybackService.this) {
                        mainHandler.removeCallbacks(this);
                        mainHandler.postDelayed(this, TRIM_WATCH_MS);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    };

    /** Ek watcher tick. Return true = current entry trimmed hai,
     *  tick jaari rakho. End-check sirf isPlaying me; paused par
     *  watcher ruk jata hai (resume par onIsPlayingChanged /
     *  heartbeat dobara arm karta hai) — paused gaana kabhi
     *  advance/self-play nahi hoga. Buffering (playWhenReady)
     *  me tick jaari, position frozen hai, READY par fire hoga. */
    private boolean checkTrimEnd() {
        if (player == null || sWebEngineActive) return false;
        MediaItem item = player.getCurrentMediaItem();
        JSONObject entry = currentTrimEntry(item);
        long durationMs = player.getDuration();
        long[] seg = validTrimSegmentMs(entry, durationMs);
        if (seg == null) return false;
        // Trim end asal end ke 0.4s andar: natural ENDED hi
        // advance karega, watcher beech me nahi padega.
        if (durationMs > 0 && seg[1] >= durationMs - 400) return false;
        String key = item.mediaId;
        if (!key.equals(trimWatchKey)) {
            trimWatchKey = key;
            trimArmed = false;
            trimPendingEndPosMs = -1;
            trimPendingEndAtMs = 0;
            // trimLastEndedAtMs jaan-boojh kar bacha: trim-end
            // advance dusre trimmed gaane me chain-fire na kare.
        }
        if (!player.isPlaying()) {
            return player.getPlayWhenReady();
        }
        long pos = Math.max(0, player.getCurrentPosition());
        long start = seg[0];
        long end = seg[1];
        if (pos >= start - 1000 && pos < end - 300) {
            trimArmed = true;
            trimPendingEndPosMs = -1;
        }
        if (pos < end) return true;
        // Trim end paar. User ka advance resolve ho raha ho to
        // wahi malik hai — uske landing par naya gaana judge hoga.
        if (sPendingAdvanceIndex >= 0) return true;
        long nowMs = System.currentTimeMillis();
        if (nowMs - trimLastEndedAtMs <= 3000) return true;
        boolean confirmed = trimArmed
                || (trimPendingEndPosMs >= 0
                    && nowMs - trimPendingEndAtMs < 2500
                    && pos >= trimPendingEndPosMs - 500
                    && pos <= trimPendingEndPosMs + 3000);
        if (!confirmed) {
            trimPendingEndPosMs = pos;
            trimPendingEndAtMs = nowMs;
            return true;
        }
        trimArmed = false;
        trimPendingEndPosMs = -1;
        trimLastEndedAtMs = nowMs;
        if (sRepeatMode == Player.REPEAT_MODE_ONE) {
            // Repeat-one/two: segment start par loop. Sirf seek —
            // gaana pehle se baj raha hai, playWhenReady chhua
            // nahi gaya.
            DiagnosticsLog.log("STATE", "trim: end " + end
                    + "ms paar (pos=" + pos + "ms) — repeat-"
                    + sRepeatModeName + " loop to trim start "
                    + start + "ms");
            player.seekTo(start);
        } else {
            // Natural end jaisa hi: agla playable / repeat-all
            // wrap / radio refill / stop — handleNativeEnded ke
            // saare gate (paused re-check, pending advance,
            // duplicate window) waisi hi lagu. Isi pal isPlaying
            // tha, isliye advance self-play nahi hai.
            DiagnosticsLog.log("STATE", "trim: end " + end
                    + "ms paar (pos=" + pos
                    + "ms) — natural-end advance");
            handleNativeEnded();
        }
        return true;
    }

    private boolean persistedNativeActive() {
        try {
            return getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                    .getBoolean(KEY_NATIVE_ACTIVE, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private long persistedPositionMs() {
        try {
            return getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                    .getLong(KEY_POSITION_MS, 0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Transient foreground card for a resurrection (sticky restart
     *  / headphone Play / notification tap after a process kill):
     *  the service may have been started with
     *  startForegroundService (media-button receiver), which
     *  crashes the app if startForeground is not called within
     *  ~5s — and stream extraction can take longer than that.
     *  Same channel/title/artist as the real card; Media3 replaces
     *  it (same notification id) with the exact card as soon as the
     *  item loads. Only when native was the active engine and a
     *  playable queue entry exists — never resurrect after a
     *  swipe-away / engine switch. */
    private boolean promoteResurrectionForeground() {
        return promoteResurrectionForeground(false);
    }

    /** forceTransient: post the placeholder even when native was
     *  NOT the active engine (swipe-away / hard stop / KeepAlive
     *  mode). The manifest MediaButtonReceiver starts this service
     *  with startForegroundService, so NOT calling startForeground
     *  within ~5s crashes the app
     *  (ForegroundServiceDidNotStartInTimeException, API 31+) —
     *  even when the correct answer is "do not resume". The
     *  caller schedules the cleanup runnable a few seconds out,
     *  which removes the placeholder and stops the service; no
     *  playback is started by this path. */
    private boolean promoteResurrectionForeground(boolean forceTransient) {
        try {
            if (lastMediaNotification != null) {
                return startForegroundWith(lastMediaNotification);
            }
            if (!forceTransient && !sNativePlaying
                    && !persistedNativeActive()) return false;
            JSONObject entry = null;
            synchronized (sNativeQueueLock) {
                int idx = findPlayableIndexLocked(sNativeQueueIndex, +1);
                if (idx < 0) idx = findPlayableIndexLocked(sNativeQueueIndex, -1);
                if (idx >= 0) entry = copyQueueEntry(sNativeQueue.get(idx));
            }
            // No queue entry: only the forced transient may still
            // post (generic title) — it exists solely to meet the
            // foreground-start deadline before cleanup stops us.
            if (entry == null && !forceTransient) return false;
            // Must match FluteNotificationProvider's channel.
            String channelId = "flute_media_playback_v2";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationManager nm =
                        getSystemService(NotificationManager.class);
                if (nm != null && nm.getNotificationChannel(channelId) == null) {
                    NotificationChannel channel = new NotificationChannel(
                            channelId, "Flute playback",
                            NotificationManager.IMPORTANCE_DEFAULT);
                    channel.setSound(null, null);
                    channel.enableVibration(false);
                    channel.setShowBadge(false);
                    channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                    nm.createNotificationChannel(channel);
                }
            }
            NotificationCompat.Builder builder = Build.VERSION.SDK_INT
                    >= Build.VERSION_CODES.O
                    ? new NotificationCompat.Builder(this, channelId)
                    : new NotificationCompat.Builder(this);
            String title = entry != null ? entry.optString("title", "")
                    : (sWebEngineActive ? webEngineTitle : "");
            String artist = entry != null ? entry.optString("artist", "")
                    : (sWebEngineActive ? webEngineArtist : "");
            Notification notification = builder
                    // Same no-cover placeholder as the real media
                    // card (2026-12-23) — resurrection card must not
                    // flash the app logo before the real card lands.
                    .setSmallIcon(FluteNotificationIcon.SMALL_ICON)
                    .setLargeIcon(FluteNotificationIcon.coverPlaceholder())
                    .setContentTitle(title.isEmpty() ? "Flute" : title)
                    .setContentText(artist)
                    .setContentIntent(sessionActivityPendingIntent())
                    .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                    .setSilent(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build();
            // Recheck 2026-12-24 (batch B): placeholder pehle se
            // zinda ho to re-arm cap/posted-at reset mat karo —
            // baar-baar promote (web state intent / headphone
            // press) cap ko har baar 0 karke zombie placeholder
            // ko cap se aage zinda rakh sakta tha. Naya episode
            // (purana null) hi fresh cap leta hai.
            if (resurrectionNotification == null) {
                resurrectionCleanupRearms = 0;
                resurrectionPostedAtMs = System.currentTimeMillis();
            }
            resurrectionNotification = notification;
            boolean ok = startForegroundWith(notification);
            if (ok) {
                mainHandler.removeCallbacks(resurrectionCleanupRunnable);
                mainHandler.postDelayed(resurrectionCleanupRunnable, 20000);
                DiagnosticsLog.log("NOTIF",
                        "resurrection foreground card posted — restoring controls");
            }
            return ok;
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF", "resurrection foreground failed: " + t);
            return false;
        }
    }

    /** If the resurrection load never lands an item, do not leave a
     *  button-less zombie foreground card up forever.
     *  Body alag method me hai: re-arm wala postDelayed khud
     *  resurrectionCleanupRunnable ko naam se bulata hai, aur
     *  lambda apne hi field initializer ke andar apna naam
     *  nahi le sakta (javac: self-reference in initializer /
     *  illegal forward reference — 1.8.83 build fail yahi tha). */
    private final Runnable resurrectionCleanupRunnable =
            () -> runResurrectionCleanup();

    private void runResurrectionCleanup() {
        try {
            if (sInstance != this || resurrectionNotification == null) return;
            if (sWebEngineActive) {
                // Web audio owns this same card/service now; a
                // stale placeholder cleanup must never stop it.
                resurrectionNotification = null;
                return;
            }
            if (player != null && player.getCurrentMediaItem() != null) {
                // Item loaded hai: asal Media3 card aa gaya ho
                // to placeholder bhool jao; na aaya ho (paused
                // restore) to yahi card hai — null karne se
                // watchdog ke paas kuch nahi bachta tha.
                if (lastMediaNotification != null) {
                    resurrectionNotification = null;
                }
                return;
            }
            // Extraction/resolve abhi chal raha hai to 20s
            // cutoff par service mat maaro — load land hone
            // do. Signals: pending advance, 2004 retry
            // extraction, optimistic card (advance target
            // resolve ho raha hai), player BUFFERING.
            // Cap: MAX_RESURRECTION_REARMS baar 20s = kul
            // ~80-90s, uske baad terminal cleanup hi chalega
            // chahe flag atka ho — zombie loop nahi.
            boolean resolveInFlight = sPendingAdvanceIndex >= 0
                    || !sErrorRetryInFlightMediaId.isEmpty()
                    || optimisticCardLive()
                    || (player != null && player.getPlaybackState()
                            == Player.STATE_BUFFERING);
            if (resolveInFlight
                    && resurrectionCleanupRearms < MAX_RESURRECTION_REARMS) {
                resurrectionCleanupRearms++;
                long ageSec = resurrectionPostedAtMs > 0
                        ? (System.currentTimeMillis()
                                - resurrectionPostedAtMs) / 1000 : -1;
                DiagnosticsLog.log("NOTIF",
                        "resurrection cleanup re-arm #"
                        + resurrectionCleanupRearms + "/"
                        + MAX_RESURRECTION_REARMS
                        + " — extraction chal raha hai (pendingAdvance="
                        + sPendingAdvanceIndex + " retry="
                        + !sErrorRetryInFlightMediaId.isEmpty()
                        + "), placeholder age=" + ageSec
                        + "s, stopSelf nahi");
                mainHandler.postDelayed(resurrectionCleanupRunnable, 20000);
                return;
            }
            if (resolveInFlight) {
                DiagnosticsLog.log("NOTIF",
                        "resurrection re-arm cap khatm ("
                        + MAX_RESURRECTION_REARMS
                        + "x20s) — extraction atka mana, terminal cleanup");
            }
            DiagnosticsLog.log("NOTIF",
                    "resurrection load did not land — removing placeholder card");
            resurrectionNotification = null;
            try { stopForeground(true); } catch (Throwable ignored) {}
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.cancel(DefaultMediaNotificationProvider
                        .DEFAULT_NOTIFICATION_ID);
            }
            stopSelf();
        } catch (Throwable ignored) {
        }
    }

    /** Sticky-restart restore (null intent after a kill): native
     *  was active and a queue survives — restore controls instead
     *  of an empty service. Was playing: resume the entry at the
     *  persisted position. Was paused (incl. sleep timer): load
     *  the entry paused so the exact card/session/headphone
     *  target are back. False = nothing to restore. */
    private boolean restoreAfterRestartIfNeeded() {
        try {
            if (!persistedNativeActive()) return false;
            final int idx;
            synchronized (sNativeQueueLock) {
                int found = findPlayableIndexLocked(sNativeQueueIndex, +1);
                if (found < 0) found = findPlayableIndexLocked(sNativeQueueIndex, -1);
                idx = found;
            }
            if (idx < 0) return false;
            sUserPaused = persistedUserPaused();
            if (sUserPaused) {
                long expiry = getSharedPreferences(
                        NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                        .getLong(KEY_PAUSED_CARD_EXPIRY_MS, 0L);
                if (expiry > 0
                        && System.currentTimeMillis() >= expiry) {
                    DiagnosticsLog.log("NOTIF",
                            "restart restore roka — paused card expiry nikal gayi");
                    NotificationManager nm = getSystemService(
                            NotificationManager.class);
                    if (nm != null) nm.cancel(
                            DefaultMediaNotificationProvider
                                    .DEFAULT_NOTIFICATION_ID);
                    return false;
                }
            }
            boolean wasPlaying = !sUserPaused
                    && getSharedPreferences(
                    NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                    .getBoolean(KEY_WAS_PLAYING, false);
            long positionMs = persistedPositionMs();
            sNativePlaying = true;
            promoteResurrectionForeground();
            DiagnosticsLog.log("NOTIF", "service restart restore — "
                    + (wasPlaying ? "resuming" : "restoring paused card")
                    + " at index " + idx + " position " + positionMs);
            if (wasPlaying) {
                playQueueEntryAt(idx, +1, positionMs);
            } else {
                loadRestoredEntryPaused(idx, positionMs);
            }
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIF", "restart restore failed: " + t);
            return false;
        }
    }

    /** Load the timeline paused (restart restore): metadata
     *  only, ZERO extraction — prepare waits for Play. */
    private void loadRestoredEntryPaused(final int targetIndex,
                                         final long positionMs) {
        try {
            if (player == null) {
                try { buildPlayer(null); } catch (Throwable ignored) {}
                if (player == null) return;
            }
            final JSONObject entry;
            synchronized (sNativeQueueLock) {
                if (targetIndex < 0 || targetIndex >= sNativeQueue.size()) return;
                entry = copyQueueEntry(sNativeQueue.get(targetIndex));
                sNativeQueueIndex = targetIndex;
                persistNativeQueueLocked(getApplicationContext());
            }
            if (entry.optString("videoId", "").isEmpty()) return;
            sNativeAdvanceGen.incrementAndGet();
            sCurrentVideoId = entry.optString("videoId", "");
            clearWebEngineMode("native restart restore");
            sNativePlaying = true;
            if (!applyTimeline("restart restore paused",
                    targetIndex, Math.max(0, positionMs), false)) {
                return;
            }
            player.pause();
            updateCustomLayout(false);
            schedulePausedForegroundHold(true);
            DiagnosticsLog.log("NOTIF", "paused card restored (0 extraction) — \""
                    + entry.optString("title", "") + "\"");
        } catch (Throwable ignored) {
        }
    }

    /** v1.8.2: the live service instance, so the web bridge can ask the
     *  player a question synchronously (is the next track already
     *  queued?) without an intent round-trip. Set in onCreate, cleared
     *  in onDestroy — never used after release. */
    private static volatile FlutePlaybackService sInstance;

    /** v1.8.9: repeat mode requested by the web (toggleRepeat). Stored
     *  statically so it survives player rebuilds and is applied in
     *  buildPlayer; the bridge applies it through setRepeatMode().
     *  Only REPEAT_MODE_ONE is ever set natively — repeat-all is a web
     *  queue rule (wrap to index 0), not a native playlist rule (the
     *  native window is [prev, current, next, next2], not the queue).
     *  Media3 1.4.1 Player.java:1344-1348: REPEAT_MODE_ONE "repeats the
     *  currently playing MediaItem infinitely"; "Previous" and "Next"
     *  behave as in OFF mode (:2656-2657, :2684-2685) — manual skips
     *  still work under repeat-one. That is why the web's repeat-one
     *  check in next() could never fire: the native auto-advance to the
     *  pre-queued next item happens inside ExoPlayer and never asks the
     *  web, so the song always moved on. */
    private static volatile int sRepeatMode = Player.REPEAT_MODE_OFF;
    /** Playback speed requested by the web (0.5x–3x, player
     *  three-dots menu). Stored statically so it survives player
     *  rebuilds and is applied in buildPlayer; the bridge applies
     *  it through setPlaybackSpeed(). ExoPlayer keeps the speed
     *  across media items, so Next/auto-advance inherit it with
     *  no per-track work. Persisted in NATIVE_QUEUE_PREFS (like
     *  the repeat name) so a notification play after process
     *  death keeps the speed before the web re-sends it. */
    private static volatile float sPlaybackSpeed = 1f;
    private static volatile boolean sPlaybackSpeedSetThisProcess = false;
    /** 2004 retry incident per videoId: [retriesUsed, lastErrorAtMs].
     *  Replaces the old one-retry-per-video-per-2-min gate, which
     *  stranded the seek-back 2004 (Company, 20:28) with no native
     *  retry left and dropped to the YT iframe. Now: up to
     *  MAX_ERROR_RETRIES in-place fresh retries per incident, each
     *  on the alternate format (format health flips the ranking);
     *  a READY for the video ends the incident (next failure is a
     *  new one), and an incident older than 5 min resets. */
    private static final java.util.Map<String, long[]> sErrorRetryIncident =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_ERROR_RETRIES = 3; // RiMusic-arch 2026-12-22: 403 par iframe se pehle teesra fresh try (alt-stash aged + fresh + fresh dusra format); READY incident reset karta hai, loop bounded hai
    /** mediaId whose 2004 in-place retry extraction is running,
     *  "" when none. The toggle needs it: during the retry the
     *  player is IDLE with playWhenReady still true, so a tap is
     *  a PAUSE (flip playWhenReady, retry lands paused), not a
     *  reload-the-queue-entry play. */
    private static volatile String sErrorRetryInFlightMediaId = "";
    /** 2004 audit 2026-12-19: the in-flight flag alone had no
     *  generation, start time or expiry. A stall-watchdog stage
     *  could start a SECOND extraction for the same item while
     *  the first was still running (double extraction + double
     *  budget burn, first callback clearing the flag under the
     *  second), an explicit replay of the same mediaId could be
     *  overwritten by the stale retry landing, and a lost
     *  callback left the toggle flipping playWhenReady on an
     *  IDLE player forever. Lifecycle: gen bumps on every start
     *  and every cancel/timeout, so only the newest retry may
     *  land or clear the flag; startedAt bounds the flag to
     *  ERROR_RETRY_TIMEOUT_MS (extraction watchdog is 25s);
     *  seekPos records an explicit ACTION_SEEK during the retry
     *  (incl. seek-to-0, which the position check cannot tell
     *  from no-seek) and clears with the flag. */
    private static final AtomicLong sErrorRetryGen = new AtomicLong(0);
    private static volatile long sErrorRetryStartedAtMs = 0;
    private static volatile long sErrorRetrySeekPosMs = -1;
    /** BUFFERING mask (blink laser fix): ON in onPlayerError for
     *  2004/3003 before retry handling; OFF on READY, terminal
     *  decision, cancelErrorRetry, hard stop/destroy; expiry
     *  ERROR_RETRY_TIMEOUT_MS from ON. Readers: SessionPlayer
     *  getPlaybackState/getPlayerError only — Media3 keeps the
     *  card foreground instead of demote/hold blink cycles while
     *  the in-place retry extracts. */
    private static volatile long sErrorMaskUntilMs = 0;
    private static volatile String sErrorMaskMediaId = "";
    /** Never-stop recovery intent (2026-12-24, Sweater Weather
     *  17:17: Source error 2000 mid-song -> web reconnect ->
     *  pauseForExplicitPlay flipped playWhenReady off -> PLAY
     *  landed -> PAUSED + card gayab, gaana band). Rule: bina
     *  user pause ke gaana rukna hi nahi chahiye. ON: onPlayerError
     *  / stall terminal while playWhenReady (user sun raha tha),
     *  mediaId + position + 90s expiry ke saath. OFF: READY+playing
     *  (watchdog khud dekhta hai), user pause/stop/toggle-pause/
     *  sleep/noisy (clearRecoveryIntent), explicit different play,
     *  hard stop/destroy, expiry. Readers: retry landings (play()
     *  playWhenReady par nirbhar nahi), recovery watchdog (stale
     *  pause / focus flap / landing-paused par play re-assert,
     *  bounded reasserts), errorMaskActive. Focus-loss/noisy
     *  reason par watchdog ladta nahi — ExoPlayer regain par
     *  khud resume karta hai, noisy intent saaf kar deta hai. */
    private static volatile String sRecoveryMediaId = "";
    private static volatile long sRecoveryPosMs = 0;
    private static volatile long sRecoveryUntilMs = 0;
    private static volatile int sRecoveryReasserts = 0;
    private static final long RECOVERY_INTENT_MS = 90_000;
    /** User-pause latch (2026-12-28, pocket me khud baja):
     *  user ne pause kiya = pakka pause, koi auto raasta
     *  (recovery watchdog, 2004 retry landing, network-park
     *  resume, refill recovery, queue sync, restart restore,
     *  focus regain) khud play nahi karega. ON: har user pause
     *  surface (ACTION_PAUSE/STOP, toggle pause, session
     *  COMMAND_PAUSE/STOP, SessionPlayer.pause, sleep timer,
     *  headphone noisy). OFF: sirf explicit play (ACTION_PLAY/
     *  RESUME, toggle play, SessionPlayer.play, Next/Prev tap,
     *  engage tap = ACTION_PLAY). Persisted KEY_USER_PAUSED
     *  taaki kill/restart bhi paused restore kare. Readers:
     *  armRecoveryIntent, watchdog, retry landings, park
     *  resume, refill recovery, ENDED repeat, applyTimeline,
     *  persist/restore intent, shake, premature rescue. */
    private static volatile boolean sUserPaused = false;
    private static final String KEY_USER_PAUSED = "user_paused";
    private static final String KEY_PAUSED_CARD_EXPIRY_MS = "paused_card_expiry_ms";
    // 2026-12-29: paused stale card hamesha upar nahi rahega
    // (screenshot: "addiction Slowed 1 hour ago alerting").
    // User-pause ke 10min baad bhi paused ho to card cancel +
    // service band; queue/latch persisted hai, app kholkar
    // explicit play se hi wapas ayega, khud nahi bajega.
    // ON: setUserPaused(true) schedule, OFF: explicit play
    // (setUserPaused false) cancel. Ek hi runnable, loop nahi.
    private final Runnable stalePausedCardRunnable = () -> {
        try {
            if (!sUserPaused) return;
            // GPT check2: latch ON hote hue gaana khud baj raha
            // ho to cleanup return nahi karega — pehle pause
            // enforce, fir card cancel (khud-bajna + stale card
            // dono band).
            if (player != null && player.getPlayWhenReady()) {
                DiagnosticsLog.log("NOTIF",
                        "paused stale card: latch ON par playWhenReady — pause enforce");
                try { player.pause(); } catch (Throwable ignored) {}
            }
            DiagnosticsLog.log("NOTIF",
                    "paused stale card 10min — card cancel, service band");
            cancelPausedForegroundHold();
            persistPlaybackIntent(false, false, 0);
            sNativePlaying = false;
            try { stopForeground(true); } catch (Throwable ignored) {}
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(
                    DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID);
            try { getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                    .edit().remove(KEY_PAUSED_CARD_EXPIRY_MS).apply();
            } catch (Throwable ignored) {}
            stopSelf();
        } catch (Throwable ignored) {}
    };
    private void setUserPaused(boolean paused, String why) {
        if (sUserPaused != paused) DiagnosticsLog.log("STATE",
                "user-pause latch " + (paused ? "ON" : "OFF")
                + " (" + why + ")");
        sUserPaused = paused;
        try { getSharedPreferences(NATIVE_QUEUE_PREFS, MODE_PRIVATE)
                .edit().putBoolean(KEY_USER_PAUSED, paused)
                .putLong(KEY_PAUSED_CARD_EXPIRY_MS,
                        paused ? System.currentTimeMillis()
                                + 10 * 60 * 1000L : 0L)
                .apply();
        } catch (Throwable ignored) {}
        if (paused) {
            clearRecoveryIntent("user pause: " + why);
            parkedForNetwork = false;
            parkedWasPlaying = false;
            mainHandler.removeCallbacks(stalePausedCardRunnable);
            mainHandler.postDelayed(stalePausedCardRunnable, 10 * 60 * 1000L);
        } else {
            mainHandler.removeCallbacks(stalePausedCardRunnable);
        }
        // WifiLock latch ke saath turant sync: pause par
        // chhute (pending flag 86s na rakhe), explicit play
        // par buffering se pehle wapas lage.
        syncWifiLock("user-pause latch " + (paused ? "ON" : "OFF"));
    }
    private boolean persistedUserPaused() {
        try { return getSharedPreferences(NATIVE_QUEUE_PREFS,
                MODE_PRIVATE).getBoolean(KEY_USER_PAUSED, false);
        } catch (Throwable ignored) { return sUserPaused; }
    }
    /** GPT check2: paused-card expiry persistent hai — process
     *  kill ho jaye to Handler runnable mar jata tha, card
     *  hamesha reh sakta tha. Heartbeat + restart-restore par
     *  timestamp check: expiry nikal gayi aur latch ON hai to
     *  wahi stale cleanup chalao. Expiry 0 = purana build /
     *  explicit play, kuch nahi. */
    private void checkPausedCardExpiry(String why) {
        try {
            if (!sUserPaused) return;
            long expiry = getSharedPreferences(NATIVE_QUEUE_PREFS,
                    MODE_PRIVATE).getLong(KEY_PAUSED_CARD_EXPIRY_MS, 0L);
            if (expiry > 0 && System.currentTimeMillis() >= expiry) {
                DiagnosticsLog.log("NOTIF",
                        "paused card expiry nikal gayi (" + why + ")");
                stalePausedCardRunnable.run();
            }
        } catch (Throwable ignored) {}
    }
    private static final int MAX_RECOVERY_REASSERTS = 6;
    /** Play-landing generation: har asal play landing (ACTION_PLAY,
     *  advance landing, timeline seek) bump. pauseForExplicitPlay /
     *  pauseForTapSilence enqueue par gen pakadte hain; runnable
     *  chalne tak gen badal gaya matlab naya gaana land ho chuka —
     *  purana pause stale hai, skip (warna cache-hit extraction
     *  ke baad wala pause naye gaane ko rok deta tha). User pause
     *  (ACTION_PAUSE/toggle) is raaste se nahi aata, kabhi skip
     *  nahi hota. */
    private static final AtomicLong sPlayLandingGen = new AtomicLong(0);
    /** Last onPlayWhenReadyChanged reason (diagnostics + watchdog
     *  focus gate). -1 = abhi koi event nahi. */
    private volatile int lastPlayWhenReadyReason = -1;
    /** Format class the resolver last served per MEDIAID
     *  (videoId#instanceId) — with flute-queue:// URIs the
     *  failed URL carries no format, so 2004 marking / READY
     *  clearing read this instead of guessing. Audit batch B:
     *  keyed by bare videoId before, so a neighbour prefetch /
     *  stacked copy of the same song overwrote the playing
     *  copy's format and its 403 was attributed to the wrong
     *  class. Readers fall back to the bare-videoId key for
     *  ACTION_PLAY items that carry no instanceId. Capped. */
    private static final java.util.Map<String, String>
            sResolvedFormatByMediaId =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void putResolvedFormat(String mediaId,
                                          String formatClass) {
        if (mediaId == null || mediaId.isEmpty()
                || formatClass == null || formatClass.isEmpty()) return;
        if (sResolvedFormatByMediaId.size() > 256
                && !sResolvedFormatByMediaId.containsKey(mediaId)) {
            int evict = 64;
            java.util.Iterator<String> it =
                    sResolvedFormatByMediaId.keySet().iterator();
            while (evict > 0 && it.hasNext()) {
                if (!mediaId.equals(it.next())) { it.remove(); evict--; }
            }
        }
        sResolvedFormatByMediaId.put(mediaId, formatClass);
    }

    private static String resolvedFormatFor(String mediaId) {
        if (mediaId == null || mediaId.isEmpty()) return null;
        String hit = sResolvedFormatByMediaId.get(mediaId);
        if (hit != null) return hit;
        String vid = videoIdOf(mediaId);
        return vid.equals(mediaId) ? null
                : sResolvedFormatByMediaId.get(vid);
    }
    /** Last "stream resolved" diagnostic signature per videoId
     *  (2026-12-21, Claude patch 6): the resolver runs on every
     *  DataSpec open, so identical re-opens of the same stream
     *  must not flood the 200-entry diagnostics ring. A new URL
     *  / source / c= / pot= for the same video logs again. */
    private static final java.util.Map<String, String>
            sResolvedDiagByVideoId =
            new java.util.concurrent.ConcurrentHashMap<>();
    private boolean errorMaskActive() {
        if (player == null || player.getCurrentMediaItem() == null) {
            return false;
        }
        String curId = player.getCurrentMediaItem().mediaId;
        // Recovery intent ke dauraan playWhenReady stale-pause se
        // gir bhi jaye to mask card ko BUFFERING dikha kar
        // foreground rakhta hai — demote/cancel blink band.
        return (System.currentTimeMillis() < sErrorMaskUntilMs
                && player.getPlayWhenReady()
                && sErrorMaskMediaId.equals(curId))
                || recoveryIntentActiveFor(curId);
    }

    private static boolean recoveryIntentActiveFor(String mediaId) {
        return mediaId != null && !mediaId.isEmpty()
                && mediaId.equals(sRecoveryMediaId)
                && System.currentTimeMillis() < sRecoveryUntilMs;
    }

    /** Recovery intent ON + watchdog arm. Main thread. */
    private void armRecoveryIntent(String mediaId, long posMs,
                                   String why) {
        if (sUserPaused) {
            DiagnosticsLog.log("RECONNECT",
                    "recovery intent roka — user pause latch ON ("
                    + why + ")");
            return;
        }
        if (mediaId == null || mediaId.isEmpty()) return;
        boolean fresh = !mediaId.equals(sRecoveryMediaId)
                || System.currentTimeMillis() >= sRecoveryUntilMs;
        sRecoveryMediaId = mediaId;
        sRecoveryPosMs = Math.max(0, posMs);
        sRecoveryUntilMs = System.currentTimeMillis()
                + RECOVERY_INTENT_MS;
        if (fresh) sRecoveryReasserts = 0;
        DiagnosticsLog.log("RECONNECT", "recovery intent ON ("
                + why + ") \"" + mediaId + "\" pos="
                + sRecoveryPosMs + "ms — bina user pause ke gaana"
                + " wahi se khud bajega");
        mainHandler.removeCallbacks(recoveryWatchdogRunnable);
        mainHandler.postDelayed(recoveryWatchdogRunnable, 2_500);
    }

    private void clearRecoveryIntent(String why) {
        if (sRecoveryMediaId.isEmpty()) return;
        DiagnosticsLog.log("RECONNECT", "recovery intent OFF ("
                + why + ") \"" + sRecoveryMediaId + "\"");
        sRecoveryMediaId = "";
        sRecoveryPosMs = 0;
        sRecoveryUntilMs = 0;
        sRecoveryReasserts = 0;
        mainHandler.removeCallbacks(recoveryWatchdogRunnable);
    }

    /** Never-stop watchdog: recovery intent zinda hai par gaana
     *  nahi baj raha (stale pause, landing paused, IDLE error
     *  bina retry ke) to card pehle, fir play re-assert — wahi
     *  position se. Bounded: 90s expiry + MAX reasserts, READY+
     *  playing par khud OFF. Focus-loss par nahi ladta (call/
     *  dusri app — ExoPlayer regain par resume karega); user
     *  pause intent pehle hi saaf kar deta hai. */
    private final Runnable recoveryWatchdogRunnable = new Runnable() {
        @Override public void run() {
            try {
                if (sUserPaused) {
                    clearRecoveryIntent("user pause latch");
                    return;
                }
                if (sInstance != FlutePlaybackService.this
                        || sWebEngineActive || player == null
                        || sRecoveryMediaId.isEmpty()) return;
                if (System.currentTimeMillis() >= sRecoveryUntilMs) {
                    clearRecoveryIntent("expiry 90s");
                    return;
                }
                MediaItem cur = player.getCurrentMediaItem();
                if (cur == null
                        || !sRecoveryMediaId.equals(cur.mediaId)) {
                    clearRecoveryIntent("item badal gaya");
                    return;
                }
                int state = player.getPlaybackState();
                if (player.isPlaying()) {
                    clearRecoveryIntent("gaana baj gaya");
                    return;
                }
                boolean retryRunning =
                        errorRetryInFlightFor(cur.mediaId);
                boolean focusHeld = lastPlayWhenReadyReason
                        == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                        && !player.getPlayWhenReady();
                if (!retryRunning && !focusHeld
                        && state != Player.STATE_ENDED
                        && sRecoveryReasserts
                                < MAX_RECOVERY_REASSERTS
                        && (!player.getPlayWhenReady()
                            || state == Player.STATE_IDLE)) {
                    sRecoveryReasserts++;
                    ensureCardPosted("recovery watchdog");
                    if (state == Player.STATE_IDLE) {
                        int idx = player.getCurrentMediaItemIndex();
                        player.seekTo(idx, sRecoveryPosMs);
                        player.prepare();
                    }
                    player.play();
                    DiagnosticsLog.log("RECONNECT",
                            "recovery watchdog: gaana ruka tha"
                            + " (state=" + state
                            + " playWhenReady="
                            + player.getPlayWhenReady()
                            + " reason=" + lastPlayWhenReadyReason
                            + ") — card pehle, play re-assert #"
                            + sRecoveryReasserts + " pos="
                            + sRecoveryPosMs + "ms");
                }
                mainHandler.postDelayed(this, 2_500);
            } catch (Throwable t) {
                DiagnosticsLog.log("RECONNECT",
                        "recovery watchdog failed: " + t);
            }
        }
    };
    private static final long ERROR_RETRY_TIMEOUT_MS = 30_000;
    /** How long an exhausted/failed incident stays a tombstone:
     *  long enough that a double-fired error dedupes on a stable
     *  attempt key and cannot restart the budget, short enough
     *  that a manual replay moments later gets a fresh budget
     *  instead of being stranded by the old incident. */
    private static final long ERROR_RETRY_TOMBSTONE_MS = 15_000;
    /** Consecutive terminal-error skips with no web to rescue
     *  (handleTerminalError). Reset on every READY; capped so a
     *  run of dead entries / no network stops instead of skipping
     *  through the whole queue. */
    private static volatile int sTerminalErrorSkips = 0;
    private static final int MAX_TERMINAL_ERROR_SKIPS = 5;
    private static final long ERROR_INCIDENT_RESET_MS = 5 * 60 * 1000;

    // ---- v1.8.14: NATIVE QUEUE OWNERSHIP (see class header) ----
    // SharedPreferences file + keys — EXACT contract names. The web
    // side's sync payload and the state JSON use the same shapes.
    public static final String NATIVE_QUEUE_PREFS = "flute_native_queue";
    public static final String NATIVE_QUEUE_KEY_JSON = "queue_json";
    public static final String NATIVE_QUEUE_KEY_INDEX = "index";
    /** Extra key in the same prefs file (NOT part of the web
     *  contract): the full repeat-mode name ("off" / "one" / "all").
     *  The player only ever holds ONE vs OFF (see setRepeatMode), so
     *  without this the repeat-all wrap rule would be lost across a
     *  service restart — the web re-sends it via setRepeatMode on
     *  resume, but the persisted copy covers the gap before that. */
    public static final String NATIVE_QUEUE_KEY_REPEAT = "repeat_mode";
    /** Extra key in the same prefs file (NOT part of the web
     *  contract): playback speed float (0.5–3). */
    public static final String NATIVE_QUEUE_KEY_SPEED = "playback_speed";
    /** Parallel Play (2026-12-19, user request): when ON, Flute
     *  neither requests audio focus nor pauses/ducks when another
     *  app (YouTube, browser, ...) plays — both keep playing.
     *  Persisted here so a notification play after process death
     *  honours it before the web re-sends the toggle. */
    public static final String NATIVE_QUEUE_KEY_PARALLEL = "parallel_play";
    /** Shake to change song (2026-12-25): default OFF. */
    public static final String NATIVE_QUEUE_KEY_SHAKE_NEXT = "shake_next";
    private static volatile boolean sShakeNext = false;
    private static volatile boolean sShakeNextLoaded = false;
    private FluteShakeNext shakeNext;
    /** Half Volume (2026-12-19, user request): ON = main gain
     *  x0.5 so even system volume step 1 is quiet. Persisted.
     *  Ruler (same night): ON ke andar level 10..50% (default
     *  50 = aadha), left = aur dheema. OFF = gain x1 normal. */
    public static final String NATIVE_QUEUE_KEY_HALF_VOLUME = "half_volume";
    public static final String NATIVE_QUEUE_KEY_HALF_VOLUME_LEVEL = "half_volume_level";
    public static final int HALF_VOLUME_LEVEL_MIN = 10;
    public static final int HALF_VOLUME_LEVEL_MAX = 50;
    public static final int HALF_VOLUME_LEVEL_DEFAULT = 50;
    private static volatile boolean sHalfVolume = false;
    private static volatile boolean sHalfVolumeLoaded = false;
    private static volatile int sHalfVolumeLevel = HALF_VOLUME_LEVEL_DEFAULT;
    private static volatile boolean sHalfVolumeLevelLoaded = false;
    public static int clampHalfVolumeLevel(int percent) {
        int snapped = Math.round(percent / 5f) * 5;
        return Math.max(HALF_VOLUME_LEVEL_MIN,
                Math.min(HALF_VOLUME_LEVEL_MAX, snapped));
    }
    public static int getHalfVolumeLevel(Context ctx) {
        if (!sHalfVolumeLevelLoaded && ctx != null) {
            try { sHalfVolumeLevel = clampHalfVolumeLevel(ctx
                    .getSharedPreferences(NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE)
                    .getInt(NATIVE_QUEUE_KEY_HALF_VOLUME_LEVEL,
                            HALF_VOLUME_LEVEL_DEFAULT)); }
            catch (Throwable ignored) {}
            sHalfVolumeLevelLoaded = true;
        }
        return sHalfVolumeLevel;
    }
    public static void setHalfVolumeLevel(Context ctx, int percent) {
        try {
            sHalfVolumeLevel = clampHalfVolumeLevel(percent);
            sHalfVolumeLevelLoaded = true;
            if (ctx != null) ctx.getSharedPreferences(NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(NATIVE_QUEUE_KEY_HALF_VOLUME_LEVEL, sHalfVolumeLevel).apply();
            DiagnosticsLog.log("VOLUME", "half volume level " + sHalfVolumeLevel + "%");
        } catch (Throwable ignored) {}
    }
    public static boolean isHalfVolume(Context ctx) {
        if (!sHalfVolumeLoaded && ctx != null) {
            try { sHalfVolume = ctx.getSharedPreferences(NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE)
                    .getBoolean(NATIVE_QUEUE_KEY_HALF_VOLUME, false); } catch (Throwable ignored) {}
            sHalfVolumeLoaded = true;
        }
        return sHalfVolume;
    }
    public static float halfGainFactor(Context ctx) {
        return isHalfVolume(ctx) ? getHalfVolumeLevel(ctx) / 100f : 1f;
    }
    public static void setHalfVolume(Context ctx, boolean on) {
        try {
            sHalfVolume = on; sHalfVolumeLoaded = true;
            if (ctx != null) ctx.getSharedPreferences(NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(NATIVE_QUEUE_KEY_HALF_VOLUME, on).apply();
            DiagnosticsLog.log("VOLUME", "half volume " + (on
                    ? "ON " + getHalfVolumeLevel(ctx) + "%" : "OFF"));
        } catch (Throwable ignored) {}
    }
    private static volatile boolean sParallelPlay = false;
    private static volatile boolean sParallelPlayLoaded = false;

    /** Parallel Play state. Loads the persisted copy once when a
     *  Context is available (KeepAliveService may ask before this
     *  service was ever created). Default OFF = old behaviour. */
    public static boolean isParallelPlay(Context ctx) {
        if (!sParallelPlayLoaded && ctx != null) {
            try {
                sParallelPlay = ctx.getSharedPreferences(
                        NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE)
                        .getBoolean(NATIVE_QUEUE_KEY_PARALLEL, false);
            } catch (Throwable ignored) {
            }
            sParallelPlayLoaded = true;
        }
        return sParallelPlay;
    }

    /** Web -> native Parallel Play toggle (bridge
     *  setParallelPlay). Main thread. ON: the main player stops
     *  handling audio focus entirely (no request that would pause
     *  YouTube/browser, no pause/duck when they take focus) and
     *  KeepAlive abandons any focus it holds. OFF: Media3 focus
     *  handling returns exactly as before. Headphone-unplug
     *  pause (becoming-noisy) is NOT focus and stays either way. */
    public static boolean isShakeNext(Context ctx) {
        if (!sShakeNextLoaded && ctx != null) {
            try {
                sShakeNext = ctx.getSharedPreferences(
                        NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE)
                        .getBoolean(NATIVE_QUEUE_KEY_SHAKE_NEXT, false);
            } catch (Throwable ignored) {
            }
            sShakeNextLoaded = true;
        }
        return sShakeNext;
    }

    /** Shake toggle: persist + live sensor on/off. Main thread. */
    public static void setShakeNext(Context ctx, boolean on) {
        try {
            sShakeNext = on;
            sShakeNextLoaded = true;
            if (ctx != null) {
                ctx.getSharedPreferences(NATIVE_QUEUE_PREFS,
                        Context.MODE_PRIVATE).edit()
                        .putBoolean(NATIVE_QUEUE_KEY_SHAKE_NEXT, on).apply();
            }
            FlutePlaybackService s = sInstance;
            if (s != null) s.applyShakeNext();
            DiagnosticsLog.log("ENGINE", "shake-next " + (on ? "ON" : "OFF"));
        } catch (Throwable ignored) {
        }
    }

    private void applyShakeNext() {
        try {
            if (isShakeNext(this)) {
                if (shakeNext == null) {
                    shakeNext = new FluteShakeNext(this, () ->
                            mainHandler.post(() -> {
                                // Sirf bajte gaane par Next; paused
                                // par jeb ka shake gaana shuru na kare.
                                if (!sUserPaused && player != null
                                        && player.getPlayWhenReady()
                                        && player.isPlaying()) {
                                    DiagnosticsLog.log("ENGINE",
                                            "shake -> next");
                                    onNotificationNext();
                                }
                            }));
                }
                shakeNext.start();
            } else if (shakeNext != null) {
                shakeNext.stop();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void setParallelPlay(Context ctx, boolean on) {
        try {
            sParallelPlay = on;
            sParallelPlayLoaded = true;
            if (ctx != null) {
                ctx.getSharedPreferences(NATIVE_QUEUE_PREFS,
                        Context.MODE_PRIVATE).edit()
                        .putBoolean(NATIVE_QUEUE_KEY_PARALLEL, on).apply();
            }
            FlutePlaybackService s = sInstance;
            if (s != null && s.player != null) {
                s.player.setAudioAttributes(
                        new AudioAttributes.Builder()
                                .setUsage(C.USAGE_MEDIA)
                                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                                .build(),
                        /* handleAudioFocus= */ !on);
            }
            DiagnosticsLog.log("FOCUS", "parallel play " + (on
                    ? "ON — no focus request, no pause/duck for other apps"
                    : "OFF — normal audio focus handling"));
        } catch (Throwable ignored) {
        }
    }

    /** The authoritative native queue: one JSONObject per entry with
     *  videoId / instanceId / title / artist / artworkUrl /
     *  durationMs. Guarded by sNativeQueueLock — syncNativeQueue runs
     *  on the main thread (posted by the bridge) but getCurrentStateJson
     *  and the advance paths also read it, so every access holds the
     *  lock. Static so it survives player rebuilds; persisted to
     *  NATIVE_QUEUE_PREFS on every change so it survives a
     *  kill-from-recents (restored in onCreate). */
    private static final Object sNativeQueueLock = new Object();
    private static final List<JSONObject> sNativeQueue = new ArrayList<>();
    private static volatile int sNativeQueueIndex = 0;
    /** Stage 1 owner protocol state (see FluteQueueOwner).
     *  sNativeQueueRevision bumps on every native queue/pointer
     *  mutation (persistNativeQueueLocked is the choke point) and
     *  is persisted + echoed in getCurrentStateJson so the web can
     *  adopt it as its base revision. The web session/revision/
     *  signature triple identifies the last applied web sync; a
     *  same-session stale revision is rejected in syncNativeQueue.
     *  Lifecycle: ON at the first Stage-1 sync / restore; updated
     *  only inside sNativeQueueLock; a new web session id resets
     *  the web revision baseline (page reload), never the native
     *  revision. Readers: syncNativeQueue, getCurrentStateJson,
     *  diagnostics. */
    public static final String NATIVE_QUEUE_KEY_REVISION = "queue_revision";
    public static final String NATIVE_QUEUE_KEY_WEB_SESSION = "queue_web_session";
    public static final String NATIVE_QUEUE_KEY_WEB_REVISION = "queue_web_revision";
    public static final String NATIVE_QUEUE_KEY_SIGNATURE = "queue_signature";
    private static volatile long sNativeQueueRevision = 0;
    private static volatile String sQueueWebSessionId = "";
    private static volatile long sQueueWebRevision = 0;
    private static volatile String sQueueSignature = "";
    /** Queue size as of the last applied web sync. Native
     *  growing past this (radio refill append) is how a stale-
     *  base sync is proven to be missing a native tail it never
     *  saw (merge-tail, audit batch B). -1 = no web sync yet
     *  this process (restored queue sets it to its size). */
    private static volatile int sQueueSizeAtLastWebSync = -1;
    /** Player repeat mode. Repeat-all loops the timeline in
     *  ExoPlayer ONLY when looping is the queue rule: >1 playable
     *  or playlist, and refill-at-end allowed. Lone tap / pure
     *  session stays OFF so ENDED -> radio/stop still runs. */
    private int effectivePlayerRepeatMode() {
        switch (FluteQueueTimeline.repeatForMode(sRepeatModeName)) {
            case ALL: {
                synchronized (sNativeQueueLock) {
                    boolean loopable = !sQueueNoRefillAtEnd
                            && (countPlayableLocked() > 1
                                    || sQueueIsPlaylist);
                    return loopable ? Player.REPEAT_MODE_ALL
                            : Player.REPEAT_MODE_OFF;
                }
            }
            case ONE:
                return Player.REPEAT_MODE_ONE;
            default:
                return Player.REPEAT_MODE_OFF;
        }
    }

    private void applyEffectiveRepeatMode(String why) {
        try {
            sRepeatMode = effectivePlayerRepeatMode();
            if (player != null) player.setRepeatMode(sRepeatMode);
            DiagnosticsLog.log("STATE", "repeat mode applied (" + why
                    + "): name=" + sRepeatModeName
                    + " playerMode=" + sRepeatMode
                   );
        } catch (Throwable ignored) {
        }
    }
    /** True once a queue has been synced (or restored) this process.
     *  The session-command Next/Prev intercept only reroutes when
     *  this is true — with no synced queue the old window behaviour
     *  is kept instead of stranding the user with nothing. */
    private static volatile boolean sNativeQueueSynced = false;
    /** v1.8.14: the full repeat-mode name the web asked for.
     *  sRepeatMode above stays the native player mode (ONE vs OFF);
     *  sRepeatAll is the web's repeat-all queue rule, which the
     *  player must never see as a repeat mode (see setRepeatMode). */
    private static volatile String sRepeatModeName = "off";
    /** True once the web set the repeat mode this process. The
     *  persisted copy restoreNativeQueue reads must not overwrite
     *  a mode the web already sent before the service existed
     *  (setRepeatMode has no Context to persist with when there
     *  is no service instance yet). */
    private static volatile boolean sRepeatModeSetThisProcess = false;
    private static volatile boolean sRepeatAll = false;
    /** v1.8.33 Repeat 2: like repeat-one (player holds
     *  REPEAT_MODE_ONE, natural end loops, single Next/Prev
     *  restarts) EXCEPT a second Next within 5s changes
     *  song, and the new song then repeats. Web sends the
     *  distinct name "two" (APK >= 1.8.33; older APKs got "one"
     *  from the web, so notification double-taps restarted). */
    private static volatile boolean sRepeatTwo = false;
    // Double-tap gate state lives in FluteRepeatNative (2026-12-22):
    // one native source of truth shared by notification, session /
    // headphone and (via the bridge) in-app Next/Prev, replacing the
    // separate native fields + web timer that could not see each
    // other's first tap.
    /** v1.9.46: notification heart colour — web syncs whether the
     *  current song is liked / in its source playlist; red heart
     *  when true, white otherwise. Read by buildCustomLayout and
     *  the unified media notification.
     *  v1.9.47: a lone boolean went stale whenever the WebView was
     *  dead (notification Next / auto-advance / service restart kept
     *  the PREVIOUS song's heart). Web now also syncs the full set
     *  of hearted videoIds (Liked ∪ source playlist), persisted in
     *  prefs; native recomputes filled/outline from the CURRENT
     *  media item on every transition, no web needed. The boolean
     *  remains as fallback until the first set sync. */
    private static volatile boolean sNotificationHeartRed = false;
    private static final java.util.Set<String> sHeartedIds =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static volatile boolean sHeartedIdsSynced = false;
    private static volatile String sCurrentVideoId = "";
    public static final String NATIVE_QUEUE_KEY_HEARTED = "hearted_ids";

    public static boolean isNotificationHeartRed() {
        if (sHeartedIdsSynced) {
            String vid = sCurrentVideoId;
            return vid != null && !vid.isEmpty() && sHeartedIds.contains(vid);
        }
        return sNotificationHeartRed;
    }

    /** Web -> native hearted-id set sync (bridge
     *  setNotificationHeartedIds). Main thread. Persists + refreshes
     *  both notification paths if the visible state changed. */
    public static void setNotificationHeartedIds(Context ctx, String json) {
        boolean before = isNotificationHeartRed();
        try {
            org.json.JSONArray arr = new org.json.JSONArray(json == null ? "[]" : json);
            synchronized (sHeartedIds) {
                sHeartedIds.clear();
                for (int i = 0; i < arr.length(); i++) {
                    String id = arr.optString(i, "");
                    if (!id.isEmpty()) sHeartedIds.add(id);
                }
            }
            sHeartedIdsSynced = true;
            if (ctx != null) {
                ctx.getSharedPreferences(NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE)
                        .edit().putString(NATIVE_QUEUE_KEY_HEARTED, arr.toString()).apply();
            }
        } catch (Throwable ignored) {
            return;
        }
        if (isNotificationHeartRed() != before) refreshHeartNotifications(ctx);
    }

    /** Restore persisted hearted ids (service onCreate, before any
     *  notification is built) so a restart shows filled on an
     *  already-hearted song even before the web syncs. */
    private void restoreHeartedIds() {
        try {
            String json = getSharedPreferences(NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE)
                    .getString(NATIVE_QUEUE_KEY_HEARTED, null);
            if (json == null) return;
            org.json.JSONArray arr = new org.json.JSONArray(json);
            synchronized (sHeartedIds) {
                sHeartedIds.clear();
                for (int i = 0; i < arr.length(); i++) {
                    String id = arr.optString(i, "");
                    if (!id.isEmpty()) sHeartedIds.add(id);
                }
            }
            sHeartedIdsSynced = true;
        } catch (Throwable ignored) {
        }
    }

    private static void refreshHeartNotifications(Context ctx) {
        // One card/session for native and web-engine playback:
        // refreshing the Media3 layout is the only heart path.
        FlutePlaybackService s = sInstance;
        if (s != null) {
            try { s.updateCustomLayout(s.showPauseIcon()); }
            catch (Throwable ignored) {}
        }
    }

    /** Web -> native heart sync (bridge setNotificationLiked).
     *  Main thread. Refreshes both notification paths in place;
     *  design/buttons/position unchanged. */
    public static void setNotificationHeartRed(Context ctx, boolean red) {
        boolean before = isNotificationHeartRed();
        sNotificationHeartRed = red;
        if (isNotificationHeartRed() != before) refreshHeartNotifications(ctx);
    }
    /** v1.8.14: generation guard for native advances. Every
     *  playQueueEntryAt captures the generation; its resolve callback
     *  plays only when it is still the latest — a rapid second tap
     *  (or a fresh sync) invalidates the in-flight extraction instead
     *  of letting the slower one win and play the wrong track. Same
     *  discipline as the bridge's nextGen / prevGen / next2Gen. */
    private static final AtomicLong sNativeAdvanceGen = new AtomicLong(0);
    /** v1.8.29: pending native advance target + completion time.
     *  Rapid notification Next taps each moved the pointer
     *  synchronously (v1.8.26), but the web's debounced queue sync
     *  (150ms) could land mid-resolve carrying the PRE-tap index:
     *  syncNativeQueue overwrote the pointer back and bumped the
     *  generation, discarding the in-flight advance — so the next
     *  tap computed the same wrap again ("repeat-all wrap to
     *  index 0" over and over, songs flip-flopping, 2026-12-15
     *  log). While an advance is pending (and for a short grace
     *  after it lands), a sync of the SAME queue carrying a
     *  different index is stale: entries update, pointer and
     *  generation do not. */
    private static volatile int sPendingAdvanceIndex = -1;
    private static volatile long sLastAdvanceAtMs = 0;
    private static volatile int sLastAdvanceIndex = -1;
    /** v1.8.30: videoId of the pending / last advance. The stale-sync
     *  guard originally required the WHOLE queue to be identical —
     *  but backgrounded, the web's similar refill keeps appending
     *  (queue 22->31->41 in the 2026-12-15 19:32 log), so the sync
     *  landing mid-advance carried a LONGER queue, sameQueue failed,
     *  the generation bumped and the notification Next advance was
     *  discarded x3; nothing played until the app was opened and
     *  the web pointer moved 4->8. A sync whose entry AT the
     *  intended index is still the advance's videoId is the same
     *  queue for pointer purposes, however much refill appended. */
    private static volatile String sPendingAdvanceVideoId = "";
    private static volatile String sLastAdvanceVideoId = "";
    /** Audit fix (item 1): instanceIds of the pending / last advance.
     *  The stale-sync guard matched videoId only, so with stacked
     *  copies of one song a sync carrying a DIFFERENT copy at the
     *  intended index looked intact and the pointer landed on the
     *  wrong copy. Empty when the web entry had no instanceId —
     *  then the guard falls back to videoId-only (best effort). */
    private static volatile String sPendingAdvanceInstanceId = "";
    private static volatile String sLastAdvanceInstanceId = "";
    /** Audit hardening: when the pending advance was set. A pending
     *  advance older than ~10s is dead (its resolve never landed) —
     *  the stale-sync guard must not block web syncs forever. */
    private static volatile long sPendingAdvanceAtMs = 0;

    /** Placeholder hold (2026-12-26 Little Dark Age): AUTO/SEEK
     *  placeholder par land ho to turant skip nahi — urgent
     *  match (negative park bypass) ka intezaar, match mile to
     *  wahi gaana, pakka fail/timeout par hi skip. Generation
     *  har naye hold/transport par badhta hai taaki purana
     *  match naye pointer par na land kare. ON: hold start,
     *  OFF: match/fail/timeout/pointer-move check. */
    private volatile int placeholderHoldGen = 0;
    private volatile int placeholderHoldIndex = -1;

    /** Premature AUTO guard (2026-12-27 19:57 auto-jump):
     *  QKThr (145s) 7s, alan watts 2s, Space II (170s) 9s —
     *  bina Next, bina ERROR/403 line, PAUSED ke baad seedha
     *  agla gaana. Manual/session/terminal/placeholder sab
     *  SEEK transition + log karte hain; chup-chaap advance
     *  sirf ExoPlayer AUTO (item EOF) hai — precache head
     *  (128KB~7s / 64KB~3s) poora gaana samajh kar EOF.
     *  Landing yahan note hoti hai (har transition), AUTO
     *  15s ke andar + duration 60s se zyada ho to premature:
     *  partial head evict + fresh link, wahi gaana 0 se.
     *  Bounded: ek videoId par 10min me ek hi rescue, dusri
     *  baar advance jaane do (loop nahi). User seek-to-end
     *  par eligibility band (onPositionDiscontinuity). */
    private volatile int sLandingIndex = -1;
    private volatile String sLandingVideoId = "";
    private volatile long sLandingAtMs = 0;
    private volatile long sLandingDurationMs = 0;
    private volatile boolean sLandingGuardEligible = false;
    private static final java.util.Map<String, Long>
            sPrematureAutoRescueAtMs =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void clearPendingAdvance() {
        sPendingAdvanceIndex = -1;
        sPendingAdvanceVideoId = "";
        sPendingAdvanceInstanceId = "";
        sPendingAdvanceAtMs = 0;
    }

    private static void clearLastAdvanceGrace() {
        sLastAdvanceIndex = -1;
        sLastAdvanceVideoId = "";
        sLastAdvanceInstanceId = "";
        sLastAdvanceAtMs = 0;
    }

    /** Audit fix (item 25, native half): playlist context for the
     *  synced queue, IF the web sends it. Current payloads carry
     *  only queue/index/positionMs, so this stays false and
     *  behaviour is unchanged; when the web adds
     *  "isPlaylist":true (or "queueContext":"playlist") for a
     *  playlist/liked/album queue, a 1-song repeat-all queue wraps
     *  instead of radio-refilling. A lone-song tap sends false, so
     *  its desired refill still happens. Persisted with the queue. */
    private static volatile boolean sQueueIsPlaylist = false;
    public static final String NATIVE_QUEUE_KEY_IS_PLAYLIST = "is_playlist";
    /** Audit Part B (2026-12-17): artist-page / Recently Played
     *  bundle session (Smart Shuffle off) — queue end STOPS, never
     *  radio-refills, on every native surface (ENDED, notification
     *  Next, headphone/session Next, terminal-error skip). A
     *  playlist end refill stays allowed, so this is separate
     *  from sQueueIsPlaylist, which conflated the two and leaked
     *  similar songs into artist/bundle queues natively. */
    private static volatile boolean sQueueNoRefillAtEnd = false;
    public static final String NATIVE_QUEUE_KEY_NO_REFILL = "no_refill_at_end";

    /** Audit fix (item 7): single-delivery claims. The service
     *  listener and the MainActivity MediaController both observe
     *  the same player; ENDED/error/TrackChanged used to be
     *  delivered by both (double radio refill; the controller's
     *  plain error defeating the service's 2004 retry-fresh).
     *  The service is now the sole error deliverer and owns ENDED
     *  whenever a queue is synced; these claims dedupe the
     *  remaining overlap (TrackChanged controller vs backstop,
     *  repeated ENDED/error for the same item). */
    private static volatile String sLastTrackChangedMediaId = "";
    private static volatile long sLastTrackChangedAtMs = 0;
    private static volatile String sLastEndedMediaId = "";
    private static volatile long sLastEndedAtMs = 0;
    private static volatile String sLastErrorKey = "";
    private static volatile long sLastErrorAtMs = 0;

    /** True when this TrackChanged delivery is the first for this
     *  mediaId inside the dedupe window; false = duplicate, drop. */
    public static synchronized boolean claimTrackChangedDelivery(String mediaId) {
        if (mediaId == null || mediaId.isEmpty()) return true;
        long now = System.currentTimeMillis();
        if (mediaId.equals(sLastTrackChangedMediaId)
                && now - sLastTrackChangedAtMs < 1500) {
            return false;
        }
        sLastTrackChangedMediaId = mediaId;
        sLastTrackChangedAtMs = now;
        return true;
    }

    /** True when native owns ENDED (a synced, non-empty queue):
     *  the controller must not also forward __fluteNativeEnded. */
    public static boolean nativeOwnsEnded() {
        synchronized (sNativeQueueLock) {
            return sNativeQueueSynced && !sNativeQueue.isEmpty();
        }
    }

    /** Audit fix (items 2/9): an explicit web play request (bridge
     *  playNativeTrack, BEFORE its extraction) or a pause/stop
     *  cancels any pending native advance / radio refill — the
     *  generation bump discards the in-flight resolve, and
     *  pending/grace clear so the next web sync is judged on its
     *  own merits. Pointer revert is the caller's job where a
     *  playing item is known (see cancelPendingLoad). */
    public static void noteExplicitPlayRequest() {
        sNativeAdvanceGen.incrementAndGet();
        clearPendingAdvance();
        clearLastAdvanceGrace();
        // Recheck 2026-12-20 (O1): an explicit tap discards any
        // pending advance — its optimistic card title must go too,
        // or the discarded Next target shows through the whole
        // explicit extraction (and pins if that fails).
        FlutePlaybackService s = sInstance;
        if (s != null) {
            s.mainHandler.post(() -> {
                try { s.clearOptimisticCardAndRepost(); }
                catch (Throwable ignored) {}
            });
        }
    }

    /** Tap-a-new-song silence (2026-12-16 live report: tapped
     *  Saibo while Teri Ore played, old song kept playing ~2s
     *  through the extraction): pause the old audio the moment
     *  an explicit play for a DIFFERENT song starts resolving,
     *  instead of when ACTION_PLAY lands. The card/session stay
     *  (paused hold, design untouched); the new load replaces
     *  the item as before. Same song already starting is left
     *  alone — the ACTION_PLAY dedupe adopts it, and pausing it
     *  would break that. Direct player.pause(), not
     *  ACTION_PAUSE: no pending-load pointer revert, the web
     *  queue sync owns the pointer for the tapped song. Main
     *  thread via the service handler (bridge calls arrive on
     *  the JS thread). */
    public static void pauseForExplicitPlay(String videoId) {
        FlutePlaybackService s = sInstance;
        if (s == null || videoId == null || videoId.isEmpty()) return;
        final long genAtEnqueue = sPlayLandingGen.get();
        s.mainHandler.post(() -> {
            try {
                if (s.player == null
                        || s.player.getCurrentMediaItem() == null) return;
                // Stale pause guard: enqueue ke baad koi play land
                // ho gaya to ye pause purane gaane ke liye tha —
                // naye ko rokna hi Sweater Weather wala bug hai.
                if (sPlayLandingGen.get() != genAtEnqueue) {
                    DiagnosticsLog.log("ENGINE",
                            "stale explicit-play pause skipped —"
                            + " play land ho chuka tha");
                    return;
                }
                // Same song = reconnect/replay, old audio nahi hai:
                // pause karne se playWhenReady girta tha aur
                // landing paused reh jati thi (Sweater Weather
                // 17:17, pos 188s par isSameSongAlreadyStarting
                // ka 8s guard bhi fail). ACTION_PLAY khud seek+
                // play karega; beech me silence chahiye hi nahi.
                if (videoId.equals(videoIdOf(
                        s.player.getCurrentMediaItem().mediaId))) {
                    return;
                }
                // Tap on a DIFFERENT song supersedes a 2004 retry
                // still extracting for the old one — its landing
                // must not resurrect the old song over the tap.
                s.cancelErrorRetry("explicit play tap");
                s.clearRecoveryIntent("explicit different play");
                if (s.isSameSongAlreadyStarting(videoId)) return;
                if (s.player.getPlayWhenReady()) {
                    s.player.pause();
                    s.persistPlaybackIntentFromPlayer();
                    s.schedulePausedForegroundHold(false);
                    DiagnosticsLog.log("ENGINE",
                            "explicit play — old audio paused instantly while new song loads");
                }
            } catch (Throwable ignored) {
            }
        });
    }

    /** Re-check (2026-12-16): a bridge tap extraction (playNativeTrack
     *  / innerTubePlay) takes ~1s; a notification/headphone pause or
     *  Next/Prev landing inside that window is the NEWER user action
     *  and must win. The bridge requestId guard only knows about
     *  bridge pause()/stop() and newer taps, so the extraction used
     *  to land afterwards and ACTION_PLAY overrode the pause (or
     *  hijacked the Next). Explicit user actions stamp this; the
     *  bridge callback discards a play that started before it.
     *  ENDED/radio auto-advance deliberately do NOT stamp it — a
     *  user tap still extracting when the old song ends should win. */
    private static volatile long sExplicitPlaySupersededAtMs = 0;
    private static volatile String sExplicitPlaySupersededReason = "";

    public static void noteExplicitPlaySuperseded() {
        noteExplicitPlaySuperseded("unknown");
    }

    public static void noteExplicitPlaySuperseded(String reason) {
        sExplicitPlaySupersededAtMs = System.currentTimeMillis();
        sExplicitPlaySupersededReason = reason == null ? "" : reason;
    }

    public static String explicitPlaySupersededReason() {
        return sExplicitPlaySupersededReason;
    }

    /** Tap-silence: pause whatever is sounding WITHOUT stamping
     *  superseded / cancelling pending loads (see FluteBridge
     *  pauseForTap — the tap's own pause must never cancel the
     *  tapped song). Card/session stay via paused hold. */
    public static void pauseForTapSilence() {
        FlutePlaybackService s = sInstance;
        if (s == null) return;
        final long genAtEnqueue = sPlayLandingGen.get();
        s.mainHandler.post(() -> {
            try {
                // Stale tap-silence: naya gaana land ho chuka to
                // ye pause usi ko rok dega — skip (user pause
                // ACTION_PAUSE se aata hai, ye raasta nahi).
                if (sPlayLandingGen.get() != genAtEnqueue) {
                    DiagnosticsLog.log("ENGINE",
                            "stale tap-silence pause skipped —"
                            + " play land ho chuka tha");
                    return;
                }
                if (s.player != null && s.player.getPlayWhenReady()) {
                    s.player.pause();
                    s.persistPlaybackIntentFromPlayer();
                    s.schedulePausedForegroundHold(false);
                }
            } catch (Throwable ignored) {
            }
        });
    }

    public static boolean explicitPlaySupersededSince(long startedAtMs) {
        return sExplicitPlaySupersededAtMs > startedAtMs;
    }

    /** Audit fix (item 20): queue a web command for an activity
     *  that is gone and relaunch it — MainActivity drains the
     *  command once the page is ready. Used by the keep-alive
     *  notification buttons / session callbacks and the native
     *  heart when there is no live activity to call into. */
    public static void queueWebCommandAndRelaunch(Context ctx, String command) {
        try {
            queuePendingWebCommand(command);
            Intent i = new Intent(ctx, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            ctx.startActivity(i);
            DiagnosticsLog.log("NOTIF", "web command \"" + command
                    + "\" queued + activity relaunched (no live activity)");
        } catch (Throwable ignored) {
        }
    }
    /** v1.8.14: the InnerTube client for the native radio refill
     *  (tryNativeRadioRefill). A dedicated instance — FluteBridge
     *  owns its own, and the service must fetch radio when the
     *  WebView is dead, so it cannot borrow the bridge's. Cheap to
     *  construct (a thread pool + a main-thread handler, no
     *  network in the constructor). */
    private static final InnerTubeClient sRadioClient = new InnerTubeClient();
    /** Radio refill fetch in flight (seed + start time). Repeated
     *  Next taps at the queue end / ENDED re-fires used to start
     *  parallel RDAMVM fetches for the same seed; all but the
     *  first were discarded by the generation guard after wasting
     *  the network. A fetch older than 30s is presumed dead and
     *  a new one may start. */
    private static volatile String sRadioRefillSeed = "";
    private static volatile long sRadioRefillAtMs = 0;
    /** Generation the in-flight radio fetch captured. Dedupe is
     *  only valid for the SAME generation: a fetch cancelled by a
     *  pause (generation bump) will discard its batch, so a Next
     *  tap after the pause must start a fresh fetch instead of
     *  joining the doomed one and doing nothing for up to 20s. */
    private static volatile long sRadioRefillGen = -1;
    /** Audit batch B: refill-origin advance tracking. ON when a
     *  radio batch appends and its first entry starts playing
     *  (seed index + first appended index recorded); OFF when
     *  that advance lands, gives up (after recovery), or a
     *  newer user action cancels the pending load. Readers:
     *  onAdvanceResolved give-up — an extraction failure run
     *  through the appended batch used to leave the old song
     *  paused forever with the pointer stranded in the tail;
     *  now it reverts the pointer to the seed and runs
     *  refillFailedRecovery (wrap / resume old song). */
    private static volatile int sRefillOriginSeedIndex = -1;
    private static volatile int sRefillOriginFirstNewIndex = -1;

    /** v1.8.14: count of entries with a non-empty videoId
     *  (placeholders excluded). Caller MUST hold sNativeQueueLock. */
    private static int countPlayableLocked() {
        int n = 0;
        for (JSONObject e : sNativeQueue) {
            if (e != null && !e.optString("videoId", "").isEmpty()) n++;
        }
        return n;
    }

    /** v1.8.9: set the native repeat mode ('one'/'two' ->
     *  REPEAT_MODE_ONE, anything else -> OFF; 'two' additionally
     *  arms the double-tap Next/Prev rule). Safe before the player exists — the mode
     *  is stored and applied in buildPlayer. Must be called on the main
     *  thread (ExoPlayer verifies the application thread); the bridge
     *  posts here via runOnUiThread. */
    public static void setRepeatMode(String mode) {
        try {
            String m = mode == null ? "off" : mode;
            sRepeatModeSetThisProcess = true;
            sRepeatModeName = m;
            sRepeatAll = "all".equals(m);
            sRepeatTwo = "two".equals(m);
            if (!sRepeatTwo) { FluteRepeatNative.reset(); }
            FlutePlaybackService s = sInstance;
            // Timeline: repeat-all loops the full timeline inside
            // ExoPlayer. Stage 1 keeps ONE/OFF only (see
            // effectivePlayerRepeatMode).
            int nativeMode = s != null
                    ? s.effectivePlayerRepeatMode()
                    : (("one".equals(m) || sRepeatTwo)
                            ? Player.REPEAT_MODE_ONE
                            : Player.REPEAT_MODE_OFF);
            sRepeatMode = nativeMode;
            if (s != null && s.player != null) {
                s.player.setRepeatMode(nativeMode);
                DiagnosticsLog.log("STATE", "native repeat mode: " + m
                        + " playerMode=" + nativeMode
                       );
                // Audit (shuffle/repeat): reconcile the window with
                // the new mode. Entering repeat-all must ADD the
                // wrap neighbours at the queue ends; leaving it
                // (all -> two -> off) must CLEAR them, or natural
                // end auto-advances into the stale wrap item q[0]
                // instead of ENDED -> refill/stop. A repeat toggle
                // changes no queue entry, so no sync/refill was
                // triggered before. No-op when nothing is loaded.
                s.reconcileTimeline("repeat mode " + m);
            }
            if (s != null) {
                // Repeat mode shares the prefs file; not a queue
                // mutation, so the Stage 1 revision must not move.
                persistNativeQueue(s.getApplicationContext(), false);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Playback speed (0.5x–3x from the web menu; clamped here so
     *  a bad value can never stall or chipmunk playback). Safe
     *  before the player exists — stored and applied in
     *  buildPlayer. Must be called on the main thread (ExoPlayer
     *  verifies the application thread); the bridge posts here. */
    public static void setPlaybackSpeed(float speed) {
        try {
            float clamped = Float.isNaN(speed) ? 1f
                    : Math.max(0.5f, Math.min(3f, speed));
            sPlaybackSpeedSetThisProcess = true;
            if (clamped == sPlaybackSpeed && sInstance != null
                    && sInstance.player != null
                    && sInstance.player.getPlaybackParameters().speed == clamped) {
                // Already applied — the web re-sends on every track
                // change / play start; don't spam the player or log.
                // Verify the PLAYER's actual speed, not just the
                // stored value: if buildPlayer's apply ever failed
                // silently, the stored-only check would early-return
                // forever and the menu speed would never land.
                return;
            }
            sPlaybackSpeed = clamped;
            FlutePlaybackService s = sInstance;
            if (s != null && s.player != null) {
                s.player.setPlaybackSpeed(clamped);
                // Log the PLAYER's actual speed, not the request:
                // "menu says 1.5x, song plays 1x" must be provable
                // from one diagnostics line.
                DiagnosticsLog.log("STATE", "native playback speed: requested "
                        + clamped + "x, player now "
                        + s.player.getPlaybackParameters().speed + "x");
            } else {
                DiagnosticsLog.log("STATE", "native playback speed: " + clamped
                        + "x stored (no player yet, applied in buildPlayer)");
            }
            if (s != null) {
                // Speed shares the prefs file; not a queue
                // mutation, so the Stage 1 revision must not move.
                persistNativeQueue(s.getApplicationContext(), false);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- v1.8.14: native queue store / sync / persist ----

    /** One queue entry, copied into the canonical shape (missing
     *  fields default to "" / 0 so a partial web payload can never
     *  NPE a later reader). */
    private static JSONObject copyQueueEntry(JSONObject e) {
        JSONObject c = new JSONObject();
        try {
            c.put("videoId", e.optString("videoId", ""));
            c.put("instanceId", e.optString("instanceId", ""));
            c.put("title", e.optString("title", ""));
            c.put("artist", e.optString("artist", ""));
            c.put("artworkUrl", e.optString("artworkUrl", ""));
            c.put("durationMs", e.optLong("durationMs", 0));
            // Trim segment (2027-01-02): web har entry ke saath
            // trimStartMs/trimEndMs bhejta hai taaki background
            // auto-advance bhi segment ke andar rahe. Purani web
            // payload / radio refill entry me field nahi = 0/0
            // (untrimmed). Negative corrupt value 0 par clamp.
            c.put("trimStartMs", Math.max(0, e.optLong("trimStartMs", 0)));
            c.put("trimEndMs", Math.max(0, e.optLong("trimEndMs", 0)));
        } catch (Exception ignored) {
        }
        return c;
    }

    /** Caller MUST hold sNativeQueueLock. */
    private static JSONArray nativeQueueJsonLocked() {
        JSONArray arr = new JSONArray();
        for (JSONObject e : sNativeQueue) {
            arr.put(copyQueueEntry(e));
        }
        return arr;
    }

    private static JSONArray nativeQueueJson() {
        synchronized (sNativeQueueLock) {
            return nativeQueueJsonLocked();
        }
    }

    /** Caller MUST hold sNativeQueueLock. Exact instanceId match wins
     *  (stacked copies of one song are distinct entries); a bare
     *  videoId match is the fallback when the caller has no instance
     *  id (old web / old items). -1 when nothing matches. */
    private static int indexOfQueueEntryLocked(String videoId, String instanceId) {
        if (videoId == null || videoId.isEmpty()) return -1;
        int videoFallback = -1;
        for (int i = 0; i < sNativeQueue.size(); i++) {
            JSONObject e = sNativeQueue.get(i);
            if (e == null) continue;
            if (!videoId.equals(e.optString("videoId", ""))) continue;
            if (instanceId != null && !instanceId.isEmpty()) {
                if (instanceId.equals(e.optString("instanceId", ""))) return i;
                if (videoFallback < 0) videoFallback = i;
            } else {
                return i;
            }
        }
        return videoFallback;
    }

    /** Caller MUST hold sNativeQueueLock. Stage 1: this is the
     *  single choke point every queue/pointer mutation already
     *  passes through, so the native owner revision bumps here —
     *  no mutation path can forget it. Repeat/speed persists pass
     *  queueMutation=false: they share the prefs file but are not
     *  queue mutations and must not move the revision. */
    private static void persistNativeQueueLocked(Context ctx) {
        persistNativeQueueLocked(ctx, true);
    }

    // Native-queue list save (20-audit native): serialize + write
    // OFF the main thread. Snapshot (primitive rows + scalars) is
    // taken under sNativeQueueLock — that copy is the only main-
    // thread work; JSONArray building + prefs write run on a
    // single background thread. Revision still bumps immediately
    // (owner protocol), writes coalesce 700ms so a rapid-Next
    // burst writes only its latest state.
    // Scheduled-write flag lifecycle: ON when the coalesced write
    // is scheduled (sPersistScheduled=true, future stored);
    // clear success AND failure when the write runnable starts
    // (it takes the latest snapshot, so a mutation during the
    // write schedules a fresh one); expiry 700ms coalesce window;
    // readers persistNativeQueueLocked + flushNativeQueuePersist.
    // Flush semantics preserved: flush cancels the pending
    // coalesce, snapshots current state, writes it on the bg
    // thread and waits (bounded 2s) — onDestroy/onTaskRemoved
    // still leave the latest list on disk; timeout/rejection
    // falls back to an inline write with a log, never silent loss.
    private static final class QueueSnapshot {
        final java.util.List<String[]> rows;
        final java.util.List<Long> durations;
        final java.util.List<long[]> trims;
        final int index;
        final String repeat;
        final float speed;
        final boolean isPlaylist;
        final boolean noRefill;
        final long revision;
        final String webSession;
        final long webRevision;
        final String signature;
        QueueSnapshot(java.util.List<String[]> rows,
                      java.util.List<Long> durations,
                      java.util.List<long[]> trims, int index,
                      String repeat, float speed, boolean isPlaylist,
                      boolean noRefill, long revision, String webSession,
                      long webRevision, String signature) {
            this.rows = rows;
            this.durations = durations;
            this.trims = trims;
            this.index = index;
            this.repeat = repeat;
            this.speed = speed;
            this.isPlaylist = isPlaylist;
            this.noRefill = noRefill;
            this.revision = revision;
            this.webSession = webSession;
            this.webRevision = webRevision;
            this.signature = signature;
        }
    }

    /** Caller MUST hold sNativeQueueLock. Primitive snapshot only —
     *  no JSON building under the lock or on the caller thread. */
    private static QueueSnapshot snapshotNativeQueueLocked() {
        java.util.List<String[]> rows =
                new java.util.ArrayList<>(sNativeQueue.size());
        java.util.List<Long> durations =
                new java.util.ArrayList<>(sNativeQueue.size());
        java.util.List<long[]> trims =
                new java.util.ArrayList<>(sNativeQueue.size());
        for (JSONObject e : sNativeQueue) {
            if (e == null) {
                rows.add(new String[]{"", "", "", "", ""});
                durations.add(0L);
                trims.add(new long[]{0, 0});
            } else {
                rows.add(new String[]{
                        e.optString("videoId", ""),
                        e.optString("instanceId", ""),
                        e.optString("title", ""),
                        e.optString("artist", ""),
                        e.optString("artworkUrl", "")});
                durations.add(e.optLong("durationMs", 0));
                // Trim segment persist bhi: kill ke baad restore
                // par web sync se pehle background advance chale
                // to segment waisa hi rahe.
                trims.add(new long[]{
                        e.optLong("trimStartMs", 0),
                        e.optLong("trimEndMs", 0)});
            }
        }
        return new QueueSnapshot(rows, durations, trims,
                sNativeQueueIndex,
                sRepeatModeName, sPlaybackSpeed, sQueueIsPlaylist,
                sQueueNoRefillAtEnd, sNativeQueueRevision,
                sQueueWebSessionId, sQueueWebRevision, sQueueSignature);
    }

    private static final java.util.concurrent.ScheduledExecutorService
            sPersistExecutor =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        Thread t = new Thread(r, "Flute-QueuePersist");
                        t.setDaemon(true);
                        return t;
                    });
    private static final Object sPersistLock = new Object();
    private static Context sPersistCtx;
    private static QueueSnapshot sPersistLatest;
    private static boolean sPersistScheduled;
    private static java.util.concurrent.ScheduledFuture<?> sPersistFuture;
    private static final ThreadLocal<Boolean> sInPersistThread =
            new ThreadLocal<>();

    private static final Runnable sPersistRunnable = () -> {
        Context ctx;
        QueueSnapshot snap;
        synchronized (sPersistLock) {
            sPersistScheduled = false;
            sPersistFuture = null;
            ctx = sPersistCtx;
            snap = sPersistLatest;
            sPersistLatest = null;
        }
        if (ctx == null || snap == null) return;
        sInPersistThread.set(Boolean.TRUE);
        try {
            writeNativeQueueSnapshot(ctx, snap);
        } finally {
            sInPersistThread.remove();
        }
    };

    static void flushNativeQueuePersist() {
        Context ctx;
        QueueSnapshot snap;
        synchronized (sPersistLock) {
            if (sPersistFuture != null) {
                sPersistFuture.cancel(false);
                sPersistFuture = null;
            }
            sPersistScheduled = false;
            ctx = sPersistCtx;
            sPersistLatest = null;
        }
        if (ctx == null) return;
        synchronized (sNativeQueueLock) {
            snap = snapshotNativeQueueLocked();
        }
        if (Boolean.TRUE.equals(sInPersistThread.get())) {
            writeNativeQueueSnapshot(ctx, snap);
            return;
        }
        try {
            sPersistExecutor.submit(() -> {
                sInPersistThread.set(Boolean.TRUE);
                try {
                    writeNativeQueueSnapshot(ctx, snap);
                } finally {
                    sInPersistThread.remove();
                }
            }).get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Throwable t) {
            DiagnosticsLog.log("STATE",
                    "queue persist flush bg write failed (" + t
                    + ") — inline write");
            writeNativeQueueSnapshot(ctx, snap);
        }
    }

    private static void persistNativeQueueLocked(Context ctx,
                                                 boolean queueMutation) {
        if (queueMutation) sNativeQueueRevision++;
        if (ctx == null) return;
        QueueSnapshot snap = snapshotNativeQueueLocked();
        synchronized (sPersistLock) {
            sPersistCtx = ctx.getApplicationContext();
            sPersistLatest = snap;
            if (sPersistScheduled) return;
            sPersistScheduled = true;
            try {
                sPersistFuture = sPersistExecutor.schedule(
                        sPersistRunnable, 700L,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Throwable t) {
                sPersistScheduled = false;
                sPersistFuture = null;
                DiagnosticsLog.log("STATE",
                        "queue persist schedule failed: " + t);
            }
        }
    }

    /** Background thread only (flush fallback excepted): build the
     *  JSON and write prefs from the snapshot. */
    private static void writeNativeQueueSnapshot(Context ctx,
                                                 QueueSnapshot snap) {
        try {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < snap.rows.size(); i++) {
                String[] r = snap.rows.get(i);
                JSONObject o = new JSONObject();
                o.put("videoId", r[0]);
                o.put("instanceId", r[1]);
                o.put("title", r[2]);
                o.put("artist", r[3]);
                o.put("artworkUrl", r[4]);
                o.put("durationMs", snap.durations.get(i));
                long[] trim = snap.trims.get(i);
                o.put("trimStartMs", trim[0]);
                o.put("trimEndMs", trim[1]);
                arr.put(o);
            }
            SharedPreferences prefs = ctx.getSharedPreferences(
                    NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = prefs.edit();
            ed.putString(NATIVE_QUEUE_KEY_JSON, arr.toString());
            ed.putInt(NATIVE_QUEUE_KEY_INDEX, snap.index);
            ed.putString(NATIVE_QUEUE_KEY_REPEAT, snap.repeat);
            ed.putFloat(NATIVE_QUEUE_KEY_SPEED, snap.speed);
            ed.putBoolean(NATIVE_QUEUE_KEY_IS_PLAYLIST, snap.isPlaylist);
            ed.putBoolean(NATIVE_QUEUE_KEY_NO_REFILL, snap.noRefill);
            ed.putLong(NATIVE_QUEUE_KEY_REVISION, snap.revision);
            ed.putString(NATIVE_QUEUE_KEY_WEB_SESSION, snap.webSession);
            ed.putLong(NATIVE_QUEUE_KEY_WEB_REVISION, snap.webRevision);
            ed.putString(NATIVE_QUEUE_KEY_SIGNATURE, snap.signature);
            ed.apply();
        } catch (Throwable ignored) {
        }
    }

    private static void persistNativeQueue(Context ctx) {
        synchronized (sNativeQueueLock) {
            persistNativeQueueLocked(ctx);
        }
    }

    private static void persistNativeQueue(Context ctx,
                                           boolean queueMutation) {
        synchronized (sNativeQueueLock) {
            persistNativeQueueLocked(ctx, queueMutation);
        }
    }

    /** Canonical signature rows for the Stage 1 owner protocol —
     *  same fields the web signature covers (position excluded). */
    private static List<String> queueSignatureRows(List<JSONObject> entries) {
        List<String> rows = new ArrayList<>();
        for (JSONObject e : entries) {
            if (e == null) {
                rows.add("");
                continue;
            }
            rows.add(e.optString("videoId", "") + "\u001f"
                    + e.optString("instanceId", "") + "\u001f"
                    + e.optString("title", "") + "\u001f"
                    + e.optString("artist", "") + "\u001f"
                    + e.optString("artworkUrl", "") + "\u001f"
                    + e.optLong("durationMs", 0) + "\u001f"
                    // Trim bhi signature me (web signature jaisa):
                    // trim badla to sync idempotent nahi, naya
                    // segment apply hoga.
                    + e.optLong("trimStartMs", 0) + "\u001f"
                    + e.optLong("trimEndMs", 0));
        }
        return rows;
    }

    /**
     * v1.8.14: THE sync entry point — FluteBridge.syncNativeQueue
     * forwards the web's payload here. Payload shape (contract):
     * {"queue":[{"videoId","instanceId","title","artist",
     * "artworkUrl","durationMs"}],"index":n,"positionMs":ms}.
     * The queue REPLACES the stored one wholesale (the web is the
     * author; this side never merges), the index is clamped into
     * range, and the result is persisted at once. Entries with an
     * empty videoId are KEPT as placeholders, never dropped:
     * unresolved imported / Spotify tracks ride the web queue with
     * videoId '' so the index never shifts (see
     * buildNativeQueuePayload), so dropping them here would shorten
     * the native queue, misplace the pointer, and let sync-back
     * overwrite the web queue with the truncated one. Placeholders
     * are skipped at PLAY time instead (see findPlayableIndexLocked
     * / playQueueEntryAt). A fresh sync invalidates any in-flight
     * native advance (generation bump).
     * positionMs is NOT applied here — the web sends it so the state
     * JSON can echo the pointer; seeking is the web's play path, and
     * a mid-song sync must never yank the playhead. Must be called
     * on the main thread (the bridge posts here via runOnUiThread)
     * so it orders against ACTION_PLAY index updates.
     */
    public static void syncNativeQueue(Context ctx, String json) {
        try {
            JSONObject payload = new JSONObject(json);
            JSONArray arr = payload.optJSONArray("queue");
            if (arr == null) {
                // A payload with no queue array is malformed, not
                // an instruction to wipe the native queue (and
                // persist the wipe). Keep the stored queue.
                DiagnosticsLog.log("STATE", "syncNativeQueue ignored — no queue array");
                return;
            }
            // No index in the payload: keep the current pointer
            // (clamped below) instead of resetting it to 0.
            int index = payload.has("index")
                    ? payload.optInt("index", 0) : sNativeQueueIndex;
            List<JSONObject> next = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject e = arr.optJSONObject(i);
                    if (e == null) continue;
                    // v1.8.14 fix: empty-videoId placeholders are KEPT
                    // (see doc above) — never skip them here.
                    next.add(copyQueueEntry(e));
                }
            }
            // Audit fix (item 25): optional playlist context — see
            // sQueueIsPlaylist. Absent in current payloads.
            boolean heartBeforeSync = isNotificationHeartRed();
            boolean acceptedSyncDiscardedAdvance = false;
            // Player-tap echo sync (2026-12-25): set inside the
            // lock when this sync only confirms a native advance
            // that already landed (identical entries/flags,
            // pointer already native's). The reconcile + prefetch
            // re-arm after the lock are then skipped — landing
            // already did both, and running them again ~150ms
            // after the tap put main-thread work inside the
            // BUFFERING->READY window. Notification Next never
            // pays this (web suppresses its echo sync); player
            // Next did, every tap.
            boolean pointerConfirmEcho = false;
            boolean payloadNoRefill = payload.optBoolean("noRefillAtEnd", false);
            boolean payloadIsPlaylist = payload.optBoolean("isPlaylist", false)
                    || "playlist".equals(payload.optString("queueContext", ""))
                    || "playlist".equals(payload.optString("source", ""));
            // Stage 1 owner protocol: session + monotonic revision.
            // A same-session stale revision is rejected whole — an
            // old debounced sync must never overwrite a newer queue.
            // Same revision + same signature is idempotent (already
            // applied): no queue replace, no generation bump, but
            // the timeline reconcile below still runs. Legacy
            // payloads (older web) accept exactly as before.
            String incomingSession = payload.optString("queueSessionId", "");
            long incomingRevision = payload.optLong("queueRevision", 0);
            long baseNativeRevision = payload.optLong("baseNativeRevision", 0);
            // Native neighbour id merge (2026-12-24 link native):
            // native matcher ne jis entry ka videoId bhar diya,
            // web ke purane snapshot ka khaali videoId use mita
            // nahi sakta. Same instanceId + incoming khaali +
            // native bhara = native id incoming me rakho, signature
            // se PEHLE, taaki same-revision re-sync idempotent
            // rahe (applyNativeNeighbourId stored signature bhi
            // naye queue se recompute karta hai). Web ne khud id
            // bheja ho to wahi jeet-ta hai — merge sirf khaali
            // jagah bharta hai, kabhi overwrite nahi.
            synchronized (sNativeQueueLock) {
                java.util.Map<String, String> nativeFilledIds =
                        new java.util.HashMap<>();
                for (JSONObject e : sNativeQueue) {
                    if (e == null) continue;
                    String inst = e.optString("instanceId", "");
                    String vid = e.optString("videoId", "");
                    if (!inst.isEmpty() && !vid.isEmpty()) {
                        nativeFilledIds.put(inst, vid);
                    }
                }
                // Little Dark Age 2026-12-26: Search tap matched
                // + playing (singleton timeline), par queue store
                // me wo entry abhi placeholder thi — agla sync
                // placeholder laya, merge ko id mila hi nahi,
                // reconcile ne bajta gaana stale entry se badal
                // diya (403 -> skip). Bajta item khud sabse pakka
                // saboot hai: uska instance->videoId bhi merge me.
                try {
                    FlutePlaybackService svcCur = sInstance;
                    MediaItem curItem = svcCur != null
                            && svcCur.player != null
                            ? svcCur.player.getCurrentMediaItem() : null;
                    if (curItem != null && curItem.mediaId != null
                            && !FluteQueueTimeline.isPlaceholderMediaId(
                                    curItem.mediaId)) {
                        String curInst = instanceIdOf(curItem.mediaId);
                        String curVid = videoIdOf(curItem.mediaId);
                        if (!curInst.isEmpty() && !curVid.isEmpty()) {
                            nativeFilledIds.put(curInst, curVid);
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (!nativeFilledIds.isEmpty()) {
                    for (JSONObject e : next) {
                        if (e == null) continue;
                        if (!e.optString("videoId", "").isEmpty()) continue;
                        String filled = nativeFilledIds.get(
                                e.optString("instanceId", ""));
                        if (filled != null) {
                            try { e.put("videoId", filled); }
                            catch (Exception ignored) {}
                        }
                    }
                }
            }
            int clampedForSignature = next.isEmpty() ? 0
                    : Math.max(0, Math.min(index, next.size() - 1));
            String incomingSignature = FluteQueueOwner.signature(
                    queueSignatureRows(next), clampedForSignature,
                    payloadIsPlaylist, payloadNoRefill);
            FluteQueueOwner.SyncDecision ownerDecision;
            synchronized (sNativeQueueLock) {
                // Audit batch B: nativeTailMergeable = native
                // APPENDED entries since the last applied web
                // sync (radio refill tail) and this sync does
                // not already carry them, and the sync is not a
                // deliberate shrink below the last synced size
                // (new shorter queue / deletions accept as-is,
                // never resurrect). Computed under the lock.
                boolean nativeTailMergeable =
                        sQueueSizeAtLastWebSync >= 0
                        && sNativeQueue.size() > sQueueSizeAtLastWebSync
                        && next.size() >= sQueueSizeAtLastWebSync;
                if (nativeTailMergeable) {
                    java.util.Set<String> incomingIds =
                            new java.util.HashSet<>();
                    for (JSONObject e : next) {
                        incomingIds.add(e.optString("instanceId", ""));
                    }
                    nativeTailMergeable = false;
                    for (int i = sQueueSizeAtLastWebSync;
                            i < sNativeQueue.size(); i++) {
                        String inst = sNativeQueue.get(i)
                                .optString("instanceId", "");
                        if (!inst.isEmpty()
                                && !incomingIds.contains(inst)) {
                            nativeTailMergeable = true;
                            break;
                        }
                    }
                }
                ownerDecision = FluteQueueOwner.decideSync(
                        incomingSession, incomingRevision,
                        sQueueWebSessionId, sQueueWebRevision,
                        incomingSignature.equals(sQueueSignature),
                        baseNativeRevision, sNativeQueueRevision,
                        nativeTailMergeable);
            }
            if (ownerDecision == FluteQueueOwner.SyncDecision.REJECT_STALE) {
                DiagnosticsLog.log("STATE", "queue-owner stage1 stale sync rejected"
                        + " webRev=" + incomingRevision
                        + " lastWebRev=" + sQueueWebRevision
                        + " nativeRev=" + sNativeQueueRevision
                        + " baseNative=" + baseNativeRevision);
                return;
            }
            if (ownerDecision == FluteQueueOwner.SyncDecision.ACCEPT_IDEMPOTENT) {
                DiagnosticsLog.log("STATE", "queue-owner stage1 idempotent sync"
                        + " webRev=" + incomingRevision
                        + " nativeRev=" + sNativeQueueRevision);
                FlutePlaybackService svcIdem = sInstance;
                if (svcIdem != null) svcIdem.reconcileTimeline("queue sync");
                return;
            }
            synchronized (sNativeQueueLock) {
                // Captured before the stamp below overwrites the
                // stored flags (pointerConfirmEcho check).
                boolean flagsUnchanged =
                        payloadIsPlaylist == sQueueIsPlaylist
                        && payloadNoRefill == sQueueNoRefillAtEnd;
                // Audit batch B (merge tail): stale-base sync
                // missing the native appended tail — keep the
                // tail instead of dropping it. Re-checked under
                // this lock; if the store moved since decideSync
                // and there is no tail left to keep, the sync
                // applies exactly as before.
                boolean mergeTail = ownerDecision
                        == FluteQueueOwner.SyncDecision.ACCEPT_MERGE_TAIL;
                if (mergeTail && sQueueSizeAtLastWebSync >= 0
                        && sNativeQueue.size()
                                > sQueueSizeAtLastWebSync) {
                    // Append the native tail entries this sync
                    // never saw (instanceId not in incoming).
                    java.util.Set<String> incomingIds =
                            new java.util.HashSet<>();
                    for (JSONObject e : next) {
                        incomingIds.add(e.optString("instanceId", ""));
                    }
                    int nativePointer = sNativeQueueIndex;
                    String pointerInst = nativePointer >= 0
                            && nativePointer < sNativeQueue.size()
                            ? sNativeQueue.get(nativePointer)
                                    .optString("instanceId", "")
                            : "";
                    int appended = 0;
                    for (int i = sQueueSizeAtLastWebSync;
                            i < sNativeQueue.size(); i++) {
                        JSONObject tailEntry = sNativeQueue.get(i);
                        String inst =
                                tailEntry.optString("instanceId", "");
                        if (!inst.isEmpty()
                                && incomingIds.contains(inst)) {
                            continue;
                        }
                        next.add(copyQueueEntry(tailEntry));
                        appended++;
                    }
                    if (appended > 0) {
                        DiagnosticsLog.log("STATE",
                                "queue-owner merge-tail sync: kept "
                                + appended
                                + " native appended entries"
                                + " baseNative=" + baseNativeRevision
                                + " nativeRev=" + sNativeQueueRevision);
                        // Pointer already in the tail (refill
                        // song playing): keep it on that entry
                        // in the merged queue.
                        if (nativePointer
                                >= sQueueSizeAtLastWebSync
                                && !pointerInst.isEmpty()) {
                            for (int i = 0; i < next.size(); i++) {
                                if (pointerInst.equals(next.get(i)
                                        .optString("instanceId", ""))) {
                                    index = i;
                                    break;
                                }
                            }
                        }
                    } else {
                        mergeTail = false;
                    }
                } else {
                    mergeTail = false;
                }
                // Stamp the applied web sync before persist so the
                // revision triple survives process death with the
                // queue it describes.
                if (incomingRevision > 0 && !incomingSession.isEmpty()) {
                    sQueueWebSessionId = incomingSession;
                    sQueueWebRevision = incomingRevision;
                }
                // Audit batch B: a LEGACY payload (no revision
                // fields) must NOT reset the Stage-1 session
                // triple — resetting it made the next stale
                // same-session sync look like a brand-new session
                // and accept over a newer queue. Legacy queue is
                // applied, session/revision stay, signature below
                // still updates to the queue now stored, so a
                // replay of the last Stage-1 sync (same revision,
                // old signature) rejects as stale.
                // Signature of the queue actually stored (merged
                // tail included), so the next same-revision sync
                // is judged against reality.
                sQueueSignature = mergeTail
                        ? FluteQueueOwner.signature(
                                queueSignatureRows(next),
                                next.isEmpty() ? 0 : Math.max(0,
                                        Math.min(index,
                                                next.size() - 1)),
                                payloadIsPlaylist, payloadNoRefill)
                        : incomingSignature;
                sQueueSizeAtLastWebSync = next.size();
                sQueueIsPlaylist = payloadIsPlaylist;
                sQueueNoRefillAtEnd = payloadNoRefill;
                // v1.8.29: stale-sync guard (see sPendingAdvanceIndex).
                // Audit fix (item 1): entries must match on
                // instanceId too when both sides carry one — stacked
                // copies of one song are different entries.
                boolean sameQueue = next.size() == sNativeQueue.size();
                if (sameQueue) {
                    for (int i = 0; i < next.size(); i++) {
                        if (!next.get(i).optString("videoId", "")
                                .equals(sNativeQueue.get(i).optString("videoId", ""))) {
                            sameQueue = false;
                            break;
                        }
                        String a = next.get(i).optString("instanceId", "");
                        String b = sNativeQueue.get(i).optString("instanceId", "");
                        if (!a.isEmpty() && !b.isEmpty() && !a.equals(b)) {
                            sameQueue = false;
                            break;
                        }
                    }
                }
                int clamped = next.isEmpty() ? 0
                        : Math.max(0, Math.min(index, next.size() - 1));
                // Audit hardening: expire a pending advance whose
                // resolve never landed (>10s) so this sync is
                // accepted instead of blocked as stale forever.
                if (sPendingAdvanceIndex >= 0 && sPendingAdvanceAtMs > 0
                        && System.currentTimeMillis() - sPendingAdvanceAtMs > 10000) {
                    DiagnosticsLog.log("STATE", "pending advance expired — accepting sync");
                    clearPendingAdvance();
                }
                boolean advanceInFlight = sPendingAdvanceIndex >= 0
                        || (System.currentTimeMillis() - sLastAdvanceAtMs < 2000
                            && sLastAdvanceIndex >= 0);
                int intended = sPendingAdvanceIndex >= 0
                        ? sPendingAdvanceIndex : sLastAdvanceIndex;
                String intendedVideoId = sPendingAdvanceIndex >= 0
                        ? sPendingAdvanceVideoId : sLastAdvanceVideoId;
                String intendedInstanceId = sPendingAdvanceIndex >= 0
                        ? sPendingAdvanceInstanceId : sLastAdvanceInstanceId;
                // Audit fix (item 1): the intended entry is intact
                // only when videoId matches AND, when the advance
                // carried an instanceId, the entry at the intended
                // index is that exact copy. No instanceId on the
                // advance = videoId-only best effort (old payloads).
                boolean intendedEntryIntact = intended >= 0
                        && intended < next.size()
                        && intendedVideoId != null && !intendedVideoId.isEmpty()
                        && intendedVideoId.equals(
                                next.get(intended).optString("videoId", ""))
                        && (intendedInstanceId == null
                            || intendedInstanceId.isEmpty()
                            || intendedInstanceId.equals(
                                    next.get(intended).optString("instanceId", "")));
                // Grace-only case (advance already landed): if the
                // item actually playing IS the sync's clamped entry
                // and it is not the intended one, the user moved
                // again (e.g. in-app window-seek Prev within the
                // 2s grace) — this sync is genuine, not stale.
                // While an advance is still pending the playing
                // item is the PRE-advance song, so this check must
                // not apply then (that sync is the stale one).
                boolean playingMatchesSync = false;
                if (sPendingAdvanceIndex < 0 && clamped != intended
                        && clamped >= 0 && clamped < next.size()) {
                    FlutePlaybackService svcNow = sInstance;
                    MediaItem playing = svcNow != null && svcNow.player != null
                            ? svcNow.player.getCurrentMediaItem() : null;
                    if (playing != null && playing.mediaId != null) {
                        JSONObject syncEntry = next.get(clamped);
                        String syncVid = syncEntry.optString("videoId", "");
                        String syncInst = syncEntry.optString("instanceId", "");
                        playingMatchesSync = !syncVid.isEmpty()
                                && syncVid.equals(videoIdOf(playing.mediaId))
                                && (syncInst.isEmpty()
                                    || syncInst.equals(instanceIdOf(playing.mediaId)));
                    }
                }
                boolean staleSync = advanceInFlight
                        && clamped != intended
                        && !playingMatchesSync
                        && (sameQueue || intendedEntryIntact);
                // Native index final (2026-12-30 ping-pong
                // index0/1): staleSync ka 2s grace khatm hone
                // ke baad bhi web sync bajte Exo item ka
                // pointer wapas nahi le ja sakta. Queue
                // content accept hota hai, sirf index override
                // rukta hai. Player asal me native entry par
                // ho aur wahi entry incoming queue me native
                // index par intact ho, tabhi — queue edit se
                // current hata/reorder hua to sync jeet-ta hai,
                // iframe (web engine) me sync hi saboot hai,
                // pending advance me intended pointer jeet-ta
                // hai (staleSync upar). Rule: FluteQueueOwner.
                boolean nativeEntryIntact = false;
                boolean playerHoldsNative = false;
                if (!sWebEngineActive && sPendingAdvanceIndex < 0
                        && !mergeTail && clamped != sNativeQueueIndex
                        && sNativeQueueIndex >= 0
                        && sNativeQueueIndex < next.size()
                        && sNativeQueueIndex < sNativeQueue.size()) {
                    JSONObject incomingNative =
                            next.get(sNativeQueueIndex);
                    JSONObject storedNative =
                            sNativeQueue.get(sNativeQueueIndex);
                    String nVid = storedNative.optString("videoId", "");
                    String nInst = storedNative.optString("instanceId", "");
                    nativeEntryIntact = !nVid.isEmpty()
                            && nVid.equals(incomingNative
                                    .optString("videoId", ""))
                            && (nInst.isEmpty() || nInst.equals(
                                    incomingNative.optString(
                                            "instanceId", "")));
                    if (nativeEntryIntact) {
                        try {
                            FlutePlaybackService svcHold = sInstance;
                            MediaItem held = svcHold != null
                                    && svcHold.player != null
                                    ? svcHold.player
                                            .getCurrentMediaItem()
                                    : null;
                            int heldState = svcHold != null
                                    && svcHold.player != null
                                    ? svcHold.player.getPlaybackState()
                                    : Player.STATE_IDLE;
                            playerHoldsNative = held != null
                                    && held.mediaId != null
                                    && heldState != Player.STATE_IDLE
                                    && heldState != Player.STATE_ENDED
                                    && nVid.equals(
                                            videoIdOf(held.mediaId))
                                    && (nInst.isEmpty() || nInst.equals(
                                            instanceIdOf(held.mediaId)));
                        } catch (Throwable ignored) {
                            playerHoldsNative = false;
                        }
                    }
                }
                boolean nativeIndexFinal =
                        FluteQueueOwner.nativeIndexFinal(
                                sNativeQueueIndex, clamped,
                                sWebEngineActive,
                                sPendingAdvanceIndex >= 0, mergeTail,
                                playingMatchesSync, nativeEntryIntact,
                                playerHoldsNative);
                // A sync that CONFIRMS the intended index/entry is
                // not stale and must not discard the in-flight
                // advance (generation bump) before it lands.
                boolean confirmsAdvance = advanceInFlight
                        && clamped == intended && intendedEntryIntact;
                // Pointer-confirm echo: entries byte-identical to
                // the stored queue (every signature field), flags
                // unchanged, no merge tail, and the sync pointer
                // is exactly where the native advance already put
                // it. Nothing in this sync can change the timeline
                // or neighbours — it is the web echoing the tap
                // back (debounced 150ms, so it lands mid-buffer).
                // Stamps/persist below still run (revision triple
                // stays truthful); only the post-lock reconcile +
                // prefetch re-arm are skipped.
                if (confirmsAdvance && !mergeTail && flagsUnchanged
                        && clamped == sNativeQueueIndex
                        && next.size() == sNativeQueue.size()
                        && !next.isEmpty()) {
                    boolean identicalEntries = true;
                    for (int i = 0; i < next.size(); i++) {
                        JSONObject a = next.get(i);
                        JSONObject b = sNativeQueue.get(i);
                        if (a == null || b == null
                                || !a.optString("videoId", "")
                                        .equals(b.optString("videoId", ""))
                                || !a.optString("instanceId", "")
                                        .equals(b.optString("instanceId", ""))
                                || !a.optString("title", "")
                                        .equals(b.optString("title", ""))
                                || !a.optString("artist", "")
                                        .equals(b.optString("artist", ""))
                                || !a.optString("artworkUrl", "")
                                        .equals(b.optString("artworkUrl", ""))
                                || a.optLong("durationMs", 0)
                                        != b.optLong("durationMs", 0)) {
                            identicalEntries = false;
                            break;
                        }
                    }
                    pointerConfirmEcho = identicalEntries;
                }
                sNativeQueue.clear();
                sNativeQueue.addAll(next);
                if (staleSync) {
                    // Keep the intended pointer; do NOT bump the
                    // generation (that discarded the pending advance).
                    sNativeQueueIndex = Math.max(0,
                            Math.min(intended, next.size() - 1));
                    DiagnosticsLog.log("STATE", "stale queue sync ignored — "
                            + "keeping advance index " + sNativeQueueIndex
                            + " (sync carried " + clamped + ")");
                } else if (nativeIndexFinal) {
                    // Pointer waisa hi; generation bump nahi
                    // (advance discard nahi hua), card native
                    // gaane ka hi hai. Signature incoming wali
                    // rehti hai taaki wahi sync replay par
                    // idempotent rahe, pointer fir bhi native.
                    DiagnosticsLog.log("STATE",
                            "native index final — web sync index "
                            + clamped + " override roka, native index "
                            + sNativeQueueIndex + " hi final");
                } else if (confirmsAdvance) {
                    sNativeQueueIndex = clamped;
                } else {
                    sNativeQueueIndex = clamped;
                    sNativeAdvanceGen.incrementAndGet();
                    // Audit fix (item 3): an ACCEPTED sync is
                    // authoritative — clear pending + grace, or the
                    // dead advance kept judging every later sync
                    // stale and the pointer stayed stuck.
                    clearPendingAdvance();
                    clearLastAdvanceGrace();
                    // Recheck 2026-12-20 (O1): same for the
                    // optimistic card — the discarded advance's
                    // title must not pin. Cleared after the lock.
                    acceptedSyncDiscardedAdvance = true;
                }
                // Audit fix (item 18): the synced pointer entry is
                // the current track for heart purposes — including
                // WebView/keep-alive playback, where no native
                // transition ever updates sCurrentVideoId and the
                // heart flipped the previous native track. While
                // an advance is still extracting, the OLD track is
                // still playing, so leave it until the land.
                if (sPendingAdvanceIndex < 0 && !next.isEmpty()) {
                    JSONObject cur = next.get(Math.max(0,
                            Math.min(sNativeQueueIndex, next.size() - 1)));
                    if (cur != null) {
                        String vid = cur.optString("videoId", "");
                        if (!vid.isEmpty()) sCurrentVideoId = vid;
                    }
                }
                sNativeQueueSynced = true;
                persistNativeQueueLocked(ctx);
            }
            if (isNotificationHeartRed() != heartBeforeSync) {
                refreshHeartNotifications(ctx);
            }
            DiagnosticsLog.log("STATE", "native queue synced: " + next.size()
                    + " entries, index " + sNativeQueueIndex
                    + " webRev=" + incomingRevision
                    + " nativeRev=" + sNativeQueueRevision
                    + " baseNative=" + baseNativeRevision
                    + " ownerStage=" + FluteQueueOwner.STAGE);
            // Window refill (2026-12-16): a sync used to update the
            // stored queue only, so after a sleep-timer stop +
            // resume the 13-entry sync left the player at count=1.
            // Rebuild the neighbours around the loaded item (no-op
            // when nothing is loaded).
            FlutePlaybackService svc = sInstance;
            if (svc != null && acceptedSyncDiscardedAdvance) {
                svc.mainHandler.post(() -> {
                    try { svc.clearOptimisticCardAndRepost(); }
                    catch (Throwable ignored) {}
                });
            }
            if (pointerConfirmEcho) {
                DiagnosticsLog.log("STATE",
                        "queue sync pointer-confirm echo — reconcile/prefetch skipped (advance landing already did both)");
            } else if (svc != null) svc.reconcileTimeline("queue sync");
            // Gemini tweak 2026-12-22 (log 10:46:57): neighbour
            // prefetch only armed on track landing, so when a
            // lazy match gave index+1 its videoId AFTER landing
            // (krankenwagen), the sync updated the queue but
            // nothing re-armed prefetch — prefetch warmed +2 and
            // the Next tap paid live resolve+buffer (2.7s).
            // Re-arm on every accepted sync while playing: the
            // coalescer + fresh-cache skip make repeat syncs
            // (refill append, fatigue prune) cheap, and only an
            // uncached neighbour actually extracts. Paused/boot
            // syncs stay quiet (resume already re-arms).
            if (!pointerConfirmEcho && svc != null && svc.player != null
                    && svc.player.getPlayWhenReady()
                    && svc.player.getPlaybackState() != Player.STATE_IDLE
                    && svc.player.getPlaybackState() != Player.STATE_ENDED) {
                svc.scheduleQueueNeighbourPrefetch(
                        sNativeQueueIndex, +1);
            }
            // Trim sync: bajte gaane ka segment badla ho sakta hai
            // (mid-song trim save/reset) — watcher taaze segment
            // se judge kare. Trimmed na ho to pehle tick par ruk
            // jayega; paused par end-check nahi chalta.
            if (svc != null) svc.armTrimEndWatcher();
        } catch (Throwable t) {
            DiagnosticsLog.log("STATE", "syncNativeQueue failed: " + t);
        }
    }

    /** v1.8.14: restore the persisted queue on service start so the
     *  queue survives a kill-from-recents (the persisted JSON + index
     *  + repeat mode are read back; nothing auto-plays — the web
     *  re-syncs / resumes from getCurrentStateJson on reopen). Called
     *  from onCreate BEFORE buildPlayer so the restored repeat mode
     *  is applied when the player is built. */
    private void restoreNativeQueue() {
        try {
            SharedPreferences prefs = getSharedPreferences(
                    NATIVE_QUEUE_PREFS, MODE_PRIVATE);
            String json = prefs.getString(NATIVE_QUEUE_KEY_JSON, null);
            int index = prefs.getInt(NATIVE_QUEUE_KEY_INDEX, 0);
            String repeat = prefs.getString(NATIVE_QUEUE_KEY_REPEAT, "off");
            float speed = prefs.getFloat(NATIVE_QUEUE_KEY_SPEED, 1f);
            boolean isPlaylist = prefs.getBoolean(NATIVE_QUEUE_KEY_IS_PLAYLIST, false);
            boolean noRefill = prefs.getBoolean(NATIVE_QUEUE_KEY_NO_REFILL, false);
            // Stage 1 owner protocol triple, persisted with the queue.
            long queueRevision = prefs.getLong(NATIVE_QUEUE_KEY_REVISION, 0);
            String webSession = prefs.getString(NATIVE_QUEUE_KEY_WEB_SESSION, "");
            long webRevision = prefs.getLong(NATIVE_QUEUE_KEY_WEB_REVISION, 0);
            String signature = prefs.getString(NATIVE_QUEUE_KEY_SIGNATURE, "");
            List<JSONObject> restored = new ArrayList<>();
            if (json != null && !json.isEmpty()) {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject e = arr.optJSONObject(i);
                    if (e == null) continue;
                    // v1.8.14 fix: empty-videoId placeholders are KEPT
                    // (see syncNativeQueue doc) so a restore keeps the
                    // exact length + index the web synced.
                    restored.add(copyQueueEntry(e));
                }
            }
            synchronized (sNativeQueueLock) {
                // Audit hardening: a restored queue starts clean —
                // no pending advance / grace from a previous life.
                clearPendingAdvance();
                clearLastAdvanceGrace();
                sNativeQueue.clear();
                sNativeQueue.addAll(restored);
                sNativeQueueIndex = restored.isEmpty() ? 0
                        : Math.max(0, Math.min(index, restored.size() - 1));
                sNativeQueueSynced = !restored.isEmpty();
                if (!sRepeatModeSetThisProcess) {
                    sRepeatModeName = repeat == null ? "off" : repeat;
                    sRepeatAll = "all".equals(sRepeatModeName);
                    sRepeatTwo = "two".equals(sRepeatModeName);
                    sRepeatMode = ("one".equals(sRepeatModeName) || sRepeatTwo)
                            ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF;
                }
                sQueueIsPlaylist = isPlaylist;
                sQueueNoRefillAtEnd = noRefill;
                sNativeQueueRevision = Math.max(0, queueRevision);
                sQueueWebSessionId = webSession == null ? "" : webSession;
                sQueueWebRevision = Math.max(0, webRevision);
                sQueueSignature = signature == null ? "" : signature;
                sQueueSizeAtLastWebSync = restored.size();
                if (!sPlaybackSpeedSetThisProcess) {
                    sPlaybackSpeed = Float.isNaN(speed) ? 1f
                            : Math.max(0.5f, Math.min(3f, speed));
                }
            }
            if (!restored.isEmpty()) {
                DiagnosticsLog.log("STATE", "native queue restored: "
                        + restored.size() + " entries, index " + sNativeQueueIndex
                        + ", repeat " + sRepeatModeName
                        + ", nativeRev=" + sNativeQueueRevision
                        + ", webRev=" + sQueueWebRevision);
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("STATE", "native queue restore failed: " + t);
        }
    }

    /**
     * v1.8.14: resolve one queue entry's stream URL exactly the way
     * FluteBridge.resolveAudio does — FluteStreamResolver.Cache first (8-min
     * TTL, 3 for opus, keyed on the bare videoId), else NewPipe
     * extraction on its background pool (its callback fires on
     * the main thread). The
     * callback ALWAYS runs on the main thread, so the caller can
     * touch the player in it. A fresh extraction is cached for the
     * next advance / pre-warm.
     */
    /** Audit fix (item 12): stored URL of a fully-downloaded track,
     *  or null. The URL may be expired — CacheDataSource serves a
     *  fully-cached key from disk by customCacheKey (videoId)
     *  without opening upstream, so Next/auto-advance works
     *  offline with no extraction at all. Registry + span check,
     *  same definition as FluteBridge.playCachedTrack. */
    private String downloadedUrl(String videoId) {
        try {
            Context ctx = getApplicationContext();
            FluteAudioCache.DownloadEntry e =
                    FluteAudioCache.getDownload(ctx, videoId);
            if (e != null && e.url != null && !e.url.isEmpty()
                    && FluteAudioCache.isFullyCached(ctx, videoId, e.bytes)) {
                return e.url;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Offline urgent fast-serve (20-audit native): provably
     *  offline + an aged cached URL and/or a precached/downloaded
     *  head on disk => serve that first, skip extraction entirely
     *  (extraction can only fail offline and burn seconds before
     *  the park). Null when nothing serveable exists — caller
     *  then fails fast into the existing offline park. Downloaded
     *  (complete) tracks are handled before this everywhere. */
    private FluteStreamResolver.AudioResult offlineServeResult(
            String videoId) {
        try {
            FluteStreamResolver.Cache.Entry aged =
                    FluteStreamResolver.Cache.peek(videoId);
            long head = FluteAudioCache.cachedHeadBytes(
                    getApplicationContext(), videoId, 512L * 1024L);
            if (aged != null && (head > 0
                    || !aged.isExpired(System.currentTimeMillis()))) {
                FluteStreamResolver.AudioResult hit =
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
                hit.source = (aged.source == null || aged.source.isEmpty()
                        ? "cache" : aged.source) + "/offline-fast";
                DiagnosticsLog.log("ENGINE",
                        "offline fast-serve aged link \"" + videoId
                        + "\" head=" + head + "B — extraction skipped");
                return hit;
            }
            if (head > 0) {
                FluteAudioCache.DownloadEntry dl =
                        FluteAudioCache.getDownload(
                                getApplicationContext(), videoId);
                if (dl != null && dl.url != null && !dl.url.isEmpty()) {
                    FluteStreamResolver.AudioResult hit =
                            new FluteStreamResolver.AudioResult();
                    hit.url = dl.url;
                    hit.formatClass =
                            FluteStreamResolver.formatClassOfUrl(dl.url);
                    hit.source = "precached-head/offline-fast";
                    DiagnosticsLog.log("ENGINE",
                            "offline fast-serve precached head \""
                            + videoId + "\" head=" + head
                            + "B — extraction skipped");
                    return hit;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void resolveQueueStream(final String videoId,
                                    final FluteStreamResolver.AudioCallback cb) {
        resolveQueueStream(videoId, false, true, cb);
    }

    private void resolveQueueStream(final String videoId, boolean forceFresh, boolean urgent,
                                    final FluteStreamResolver.AudioCallback cb) {
        // Item 12: downloaded tracks advance from disk first —
        // before the stream-URL cache (which can hold a stale,
        // soon-403 URL) and before any network extraction.
        String offline = downloadedUrl(videoId);
        if (offline != null) {
            DiagnosticsLog.log("ENGINE", "advance from download cache for \""
                    + videoId + "\" — no extraction");
            final FluteStreamResolver.AudioResult hit = new FluteStreamResolver.AudioResult();
            hit.url = offline;
            mainHandler.post(() -> cb.onResult(hit));
            return;
        }
        // Offline urgent: aged/precached head serves first; with
        // nothing serveable, fail fast into the existing offline
        // park instead of a doomed extraction + fresh retry.
        if (urgent && !forceFresh && isOfflineNow()) {
            FluteStreamResolver.AudioResult offlineHit =
                    offlineServeResult(videoId);
            if (offlineHit != null) {
                mainHandler.post(() -> cb.onResult(offlineHit));
                return;
            }
            final FluteStreamResolver.AudioResult failed =
                    new FluteStreamResolver.AudioResult();
            failed.error = "offline-no-cache: provably offline and "
                    + "no downloaded/aged/precached head for " + videoId;
            DiagnosticsLog.log("ENGINE", failed.error
                    + " — park, extraction skipped");
            mainHandler.post(() -> cb.onResult(failed));
            return;
        }
        // Urgent advance never gambles on an aged cached link;
        // the aged entry stays as last-resort fallback below.
        FluteStreamResolver.Cache.Entry agedFallback = null;
        if (forceFresh) {
            // Item 8 retry: never reuse the cached URL that just
            // failed / went stale — extract fresh.
            FluteStreamResolver.Cache.invalidate(videoId);
            FluteStreamResolver.markStreamFailed(videoId);
        } else {
            FluteStreamResolver.Cache.Entry cached = urgent
                    ? FluteStreamResolver.Cache.getForUrgent(videoId)
                    : FluteStreamResolver.Cache.get(videoId);
            if (cached != null) {
                DiagnosticsLog.log("ENGINE", "stream URL cache hit for \"" + videoId + "\"");
                final FluteStreamResolver.AudioResult hit = new FluteStreamResolver.AudioResult();
                hit.url = cached.url;
                hit.bitrate = cached.bitrate;
                hit.mimeType = cached.mimeType;
                hit.formatName = cached.formatName;
                hit.formatClass = cached.formatClass;
                hit.itag = cached.itag;
                hit.durationSec = cached.durationSec;
                hit.mintedAtMs = cached.fetchedAtMs;
                hit.userAgent = cached.userAgent;
                hit.source = cached.source;
                mainHandler.post(() -> cb.onResult(hit));
                return;
            }
            if (urgent) {
                agedFallback = FluteStreamResolver.Cache.peek(videoId);
            }
        }
        final FluteStreamResolver.Cache.Entry fallback = agedFallback;
        FluteStreamResolver.extractAudio(videoId, result -> {
            if (result.url != null && !result.url.isEmpty()) {
                // putResult, not put (extraction audit 2026-12-19):
                // a joined/late extraction keeps its real mint
                // age instead of resetting the URL age clock.
                FluteStreamResolver.Cache.putResult(videoId, result);
                cb.onResult(result);
                return;
            }
            // Fresh extraction failed: aged cached link as last
            // resort beats skipping the song (a 403 on it still
            // lands in the 2004 in-place retry). Never first.
            // Cancellation is NOT a failure (recheck hissa-C
            // 2026-12-24): bridge extractAndCache already refused
            // the aged link on superseded/promoted/destroyed, but
            // this service path served it — a Next burst then
            // opened the skipped song's aged (403-prone) link on
            // the timeline loader, fighting the landed song, and
            // the superseded IOException the loader relies on to
            // abandon the stale period never fired. Same guard.
            String resolveErr = result.error != null ? result.error : "";
            if (fallback != null
                    && !resolveErr.contains("superseded")
                    && !resolveErr.contains("promoted to urgent")
                    && !resolveErr.contains("service destroyed")
                    && !fallback.isExpired(System.currentTimeMillis())
                    && !FluteStreamResolver.isFormatDead(videoId,
                            fallback.formatClass)) {
                DiagnosticsLog.log("ENGINE", "fresh extraction failed for \""
                        + videoId + "\" — aged cached link as last resort");
                final FluteStreamResolver.AudioResult hit =
                        new FluteStreamResolver.AudioResult();
                hit.url = fallback.url;
                hit.bitrate = fallback.bitrate;
                hit.mimeType = fallback.mimeType;
                hit.formatName = fallback.formatName;
                hit.formatClass = fallback.formatClass;
                hit.itag = fallback.itag;
                hit.durationSec = fallback.durationSec;
                hit.mintedAtMs = fallback.fetchedAtMs;
                hit.userAgent = fallback.userAgent;
                hit.source = fallback.source;
                cb.onResult(hit);
                return;
            }
            cb.onResult(result);
        }, urgent);
    }

    /** Abyss Watchers 2026-12-18: an extraction result whose
     *  format is dead FOR THIS VIDEO (joined a pre-mark
     *  extraction, or both-dead ranking) used to be discarded /
     *  re-extracted even though the same extraction carried the
     *  other format. Swap to that alternate in place when it is
     *  per-video alive (global-only death does not block a fresh
     *  mint); cache it for the timeline resolver.
     *  Returns true when the result now carries the alternate. */
    private boolean swapResultToLiveAlternate(
            String videoId, FluteStreamResolver.AudioResult result, String why) {
        try {
            if (result == null || result.alternateUrl == null
                    || result.alternateUrl.isEmpty()
                    || result.alternateFormatClass == null
                    || result.alternateFormatClass.isEmpty()
                    || result.alternateFormatClass.equals(result.formatClass)
                    || FluteStreamResolver.isFormatDeadForVideo(
                            videoId, result.alternateFormatClass)) {
                return false;
            }
            DiagnosticsLog.log("ENGINE", why + " instant alternate for \""
                    + videoId + "\": " + result.formatClass + " -> "
                    + result.alternateFormatClass + " itag="
                    + result.alternateItag
                    + " (same extraction, no re-extract)");
            result.url = result.alternateUrl;
            result.bitrate = result.alternateBitrate;
            result.mimeType = result.alternateMimeType;
            result.formatName = result.alternateFormatName;
            result.formatClass = result.alternateFormatClass;
            result.itag = result.alternateItag;
            FluteStreamResolver.noteChosenFormat(videoId, result.formatClass);
            // Alternate shares the extraction's mintedAtMs, so
            // putResult caches its real age, not swap time.
            FluteStreamResolver.Cache.putResult(videoId, result);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** v1.8.14 fix: first PLAYABLE index at-or-after `start`,
     *  stepping by `step` (+1 forward, -1 backward). Caller MUST
     *  hold sNativeQueueLock. Unresolved imported / Spotify tracks
     *  ride the queue as empty-videoId placeholders (the web sends
     *  them so the index never shifts); they are skipped HERE, never
     *  removed, so the stored length and index always match the
     *  web's. -1 when there is none — a bounded scan, so an
     *  all-placeholder queue stops cleanly instead of looping. */
    private static int findPlayableIndexLocked(int start, int step) {
        if (step == 0) step = 1;
        for (int i = start; i >= 0 && i < sNativeQueue.size(); i += step) {
            JSONObject e = sNativeQueue.get(i);
            if (e != null && !e.optString("videoId", "").isEmpty()) return i;
        }
        return -1;
    }

    /**
     * v1.8.14: play queue entry `targetIndex` natively — resolve its
     * stream URL (background thread, see resolveQueueStream), then
     * replace the player playlist with that one item and play it.
     * `step` is the skip direction (+1 forward, -1 backward): when
     * the target entry is an unplayable empty-videoId placeholder,
     * the first PLAYABLE entry in that direction plays instead
     * (findPlayableIndexLocked) — the placeholder stays in the
     * stored queue and the stored pointer lands on the entry
     * actually played, which sync-back then reports to the web.
     * With no playable entry in that direction nothing plays and
     * nothing is forwarded. The pointer is stored + persisted
     * BEFORE playback starts, so a kill mid-extraction still leaves
     * the right index behind. (2026-12-16: the window IS rebuilt
     * from the synced queue when the advance lands — see
     * reconcileTimeline; the old "web re-sends the hints"
     * assumption broke after sleep-timer stop + resume, where no
     * TrackChanged/queue mutation ever re-sent them and the
     * player stayed at count=1.) A stale resolve
     * (generation moved on) or a failed extraction plays nothing
     * and forwards nothing — the web is never asked to rescue a
     * native advance. Must be called on the main thread (the resolve
     * callback is main-thread, so all player calls inside it are
     * safe).
     */
    /** Audit fix (item 8): bounded failure skips per advance — a
     *  run of dead entries can never loop forever. */
    private static final int MAX_ADVANCE_SKIPS = 5;

    private void playQueueEntryAt(final int targetIndex, final int step) {
        playQueueEntryAt(targetIndex, step, MAX_ADVANCE_SKIPS, 0);
    }

    /** Restart-resume variant: start at the persisted position. */
    private void playQueueEntryAt(final int targetIndex, final int step,
                                  long startPositionMs) {
        playQueueEntryAt(targetIndex, step, MAX_ADVANCE_SKIPS, startPositionMs);
    }

    // ---- Optimistic card metadata (2026-12-20 speed audit) ----
    // When Next/Prev cannot timeline-seek, the target resolves in
    // the background while the card kept showing the OLD song —
    // perceived slowness even when audio landed fast. The queue
    // entry's title/artist/artwork are known at the tap, so the
    // notification provider shows them at 0ms until the real item
    // loads. Lifecycle: ON in playQueueEntryAt (entry known,
    // resolve starting); OFF on landing (onAdvanceResolved
    // success), on give-up, on cancelPendingLoad, on any real
    // media-item transition, on timeline seek (real metadata is
    // already instant there) and onDestroy; expiry 15s in the
    // getter so a stuck resolve can never pin a wrong title.
    // Readers: FluteNotificationProvider only (card title/artist/
    // artwork). Playback, queue pointer, heart and session
    // metadata are untouched — this is display-only.
    private MediaMetadata optimisticCardMetadata = null;
    private long optimisticCardAtMs = 0;
    private String optimisticVideoId = "";
    // Recheck 2026-12-20 (O2): expiry must RE-POST the card, not
    // just lazily clear in the getter — with old audio paused no
    // player event fires, so the wrong title stayed posted.
    private final Runnable optimisticExpiryRunnable = () -> {
        try { clearOptimisticCardAndRepost(); }
        catch (Throwable ignored) {}
    };

    private void setOptimisticCard(JSONObject entry) {
        try {
            String title = entry != null ? entry.optString("title", "") : "";
            if (title.isEmpty()) { clearOptimisticCardAndRepost(); return; }
            MediaMetadata.Builder meta = new MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(entry.optString("artist", ""));
            String artwork = entry.optString("artworkUrl", "");
            if (artwork.isEmpty()) {
                artwork = ytThumbnailUrl(entry.optString("videoId", ""));
            }
            if (artwork != null && !artwork.isEmpty()) {
                meta.setArtworkUri(Uri.parse(artwork));
            }
            optimisticCardMetadata = meta.build();
            optimisticCardAtMs = System.currentTimeMillis();
            optimisticVideoId = entry.optString("videoId", "");
            mainHandler.removeCallbacks(optimisticExpiryRunnable);
            mainHandler.postDelayed(optimisticExpiryRunnable, 15_000);
        } catch (Throwable ignored) {
            clearOptimisticCard();
        }
    }

    private void clearOptimisticCard() {
        optimisticCardMetadata = null;
        optimisticCardAtMs = 0;
        optimisticVideoId = "";
        try { mainHandler.removeCallbacks(optimisticExpiryRunnable); }
        catch (Throwable ignored) {}
    }

    /** Clear + re-post the card with the real item's metadata.
     *  For clear paths NOT followed by a transition (give-up,
     *  stale discard, expiry, explicit tap, accepted sync) —
     *  otherwise the optimistic title stays on the posted card. */
    private void clearOptimisticCardAndRepost() {
        boolean had = optimisticCardMetadata != null;
        clearOptimisticCard();
        if (had) updateCustomLayout(showPauseIcon());
    }

    boolean optimisticCardLive() {
        return optimisticCardMetadata() != null;
    }

    /** Title the card should show right now (optimistic target
     *  while resolving, else the real item's). Bitmap callbacks
     *  compare against this so late artwork for a discarded
     *  optimistic card cannot re-post the wrong builder (O2). */
    String currentCardTitle() {
        try {
            MediaMetadata current = currentCardMetadata();
            return current != null && current.title != null
                    ? current.title.toString() : "";
        } catch (Throwable ignored) {}
        return "";
    }

    /** Stable identity for async notification artwork callbacks. Unlike an
     *  artwork URL, videoId survives thumbnail resizing and CDN redirects. */
    String currentCardVideoId() {
        try {
            if (sPendingAdvanceIndex >= 0 && !sPendingAdvanceVideoId.isEmpty()
                    && sPendingAdvanceAtMs > 0
                    && System.currentTimeMillis() - sPendingAdvanceAtMs <= 15_000L) {
                return sPendingAdvanceVideoId;
            }
            if (player != null) {
                MediaItem item = player.getCurrentMediaItem();
                if (item != null && item.mediaId != null && !item.mediaId.isEmpty()) {
                    String id = videoIdOf(item.mediaId);
                    if (!id.isEmpty()) return id;
                }
            }
            return sCurrentVideoId == null ? "" : sCurrentVideoId;
        } catch (Throwable ignored) {
            return sCurrentVideoId == null ? "" : sCurrentVideoId;
        }
    }

    private MediaMetadata currentCardMetadata() {
        MediaMetadata opt = optimisticCardMetadata();
        if (opt != null) return opt;
        if (sWebEngineActive && webEngineMetadata != null) {
            return webEngineMetadata;
        }
        return player != null ? player.getMediaMetadata() : null;
    }

    /** Card metadata to display right now, or null for the real
     *  player's. Expired optimistic data self-clears. */
    @Nullable
    public MediaMetadata optimisticCardMetadata() {
        if (optimisticCardMetadata != null
                && System.currentTimeMillis() - optimisticCardAtMs > 15_000) {
            clearOptimisticCard();
        }
        return optimisticCardMetadata;
    }

    /** Manual Next/Prev whose target is
     *  not pre-buffered must stop the old song at the tap, not
     *  keep it playing through the resolve/fetch. Direct
     *  player.pause() only — cancelPendingLoad would bump the
     *  advance generation and discard the very resolve/refill
     *  the tap started. Card/session stay via the paused
     *  foreground hold (controls never-off); the landing
     *  playQueueEntryAt play()s the new item. Only a sounding /
     *  buffering item is paused: ENDED (natural-end refill) and
     *  IDLE (terminal-error refill) have no old audio to silence
     *  and their playWhenReady semantics stay untouched. */
    private void pauseOldAudioForManualAdvance(String why) {
        try {
            if (player == null || !player.getPlayWhenReady()) return;
            int state = player.getPlaybackState();
            if (state != Player.STATE_READY
                    && state != Player.STATE_BUFFERING) return;
            player.pause();
            schedulePausedForegroundHold(false);
            DiagnosticsLog.log("ENGINE", why
                    + ": old audio paused instantly while target resolves");
        } catch (Throwable ignored) {
        }
    }

    private void advanceToQueueIndex(int targetIndex, int step) {
        clearParkedForNetwork(step > 0 ? "manual next"
                : "manual prev");
        // Explicit Next/Prev supersedes a 2004 retry extraction
        // still running for the old item (its landing must not
        // hijack the advance, even back to the same mediaId).
        cancelErrorRetry(step > 0 ? "advance next" : "advance prev");
        noteExplicitPlaySuperseded(step > 0 ? "next" : "prev");
        // GPT check2: manually selected id-less entry skip nahi
        // hoga — exact wahi entry urgent match, wahi index.
        // (findPlayableIndexLocked use chhodkar agla baja deta
        // tha, tap galat gaane par jata tha.)
        try {
            boolean idLess;
            int skipTarget;
            synchronized (sNativeQueueLock) {
                JSONObject e = (targetIndex >= 0
                        && targetIndex < sNativeQueue.size())
                        ? sNativeQueue.get(targetIndex) : null;
                idLess = e != null
                        && e.optString("videoId", "").isEmpty()
                        && !e.optString("title", "").trim().isEmpty();
                skipTarget = findPlayableIndexLocked(
                        targetIndex + (step < 0 ? -1 : 1),
                        step < 0 ? -1 : 1);
            }
            if (idLess && holdPlaceholderAndMatch(
                    targetIndex, skipTarget)) return;
        } catch (Throwable ignored) {}
        // Timeline: timeline seek (resolver loads just-in-time).
        if (seekTimelineToQueueIndex(targetIndex, step, 0)) return;
        // Timeline seek failed (queue not synced): silence old song
        // while the target resolves (see helper above).
        pauseOldAudioForManualAdvance("advance "
                + (step > 0 ? "NEXT" : "PREV") + " miss");
        playQueueEntryAt(targetIndex, step);
    }

    private void playQueueEntryAt(final int targetIndex, final int step,
                                  final int skipsLeft,
                                  final long startPositionMs) {
        // User pause latch: auto advance/terminal/refill landing
        // khud nahi bajayegi. Explicit tap/play pehle latch
        // kholta hai (Next/Prev/toggle/ACTION_PLAY/RESUME).
        if (sUserPaused) {
            DiagnosticsLog.log("NOTIF",
                    "queue play roka — user pause latch ON index="
                    + targetIndex);
            return;
        }
        // A queue play (advance / terminal skip / toggle reload /
        // restore) supersedes any 2004 retry still extracting.
        cancelErrorRetry("queue play");
        // #4: a fresh queue play supersedes a parked resume
        // (auto-resume itself clears the flag before calling
        // here, so this is a no-op on that path).
        clearParkedForNetwork("queue play");
        // Any native queue play makes native the active engine
        // once it lands. While resolving over web audio, web
        // mode remains authoritative until onAdvanceResolved.
        sNativePlaying = !sWebEngineActive;
        if (player == null) {
            if (sInstance != this) return; // destroyed service
            // A failed onCreate build must not strand every later
            // advance (and the pointer must not move for a song
            // that cannot play — the next tap would skip it).
            try { buildPlayer(null); } catch (Throwable ignored) {}
            if (player == null) {
                DiagnosticsLog.log("NOTIF", "native advance skipped — no player");
                return;
            }
        }
        final JSONObject entry;
        final int playableIndex;
        final long gen;
        synchronized (sNativeQueueLock) {
            playableIndex = findPlayableIndexLocked(targetIndex, step);
            if (playableIndex < 0) {
                DiagnosticsLog.log("NOTIF", "native advance skipped — no playable entry from index "
                        + targetIndex + " (queue size " + sNativeQueue.size() + ")");
                return;
            }
            entry = sNativeQueue.get(playableIndex);
            gen = sNativeAdvanceGen.incrementAndGet();
            // v1.8.26: move the pointer NOW, not in the resolve
            // callback — rapid Next/Prev taps each computed their
            // target from the same stale index, so only one step
            // ever happened and the rest looked dead.
            sNativeQueueIndex = playableIndex;
            sPendingAdvanceIndex = playableIndex;
            sPendingAdvanceVideoId = entry.optString("videoId", "");
            sPendingAdvanceInstanceId = entry.optString("instanceId", "");
            sPendingAdvanceAtMs = System.currentTimeMillis();
            persistNativeQueueLocked(getApplicationContext());
        }
        final String videoId = entry.optString("videoId", "");
        if (videoId.isEmpty()) return; // unreachable — findPlayableIndexLocked guarantees non-empty
        // Optimistic card: new title/artist/art at 0ms while the
        // stream resolves (provider reads optimisticCardMetadata).
        setOptimisticCard(entry);
        // Fallback: old item stays loaded
        // while resolving — reassert the card (now showing the
        // target), never stop/clear.
        try { updateCustomLayout(showPauseIcon()); }
        catch (Throwable ignored) {}
        // Prefetch is scheduled AFTER this track actually lands. Doing it
        // here would warm the song after the target, not the target that the
        // user's next tap needs.
        // Timeline: ENDED / radio / restart landings seek the
        // timeline directly; resolve path remains the fallback.
        if (seekTimelineToQueueIndex(playableIndex, step,
                startPositionMs)) {
            return;
        }
        resolveQueueStream(videoId, result -> onAdvanceResolved(
                entry, playableIndex, step, skipsLeft, false, gen, result,
                startPositionMs));
    }

    // Coalesce rapid queue transitions. The service, not the WebView,
    // owns neighbour extraction once the native timeline has landed.
    private Runnable pendingQueuePrefetch;
    private Runnable neighbourRefreshTimer;
    private Runnable neighbourDepth3Timer;
    private Runnable pendingSilentRefresh;
    private long queuePrefetchGeneration;

    // Prefetch failure backoff (2026-12-22 recheck): a neighbour
    // whose extraction keeps failing was re-extracted on EVERY
    // accepted queue sync (the sync re-arm above), burning radio/
    // battery on a song that is not even playing. Remember the
    // failure per videoId for 90s; prefetch skips it (silently)
    // until then, success clears it, and the map is pruned/capped
    // so it cannot grow for the whole process. Static so a service
    // recreate inside the same process does not reset the backoff.
    // Urgent tap/Next extraction never consults this map — only
    // background neighbour warming is backed off.
    private static final long PREFETCH_FAILURE_BACKOFF_MS = 90_000L;
    private static final int PREFETCH_FAILURE_MAX_ENTRIES = 64;
    private static final java.util.Map<String, Long>
            sPrefetchFailureUntilMs =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean isPrefetchBackedOff(String videoId) {
        Long untilMs = sPrefetchFailureUntilMs.get(videoId);
        if (untilMs == null) return false;
        if (System.currentTimeMillis() < untilMs) return true;
        sPrefetchFailureUntilMs.remove(videoId, untilMs);
        return false;
    }

    private static void notePrefetchFailure(String videoId) {
        long nowMs = System.currentTimeMillis();
        // Prune expired entries first, then evict the
        // earliest-expiring ones so the map stays capped.
        sPrefetchFailureUntilMs.entrySet()
                .removeIf(e -> e.getValue() <= nowMs);
        while (sPrefetchFailureUntilMs.size()
                        >= PREFETCH_FAILURE_MAX_ENTRIES
                && !sPrefetchFailureUntilMs.containsKey(videoId)) {
            String oldestKey = null;
            long oldestUntilMs = Long.MAX_VALUE;
            for (java.util.Map.Entry<String, Long> e
                    : sPrefetchFailureUntilMs.entrySet()) {
                if (e.getValue() < oldestUntilMs) {
                    oldestUntilMs = e.getValue();
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) break;
            sPrefetchFailureUntilMs.remove(oldestKey);
        }
        sPrefetchFailureUntilMs.put(videoId,
                nowMs + PREFETCH_FAILURE_BACKOFF_MS);
    }

    private void scheduleQueueNeighbourPrefetch(final int fromIndexArg, final int step) {
        try {
            // Desync first-song fix (pattern 2026-12-22): several
            // callers pass player.getCurrentMediaItemIndex(), which
            // is 0 on a fresh/restored player while the queue
            // pointer sits mid-queue — neighbours of song 0 got
            // warmed and the real next song stayed cold. Resolve
            // the effective index from the loaded item's mediaId
            // against the queue store; fall back to the pointer,
            // then to the caller's index.
            int fromIndex = fromIndexArg;
            try {
                MediaItem curItem = player != null
                        ? player.getCurrentMediaItem() : null;
                if (curItem != null && curItem.mediaId != null
                        && !curItem.mediaId.isEmpty()) {
                    synchronized (sNativeQueueLock) {
                        int match = indexOfQueueEntryLocked(
                                videoIdOf(curItem.mediaId),
                                instanceIdOf(curItem.mediaId));
                        if (match >= 0) fromIndex = match;
                        else if (sNativeQueueIndex >= 0
                                && sNativeQueueIndex < sNativeQueue.size()) {
                            fromIndex = sNativeQueueIndex;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            final int effectiveFromIndex = fromIndex;
            final long generation = ++queuePrefetchGeneration;
            // Skip/landing: precache writers for songs that are no
            // longer depth-2 neighbours in the new direction are
            // cancelled now, not left competing with the new song.
            try {
                java.util.Set<String> keep = new java.util.HashSet<>();
                java.util.Set<String> keepBytes = new java.util.HashSet<>();
                int direction = step < 0 ? -1 : 1;
                synchronized (sNativeQueueLock) {
                    int idx = fromIndex;
                    for (int depth = 0; depth < 3; depth++) {
                        idx = findPlayableIndexLocked(
                                idx + direction, direction);
                        if (idx < 0 || idx >= sNativeQueue.size()) break;
                        String vid = sNativeQueue.get(idx)
                                .optString("videoId", "");
                        if (!vid.isEmpty()) {
                            keep.add(vid);
                            if (depth < 2) keepBytes.add(vid);
                        }
                    }
                }
                cancelPrecacheExcept(keepBytes, "skip/landing reschedule");
                // Neighbour extractions survive urgent taps now
                // (resolver), so prune out-of-window ones here.
                FluteStreamResolver.cancelNeighbourExcept(keep);
            } catch (Throwable ignored) {
            }
            if (pendingQueuePrefetch != null) {
                mainHandler.removeCallbacks(pendingQueuePrefetch);
            }
            pendingQueuePrefetch = () -> {
                pendingQueuePrefetch = null;
                if (generation != queuePrefetchGeneration) return;
                // Warm only the immediate neighbour's stream URL. This does
                // NOT download audio bytes and does not try to prepare a long
                // run of skipped songs; any other selected song uses the same
                // fast native resolver on demand.
                // Depth window: +1/+2 turant (Next/double-Next
                // instant), +3 extraction 40s defer (2026-12-25
                // next-data audit: har landing par 3 extraction
                // = 3 NewPipe page, skip karne wale ke liye
                // barbaad). Gaana 40s chale to +3 garam ho
                // jata hai (neeche timer), rapid-skip par sirf
                // +1/+2 ka kharcha. 2026-12-24 regression
                // (3rd rapid Next cold) ka ilaaj defer hai,
                // depth kaatna nahi.
                prefetchQueueNeighbourAt(effectiveFromIndex, step, 2, generation);
            };
            mainHandler.postDelayed(pendingQueuePrefetch,
                    isBufferingCurrent() ? 250L : 60L);
            if (neighbourDepth3Timer != null) {
                mainHandler.removeCallbacks(neighbourDepth3Timer);
            }
            neighbourDepth3Timer = () -> {
                neighbourDepth3Timer = null;
                if (generation != queuePrefetchGeneration) return;
                if (player == null || !player.getPlayWhenReady()
                        || (player.getPlaybackState()
                                != Player.STATE_READY
                            && player.getPlaybackState()
                                != Player.STATE_BUFFERING)) return;
                // +1/+2 fresh-cache skip saste hain, asal kaam
                // +3 extraction ka hai.
                prefetchQueueNeighbourAt(effectiveFromIndex, step, 3, generation);
            };
            mainHandler.postDelayed(neighbourDepth3Timer, 40_000L);
            // Native id-less neighbour match (2026-12-24 link
            // native): placeholder entries (album/playlist/
            // Spotify, videoId "") pehle sirf web bharta tha —
            // web soya to Next unhe skip kar deta tha. Ab native
            // matcher window (-1..+5) bhar deta hai; match aane
            // par id queue me lag kar warming re-arm hoti hai
            // (applyNativeNeighbourId). Dedupe/backoff/negative
            // park matcher ke andar hai, isliye har schedule par
            // bulana sasta hai. Offline par matcher khud rukta
            // hai, attempt bhi nahi ginta.
            ensureNativeNeighbourIds(effectiveFromIndex);
            // Neighbour link refresh (2026-12-24 Next
            // regression): opus links go stale for urgent use
            // at 2m, but a song runs 3-4m and no queue sync
            // fires mid-song, so the warmed +1 link was ALWAYS
            // too old at the Next tap and paid a fresh 2-3s
            // extraction. Re-arm every 100s while playing;
            // prefetch refreshes only stale links (opus stale
            // threshold 90s), fresh ones skip cheap. Chain
            // dies on landing/sync (generation bump), pause
            // (playWhenReady false) and destroy (removed).
            if (neighbourRefreshTimer != null) {
                mainHandler.removeCallbacks(neighbourRefreshTimer);
            }
            neighbourRefreshTimer = () -> {
                neighbourRefreshTimer = null;
                if (generation != queuePrefetchGeneration) return;
                // Audit hissa-1 (2026-12-24): ENDED/IDLE par
                // playWhenReady true reh sakta hai (queue-end) —
                // sirf playWhenReady dekhne se refresh chain
                // hamesha ke liye 100s par ghoomti rehti thi
                // (battery/log, gaana khatm ke baad bhi). Sirf
                // asal bajta/buffer hota gaana chain rakhe;
                // replay/resume transition se dobara arm hota hai.
                if (player == null || !player.getPlayWhenReady()
                        || (player.getPlaybackState()
                                != Player.STATE_READY
                            && player.getPlaybackState()
                                != Player.STATE_BUFFERING)) return;
                DiagnosticsLog.log("ENGINE",
                        "neighbour link refresh re-arm (stale guard)");
                // Link cache saafai isi chain par (2026-12-24
                // link native): expired URL/alternate/dead-mark
                // prune, naya timer nahi, sirf bajte gaane par.
                FluteStreamResolver.pruneLinkCaches();
                scheduleQueueNeighbourPrefetch(effectiveFromIndex, step);
            };
            mainHandler.postDelayed(neighbourRefreshTimer, 100_000L);
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "queue prefetch schedule skipped: " + t);
        }
    }

    // RiMusic-architecture bytes pre-cache (2026-12-22, user:
    // "sab kuch ri music wala hi karo same to same"; apna code,
    // koi copy nahi). Pehle neighbour prefetch sirf URL garam
    // karta tha — Next par link milne ke baad bhi 0.8-2.7s
    // buffering lagti thi. Ab agle gaane ke pehle bytes bhi
    // shared SimpleCache me aa jate hain (key=videoId, wahi jo
    // playback padhta hai), to Next disk se shuru hota hai.
    // Auto-save rule UNCHANGED: ye spans registry/Downloads me
    // nahi jate, 5-play/10-min rule waisa hi hai; LRU evictor
    // inhe kabhi bhi hata sakta hai. +1 ko 128KB (~7s opus,
    // 2026-12-25 next-data audit: 512KB head skip par barbaad
    // hota tha, instant start ko sirf bufferForPlayback 300ms
    // chahiye, loader peeche se turant bharta hai),
    // +2 ko 64KB. Ek videoId par ek writer, offline/paused par
    // nahi, head pehle se cached ho to skip.
    private static final long PRECACHE_NEXT_BYTES = 128L * 1024L;
    private static final long PRECACHE_NEXT2_BYTES = 64L * 1024L;
    private static final java.util.concurrent.ExecutorService
            sPrecacheExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(2);

    // Writer lifecycle (20-audit native). One job per videoId,
    // stored with its CacheWriter + Future so skip/pause/offline/
    // destroy can actually cancel the writer, not just forget it.
    // ON: job putIfAbsent in precacheNeighbourBytes. Clear success:
    // writer.cache() returns, finally removes only its own job.
    // Clear failure: same finally on throw; submit() throwing
    // removes the job in the catch around submit; a queued job
    // cancelled before it runs is removed by the canceller.
    // Expiry: generation + still-neighbour + online + playing
    // rechecked at writer start; a stale job aborts itself.
    // Readers: cancelPrecache* hooks + the writer start recheck.
    private static final class PrecacheJob {
        final String videoId;
        volatile long generation;
        volatile CacheWriter writer;
        volatile java.util.concurrent.Future<?> future;
        volatile boolean cancelled;
        PrecacheJob(String videoId, long generation) {
            this.videoId = videoId;
            this.generation = generation;
        }
    }
    private static final java.util.Map<String, PrecacheJob>
            sPrecacheJobs = new java.util.concurrent.ConcurrentHashMap<>();
    // Defer-chain dedupe: at most one pending buffering-defer per
    // videoId. ON: add before postDelayed. Clear: defer runnable
    // removes itself before re-entering; cancel hooks clear all.
    // Expiry: bounded attempts (10 x 1.5s) + generation recheck.
    private static final java.util.Set<String> sPrecacheDeferPending =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void cancelPrecacheJob(PrecacheJob job, String why) {
        if (job == null) return;
        job.cancelled = true;
        CacheWriter w = job.writer;
        if (w != null) {
            try { w.cancel(); } catch (Throwable ignored) {}
        }
        java.util.concurrent.Future<?> f = job.future;
        if (f != null && f.cancel(false)) {
            // Queued job will never run its finally — remove here.
            sPrecacheJobs.remove(job.videoId, job);
        }
        DiagnosticsLog.log("ENGINE", "neighbour precache cancelled \""
                + job.videoId + "\" (" + why + ")");
    }

    static void cancelPrecacheFor(String videoId, String why) {
        if (videoId == null || videoId.isEmpty()) return;
        sPrecacheDeferPending.remove(videoId);
        PrecacheJob job = sPrecacheJobs.get(videoId);
        if (job != null) cancelPrecacheJob(job, why);
    }

    private static void cancelAllPrecache(String why) {
        sPrecacheDeferPending.clear();
        for (PrecacheJob job
                : new java.util.ArrayList<>(sPrecacheJobs.values())) {
            cancelPrecacheJob(job, why);
        }
    }

    private static void cancelPrecacheExcept(
            java.util.Set<String> keepVideoIds, String why) {
        for (PrecacheJob job
                : new java.util.ArrayList<>(sPrecacheJobs.values())) {
            if (keepVideoIds == null
                    || !keepVideoIds.contains(job.videoId)) {
                sPrecacheDeferPending.remove(job.videoId);
                cancelPrecacheJob(job, why);
            }
        }
    }

    /** Still a neighbour (within depth 2, not the current entry)
     *  of the queue pointer / player index? */
    private boolean isStillNeighbour(String videoId) {
        try {
            synchronized (sNativeQueueLock) {
                int pointer = sNativeQueueIndex;
                for (int i = Math.max(0, pointer - 2);
                        i <= Math.min(sNativeQueue.size() - 1, pointer + 2);
                        i++) {
                    if (i == pointer) continue;
                    JSONObject e = sNativeQueue.get(i);
                    if (e != null && videoId.equals(
                            e.optString("videoId", ""))) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void precacheNeighbourBytes(final String videoId,
                                        final String url,
                                        final String userAgent,
                                        final int remaining) {
        precacheNeighbourBytes(videoId, url, userAgent, remaining,
                0, queuePrefetchGeneration);
    }

    private void precacheNeighbourBytes(final String videoId,
                                        final String url,
                                        final String userAgent,
                                        final int remaining,
                                        final long generation) {
        precacheNeighbourBytes(videoId, url, userAgent, remaining,
                0, generation);
    }

    private void precacheNeighbourBytes(final String videoId,
                                        final String url,
                                        final String userAgent,
                                        final int remaining,
                                        final int deferAttempts,
                                        final long generation) {
        try {
            if (videoId == null || videoId.isEmpty()
                    || url == null || url.isEmpty()) return;
            if (isOfflineNow()) return;
            // Metered data bachat (2026-12-24 data audit):
            // remaining 1 = +2 gaana, uske head bytes aksar
            // skip par barbaad hote hain. Metered network par +2
            // bytes band; +1 (remaining>=2, 128KB) bilkul waisa
            // hi — instant Next ka asal kaam wahi hai. +2 link
            // garam rehta hai, Next par buffering hi lagegi.
            if (remaining == 1
                    && FluteDataUsage.isMetered(getApplicationContext())) {
                DiagnosticsLog.log("ENGINE",
                        "metered network — +2 precache band \""
                        + videoId + "\" (+1 waisa hi)");
                return;
            }
            if (player == null || !player.getPlayWhenReady()) return;
            // Current gaana buffer ho raha ho to bytes pre-cache
            // usi pipe se na lade — READY ke baad (bounded defer,
            // deduped: one chain per videoId, generation-checked).
            // +1 head may load during buffering once the current
            // song already holds >15s buffered ahead — deferring
            // it 1.5s at a time meant a rapid-skip burst never
            // got bytes for the next song at all. +2 still
            // defers so it never steals the current pipe.
            // remaining: >=2 = +1, 1 = +2 (depth3 chain me 1 = +3, metered band).
            boolean bufferedAheadOk = false;
            try {
                bufferedAheadOk = remaining >= 2 && player != null
                        && player.getBufferedPosition()
                                - player.getCurrentPosition() > 15_000L;
            } catch (Throwable ignored) {
            }
            if (isBufferingCurrent() && !bufferedAheadOk) {
                if (deferAttempts < 10
                        && sPrecacheDeferPending.add(videoId)) {
                    mainHandler.postDelayed(() -> {
                        sPrecacheDeferPending.remove(videoId);
                        if (generation != queuePrefetchGeneration
                                && !isStillNeighbour(videoId)) {
                            return;
                        }
                        precacheNeighbourBytes(videoId, url,
                                userAgent, remaining,
                                deferAttempts + 1, generation);
                    }, 1500L);
                }
                return;
            }
            final long target = remaining >= 2 ? PRECACHE_NEXT_BYTES
                    : PRECACHE_NEXT2_BYTES;
            // 40-audit: downloaded/head/format disk checks moved
            // into the writer task below — they ran SimpleCache
            // index queries on the main thread at every warm.
            final PrecacheJob job = new PrecacheJob(videoId, generation);
            if (sPrecacheJobs.putIfAbsent(videoId, job) != null) return;
            final String ua = userAgent != null && !userAgent.isEmpty()
                    ? userAgent : DEFAULT_UA;
            try {
                job.future = sPrecacheExecutor.submit(() -> {
                    try {
                        // Start recheck: generation moved AND no
                        // longer a neighbour, or paused/offline/
                        // cancelled while queued — abort before
                        // touching the pipe or the cache.
                        boolean staleGeneration =
                                job.generation != queuePrefetchGeneration;
                        // No player read here (40-audit): this is a
                        // precache executor thread and ExoPlayer is
                        // main-looper only. Pause/offline/skip all
                        // cancel the job (cancelAllPrecache hooks),
                        // so job.cancelled is the authoritative gate.
                        if (job.cancelled || isOfflineNow()
                                || (remaining == 1 && FluteDataUsage
                                        .isMetered(getApplicationContext()))
                                || (staleGeneration
                                    && !isStillNeighbour(videoId))) {
                            DiagnosticsLog.log("ENGINE",
                                    "neighbour precache aborted at start \""
                                    + videoId + "\" cancelled="
                                    + job.cancelled + " staleGen="
                                    + staleGeneration);
                            return;
                        }
                        if (staleGeneration) {
                            job.generation = queuePrefetchGeneration;
                        }
                        // Disk checks on this background thread
                        // (moved off main, 40-audit): downloaded
                        // tracks need no precache, a full head is
                        // already warm, format-mix never writes.
                        if (downloadedUrl(videoId) != null) return;
                        if (FluteAudioCache.cachedHeadBytes(
                                getApplicationContext(), videoId,
                                target) >= target) {
                            return;
                        }
                        if (!FluteAudioCache.precacheFormatOk(
                                getApplicationContext(), videoId, url)) {
                            return;
                        }
                        CacheDataSource cds =
                                FluteAudioCache.buildCacheDataSourceForDownload(
                                        getApplicationContext(), ua);
                        DataSpec base = FluteAudioCache
                                .buildDownloadDataSpec(url, videoId);
                        if (base == null) return;
                        DataSpec spec = base.buildUpon()
                                .setLength(target).build();
                        // ProgressListener sirf data-usage ginti
                        // ke liye: newBytesCached = disk par naye
                        // aaye bytes (pehle se cached spans skip
                        // hote hain, dobara nahi gine jate).
                        CacheWriter writer = new CacheWriter(cds, spec,
                                null, (requestLength, bytesCached,
                                        newBytesCached) ->
                                        {
                                            FluteDataUsage.notePrecacheBytes(
                                                    newBytesCached);
                                            FluteDataUsage.noteHostBytesOnly(
                                                    FluteDataUsage.hostBucketIndex(url),
                                                    newBytesCached);
                                        });
                        job.writer = writer;
                        if (job.cancelled) {
                            try { writer.cancel(); }
                            catch (Throwable ignored) {}
                            return;
                        }
                        // Writer deadline (40-audit): a trickling
                        // CDN connection could hold this job (and
                        // 1 of 2 precache threads, and this
                        // videoId's slot) indefinitely — read
                        // timeouts reset per chunk. 30s is ample
                        // for 512KB; expiry cancels the writer,
                        // head bytes already cached stay.
                        Runnable precacheDeadline = () ->
                                cancelPrecacheJob(job,
                                        "precache 30s deadline");
                        mainHandler.postDelayed(precacheDeadline,
                                30_000L);
                        try {
                            writer.cache();
                            // Head write ke baad content-length
                            // metadata asal clen par pin karo —
                            // bounded head response ka length
                            // record ho jaye to playback 128KB
                            // par EOF karke AUTO jump karta hai
                            // (2026-12-27 19:57).
                            try {
                                String clen = Uri.parse(url)
                                        .getQueryParameter("clen");
                                if (clen != null) {
                                    FluteAudioCache.pinContentLength(
                                            getApplicationContext(),
                                            videoId,
                                            Long.parseLong(clen));
                                }
                            } catch (Throwable ignored) {
                            }
                        } finally {
                            mainHandler.removeCallbacks(
                                    precacheDeadline);
                        }
                        DiagnosticsLog.log("ENGINE",
                                "neighbour bytes pre-cached \"" + videoId
                                + "\" head=" + FluteAudioCache.cachedHeadBytes(
                                        getApplicationContext(), videoId, target)
                                + "/" + target + "B");
                    } catch (Throwable t) {
                        // Pre-cache fail = purana raasta (URL garam hai,
                        // Next network se buffer karega). Kabhi crash nahi.
                        // Lekin HTTP 403/404/410/416 matlab link mar
                        // gaya (Synergy 2026-12-23): use cache me
                        // zinda chhoda to advance wahi mara link
                        // kholega. Link hatao + format dead mark.
                        Throwable cause = t;
                        while (cause != null) {
                            if (cause instanceof HttpDataSource
                                    .InvalidResponseCodeException) {
                                int code = ((HttpDataSource
                                        .InvalidResponseCodeException) cause)
                                        .responseCode;
                                if (code == 403 || code == 404
                                        || code == 410 || code == 416) {
                                    // Hunt: late 403 must not evict
                                    // / poison a fresher cached URL.
                                    boolean wasCached = FluteStreamResolver
                                            .Cache.invalidateIfUrl(videoId, url);
                                    if (wasCached || FluteStreamResolver
                                            .Cache.peek(videoId) == null) {
                                        FluteStreamResolver.markStreamFailed(
                                                videoId,
                                                FluteStreamResolver
                                                        .formatClassOfUrl(url));
                                        sRecent403AtMs.put(videoId,
                                                System.currentTimeMillis());
                                    }
                                    DiagnosticsLog.log("RECONNECT",
                                            "pre-cache HTTP " + code
                                            + " — dead link cache se hataya \""
                                            + videoId + "\"");
                                }
                                break;
                            }
                            cause = cause.getCause();
                        }
                        DiagnosticsLog.log("ENGINE",
                                "neighbour bytes pre-cache miss \"" + videoId
                                + "\": " + t.getClass().getSimpleName());
                    } finally {
                        job.writer = null;
                        sPrecacheJobs.remove(videoId, job);
                    }
                });
            } catch (Throwable submitFailed) {
                // execute()/submit() itself threw (executor shut
                // down / rejected): the in-flight entry must not
                // leak and block this videoId forever.
                sPrecacheJobs.remove(videoId, job);
                DiagnosticsLog.log("ENGINE",
                        "neighbour precache submit failed \"" + videoId
                        + "\": " + submitFailed.getClass().getSimpleName());
                return;
            }
            if (job.cancelled) cancelPrecacheJob(job, "cancelled at submit");
        } catch (Throwable ignored) {}
    }

    /** Neighbour prefetch depth-2: URL garam + pehle bytes pre-cache. */
    private void prefetchQueueNeighbourAt(final int fromIndex, final int step,
                                          final int remaining,
                                          final long generation) {
        prefetchQueueNeighbourAt(fromIndex, step, remaining, generation, 0);
    }

    private void prefetchQueueNeighbourAt(final int fromIndex, final int step,
                                          final int remaining,
                                          final long generation,
                                          final int deferAttempts) {
        try {
            // Congestion (2026-12-24): +1 extraction starts at once
            // (instant Next), but +2 extraction while the current
            // song is still buffering/extraction-racing only steals
            // pipe/CPU from the song the user is waiting for.
            // Defer +2 in 1.5s steps, bounded, generation-checked;
            // precache bytes already defer the same way.
            // 2026-12-25 4x-data target: metered par +2
            // extraction 20s defer — rapid-skip me +2 gaana
            // aksar bajta hi nahi, extraction barbaad.
            // 2026-12-26: Wi-Fi par bhi wahi kharch log me
            // dikha (extraction 9.78MB) — +2 ab sab network
            // par 15s defer. Gaana 15s chale to +2 garam
            // (double-Next ready), pehle skip ho to
            // generation mar jata hai, extraction bachta hai.
            // +1 hamesha turant — Next instant waisa hi.
            if (remaining == 1 && deferAttempts == 0) {
                mainHandler.postDelayed(() -> {
                    if (generation != queuePrefetchGeneration) return;
                    prefetchQueueNeighbourAt(fromIndex, step, remaining,
                            generation, 100);
                }, 15_000L);
                return;
            }
            if (remaining <= 2 && isBufferingCurrent() && deferAttempts < 10) {
                mainHandler.postDelayed(() -> {
                    if (generation != queuePrefetchGeneration) return;
                    prefetchQueueNeighbourAt(fromIndex, step, remaining,
                            generation, deferAttempts + 1);
                }, 1500L);
                return;
            }
            // #38: offline, neighbour extraction only fails
            // and burns radio/battery — skip until online.
            if (isOfflineNow()) return;
            if (sInstance != this || isFinishingPlaybackService()
                    || generation != queuePrefetchGeneration || remaining <= 0) return;
            final String nextVideoId;
            final String nextArtworkUrl;
            final int nextIndex;
            final int direction = step < 0 ? -1 : 1;
            synchronized (sNativeQueueLock) {
                nextIndex = findPlayableIndexLocked(fromIndex + direction, direction);
                if (nextIndex < 0 || nextIndex >= sNativeQueue.size()) return;
                nextVideoId = sNativeQueue.get(nextIndex).optString("videoId", "");
                nextArtworkUrl = sNativeQueue.get(nextIndex)
                        .optString("artworkUrl", "");
            }
            if (nextVideoId.isEmpty()) return;
            // Neighbour artwork warm (20-audit native): load the
            // next card's bitmap into the provider's 3-bitmap LRU
            // now, so Next posts with photo at 0ms. Display-only,
            // no re-post, design/buttons/heart untouched.
            // Metered par sirf +1 ki artwork (remaining>=2):
            // +2/+3 ki photo skip par barbaad, card par photo
            // us gaane ke bajne par waise bhi load hogi.
            if (notificationProvider != null
                    && (remaining >= 2 || !FluteDataUsage
                            .isMetered(getApplicationContext()))) {
                notificationProvider.prefetchArtwork(nextVideoId,
                        nextArtworkUrl.isEmpty()
                                ? ytThumbnailUrl(nextVideoId)
                                : nextArtworkUrl);
            }
            // Audit batch B: a cached-but-STALE neighbour URL
            // (past the prefetch stale window) must refresh in
            // the background, not count as warmed — the Next tap
            // then gambled on the aged link or paid a full
            // urgent extraction. Fresh cache / downloaded still
            // skips straight to the next neighbour.
            FluteStreamResolver.Cache.Entry neighbourCached =
                    FluteStreamResolver.Cache.get(nextVideoId);
            // One registry+span query, not two (40-audit: this ran
            // on the main thread at every neighbour warm).
            boolean neighbourDownloaded =
                    downloadedUrl(nextVideoId) != null;
            if (neighbourDownloaded
                    || (neighbourCached != null
                        && !neighbourCached.isStaleForPrefetch(
                                System.currentTimeMillis()))) {
                if (neighbourCached != null && !neighbourDownloaded
                        && remaining >= 1) {
                    precacheNeighbourBytes(nextVideoId,
                            neighbourCached.url,
                            neighbourCached.userAgent, remaining,
                            generation);
                }
                prefetchQueueNeighbourAt(nextIndex, step, remaining - 1, generation);
                return;
            }
            if (isPrefetchBackedOff(nextVideoId)) {
                // Silent skip (the miss was already logged when
                // the backoff was set) — but still warm the
                // farther neighbour, exactly like the fresh-cache
                // path above, so one dead song does not block
                // depth-2 warming.
                prefetchQueueNeighbourAt(nextIndex, step, remaining - 1, generation);
                return;
            }
            if (neighbourCached != null) {
                DiagnosticsLog.log("ENGINE",
                        "native queue prefetch refreshing stale URL for \""
                        + nextVideoId + "\"");
            }
            DiagnosticsLog.log("ENGINE", "native queue prefetch started depth=3 id=\""
                    + nextVideoId + "\"");
            FluteStreamResolver.extractAudioNeighbour(nextVideoId, result -> {
                if (sInstance != this) return;
                if (result != null && result.url != null && !result.url.isEmpty()) {
                    sPrefetchFailureUntilMs.remove(nextVideoId);
                    FluteStreamResolver.Cache.putResult(nextVideoId, result);
                    DiagnosticsLog.log("ENGINE", "native queue prefetch cached \""
                            + nextVideoId + "\" via " + result.source);
                    if (remaining >= 1) precacheNeighbourBytes(nextVideoId, result.url,
                            result.userAgent, remaining, generation);
                } else {
                    // A superseded/promoted/destroyed result is a
                    // cancellation, not an extraction failure —
                    // same distinction as the timeline resolver's
                    // no-force-fresh-retry guard. Backing off here
                    // would punish a song that was merely skipped
                    // past, so only real misses arm the backoff.
                    String err = result != null && result.error != null
                            ? result.error : "";
                    boolean cancelled = err.contains("superseded")
                            || err.contains("promoted to urgent")
                            || err.contains("service destroyed");
                    if (!cancelled) notePrefetchFailure(nextVideoId);
                    DiagnosticsLog.log("ENGINE", "native queue prefetch miss for \""
                            + nextVideoId + "\""
                            + (cancelled ? "" : "; backoff 90s")
                            + "; continuing to next neighbour");
                }
            });
            // Delay fix 2026-12-22: depth-2 pehle sequential tha —
            // dusra neighbour pehle ke callback ke baad shuru hota
            // tha (2x 2-3s), double-Next par teesra gaana ready
            // nahi milta tha. Ab dono neighbour saath warm hote
            // hain (background executor 2 thread); callback sirf
            // cache/log karta hai.
            if (generation == queuePrefetchGeneration && remaining > 1) {
                prefetchQueueNeighbourAt(nextIndex, step, remaining - 1, generation);
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "queue prefetch skipped: " + t);
        }
    }

    /** Id-less neighbour window (-1..+5, repeat-all wrap — web
     *  ensureNearbyQueueIds wala hi window) native matcher ko do.
     *  Current entry nahi (wo tap ka raasta hai, user saamne
     *  hai). Sirf khaali videoId + title wale entries jate hain;
     *  bhare hue entries ko matcher kabhi nahi chhedega. */
    private void ensureNativeNeighbourIds(final int fromIndex) {
        try {
            java.util.List<FluteNeighbourIdNative.Candidate> candidates =
                    new java.util.ArrayList<>();
            synchronized (sNativeQueueLock) {
                int size = sNativeQueue.size();
                if (size == 0 || fromIndex < 0 || fromIndex >= size) return;
                for (int d = -1; d <= 5; d++) {
                    if (d == 0) continue;
                    int i = fromIndex + d;
                    if (sRepeatAll && size > 1) {
                        i = ((i % size) + size) % size;
                    }
                    if (i < 0 || i >= size || i == fromIndex) continue;
                    JSONObject e = sNativeQueue.get(i);
                    if (e == null) continue;
                    if (!e.optString("videoId", "").isEmpty()) continue;
                    String title = e.optString("title", "");
                    if (title.trim().isEmpty()) continue;
                    // Stacked copies: ek hi instanceId window me
                    // do baar na jaye (matcher dedupe bhi karta
                    // hai, ye sirf list chhoti rakhta hai).
                    String inst = e.optString("instanceId", "");
                    boolean dup = false;
                    for (FluteNeighbourIdNative.Candidate c : candidates) {
                        if (!inst.isEmpty() && inst.equals(c.instanceId)) {
                            dup = true;
                            break;
                        }
                    }
                    if (dup) continue;
                    candidates.add(new FluteNeighbourIdNative.Candidate(
                            inst, title, e.optString("artist", ""),
                            e.optLong("durationMs", 0), i));
                }
            }
            if (candidates.isEmpty()) return;
            FluteNeighbourIdNative.ensure(candidates, isOfflineNow(),
                    (candidate, videoId, score) ->
                            applyNativeNeighbourId(candidate, videoId));
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE",
                    "native neighbour id ensure skipped: " + t);
        }
    }

    /** Matcher ka strict-match id queue entry me bharo (main
     *  thread callback). Entry ab bhi wahi ho tabhi: instanceId
     *  match sabse pakka; instanceId na ho to candidate index
     *  par title+artist dono same hon. Entry pehle se bhari ho
     *  (web ne bhar diya) to kuch nahi — pehla id jeet-ta hai,
     *  do malik nahi. Bharne ke baad persist (kill ke baad bhi
     *  id rahe), timeline reconcile (placeholder ab playable
     *  item), aur warming re-arm taaki Next garam mile. Queue
     *  se gaana gaya ho to match chup-chaap gir jata hai. */
    private void applyNativeNeighbourId(
            FluteNeighbourIdNative.Candidate candidate, String videoId) {
        try {
            if (candidate == null || videoId == null
                    || videoId.isEmpty()) return;
            boolean applied = false;
            int appliedIndex = -1;
            synchronized (sNativeQueueLock) {
                int found = -1;
                if (!candidate.instanceId.isEmpty()) {
                    for (int i = 0; i < sNativeQueue.size(); i++) {
                        JSONObject e = sNativeQueue.get(i);
                        if (e != null && candidate.instanceId.equals(
                                e.optString("instanceId", ""))) {
                            found = i;
                            break;
                        }
                    }
                } else if (candidate.queueIndex >= 0
                        && candidate.queueIndex < sNativeQueue.size()) {
                    JSONObject e = sNativeQueue.get(candidate.queueIndex);
                    if (e != null
                            && candidate.title.equals(
                                    e.optString("title", ""))
                            && candidate.artist.equals(
                                    e.optString("artist", ""))) {
                        found = candidate.queueIndex;
                    }
                }
                if (found < 0) return;
                JSONObject entry = sNativeQueue.get(found);
                if (!entry.optString("videoId", "").isEmpty()) return;
                entry.put("videoId", videoId);
                applied = true;
                appliedIndex = found;
                // Stored signature naye queue se: web ka agla
                // same-revision sync merge ke baad bilkul yahi
                // queue layega, idempotent rahe, stale reject na ho.
                sQueueSignature = FluteQueueOwner.signature(
                        queueSignatureRows(sNativeQueue),
                        sNativeQueue.isEmpty() ? 0 : Math.max(0,
                                Math.min(sNativeQueueIndex,
                                        sNativeQueue.size() - 1)),
                        sQueueIsPlaylist, sQueueNoRefillAtEnd);
                persistNativeQueueLocked(getApplicationContext());
            }
            if (!applied) return;
            DiagnosticsLog.log("ENGINE",
                    "native neighbour id applied \"" + candidate.title
                    + "\" -> " + videoId + " index=" + appliedIndex);
            reconcileTimeline("native neighbour id");
            if (player != null && player.getPlayWhenReady()
                    && player.getPlaybackState() != Player.STATE_IDLE
                    && player.getPlaybackState() != Player.STATE_ENDED) {
                scheduleQueueNeighbourPrefetch(sNativeQueueIndex, +1);
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE",
                    "native neighbour id apply skipped: " + t);
        }
    }

    private boolean isFinishingPlaybackService() {
        return player == null;
    }

    /** Resolve callback for playQueueEntryAt (main thread).
     *  Audit fix (item 8): an extraction failure no longer leaves
     *  the pointer stuck on a dead entry — retry ONCE fresh
     *  (stream-URL cache invalidated), then skip to the next
     *  playable entry in the advance direction (repeat-all wraps
     *  the skip), bounded by MAX_ADVANCE_SKIPS. The pointer is
     *  moved by each skip's playQueueEntryAt, so it lands on the
     *  entry actually played and the following Next moves exactly
     *  one step from there — no extra skip. If every skip fails,
     *  the pointer stays on the last attempted entry, so the next
     *  manual Next moves past the dead run instead of retrying it.
     *  Audit fix (item 9): a pause/stop/sleep cancel bumps the
     *  generation, so a resolve completing after it is discarded
     *  here and never starts playback (retry/skip included). */
    private void onAdvanceResolved(final JSONObject entry, final int playableIndex,
                                   final int step, final int skipsLeft,
                                   final boolean retriedFresh, final long gen,
                                   FluteStreamResolver.AudioResult result,
                                   final long startPositionMs) {
        final String videoId = entry.optString("videoId", "");
        final String instanceId = entry.optString("instanceId", "");
        try {
            if (gen != sNativeAdvanceGen.get()) {
                DiagnosticsLog.log("ENGINE", "stale native advance discarded for \""
                        + videoId + "\"");
                // v1.8.30: if THIS was the pending advance (a sync
                // with a genuinely different queue discarded it,
                // not a newer tap), clear pending so the stale-sync
                // guard does not block every later sync forever.
                if (sPendingAdvanceIndex == playableIndex
                        && videoId.equals(sPendingAdvanceVideoId)
                        && instanceId.equals(sPendingAdvanceInstanceId)) {
                    clearPendingAdvance();
                    // Recheck 2026-12-20: a sync-discarded advance
                    // has no newer tap to replace the optimistic
                    // card — clear it or the wrong title pins for
                    // the 15s expiry. (Newer-tap discards do not
                    // match pending, so their card survives.)
                    // AndRepost: clearing alone left the stale
                    // title posted (no player event follows a
                    // sync discard while paused).
                    clearOptimisticCardAndRepost();
                }
                return;
            }
            if (sUserPaused) {
                DiagnosticsLog.log("ENGINE",
                        "advance landing roka — user pause latch ON");
                clearPendingAdvance();
                return;
            }
            if (result == null || result.url == null || result.url.isEmpty()) {
                DiagnosticsLog.log("ENGINE", "native advance FAILED for \"" + videoId
                        + "\" (" + (result == null || result.error == null
                        ? "extraction failed" : result.error) + ")"
                        + (retriedFresh ? "" : " — retrying fresh once"));
                boolean offlineNoCache = result != null
                        && result.error != null
                        && result.error.startsWith("offline-no-cache");
                if (!retriedFresh && !offlineNoCache) {
                    // Keep pending (refresh its expiry) across the
                    // retry so the stale-sync guard still holds.
                    if (sPendingAdvanceIndex == playableIndex) {
                        sPendingAdvanceAtMs = System.currentTimeMillis();
                    }
                    // O5: retry gets a fresh optimistic window.
                    if (optimisticCardMetadata != null) {
                        optimisticCardAtMs = System.currentTimeMillis();
                        mainHandler.removeCallbacks(optimisticExpiryRunnable);
                        mainHandler.postDelayed(optimisticExpiryRunnable, 15_000);
                    }
                    resolveQueueStream(videoId, true, true, retry -> onAdvanceResolved(
                            entry, playableIndex, step, skipsLeft, true, gen, retry,
                            startPositionMs));
                    return;
                }
                int skipTarget = -1;
                if (skipsLeft > 0) {
                    synchronized (sNativeQueueLock) {
                        skipTarget = findPlayableIndexLocked(
                                playableIndex + (step == 0 ? 1 : step), step);
                        if (skipTarget < 0 && sRepeatAll && !sNativeQueue.isEmpty()) {
                            skipTarget = findPlayableIndexLocked(
                                    step < 0 ? sNativeQueue.size() - 1 : 0, step);
                            if (skipTarget == playableIndex) skipTarget = -1;
                        }
                    }
                }
                if (skipTarget >= 0 && isOfflineNow()) {
                    // Audit batch B: offline, skipping just burns
                    // the next songs through identical extraction
                    // failures. Park on THIS entry (pointer stays,
                    // old audio stays paused, card held) unless
                    // the skip target is downloaded and can
                    // actually play from disk.
                    String skipVid;
                    synchronized (sNativeQueueLock) {
                        skipVid = skipTarget < sNativeQueue.size()
                                ? sNativeQueue.get(skipTarget)
                                        .optString("videoId", "")
                                : "";
                    }
                    if (skipVid.isEmpty()
                            || downloadedUrl(skipVid) == null) {
                        sRefillOriginSeedIndex = -1;
                        sRefillOriginFirstNewIndex = -1;
                        clearPendingAdvance();
                        clearOptimisticCardAndRepost();
                        sLastAdvanceIndex = playableIndex;
                        sLastAdvanceVideoId = videoId;
                        sLastAdvanceInstanceId = instanceId;
                        sLastAdvanceAtMs = System.currentTimeMillis();
                        DiagnosticsLog.log("ENGINE",
                                "native advance offline — parking at index "
                                + playableIndex + ", no skip chain");
                        // Net wapas aate hi yahi entry khud baje
                        // (resumeParkedForNetwork pointer entry
                        // reload karta hai) — pehle park ke baad
                        // manual Play hi raasta tha.
                        parkedWasPlaying = true;
                        parkedForNetwork = true;
                        clearRecoveryIntent("offline advance park");
                        schedulePausedForegroundHold(true);
                        return;
                    }
                }
                if (skipTarget >= 0) {
                    DiagnosticsLog.log("ENGINE", "native advance skipping dead entry index "
                            + playableIndex + " -> " + skipTarget
                            + " (" + (skipsLeft - 1) + " skips left)");
                    playQueueEntryAt(skipTarget, step, skipsLeft - 1, 0);
                    return;
                }
                clearPendingAdvance();
                clearOptimisticCardAndRepost();
                sLastAdvanceIndex = playableIndex;
                sLastAdvanceVideoId = videoId;
                sLastAdvanceInstanceId = instanceId;
                sLastAdvanceAtMs = System.currentTimeMillis();
                DiagnosticsLog.log("ENGINE", "native advance gave up at index "
                        + playableIndex + " — pointer left there, Next moves past it");
                // Never-stop: give-up par silence nahi — purana
                // loaded gaana resume, warna refill/wrap
                // (refill-origin branch neeche apna recovery
                // karta hai, dohra nahi).
                if (!(sRefillOriginFirstNewIndex >= 0
                        && playableIndex >= sRefillOriginFirstNewIndex
                        && sRefillOriginSeedIndex >= 0)) {
                    refillFailedRecovery(
                            "advance extraction gave up");
                }
                // Audit batch B: refill-origin give-up recovers
                // like a failed refill — pointer back to the seed
                // song, then wrap (repeat-all) or resume it. The
                // appended entries stay queued for a later Next.
                if (sRefillOriginFirstNewIndex >= 0
                        && playableIndex >= sRefillOriginFirstNewIndex
                        && sRefillOriginSeedIndex >= 0) {
                    int seedIndex = sRefillOriginSeedIndex;
                    sRefillOriginSeedIndex = -1;
                    sRefillOriginFirstNewIndex = -1;
                    synchronized (sNativeQueueLock) {
                        if (seedIndex < sNativeQueue.size()) {
                            sNativeQueueIndex = seedIndex;
                            persistNativeQueueLocked(
                                    getApplicationContext());
                        }
                    }
                    refillFailedRecovery(
                            "refill-origin extraction gave up");
                }
                return;
            }
            clearPendingAdvance();
            clearOptimisticCard();
            if (sRefillOriginFirstNewIndex >= 0
                    && playableIndex >= sRefillOriginFirstNewIndex) {
                sRefillOriginSeedIndex = -1;
                sRefillOriginFirstNewIndex = -1;
            }
            sLastAdvanceIndex = playableIndex;
            sLastAdvanceVideoId = videoId;
            sLastAdvanceInstanceId = instanceId;
            sLastAdvanceAtMs = System.currentTimeMillis();
            if (player == null) return;
            // U5: toMediaItem writes the UA map before the
            // already-playing dedupe decides to keep the OLD
            // item — capture and restore on dedupe.
            String prevUaAdvance = sUserAgentByMediaId.get(
                    queueEntryMediaId(entry));
            MediaItem item = toMediaItem(result.url, entry, uaOf(result));
            if (item == null) return;
            synchronized (sNativeQueueLock) {
                sNativeQueueIndex = playableIndex;
                persistNativeQueueLocked(getApplicationContext());
            }
            sCurrentVideoId = videoId;
            clearWebEngineMode("native advance landed");
            sNativePlaying = true;
            // The old song ended while this advance was resolving
            // and the timeline already started
            // this song — reloading it would
            // restart it from 0:00 (double start). It is already
            // the intended song. Exact mediaId at any position,
            // or instance-compatible same song inside its first
            // seconds (bridge plays carry no instanceId).
            MediaItem already = player.getCurrentMediaItem();
            int alreadyState = player.getPlaybackState();
            if (already != null && item.mediaId != null
                    && ((item.mediaId.equals(already.mediaId)
                            && alreadyState != Player.STATE_ENDED
                            && alreadyState != Player.STATE_IDLE)
                        || isSameSongAlreadyStarting(item.mediaId))) {
                DiagnosticsLog.log("ENGINE", "native advance already playing \""
                        + entry.optString("title", "") + "\" — no reload");
                restoreUa(item.mediaId, prevUaAdvance);
                player.play();
                reconcileTimeline("native advance");
                scheduleQueueNeighbourPrefetch(playableIndex, step);
                return;
            }
            // Timeline landing: full timeline at the playable
            // index (resolver cache-hits the result just resolved)
            // instead of a singleton.
            if (applyTimeline(
                    "native advance resolved", playableIndex,
                    startPositionMs, true)) {
                ensureCardPosted("native advance landing");
                player.seekTo(playableIndex,
                        Math.max(0, startPositionMs));
                player.play();
                sPlayLandingGen.incrementAndGet();
                persistPlaybackIntent(true, true, startPositionMs);
                updateCustomLayout(true);
                DiagnosticsLog.log("REFILL", "target CONFIRMED playing \""
                        + entry.optString("title", "") + "\" index="
                        + playableIndex);
                DiagnosticsLog.log("ENGINE", "timeline advance PLAY \""
                        + entry.optString("title", "") + "\" (" + videoId
                        + ") index=" + playableIndex);
                notifyTrackChangedIfNoController(entry, playableIndex);
                scheduleQueueNeighbourPrefetch(playableIndex, step);
                return;
            }
            // Strict Stage 1: no singleton fallback. Timeline
            // apply failed (queue store empty/desync) — log and
            // leave the pointer here; Next moves past it.
            DiagnosticsLog.log("ENGINE", "timeline apply failed for \""
                    + entry.optString("title", "") + "\" index="
                    + playableIndex + " — no singleton fallback");
            clearOptimisticCardAndRepost();
        } catch (Throwable t) {
            // O6: an early throw must not pin the optimistic title.
            try { clearOptimisticCardAndRepost(); }
            catch (Throwable ignored) {}
            DiagnosticsLog.log("ENGINE", "native advance failed: " + t);
        }
    }

    /** Audit fix (item 9): pause/stop/sleep-timer cancels a pending
     *  load. Generation bump discards the in-flight extraction (and
     *  any radio refill fetch) so it cannot start playback after
     *  the user paused/stopped; pending/grace clear so later syncs
     *  are accepted. When an advance was pending, the pointer
     *  reverts to the entry actually loaded in the player, so
     *  resume/Next do not skip an extra track. */
    private void cancelPendingLoad(String reason) {
        // Blink/stale-title audit: cancelling an advance while
        // the old audio is already paused (toggle during
        // resolve, ACTION_PAUSE/STOP, sleep timer, session
        // stop) cleared the optimistic card with NO re-post and
        // no player event follows — the incoming song's title
        // stayed posted over the paused old song, and the
        // foreground hold faithfully re-posted that stale card.
        // Defer the re-post one main-loop turn: callers that
        // seek/play/land in the same stack re-post first and
        // the layout signature dedupe makes this a no-op;
        // teardown callers (hard stop/task removed/destroy)
        // fail the guards below and never resurrect the card.
        boolean hadOptimisticCard = optimisticCardMetadata != null;
        clearOptimisticCard();
        if (hadOptimisticCard) {
            mainHandler.post(() -> {
                try {
                    if (sInstance == this
                            && (sWebEngineActive || sNativePlaying)
                            && player != null
                            && player.getCurrentMediaItem() != null) {
                        updateCustomLayout(showPauseIcon());
                    }
                } catch (Throwable ignored) {
                }
            });
        }
        // Pause/stop/restart/window-seek also supersede a bridge tap
        // extraction still in flight (see sExplicitPlaySupersededAtMs).
        noteExplicitPlaySuperseded(reason);
        sRefillOriginSeedIndex = -1;
        sRefillOriginFirstNewIndex = -1;
        boolean hadPending = sPendingAdvanceIndex >= 0;
        sNativeAdvanceGen.incrementAndGet();
        clearPendingAdvance();
        clearLastAdvanceGrace();
        if (hadPending && player != null && player.getCurrentMediaItem() != null) {
            MediaItem cur = player.getCurrentMediaItem();
            synchronized (sNativeQueueLock) {
                int match = indexOfQueueEntryLocked(
                        videoIdOf(cur.mediaId), instanceIdOf(cur.mediaId));
                if (match >= 0 && match != sNativeQueueIndex) {
                    sNativeQueueIndex = match;
                    persistNativeQueueLocked(getApplicationContext());
                }
            }
        }
        if (hadPending) {
            DiagnosticsLog.log("STATE", "pending native load cancelled (" + reason + ")");
        }
    }

    /** True while the current item is buffering (bridge defers
     *  background work so it cannot steal the tap's bandwidth). */
    public static boolean isBufferingCurrent() {
        FlutePlaybackService s = sInstance;
        return s != null && s.player != null
                && s.player.getPlaybackState() == Player.STATE_BUFFERING;
    }

    /** Same song already starting (instance-compatible, first
     *  seconds, playing) — explicit play dedupe. */
    private boolean isSameSongAlreadyStarting(String targetMediaId) {
        try {
            if (player == null || targetMediaId == null
                    || targetMediaId.isEmpty()) return false;
            MediaItem current = player.getCurrentMediaItem();
            if (current == null || current.mediaId == null) return false;
            if (!videoIdOf(current.mediaId).equals(videoIdOf(targetMediaId))) {
                return false;
            }
            String curInst = instanceIdOf(current.mediaId);
            String tgtInst = instanceIdOf(targetMediaId);
            if (!curInst.isEmpty() && !tgtInst.isEmpty()
                    && !curInst.equals(tgtInst)) return false;
            int state = player.getPlaybackState();
            if (!player.getPlayWhenReady()
                    || (state != Player.STATE_READY
                        && state != Player.STATE_BUFFERING)) return false;
            if (player.getCurrentPosition() >= 8000) return false;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String queueEntryMediaId(JSONObject e) {
        String vid = e.optString("videoId", "");
        String inst = e.optString("instanceId", "");
        return inst.isEmpty() ? vid : vid + "#" + inst;
    }

    /** Strict Stage 1: the ExoPlayer timeline IS the full queue.
     *  Reconcile it to the synced queue store; no neighbour
     *  extraction, resolver loads each item just-in-time. */
    private void reconcileTimeline(String reason) {
        if (sWebEngineActive) return;
        applyTimeline(reason, -1, 0, false);
    }

    // ---- Timeline = full queue ----

    /** One timeline MediaItem for a queue entry: resolver URI, no
     *  stream URL (resolved per open, never stale), mediaId keeps
     *  the Stage 1 videoId#instanceId identity, custom cache key
     *  stays the bare videoId so downloaded/streamed bytes are
     *  found exactly as today. Placeholders keep their slot. */
    private MediaItem timelineMediaItem(JSONObject entry, int queueIndex) {
        String videoId = entry.optString("videoId", "");
        String instanceId = entry.optString("instanceId", "");
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .setTitle(entry.optString("title", ""))
                .setArtist(entry.optString("artist", ""));
        String artwork = entry.optString("artworkUrl", "");
        if (artwork.isEmpty() && !videoId.isEmpty()) {
            artwork = ytThumbnailUrl(videoId);
        }
        if (artwork != null && !artwork.isEmpty()) {
            meta.setArtworkUri(Uri.parse(artwork));
        }
        // Hunt: entry duration never reached the timeline item,
        // so card/seekbar showed unknown (0) until the stream
        // itself parsed, even when the queue knew the length.
        long entryDurationMs = entry.optLong("durationMs", 0);
        if (entryDurationMs > 0) meta.setDurationMs(entryDurationMs);
        MediaItem.Builder item = new MediaItem.Builder()
                .setMediaId(FluteQueueTimeline.mediaId(
                        videoId, instanceId, queueIndex))
                .setUri(Uri.parse(FluteQueueTimeline.resolverUri(
                        videoId, instanceId)))
                .setMediaMetadata(meta.build());
        if (!videoId.isEmpty()) item.setCustomCacheKey(videoId);
        return item.build();
    }

    /** Timeline items for entries[from..to) only. applyTimeline
     *  used to build a MediaItem (metadata + artwork Uri parse)
     *  for EVERY queue entry on EVERY call — including the seek
     *  inside each Next/Prev tap and the reconcile after each
     *  queue sync — then throw them all away when the plan was
     *  NONE (the common tap case: timeline already exact). Main
     *  thread, ahead of player.seekTo, so it was pure tap delay
     *  scaling with queue length. Items are now built only for
     *  the slice the plan actually inserts. */
    private List<MediaItem> timelineMediaItems(
            List<JSONObject> entries, int from, int to) {
        List<MediaItem> items = new ArrayList<>(
                Math.max(0, to - from));
        for (int i = from; i < to; i++) {
            items.add(timelineMediaItem(entries.get(i), i));
        }
        return items;
    }

    /**
     * Diff the live timeline to the full queue store. Main thread.
     * seekIndex >= 0 forces a seek to that queue index (advance /
     * resolved landing); seekIndex < 0 is a sync/refill reconcile:
     * the timeline is made exact and, when no advance is pending,
     * the pointer entry is sought only if the player is not
     * already on it. The current period is never reloaded when it
     * survives the edit (planner PRESERVE_CURRENT / APPEND /
     * TRIM_TAIL). Nothing is loaded into an empty player on a
     * plain sync — a sync must not resurrect a dismissed card or
     * start an extraction; explicit play paths pass startPlaying.
     */
    private boolean applyTimeline(String reason, int seekIndex,
                                        long seekPositionMs,
                                        boolean startPlaying) {
        if (player == null || sWebEngineActive) {
            return false;
        }
        try {
            List<JSONObject> entries = new ArrayList<>();
            int pointer;
            synchronized (sNativeQueueLock) {
                if (!sNativeQueueSynced) return false;
                if (sNativeQueue.isEmpty()) {
                    // Queue sync bajta gaana kabhi na mare
                    // (2026-12-26 PLAYLIST_CHANGED -> (none)):
                    // explicit tap ka singleton baj raha ho aur
                    // purana/khaali sync peeche se aaye to wipe
                    // gaana maar deta tha. Clear-queue ka apna
                    // explicit stop raasta hai; sync sirf list
                    // hai, stop command nahi.
                    MediaItem playingItem = player.getCurrentMediaItem();
                    if (seekIndex < 0 && !startPlaying
                            && player.getPlayWhenReady()
                            && playingItem != null
                            && playingItem.mediaId != null
                            && !FluteQueueTimeline.isPlaceholderMediaId(
                                    playingItem.mediaId)) {
                        DiagnosticsLog.log("STATE",
                                "queue sync empty — bajta gaana preserve ("
                                + reason + ")");
                        return false;
                    }
                    // Synced-empty: old timeline must not keep
                    // auto-advancing a cleared queue.
                    if (player.getMediaItemCount() > 0) {
                        player.pause();
                        player.clearMediaItems();
                    }
                    return true;
                }
                for (JSONObject e : sNativeQueue) {
                    entries.add(copyQueueEntry(e));
                }
                pointer = sNativeQueueIndex;
            }
            // Ids only up front; MediaItems are built lazily per
            // plan slice below (NONE/TRIM_TAIL build none).
            List<String> targetIds = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                JSONObject e = entries.get(i);
                targetIds.add(FluteQueueTimeline.mediaId(
                        e.optString("videoId", ""),
                        e.optString("instanceId", ""), i));
            }
            int targetPointer = Math.max(0, Math.min(
                    seekIndex >= 0 ? seekIndex : pointer,
                    entries.size() - 1));
            MediaItem current = player.getCurrentMediaItem();
            if (current == null && !startPlaying && seekIndex < 0) {
                return false;
            }
            List<String> currentIds = new ArrayList<>();
            for (int i = 0; i < player.getMediaItemCount(); i++) {
                MediaItem item = player.getMediaItemAt(i);
                currentIds.add(item == null ? "" : item.mediaId);
            }
            int currentIndex = player.getCurrentMediaItemIndex();
            boolean wasPlayWhenReady = player.getPlayWhenReady();
            long positionMs = Math.max(0, player.getCurrentPosition());
            FluteQueueTimeline.Plan plan = FluteQueueTimeline.plan(
                    currentIds, targetIds, currentIndex, targetPointer);
            // Queue sync bajta gaana kabhi na mare (2026-12-26):
            // sync/reconcile (seekIndex<0, startPlaying=false)
            // par REBUILD matlab bajta item target queue me hai
            // hi nahi — ye purana sync hai jo explicit tap ke
            // peeche aaya (cache-hit tap sync se pehle land ho
            // gaya), ya user ne bajta gaana queue se hataya.
            // Dono me gaana chalta rahe; agla sahi sync (tap
            // wali queue) PRESERVE_CURRENT se timeline bana
            // dega. Explicit play/seek (seekIndex>=0 ya
            // startPlaying) aur paused restore par purana
            // REBUILD waisa hi.
            if (plan.action == FluteQueueTimeline.PlanAction.REBUILD
                    && seekIndex < 0 && !startPlaying
                    && wasPlayWhenReady && current != null
                    && current.mediaId != null
                    && !FluteQueueTimeline.isPlaceholderMediaId(
                            current.mediaId)) {
                DiagnosticsLog.log("STATE",
                        "queue sync desync — bajta gaana preserve, "
                        + "rebuild roka (" + reason + ") current="
                        + current.mediaId + " pointer="
                        + targetPointer);
                return false;
            }
            switch (plan.action) {
                case NONE:
                    break;
                case APPEND:
                    player.addMediaItems(plan.fromIndex,
                            timelineMediaItems(entries,
                                    plan.fromIndex, entries.size()));
                    break;
                case TRIM_TAIL:
                    player.removeMediaItems(plan.fromIndex,
                            player.getMediaItemCount());
                    break;
                case PRESERVE_CURRENT: {
                    int cur = player.getCurrentMediaItemIndex();
                    if (cur >= 0 && cur + 1 < player.getMediaItemCount()) {
                        player.removeMediaItems(cur + 1,
                                player.getMediaItemCount());
                    }
                    if (plan.currentTargetIndex + 1 < entries.size()) {
                        player.addMediaItems(cur + 1,
                                timelineMediaItems(entries,
                                        plan.currentTargetIndex + 1,
                                        entries.size()));
                    }
                    cur = player.getCurrentMediaItemIndex();
                    if (cur > 0) player.removeMediaItems(0, cur);
                    if (plan.currentTargetIndex > 0) {
                        player.addMediaItems(0,
                                timelineMediaItems(entries, 0,
                                        plan.currentTargetIndex));
                    }
                    break;
                }
                case REBUILD:
                default: {
                    boolean sameCurrent = current != null
                            && targetIds.get(targetPointer)
                                    .equals(current.mediaId);
                    player.setMediaItems(
                            timelineMediaItems(entries, 0,
                                    entries.size()),
                            targetPointer,
                            sameCurrent ? positionMs
                                    : Math.max(0, seekPositionMs));
                    // Paused boot restore: no prepare = no
                    // extraction until Play. Explicit play /
                    // was-playing rebuild prepares now.
                    if (startPlaying || wasPlayWhenReady) {
                        player.prepare();
                    }
                    break;
                }
            }
            int nowIndex = player.getCurrentMediaItemIndex();
            boolean targetPlayable = FluteQueueTimeline
                    .isPlayableMediaId(targetIds.get(targetPointer));
            if (targetPlayable && nowIndex != targetPointer
                    && seekIndex >= 0) {
                player.seekTo(targetPointer,
                        Math.max(0, seekPositionMs));
            } else if (seekIndex >= 0 && targetPlayable
                    && seekPositionMs > 0
                    && plan.action != FluteQueueTimeline.PlanAction.REBUILD) {
                player.seekTo(targetPointer, seekPositionMs);
            }
            if (!sUserPaused && (startPlaying || (wasPlayWhenReady
                    && plan.action
                            == FluteQueueTimeline.PlanAction.REBUILD))) {
                player.play();
            }
            updateCustomLayout(startPlaying || wasPlayWhenReady);
            DiagnosticsLog.log("STATE", "queue-owner timeline ("
                    + reason + ") plan=" + plan
                    + " count=" + player.getMediaItemCount()
                    + " pointer=" + targetPointer
                    + " nativeRev=" + sNativeQueueRevision);
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "timeline failed ("
                    + reason + "): " + t);
            return false;
        }
    }

    /** Timeline advance: seek the full timeline to the target
     *  queue entry (resolver loads it just-in-time). Returns false
     *  when Timeline is inactive or the timeline cannot be made
     *  exact — caller falls back to the proven resolve path. */
    private boolean seekTimelineToQueueIndex(int targetIndex,
                                              int step,
                                              long startPositionMs) {
        if (player == null) return false;
        try {
            final JSONObject entry;
            final int playableIndex;
            synchronized (sNativeQueueLock) {
                playableIndex = findPlayableIndexLocked(targetIndex, step);
                if (playableIndex < 0) return false;
                entry = copyQueueEntry(sNativeQueue.get(playableIndex));
            }
            // #5: bump the advance generation only AFTER the
            // timeline apply succeeds. Bumping first discarded
            // the caller's fallback resolve (playQueueEntryAt
            // captured the pre-bump gen) as stale when apply
            // failed — the tap then landed nowhere.
            if (!applyTimeline("seek", playableIndex,
                    startPositionMs, true)) {
                return false;
            }
            sNativeAdvanceGen.incrementAndGet();
            // Explicit seek even when already on the target (repeat
            // wrap to the same entry / resume position).
            if (player.getPlaybackState() == Player.STATE_IDLE) {
                player.prepare();
            }
            ensureCardPosted("timeline seek landing");
            player.seekTo(playableIndex, Math.max(0, startPositionMs));
            player.play();
            sPlayLandingGen.incrementAndGet();
            clearPendingAdvance();
            clearOptimisticCard();
            clearWebEngineMode("timeline seek");
            sNativePlaying = true;
            synchronized (sNativeQueueLock) {
                sNativeQueueIndex = playableIndex;
                persistNativeQueueLocked(getApplicationContext());
            }
            sLastAdvanceIndex = playableIndex;
            sLastAdvanceVideoId = entry.optString("videoId", "");
            sLastAdvanceInstanceId = entry.optString("instanceId", "");
            sLastAdvanceAtMs = System.currentTimeMillis();
            if (sRefillOriginFirstNewIndex >= 0
                    && playableIndex >= sRefillOriginFirstNewIndex) {
                sRefillOriginSeedIndex = -1;
                sRefillOriginFirstNewIndex = -1;
            }
            sCurrentVideoId = entry.optString("videoId", "");
            persistPlaybackIntent(true, true, startPositionMs);
            updateCustomLayout(true);
            DiagnosticsLog.log("ENGINE", "timeline seek "
                    + (step > 0 ? "NEXT" : step < 0 ? "PREV" : "PLAY")
                    + " \"" + entry.optString("title", "")
                    + "\" index=" + playableIndex);
            notifyTrackChangedIfNoController(entry, playableIndex);
            scheduleQueueNeighbourPrefetch(playableIndex, step);
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "timeline seek failed: " + t);
            return false;
        }
    }

    /** Synchronous resolve for the Timeline data-source resolver.
     *  Runs on the ExoPlayer loader thread (resolveDataSpec is
     *  allowed to block); the resolveQueueStream callback always
     *  lands on the main thread, so the latch cannot deadlock
     *  unless this is called FROM the main thread — guarded.
     *  One fresh retry mirrors onAdvanceResolved. */
    /** Gemini 2026-12-24 silent refresh: sirf m4a (precache
     *  format, non-urgent extraction bhi m4a prefer karta hai —
     *  format mix ka khatra nahi). Opus cap 2m pehle se tight
     *  hai aur fresh opus ki guarantee nahi, isliye opus chhoda.
     *  Fresh result tabhi cache me jata hai jab wo maujooda
     *  entry se naya ho aur m4a hi ho; fail par purana link
     *  waisa hi rehta hai (403 retry chain peeche hai hi). */
    private void maybeSilentLinkRefresh(
            String videoId,
            FluteStreamResolver.Cache.Entry cached) {
        try {
            if (cached == null
                    || !"m4a".equals(cached.formatClass)) return;
            long ageMs = System.currentTimeMillis()
                    - cached.fetchedAtMs;
            // Data audit 2026-12-24: 75s -> 240s. m4a link 5m
            // (urgent cap) valid rehta hai; 75s par mint karna
            // har gaane me ek bekaar extraction tha. 240s par
            // bhi span-boundary se pehle fresh link cache me
            // aa jata hai, aur 403 retry chain peeche hai hi.
            if (ageMs < 240_000L) return;
            if (isOfflineNow()) return;
            // 2026-12-25 next-data audit: refresh landing par
            // turant daudta tha; 35-62s me skip hue gaano par
            // extraction barbaad (log 14:37/14:41). Ab 60s
            // defer: gaana asal me chale tabhi mint, skip par
            // timer generation/current check se mar jata hai.
            // Link ghanton valid rehta hai, 403 chain peeche hai.
            if (pendingSilentRefresh != null) {
                mainHandler.removeCallbacks(pendingSilentRefresh);
            }
            final String refreshVideoId = videoId;
            final FluteStreamResolver.Cache.Entry refreshCached = cached;
            pendingSilentRefresh = () -> {
                pendingSilentRefresh = null;
                try {
                    MediaItem cur = player != null
                            ? player.getCurrentMediaItem() : null;
                    if (cur == null || cur.mediaId == null
                            || !refreshVideoId.equals(
                                    videoIdOf(cur.mediaId))) return;
                    if (player == null || !player.getPlayWhenReady()) return;
                    maybeSilentLinkRefreshNow(refreshVideoId, refreshCached);
                } catch (Throwable ignored) {}
            };
            mainHandler.postDelayed(pendingSilentRefresh, 60_000L);
            return;
        } catch (Throwable ignored) {
        }
    }

    private void maybeSilentLinkRefreshNow(
            String videoId,
            FluteStreamResolver.Cache.Entry cached) {
        try {
            if (cached == null
                    || !"m4a".equals(cached.formatClass)) return;
            long ageMs = System.currentTimeMillis()
                    - cached.fetchedAtMs;
            if (ageMs < 240_000L) return;
            if (isOfflineNow()) return;
            // Format-flip jod: disk spans opus ke hon to m4a
            // refresh link playback guard se opus spans evict
            // karwata, aur resolver ab recorded opus prefer
            // karta hai isliye mint opus laakar neeche m4a
            // check par girta — dono haal me extraction barbaad.
            // Opus-spans gaane ka link urgent extraction (opus
            // prefer) se hi taza hoga.
            try {
                String recorded = FluteAudioCache.recordedHeadFormat(
                        getApplicationContext(), videoId);
                if ("opus".equals(recorded) && FluteAudioCache
                        .hasSpansOrColdCache(
                                getApplicationContext(), videoId)) {
                    return;
                }
            } catch (Throwable ignored) {
            }
            long now = System.currentTimeMillis();
            Long last = sSilentRefreshAtMs.get(videoId);
            if (last != null && now - last < 90_000L) return;
            // Dedupe sach me 90s (2026-12-24 link native): pehle
            // callback entry hata deta tha, fail mint har span-
            // open par dobara daud sakta tha. Ab timestamp rehta
            // hai; purani entries yahin prune, map capped.
            sSilentRefreshAtMs.entrySet()
                    .removeIf(e -> now - e.getValue() >= 90_000L);
            while (sSilentRefreshAtMs.size() >= 64) {
                String oldestKey = null;
                long oldestAt = Long.MAX_VALUE;
                for (java.util.Map.Entry<String, Long> e
                        : sSilentRefreshAtMs.entrySet()) {
                    if (e.getValue() < oldestAt) {
                        oldestAt = e.getValue();
                        oldestKey = e.getKey();
                    }
                }
                if (oldestKey == null) break;
                sSilentRefreshAtMs.remove(oldestKey);
            }
            sSilentRefreshAtMs.put(videoId, now);
            DiagnosticsLog.log("RECONNECT",
                    "silent link refresh shuru \"" + videoId
                            + "\" linkAge=" + (ageMs / 1000) + "s");
            FluteStreamResolver.extractAudioSpeculative(videoId,
                    result -> {
                        // Timestamp NAHI hat-ta: 90s dedupe success/
                        // fail dono par lagta hai (upar prune/cap).
                        try {
                            if (result == null || result.url == null
                                    || result.url.isEmpty()) return;
                            if (!"m4a".equals(result.formatClass)) {
                                return;
                            }
                            FluteStreamResolver.Cache.Entry cur =
                                    FluteStreamResolver.Cache
                                            .peek(videoId);
                            if (cur != null
                                    && cur.fetchedAtMs
                                            >= result.mintedAtMs
                                    && result.mintedAtMs > 0) {
                                return;
                            }
                            FluteStreamResolver.Cache.putResult(
                                    videoId, result);
                            DiagnosticsLog.log("RECONNECT",
                                    "silent link refresh ready \""
                                            + videoId
                                            + "\" fresh m4a link cache me");
                        } catch (Throwable ignored) {
                        }
                    });
        } catch (Throwable ignored) {
        }
    }

    private FluteStreamResolver.AudioResult resolveQueueStreamSync(
            String videoId) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IOException(
                    "timeline resolver called on main thread");
        }

        // V5 cache-first fast path (GPT V5, integrated 2026-12-21):
        // the timeline resolver runs on a Media3 loader thread. Do not
        // route a cache hit through resolveQueueStream() because that
        // method posts its callback to the Android main thread; waiting
        // on that callback adds an avoidable loader-thread round trip.
        // A fully downloaded entry is checked first, then the fresh
        // in-memory URL entry (Cache.get is expiry-guarded). Both
        // retain the same videoId cache key used below. Cache misses
        // keep the existing async resolver + force-fresh retry.
        FluteStreamResolver.AudioResult result = null;
        String offlineUrl = downloadedUrl(videoId);
        if (offlineUrl != null && !offlineUrl.isEmpty()) {
            result = new FluteStreamResolver.AudioResult();
            result.url = offlineUrl;
            result.userAgent = currentUserAgent;
            result.source = "download-cache";
            DiagnosticsLog.log("ENGINE",
                    "timeline direct download-cache hit for \""
                            + videoId + "\"");
        } else {
            // Audit batch B: urgent max-age here too — this is
            // the timeline Next/auto-advance open, the exact
            // path that gambled on aged links. An aged entry
            // stays for the peek() last-resort fallback inside
            // resolveQueueStream when fresh extraction fails.
            FluteStreamResolver.Cache.Entry cached =
                    FluteStreamResolver.Cache.getForUrgent(videoId);
            if (cached != null) {
                result = new FluteStreamResolver.AudioResult();
                result.url = cached.url;
                result.bitrate = cached.bitrate;
                result.mimeType = cached.mimeType;
                result.formatName = cached.formatName;
                result.formatClass = cached.formatClass;
                result.itag = cached.itag;
                result.durationSec = cached.durationSec;
                result.mintedAtMs = cached.fetchedAtMs;
                result.userAgent = cached.userAgent;
                result.source = cached.source;
                DiagnosticsLog.log("ENGINE",
                        "timeline direct URL-cache hit for \""
                                + videoId + "\"");
                maybeSilentLinkRefresh(videoId, cached);
            }
        }
        if ((result == null || result.url == null
                || result.url.isEmpty()) && isOfflineNow()) {
            // Timeline Next/auto-advance open, provably offline:
            // aged/precached head first, else fail fast (the
            // advance park owns the no-cache case).
            result = offlineServeResult(videoId);
            if (result == null) {
                throw new IOException("offline-no-cache for " + videoId);
            }
        }
        if (result == null || result.url == null
                || result.url.isEmpty()) {
            result = resolveQueueStreamOnce(videoId, false);
        }
        if (result == null || result.url == null
                || result.url.isEmpty()) {
            // Audit batch B (rapid Next): a SUPERSEDED resolve
            // must not force-fresh retry. The retry is an urgent
            // extraction for this now-stale song, and urgent
            // extraction cancels stale requests for OTHER songs
            // — i.e. it cancelled the final song the user
            // actually landed on. Cancelled/promoted/destroyed
            // results fail this open immediately; ExoPlayer
            // abandons the stale period on its own.
            String err = result != null && result.error != null
                    ? result.error : "";
            if (err.contains("offline-no-cache")) {
                throw new IOException(
                        "offline-no-cache for " + videoId);
            }
            if (err.contains("superseded")
                    || err.contains("promoted to urgent")
                    || err.contains("service destroyed")) {
                DiagnosticsLog.log("ENGINE",
                        "timeline resolve superseded for \"" + videoId
                        + "\" — no force-fresh retry");
                throw new IOException(
                        "timeline resolve superseded for " + videoId);
            }
            result = resolveQueueStreamOnce(videoId, true);
        }
        if (result != null && result.url != null
                && !result.url.isEmpty()
                && FluteStreamResolver.isFormatDeadForVideo(
                        videoId, result.formatClass)) {
            swapResultToLiveAlternate(videoId, result,
                    "timeline resolver");
        }
        if (result == null || result.url == null
                || result.url.isEmpty()) {
            throw new IOException("timeline resolve failed for "
                    + videoId + (result != null && result.error != null
                            ? ": " + result.error : ""));
        }
        return result;
    }

    private FluteStreamResolver.AudioResult resolveQueueStreamOnce(
            String videoId, boolean forceFresh) throws IOException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<FluteStreamResolver.AudioResult> ref =
                new AtomicReference<>();
        FluteStreamResolver.AudioCallback cb = result -> {
            ref.set(result);
            latch.countDown();
        };
        if (forceFresh) {
            resolveQueueStream(videoId, true, true, cb);
        } else {
            resolveQueueStream(videoId, cb);
        }
        try {
            if (!latch.await(25, TimeUnit.SECONDS)) {
                throw new IOException(
                        "timeline resolve timeout for " + videoId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(
                    "timeline resolve interrupted for " + videoId);
        }
        return ref.get();
    }

    private static Map<String, String> headersWithUa(
            DataSpec spec, String userAgent) {
        Map<String, String> headers = new HashMap<>();
        if (spec.httpRequestHeaders != null) {
            headers.putAll(spec.httpRequestHeaders);
        }
        headers.put("User-Agent",
                userAgent != null && !userAgent.isEmpty()
                        ? userAgent : DEFAULT_UA);
        return headers;
    }

    /** ResolvingDataSource resolver: flute-queue:// URIs become
     *  real stream URLs with the fetch UA in the request headers
     *  (the Timeline HTTP factory sets no factory UA, because
     *  DefaultHttpDataSource applies the factory UA AFTER the
     *  DataSpec headers and would override the per-track UA).
     *  Direct URLs pass through with the current UA header, so
     *  ACTION_PLAY items keep today's behaviour. Position /
     *  length / flags / customData are preserved via buildUpon;
     *  the cache key is pinned to the bare videoId. */
    private DataSpec resolveTimelineDataSpec(DataSpec spec)
            throws IOException {
        String uri = spec.uri == null ? "" : spec.uri.toString();
        String[] parsed = FluteQueueTimeline.parseResolverUri(uri);
        if (parsed == null) {
            return spec.buildUpon()
                    .setHttpRequestHeaders(
                            headersWithUa(spec, currentUserAgent))
                    .build();
        }
        String videoId = parsed[0];
        String instanceId = parsed[1];
        if (videoId.isEmpty()) {
            throw new IOException(
                    "flute queue placeholder has no stream");
        }
        FluteStreamResolver.AudioResult result =
                resolveQueueStreamSync(videoId);
        // 403 diagnostic (2026-12-21, Claude patch 6): src/ua/c/pot
        // of the exact stream ExoPlayer is about to fetch — never
        // signature/ip. Deduped per identical stream (see field).
        try {
            android.net.Uri u = Uri.parse(result.url);
            String ua = uaOf(result);
            String diag = "stream resolved \"" + videoId
                    + "\" src=" + (result.source == null || result.source.isEmpty()
                            ? "InnerTube" : result.source)
                    + " ua=" + (ua.startsWith("Mozilla") ? "chrome"
                            : ua.split("/")[0])
                    + " c=" + u.getQueryParameter("c")
                    + " pot=" + (u.getQueryParameter("pot") == null ? "no" : "yes")
                    + " itag=" + result.itag;
            String sig = diag + "#" + (result.url == null ? 0
                    : result.url.hashCode());
            if (!sig.equals(sResolvedDiagByVideoId.put(videoId, sig))) {
                if (sResolvedDiagByVideoId.size() > 256) {
                    int evict = 64;
                    java.util.Iterator<String> it =
                            sResolvedDiagByVideoId.keySet().iterator();
                    while (evict > 0 && it.hasNext()) {
                        if (!videoId.equals(it.next())) {
                            it.remove(); evict--;
                        }
                    }
                }
                DiagnosticsLog.log("ENGINE", diag);
            }
        } catch (Throwable ignored) {}
        // Format-mix guard at actual open: cancel any precache
        // writer for this song (no longer a neighbour), then
        // evict a mismatched/unknown partial head before
        // CacheDataSource can serve mixed spans.
        cancelPrecacheFor(videoId, "playback open");
        FluteAudioCache.guardPlaybackFormat(getApplicationContext(),
                videoId, result.url, result.formatClass);
        String mediaId = instanceId.isEmpty()
                ? videoId : videoId + "#" + instanceId;
        putUa(mediaId, uaOf(result));
        if (result.formatClass != null && !result.formatClass.isEmpty()) {
            putResolvedFormat(mediaId, result.formatClass);
        }
        return spec.buildUpon()
                .setUri(Uri.parse(
                        FluteStreamResolver.withRangeParam(result.url)))
                .setKey(videoId)
                .setHttpRequestHeaders(
                        headersWithUa(spec, uaOf(result)))
                .build();
    }

    /** Report a native advance to the web only when
     *  the MediaController is disconnected. When it is connected its
     *  onMediaMetadataChanged already reports the move, and firing
     *  here too would double-deliver TrackChanged (and double-count
     *  the play for the web's auto-cache counter). Same guard as the
     *  transition backstop in playbackStateListener. */
    private void notifyTrackChangedIfNoController(JSONObject entry, int queueIndex) {
        try {
            if (MainActivity.isControllerConnected()) return;
            MainActivity a = MainActivity.getCurrent();
            if (a == null) return;
            String vid = entry.optString("videoId", "");
            String inst = entry.optString("instanceId", "");
            // Item 7: single delivery vs controller/backstop race.
            if (!claimTrackChangedDelivery(
                    inst.isEmpty() ? vid : vid + "#" + inst)) return;
            DiagnosticsLog.log("STATE", "native advance TrackChanged -> web " + vid
                    + " (no controller)");
            a.callJs("window.__fluteNativeTrackChanged && window.__fluteNativeTrackChanged('"
                    + vid + "', '" + inst + "', " + queueIndex + ")");
        } catch (Throwable ignored) {
        }
    }

    /** Manual Next/Prev bridge into the native queue. Validate the exact
     *  queue instance, then let the native timeline/resolver handle both
     *  already-buffered items and unresolved placeholders. Main thread only. */
    public static boolean seekToQueueIndexIfQueued(int queueIndex,
                                                   String instanceId,
                                                   int step) {
        try {
            FlutePlaybackService s = sInstance;
            if (s == null) return false;
            // The native queue is authoritative. Do not require the target
            // to already be a resolved MediaItem in ExoPlayer's current
            // window: timeline entries may intentionally be flute-queue://
            // placeholders, and rejecting those forced WebView to resolve
            // and replay the song. Validate identity against the native queue,
            // then let the service's native resolver prepare the target.
            synchronized (sNativeQueueLock) {
                if (queueIndex < 0 || queueIndex >= sNativeQueue.size()) {
                    DiagnosticsLog.log("ENGINE", "native bridge advance miss: queue index "
                            + queueIndex + " outside native queue count="
                            + sNativeQueue.size());
                    return false;
                }
                JSONObject entry = sNativeQueue.get(queueIndex);
                if (entry == null) {
                    DiagnosticsLog.log("ENGINE", "native bridge advance miss: empty queue entry "
                            + queueIndex);
                    return false;
                }
                // GPT audit: id-less selected entry reject hota tha
                // — advanceToQueueIndex placeholder hold+urgent
                // match karta hai, wahi raasta do.
                String actualInstance = entry.optString("instanceId", "");
                if (instanceId != null && !instanceId.isEmpty()
                        && !instanceId.equals(actualInstance)) {
                    DiagnosticsLog.log("ENGINE", "native bridge advance miss: instance mismatch at "
                            + queueIndex);
                    return false;
                }
            }
            // Main-thread caller (FluteBridge). This path resolves through
            // FluteStreamResolver/Media3 inside the native service if the
            // target is not already buffered; no JS resolve-and-play fallback
            // is needed merely because the timeline item is a placeholder.
            s.setUserPaused(false, "web bridge advance explicit");
            s.advanceToQueueIndex(queueIndex, step < 0 ? -1 : +1);
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "native bridge advance failed: " + t);
            return false;
        }
    }

    /**
     * v1.9.12: what the native player is doing RIGHT NOW — the boot
     * re-sync asks the service (which may have outlived the WebView
     * reload) for its current track + position instead of the web
     * guessing. MUST be called on the main thread (ExoPlayer verifies
     * the application thread). Returns null when there is no player
     * or no current item. The JSON shape matches what the web's
     * requestNativeState expects.
     */
    public static org.json.JSONObject getCurrentStateJson() {
        try {
            FlutePlaybackService s = sInstance;
            if (s != null && s.player != null && !sWebEngineActive) {
                MediaItem item = s.player.getCurrentMediaItem();
                if (item != null) {
                    org.json.JSONObject out = new org.json.JSONObject();
                    out.put("playing", s.player.isPlaying());
                    // v1.9.46: truthful loaded flag — an ENDED/IDLE
                    // player holding a stale item cannot resume().
                    int pbState = s.player.getPlaybackState();
                    out.put("loaded", pbState != Player.STATE_ENDED
                            && pbState != Player.STATE_IDLE);
                    out.put("videoId", videoIdOf(item.mediaId));
                    // v1.8.13: the current item's queue-entry instance id, so
                    // the web boot re-sync lands on the right copy of a
                    // stacked song (empty on old items / old web calls).
                    out.put("instanceId", instanceIdOf(item.mediaId));
                    out.put("title", item.mediaMetadata != null && item.mediaMetadata.title != null
                            ? item.mediaMetadata.title.toString() : "");
                    out.put("artist", item.mediaMetadata != null && item.mediaMetadata.artist != null
                            ? item.mediaMetadata.artist.toString() : "");
                    out.put("artworkUrl", item.mediaMetadata != null && item.mediaMetadata.artworkUri != null
                            ? item.mediaMetadata.artworkUri.toString() : "");
                    long dur = s.player.getDuration();
                    out.put("durationMs", dur == androidx.media3.common.C.TIME_UNSET ? 0 : dur);
                    out.put("positionMs", s.player.getCurrentPosition());
                    // v1.8.14: the sync-back branch — the full native
                    // queue + pointer, same shape as the sync payload.
                    // The index is the queue position of the item
                    // actually playing when it is in the queue (an
                    // ACTION_PLAY that matched a queue entry aligns
                    // the stored pointer, but a play that arrived
                    // before its sync can leave the stored pointer
                    // one step behind — the playing item wins).
                    int stateIndex;
                    synchronized (sNativeQueueLock) {
                        stateIndex = indexOfQueueEntryLocked(
                                videoIdOf(item.mediaId), instanceIdOf(item.mediaId));
                        if (stateIndex < 0) stateIndex = sNativeQueueIndex;
                    }
                    out.put("queue", nativeQueueJson());
                    out.put("index", stateIndex);
                    // Stage 1 owner protocol echo: web adopts the
                    // native revision as its next sync's base.
                    out.put("queueRevision", sNativeQueueRevision);
                    out.put("queueOwnerStage", FluteQueueOwner.STAGE);
                    out.put("queueWebRevision", sQueueWebRevision);
                    // Audit Part B: let the web loading watchdog tell
                    // a user pause/Next during load (stamp) apart
                    // from a discarded extraction (no stamp) — the
                    // former must never be auto-retried over.
                    out.put("supersededAtMs", sExplicitPlaySupersededAtMs);
                    out.put("supersededReason", sExplicitPlaySupersededReason);
                    return out;
                }
            }
            // v1.8.14: no live player / item, but a synced or restored
            // queue exists (service restarted, player not rebuilt yet,
            // or playback stopped on swipe-away) — answer from the
            // queue so the web can still adopt it instead of guessing.
            // playing:false, position 0: nothing is actually sounding.
            // Only when the queue itself is empty is this still null,
            // exactly as before.
            synchronized (sNativeQueueLock) {
                if (sNativeQueue.isEmpty()) return null;
                int idx = Math.max(0, Math.min(sNativeQueueIndex, sNativeQueue.size() - 1));
                JSONObject e = sNativeQueue.get(idx);
                org.json.JSONObject out = new org.json.JSONObject();
                out.put("playing", false);
                // v1.9.46: queue-only state — nothing is loaded in
                // the player; web Play must load, not resume.
                out.put("loaded", false);
                out.put("videoId", e.optString("videoId", ""));
                out.put("instanceId", e.optString("instanceId", ""));
                out.put("title", e.optString("title", ""));
                out.put("artist", e.optString("artist", ""));
                out.put("artworkUrl", e.optString("artworkUrl", ""));
                out.put("durationMs", e.optLong("durationMs", 0));
                out.put("positionMs", 0);
                out.put("queue", nativeQueueJsonLocked());
                out.put("index", idx);
                out.put("queueRevision", sNativeQueueRevision);
                out.put("queueOwnerStage", FluteQueueOwner.STAGE);
                out.put("queueWebRevision", sQueueWebRevision);
                out.put("supersededAtMs", sExplicitPlaySupersededAtMs);
                out.put("supersededReason", sExplicitPlaySupersededReason);
                return out;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---- v1.7.7: notification tap-to-open + always-visible prev/next ----
    // Root cause (verified against Media3 1.4.1 source): the notification
    // is Media3's DefaultMediaNotificationProvider, and this session was
    // built with NO session activity (so .setContentIntent(null) -> a tap
    // on the notification body does nothing) and NO custom layout (so the
    // Next button only exists when player.getAvailableCommands() has
    // COMMAND_SEEK_TO_NEXT, which ExoPlayer only reports when a next item
    // is queued — and the queue is usually just the one current item,
    // because the web owns the queue and only pre-resolves the next track
    // after playback starts). Fix: set the session activity (opens
    // MainActivity) and publish a three-button custom layout (prev /
    // play-pause / next) with explicit compact-view indices 0/1/2, wired
    // through session commands handled here.
    // NOTE on the compact view (1.4.1 DefaultMediaNotificationProvider.
    // addNotificationActions): the moment ANY button claims a compact
    // index, the built-in prev/play/next defaults are NOT applied at all
    // — so all three buttons must be custom, or the middle slot ends up
    // empty. That is why play/pause is custom too, with its icon
    // refreshed on every isPlaying change (see layoutListener).

    private static final String CUSTOM_ACTION_PREV = "com.flute.music.ACTION_PREV";
    private static final String CUSTOM_ACTION_TOGGLE = "com.flute.music.ACTION_TOGGLE";
    private static final String CUSTOM_ACTION_NEXT = "com.flute.music.ACTION_NEXT";
    private static final String CUSTOM_ACTION_ADD = "com.flute.music.ACTION_ADD";

    // v1.7.9 — LAUNCH-CRASH FIX (2026-12-05): these MUST pass a real
    // Bundle, never null. Media3 1.4.1 SessionCommand(String, Bundle)
    // does `customExtras = new Bundle(checkNotNull(extras))`
    // (SessionCommand.java:156), and checkNotNull throws NPE when
    // MediaLibraryInfo.ASSERTIONS_ENABLED (media3-common 1.4.1,
    // MediaLibraryInfo.java:53 — compiled ON, even in release builds).
    // These are static initializers, so the NPE fired at FIRST CLASS
    // LOAD as ExceptionInInitializerError — and MainActivity.onStart
    // calls FlutePlaybackService.isNativePlaying() on EVERY launch, so
    // 1.7.8 died the instant the icon was tapped, before anything
    // rendered. A null extras looks harmless; it is a launch crash.
    private static final SessionCommand CMD_PREV =
            new SessionCommand(CUSTOM_ACTION_PREV, new Bundle());
    private static final SessionCommand CMD_TOGGLE =
            new SessionCommand(CUSTOM_ACTION_TOGGLE, new Bundle());
    private static final SessionCommand CMD_NEXT =
            new SessionCommand(CUSTOM_ACTION_NEXT, new Bundle());
    private static final SessionCommand CMD_ADD =
            new SessionCommand(CUSTOM_ACTION_ADD, new Bundle());

    private final MediaSession.Callback sessionCallback = new MediaSession.Callback() {
        @Override
        public MediaSession.ConnectionResult onConnect(
                MediaSession session, MediaSession.ControllerInfo controller) {
            // The media-notification controller only forwards a custom
            // command if it is in this controller's available session
            // commands (1.4.1 MediaNotificationManager.
            // sendCustomCommandIfCommandIsAvailable), and the custom
            // layout is filtered against those same commands — so
            // publish all three commands (plus the default session
            // commands) to every controller.
            SessionCommands commands = allSessionCommands();
            // Notification/lockscreen Next dead while Prev worked
            // (log 2026-12-16 14:02-14:20, repeat-two: Prev taps
            // logged, no Next tap ever arrived). The shade card's
            // custom Next is ours and always wired, but the SYSTEM
            // lockscreen / media-center controls do not use the
            // notification actions — they gate Next/Prev on the
            // session's available PLAYER commands (legacy
            // PlaybackState ACTION_SKIP_TO_NEXT is derived from
            // them). ExoPlayer only reports COMMAND_SEEK_TO_NEXT
            // when a next item sits in its [prev, current, next,
            // next2] window, while COMMAND_SEEK_TO_PREVIOUS is
            // reported for any seekable timeline — so under
            // repeat-two / a one-item window the system disabled
            // Next and the tap never reached any handler, while
            // Prev always arrived. The authoritative queue lives
            // here, not in the window, and onPlayerCommandRequest
            // already redirects every seek-next/prev (repeat-two
            // double-tap, repeat-one restart, repeat-all wrap,
            // native-queue advance) — so always publish both.
            Player.Commands playerCommands = augmentedPlayerCommands(
                    player != null ? player.getAvailableCommands() : null);
            return new MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(commands)
                    .setAvailablePlayerCommands(playerCommands)
                    .setCustomLayout(buildCustomLayout(showPauseIcon()))
                    .build();
        }

        // Playback resumption (disconnect audit): the manifest
        // MediaButtonReceiver requires this — without it a
        // headphone/Bluetooth Play after the process was killed
        // (long pause, OEM kill) started the service with an empty
        // player, nothing played, and the foreground-service start
        // deadline could crash the app. Resolve the persisted
        // queue entry (download cache first, else extraction) and
        // hand Media3 the item at the persisted position; it
        // prepares + plays and posts the exact card. The
        // resurrection placeholder covers the extraction window.
        @Override
        public ListenableFuture<MediaSession.MediaItemsWithStartPosition>
                onPlaybackResumption(MediaSession session,
                                     MediaSession.ControllerInfo controller) {
            SettableFuture<MediaSession.MediaItemsWithStartPosition> future =
                    SettableFuture.create();
            try {
                final JSONObject entry;
                final int idx;
                synchronized (sNativeQueueLock) {
                    int found = findPlayableIndexLocked(sNativeQueueIndex, +1);
                    if (found < 0) {
                        found = findPlayableIndexLocked(sNativeQueueIndex, -1);
                    }
                    idx = found;
                    entry = idx >= 0
                            ? copyQueueEntry(sNativeQueue.get(idx)) : null;
                }
                if (entry == null) {
                    // Same foreground-start deadline as the gated
                    // path below: meet it, then clean up + stop.
                    promoteResurrectionForeground(true);
                    mainHandler.removeCallbacks(resurrectionCleanupRunnable);
                    mainHandler.postDelayed(resurrectionCleanupRunnable, 4000);
                    future.setException(new UnsupportedOperationException(
                            "no queue entry to resume"));
                    return future;
                }
                // Audit fix: the queue outlives a swipe-away / hard
                // stop (only the persisted intent is cleared), so
                // resuming on queue presence alone resurrected
                // playback after recents-swipe — the one exit that
                // must end controls — and hijacked headphone Play
                // from KeepAlive (downloaded/YT) mode. Gate on the
                // intent, like restoreAfterRestartIfNeeded. The
                // transient placeholder still satisfies the
                // startForegroundService deadline; cleanup removes
                // it and stops this service seconds later.
                if (sWebEngineActive || persistedWebEngineActive()) {
                    // Web engine owns the card; headphone Play is
                    // routed to the web by the session callback.
                    // Do not schedule resurrection cleanup — it
                    // would stop the unified foreground service.
                    if (!sWebEngineActive) restorePersistedWebEngineCard();
                    schedulePausedForegroundHold(true);
                    DiagnosticsLog.log("NOTIF",
                            "playback resumption refused — unified web engine owns card");
                    future.setException(new UnsupportedOperationException(
                            "web engine owns playback"));
                    return future;
                }
                if (!sNativePlaying && !persistedNativeActive()) {
                    promoteResurrectionForeground(true);
                    mainHandler.removeCallbacks(resurrectionCleanupRunnable);
                    mainHandler.postDelayed(resurrectionCleanupRunnable, 4000);
                    DiagnosticsLog.log("NOTIF",
                            "playback resumption refused — native not active (swipe-away/hard stop/web engine)");
                    future.setException(new UnsupportedOperationException(
                            "native playback not active"));
                    return future;
                }
                // Audit 2027-01-02 (08): resumption ek explicit
                // play hai (headphone/system Play) par latch clear
                // nahi hota tha. Pause ke 10min baad process kill,
                // fir headphone Play: gaana bajta, par persisted
                // latch+expiry ON rehte — heartbeat ka
                // checkPausedCardExpiry pause-enforce + card
                // cancel + stopSelf kar deta, gaana beech me
                // ruk jata. Baaki explicit play raaste
                // (ACTION_PLAY/toggle/SessionPlayer.play) latch
                // clear karte hain; ye bhi karega.
                setUserPaused(false, "playback resumption explicit");
                sNativePlaying = true;
                promoteResurrectionForeground();
                final String videoId = entry.optString("videoId", "");
                DiagnosticsLog.log("NOTIF",
                        "playback resumption requested — index " + idx);
                resolveQueueStream(videoId, result -> {
                    try {
                        if (result == null || result.url == null
                                || result.url.isEmpty()) {
                            future.setException(new IllegalStateException(
                                    "resumption resolve failed"));
                            return;
                        }
                        MediaItem item = toMediaItem(result.url, entry, uaOf(result));
                        if (item == null) {
                            future.setException(new IllegalStateException(
                                    "resumption item build failed"));
                            return;
                        }
                        synchronized (sNativeQueueLock) {
                            sNativeQueueIndex = idx;
                            persistNativeQueueLocked(getApplicationContext());
                        }
                        sCurrentVideoId = videoId;
                        currentUserAgent = uaOf(result);
                        clearWebEngineMode("native playback resumption");
                        sNativePlaying = true;
                        future.set(new MediaSession.MediaItemsWithStartPosition(
                                Collections.singletonList(item), 0,
                                persistedPositionMs()));
                    } catch (Throwable t) {
                        future.setException(t);
                    }
                });
            } catch (Throwable t) {
                future.setException(t);
            }
            return future;
        }

        @Override
        public ListenableFuture<SessionResult> onCustomCommand(
                MediaSession session, MediaSession.ControllerInfo controller,
                SessionCommand customCommand, Bundle args) {
            String action = customCommand.customAction;
            DiagnosticsLog.log("NOTIF", "custom command received: " + action
                    + " " + DiagnosticsLog.clickSurface(FlutePlaybackService.this));
            if (CUSTOM_ACTION_NEXT.equals(action)) {
                onNotificationNext();
            } else if (CUSTOM_ACTION_PREV.equals(action)) {
                onNotificationPrev();
            } else if (CUSTOM_ACTION_TOGGLE.equals(action)) {
                onNotificationToggle();
            } else if (CUSTOM_ACTION_ADD.equals(action)) {
                onNotificationAdd();
            } else {
                return Futures.immediateFuture(
                        new SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED));
            }
            return Futures.immediateFuture(
                    new SessionResult(SessionResult.RESULT_SUCCESS));
        }

        // v1.9.18: headset / Bluetooth / external-controller Next under
        // repeat-one must RESTART too. There is NO
        // MediaSession.Callback.onSkipToNext in Media3 1.4.1 — a skip
        // arrives as a PLAYER command instead: MediaSessionStub.
        // seekToNextForControllerInfo queues COMMAND_SEEK_TO_NEXT
        // (headset KEYCODE_MEDIA_NEXT, incl. double-tap-play/pause
        // rewritten to NEXT, MediaSessionImpl.applyMediaButtonKeyEvent)
        // and MediaSessionLegacyStub.onSkipToNext queues
        // COMMAND_SEEK_TO_NEXT(_MEDIA_ITEM). Both go through
        // MediaSessionStub.queueSessionTaskWithPlayerCommandForControllerInfo,
        // which consults this callback and SKIPS the command when the
        // result is not RESULT_SUCCESS — so restart here and deny the
        // advance, and the player never moves on. The method is
        // @Deprecated in 1.4.1 (MediaSession.java:1364) because the
        // non-deprecated alternatives can only allow/deny a command,
        // never redirect one — redirecting is exactly what this needs,
        // hence the suppression. The notification/lockscreen Next
        // never reaches here (custom command -> onNotificationNext)
        // and the web's gapless advance calls player.seekToNextMediaItem
        // directly, not through the session — both unaffected.
        @Override
        @SuppressWarnings("deprecation")
        public int onPlayerCommandRequest(
                MediaSession session, MediaSession.ControllerInfo controller,
                int playerCommand) {
            // Unified web-engine mode: the session/card are the
            // native ones, but the web queue owns the audio
            // (YT fallback/downloaded). Intercept before the
            // paused ExoPlayer item can act, route to the web,
            // and deny the player command so exactly one advance
            // happens. Web Next tries native first; when native
            // lands it clears web mode on this same card.
            if (sWebEngineActive) {
                if (playerCommand == Player.COMMAND_SEEK_TO_NEXT
                        || playerCommand
                                == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
                    DiagnosticsLog.log("NOTIF",
                            "session next click (headphone/system) "
                            + DiagnosticsLog.clickSurface(
                                    FlutePlaybackService.this));
                    routeWebTransport("next");
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
                if (playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS
                        || playerCommand
                                == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) {
                    DiagnosticsLog.log("NOTIF",
                            "session prev click (headphone/system) "
                            + DiagnosticsLog.clickSurface(
                                    FlutePlaybackService.this));
                    routeWebTransport("prev");
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
                if (playerCommand == Player.COMMAND_PLAY_PAUSE) {
                    DiagnosticsLog.log("NOTIF",
                            "session play/pause click (headphone/system) "
                            + DiagnosticsLog.clickSurface(
                                    FlutePlaybackService.this));
                    routeWebTransport("toggle");
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
                if (playerCommand == Player.COMMAND_STOP) {
                    DiagnosticsLog.log("NOTIF",
                            "session stop click (headphone/system) "
                            + DiagnosticsLog.clickSurface(
                                    FlutePlaybackService.this));
                    if (sWebEnginePlaying) routeWebTransport("toggle");
                    else {
                        setWebEnginePlaying(false, true);
                        schedulePausedForegroundHold(true);
                    }
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
            }
            // Audit fix: transport command into an EMPTY player
            // while native is not the active engine (recents
            // swipe-away / hard stop cleared the persisted intent,
            // or KeepAlive owns playback) must not resurrect the
            // persisted queue — headphone Next after swipe-away
            // restarted the service via the manifest receiver and
            // advanceToQueueIndex played. A loaded item (paused
            // card, sleep timer) is untouched: sNativePlaying /
            // the item itself proves native owns playback.
            if ((playerCommand == Player.COMMAND_SEEK_TO_NEXT
                    || playerCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
                    || playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS
                    || playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
                    || playerCommand == Player.COMMAND_PLAY_PAUSE)
                    && (player == null || player.getCurrentMediaItem() == null)
                    && !sNativePlaying && !persistedNativeActive()) {
                DiagnosticsLog.log("NOTIF",
                        "session transport refused — native not active, empty player");
                return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
            }
            // Audit fix (item 9): headset/Bluetooth/system-card
            // pause or stop cancels a pending advance load, same
            // as the notification toggle / ACTION_PAUSE. The
            // command itself is allowed through unchanged.
            if (playerCommand == Player.COMMAND_STOP) {
                DiagnosticsLog.log("NOTIF", "session stop click (headphone/system) "
                        + DiagnosticsLog.clickSurface(FlutePlaybackService.this));
                // Never-off rule: a system/controller stop (swiped
                // card, headset stop) pauses; it does not end the
                // session. Deny the command so ExoPlayer never
                // reaches STATE_IDLE with an empty timeline.
                setUserPaused(true, "session stop");
                cancelPendingLoad("session stop -> pause");
                if (player != null) player.pause();
                persistPlaybackIntentFromPlayer();
                // A swipe-dismiss while already paused fires no
                // player event, so nothing re-posts the card and
                // Media3 has demoted the service — re-post + hold.
                schedulePausedForegroundHold(true);
                return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
            }
            if (playerCommand == Player.COMMAND_PLAY_PAUSE && player != null) {
                DiagnosticsLog.log("NOTIF", "session play/pause click (headphone/system) "
                        + DiagnosticsLog.clickSurface(FlutePlaybackService.this));
                // Exactly ONE toggle, owned here, command denied.
                // The old shape manually paused (playWhenReady /
                // pending advance) and then returned RESULT_SUCCESS,
                // which let Media3 execute COMMAND_PLAY_PAUSE on
                // top — evaluated AFTER the manual pause, so it
                // played again: PAUSED->PLAYING flap, pause never
                // stuck, log read "click kaam nahi kiya"
                // (2026-12-22 13:54/13:56). onNotificationToggle
                // already owns every state this branch used to
                // special-case: ENDED restart, IDLE/nothing-loaded
                // reload, error-retry flip, pending-advance pause,
                // buffering pause (playWhenReady), resume +
                // neighbour prefetch. Denying the command after
                // handling it is the same exactly-one pattern as
                // session Next/Prev/Stop above.
                onNotificationToggle();
                return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
            }
            if (playerCommand == Player.COMMAND_SEEK_TO_NEXT
                    || playerCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
                DiagnosticsLog.log("NOTIF", "session next click (headphone/system) "
                        + DiagnosticsLog.clickSurface(FlutePlaybackService.this));
                // v1.8.33 Repeat 2: headset/system-card Next gets
                // the same double-tap rule as the notification.
                if (sRepeatTwo) {
                    if (repeat2DoubleTap(true)) repeat2AdvanceNext("session next");
                    else restartCurrentForRepeat("session next");
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
                if (sRepeatMode == Player.REPEAT_MODE_ONE) {
                    restartCurrentForRepeat("session next");
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
                // v1.8.14: headset / Bluetooth / external-controller
                // Next — route through the authoritative native queue
                // when one is synced (deny the command so ExoPlayer
                // does NOT also move inside its [prev, current, next]
                // window — one advance, natively). With no synced
                // queue the command is allowed through, keeping the
                // old window behaviour for unsynced playback.
                if (sNativeQueueSynced) {
                    int target;
                    boolean refillAtEnd = false;
                    synchronized (sNativeQueueLock) {
                        // v1.8.14 fix: next PLAYABLE entry — placeholders skipped.
                        target = findPlayableIndexLocked(sNativeQueueIndex + 1, +1);
                        if (target < 0 && sRepeatAll
                                && (countPlayableLocked() > 1 || sQueueIsPlaylist)) {
                            // v1.8.26: session Next (system media card /
                            // headset) never wrapped under repeat-all —
                            // only the custom notification buttons did
                            // (v1.8.23). At the last track Next went dead
                            // after 1-2 playlist cycles (log 2026-12-14).
                            // Audit (shuffle/repeat): only a LOOPABLE
                            // queue wraps here — a 1-song lone tap
                            // refills similar songs instead (web
                            // parity), a 1-song playlist loops itself.
                            target = findPlayableIndexLocked(0, +1);
                            if (target >= 0) {
                                DiagnosticsLog.log("NOTIF", "session next — repeat-all wrap to index " + target);
                            }
                        }
                        if (target < 0) refillAtEnd = true;
                    }
                    if (refillAtEnd) {
                        // Audit (shuffle/repeat): manual Next at the
                        // queue end refills similar songs, like the
                        // in-app Next / cover swipe / natural end —
                        // it used to be a dead tap on this surface.
                        // tryNativeRadioRefill itself refuses a
                        // loopable repeat-all queue; if no refill can
                        // start, repeat-all still wraps (1-song lone
                        // fallback) and anything else does nothing.
                        if (tryNativeRadioRefill()) {
                            DiagnosticsLog.log("NOTIF", "session next — end of native queue, radio refill");
                        } else if (sRepeatAll && wrapRepeatAll()) {
                            DiagnosticsLog.log("NOTIF", "session next — refill unavailable, repeat-all wrap");
                        } else {
                            // GPT audit: explicit Next dead click na
                            // lage — refill na mile to wahi gaana
                            // restart, asar dikhe, purity waisi hi.
                            DiagnosticsLog.log("NOTIF", "session next — queue end, refill nahi, wahi gaana restart");
                            restartCurrentForRepeat("session next queue end");
                        }
                        return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                    }
                    advanceToQueueIndex(target, +1);
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
                return SessionResult.RESULT_SUCCESS;
            }
            if (playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS
                    || playerCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) {
                DiagnosticsLog.log("NOTIF", "session prev click (headphone/system) "
                        + DiagnosticsLog.clickSurface(FlutePlaybackService.this));
                // Repeat 2 is Next-only (user 2026-12-22): session Prev normal.
                // v1.8.14: mirror of Next above — the 3s restart rule,
                // then the native queue, denied so the window never
                // moves as well. Unsynced: allow through (window).
                if (sNativeQueueSynced) {
                    try {
                        if (player != null && player.getCurrentPosition() > 3000) {
                            // Latest tap wins over a pending advance.
                            cancelPendingLoad("session prev restart");
                            // Morning hunt A: paused Prev-restart
                            // stays paused (web seekToStart parity);
                            // ENDED/playing restarts playing.
                            boolean restartPlaying = player.getPlayWhenReady()
                                    || player.getPlaybackState() == Player.STATE_ENDED;
                            if (player.getCurrentMediaItem() != null) {
                                noteErrorRetrySeek(
                                        player.getCurrentMediaItem().mediaId, 0);
                            }
                            player.seekTo(0);
                            if (restartPlaying) player.play();
                            return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                        }
                    } catch (Throwable ignored) {
                    }
                    int target;
                    synchronized (sNativeQueueLock) {
                        // v1.8.14 fix: previous PLAYABLE entry — placeholders skipped backward.
                        target = findPlayableIndexLocked(sNativeQueueIndex - 1, -1);
                        if (target < 0 && sRepeatAll) {
                            // v1.8.26: mirror of session Next wrap above.
                            target = findPlayableIndexLocked(sNativeQueue.size() - 1, -1);
                            if (target >= 0) {
                                DiagnosticsLog.log("NOTIF", "session prev — repeat-all wrap to index " + target);
                            }
                        }
                        if (target < 0) {
                            // v1.8.31: Prev at queue start (repeat off)
                            // was dead (log 2026-12-16, 3 taps, index 0).
                            // Restart the current song instead — Prev
                            // is never a dead button. Delegated so a
                            // missing live item reloads the queue
                            // entry instead of poking a dead player.
                            DiagnosticsLog.log("NOTIF", "session prev — start of queue, restarting current (repeat "
                                    + sRepeatModeName + ")");
                            // restartCurrentForRepeat synchronizes
                            // the queue lock itself; this block
                            // already holds it (reentrant), and the
                            // playQueueEntryAt path re-enters too.
                            restartCurrentForRepeat("session prev");
                            return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                        }
                    }
                    advanceToQueueIndex(target, -1);
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
                return SessionResult.RESULT_SUCCESS;
            }
            return SessionResult.RESULT_SUCCESS;
        }
    };

    /** Custom layout: prev (compact 0), play/pause (compact 1), next (compact 2).
     *  Package-private: FluteNotificationProvider builds the notification
     *  from these buttons (v1.8.1 — the session's own layout, never the
     *  controller-filtered copy). The extras indices are kept for the
     *  legacy PlaybackStateCompat path; the provider sets compact 0/1/2
     *  itself. */
    /**
     * Evening hunt 2026-12-18 Run 3: the toggle icon must match
     * what a tap DOES. onNotificationToggle keys off
     * playWhenReady, but the icon keyed off isPlaying — while
     * BUFFERING (isPlaying=false, playWhenReady=true) the card
     * showed Play and tapping it PAUSED. Show Pause whenever
     * playback is wanted and an item is loaded/loading
     * (READY/BUFFERING); Play when paused, ENDED (tap restarts)
     * or IDLE/errored (tap reloads). Design/buttons unchanged.
     */
    boolean showPauseIcon() {
        try {
            if (sWebEngineActive) return sWebEnginePlaying;
            if (player == null || !player.getPlayWhenReady()) return false;
            int state = player.getPlaybackState();
            return state == Player.STATE_READY
                    || state == Player.STATE_BUFFERING;
        } catch (Throwable ignored) {
            return false;
        }
    }

    List<CommandButton> buildCustomLayout(boolean isPlaying) {
        List<CommandButton> layout = new ArrayList<>(4);
        // v1.8.24: Spotify-style + on the left — saves the playing
        // song to Liked Songs (web toggles + toasts).
        layout.add(new CommandButton.Builder()
                .setIconResId(isNotificationHeartRed() ? R.drawable.ic_heart : R.drawable.ic_heart_outline)
                .setSessionCommand(CMD_ADD)
                .setDisplayName("Add to Liked Songs")
                .build());
        Bundle prevExtras = new Bundle();
        prevExtras.putInt(DefaultMediaNotificationProvider.COMMAND_KEY_COMPACT_VIEW_INDEX, 0);
        layout.add(new CommandButton.Builder(CommandButton.ICON_PREVIOUS)
                .setSessionCommand(CMD_PREV)
                .setDisplayName("Previous")
                .setExtras(prevExtras)
                .build());
        Bundle toggleExtras = new Bundle();
        toggleExtras.putInt(DefaultMediaNotificationProvider.COMMAND_KEY_COMPACT_VIEW_INDEX, 1);
        layout.add(new CommandButton.Builder(
                isPlaying ? CommandButton.ICON_PAUSE : CommandButton.ICON_PLAY)
                .setSessionCommand(CMD_TOGGLE)
                .setDisplayName(isPlaying ? "Pause" : "Play")
                .setExtras(toggleExtras)
                .build());
        Bundle nextExtras = new Bundle();
        nextExtras.putInt(DefaultMediaNotificationProvider.COMMAND_KEY_COMPACT_VIEW_INDEX, 2);
        layout.add(new CommandButton.Builder(CommandButton.ICON_NEXT)
                .setSessionCommand(CMD_NEXT)
                .setDisplayName("Next")
                .setExtras(nextExtras)
                .build());
        return layout;
    }

    /** v1.7.7: tap the notification body -> open the app. */
    private PendingIntent sessionActivityPendingIntent() {
        Intent openApp = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("flute_open_from", "notification-card");
        return PendingIntent.getActivity(this, 0, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Player commands with seek-next/prev always present (see
     *  onConnect — the system lockscreen gates Next on these, and
     *  ExoPlayer drops COMMAND_SEEK_TO_NEXT whenever its window has
     *  no next item, which killed lockscreen Next under repeat-two
     *  while Prev kept working). */
    private static Player.Commands augmentedPlayerCommands(
            @Nullable Player.Commands base) {
        return (base != null ? base : new Player.Commands.Builder().build())
                .buildUpon()
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_PLAY_PAUSE)
                .add(Player.COMMAND_STOP)
                .add(Player.COMMAND_GET_METADATA)
                .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                .build();
    }

    /** Session-facing player wrapper: identical to ExoPlayer except
     *  getAvailableCommands always includes seek-next/prev. This is
     *  the load-bearing half of the lockscreen-Next fix — Media3
     *  intersects every controller's available player commands with
     *  the underlying player's, so publishing COMMAND_SEEK_TO_NEXT
     *  in onConnect alone is silently intersected away whenever the
     *  ExoPlayer window has no next item. With the wrapper reporting
     *  it, the legacy PlaybackState gains ACTION_SKIP_TO_NEXT and
     *  the system lockscreen/media-center Next stays enabled; the
     *  tap then lands in onPlayerCommandRequest, which already
     *  redirects it (repeat-two double-tap / repeat-one restart /
     *  native-queue advance). Everything else delegates untouched. */
    private final class SessionPlayer extends ForwardingPlayer {
        SessionPlayer(Player player) {
            super(player);
        }

        @Override
        public Player.Commands getAvailableCommands() {
            return augmentedPlayerCommands(super.getAvailableCommands());
        }

        // Web-engine state feed: one session describes whichever
        // engine is sounding. ExoPlayer itself stays paused and
        // untouched underneath during YT/downloaded playback.
        @Override
        public MediaMetadata getMediaMetadata() {
            MediaMetadata web = webEngineMetadata();
            return web != null ? web : super.getMediaMetadata();
        }

        @Override
        public boolean isPlaying() {
            return sWebEngineActive
                    ? sWebEnginePlaying : super.isPlaying();
        }

        @Override
        public boolean getPlayWhenReady() {
            return sWebEngineActive
                    ? sWebEnginePlaying : super.getPlayWhenReady();
        }

        @Override
        public int getPlaybackState() {
            if (sWebEngineActive) return Player.STATE_READY;
            int state = super.getPlaybackState();
            if (state == Player.STATE_IDLE && errorMaskActive()) {
                return Player.STATE_BUFFERING;
            }
            return state;
        }

        @Override
        public PlaybackException getPlayerError() {
            return errorMaskActive() ? null : super.getPlayerError();
        }

        @Override
        public long getDuration() {
            if (sWebEngineActive) {
                return webEngineDurationMs > 0
                        ? webEngineDurationMs : C.TIME_UNSET;
            }
            return super.getDuration();
        }

        @Override
        public long getCurrentPosition() {
            return sWebEngineActive
                    ? webEnginePositionMs() : super.getCurrentPosition();
        }

        @Override
        public long getContentPosition() {
            return sWebEngineActive
                    ? webEnginePositionMs() : super.getContentPosition();
        }

        @Override
        public long getBufferedPosition() {
            return sWebEngineActive
                    ? webEnginePositionMs() : super.getBufferedPosition();
        }

        @Override
        public void play() {
            setUserPaused(false, "session player play explicit");
            if (sWebEngineActive) {
                if (!sWebEnginePlaying) routeWebTransport("toggle");
                return;
            }
            super.play();
        }

        @Override
        public void pause() {
            // Pocket-bug asal raasta (2026-12-28): lockscreen/
            // headphone/assistant pause yahin seedha aata hai
            // (COMMAND_PLAY_PAUSE intercept se alag) — pehle
            // recovery intent, network park, pending advance
            // zinda rehte the, fir watchdog/park-resume/advance
            // landing bina click gaana baja deta tha.
            setUserPaused(true, "session player pause");
            clearParkedForNetwork("session player pause");
            cancelPendingLoad("session player pause");
            if (sWebEngineActive) {
                if (sWebEnginePlaying) routeWebTransport("toggle");
                return;
            }
            super.pause();
        }

        @Override
        public void seekTo(long positionMs) {
            // No web seek command exists on this surface; never
            // seek the paused native item under a web card.
            if (!sWebEngineActive) super.seekTo(positionMs);
        }

        @Override
        public void seekTo(int mediaItemIndex, long positionMs) {
            if (!sWebEngineActive) {
                super.seekTo(mediaItemIndex, positionMs);
            }
        }

        /** A controller/system STOP (notification delete/cancel
         *  intent, headset stop) must never kill the session while
         *  the app runs — pause instead, card stays. */
        @Override
        public void stop() {
            setUserPaused(true, "session player stop");
            if (sWebEngineActive) {
                if (sWebEnginePlaying) routeWebTransport("toggle");
                else setWebEnginePlaying(false, true);
                schedulePausedForegroundHold(true);
                return;
            }
            pause();
            persistPlaybackIntentFromPlayer();
            schedulePausedForegroundHold(true);
        }
    }

    private static SessionCommands allSessionCommands() {
        return MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(CMD_PREV)
                .add(CMD_TOGGLE)
                .add(CMD_NEXT)
                .add(CMD_ADD)
                .build();
    }

    /** Keeps the custom play/pause icon in step with the player, and
     *  re-publishes the augmented player commands whenever ExoPlayer
     *  changes its own set (timeline edit/empty) — otherwise the
     *  session would push the raw set to controllers and the system
     *  lockscreen would disable Next again mid-song. */
    private final Player.Listener layoutListener = new Player.Listener() {
        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            syncWifiLock("isPlaying=" + isPlaying);
            // Data-usage ginti: pehla gaana (PLAYLIST_CHANGED
            // transition) yahan gina jata hai; wahi gaana resume
            // dobara nahi (dedupe DataUsage me).
            if (isPlaying && !sWebEngineActive && player != null) {
                try {
                    MediaItem cur = player.getCurrentMediaItem();
                    if (cur != null && cur.mediaId != null
                            && !cur.mediaId.isEmpty()
                            && !FluteQueueTimeline
                                    .isPlaceholderMediaId(cur.mediaId)) {
                        FluteDataUsage.noteSongStarted(cur.mediaId, false);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (sWebEngineActive) {
                updateCustomLayout(sWebEnginePlaying);
                schedulePausedForegroundHold(false);
                return;
            }
            updateCustomLayout(showPauseIcon());
            persistPlaybackIntentFromPlayer();
            // Fresh-link prefetch: resume after a long pause
            // re-checks neighbour links in ~4s (they aged while
            // paused), instead of waiting for the next 45s tick.
            // Speed re-assert (2026-12-17): if anything reset the
            // player to 1x (rebuild, session swap), the chosen
            // speed lands again on the next play instead of the
            // menu lying until the web re-sends.
            try {
                if (isPlaying && player != null
                        && player.getPlaybackParameters().speed != sPlaybackSpeed) {
                    player.setPlaybackSpeed(sPlaybackSpeed);
                    DiagnosticsLog.log("STATE", "native playback speed re-asserted: "
                            + sPlaybackSpeed + "x");
                }
            } catch (Throwable ignored) {
            }
            try {
                // Trim-end watcher resume par: paused me watcher
                // ruka tha, bajna shuru = segment end judge karo.
                if (isPlaying) armTrimEndWatcher();
                // Heartbeat dono haal me: playing me position +
                // card watchdog (15s), paused-loaded me sirf
                // card watchdog (30s, heartbeat khud cadence
                // chunta hai). Loaded na ho to heartbeat pehle
                // tick par ruk jayega.
                armPositionHeartbeat();
                if (!isPlaying) {
                    // Paused (incl. sleep timer): Media3 demotes
                    // the service on this update — hold foreground.
                    schedulePausedForegroundHold(false);
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            lastPlayWhenReadyReason = reason;
            // GPT check2 central guard: user-pause latch ON hai
            // aur playWhenReady khud ON ho gaya = khud-bajna,
            // turant reject. Explicit Play/Next/Prev/toggle/
            // session-play pehle latch kholta hai, isliye asal
            // tap kabhi nahi rukta. pauseForTapSilence latch
            // ON nahi karta, landing play safe hai.
            if (playWhenReady && sUserPaused) {
                DiagnosticsLog.log("STATE",
                        "khud-bajna roka — latch ON par playWhenReady reason="
                        + reason);
                try { if (player != null) player.pause(); }
                catch (Throwable ignored) {}
                schedulePausedForegroundHold(false);
                return;
            }
            if (!playWhenReady) {
                // PAUSED kisne kiya — reason hamesha log me:
                // 1=user 2=focus-loss 3=noisy 4=remote 5=ended.
                DiagnosticsLog.log("STATE", "playWhenReady OFF"
                        + " reason=" + reason
                        + (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
                                ? " (user/remote pause)"
                            : reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                                ? " (audio focus gaya)"
                            : reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
                                ? " (headphone/BT disconnect)"
                            : ""));
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                        && player != null
                        && player.getCurrentMediaItem() != null) {
                    // Bina user pause: focus gaya (call/dusri app).
                    // Recovery intent ON — watchdog focus ke dauraan
                    // nahi ladega, regain par play re-assert; kill
                    // ho jaye to was-playing persist resume karega.
                    armRecoveryIntent(
                            player.getCurrentMediaItem().mediaId,
                            Math.max(0, player.getCurrentPosition()),
                            "audio focus loss");
                }
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) {
                    // Headphone nikla = user-ish pause, recovery
                    // speaker par nahi bajayegi.
                    setUserPaused(true, "headphone noisy");
                }
            }
            syncWifiLock("playWhenReady=" + playWhenReady);
            armPositionHeartbeat();
            // Recheck 2026-12-24 (batch B): paused-READY resume
            // par BUFFERING/READY transition nahi aata, isliye
            // ensureCardPosted ke buffering/ready raaste miss ho
            // jate the — card gayab ho to gaana 15s watchdog tak
            // bina notification baj sakta tha. Har play-intent
            // par yahi guard: card hai to kuch nahi (blink nahi),
            // gayab hai to wahi card play se pehle re-post.
            // Permission band ho to notify chup-chaap no-op,
            // gaana phir bhi bajega — guard play rokta nahi.
            if (playWhenReady) ensureCardPosted("playWhenReady");
            if (sWebEngineActive) {
                updateCustomLayout(sWebEnginePlaying);
                schedulePausedForegroundHold(false);
                return;
            }
            persistPlaybackIntentFromPlayer();
            // Pause/play while BUFFERING fires no
            // onIsPlayingChanged (isPlaying stays false), so the
            // toggle icon and the stall watchdog must follow
            // playWhenReady here or both go stale: icon stuck on
            // Pause after a buffering pause, watchdog never armed
            // for a play tapped into a paused buffer.
            updateCustomLayout(showPauseIcon());
            if (!playWhenReady) {
                // Pause: neighbour byte writers stop (head bytes
                // already cached stay; resume reschedules).
                cancelAllPrecache("pause");
                schedulePausedForegroundHold(false);
                disarmStallWatchdog(false);
            } else {
                armStallWatchdog();
            }
        }

        @Override
        public void onPlaybackSuppressionReasonChanged(int reason) {
            // Focus/unsuitable-output suppression: isPlaying
            // false par playWhenReady true — web PAUSED flap ka
            // asal kaaran yahi log batayega. Recovery intent
            // zinda rehta hai; suppression hate hi ExoPlayer
            // khud bajata hai, watchdog sirf nazar rakhta hai.
            DiagnosticsLog.log("STATE", "playback suppression"
                    + " reason=" + reason
                    + (reason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                            ? " (hata — bajna chahiye)"
                        : reason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
                            ? " (transient focus loss)"
                        : " (unsuitable output)"));
        }

        @Override
        public void onAvailableCommandsChanged(Player.Commands availableCommands) {
            if (mediaSession == null) return;
            try {
                Player.Commands augmented =
                        augmentedPlayerCommands(availableCommands);
                for (MediaSession.ControllerInfo controller
                        : mediaSession.getConnectedControllers()) {
                    mediaSession.setAvailableCommands(
                            controller, allSessionCommands(), augmented);
                }
            } catch (Throwable ignored) {
                // A commands refresh must never break playback.
            }
        }
    };

    /**
     * v1.8.3: STALL FIX backstop + instrumentation. There was
     * previously NO transition/state listener on the player, so the
     * only advance signal was the MainActivity MediaController — and
     * onStop() disconnected it, so a track ending while the phone was
     * locked fired ENDED into the void and playback sat stuck on the
     * finished song (2026-12-05 stall log: only notification Next
     * could un-stick it). v1.8.14: onPlaybackStateChanged(STATE_ENDED)
     * now auto-advances natively from the owned queue instead
     * (see handleNativeEnded) — the forward-to-web it replaced is
     * proven broken on the user's phone. onMediaItemTransition +
     * BUFFERING logs make the next stall diagnosable from
     * Settings → Diagnostics instead of guesswork.
     * APIs verified against real media3-common 1.4.1 sources
     * (Player.java): onMediaItemTransition(@Nullable MediaItem,
     * @MediaItemTransitionReason int) :833, onPlaybackStateChanged
     * (@State int) :920, STATE_BUFFERING = 2 :1230, STATE_ENDED = 4
     * :1239, MEDIA_ITEM_TRANSITION_REASON_REPEAT = 0 / AUTO = 1 /
     * SEEK = 2 / PLAYLIST_CHANGED = 3 :1455-1473. */
    private boolean wasBuffering = false;
    private long bufferingSinceMs = 0;
    // Plain [PLAY] diagnostics: last 2004/403 per video, so the
    // READY line can say "purana link mar gaya" instead of
    // blaming slow buffering when the wait was a format swap.
    private static final long RECENT_403_WINDOW_MS = 60_000;
    private static final java.util.Map<String, Long> sRecent403AtMs =
            new java.util.concurrent.ConcurrentHashMap<>();
    // Silent mid-song link refresh (Gemini check 2026-12-24):
    // neighbour head bytes (512KB m4a) disk se bajte hain, uske
    // baad wala span usi purane link se khulta hai jo urgent cap
    // (m4a 5m) ke andar hote hue bhi 403 de sakta hai (Synergy
    // age 3m19s). Playback open par link 240s se purana ho to
    // (data audit: pehle 75s tha, link 5m valid hai) peeche se
    // fresh m4a link mint karke URL cache me daal do —
    // span-boundary resolver wahi fresh link uthayega, gaana
    // rukega nahi. ON: resolveQueueStreamSync cache-hit.
    // Clear: 90s baad prune (maybeSilentLinkRefresh put par),
    // map capped 64. Callback entry NAHI hatata — fail mint
    // har span-open par dobara nahi daudna chahiye.
    // Expiry: 90s purani entry dobara refresh allow karti hai.
    // Reader: maybeSilentLinkRefresh dedupe only.
    private static final java.util.Map<String, Long>
            sSilentRefreshAtMs =
            new java.util.concurrent.ConcurrentHashMap<>();
    // Speculative 403 retry (pattern fix 2026-12-22): the instant
    // alternate is the same age as the URL that just 403'd, so it
    // often 403s too — and only THEN did a fresh extraction start,
    // stacking extraction+buffering sequentially. On alt swap we
    // now mint a fresh link in parallel (dedicated speculative
    // lane in the resolver, not behind neighbour warming) and
    // stash it here; if the alt dies, attempt 2 lands it instantly
    // or joins the still-running extraction instead of starting
    // one. ON: alt swap in handleStreamError2004. Clear: consumed
    // on attempt>=2, overwritten by a newer incident, entries
    // older than 90s evicted on put (and age-capped 90s at read),
    // size capped on put. Readers: handleStreamError2004 only. The
    // callback never putResult()s, so a healthy alt's cache/format
    // is never overwritten by the speculative mint.
    private static final java.util.Map<String,
            FluteStreamResolver.AudioResult> sSpeculativeRetry =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Native stall watchdog (evening hunt 2026-12-18 Run 3).
     * Verified gap: BUFFERING was only LOGGED (bufferingSinceMs /
     * READY stall line) — nothing recovered a player that sits in
     * BUFFERING with no error. That state is reachable: no
     * connect/read timeout is set on the HTTP factory (Media3
     * defaults ~8s each), so a hung socket eventually errors, but
     * a TRICKLING googlevideo connection (bytes arriving, never
     * enough to cross the 500ms/1s resume thresholds) resets the
     * read timeout forever and never errors; loader retries of
     * transient errors can also stretch BUFFERING far past any
     * single timeout. With the phone locked the web watchdog
     * cannot run (WebView frozen / isLoading unknown), so this
     * was a silent infinite stall.
     * Recovery, only while BUFFERING + playWhenReady (pause and
     * the sleep timer both clear playWhenReady, so user intent
     * is never fought), progress = buffered/position advancing
     * >=250ms between 2.5s checks, 8s of ZERO progress per stage (delay fix 2026-12-22):
     *   stage 1: seek-kick to the current position (restarts the
     *     loader on the same URL; no format is marked dead for
     *     what may be a plain network stall);
     *   then: the existing 2004 path (alternate format /
     *     fresh extraction, its own MAX_ERROR_RETRIES budget);
     *   stage 4: handleTerminalError (web YT fallback, or native
     *     skip when no activity — same bounded path as errors).
     * Stage is monotonic per mediaId and resets only on READY or
     * a different item, so it cannot loop. Downloaded/local items
     * get the kick only (never replaced by a stream re-extract);
     * a pending user advance owns the next song, so stages >=2
     * stand down for it. */
    // Delay fix 2026-12-22 (log progress gap 13.3s/8.9s):
    // 20s zero-progress watchdog bahut der se jagta tha.
    // Progress (>=250ms buffered/position) reset karta hai,
    // isliye sirf asal atka hua stream 8s par seek-kick
    // khata hai; trickle wala slow network nahi.
    private static final long STALL_CHECK_MS = 2_500;
    private static final long STALL_NO_PROGRESS_MS = 5_000;
    private String stallMediaId = "";
    private int stallStage = 0;
    private int stallWatchdogFailures = 0;
    private long stallLastProgressAtMs = 0;
    private long stallLastBufferedMs = -1;
    private long stallLastPositionMs = -1;
    private long stallLastCheckAtMs = 0;

    private final Runnable stallWatchdogRunnable = new Runnable() {
        @Override public void run() {
            try {
                if (sWebEngineActive
                        || sInstance != FlutePlaybackService.this || player == null
                        || player.getPlaybackState() != Player.STATE_BUFFERING
                        || !player.getPlayWhenReady()
                        || player.getCurrentMediaItem() == null) {
                    return; // disarmed by state/pause; arm paths re-post
                }
                stallWatchdogFailures = 0;
                String mediaId = player.getCurrentMediaItem().mediaId;
                if (mediaId == null) mediaId = "";
                long now = System.currentTimeMillis();
                if (!mediaId.equals(stallMediaId)) {
                    stallMediaId = mediaId;
                    stallStage = 0;
                    stallLastProgressAtMs = now;
                    stallLastBufferedMs = player.getBufferedPosition();
                    stallLastPositionMs = player.getCurrentPosition();
                } else {
                    long buffered = player.getBufferedPosition();
                    long position = player.getCurrentPosition();
                    // Rate-based progress (pattern fix): a trickle
                    // advancing buffered by 250ms per 2.5s check
                    // (0.1x realtime) used to reset the clock
                    // forever while playback starved. Progress
                    // must now cover at least half the elapsed
                    // wall time to count as recovering.
                    long elapsed = stallLastCheckAtMs > 0
                            ? now - stallLastCheckAtMs : STALL_CHECK_MS;
                    long advance = Math.max(
                            buffered - stallLastBufferedMs,
                            position - stallLastPositionMs);
                    if (advance >= Math.max(250L, elapsed / 2)) {
                        stallLastProgressAtMs = now;
                    }
                    stallLastBufferedMs = buffered;
                    stallLastPositionMs = position;
                }
                stallLastCheckAtMs = now;
                if (now - stallLastProgressAtMs < STALL_NO_PROGRESS_MS) {
                    mainHandler.postDelayed(this, STALL_CHECK_MS);
                    return;
                }
                stallStage++;
                stallLastProgressAtMs = now;
                String vid = videoIdOf(mediaId);
                // Dead-link-at-start (403 log 2026-12-22, Malang
                // Sajna 20s): zero bytes ever buffered + position
                // 0 means the URL never served — a seek-kick on
                // the same dead URL only burns another
                // STALL_NO_PROGRESS_MS before the 2004 path.
                // Skip straight to stage>=2 for stream items;
                // local/downloaded keep the kick (stage>=2 stands
                // down for them below).
                boolean nothingBuffered = false;
                try {
                    nothingBuffered = player.getTotalBufferedDuration() <= 0
                            && player.getCurrentPosition() <= 0;
                } catch (Throwable ignored) {}
                if (stallStage == 1 && nothingBuffered) {
                    MediaItem nbItem = player.getCurrentMediaItem();
                    String nbUri = nbItem != null
                            && nbItem.localConfiguration != null
                            && nbItem.localConfiguration.uri != null
                            ? nbItem.localConfiguration.uri.toString() : "";
                    boolean nbLocal = nbUri.startsWith("file:")
                            || nbUri.startsWith("content:")
                            || downloadedUrl(vid) != null;
                    if (!nbLocal && sPendingAdvanceIndex < 0
                            && !errorRetryInFlightFor(mediaId)) {
                        DiagnosticsLog.log("RECONNECT",
                                "stall watchdog: BUFFERING "
                                + (STALL_NO_PROGRESS_MS / 1000)
                                + "s, zero bytes ever for \"" + vid
                                + "\" — dead link, seek-kick skip, "
                                + "seedha 2004 path");
                        stallStage = 2;
                    }
                }
                if (stallStage == 1) {
                    long pos = Math.max(0, player.getCurrentPosition());
                    DiagnosticsLog.log("RECONNECT", "stall watchdog: BUFFERING "
                            + (STALL_NO_PROGRESS_MS / 1000) + "s no progress for \""
                            + vid + "\" — seek-kick at " + pos + "ms");
                    ensureCardPosted("stall seek-kick");
                    player.seekTo(pos);
                    stallLastBufferedMs = player.getBufferedPosition();
                    stallLastPositionMs = player.getCurrentPosition();
                    mainHandler.postDelayed(this, STALL_CHECK_MS);
                    return;
                }
                // Stages >=2 replace/skip the item: never for a
                // downloaded/local file (offline copy must not be
                // swapped for a stream) and never while a user
                // advance is resolving (it owns the next song).
                MediaItem item = player.getCurrentMediaItem();
                String uri = item.localConfiguration != null
                        && item.localConfiguration.uri != null
                        ? item.localConfiguration.uri.toString() : "";
                boolean local = uri.startsWith("file:") || uri.startsWith("content:")
                        || downloadedUrl(vid) != null;
                // 2004 audit: a retry extraction for THIS item is
                // already recovering it — stage 3 used to start a
                // second extraction (budget burn + double land)
                // and stage 4 could terminal-skip/YT-fallback
                // while it was still in flight, then the retry
                // landed over the fallback. Stand down, stay
                // armed, do not consume the stage; the retry's
                // own timeout terminal-decides if it never lands.
                if (errorRetryInFlightFor(mediaId)) {
                    stallStage--;
                    mainHandler.postDelayed(this, STALL_CHECK_MS);
                    return;
                }
                if (local || sPendingAdvanceIndex >= 0) {
                    DiagnosticsLog.log("RECONNECT", "stall watchdog: still stalled for \""
                            + vid + "\" — standing down ("
                            + (local ? "downloaded/local item" : "advance resolving") + ")");
                    // E60 (evening hunt Run 7): stand-down used to
                    // return WITHOUT re-posting — the watchdog was
                    // dead for this item forever (no state change
                    // re-arms it while it stays BUFFERING). If the
                    // advance then failed and the old item stayed
                    // stalled, or the local item never recovered,
                    // the silent infinite stall E20 exists to kill
                    // was back. Stay armed: a pending advance
                    // retries this same stage once it clears; a
                    // local item resets to the seek-kick stage so
                    // it gets kicked again after another 8s of
                    // zero progress instead of once ever.
                    if (local) stallStage = 0;
                    else stallStage--;
                    mainHandler.postDelayed(this, STALL_CHECK_MS);
                    return;
                }
                // Stall = gaana bajte-bajte ruka: recovery intent
                // arm taaki retry landing/watchdog play pakka kare.
                armRecoveryIntent(mediaId,
                        Math.max(0, player.getCurrentPosition()),
                        "stall watchdog stage " + stallStage);
                if (stallStage <= 3 && handleStreamError2004(item, false)) {
                    DiagnosticsLog.log("RECONNECT", "stall watchdog: stage "
                            + stallStage + " for \"" + vid
                            + "\" — 2004 alternate/re-extract path");
                    // Retry replaces the item (same mediaId) and
                    // re-enters BUFFERING, which re-arms; the stage
                    // persists because the mediaId is unchanged.
                    mainHandler.postDelayed(this, STALL_CHECK_MS);
                    return;
                }
                DiagnosticsLog.log("ERROR", "stall watchdog: BUFFERING no progress "
                        + "after " + stallStage + " stages for \"" + vid
                        + "\" — terminal path");
                handleTerminalError("native stall watchdog: BUFFERING no progress (\""
                        + vid + "\")");
            } catch (Throwable t) {
                DiagnosticsLog.log("ERROR", "stall watchdog failed: " + t);
                // Audit hissa-1: throw par chain mar jati thi aur
                // BUFFERING atka gaana bina watchdog reh jata tha
                // (koi state change dobara arm nahi karta).
                // Bounded dobara arm: lagatar 3 fail ke baad ruk
                // jao taaki wahi throw loop na bane; safal tick
                // counter reset karta hai.
                stallWatchdogFailures++;
                try {
                    if (stallWatchdogFailures <= 3
                            && sInstance == FlutePlaybackService.this
                            && player != null
                            && player.getPlaybackState()
                                    == Player.STATE_BUFFERING
                            && player.getPlayWhenReady()) {
                        mainHandler.postDelayed(this, STALL_CHECK_MS);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    };

    /** Arm on BUFFERING (and on play-while-buffering). Same-item
     *  re-arm keeps the stage (2004 retry re-enters BUFFERING);
     *  a different item starts its own stage count. */
    private void armStallWatchdog() {
        try {
            if (player == null || !player.getPlayWhenReady()
                    || player.getPlaybackState() != Player.STATE_BUFFERING
                    || player.getCurrentMediaItem() == null) return;
            String mediaId = player.getCurrentMediaItem().mediaId;
            if (mediaId == null) mediaId = "";
            if (!mediaId.equals(stallMediaId)) {
                stallMediaId = mediaId;
                stallStage = 0;
                stallLastProgressAtMs = System.currentTimeMillis();
                stallLastCheckAtMs = stallLastProgressAtMs;
                stallLastBufferedMs = player.getBufferedPosition();
                stallLastPositionMs = player.getCurrentPosition();
            }
            // Same-item re-arm (BUFFERING flap / play tap) must
            // NOT reset the no-progress clock — that stretched
            // an 8s stall budget indefinitely across flaps.
            // Pattern audit 2026-12-22: but a LONG disarm gap is
            // not a flap. Pause/ENDED/IDLE disarm(false) keeps
            // mediaId+stage+clock, so pause >5s during BUFFERING
            // then play escalated at the first check (seek-kick /
            // 2004) before the resumed stream got its own
            // STALL_NO_PROGRESS_MS. If no check has run for over
            // 2 check intervals, the watchdog was disarmed (a
            // flap re-arms within one interval), so reset the
            // progress/check clocks and the buffered/position
            // baselines — stage is KEPT, so a genuinely stalled
            // item still escalates monotonically and cannot loop
            // back to stage 1 by pausing.
            long nowMs = System.currentTimeMillis();
            if (mediaId.equals(stallMediaId)
                    && nowMs - stallLastCheckAtMs > 2 * STALL_CHECK_MS) {
                stallLastProgressAtMs = nowMs;
                stallLastCheckAtMs = nowMs;
                stallLastBufferedMs = player.getBufferedPosition();
                stallLastPositionMs = player.getCurrentPosition();
            }
            mainHandler.removeCallbacks(stallWatchdogRunnable);
            mainHandler.postDelayed(stallWatchdogRunnable, STALL_CHECK_MS);
        } catch (Throwable ignored) {
        }
    }

    private long stallNetworkResetAtMs = 0;

    /** Network switch (wifi<->cellular / validated badlav) par
     *  stall watchdog ka purana stage/clock naye network ko
     *  saza deta tha: switch ke turant baad stage 3/4 terminal
     *  ho jata, jabki loader ko naye socket par mauka hi nahi
     *  mila. Switch par stage+clock reset aur seek-kick, taaki
     *  gaana naye network par wahi position se chale. Flap
     *  loop rokne ko 30s me ek reset; error-incident budget
     *  apni jagah bound rakhta hai. User-pause/web-engine par
     *  kuch nahi. */
    private void resetStallWatchdogForNetworkChange(String why) {
        try {
            long now = System.currentTimeMillis();
            if (now - stallNetworkResetAtMs < 30_000L) return;
            if (sWebEngineActive || sUserPaused || player == null
                    || !player.getPlayWhenReady()
                    || player.getPlaybackState()
                            != Player.STATE_BUFFERING
                    || player.getCurrentMediaItem() == null) return;
            stallNetworkResetAtMs = now;
            stallStage = 0;
            stallLastProgressAtMs = now;
            stallLastCheckAtMs = now;
            stallLastBufferedMs = player.getBufferedPosition();
            stallLastPositionMs = player.getCurrentPosition();
            DiagnosticsLog.log("NETWORK",
                    "network switch (" + why + ") BUFFERING me — "
                    + "stall watchdog reset + seek-kick pos="
                    + stallLastPositionMs + "ms");
            ensureCardPosted("network-switch kick");
            player.seekTo(Math.max(0, stallLastPositionMs));
            armStallWatchdog();
        } catch (Throwable ignored) {}
    }

    private void disarmStallWatchdog(boolean resetStage) {
        try {
            mainHandler.removeCallbacks(stallWatchdogRunnable);
            if (resetStage) {
                stallMediaId = "";
                stallStage = 0;
            }
        } catch (Throwable ignored) {
        }
    }
    // NETWORK diagnostics (2026-12-16): default-network callback
    // registered in onCreate, unregistered in onDestroy. Logs
    // NETWORK lines (transport/validated/metered) so stream
    // stalls/reconnects in Playback Diagnostics line up against
    // the network change that caused them — including the
    // locked-phone case where the WebView is frozen and only
    // native can see it. Web mirror: installNetworkDiagnostics.
    private ConnectivityManager.NetworkCallback networkCallback = null;
    private String lastNetworkDesc = "";
    // #4 (audit40): parked-for-network auto-resume flag.
    // ON: parkForNetworkError, only when the song was actually
    // playing (playWhenReady) at park time; parkedWasPlaying
    // records that intent. OFF: manual pause/stop/toggle/
    // Next/Prev (clearParkedForNetwork), on auto-resume in
    // onAvailable, and onDestroy. Reader: onAvailable only.
    // No expiry: the network may return hours later; any
    // manual transport tap in between clears it, so a stale
    // flag cannot restart a song the user paused meanwhile.
    private volatile boolean parkedForNetwork = false;
    private volatile boolean parkedWasPlaying = false;
    // #37/#11: web-engine noisy receiver (see registerNoisyReceiver).
    private BroadcastReceiver noisyReceiver = null;
    // #35: kept so onTrimMemory can drop the artwork bitmap.
    private FluteNotificationProvider notificationProvider = null;

    private String describeNetwork(NetworkCapabilities caps) {
        if (caps == null) return "no network";
        StringBuilder sb = new StringBuilder();
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) sb.append("wifi");
        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) sb.append("cellular");
        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) sb.append("ethernet");
        else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) sb.append("vpn");
        else sb.append("other");
        sb.append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ? " validated" : " NOT-validated");
        sb.append(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                ? " unmetered" : " metered");
        int downKbps = caps.getLinkDownstreamBandwidthKbps();
        if (downKbps > 0) sb.append(" down~").append(downKbps / 1000).append("Mbps");
        return sb.toString();
    }

    private void registerNetworkDiagnostics() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            Network active = cm.getActiveNetwork();
            lastNetworkDesc = describeNetwork(
                    active != null ? cm.getNetworkCapabilities(active) : null);
            DiagnosticsLog.log("NETWORK", "at start: " + lastNetworkDesc);
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    DiagnosticsLog.log("NETWORK", "available (change #"
                            + DiagnosticsLog.count("network-change") + ")");
                    // #4: network back — if we parked a playing
                    // song on a network error, resume it now
                    // instead of waiting for a manual Play.
                    if (parkedForNetwork) {
                        mainHandler.post(() ->
                                resumeParkedForNetwork());
                    } else {
                        // Hunt: wifi<->cellular switch left the
                        // loader on a dead socket until the 5s
                        // stall watchdog / 8s read timeout. A new
                        // default network while BUFFERING >2.5s
                        // seek-kicks the loader onto it now.
                        mainHandler.post(() ->
                                resetStallWatchdogForNetworkChange(
                                        "onAvailable"));
                    }
                    // Photo load that failed offline gets its
                    // retry now that a network exists (40-audit).
                    mainHandler.post(() -> {
                        if (notificationProvider != null) {
                            notificationProvider.retryArtworkIfMissing();
                        }
                    });
                }
                @Override public void onLost(Network network) {
                    // Offline: precache writers only burn radio
                    // retrying — cancel (provably-offline recheck
                    // on main before cancelling).
                    mainHandler.post(() -> {
                        if (isOfflineNow()) {
                            cancelAllPrecache("offline");
                        }
                    });
                    lastNetworkDesc = "no network";
                    DiagnosticsLog.log("NETWORK", "LOST — no default network (change #"
                            + DiagnosticsLog.count("network-change")
                            + ") — stream will stall/reconnect");
                }
                @Override public void onCapabilitiesChanged(
                        Network network, NetworkCapabilities caps) {
                    // Captive/validated badlav bhi network-wapas
                    // hai: parked gaana yahin resume karo, sirf
                    // onAvailable ka intezaar nahi (2026-12-23).
                    // Audit hissa-1: ye check desc-equality gate
                    // se PEHLE — captive flag hatne par desc
                    // (transport/validated/metered) waisa ka waisa
                    // reh sakta hai, gate resume ko kha jata tha.
                    if (parkedForNetwork && caps.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            && !caps.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
                        mainHandler.post(() ->
                                resumeParkedForNetwork());
                    }
                    String desc = describeNetwork(caps);
                    if (desc.equals(lastNetworkDesc)) return;
                    DiagnosticsLog.log("NETWORK", lastNetworkDesc + " -> " + desc
                            + " (change #" + DiagnosticsLog.count("network-change") + ")");
                    lastNetworkDesc = desc;
                    // Transport/validated badlav bhi switch hai:
                    // onAvailable har switch par nahi aata.
                    mainHandler.post(() ->
                            resetStallWatchdogForNetworkChange(
                                    "capabilities " + desc));
                }
            };
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Throwable t) {
            DiagnosticsLog.log("NETWORK", "callback register failed: " + t);
            networkCallback = null;
        }
    }

    private void unregisterNetworkDiagnostics() {
        try {
            if (networkCallback == null) return;
            ConnectivityManager cm = (ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(networkCallback);
        } catch (Throwable ignored) {
        }
        networkCallback = null;
    }
    private final Player.Listener playbackStateListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            // ENDED/IDLE par WifiLock chhute, BUFFERING/READY
            // (playWhenReady) par lage — sync khud faisla karta hai.
            syncWifiLock("playbackState=" + state);
            if (sWebEngineActive) {
                // Paused native/placeholder events must not
                // auto-advance, refill or demote the web card.
                schedulePausedForegroundHold(false);
                return;
            }
            if (state == Player.STATE_ENDED || state == Player.STATE_IDLE) {
                disarmStallWatchdog(false);
                // ENDED at queue end / IDLE on error: Media3 demotes
                // and may remove the card — hold + re-post so Play /
                // Next / Prev stay alive (toggle reloads/restarts).
                schedulePausedForegroundHold(true);
            }
            if (state == Player.STATE_ENDED) {
                // v1.8.14: NATIVE auto-advance — the playlist ran out,
                // so the service moves to the next queue entry itself
                // (repeat-one restarts, repeat-all wraps). NO forward
                // to the web: that path is proven broken on the user's
                // phone (1.8.13 test result, 2026-12-07).
                DiagnosticsLog.log("STATE", "native ENDED — native auto-advance");
                handleNativeEnded();
            } else if (state == Player.STATE_BUFFERING) {
                wasBuffering = true;
                if (bufferingSinceMs == 0) {
                    bufferingSinceMs = System.currentTimeMillis();
                }
                DiagnosticsLog.log("STATE", "native BUFFERING");
                // Precache writers current gaane se pipe na
                // cheenein jab wo khud buffering me hai
                // (2026-12-23 audit): READY par prefetch dobara
                // schedule ho jata hai.
                cancelAllPrecache("buffering");
                // Buffering ke pal card gayab ho to 15s watchdog
                // ka intezaar nahi — turant wahi card wapas.
                ensureCardPosted("buffering");
                armStallWatchdog();
            } else if (state == Player.STATE_READY) {
                disarmStallWatchdog(true);
                // Trim watcher: buffering ke paar READY aaya to
                // segment end yahin se judge hoga.
                armTrimEndWatcher();
                // Paused load landed (restart restore): replace any
                // resurrection placeholder with the exact card and
                // hold foreground. Playing loads are Media3's.
                if (player != null && !player.getPlayWhenReady()) {
                    schedulePausedForegroundHold(true);
                } else if (player != null) {
                    // Dobara bajne ka pal: card saath hona pakka.
                    ensureCardPosted("ready-playing");
                }
                if (wasBuffering) {
                    wasBuffering = false;
                    long stallMs = bufferingSinceMs > 0
                            ? System.currentTimeMillis() - bufferingSinceMs : 0;
                    bufferingSinceMs = 0;
                    // Evening hunt 2026-12-18: Andromeda buffered
                    // 3.305s with bufferForPlayback=500ms — log how
                    // much media was actually buffered at READY so
                    // the next log separates slow first-byte /
                    // throttled throughput from a code delay.
                    long bufferedMs = -1;
                    try {
                        if (player != null) {
                            bufferedMs = player.getBufferedPosition()
                                    - player.getCurrentPosition();
                        }
                    } catch (Throwable ignored) {}
                    DiagnosticsLog.log("STATE", "native READY (buffering done, "
                            + stallMs + "ms, bufferedAhead=" + bufferedMs + "ms)");
                    if (stallMs >= 2000) {
                        DiagnosticsLog.log("RECONNECT", "native stream recovered after "
                                + (stallMs / 1000.0) + "s buffering (stall #"
                                + DiagnosticsLog.count("native-stall")
                                + ") — check NETWORK lines above");
                    }
                    // Plain [PLAY] line (2026-12-18 evening): one
                    // human line for a slow start — title, kitne
                    // second me baja, plain reason. Technical
                    // STATE/RECONNECT lines above stay as they are.
                    if (stallMs >= 1500 && player != null
                            && player.getPlayWhenReady()
                            && player.getCurrentMediaItem() != null) {
                        MediaItem readyItem = player.getCurrentMediaItem();
                        String readyTitle = readyItem.mediaMetadata != null
                                && readyItem.mediaMetadata.title != null
                                ? readyItem.mediaMetadata.title.toString() : "";
                        if (readyTitle.isEmpty()) {
                            readyTitle = videoIdOf(readyItem.mediaId);
                        }
                        Long deadAt = sRecent403AtMs.get(
                                videoIdOf(readyItem.mediaId));
                        String plainReason;
                        if (deadAt != null && System.currentTimeMillis()
                                - deadAt < RECENT_403_WINDOW_MS) {
                            plainReason = "purana link mar gaya (403),"
                                    + " dusra format chalaya";
                        } else if (stallMs >= 4000) {
                            plainReason = "buffering slow,"
                                    + " data der se aaya";
                        } else {
                            plainReason = "normal, thoda time laga";
                        }
                        DiagnosticsLog.log("PLAY", "\"" + readyTitle
                                + "\" " + String.format(
                                        java.util.Locale.US, "%.1f",
                                        stallMs / 1000.0)
                                + " second me baja — " + plainReason);
                    }
                }
                // Stale-flag fix 22:02: READY proves the played
                // format alive — clear its dead marks so window
                // refill stops backing off on a stale flag.
                if (player != null && player.getCurrentMediaItem() != null) {
                    MediaItem readyNow = player.getCurrentMediaItem();
                    String readyUrl = readyNow.localConfiguration != null
                            && readyNow.localConfiguration.uri != null
                            ? readyNow.localConfiguration.uri.toString() : "";
                    // Downloaded bytes prove nothing about the
                    // stream format — only a streamed READY clears.
                    if (downloadedUrl(videoIdOf(readyNow.mediaId)) == null) {
                        String readyClass =
                                FluteStreamResolver.formatClassOfUrl(readyUrl);
                        if (readyClass.isEmpty()) {
                            String resolved = resolvedFormatFor(
                                    readyNow.mediaId);
                            if (resolved != null) readyClass = resolved;
                        }
                        FluteStreamResolver.markStreamSucceeded(
                                videoIdOf(readyNow.mediaId), readyClass);
                    }
                }
                // A song that reached READY ended its 2004 incident:
                // a later failure (seek-back, replay) gets a fresh
                // retry budget instead of dropping to YT.
                if (player != null && player.getCurrentMediaItem() != null) {
                    sErrorRetryIncident.remove(
                            videoIdOf(player.getCurrentMediaItem().mediaId));
                }
                // A READY song's next error/ENDED is a NEW event,
                // even inside the dedupe windows — without this a
                // retry that READYs then 2004s within 2s had its
                // error swallowed and playback stuck errored.
                sLastErrorKey = "";
                sErrorMaskUntilMs = 0;
                sErrorMaskMediaId = "";
                sLastEndedMediaId = "";
                sTerminalErrorSkips = 0;
            }
        }

        @Override
        public void onPositionDiscontinuity(
                Player.PositionInfo oldPosition,
                Player.PositionInfo newPosition, int reason) {
            // User ne khud end ke paas seek kiya to agli AUTO
            // asal end hai — premature guard eligibility band.
            try {
                if (reason == Player.DISCONTINUITY_REASON_SEEK
                        && sLandingDurationMs > 60_000L
                        && newPosition != null
                        && newPosition.positionMs
                                > sLandingDurationMs - 20_000L) {
                    sLandingGuardEligible = false;
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onMediaItemTransition(@Nullable MediaItem mediaItem, int reason) {
            if (sWebEngineActive) {
                // Placeholder/retained native item transition:
                // web metadata and queue pointer stay authoritative.
                schedulePausedForegroundHold(false);
                return;
            }
            // Real item is current now — its own metadata wins.
            clearOptimisticCard();
            String id = mediaItem != null && mediaItem.mediaId != null
                    ? mediaItem.mediaId : "(none)";
            String reasonName;
            switch (reason) {
                case Player.MEDIA_ITEM_TRANSITION_REASON_AUTO:
                    reasonName = "AUTO";
                    break;
                case Player.MEDIA_ITEM_TRANSITION_REASON_SEEK:
                    reasonName = "SEEK";
                    break;
                case Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT:
                    reasonName = "REPEAT";
                    break;
                case Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED:
                    reasonName = "PLAYLIST_CHANGED";
                    break;
                default:
                    reasonName = "UNKNOWN(" + reason + ")";
                    break;
            }
            DiagnosticsLog.log("STATE", "native transition to " + id + " reason=" + reasonName);
            // Premature AUTO guard (2026-12-27 19:57): dekho
            // sLanding* fields. AUTO + landing ke 15s andar +
            // duration 60s+ = EOF asal end nahi (precache head
            // poora gaana bana). Wahi gaana fresh link se 0 par,
            // ek videoId par 10min me ek hi rescue.
            {
                long nowMs = System.currentTimeMillis();
                int newIndex = player != null
                        ? player.getCurrentMediaItemIndex() : -1;
                boolean prematureAuto =
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                        && sLandingGuardEligible
                        && sLandingIndex >= 0
                        && !sLandingVideoId.isEmpty()
                        && newIndex == sLandingIndex + 1
                        && sLandingDurationMs > 60_000L
                        && sLandingAtMs > 0
                        && nowMs - sLandingAtMs < 15_000L;
                if (prematureAuto && !sUserPaused) {
                    Long lastRescue = sPrematureAutoRescueAtMs
                            .get(sLandingVideoId);
                    // GPT audit: dusri premature par advance jaane
                    // dena galat — rescue 3 baar/10min, fir wahi
                    // gaana park (auto-next kabhi nahi).
                    int rescueCount = lastRescue == null ? 0
                            : (int) (lastRescue % 10);
                    long rescueAt = lastRescue == null ? 0
                            : lastRescue / 10;
                    if (rescueAt == 0 || nowMs - rescueAt > 600_000L
                            || rescueCount < 3) {
                        sPrematureAutoRescueAtMs.put(sLandingVideoId,
                                nowMs * 10 + (rescueAt == 0
                                        || nowMs - rescueAt > 600_000L
                                        ? 1 : rescueCount + 1));
                        if (sPrematureAutoRescueAtMs.size() > 64) {
                            sPrematureAutoRescueAtMs.entrySet()
                                    .removeIf(e -> nowMs - e.getValue() / 10
                                            > 600_000L);
                        }
                        int rescueIndex = sLandingIndex;
                        String rescueVid = sLandingVideoId;
                        DiagnosticsLog.log("STATE",
                                "premature AUTO roka: \"" + rescueVid
                                + "\" sirf "
                                + ((nowMs - sLandingAtMs) / 1000)
                                + "s me EOF, duration="
                                + (sLandingDurationMs / 1000)
                                + "s — partial head evict, fresh link, wahi gaana");
                        FluteAudioCache.evictPartialHead(
                                getApplicationContext(), rescueVid);
                        FluteStreamResolver.markStreamFailed(rescueVid);
                        sLandingGuardEligible = false;
                        if (!seekTimelineToQueueIndex(
                                rescueIndex, +1, 0)) {
                            playQueueEntryAt(rescueIndex, +1);
                        }
                        return;
                    }
                    DiagnosticsLog.log("STATE",
                            "premature AUTO rescue budget khatam \""
                            + sLandingVideoId
                            + "\" — wahi gaana park, auto-next nahi");
                    sLandingGuardEligible = false;
                    if (!seekTimelineToQueueIndex(
                            sLandingIndex, +1, 0)) {
                        playQueueEntryAt(sLandingIndex, +1);
                    }
                    if (player != null) player.pause();
                    return;
                }
                // Har asal landing note karo (placeholder nahi):
                // agli AUTO ka premature faisla isi se hoga.
                if (mediaItem != null && mediaItem.mediaId != null
                        && !FluteQueueTimeline.isPlaceholderMediaId(
                                mediaItem.mediaId)
                        && newIndex >= 0) {
                    long durMs = 0;
                    synchronized (sNativeQueueLock) {
                        if (newIndex < sNativeQueue.size()) {
                            durMs = sNativeQueue.get(newIndex)
                                    .optLong("durationMs", 0);
                        }
                    }
                    if (durMs <= 0 && mediaItem.mediaMetadata != null
                            && mediaItem.mediaMetadata.durationMs != null) {
                        durMs = mediaItem.mediaMetadata.durationMs;
                    }
                    sLandingIndex = newIndex;
                    sLandingVideoId = videoIdOf(mediaItem.mediaId);
                    sLandingAtMs = nowMs;
                    sLandingDurationMs = durMs;
                    sLandingGuardEligible = durMs > 60_000L;
                }
            }
            // Data-usage ginti: asal naya gaana shuru (AUTO/
            // SEEK/REPEAT, placeholder nahi). Pehla gaana
            // PLAYLIST_CHANGED se aata hai, wo isPlaying wala
            // hook gin-ta hai; dono ka dedupe DataUsage me hai.
            if ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                    || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                    || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
                    && mediaItem != null && mediaItem.mediaId != null
                    && !mediaItem.mediaId.isEmpty()
                    && !FluteQueueTimeline.isPlaceholderMediaId(
                            mediaItem.mediaId)
                    && player != null && player.getPlayWhenReady()) {
                FluteDataUsage.noteSongStarted(mediaItem.mediaId,
                        reason == Player
                                .MEDIA_ITEM_TRANSITION_REASON_REPEAT);
            }
            // The item now current dictates the request UA (see
            // sUserAgentByMediaId); unknown items use the default
            // their NewPipe/download URL was fetched with.
            if (mediaItem != null && mediaItem.mediaId != null
                    && !mediaItem.mediaId.isEmpty()) {
                String itemUa = sUserAgentByMediaId.get(mediaItem.mediaId);
                currentUserAgent = itemUa != null && !itemUa.isEmpty()
                        ? itemUa : DEFAULT_UA;
            }
            // Strict Stage 1: timeline index IS queue index.
            // No entry search, no pointer repair.
            int timelineIndex = player != null
                    ? player.getCurrentMediaItemIndex() : -1;
            if (mediaItem != null
                    && FluteQueueTimeline.isPlaceholderMediaId(mediaItem.mediaId)
                    && (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                        || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)) {
                // AUTO/SEEK into an empty-videoId placeholder:
                // skip to a playable entry (repeat-all wraps).
                // Hunt: SEEK was missing — a controller seek onto
                // a placeholder opened its resolver URI, threw,
                // and errored instead of skipping. Direction
                // follows where the seek came from.
                int target;
                synchronized (sNativeQueueLock) {
                    int dir = timelineIndex < sNativeQueueIndex ? -1 : +1;
                    target = findPlayableIndexLocked(timelineIndex + dir, dir);
                    if (target < 0 && sRepeatAll) {
                        target = findPlayableIndexLocked(
                                dir < 0 ? sNativeQueue.size() - 1 : 0, dir);
                    }
                }
                // Little Dark Age 2026-12-26: placeholder par
                // land = gaana skip nahi. Urgent match pehle
                // (park bypass); match mile to wahi gaana
                // bajega, pakka fail par hi neeche wala skip.
                if (holdPlaceholderAndMatch(timelineIndex, target)) {
                    return;
                }
                DiagnosticsLog.log("STATE", "placeholder at index "
                        + timelineIndex + " — skipping to " + target);
                if (target >= 0 && target != timelineIndex) {
                    playQueueEntryAt(target, +1);
                } else if (tryNativeRadioRefill()) {
                    // Audit batch B: AUTO into a placeholder at
                    // the queue END is queue exhaustion — refill
                    // similar songs like ENDED does, instead of
                    // pausing dead on the placeholder. The seed
                    // scan walks back past placeholders to the
                    // song that just played; noRefill/repeat-all
                    // gates inside tryNativeRadioRefill still
                    // refuse where they must.
                    DiagnosticsLog.log("STATE",
                            "placeholder at queue end — radio refill");
                } else {
                    try { player.pause(); } catch (Throwable ignored) {}
                    schedulePausedForegroundHold(true);
                }
                return;
            }
            if ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                    || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                    || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
                    && timelineIndex >= 0) {
                synchronized (sNativeQueueLock) {
                    if (timelineIndex < sNativeQueue.size()
                            && timelineIndex != sNativeQueueIndex) {
                        sNativeQueueIndex = timelineIndex;
                        persistNativeQueueLocked(getApplicationContext());
                    }
                }
            }
            // Trim landing: segment se pehle position ho to
            // trim-start seek (gapless AUTO / REPEAT loop / seek
            // landing), aur trim-end watcher arm. Placeholder
            // upar hi return ho chuka hai; uska match landing
            // dobara yahin aayega.
            applyTrimStartOnTransition(mediaItem);
            armTrimEndWatcher();
            // v1.9.47: heart follows the CURRENT song even with the
            // WebView dead (notification Next / auto-advance).
            {
                boolean heartBefore = isNotificationHeartRed();
                sCurrentVideoId = mediaItem != null ? videoIdOf(mediaItem.mediaId) : "";
                if (isNotificationHeartRed() != heartBefore) {
                    refreshHeartNotifications(getApplicationContext());
                }
            }
            // Every native track landing (first play, auto-advance, and seek)
            // arms the same native prefetch path. The coalescer collapses
            // duplicate callbacks from the explicit Next and player transition.
            // PlayWhenReady gate (2026-12-22 recheck): a paused seek/repeat
            // transition must not re-arm neighbour extraction — nothing is
            // about to play, and every resume path (ACTION_RESUME,
            // notification toggle, parked auto-resume) already re-arms
            // prefetch when playback actually resumes. A normal playing
            // transition (including BUFFERING with play intent) still arms.
            if (timelineIndex >= 0 && sNativeQueueSynced
                    && player != null && player.getPlayWhenReady()) {
                int prefetchFromIndex = timelineIndex;
                String landedVideoId = mediaItem != null
                        ? videoIdOf(mediaItem.mediaId) : "";
                String landedInstanceId = mediaItem != null
                        ? instanceIdOf(mediaItem.mediaId) : "";
                synchronized (sNativeQueueLock) {
                    // ACTION_PLAY can temporarily use a singleton timeline while
                    // the authoritative queue still has the full playlist. Match
                    // the landed item to the native queue before choosing neighbours.
                    int queueMatch = indexOfQueueEntryLocked(
                            landedVideoId, landedInstanceId);
                    if (queueMatch >= 0) prefetchFromIndex = queueMatch;
                }
                scheduleQueueNeighbourPrefetch(prefetchFromIndex, +1);
            }
            // v1.8.13 (BUG 1): TrackChanged backstop — the service's own
            // transition is the one event that ALWAYS fires when the
            // native playlist moves, even with the phone locked and the
            // controller disconnected. When the controller is connected
            // it already reports the move to the web (MainActivity
            // controllerListener), so firing here too would
            // double-deliver; with it disconnected this is the only
            // path, and without it a lockscreen auto-advance left the
            // web pointer on the finished song. REPEAT and
            // PLAYLIST_CHANGED are not moves to a new track (repeat-one
            // restarts the same song; a playlist rebuild is followed by
            // its own seek), so only AUTO / SEEK forward.
            if ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                    || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
                    && mediaItem != null && mediaItem.mediaId != null
                    && !MainActivity.isControllerConnected()) {
                try {
                    MainActivity a = MainActivity.getCurrent();
                    if (a != null) {
                        String vid = videoIdOf(mediaItem.mediaId);
                        String inst = instanceIdOf(mediaItem.mediaId);
                        // Item 7: single delivery vs controller race.
                        if (!claimTrackChangedDelivery(mediaItem.mediaId)) return;
                        DiagnosticsLog.log("STATE", "native transition backstop -> web TrackChanged " + vid + " (no controller)");
                        int idx = player != null
                                ? player.getCurrentMediaItemIndex() : -1;
                        a.callJs("window.__fluteNativeTrackChanged && window.__fluteNativeTrackChanged('"
                                + vid + "', '" + inst + "', " + idx + ", '"
                                + reasonName + "')");
                    } else {
                        DiagnosticsLog.log("STATE", "native transition backstop skipped — no activity");
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    };

    /** Placeholder hold (2026-12-26): entry ka title hai to
     *  urgent match chalao, player pause rakho (card waisa hi),
     *  match par wahi entry bajao; fail/12s timeout par skip
     *  target / radio refill / park — purana terminal raasta.
     *  Pointer beech me badal jaye (user Next/tap) to hold
     *  chup-chaap mar jata hai, match sirf id bhar deta hai.
     *  Title hi na ho to false — caller purana skip karega. */
    /** Hold ab bhi wahi entry par hai? Timeline path me player
     *  index = queue index; manual tap path me player purane
     *  gaane par hota hai, queue pointer hi sach hai. User aage
     *  badha to pointer badal jayega, hold mar jayega. */
    private boolean placeholderStillCurrent(int index) {
        try {
            if (player != null
                    && player.getCurrentMediaItemIndex() == index) {
                return true;
            }
            synchronized (sNativeQueueLock) {
                return sNativeQueueIndex == index;
            }
        } catch (Throwable ignored) { return false; }
    }

    private boolean holdPlaceholderAndMatch(final int index,
                                            final int skipTarget) {
        try {
            final FluteNeighbourIdNative.Candidate candidate;
            synchronized (sNativeQueueLock) {
                if (index < 0 || index >= sNativeQueue.size()) {
                    return false;
                }
                JSONObject e = sNativeQueue.get(index);
                if (e == null
                        || !e.optString("videoId", "").isEmpty()
                        || e.optString("title", "").trim().isEmpty()) {
                    return false;
                }
                candidate = new FluteNeighbourIdNative.Candidate(
                        e.optString("instanceId", ""),
                        e.optString("title", ""),
                        e.optString("artist", ""),
                        e.optLong("durationMs", 0), index);
                sNativeQueueIndex = index;
                persistNativeQueueLocked(getApplicationContext());
            }
            final int gen = ++placeholderHoldGen;
            placeholderHoldIndex = index;
            try { if (player != null) player.pause(); }
            catch (Throwable ignored) {}
            ensureCardPosted("placeholder hold");
            DiagnosticsLog.log("STATE", "placeholder hold index="
                    + index + " \"" + candidate.title
                    + "\" — urgent match, skip nahi");
            final Runnable terminal = () -> {
                if (gen != placeholderHoldGen) return;
                placeholderHoldGen++;
                placeholderHoldIndex = -1;
                // Pointer badal gaya = user aage badh gaya,
                // hold ka skip us par nahi chalega.
                if (!placeholderStillCurrent(index)) {
                    return;
                }
                DiagnosticsLog.log("STATE",
                        "placeholder match fail — skip to "
                        + skipTarget);
                if (skipTarget >= 0 && skipTarget != index) {
                    playQueueEntryAt(skipTarget, +1);
                } else if (tryNativeRadioRefill()) {
                    DiagnosticsLog.log("STATE",
                            "placeholder at queue end — radio refill");
                } else {
                    schedulePausedForegroundHold(true);
                }
            };
            mainHandler.postDelayed(terminal, 12_000L);
            FluteNeighbourIdNative.ensureUrgent(candidate,
                    isOfflineNow(),
                    (cand, videoId, score) -> {
                        mainHandler.removeCallbacks(terminal);
                        applyNativeNeighbourId(cand, videoId);
                        if (gen != placeholderHoldGen) return;
                        placeholderHoldGen++;
                        placeholderHoldIndex = -1;
                        if (!placeholderStillCurrent(index)) {
                            return;
                        }
                        DiagnosticsLog.log("STATE",
                                "placeholder match mil gaya — wahi gaana index="
                                + index);
                        playQueueEntryAt(index, +1);
                    },
                    cand -> {
                        mainHandler.removeCallbacks(terminal);
                        terminal.run();
                    });
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE",
                    "placeholder hold skipped: " + t);
            return false;
        }
    }

    /**
     * v1.8.14: natural-end auto-advance, fully native. Repeat-one
     * restarts the current song (defensive — REPEAT_MODE_ONE normally
     * loops inside ExoPlayer and ENDED never fires); otherwise the
     * next queue entry plays; at the end of the queue repeat-all
     * wraps to index 0 — except a queue with <=1 playable entry,
     * where the wrap would loop the same song forever, so radio is
     * built first (web v1.9.21 parity) — and anything else fetches
     * RDAMVM radio for the song that just ended instead of stopping
     * (tryNativeRadioRefill). The web is never asked. With no synced
     * queue there is nothing to advance to, so playback stops here
     * too (the old forward-to-web fallback is gone by design: it is
     * the path proven broken on 1.8.13).
     */
    private void handleNativeEnded() {
        try {
            // Re-check (2026-12-16): ENDED with playWhenReady=false
            // is a seek-to-end while paused (or a pause landing on
            // the final frame) — auto-advancing here started the
            // next song over the user's pause. Stay ENDED; Play
            // restarts, Next advances, seek-back resumes.
            if (player != null && !player.getPlayWhenReady()) {
                DiagnosticsLog.log("STATE", "native ENDED while paused — not auto-advancing");
                return;
            }
            // The old song ended while a user-tapped advance is
            // still resolving: that advance owns the next song.
            // Advancing here too would bump the generation,
            // discard the tap's resolve and skip a song.
            if (sPendingAdvanceIndex >= 0) {
                DiagnosticsLog.log("STATE", "native ENDED ignored — advance to index "
                        + sPendingAdvanceIndex + " still resolving");
                return;
            }
            // Audit fix (item 7): the same item's ENDED handled
            // twice (listener re-fire / rebuild race) would
            // advance/refill twice. One handling per item inside
            // a short window; a genuine replay ends minutes later.
            String endedId = player != null && player.getCurrentMediaItem() != null
                    ? player.getCurrentMediaItem().mediaId : "";
            long nowMs = System.currentTimeMillis();
            if (endedId != null && !endedId.isEmpty()
                    && endedId.equals(sLastEndedMediaId)
                    && nowMs - sLastEndedAtMs < 1500) {
                DiagnosticsLog.log("STATE", "duplicate native ENDED ignored for " + endedId);
                return;
            }
            sLastEndedMediaId = endedId == null ? "" : endedId;
            sLastEndedAtMs = nowMs;
            if (sRepeatMode == Player.REPEAT_MODE_ONE) {
                if (player != null && player.getCurrentMediaItem() != null) {
                    player.seekTo(0);
                    if (!sUserPaused) player.play();
                    DiagnosticsLog.log("STATE", "native ENDED -> restart (repeat-" + sRepeatModeName + ")");
                    return;
                }
                int idx;
                synchronized (sNativeQueueLock) {
                    if (sNativeQueue.isEmpty()) return;
                    idx = sNativeQueueIndex;
                }
                playQueueEntryAt(idx, +1);
                return;
            }
            int target;
            boolean tryRefill = false;
            synchronized (sNativeQueueLock) {
                // v1.8.14 fix: advance to the next PLAYABLE entry —
                // empty-videoId placeholders are skipped, never
                // removed. Repeat-all wraps to the first playable
                // entry, not blindly to index 0 (index 0 may itself
                // be a placeholder).
                target = findPlayableIndexLocked(sNativeQueueIndex + 1, +1);
                if (target < 0 && sRepeatAll && !sNativeQueue.isEmpty()) {
                    // v1.8.14: a queue with <=1 playable entry has
                    // nothing to loop through — wrapping replays the
                    // same song, so repeat-all looks exactly like
                    // repeat-one (web v1.9.21 fixed this by building
                    // radio here instead; the native wrap bypasses
                    // that fix). Build the session with radio; if
                    // the fetch cannot start, fall through to the
                    // wrap below.
                    if (countPlayableLocked() <= 1 && !sQueueIsPlaylist) {
                        tryRefill = true;
                    } else {
                        target = findPlayableIndexLocked(0, +1);
                        if (target >= 0) {
                            DiagnosticsLog.log("STATE", "native ENDED -> wrap to index " + target + " (repeat-all)");
                        }
                    }
                }
                if (target < 0 && !tryRefill) {
                    // End of queue with no wrap: try the radio
                    // refill (outside the lock, below). If it
                    // cannot start, playback stops here, as today.
                    tryRefill = true;
                }
            }
            if (tryRefill) {
                if (tryNativeRadioRefill()) return;
                // No refill started — keep today's behaviour:
                // repeat-all wraps, anything else stops.
                if (sRepeatAll && !sNativeQueue.isEmpty() && wrapRepeatAll()) return;
                DiagnosticsLog.log("STATE", "native ENDED — end of queue, stopping (no web forward)");
                return;
            }
            playQueueEntryAt(target, +1);
        } catch (Throwable ignored) {
        }
    }

    /** v1.8.14: repeat-all wrap to the first PLAYABLE entry.
     *  Returns false when there is no playable entry at all. */
    private boolean wrapRepeatAll() {
        int wrap;
        synchronized (sNativeQueueLock) {
            wrap = findPlayableIndexLocked(0, +1);
        }
        if (wrap < 0) return false;
        DiagnosticsLog.log("STATE", "native ENDED -> wrap to index " + wrap + " (repeat-all)");
        // Manual-Next wrap fallback (refill unavailable): silence
        // the old song while the wrap target resolves. ENDED /
        // terminal-error wraps are not READY/BUFFERING, untouched.
        pauseOldAudioForManualAdvance("repeat-all wrap");
        playQueueEntryAt(wrap, +1);
        return true;
    }

    /**
     * v1.8.14: RDAMVM radio refill at queue exhaustion — the native
     * half of the web's fillRecommendations(playFirst). Natural end
     * reaches the web refill only while the WebView is alive; once
     * it is frozen (the locked-phone case) the web never runs, so
     * the service fetches similar songs itself instead of stopping
     * after a 1-song search session. Seeds from the last PLAYABLE
     * entry (the song that just ended — the pointer, scanning back
     * past placeholders); fetchRadio already excludes the seed. On
     * success the batch is deduped by videoId against the entries
     * ALREADY in the queue (stacked copies are untouched — dedup
     * only trims the NEW batch), appended with fresh
     * queueInstanceIds, persisted, and the first new entry plays
     * via playQueueEntryAt (which resolves, persists the pointer
     * and fires TrackChanged, so the web learns the new track on
     * sync-back). Returns true when a fetch was started (the play
     * follows async); false when no fetch applies — empty queue, no
     * playable seed, or repeat-all with a loopable queue (>1
     * playable) — and the caller keeps today's stop / wrap
     * behaviour. On fetch failure, an empty batch, or a batch of
     * pure duplicates, nothing is appended: repeat-all falls back
     * to the wrap (looping the one song beats stopping dead, same
     * as the web v1.9.21 fallback), anything else stops, as today.
     *
     * Generation guard: the fetch captures sNativeAdvanceGen and
     * the seed's (index, videoId, instanceId); the callback
     * re-checks all three on the main thread. A fresh sync, a
     * native advance, or an ACTION_PLAY in between moves the
     * generation and/or the pointer, so a stale batch can never
     * append over — or play over — a newer user action.
     * (ACTION_PLAY also bumps the generation now; the seed
     * identity check remains as belt-and-braces.)
     * Runs on the main thread; the network call itself is on
     * InnerTubeClient's background executor with a main-thread
     * callback, exactly like FluteBridge.innerTubeSimilar.
     */

    /** Queue-end refill fail/timeout recovery (2026-12-22): purana
     *  gaana manual Next par pause ho chuka hota hai — refill fail
     *  ho to playback hamesha paused na rahe. Repeat-all wrap,
     *  warna purana gaana resume (READY/BUFFERING paused ho to),
     *  ENDED/IDLE par saaf stop log. Notification/session waisa
     *  hi rehta hai, sirf play state theek hota hai. */
    private void refillFailedRecovery(String why) {
        try {
            if (sUserPaused) {
                DiagnosticsLog.log("REFILL",
                        "refill recovery roka — user pause latch ON");
                return;
            }
            DiagnosticsLog.log("REFILL", "refill recovery: " + why);
            if (sRepeatAll && wrapRepeatAll()) return;
            // Purana gaana loaded hai (tap-silence se paused ya
            // ENDED) to wahi resume/restart — silence se behtar.
            // User pause par ye raasta aata hi nahi (advance/
            // refill user pause se cancel ho jata hai).
            if (player != null
                    && player.getCurrentMediaItem() != null
                    && !FluteQueueTimeline.isPlaceholderMediaId(
                            player.getCurrentMediaItem().mediaId)) {
                int state = player.getPlaybackState();
                if (state == Player.STATE_READY
                        || state == Player.STATE_BUFFERING) {
                    ensureCardPosted("refill recovery resume");
                    player.play();
                    DiagnosticsLog.log("REFILL",
                            "refill fail — purana gaana resume kar diya");
                    return;
                }
                if (state == Player.STATE_ENDED
                        && !sQueueIsPlaylist
                        && wrapRepeatAll()) {
                    // Radio session queue khatm + refill fail:
                    // queue dobara chalana band gaane se behtar
                    // (playlist ka asal end stop hi rahega).
                    DiagnosticsLog.log("REFILL",
                            "refill fail — radio queue wrap kar diya");
                    return;
                }
            }
            DiagnosticsLog.log("REFILL",
                    "refill fail — resume layak state nahi, saaf stop");
        } catch (Throwable t) {
            DiagnosticsLog.log("REFILL", "refill recovery failed: " + t);
        }
    }

    private boolean tryNativeRadioRefill() {
        if (sWebEngineActive) return false;
        // Offline fast-fail moved below the seed read
        // (2026-12-22 cache-share): offline + a fresh shared
        // FluteSimilarNative cache entry for this seed refills
        // with zero network; offline + nothing cached refuses
        // exactly as the audit-batch-B gate did.
        // REFILL gate (2026-12-21 blink log): radio fetch during
        // 403 recovery competed for 4G with the retry extraction.
        // Recovery owns the network until READY/terminal.
        if (!sErrorRetryInFlightMediaId.isEmpty()
                && System.currentTimeMillis() - sErrorRetryStartedAtMs
                        < ERROR_RETRY_TIMEOUT_MS) {
            DiagnosticsLog.log("REFILL",
                    "native radio refill deferred — 403 recovery in flight");
            return false;
        }
        final String seedVideoId;
        final String seedInstanceId;
        final int seedIndex;
        final long gen;
        synchronized (sNativeQueueLock) {
            // Audit Part B: artist/bundle session end stops here —
            // every caller (ENDED, notification/session Next,
            // terminal error, Repeat-2) funnels through this gate.
            if (sQueueNoRefillAtEnd) {
                DiagnosticsLog.log("STATE", "native radio refill refused — artist/bundle queue ended, stopping");
                return false;
            }
            if (sRepeatAll && (countPlayableLocked() > 1 || sQueueIsPlaylist)) return false; // item 25: playlist context wraps, lone tap refills
            seedIndex = findPlayableIndexLocked(sNativeQueueIndex, -1);
            if (seedIndex < 0) return false;
            JSONObject seed = sNativeQueue.get(seedIndex);
            seedVideoId = seed.optString("videoId", "");
            seedInstanceId = seed.optString("instanceId", "");
            if (seedVideoId.isEmpty()) return false;
            gen = sNativeAdvanceGen.get();
        }
        // Audit batch B offline fast-fail, cache-share aware:
        // a fresh RDAMVM fetch cannot succeed with no network;
        // starting it paused the old song (manual Next) and
        // stranded playback until the 12s watchdog recovery.
        // Refusing keeps the old song playing on a manual Next
        // and lets ENDED/terminal callers wrap/stop immediately.
        // BUT a fresh shared cache entry (web similar already
        // fetched this seed) or an in-flight shared fetch is
        // answered with zero new network, so refill proceeds.
        final boolean refillOffline = isOfflineNow();
        if (refillOffline
                && !FluteSimilarNative.hasFreshOrInFlight(seedVideoId)) {
            DiagnosticsLog.log("REFILL",
                    "native radio refill refused — offline, no shared cache (fast-fail)");
            return false;
        }
        if (refillOffline) {
            DiagnosticsLog.log("REFILL",
                    "native radio refill offline but shared similar cache/in-flight for \""
                            + seedVideoId + "\" — serving without network");
        }
        long refillNowMs = System.currentTimeMillis();
        if (seedVideoId.equals(sRadioRefillSeed)
                && sRadioRefillGen == gen
                && refillNowMs - sRadioRefillAtMs < 30000) {
            DiagnosticsLog.log("STATE", "native radio refill already fetching for \""
                    + seedVideoId + "\" — not starting another");
            // A manual Next joining an in-flight fetch silences
            // the old song too (ENDED re-fires are untouched).
            pauseOldAudioForManualAdvance("queue-end radio refill (joined)");
            return true;
        }
        sRadioRefillSeed = seedVideoId;
        sRadioRefillAtMs = refillNowMs;
        sRadioRefillGen = gen;
        // Manual Next at the queue end (notification/headphone/
        // Repeat-2 double) reaches here with the old song still
        // sounding — silence it while radio fetches, same as a
        // window-miss advance. Natural-end/terminal callers are
        // ENDED/IDLE, so the helper leaves them untouched. The
        // fetch callback play()s the first new entry; on failure
        // the repeat-all wrap plays, else the card stays paused
        // (Play resumes the old song).
        pauseOldAudioForManualAdvance("queue-end radio refill");
        int radioRefills = DiagnosticsLog.count("native-radio-refill");
        int seedRefills = DiagnosticsLog.count("native-radio-seed:" + seedVideoId);
        DiagnosticsLog.log("REFILL", "native radio refill #" + radioRefills
                + ": RDAMVM via shared FluteSimilarNative cache for \"" + seedVideoId + "\" (seed refill #"
                + seedRefills + ")"
                + (seedRefills >= 3 ? " — LOOP? same seed refilled " + seedRefills + "x" : ""));
        // Watchdog: radio fetch 12s me jawab na de to refill state
        // saaf karke recovery — paused-at-queue-end stall nahi.
        // Callback pehle aa jaye to state clear ho chuka hoga aur
        // ye no-op rahega (seed+at+gen teeno match chahiye).
        mainHandler.postDelayed(() -> {
            if (seedVideoId.equals(sRadioRefillSeed)
                    && sRadioRefillAtMs == refillNowMs
                    && sRadioRefillGen == gen
                    && gen == sNativeAdvanceGen.get()) {
                sRadioRefillSeed = "";
                sRadioRefillAtMs = 0;
                sRadioRefillGen = -1;
                // Audit batch B: bump the advance generation
                // BEFORE recovery. Without it the late radio
                // callback still matched gen, appended its batch
                // and jumped playback to the refill song seconds
                // after recovery had resumed the old one.
                sNativeAdvanceGen.incrementAndGet();
                DiagnosticsLog.log("REFILL",
                        "native radio refill TIMEOUT 12s seed=\""
                                + seedVideoId + "\" — recovery");
                refillFailedRecovery("refill timeout 12s");
            }
        }, 12_000L);
        try {
        // Cache-share (2026-12-22): refill goes through
        // FluteSimilarNative — the SAME per-seed 10min cache +
        // in-flight dedupe the bridge similar path uses. Same
        // seed from web similar + queue-end refill = one RDAMVM
        // fetch total; cache hit = zero network (works offline);
        // no enrich race, so append is never delayed by iTunes.
        // Payload callback may arrive synchronously (cache hit)
        // on this thread, so hop to mainHandler: the append /
        // playQueueEntryAt body below assumes the main thread,
        // exactly as the old getRadio main-thread callback did.
        // The 12s watchdog above still bounds a hung fetch and
        // refillFailedRecovery behaviour is unchanged.
        FluteSimilarNative.requestForRefill(sRadioClient, seedVideoId,
                refillOffline, payloadJson -> mainHandler.post(() -> {
            try {
                if (gen != sNativeAdvanceGen.get()) {
                    DiagnosticsLog.log("ENGINE", "stale radio batch discarded for \"" + seedVideoId + "\" (generation moved)");
                    return;
                }
                JSONObject payload = new JSONObject(
                        payloadJson == null ? "{}" : payloadJson);
                String refillError = payload.optString("error", "");
                org.json.JSONArray refillTracks =
                        payload.optJSONArray("tracks");
                if (!refillError.isEmpty() || refillTracks == null
                        || refillTracks.length() == 0) {
                    DiagnosticsLog.log("STATE", "native radio refill: empty/failed for \"" + seedVideoId + "\""
                            + (!refillError.isEmpty() ? " (" + refillError + ")" : "")
                            + " — recovery");
                    refillFailedRecovery("empty/failed batch");
                    return;
                }
                final int[] out = new int[]{-1, 0}; // firstNewIndex, appended
                synchronized (sNativeQueueLock) {
                    // Audit Part B: entered an artist/bundle session
                    // (Smart Shuffle off) while fetching — discard.
                    if (sQueueNoRefillAtEnd) {
                        DiagnosticsLog.log("ENGINE", "radio batch discarded — artist/bundle session, no refill at end");
                        return;
                    }
                    // v1.9.46: repeat-all switched on while fetching —
                    // never append radio into a loopable queue.
                    if (sRepeatAll && (countPlayableLocked() > 1 || sQueueIsPlaylist)) {
                        // Repeat-all was switched on while fetching:
                        // discard the batch but still WRAP — the
                        // song already ended, returning silently
                        // left playback stuck at ENDED.
                        DiagnosticsLog.log("ENGINE", "radio batch discarded — repeat-all now on, wrapping");
                        wrapRepeatAll();
                        return;
                    }
                    // Seed check: the queue must still be the one
                    // this fetch was seeded from — same pointer,
                    // same entry (see the generation-guard note
                    // above).
                    if (sNativeQueueIndex != seedIndex) {
                        DiagnosticsLog.log("ENGINE", "stale radio batch discarded for \"" + seedVideoId + "\" (pointer moved)");
                        return;
                    }
                    JSONObject seedNow = seedIndex < sNativeQueue.size() ? sNativeQueue.get(seedIndex) : null;
                    if (seedNow == null
                            || !seedVideoId.equals(seedNow.optString("videoId", ""))
                            || !seedInstanceId.equals(seedNow.optString("instanceId", ""))) {
                        DiagnosticsLog.log("ENGINE", "stale radio batch discarded for \"" + seedVideoId + "\" (seed changed)");
                        return;
                    }
                    // Dedup the NEW batch against entries already
                    // queued. Stacked copies already in the queue
                    // are untouched — only the incoming batch is
                    // trimmed.
                    Set<String> queued = new HashSet<>();
                    for (JSONObject e : sNativeQueue) {
                        if (e != null) queued.add(e.optString("videoId", ""));
                    }
                    out[0] = sNativeQueue.size();
                    for (int ti = 0; ti < refillTracks.length(); ti++) {
                        JSONObject t = refillTracks.optJSONObject(ti);
                        if (t == null) continue;
                        String tVideoId = t.optString("videoId", "");
                        if (tVideoId.isEmpty()) continue;
                        if (queued.contains(tVideoId)) continue;
                        JSONObject e = new JSONObject();
                        e.put("videoId", tVideoId);
                        e.put("instanceId", UUID.randomUUID().toString());
                        // Raw title/artist identity kept; enriched
                        // iTunes cover (when the shared cache has
                        // one) wins over the raw YT thumbnail.
                        e.put("title", t.optString("title", ""));
                        e.put("artist", t.optString("artist", ""));
                        String tArt = t.optString("artworkUrl", "");
                        e.put("artworkUrl", !tArt.isEmpty() ? tArt
                                : t.optString("thumbnail", ""));
                        long tDurSec = t.optLong("duration", 0);
                        e.put("durationMs", tDurSec > 0 ? tDurSec * 1000 : 0);
                        sNativeQueue.add(e);
                        queued.add(tVideoId);
                        out[1]++;
                    }
                    if (out[1] == 0) {
                        // Audit batch B: all-duplicates is a
                        // refill FAILURE, not a stop — the old
                        // song was paused by the manual Next that
                        // started this fetch. Flag it and recover
                        // after the lock (wrap / resume), exactly
                        // like the empty-batch path.
                        out[0] = -2;
                    } else {
                        persistNativeQueueLocked(getApplicationContext());
                    }
                }
                if (out[0] == -2) {
                    DiagnosticsLog.log("STATE", "native radio refill: batch all duplicates for \"" + seedVideoId + "\" — recovery");
                    refillFailedRecovery("refill batch all duplicates");
                    return;
                }
                DiagnosticsLog.log("REFILL", "native radio refill appended " + out[1]
                        + " tracks, playing index " + out[0]
                        + " (session radio refills " + DiagnosticsLog.countOf("native-radio-refill") + ")");
                sRefillOriginSeedIndex = seedIndex;
                sRefillOriginFirstNewIndex = out[0];
                playQueueEntryAt(out[0], +1);
            } catch (Throwable t) {
                DiagnosticsLog.log("ENGINE", "native radio refill failed: " + t);
                if (gen == sNativeAdvanceGen.get()) {
                    refillFailedRecovery("refill exception");
                }
            } finally {
                if (seedVideoId.equals(sRadioRefillSeed)
                        && sRadioRefillAtMs == refillNowMs
                        && sRadioRefillGen == gen) {
                    sRadioRefillSeed = "";
                    sRadioRefillAtMs = 0;
                    sRadioRefillGen = -1;
                }
            }
        }));
        } catch (Throwable t) {
            if (sRadioRefillGen == gen) {
                sRadioRefillSeed = "";
                sRadioRefillAtMs = 0;
                sRadioRefillGen = -1;
            }
            DiagnosticsLog.log("ENGINE", "native radio refill could not start: " + t);
            return false;
        }
        return true;
    }

    // Blink audit (2026-12-20 night): signature of the last
    // card layout actually published. ON in updateCustomLayout
    // after a successful setCustomLayout; OFF (null) whenever
    // the session is (re)built, so a fresh session always gets
    // its layout; no expiry — any visible change (icon, heart,
    // title, artist, artwork, duration, item, engine) changes
    // the signature and publishes. Readers: updateCustomLayout
    // only. Position/state are deliberately excluded: the
    // icon already encodes play/pause, and Media3's own
    // manager updates cover buffering/seek/position, so a
    // buffering flap or the onIsPlayingChanged +
    // onPlayWhenReadyChanged pair no longer re-posts the
    // identical card twice per pause/play.
    private volatile String lastLayoutSignature = null;

    private String cardLayoutSignature(boolean isPlaying) {
        try {
            MediaMetadata meta = optimisticCardMetadata();
            String source = "optimistic";
            if (meta == null) {
                meta = webEngineMetadata();
                source = "web";
            }
            String mediaId = "";
            if (meta == null) {
                source = "native";
                if (player != null) {
                    meta = player.getMediaMetadata();
                    MediaItem cur = player.getCurrentMediaItem();
                    if (cur != null && cur.mediaId != null) {
                        mediaId = cur.mediaId;
                    }
                }
            }
            String title = meta != null && meta.title != null
                    ? meta.title.toString() : "";
            String artist = meta != null && meta.artist != null
                    ? meta.artist.toString() : "";
            String artwork = meta != null && meta.artworkUri != null
                    ? meta.artworkUri.toString() : "";
            long duration = meta != null && meta.durationMs != null
                    ? meta.durationMs : 0;
            return source + "\u001f" + isPlaying + "\u001f"
                    + isNotificationHeartRed() + "\u001f" + mediaId
                    + "\u001f" + title + "\u001f" + artist
                    + "\u001f" + artwork + "\u001f" + duration
                    + "\u001f" + sWebEngineActive
                    + "\u001f" + sWebEnginePlaying;
        } catch (Throwable ignored) {
            return null; // never dedupe on a failed signature
        }
    }

    private void updateCustomLayout(boolean isPlaying) {
        if (mediaSession == null) return;
        String signature = cardLayoutSignature(isPlaying);
        if (signature != null && signature.equals(lastLayoutSignature)) {
            return; // identical card already published — no blink
        }
        try {
            mediaSession.setCustomLayout(buildCustomLayout(isPlaying));
            lastLayoutSignature = signature;
        } catch (Throwable ignored) {
            // A layout refresh must never break playback. The
            // signature stays unpublished so the next call retries.
        }
    }

    /** Artwork retry (40-audit): the provider's photo load failed
     *  transiently and no player event will re-post the card, so
     *  force exactly one rebuild (same design/buttons/heart) to
     *  re-run the artwork load. Main thread. */
    void forceCardRefreshForArtwork() {
        lastLayoutSignature = null;
        updateCustomLayout(showPauseIcon());
    }


    /** Repeat 2 double-tap gate: true on the second tap within
     *  5s on the same track (and resets, so a third tap is a
     *  fresh single restart on the new song — web parity). The
     *  gate itself is FluteRepeatNative, shared with the in-app
     *  buttons via the bridge, so a notification tap followed by
     *  an in-app tap (or reverse) inside the window is one double,
     *  not two singles. Track key is the current mediaId
     *  ("videoId#instanceId", the web's canonical key); with no
     *  live item the bare current videoId is the best key left —
     *  a mismatch against an in-app-armed key reads as a safe
     *  single restart, never a wrong advance. */
    private boolean repeat2DoubleTap(boolean next) {
        String trackKey = "";
        try {
            if (player != null && player.getCurrentMediaItem() != null) {
                trackKey = player.getCurrentMediaItem().mediaId;
            }
        } catch (Throwable ignored) {
        }
        if (trackKey == null || trackKey.isEmpty()
                || "flute-web-engine".equals(trackKey)) {
            trackKey = sCurrentVideoId == null ? "" : sCurrentVideoId;
        }
        return FluteRepeatNative.onTap(next, trackKey);
    }

    /** Restart the current song (repeat-one / Repeat-2 single
     *  tap). With no live item, replay the queue's current entry. */
    private void restartCurrentForRepeat(String surface) {
        try {
            if (player != null && player.getCurrentMediaItem() != null
                    && player.getPlaybackState() == Player.STATE_IDLE) {
                // Errored player: seekTo(0)+play() does nothing.
                // Reload the queue pointer entry fresh instead.
                int idx;
                synchronized (sNativeQueueLock) { idx = sNativeQueueIndex; }
                playQueueEntryAt(idx, +1);
                return;
            }
            if (player != null && player.getCurrentMediaItem() != null) {
                // Latest tap wins: a pending advance / radio refill
                // resolving in the background must not land after
                // this restart and hijack it.
                cancelPendingLoad(surface + " restart");
                // Morning hunt A (E49 parity): a restart while
                // PAUSED stays paused — notification/session
                // repeat-one Next, Repeat-2 single tap and Prev-
                // at-start forced play() on a song the user had
                // paused (web restartCurrent already preserves
                // pause). ENDED still restarts playing (the
                // v1.8.23 double-back stuck-at-0:00 case), and a
                // buffering load keeps its playWhenReady intent.
                boolean restartPlaying = player.getPlayWhenReady()
                        || player.getPlaybackState() == Player.STATE_ENDED;
                noteErrorRetrySeek(player.getCurrentMediaItem().mediaId, 0);
                clearWebEngineMode("native restart");
                sNativePlaying = true;
                player.seekTo(0);
                if (restartPlaying) player.play();
                DiagnosticsLog.log("NOTIF", surface + " -> restart (repeat-" + sRepeatModeName + ")");
                return;
            }
            int idx;
            synchronized (sNativeQueueLock) {
                if (sNativeQueue.isEmpty()) {
                    DiagnosticsLog.log("NOTIF", surface + " — repeat-" + sRepeatModeName
                            + ", no queue entry to restart");
                    return;
                }
                idx = sNativeQueueIndex;
            }
            playQueueEntryAt(idx, +1);
        } catch (Throwable ignored) {
        }
    }

    /** v1.8.33 Repeat 2 double Next: the native queue owner
     *  decides, the web only mirrors via TrackChanged. Advance
     *  to the next playable entry (it then repeats — player
     *  stays REPEAT_MODE_ONE, so natural end repeats that same
     *  song, never the whole playlist). At the last song of a
     *  playlist/pure queue the explicit second Next wraps to
     *  the first playable entry of that same queue and repeats
     *  it — before, it restarted the last song forever (Next
     *  stuck there; the web path even paused/stopped). A
     *  1-song playlist restarts itself. Search/radio queue end
     *  runs the radio refill; if no refill can start, restart
     *  current rather than stopping dead. Decision table:
     *  FluteRepeatNative.advanceTarget. */
    private void repeat2AdvanceNext(String surface) {
        int target;
        int current;
        boolean pureQueue = sQueueIsPlaylist || sQueueNoRefillAtEnd;
        synchronized (sNativeQueueLock) {
            current = sNativeQueueIndex;
            boolean[] playable = new boolean[sNativeQueue.size()];
            for (int i = 0; i < sNativeQueue.size(); i++) {
                JSONObject e = sNativeQueue.get(i);
                playable[i] = e != null
                        && !e.optString("videoId", "").isEmpty();
            }
            target = FluteRepeatNative.advanceTarget(
                    playable, current, pureQueue);
        }
        if (target >= 0 && target != current) {
            DiagnosticsLog.log("NOTIF", surface
                    + " — repeat-2 second Next within 5s, advancing to index "
                    + target + (target < current
                            ? " (playlist last -> first, wahi repeat hoga)"
                            : ""));
            advanceToQueueIndex(target, +1);
            return;
        }
        if (target == current) {
            // Lone playable entry of a pure queue: nowhere to
            // advance, restart it (it keeps repeating).
            DiagnosticsLog.log("NOTIF", surface
                    + " — repeat-2 second Next, ek hi gaana playlist me, wahi restart");
            restartCurrentForRepeat(surface);
            return;
        }
        DiagnosticsLog.log("NOTIF", surface + " — repeat-2 second Next within 5s at queue end, radio refill");
        if (tryNativeRadioRefill()) return;
        restartCurrentForRepeat(surface);
    }

    private void onNotificationToggle() {
        clearParkedForNetwork("manual toggle");
        try {
            if (player == null) {
                if (sInstance != this) return; // destroyed service
                // Player build failed earlier: Play retries the
                // build and loads the queue pointer entry instead
                // of being a dead button.
                try { buildPlayer(null); } catch (Throwable ignored) {}
                if (player == null) return;
                int idx;
                synchronized (sNativeQueueLock) { idx = sNativeQueueIndex; }
                playQueueEntryAt(idx, +1);
                return;
            }
            // O4: toggle during a pending advance (old audio
            // paused by the tap, card shows Play + new title)
            // cancels the advance and stays paused — it must not
            // resume the old song under the new title.
            if (sPendingAdvanceIndex >= 0
                    && !player.getPlayWhenReady()) {
                setUserPaused(true, "toggle during advance");
                cancelPendingLoad("notification toggle during advance");
                player.pause();
                return;
            }
            // ENDED first: playWhenReady stays true at ENDED, so
            // checking it first would misread this Play tap as a
            // pause and need a second tap to restart.
            if (player.getPlaybackState() == Player.STATE_ENDED
                    && player.getCurrentMediaItem() != null) {
                // End of queue: card stays up (never-off rule), so
                // Play must restart instead of poking an ENDED
                // player. Cancel any radio refill still fetching
                // so it cannot hijack the restart when it lands.
                setUserPaused(false, "toggle restart explicit");
                cancelPendingLoad("notification toggle restart");
                player.seekTo(0);
                player.play();
            } else if (player.getCurrentMediaItem() == null
                    || player.getMediaItemCount() == 0
                    || player.getPlaybackState() == Player.STATE_IDLE) {
                if (player.getCurrentMediaItem() != null
                        && errorRetryInFlightFor(
                                player.getCurrentMediaItem().mediaId)) {
                    // 2004 retry extraction running: the tap flips
                    // playWhenReady only — pause lands the retry
                    // paused, play lets it land playing. Reloading
                    // the queue entry would compete with the retry.
                    if (player.getPlayWhenReady()) {
                        setUserPaused(true, "toggle pause retry");
                        cancelPendingLoad("notification toggle pause");
                        player.pause();
                    } else {
                        setUserPaused(false, "toggle play retry");
                        player.play();
                    }
                    return;
                }
                // Nothing loaded / errored player: play() alone
                // does nothing — reload the queue pointer entry
                // (fresh resolve, same as ACTION_RESUME).
                int idx;
                synchronized (sNativeQueueLock) { idx = sNativeQueueIndex; }
                setUserPaused(false, "toggle play reload");
                DiagnosticsLog.log("STATE", "toggle play with nothing playable loaded — loading queue index " + idx);
                playQueueEntryAt(idx, +1);
            } else if (player.getPlayWhenReady()) {
                // playWhenReady, not isPlaying: while BUFFERING
                // isPlaying is false, so the old toggle called
                // play() (a no-op) and a buffering song could not
                // be paused from the notification at all.
                // Item 9: pausing cancels a pending advance load.
                setUserPaused(true, "toggle pause");
                cancelPendingLoad("notification toggle pause");
                player.pause();
            } else {
                setUserPaused(false, "toggle play explicit");
                player.play();
                // Resume warms the neighbour (see ACTION_RESUME).
                scheduleQueueNeighbourPrefetch(
                        player.getCurrentMediaItemIndex(), +1);
            }
        } catch (Throwable ignored) {
        }
    }

    private void onNotificationNext() {
        setUserPaused(false, "next tap explicit");
        // v1.8.14: NATIVE QUEUE OWNERSHIP — this tap never reaches the
        // WebView any more. Repeat-one still restarts the current song
        // first (v1.9.18 rule, user 2026-12-06: "even if i click next
        // song start again"). Media3 1.4.1 Player.java:1344-1348:
        // REPEAT_MODE_ONE repeats the current item on natural end, but
        // "Previous" and "Next" behave as in OFF mode — the native
        // advance does NOT stop itself, so the service must check the
        // mode first. Exactly one restart: seekTo(0) + play() on the
        // current item, then return. With no live item (player stopped
        // after a YT fallback, service freshly restarted) repeat-one
        // restarts the queue's current entry instead. Otherwise the
        // next entry in the authoritative native queue plays (resolved
        // on a background thread, then played natively). At the end of
        // the queue — or with no queue at all — the tap does NOTHING:
        // the old forwardToWeb("next") is gone by design (it is the
        // path proven broken on 1.8.13: most lockscreen Next taps died
        // with a frozen WebView). The [prev, current, next, next2]
        // window is deliberately NOT consulted: decisions use the
        // authoritative queue, never the window.
        try {
            if (sRepeatTwo) {
                if (repeat2DoubleTap(true)) repeat2AdvanceNext("notification next");
                else restartCurrentForRepeat("notification next");
                return;
            }
            if (sRepeatMode == Player.REPEAT_MODE_ONE) {
                restartCurrentForRepeat("notification next");
                return;
            }
        } catch (Throwable ignored) {
        }
        int target;
        boolean refillAtEnd = false;
        synchronized (sNativeQueueLock) {
            // v1.8.14 fix: next PLAYABLE entry — empty-videoId
            // placeholders are skipped, never removed.
            target = findPlayableIndexLocked(sNativeQueueIndex + 1, +1);
            if (target < 0 && sRepeatAll
                    && (countPlayableLocked() > 1 || sQueueIsPlaylist)) {
                // v1.8.23: repeat-all wraps on natural end but the
                // notification Next tap at the last track did
                // nothing (log 2026-12-13 09:40, six dead taps) —
                // wrap to the first playable entry, like the
                // in-app Next. Audit (shuffle/repeat): only a
                // LOOPABLE queue wraps — a 1-song lone tap refills
                // similar songs (web parity), a 1-song playlist
                // loops itself.
                target = findPlayableIndexLocked(0, +1);
                if (target >= 0) {
                    DiagnosticsLog.log("NOTIF", "notification next — repeat-all wrap to index " + target);
                }
            }
            if (target < 0) refillAtEnd = true;
        }
        if (refillAtEnd) {
            // Audit (shuffle/repeat): manual Next at the queue end
            // refills similar songs, like the in-app Next / cover
            // swipe / natural end — it used to be a dead tap here.
            // If no refill can start, repeat-all still wraps
            // (1-song lone fallback), anything else does nothing.
            if (tryNativeRadioRefill()) {
                DiagnosticsLog.log("NOTIF", "notification next — end of native queue, radio refill");
            } else if (sRepeatAll && wrapRepeatAll()) {
                DiagnosticsLog.log("NOTIF", "notification next — refill unavailable, repeat-all wrap");
            } else {
                // Session Next jaisa: dead click nahi, wahi
                // gaana restart, asar dikhe.
                DiagnosticsLog.log("NOTIF", "notification next — queue end, refill nahi, wahi gaana restart");
                restartCurrentForRepeat("notification next queue end");
            }
            return;
        }
        DiagnosticsLog.log("NOTIF", "notification next — advancing to index " + target);
        advanceToQueueIndex(target, +1);
    }

    private void onNotificationPrev() {
        setUserPaused(false, "prev tap explicit");
        // v1.8.14: NATIVE QUEUE OWNERSHIP — same as onNotificationNext:
        // no forwardToWeb anywhere in this path. The 3s restart rule
        // is unchanged (position > 3000ms -> seekTo(0)); otherwise the
        // previous entry in the authoritative native queue plays. At
        // the start of the queue — or with no queue at all — the tap
        // does nothing. The old forwardToWeb("prev-back") is gone by
        // design: on 1.8.13 EVERY previous-song tap went to the WebView
        // and died there when it was frozen.
        // Repeat 2 is Next-only (user 2026-12-22): notification Prev normal.
        try {
            // #10: during a resolve-pending advance the player
            // still shows the OLD song's position (>3s), so the
            // restart rule restarted the old song instead of
            // stepping back from the pending pointer (which
            // playQueueEntryAt already moved). Skip the rule
            // while pending; the target below is pointer-1.
            if (sPendingAdvanceIndex < 0
                    && player != null
                    && player.getCurrentPosition() > 3000) {
                cancelPendingLoad("notification prev restart");
                // v1.8.23: a restart must actually play — double-back
                // with no previous song left 0:00 stuck paused.
                // Morning hunt A: that was the ENDED case; a song
                // the user deliberately PAUSED mid-way must stay
                // paused at 0 (web seekToStart / E49 parity).
                boolean restartPlaying = player.getPlayWhenReady()
                        || player.getPlaybackState() == Player.STATE_ENDED;
                if (player.getCurrentMediaItem() != null) {
                    noteErrorRetrySeek(
                            player.getCurrentMediaItem().mediaId, 0);
                }
                player.seekTo(0); // restart, like the web's prev
                if (restartPlaying) player.play();
                return;
            }
        } catch (Throwable ignored) {
        }
        int target;
        synchronized (sNativeQueueLock) {
            // v1.8.14 fix: previous PLAYABLE entry — empty-videoId
            // placeholders are skipped backward, never removed.
            target = findPlayableIndexLocked(sNativeQueueIndex - 1, -1);
            if (target < 0 && sRepeatAll) {
                // v1.8.23: same wrap as notification Next — Prev at
                // the first track under repeat-all goes to the last.
                target = findPlayableIndexLocked(sNativeQueue.size() - 1, -1);
                if (target >= 0) {
                    DiagnosticsLog.log("NOTIF", "notification prev — repeat-all wrap to index " + target);
                }
            }
            if (target < 0) {
                // v1.8.31: Prev at queue start (repeat off) was dead
                // (log 2026-12-16 07:24, 3 taps at index 0 in a
                // 4-song playlist; Next worked). Restart the current
                // song — Prev is never a dead button. Repeat-all
                // wrap above is unchanged.
                DiagnosticsLog.log("NOTIF", "notification prev — start of queue, restarting current (index "
                        + sNativeQueueIndex + ", repeat " + sRepeatModeName + ")");
                restartCurrentForRepeat("notification prev");
                return;
            }
        }
        advanceToQueueIndex(target, -1);
    }

    /**
     * v1.8.1: FluteNotificationProvider routes notification taps here
     * directly (its handleCustomCommand returns true), bypassing
     * MediaNotificationManager.sendCustomCommandIfCommandIsAvailable —
     * the availability check that can silently drop a tap whose command
     * is not in the notification controller's available set. Returns
     * true if the action was one of ours.
     */
    /** v1.8.29: optimistic heart — flip filled/outline the instant
     *  the heart is tapped (the web round-trip took ~2s, so the
     *  tap felt dead). The web add/toggle still runs behind it;
     *  its setNotificationHeartedIds sync recomputes the truthful
     *  state, so a no-op/failure ends correct. */
    public static void optimisticHeartFlip(Context ctx) {
        try {
            String vid = sCurrentVideoId;
            if (vid != null && !vid.isEmpty() && sHeartedIdsSynced) {
                synchronized (sHeartedIds) {
                    if (sHeartedIds.contains(vid)) sHeartedIds.remove(vid);
                    else sHeartedIds.add(vid);
                }
            } else if (sHeartedIdsSynced) {
                // Item 18: current track unknown — flipping the
                // fallback boolean would be ignored by the
                // set-based heart and could flip the wrong track
                // once a current id lands. Web sync will set the
                // truthful state; do not guess.
                return;
            } else {
                sNotificationHeartRed = !sNotificationHeartRed;
            }
            refreshHeartNotifications(ctx);
        } catch (Throwable ignored) {
        }
    }

    /** v1.8.24: notification + — web toggles Liked for the current
     *  song and toasts. Playback untouched. */
    void onNotificationAdd() {
        // O3: while the optimistic card shows the NEXT song, the
        // heart/web 'add' still target the OLD song — tapping
        // would like the wrong track under the new title. Ignore
        // until landing (a second or less); heart then targets
        // the song on the card.
        if (optimisticCardLive()) {
            DiagnosticsLog.log("NOTIF",
                    "notification + ignored during advance resolve");
            return;
        }
        DiagnosticsLog.log("NOTIF", "notification + tapped — toggling Liked "
                + DiagnosticsLog.clickSurface(getApplicationContext()));
        optimisticHeartFlip(getApplicationContext());
        MainActivity a = MainActivity.getCurrent();
        if (a != null) {
            a.callJs("window.__fluteNativeCommand && window.__fluteNativeCommand('add')");
        } else {
            // Item 20: activity dead — queue + relaunch instead
            // of flipping the heart with no web toggle behind it.
            queueWebCommandAndRelaunch(getApplicationContext(), "add");
        }
    }

    /** Native-owns-transport (2026-12-20): KeepAlive/headphone
     *  next/prev/toggle taps route HERE when native is the active
     *  engine — never into the WebView (no JS routing/extraction/
     *  refill on those taps; native advances queue/window, web
     *  only mirrors via __fluteNativeTrackChanged). Returns false
     *  when native is not active (YT-fallback/downloaded WebView
     *  playback keeps its JS path — native has no player for it).
     *  Repeat2/sleep/notification design untouched. */
    public static boolean handleTransportCommand(String cmd) {
        try {
            FlutePlaybackService s = sInstance;
            if (s == null || !sNativePlaying) return false;
            final String action;
            if ("next".equals(cmd)) action = CUSTOM_ACTION_NEXT;
            else if ("prev".equals(cmd)) action = CUSTOM_ACTION_PREV;
            else if ("toggle".equals(cmd)) action = CUSTOM_ACTION_TOGGLE;
            else return false;
            DiagnosticsLog.log("NOTIF", "transport " + cmd
                    + " native-owned (WebView passive)");
            s.mainHandler.post(() -> s.handleNotificationAction(action));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    boolean handleNotificationAction(String action) {
        DiagnosticsLog.log("NOTIF", "notification action received: " + action
                + " " + DiagnosticsLog.clickSurface(getApplicationContext()));
        if (sWebEngineActive
                && (CUSTOM_ACTION_NEXT.equals(action)
                        || CUSTOM_ACTION_PREV.equals(action)
                        || CUSTOM_ACTION_TOGGLE.equals(action))) {
            routeWebTransport(CUSTOM_ACTION_NEXT.equals(action) ? "next"
                    : CUSTOM_ACTION_PREV.equals(action) ? "prev"
                    : "toggle");
            return true;
        }
        // A transport tap makes native the active engine again
        // (e.g. card restored after a kill): foreground-hold and
        // restart-restore guards read this flag.
        if (CUSTOM_ACTION_NEXT.equals(action)
                || CUSTOM_ACTION_PREV.equals(action)
                || CUSTOM_ACTION_TOGGLE.equals(action)) {
            sNativePlaying = true;
        }
        if (CUSTOM_ACTION_NEXT.equals(action)) {
            onNotificationNext();
            return true;
        } else if (CUSTOM_ACTION_PREV.equals(action)) {
            onNotificationPrev();
            return true;
        } else if (CUSTOM_ACTION_TOGGLE.equals(action)) {
            onNotificationToggle();
            return true;
        } else if (CUSTOM_ACTION_ADD.equals(action)) {
            onNotificationAdd();
            return true;
        }
        return false;
    }

    private void buildPlayer(String userAgent) {
        if (userAgent != null && !userAgent.isEmpty()) currentUserAgent = userAgent;
        if (player != null) {
            // Audit (2026-12-16): a session build that failed both
            // attempts left mediaSession null forever — every later
            // buildPlayer returned here and the card/headset session
            // never came back. Retry the session on each play while
            // it is missing or only a plain fallback (tier 0): a
            // plain session has no callback, so headset Next/Prev,
            // repeat-one/two and the never-off stop intercept are
            // all dead until it is rebuilt properly.
            if (mediaSession == null || mediaSessionTier == 0) buildSession();
            return;
        }
        // Media3 1.4.1 has no DefaultHttpDataSource.Builder — the correct
        // API is DefaultHttpDataSource.Factory. A fresh Factory is built
        // per data-source request so the UA is read from the volatile
        // currentUserAgent AT REQUEST TIME (v2.7 intent): the track
        // fetched with the ANDROID_VR Oculus UA is played with that SAME
        // UA, without rebuilding the player or breaking the MediaSession
        // binding. A Factory fixed at player creation would stamp the
        // first track's UA on every later track and YouTube's CDN would
        // 403 the mismatched ones (ExoPlayer code 2004).
        // Strict Stage 1: resolver factory always — timeline
        // items are flute-queue:// and resolve just-in-time.
        // NO factory UA — the resolver stamps the per-track fetch
        // UA into DataSpec headers, and DefaultHttpDataSource
        // would otherwise override it with the factory UA after
        // the headers (verified in Media3 source), 403ing the
        // CDN link fetched under a different UA.
        DataSource.Factory httpFactory =
                () -> new DefaultHttpDataSource.Factory()
                        .setAllowCrossProtocolRedirects(true)
                        // Pinned (40-audit): Media3 defaults, explicit
                        // so a library bump cannot silently stretch
                        // a hung stream socket past the stall budget.
                        .setConnectTimeoutMs(8000)
                        .setReadTimeoutMs(8000)
                        .createDataSource();
        DataSource.Factory upstreamFactory;
        {
            // Cache wraps resolver wraps HTTP: a fully cached /
            // downloaded song serves from disk by videoId key
            // without resolving; a cache miss resolves
            // flute-queue:// just-in-time on the loader thread.
            upstreamFactory = new ResolvingDataSource.Factory(
                    httpFactory,
                    new ResolvingDataSource.Resolver() {
                        @Override
                        public DataSpec resolveDataSpec(DataSpec spec)
                                throws IOException {
                            return resolveTimelineDataSpec(spec);
                        }
                    });
            DiagnosticsLog.log("STATE", "queue-owner timeline player (strict Stage 1)"
                    + " built with resolver factory");
        }
        // v1.8.12: OFFLINE CACHE. Wrap the HTTP factory in a
        // CacheDataSource.Factory backed by FluteAudioCache's shared
        // SimpleCache (500 MB LRU, audio-cache/ under getFilesDir()),
        // so every streamed song is written to disk under its videoId
        // key as it plays — no extra network, no extra code path.
        // FluteAudioCache.newCacheDataSourceFactory sets the cache
        // (CacheDataSource.Factory.setCache, CacheDataSource.java:93),
        // the upstream factory (:171) and FLAG_IGNORE_CACHE_ON_ERROR
        // (:236, flag = 1 << 1 :373), so a corrupt cache entry falls
        // back to a plain network stream instead of failing playback.
        // The factory is a DataSource.Factory, so DefaultMediaSource-
        // Factory takes it exactly as it took the HTTP factory
        // (DefaultMediaSourceFactory.java:162-163).
        DataSource.Factory cacheFactory =
                FluteAudioCache.newCacheDataSourceFactory(
                        this, upstreamFactory);
        // Fail-fast on dead stream URLs (2026-12-17 Some Nights
        // 15s): the default policy retries a 403 googlevideo URL
        // 3x with 0/1/2s delays before onPlayerError, so every
        // dead format burned ~4-5s of 000/spinner before the
        // 2004 handler could swap formats. A 403/404/410/416
        // stream URL never heals by retrying the same URL —
        // fatal immediately, handler extracts the alternate.
        // Transient network errors keep default retries.
        DefaultMediaSourceFactory mediaSourceFactory =
                new DefaultMediaSourceFactory(cacheFactory);
        mediaSourceFactory.setLoadErrorHandlingPolicy(
                new DefaultLoadErrorHandlingPolicy() {
                    @Override
                    public long getRetryDelayMsFor(
                            LoadErrorHandlingPolicy.LoadErrorInfo info) {
                        Throwable t = info.exception;
                        while (t != null) {
                            if (t instanceof HttpDataSource
                                    .InvalidResponseCodeException) {
                                int code = ((HttpDataSource
                                        .InvalidResponseCodeException) t)
                                        .responseCode;
                                if (code == 403 || code == 404
                                        || code == 410 || code == 416) {
                                    DiagnosticsLog.log("RECONNECT",
                                            "stream HTTP " + code
                                                    + " — fail-fast, no same-URL retry");
                                    // Synergy 2026-12-23: ye 403
                                    // agle gaane ke PRELOAD par aaya
                                    // tha (current gaana baj raha
                                    // tha), isliye onPlayerError
                                    // kabhi chala hi nahi aur mara
                                    // link URL cache me zinda raha.
                                    // Auto-advance ne wahi link
                                    // khola (age 3m19s < m4a urgent
                                    // 5m), gaana 54s atka. Preload
                                    // 403 bhi asal 403 hai: link
                                    // cache se hatao + format dead
                                    // mark karo, taaki advance fresh
                                    // link le. Current gaane par
                                    // onPlayerError baad me wahi
                                    // kaam dobara karega — dono
                                    // idempotent hain, budget
                                    // yahan nahi kharch hota.
                                    try {
                                        String deadVid = "";
                                        if (info.loadEventInfo != null
                                                && info.loadEventInfo.dataSpec != null
                                                && info.loadEventInfo.dataSpec.key != null) {
                                            deadVid = info.loadEventInfo
                                                    .dataSpec.key;
                                        }
                                        // Media3 1.4.1 LoadErrorInfo has
                                        // no mediaItem field (only
                                        // loadEventInfo / mediaLoadData /
                                        // exception / errorCount) — the
                                        // dataSpec.key above (= videoId,
                                        // the cache key) is the only id
                                        // available here (1.8.81 build
                                        // fail: cannot find symbol
                                        // mediaItem).
                                        if (!deadVid.isEmpty()) {
                                            String deadUrl = info.loadEventInfo != null
                                                    && info.loadEventInfo.dataSpec != null
                                                    && info.loadEventInfo.dataSpec.uri != null
                                                    ? info.loadEventInfo.dataSpec.uri.toString()
                                                    : "";
                                            boolean wasCached = FluteStreamResolver
                                                    .Cache.invalidateIfUrl(
                                                            deadVid, deadUrl);
                                            if (wasCached || FluteStreamResolver
                                                    .Cache.peek(deadVid) == null) {
                                                FluteStreamResolver
                                                        .markStreamFailed(deadVid,
                                                                FluteStreamResolver
                                                                        .formatClassOfUrl(deadUrl));
                                                sRecent403AtMs.put(deadVid,
                                                        System.currentTimeMillis());
                                            }
                                            DiagnosticsLog.log("RECONNECT",
                                                    "dead link cache se hataya \""
                                                    + deadVid + "\" HTTP " + code
                                                    + " (preload/current dono)");
                                        }
                                    } catch (Throwable ignored) {}
                                    return C.TIME_UNSET;
                                }
                                break;
                            }
                            t = t.getCause();
                        }
                        return super.getRetryDelayMsFor(info);
                    }
                });
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(mediaSourceFactory)
                // v1.8.7: LoadControl tuned for music, not video.
                // The defaults (DefaultLoadControl.java 1.4.1:48-80:
                // min/max 50s, bufferForPlayback 2.5s, after-rebuffer
                // 5s, no back buffer) are the direct cause of the
                // ~1s micro-stop on every Next/Prev:
                //  - maxBuffer 50s means the loader only starts on the
                //    NEXT period once the current track is fully
                //    fetched — for a 3-min song that is the last ~50s,
                //    so a Next tap early in the song always seeks to
                //    an item with ~nothing buffered.
                //  - a seek then demands 2.5s buffered before it
                //    resumes (shouldStartPlayback), and 5s after any
                //    rebuffer.
                // New values (all asserts in setBufferDurationsMs
                // pass: 50000 >= 1000, 50000 >= 2000, 180000 >=
                // 50000): maxBuffer 180s fetches the whole current
                // track early and the loader moves on to the next
                // item(s) — audio is ~145kbps, so 180s is ~3MB;
                // resume thresholds of 1s/2s mean a seek resumes as
                // soon as 1s of audio is in. A tap in the first
                // seconds of a song still buffers briefly (the bytes
                // physically have to arrive — one sequential loader),
                // but ~0.3s, not ~1s, and with no second stop.
                // setBackBuffer(30s) keeps the played part behind
                // the playhead so the Prev-restart seekTo(0) is
                // instant. It does NOT preload the previous TRACK
                // (that is the queued prev item's job — a common
                // misreading of this API, corrected here).
                // Speed audit 2026-12-20 (RiMusic comparison):
                // bufferForPlayback is ALREADY 500ms here — below
                // the 650ms an outside diagnosis proposed, and
                // after-rebuffer already 1000ms. Raising to 650
                // or cutting maxBuffer to 50s would make Next
                // SLOWER (50s max stops the loader reaching the
                // next item early — see above). Verified, kept.
                // Buffer-flap fix 2026-12-22 (log 20:58 Humraah:
                // PAUSED/PLAYING flap x6 in 13s on 4G): minBuffer
                // 15s->50s keeps the loader pulling ahead through
                // a network dip instead of easing off at 15s, and
                // after-rebuffer 700ms->2500ms stops the resume-
                // with-0.7s-then-stall-again cycle. Start stays
                // instant (bufferForPlayback 300ms) and maxBuffer
                // stays 180s (next-item preload, see above) — an
                // outside 30-50s maxBuffer suggestion would have
                // SLOWED Next; only the min was below it.
                // Data audit 2026-12-24: maxBuffer 180s->90s.
                // Next-data audit 2026-12-25 (log: 23 gaane
                // 90.8MB, zyada sune bhi nahi): 90s ahead on a
                // fast pipe downloads ~1.6MB past the playhead
                // within seconds; an early skip threw most of
                // it away — ye per-Next 7-9MB ka sabse bada
                // hissa tha. maxBuffer 30s (~0.55MB ahead) +
                // minBuffer 20s anti-stall cushion: network
                // dip par 20s ka sahara, recovery chain peeche
                // hai hi (never-stop). Next instant rehta hai:
                // neighbour precache head disk se shuru karta
                // hai, bufferForPlayback 300ms unchanged.
                .setLoadControl(new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(20_000, 30_000, 300, 2_500)
                        // 2026-12-26: back-buffer 30s -> 10s.
                        // Aage ka 30s cushion (never-stop) waisa
                        // hi; peeche ka hissa sirf chhota seek-
                        // back kaam aata hai, 30s rakhna kul
                        // buffered 60s+ dikhata/kharchta tha.
                        .setBackBuffer(10_000, true)
                        .build())
                .setAudioAttributes(
                        new AudioAttributes.Builder()
                                .setUsage(C.USAGE_MEDIA)
                                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                                .build(),
                        /* handleAudioFocus= */ !isParallelPlay(this))
                .setHandleAudioBecomingNoisy(true) // pause when headphones unplug
                .setWakeMode(C.WAKE_MODE_NETWORK)  // keep streaming with screen off
                .build();
        player.addListener(playerErrorListener);
        player.addListener(layoutListener);
        player.addListener(playbackStateListener); // v1.8.3: ENDED backstop + transition/buffering logs
        // v1.8.9: apply the repeat mode the web asked for (or OFF when
        // the service was recreated after a swipe-away stop — the web
        // re-applies it on the next native play via tryPlayNative).
        // Timeline: effective mode (repeat-all = REPEAT_MODE_ALL on
        // the full timeline; Stage 1 stays ONE/OFF).
        applyEffectiveRepeatMode("player build");
        // Playback speed the web asked for (or the persisted copy
        // after a service recreate — the web also re-sends it).
        try { player.setPlaybackSpeed(sPlaybackSpeed); } catch (Throwable ignored) {}
        // Half Volume before web repin / notification play.
        try { player.setVolume(halfGainFactor(this)); } catch (Throwable ignored) {}
        buildSession();
    }

    /** Build the MediaSession around the existing player (custom
     *  layout + session activity, plain fallback). Split out so a
     *  failed session can be retried without rebuilding the player
     *  (see buildPlayer). */
    private void buildSession() {
        // v1.7.7: session activity (tap-to-open) + custom layout
        // (always-visible prev/play-pause/next). Wrapped so a failure
        // here degrades instead of breaking the player build —
        // buildPlayer is also called from onCreate, where a throw
        // would kill the whole process.
        // Tiers (see mediaSessionTier): a setCustomLayout failure
        // must NOT throw away a session that already has the
        // callback + activity — the old catch released it and
        // built a plain session, permanently losing headset
        // routing / repeat intercepts / tap-to-open for what may
        // have been a transient layout failure.
        if (mediaSession != null && mediaSessionTier == 0) {
            // Rebuilding over a plain fallback: release it first so
            // two sessions never compete for the notification.
            try { mediaSession.release(); } catch (Throwable ignored) {}
            mediaSession = null;
            lastLayoutSignature = null;
        }
        if (mediaSession != null) return;
        try {
            mediaSession = new MediaSession.Builder(this, new SessionPlayer(player))
                    .setSessionActivity(sessionActivityPendingIntent())
                    .setCallback(sessionCallback)
                    .build();
            mediaSessionTier = 1;
        } catch (Throwable t) {
            DiagnosticsLog.log("SESSION", "callback session build failed, plain fallback: " + t);
            try {
                mediaSession = new MediaSession.Builder(this, new SessionPlayer(player)).build();
                mediaSessionTier = 0;
            } catch (Throwable ignored2) {
                DiagnosticsLog.log("SESSION", "plain fallback also failed, mediaSession null: " + ignored2);
                mediaSession = null;
                mediaSessionTier = 0;
            }
            return;
        }
        lastLayoutSignature = null;
        try {
            mediaSession.setCustomLayout(buildCustomLayout(false));
            mediaSessionTier = 2;
        } catch (Throwable t) {
            // Keep the tier-1 session: FluteNotificationProvider
            // builds the notification buttons from buildCustomLayout
            // itself, so the card is unaffected.
            DiagnosticsLog.log("SESSION", "custom layout failed, keeping callback session: " + t);
        }
    }

    /** Record an explicit seek/restart during a retry extraction
     *  so its landing honours it (incl. 0). No-op otherwise. */
    private static void noteErrorRetrySeek(String mediaId, long posMs) {
        if (errorRetryInFlightFor(mediaId)) {
            sErrorRetrySeekPosMs = Math.max(0, posMs);
        }
    }

    /** True while a 2004 retry extraction for this mediaId is
     *  running and inside its timeout. An expired flag reads as
     *  no-retry so toggle/resume reload instead of dead-ending
     *  on a lost callback (the timeout runnable also clears it
     *  and terminal-decides). */
    private static boolean errorRetryInFlightFor(String mediaId) {
        return mediaId != null && !mediaId.isEmpty()
                && mediaId.equals(sErrorRetryInFlightMediaId)
                && System.currentTimeMillis() - sErrorRetryStartedAtMs
                        < ERROR_RETRY_TIMEOUT_MS;
    }

    /** Invalidate any running 2004 retry: generation bump makes
     *  its late callback a no-op, flag/seek/timeout clear. ON:
     *  startErrorRetryExtraction. OFF: callback land, timeout,
     *  explicit play/advance/queue-play, hard stop, task
     *  removal, destroy. Pause/stop/sleep-timer deliberately do
     *  NOT cancel — the retry lands paused (playWhenReady). */
    private void cancelErrorRetry(String reason) {
        if (sErrorRetryInFlightMediaId.isEmpty()) return;
        sErrorRetryGen.incrementAndGet();
        DiagnosticsLog.log("RECONNECT", "2004 retry cancelled (" + reason
                + ") for \"" + sErrorRetryInFlightMediaId + "\"");
        sErrorRetryInFlightMediaId = "";
        sErrorRetryStartedAtMs = 0;
        sErrorRetrySeekPosMs = -1;
        sErrorMaskUntilMs = 0;
        sErrorMaskMediaId = "";
        mainHandler.removeCallbacks(errorRetryTimeoutRunnable);
    }

    /** Terminal-decide an incident (budget exhausted, extraction
     *  failed, handler threw, retry timed out): keep it as a
     *  tombstone instead of removing it. Removal reset the
     *  dedupe key's attempt component (2 -> 0), so a double-fired
     *  error was NOT deduped and restarted the whole budget —
     *  the loop the old comment claimed dedupe prevented; and
     *  extraction-failed left a half-spent incident stranding a
     *  manual replay. Tombstone: stable key, no refresh, fresh
     *  budget after ERROR_RETRY_TOMBSTONE_MS or on READY. */
    private static void tombstoneErrorIncident(String vid) {
        if (vid == null || vid.isEmpty()) return;
        long now = System.currentTimeMillis();
        long[] incident = sErrorRetryIncident.get(vid);
        if (incident == null || incident.length < 3) {
            sErrorRetryIncident.put(vid,
                    new long[]{MAX_ERROR_RETRIES, now, now});
        } else {
            incident[0] = MAX_ERROR_RETRIES;
            incident[2] = now;
        }
    }

    private volatile long errorRetryTimeoutGen = -1;
    /** Lost-callback backstop: extraction watchdog answers at
     *  25s, so 30s here means the callback itself was lost.
     *  Clear the flag (toggle works again), invalidate the late
     *  callback, and terminal-decide exactly like an extraction
     *  failure — YT fallback with a web, native skip without —
     *  instead of IDLE silence forever. User moved on / item
     *  already recovered: clear only, never hijack. */
    private final Runnable errorRetryTimeoutRunnable = () -> {
        if (errorRetryTimeoutGen != sErrorRetryGen.get()
                || sErrorRetryInFlightMediaId.isEmpty()) return;
        String mediaId = sErrorRetryInFlightMediaId;
        sErrorRetryGen.incrementAndGet();
        sErrorRetryInFlightMediaId = "";
        sErrorRetryStartedAtMs = 0;
        sErrorRetrySeekPosMs = -1;
        try {
            MediaItem current = player != null
                    ? player.getCurrentMediaItem() : null;
            int state = player != null ? player.getPlaybackState() : -1;
            if (current == null || !mediaId.equals(current.mediaId)
                    || (state != Player.STATE_IDLE
                        && state != Player.STATE_BUFFERING)) {
                DiagnosticsLog.log("ERROR", "2004 retry timed out for \""
                        + mediaId + "\" — item moved on, cleared only");
                return;
            }
            DiagnosticsLog.log("ERROR", "2004 retry extraction timed out for \""
                    + mediaId + "\" — terminal");
            tombstoneErrorIncident(videoIdOf(mediaId));
            // Stall-origin retry: watchdog must not terminal-
            // decide a second time for the same item.
            disarmStallWatchdog(false);
            handleTerminalError(
                    "ExoPlayer: retry extraction timed out (code 2004) yt-fallback");
        } catch (Throwable t) {
            DiagnosticsLog.log("ERROR", "2004 retry timeout failed: " + t);
        }
    };

    /**
     * 2004 (stale/403 stream URL) handling, load-path fix
     * 2026-12-16. Old path: invalidate + tell the WEB to retry
     * (full tryPlayNative -> ACTION_PLAY singleton rebuild ->
     * neighbour refill churn), once per video per 2 min; the
     * seek-back second 2004 got no retry and fell to the YT
     * iframe (~13s to stable, log 20:28).
     * New path, all native:
     *  1. mark the failed format dead (per-video 30m + global
     *     10m) and purge every cached URL of that format;
     *  2. purge dead non-current window items (same video, or
     *     same dead format) so Prev/Next can never seek back
     *     into the dead URL — the deferred refill rebuilds them
     *     with the alternate format after READY;
     *  3. retry IN PLACE: fresh urgent extraction (health ranking
     *     picks the alternate format; both-dead falls back to
     *     default ranking = one last fresh try), replace only
     *     the current item, preserving mediaId/metadata/position/
     *     queue pointer/window/notification. No web round-trip,
     *     no queue/window rebuild.
     * Budget: MAX_ERROR_RETRIES per incident (READY ends the
     * incident). Opus 2004 -> m4a retry; m4a 2004 -> one more
     * fresh retry; then the plain error goes to the web and YT
     * fallback happens immediately — no extra cycles.
     * Returns true when a native retry was started (web not told).
     */
    /** markFormatDead: ONLY a real HTTP 403/410 from the player
     *  error may dead-mark the format for 30m (audit batch B).
     *  The stall watchdog has no HTTP status — a plain network
     *  stall used to dead-mark a healthy format, so the retry
     *  (and every later play of the song) was steered off it.
     *  Stall still gets the alternate/re-extract recovery,
     *  just without the dead mark / recent-403 stamp. */
    private boolean handleStreamError2004(MediaItem failedItem,
                                          boolean markFormatDead) {
        return handleStreamError2004(failedItem, markFormatDead, false);
    }

    /** clearCachedSpans: 2000 source / parser-renderer error
     *  poisoned partial disk spans se bhi aata hai — wahi spans
     *  retry landing par dobara khulte the aur wahi 2000 phir.
     *  Partial head evict (full download kabhi nahi, evictPartialHead
     *  khud guard karta hai) taaki fresh upstream resolve ho.
     *  Network 2001/2002 par nahi: wahan cache sahi hai, udana
     *  sirf data dobara khayega. */
    private boolean handleStreamError2004(MediaItem failedItem,
                                          boolean markFormatDead,
                                          boolean clearCachedSpans) {
        String tombstoneVid = "";
        try {
            if (player == null || failedItem == null
                    || failedItem.mediaId == null) {
                // Gerua 2026-12-22: this silent return sent the
                // song straight to the iframe with NO native log
                // line naming why — never silent again.
                DiagnosticsLog.log("RECONNECT",
                        "2004 native retry impossible (player="
                        + (player != null) + " item="
                        + (failedItem != null) + " mediaId="
                        + (failedItem != null
                            ? failedItem.mediaId : null)
                        + ") — YT fallback now");
                return false;
            }
            final String vid = videoIdOf(failedItem.mediaId);
            if (vid.isEmpty()) {
                DiagnosticsLog.log("RECONNECT",
                        "2004 native retry impossible (empty videoId, "
                        + "mediaId=" + failedItem.mediaId
                        + ") — YT fallback now");
                return false;
            }
            tombstoneVid = vid;
            // Already recovering this exact item: a second entry
            // (stall stage, double-fired error) must not re-mark,
            // re-purge or burn another budget attempt.
            if (errorRetryInFlightFor(failedItem.mediaId)) {
                DiagnosticsLog.log("RECONNECT", "2004 for \"" + vid
                        + "\" — retry already in flight, no second extraction");
                return true;
            }
            // Tombstoned incident (terminal already decided):
            // duplicate/replay inside the tombstone window goes
            // straight to YT fallback without refreshing any
            // timer; after it, the incident resets fresh below.
            {
                long[] prior = sErrorRetryIncident.get(vid);
                if (prior != null && prior.length >= 3 && prior[2] > 0
                        && System.currentTimeMillis() - prior[2]
                                <= ERROR_RETRY_TOMBSTONE_MS) {
                    DiagnosticsLog.log("RECONNECT", "2004 for \"" + vid
                            + "\" — incident tombstoned, YT fallback now");
                    return false;
                }
            }
            String failedUrl = failedItem.localConfiguration != null
                    && failedItem.localConfiguration.uri != null
                    ? failedItem.localConfiguration.uri.toString() : "";
            String failedClass = FluteStreamResolver.formatClassOfUrl(failedUrl);
            if (failedClass.isEmpty()) {
                String resolved = resolvedFormatFor(failedItem.mediaId);
                if (resolved != null) failedClass = resolved;
            }
            if (failedClass.isEmpty()) {
                // Audit 2026-12-19: trust the cache peek ONLY when
                // it is the failed URL itself. A newer neighbour
                // re-resolve may have replaced the entry with the
                // other format — marking/purging that class on a
                // guess punished a format that never failed.
                FluteStreamResolver.Cache.Entry cached = FluteStreamResolver.Cache.peek(vid);
                if (cached != null
                        && Uri.parse(cached.url).toString()
                                .equals(failedUrl)) {
                    failedClass = cached.formatClass;
                }
            }
            // Explicit = read off the failed URL (or its exact
            // cache entry). Empty here lets markStreamFailed
            // infer per-video-only from last-chosen; an inferred
            // class must never purge cache/window by format.
            boolean explicitClass = !failedClass.isEmpty();
            String marked = markFormatDead
                    ? FluteStreamResolver.markStreamFailed(vid, failedClass)
                    : failedClass;
            // For the plain [PLAY] READY line's reason. Only a
            // real 403/410 earns the stamp (see above).
            if (markFormatDead) {
            if (sRecent403AtMs.size() > 128) {
                long pruneNow = System.currentTimeMillis();
                sRecent403AtMs.entrySet().removeIf(
                        e -> pruneNow - e.getValue() >= RECENT_403_WINDOW_MS);
                // Hard cap even when every entry is recent.
                while (sRecent403AtMs.size() > 256) {
                    String oldestKey = null;
                    long oldestAt = Long.MAX_VALUE;
                    for (java.util.Map.Entry<String, Long> e
                            : sRecent403AtMs.entrySet()) {
                        if (e.getValue() < oldestAt) {
                            oldestAt = e.getValue();
                            oldestKey = e.getKey();
                        }
                    }
                    if (oldestKey == null) break;
                    sRecent403AtMs.remove(oldestKey);
                }
            }
            sRecent403AtMs.put(vid, System.currentTimeMillis());
            }
            FluteStreamResolver.Cache.invalidate(vid);
            if (clearCachedSpans && downloadedUrl(vid) == null) {
                boolean evicted = FluteAudioCache.evictPartialHead(
                        getApplicationContext(), vid);
                DiagnosticsLog.log("CACHE", "2000 source error \""
                        + vid + "\" partial spans "
                        + (evicted ? "clear — fresh upstream"
                                   : "clear nahi (full/none)"));
            }
            int purgedCache = 0; // one-place: no global format purge
            int purgedWindow = 0;
            long now = System.currentTimeMillis();
            long[] incident = sErrorRetryIncident.get(vid);
            if (incident == null || incident.length < 3
                    || now - incident[1] > ERROR_INCIDENT_RESET_MS
                    || (incident[2] > 0
                        && now - incident[2] > ERROR_RETRY_TOMBSTONE_MS)) {
                incident = new long[]{0, now, 0};
                sErrorRetryIncident.put(vid, incident);
            }
            incident[1] = now;
            if (incident[0] >= MAX_ERROR_RETRIES) {
                DiagnosticsLog.log("RECONNECT", "2004 " + marked + " for \"" + vid
                        + "\" — native retry budget exhausted ("
                        + MAX_ERROR_RETRIES + "), YT fallback now"
                        + " (purged cache=" + purgedCache
                        + " window=" + purgedWindow + ")");
                // Tombstone, do not remove (see helper): removal
                // broke the dedupe key and restarted the budget
                // on a double-fired error.
                tombstoneErrorIncident(vid);
                return false;
            }
            if (sErrorRetryIncident.size() > 128) {
                // Bookkeeping must not grow for the whole session.
                sErrorRetryIncident.entrySet().removeIf(
                        e -> now - e.getValue()[1] > ERROR_INCIDENT_RESET_MS);
                while (sErrorRetryIncident.size() > 256) {
                    String oldestKey = null;
                    long oldestAt = Long.MAX_VALUE;
                    for (java.util.Map.Entry<String, long[]> e
                            : sErrorRetryIncident.entrySet()) {
                        if (!vid.equals(e.getKey())
                                && e.getValue()[1] < oldestAt) {
                            oldestAt = e.getValue()[1];
                            oldestKey = e.getKey();
                        }
                    }
                    if (oldestKey == null) break;
                    sErrorRetryIncident.remove(oldestKey);
                }
            }
            incident[0]++;
            final int attempt = (int) incident[0];
            final String failedMediaId = failedItem.mediaId;
            final long resumePosMs = Math.max(0, player.getCurrentPosition());
            DiagnosticsLog.log("RECONNECT", "2004 " + marked + " for \"" + vid
                    + "\" — stream reconnect, in-place retry " + attempt + "/"
                    + MAX_ERROR_RETRIES + " (session reconnect #"
                    + DiagnosticsLog.count("stream-reconnect") + "), fresh alternate format, pos="
                    + resumePosMs + "ms (purged cache=" + purgedCache
                    + " window=" + purgedWindow + ")");
            // Evening hunt 2026-12-18 (Noormahal 403 -> ~2s full
            // re-extraction for the m4a URL the first extraction
            // already had): swap instantly to the stashed alternate
            // when fresh. Counts against the same budget above; if
            // the alternate also 2004s, the next attempt re-extracts
            // (stash is one-shot). Downloaded items never reach
            // here with a stream URL, so no offline path changes.
            // Check download BEFORE taking: take is one-shot and
            // destroys the stash even when we then refuse it.
            if (attempt >= 2) {
                FluteStreamResolver.AudioResult spec =
                        sSpeculativeRetry.remove(vid);
                if (spec != null && spec.url != null
                        && !spec.url.isEmpty()
                        && System.currentTimeMillis() - spec.mintedAtMs
                                < 90_000L) {
                    // Flatline/she-goes-by audit: speculative mint
                    // alt-swap ke saath parallel chala tha, isliye
                    // uska primary wahi format ho sakta hai jo abhi
                    // 403 dekar mara (marked) — wahi reuse karna
                    // doosra 403 pakka karta tha. Dead/same-URL
                    // primary par usi extraction ka live alternate
                    // lo; woh bhi na ho to spec phenko aur neeche
                    // fresh extraction chalega (budget wahi).
                    if (spec.url.equals(failedUrl)
                            || (spec.formatClass != null
                                && spec.formatClass.equals(marked))) {
                        swapResultToLiveAlternate(vid, spec,
                                "2004 speculative");
                    }
                    if (spec.url.equals(failedUrl)
                            || (spec.formatClass != null
                                && spec.formatClass.equals(marked))) {
                        DiagnosticsLog.log("RECONNECT",
                                "2004 speculative link dead format reuse tha ("
                                + spec.formatClass + ") for \"" + vid
                                + "\" — phenka, fresh extraction");
                        spec = null;
                    }
                    MediaItem current = spec == null ? null
                            : player.getCurrentMediaItem();
                    if (current != null
                            && failedMediaId.equals(current.mediaId)) {
                        schedulePausedForegroundHold(true);
                        FluteStreamResolver.Cache.putResult(vid, spec);
                        FluteStreamResolver.noteChosenFormat(
                                vid, spec.formatClass);
                        currentUserAgent = uaOf(spec);
                        putUa(failedMediaId, uaOf(spec));
                        int index = player.getCurrentMediaItemIndex();
                        ensureCardPosted("2004 speculative landing");
                        player.seekTo(index, resumePosMs);
                        player.prepare();
                        // Recovery intent: stale pause se
                        // playWhenReady gira ho tab bhi baje;
                        // user pause intent saaf kar chuka hota.
                        if (!sUserPaused
                                && (player.getPlayWhenReady()
                                || recoveryIntentActiveFor(failedMediaId))) {
                            player.play();
                        }
                        DiagnosticsLog.log("RECONNECT",
                                "2004 speculative fresh link for \""
                                + vid + "\" landed instantly (minted "
                                + (System.currentTimeMillis()
                                        - spec.mintedAtMs)
                                + "ms ago, no sequential extraction) pos="
                                + resumePosMs + "ms");
                        reconcileTimeline("2004+retry");
                        return true;
                    }
                }
            }
            MediaItem curForAlt = player.getCurrentMediaItem();
            FluteStreamResolver.AudioResult alt =
                    curForAlt != null && failedMediaId.equals(curForAlt.mediaId)
                            ? FluteStreamResolver.takeFreshAlternate(vid, marked)
                            : null;
            if (alt != null) {
                MediaItem current = player.getCurrentMediaItem();
                if (current != null && failedMediaId.equals(current.mediaId)) {
                    schedulePausedForegroundHold(true);
                    // alt.mintedAtMs = first extraction's mint:
                    // an alternate swapped in minutes later is
                    // that old, not fresh (audit 2026-12-19).
                    FluteStreamResolver.Cache.putResult(vid, alt);
                    FluteStreamResolver.noteChosenFormat(vid, alt.formatClass);
                    currentUserAgent = uaOf(alt);
                    putUa(failedMediaId, uaOf(alt));
                    // Timeline item keeps its flute-queue:// URI;
                    // seek+prepare re-opens it and the resolver
                    // cache-hits the alternate just stashed.
                    int index = player.getCurrentMediaItemIndex();
                    ensureCardPosted("2004 alternate landing");
                    player.seekTo(index, resumePosMs);
                    player.prepare();
                    if (!sUserPaused
                            && (player.getPlayWhenReady()
                            || recoveryIntentActiveFor(failedMediaId))) {
                        player.play();
                    }
                    DiagnosticsLog.log("RECONNECT", "2004 instant alternate for \""
                            + vid + "\": " + marked + " -> " + alt.formatClass
                            + " itag=" + alt.itag
                            + " (stashed from first extraction, no re-extract)"
                            + " pos=" + resumePosMs + "ms");
                    // Mint the next fresh link NOW, in parallel
                    // with the alt's first bytes (see
                    // sSpeculativeRetry). Speculative lane
                    // (pattern audit 2026-12-22: the background
                    // lane queued it behind depth-2 neighbour
                    // warming); holder/cancel semantics unchanged
                    // — a user Next tap still cancels it via
                    // cancelStale, and an alt 403 still
                    // joins/promotes it in
                    // startErrorRetryExtraction.
                    sSpeculativeRetry.remove(vid);
                    FluteStreamResolver.extractAudioSpeculative(vid, specResult -> {
                        if (specResult != null && specResult.url != null
                                && !specResult.url.isEmpty()) {
                            // Bound the map (pattern audit
                            // 2026-12-22): a healthy alt never
                            // consumes its entry, so without this
                            // every 403 incident leaked one entry
                            // for the whole session. Evict entries
                            // past the 90s read cap on put, then
                            // hard-cap oldest-first like
                            // stashAlternate (never the entry just
                            // put). mintedAtMs is the extraction
                            // start on both legs, same stamp the
                            // read cap uses.
                            long specNowMs = System.currentTimeMillis();
                            sSpeculativeRetry.entrySet().removeIf(
                                    e -> specNowMs - e.getValue().mintedAtMs
                                            >= 90_000L);
                            sSpeculativeRetry.put(vid, specResult);
                            while (sSpeculativeRetry.size() > 32) {
                                String oldestKey = null;
                                long oldestAt = Long.MAX_VALUE;
                                for (java.util.Map.Entry<String,
                                        FluteStreamResolver.AudioResult> e
                                        : sSpeculativeRetry.entrySet()) {
                                    if (!vid.equals(e.getKey())
                                            && e.getValue().mintedAtMs
                                                    < oldestAt) {
                                        oldestAt = e.getValue().mintedAtMs;
                                        oldestKey = e.getKey();
                                    }
                                }
                                if (oldestKey == null) break;
                                sSpeculativeRetry.remove(oldestKey);
                            }
                            DiagnosticsLog.log("RECONNECT",
                                    "2004 speculative fresh link ready for \""
                                    + vid + "\" (alt healthy ho to use nahi hoga)");
                        }
                    }, false);
                    reconcileTimeline("2004+retry");
                    return true;
                }
            }
            startErrorRetryExtraction(vid, failedMediaId, resumePosMs, marked);
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("ERROR", "2004 handler failed: " + t);
            // A throw after the budget increment (instant-alt
            // replace etc.) must not leave a half-spent incident
            // stranding the next replay.
            tombstoneErrorIncident(tombstoneVid);
            return false;
        }
    }

    /** One in-place retry extraction (see handleStreamError2004). */
    private void startErrorRetryExtraction(final String vid,
                                           final String failedMediaId,
                                           final long resumePosMs,
                                           final String failedClass) {
            // Fresh extraction, urgent: bypasses the stream-URL
            // cache entirely; format health picks the alternate.
            // The error left the player IDLE and Media3 demoted /
            // cancelled the card — hold + re-post it across the
            // extraction instead of the card vanishing until the
            // retry lands (~3s in the live report).
            schedulePausedForegroundHold(true);
            final long gen = sErrorRetryGen.incrementAndGet();
            sErrorRetryInFlightMediaId = failedMediaId;
            sErrorRetryStartedAtMs = System.currentTimeMillis();
            sErrorRetrySeekPosMs = -1;
            errorRetryTimeoutGen = gen;
            mainHandler.removeCallbacks(errorRetryTimeoutRunnable);
            mainHandler.postDelayed(errorRetryTimeoutRunnable,
                    ERROR_RETRY_TIMEOUT_MS);
            FluteStreamResolver.extractAudio(vid, result -> {
                if (gen != sErrorRetryGen.get()) {
                    // Superseded (explicit play/advance, newer
                    // retry, timeout): never land, never clear
                    // the newer retry's flag.
                    DiagnosticsLog.log("ERROR", "2004 retry discarded for \""
                            + vid + "\" — superseded");
                    return;
                }
                sErrorRetryInFlightMediaId = "";
                sErrorRetryStartedAtMs = 0;
                mainHandler.removeCallbacks(errorRetryTimeoutRunnable);
                final long explicitSeekPosMs = sErrorRetrySeekPosMs;
                sErrorRetrySeekPosMs = -1;
                try {
                    if (player == null) return;
                    MediaItem current = player.getCurrentMediaItem();
                    if (current == null
                            || !failedMediaId.equals(current.mediaId)) {
                        // User moved on during extraction — never
                        // hijack the new song with this retry.
                        DiagnosticsLog.log("ERROR", "2004 retry discarded for \""
                                + vid + "\" — current item changed");
                        return;
                    }
                    if (result == null || result.url == null
                            || result.url.isEmpty()) {
                        DiagnosticsLog.log("ERROR", "2004 retry extraction failed for \""
                                + vid + "\" — terminal");
                        tombstoneErrorIncident(vid);
                        disarmStallWatchdog(false);
                        handleTerminalError(
                                "ExoPlayer: retry extraction failed (code 2004) yt-fallback");
                        return;
                    }
                    // Instant alternate (2026-12-17): the retry
                    // extraction handed back the SAME format class
                    // that just 2004'd (joined a pre-mark
                    // extraction, or both-dead ranking) — play the
                    // other format from the SAME extraction now
                    // instead of a second ~2s extraction. Abyss
                    // Watchers 2026-12-18 21:32 generalised: any
                    // PER-VIDEO-dead primary swaps to its live
                    // alternate; a merely GLOBAL-dead fresh result
                    // (m4a dead from another song) plays as-is —
                    // the old isFormatDead test re-extracted the
                    // same m4a a second time for nothing.
                    if (result.formatClass != null
                            && !result.formatClass.isEmpty()
                            && (result.formatClass.equals(failedClass)
                                || FluteStreamResolver.isFormatDeadForVideo(
                                        vid, result.formatClass))
                            && downloadedUrl(vid) == null) {
                        swapResultToLiveAlternate(vid, result,
                                "2004 retry");
                    }
                    // 2026-12-19 double-extraction fix: never reject
                    // this brand-new extraction as "dead-format".
                    // The dead mark describes the aged/failed URL,
                    // not the URL minted seconds ago by this retry
                    // (joined or not — an in-flight extraction's
                    // URL was never handed out, so it cannot be
                    // the failed one). The swap above already took
                    // a live alternate from this same extraction
                    // when one exists; what reaches here has no
                    // live alternate, so a second extraction would
                    // only mint an equivalent fresh URL (both-dead
                    // ranking could even flip back to the class
                    // that just 2004'd) for another ~2s — the
                    // Abyss Watchers 5.4s recovery. Play it
                    // directly: READY clears the dead flag
                    // (markStreamSucceeded); if it 2004s again the
                    // normal budget -> alternate -> yt-fallback
                    // path decides, no silent dead-end.
                    if (result.formatClass != null
                            && !result.formatClass.isEmpty()
                            && FluteStreamResolver.isFormatDead(vid,
                                    result.formatClass)) {
                        DiagnosticsLog.log("RECONNECT", "2004 retry fresh "
                                + result.formatClass + " for \"" + vid
                                + "\" carries a dead mark — playing the "
                                + "fresh extraction, no duplicate extraction");
                    }
                    if (result.durationSec > 0) {
                        MainActivity act = MainActivity.getCurrent();
                        if (act != null) {
                            act.callJs("window.__fluteNativeDuration && "
                                    + "window.__fluteNativeDuration("
                                    + (result.durationSec * 1000) + ", '" + vid + "')");
                        }
                    }
                    FluteStreamResolver.Cache.putResult(vid, result);
                    currentUserAgent = uaOf(result);
                    putUa(failedMediaId, uaOf(result));
                    int index = player.getCurrentMediaItemIndex();
                    // A seek tapped during the retry extraction moved
                    // the (errored) player's position — honour it
                    // instead of snapping back to the error point.
                    long landingPosMs = resumePosMs;
                    long seekedPosMs = player.getCurrentPosition();
                    if (explicitSeekPosMs >= 0) {
                        // Explicit ACTION_SEEK during extraction,
                        // incl. seek-to-0 (position check below
                        // cannot tell that from no-seek).
                        landingPosMs = explicitSeekPosMs;
                    } else if (seekedPosMs > 0
                            && seekedPosMs != resumePosMs) {
                        landingPosMs = seekedPosMs;
                    }
                    ensureCardPosted("2004 retry landing");
                    player.seekTo(index, landingPosMs);
                    player.prepare();
                    // Play if user still wants playback: user
                    // pause during extraction recovery intent
                    // saaf kar deta hai, isliye intent zinda =
                    // bina user pause ke ruka tha (stale pause/
                    // focus flap) — wahi position se baje.
                    // Conversely a play tapped during it is
                    // honoured even if paused when it errored.
                    if (!sUserPaused
                            && (player.getPlayWhenReady()
                            || recoveryIntentActiveFor(failedMediaId))) {
                        player.play();
                    }
                    DiagnosticsLog.log("RECONNECT", "2004 retry playing \""
                            + vid + "\" as " + result.formatClass
                            + " itag=" + result.itag + " at index=" + index
                            + " pos=" + landingPosMs + "ms");
                    // Neighbours purged above rebuild after READY
                    // (refill defers itself while buffering).
                    reconcileTimeline("2004+retry"); // "+" exempts it from refill coalescing
                } catch (Throwable t) {
                    DiagnosticsLog.log("ERROR", "2004 in-place retry failed: " + t);
                    tombstoneErrorIncident(vid);
                    disarmStallWatchdog(false);
                    handleTerminalError(
                            "ExoPlayer: in-place retry failed (code 2004) yt-fallback");
                }
            }, true);
    }
    private void sendNativeErrorToWeb(String detail) {
        try {
            String safe = detail.replace("\\", "\\\\")
                    .replace("'", "\\'").replace("\n", " ");
            MainActivity a = MainActivity.getCurrent();
            if (a != null) {
                a.callJs("window.__fluteNativeError && window.__fluteNativeError('"
                        + safe + "')");
            }
        } catch (Throwable ignored) {
        }
    }

    /** Audit batch B: true when there is provably no usable
     *  network right now (no default network, or it carries no
     *  INTERNET capability). NOT-validated alone does not count
     *  — captive/odd networks can still stream, and parking on
     *  them would strand playback that would have worked.
     *  Any failure to read connectivity reads as online, so the
     *  pre-audit paths run unchanged. */
    private boolean isOfflineNow() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active == null) return true;
            NetworkCapabilities caps =
                    cm.getNetworkCapabilities(active);
            // Captive clause hata diya (2026-12-23 raat audit):
            // comment kehta tha captive par park mat karo, code
            // captive ko offline maan kar park kar deta tha aur
            // resume sirf onAvailable par tha — captive se
            // validated hona onCapabilitiesChanged hai, parked
            // gaana atka rehta tha. Bridge wali paribhasha se
            // milaya: captive = online, stream try hoga.
            return caps == null || !caps.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Network-class terminal detail: IO network codes
     *  (2001 connection failed / 2002 timeout) or a DNS/socket
     *  message. A 403/410 stream death is NOT this — that one
     *  skips/retries as before. */
    private static boolean isNetworkErrorDetail(String detail) {
        if (detail == null) return false;
        String d = detail.toLowerCase(java.util.Locale.ROOT);
        return d.contains("(code 2001)") || d.contains("(code 2002)")
                || d.contains("unable to resolve host")
                || d.contains("unknownhost")
                || d.contains("network is unreachable")
                || d.contains("no network");
    }

    /** Audit batch B: park on the current song for a network
     *  error instead of auto-skipping. Offline, every next
     *  song fails the same way, so the old path burned through
     *  up to 6 songs (terminal skips + advance skips) and left
     *  the pointer far from where the user was. Park: pause,
     *  keep item/pointer/card exactly here, hold foreground;
     *  Play after the network returns retries THIS song.
     *  Downloaded songs never reach here (disk path). */
    private void parkForNetworkError(String detail) {
        try {
            DiagnosticsLog.log("ERROR",
                    "network error — parking on current song, "
                    + "no auto-skip: " + detail);
            sErrorMaskUntilMs = 0;
            sErrorMaskMediaId = "";
            // #4: remember playing intent BEFORE pausing, so
            // onAvailable can auto-resume. A song the user had
            // already paused never auto-starts.
            parkedWasPlaying = !sUserPaused && player != null
                    && (player.getPlayWhenReady()
                        || (player.getCurrentMediaItem() != null
                            && recoveryIntentActiveFor(
                                    player.getCurrentMediaItem()
                                            .mediaId)));
            parkedForNetwork = parkedWasPlaying;
            // Park apna auto-resume rakhta hai (net wapas par);
            // recovery watchdog offline me play re-assert karke
            // park se na lade — intent yahin saaf.
            clearRecoveryIntent("network park");
            DiagnosticsLog.log("NETWORK", "park flag "
                    + (parkedForNetwork ? "ON (was playing, "
                            + "auto-resume armed)"
                            : "OFF (was paused, no auto-resume)"));
            if (player != null && player.getPlayWhenReady()) {
                player.pause();
            }
            persistPlaybackIntentFromPlayer();
            schedulePausedForegroundHold(true);
        } catch (Throwable ignored) {
        }
    }

    /** #4: manual transport (pause/stop/toggle/Next/Prev)
     *  supersedes the parked auto-resume. */
    private void clearParkedForNetwork(String why) {
        // Manual transport (pause/stop/toggle/Next/Prev/explicit
        // play) recovery intent bhi saaf karta hai — user ke
        // faisle ke baad watchdog kabhi nahi ladega.
        clearRecoveryIntent(why);
        if (!parkedForNetwork && !parkedWasPlaying) return;
        parkedForNetwork = false;
        parkedWasPlaying = false;
        DiagnosticsLog.log("NETWORK",
                "park flag OFF (" + why + ")");
    }

    /** #4: network returned while parked — resume THIS song
     *  at its parked position. Main thread (posted from the
     *  connectivity callback). Flag clears first, success or
     *  failure, so a flapping network cannot loop resumes;
     *  a fresh network error re-parks and re-arms. */
    private void resumeParkedForNetwork() {
        try {
            if (sUserPaused) {
                parkedForNetwork = false;
                parkedWasPlaying = false;
                DiagnosticsLog.log("NETWORK",
                        "park resume roka — user pause latch ON");
                return;
            }
            if (!parkedForNetwork || !parkedWasPlaying) return;
            parkedForNetwork = false;
            parkedWasPlaying = false;
            if (sWebEngineActive || player == null) {
                DiagnosticsLog.log("NETWORK", "park flag OFF "
                        + "(network back, web-engine/no player "
                        + "— no native resume)");
                return;
            }
            long posMs = Math.max(0, player.getCurrentPosition());
            int state = player.getPlaybackState();
            DiagnosticsLog.log("NETWORK", "network back — "
                    + "auto-resuming parked song pos=" + posMs
                    + "ms state=" + state);
            if (state == Player.STATE_IDLE
                    || player.getCurrentMediaItem() == null) {
                // Errored player: play() alone does nothing —
                // reload the queue pointer entry at the parked
                // position (fresh resolve, same as ACTION_RESUME).
                int idx;
                synchronized (sNativeQueueLock) {
                    idx = sNativeQueueIndex;
                }
                ensureCardPosted("park-resume reload");
                sPlayLandingGen.incrementAndGet();
                playQueueEntryAt(idx, +1, posMs);
            } else {
                ensureCardPosted("park-resume");
                player.prepare();
                player.play();
                sPlayLandingGen.incrementAndGet();
                scheduleQueueNeighbourPrefetch(
                        player.getCurrentMediaItemIndex(), +1);
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("NETWORK",
                    "parked auto-resume failed: " + t);
        }
    }

    /** Re-check (2026-12-16): a terminal playback error (2004 budget
     *  exhausted, retry extraction failed, or any non-2004 error)
     *  used to ONLY forward __fluteNativeError to the web for the
     *  YT fallback. With the activity gone (locked phone, activity
     *  destroyed — exactly the notification/headphone listening
     *  case) that forward went nowhere and playback sat errored
     *  forever: spinner/0:00, no next song. Now: with a live
     *  activity the web YT fallback is unchanged; with none, native
     *  skips to the next queue entry itself (repeat-all wrap /
     *  radio refill at the end, same as ENDED), bounded by
     *  MAX_TERMINAL_ERROR_SKIPS consecutive failures. A paused
     *  player is never skipped over — the user paused; the error
     *  surfaces on their next Play. */
    private void handleTerminalError(String detail) {
        if (sWebEngineActive) return;
        // User-paused gaana terminal par kabhi skip nahi —
        // recovery-intent stale ho tab bhi latch hi sach hai.
        // (Auto-skip sirf bajte gaane par, retries ke baad,
        // cap 5: user rule gaana rukna nahi chahiye.)
        if (sUserPaused) {
            schedulePausedForegroundHold(true);
            ensureCardPosted("terminal-paused");
            DiagnosticsLog.log("ERROR",
                    "terminal error, latch ON — staying: " + detail);
            return;
        }
        // Audit batch B: network error / provably offline parks
        // here — forwarding to the web started its skip chain
        // and the no-web path skipped natively, both burning
        // songs that would all fail identically offline.
        if (isNetworkErrorDetail(detail) || isOfflineNow()) {
            parkForNetworkError(detail);
            return;
        }
        // Never-stop (2026-12-24): terminal par pehle agla
        // gaana native khud baje — activity zinda ho tab bhi.
        // Pehle web/YT iframe ko bhejte the; iframe fail/ad/
        // park par gaana band reh jata tha. Web fallback sirf
        // tab jab native ke paas agla/refill kuch na ho (neeche
        // end-of-queue branch) ya gaana user-paused ho.
        try {
            boolean wasPlayingIntent = player != null
                    && (player.getPlayWhenReady()
                        || (player.getCurrentMediaItem() != null
                            && recoveryIntentActiveFor(
                                    player.getCurrentMediaItem()
                                            .mediaId)));
            if (player == null || !wasPlayingIntent) {
                // User-paused gaana terminal par bhi paused hi
                // rahega; web ko sach bata do (purana raasta).
                schedulePausedForegroundHold(true);
                ensureCardPosted("terminal-web-fallback");
                if (MainActivity.getCurrent() != null) {
                    sendNativeErrorToWeb(detail);
                }
                DiagnosticsLog.log("ERROR", "terminal error, paused — staying: " + detail);
                return;
            }
            if (sTerminalErrorSkips >= MAX_TERMINAL_ERROR_SKIPS) {
                // Skip cap = loop band, par band gaana bhi nahi:
                // web zinda ho to YT aakhri koshish, warna saaf
                // stop (lagatar 5 dead gaane = net/format sab
                // mare hue, aur skip karna queue jalana hai).
                DiagnosticsLog.log("ERROR", "terminal error — skip cap "
                        + MAX_TERMINAL_ERROR_SKIPS + " reached: " + detail);
                schedulePausedForegroundHold(true);
                ensureCardPosted("terminal-skip-cap");
                if (MainActivity.getCurrent() != null) {
                    sendNativeErrorToWeb(detail);
                }
                return;
            }
            int target;
            synchronized (sNativeQueueLock) {
                target = findPlayableIndexLocked(sNativeQueueIndex + 1, +1);
                if (target < 0 && sRepeatAll && !sNativeQueue.isEmpty()
                        && (countPlayableLocked() > 1 || sQueueIsPlaylist)) {
                    target = findPlayableIndexLocked(0, +1);
                }
            }
            sTerminalErrorSkips++;
            if (target >= 0) {
                DiagnosticsLog.log("ERROR", "terminal error — agla gaana khud, skipping to index "
                        + target + " (" + sTerminalErrorSkips + "/"
                        + MAX_TERMINAL_ERROR_SKIPS + "): " + detail);
                clearRecoveryIntent("terminal skip to next");
                ensureCardPosted("terminal skip");
                playQueueEntryAt(target, +1);
            } else if (tryNativeRadioRefill()) {
                DiagnosticsLog.log("ERROR", "terminal error — radio refill: " + detail);
            } else if (sRepeatAll && wrapRepeatAll()) {
                DiagnosticsLog.log("ERROR", "terminal error — repeat-all wrap: " + detail);
            } else if (MainActivity.getCurrent() != null) {
                // Native ke paas agla nahi — aakhri raasta web/
                // YT, card pehle hold karke.
                schedulePausedForegroundHold(true);
                ensureCardPosted("terminal-web-fallback");
                sendNativeErrorToWeb(detail);
                DiagnosticsLog.log("ERROR", "terminal error — end of queue, web fallback: " + detail);
            } else {
                DiagnosticsLog.log("ERROR", "terminal error — end of queue, stopping: " + detail);
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("ERROR", "terminal error handling failed: " + t);
        }
    }

    private final Player.Listener playerErrorListener = new Player.Listener() {
        @Override
        public void onPlayerError(PlaybackException error) {
            if (sWebEngineActive) {
                DiagnosticsLog.log("ERROR",
                        "paused native error ignored in web-engine mode: "
                        + error.errorCode);
                schedulePausedForegroundHold(true);
                return;
            }
            String msg = error.getMessage() != null ? error.getMessage() : "playback error";
            // Cancellation is not failure (2026-12-24): a timeline
            // period abandoned by a newer Next fails its resolve
            // with "superseded" — retry/terminal/YT-fallback for a
            // song the user skipped past hijacked the player.
            String causeChain = msg;
            for (Throwable t = error.getCause(); t != null; t = t.getCause()) {
                if (t.getMessage() != null) causeChain += " " + t.getMessage();
            }
            if (causeChain.contains("superseded")
                    || causeChain.contains("promoted to urgent")
                    || causeChain.contains("service destroyed")) {
                DiagnosticsLog.log("ENGINE",
                        "player error ignored — cancelled/superseded period: " + msg);
                return;
            }
            String detail = ("ExoPlayer: " + msg + " (code " + error.errorCode + ")")
                    .replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ");
            DiagnosticsLog.log("ERROR", "ExoPlayer error: " + msg + " (code " + error.errorCode + ")");
            // Audit fix (item 7): this service listener is the
            // SOLE __fluteNativeError deliverer. Dedupe a repeated
            // error for the same item/code inside a short window
            // BEFORE the retry logic, so a double-fired 2004 can
            // never burn two retry attempts.
            MediaItem errItem = player != null ? player.getCurrentMediaItem() : null;
            String errVid = errItem != null && errItem.mediaId != null
                    ? errItem.mediaId : "";
            // Final audit 2026-12-18 (Impart silent track): opus
            // 403 swapped instantly to stashed m4a, which also
            // 403'd ~1s later — but the old key videoId|code made
            // the m4a error a "duplicate" of the opus error, so it
            // was ignored: no budget exhaustion, no YT fallback,
            // silence. Key now includes the failed FORMAT and the
            // retry ATTEMPT already spent on this incident, so
            // opus|0 and m4a|1 are distinct events while a true
            // double-fire of the same attempt still dedupes.
            String errUrl = errItem != null && errItem.localConfiguration != null
                    && errItem.localConfiguration.uri != null
                    ? errItem.localConfiguration.uri.toString() : "";
            String errFormat = FluteStreamResolver.formatClassOfUrl(errUrl);
            if (errFormat.isEmpty()) {
                String resolved = resolvedFormatFor(errVid);
                if (resolved != null) errFormat = resolved;
            }
            if (errFormat.isEmpty()) {
                FluteStreamResolver.Cache.Entry cachedErr =
                        FluteStreamResolver.Cache.peek(videoIdOf(errVid));
                if (cachedErr != null) errFormat = cachedErr.formatClass;
            }
            long[] errIncident = sErrorRetryIncident.get(videoIdOf(errVid));
            long errAttempt = errIncident != null ? errIncident[0] : 0;
            String errKey = errVid + "|" + error.errorCode + "|"
                    + (errFormat.isEmpty() ? "unknown" : errFormat)
                    + "|" + errAttempt;
            long errNow = System.currentTimeMillis();
            if (errKey.equals(sLastErrorKey) && errNow - sLastErrorAtMs < 2000) {
                DiagnosticsLog.log("ERROR", "duplicate native error ignored: " + errKey);
                return;
            }
            sLastErrorKey = errKey;
            sLastErrorAtMs = errNow;
            // Never-stop (2026-12-24): sirf 2004/3003 nahi —
            // 2000 source, 2001/2002 network, 2003/2005, 3001/3002
            // renderer sab in-place fresh retry ke layak hain.
            // Pehle 2000 terminal -> web reconnect -> stale pause
            // -> gaana band (Sweater Weather). User sun raha tha
            // (playWhenReady) to recovery intent arm: landing +
            // watchdog play pakka karenge, card mask foreground
            // rakhega. Paused gaane ka error intent nahi banata.
            boolean retryableError = error.errorCode >= 2000
                    && error.errorCode <= 2005
                    || error.errorCode >= 3001
                    && error.errorCode <= 3003;
            if (retryableError) {
                sErrorMaskMediaId = errVid;
                sErrorMaskUntilMs = errNow + ERROR_RETRY_TIMEOUT_MS;
                if (player != null && player.getPlayWhenReady()
                        && !errVid.isEmpty()) {
                    armRecoveryIntent(errVid,
                            Math.max(0, player.getCurrentPosition()),
                            "player error " + error.errorCode);
                }
            }
            // 2004: native in-place alternate-format retry first
            // (see handleStreamError2004). The web is only told
            // when the budget is exhausted / retry impossible —
            // then its plain-error path falls to YT immediately.
            // (Old APKs' web retry-fresh prefix is no longer sent;
            // the current web handles the plain error as YT
            // fallback, which is exactly the exhausted case.)
            // Audit batch B: dead-mark only on a real HTTP
            // 403/410 in the cause chain. Other 2004/3003s
            // (network, parser, range) still get the in-place
            // alternate/re-extract retry, without poisoning the
            // format for 30 minutes.
            int httpCode = 0;
            for (Throwable t = error.getCause(); t != null;
                    t = t.getCause()) {
                if (t instanceof HttpDataSource
                        .InvalidResponseCodeException) {
                    httpCode = ((HttpDataSource
                            .InvalidResponseCodeException) t)
                            .responseCode;
                    break;
                }
            }
            if (retryableError
                    && player != null
                    && handleStreamError2004(
                            player.getCurrentMediaItem(),
                            httpCode == 403 || httpCode == 410,
                            error.errorCode == 2000
                                || error.errorCode == 3002
                                || error.errorCode == 3003)) {
                return;
            }
            sErrorMaskUntilMs = 0;
            sErrorMaskMediaId = "";
            // Both formats dead / budget exhausted: terminal —
            // handleTerminalError agla gaana khud bajata hai
            // (bounded skip), web/YT sirf aakhri raasta.
            if (retryableError) {
                handleTerminalError("ExoPlayer: " + msg
                        + " (code " + error.errorCode + ") yt-fallback");
                return;
            }
            // Terminal: web YT fallback when the web is alive,
            // native skip when it is not (handleTerminalError).
            handleTerminalError("ExoPlayer: " + msg
                    + " (code " + error.errorCode + ")");
        }
    };

    // ---- entry points used by MainActivity / FluteBridge ----

    /**
     * Crash fix (2026-12-04): plain startService() throws
     * IllegalStateException on Android 12+ when the app is in the
     * background — and these entry points are reached from the
     * background: keepAliveStart() calls startStop() on every play,
     * including auto-advance while the phone is locked. An uncaught
     * throw here kills the whole app process ("kicked out when songs
     * play"). A failed start must NEVER crash the app: if the service
     * is not running there is nothing to stop/pause/seek, and if a
     * play cannot start from the background the WebView player simply
     * carries on without native playback.
     */
    private static void safeStartService(Context ctx, Intent i) {
        try {
            ctx.startService(i);
        } catch (IllegalStateException | SecurityException e) {
            // Background-restricted. Disconnect audit: a bridge play
            // landing after lock with the service dead used to be
            // silently dropped here. ACTION_PLAY carries a resolved
            // URL, so playback (and Media3's foreground promotion)
            // starts immediately — retry as a foreground service.
            // Same for RESUME with an item already loaded. Pause /
            // stop / set-next on a dead service stay no-ops.
            try {
                String action = i.getAction();
                FlutePlaybackService svc = sInstance;
                // Audit batch B: background pause/stop with the
                // service ALIVE was dropped here (startService
                // throws from background even for a running
                // service), so a locked-phone pause never landed.
                // Deliver directly to the live instance on the
                // main thread — same onStartCommand handling,
                // no foreground-service start needed.
                if (svc != null
                        && (ACTION_PAUSE.equals(action)
                            || ACTION_STOP.equals(action)
                            || ACTION_HARD_STOP.equals(action)
                            || ACTION_SEEK.equals(action))) {
                    svc.mainHandler.post(() -> {
                        try { svc.onStartCommand(i, 0, 0); }
                        catch (Throwable ignored) {}
                    });
                    DiagnosticsLog.log("NOTIF",
                            "background " + action
                            + " delivered directly to live service");
                    return;
                }
                boolean resumeLoaded = ACTION_RESUME.equals(action)
                        && svc != null && svc.player != null
                        && svc.player.getCurrentMediaItem() != null;
                boolean webEngineAction = ACTION_WEB_ENGINE_START.equals(action)
                        || ACTION_WEB_ENGINE_STATE.equals(action)
                        || ACTION_WEB_ENGINE_STOP.equals(action);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        && (ACTION_PLAY.equals(action) || resumeLoaded
                                || webEngineAction)) {
                    ctx.startForegroundService(i);
                    DiagnosticsLog.log("NOTIF",
                            "background start recovered via foreground service: "
                                    + action);
                }
            } catch (Throwable ignored) {
                // Still restricted: nothing more we can do.
            }
        }
    }

    public static void startPlay(Context ctx, String url, String title, String artist,
                                 String artworkUrl, String videoId) {
        startPlay(ctx, url, title, artist, artworkUrl, videoId, null);
    }

    public static void startPlay(Context ctx, String url, String title, String artist,
                                 String artworkUrl, String videoId, String userAgent) {
        Intent i = new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_PLAY);
        putTrack(i, url, title, artist, artworkUrl, videoId);
        if (userAgent != null && !userAgent.isEmpty()) i.putExtra(EXTRA_USER_AGENT, userAgent);
        safeStartService(ctx, i);
    }

    /** First-song cold fix: start the service so onCreate builds
     *  player/session/cache in parallel with extraction. No-op
     *  when already alive. Foreground tap/prefetch only — the
     *  background-restricted fallback in safeStartService
     *  deliberately does not promote a warm-up to foreground. */
    public static void startWarmUp(Context ctx) {
        if (sInstance != null) return;
        safeStartService(ctx,
                new Intent(ctx, FlutePlaybackService.class)
                        .setAction(ACTION_WARM_UP));
    }

    public static void startPause(Context ctx) {
        // Item 9 + GPT audit: WebEngine mode me sNativePlaying
        // false hota hai, pause drop ho jata tha, latch nahi
        // lagta tha — khud bajne ka raasta.
        if (!sNativePlaying && !sWebEngineActive
                && sPendingAdvanceIndex < 0) return;
        safeStartService(ctx,
                new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_PAUSE));
    }

    public static void startResume(Context ctx) {
        if (!sNativePlaying) return;
        safeStartService(ctx,
                new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_RESUME));
    }

    public static void startSeek(Context ctx, long positionMs) {
        if (!sNativePlaying) return;
        Intent i = new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_SEEK);
        i.putExtra(EXTRA_POSITION_MS, positionMs);
        safeStartService(ctx, i);
    }

    public static void startStop(Context ctx) {
        if (!sNativePlaying && !sWebEngineActive
                && sPendingAdvanceIndex < 0) return; // never started
        safeStartService(ctx,
                new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_STOP));
    }

    /** Engine-switch teardown (see ACTION_HARD_STOP). */
    public static void startHardStop(Context ctx) {
        if (!sNativePlaying && !sWebEngineActive
                && sPendingAdvanceIndex < 0) return;
        safeStartService(ctx,
                new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_HARD_STOP));
    }

    /** Web-engine fallback/downloaded playback: same service,
     *  session, channel and notification id as native. */
    public static void startWebEngine(Context ctx, String title,
                                      String artist, String artworkUrl,
                                      long durationMs) {
        Intent i = new Intent(ctx, FlutePlaybackService.class)
                .setAction(ACTION_WEB_ENGINE_START);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_ARTIST, artist);
        i.putExtra(EXTRA_ARTWORK, artworkUrl);
        i.putExtra(EXTRA_DURATION_MS, durationMs);
        i.putExtra(EXTRA_PLAYING, true);
        safeStartService(ctx, i);
    }

    public static void startWebEngineState(Context ctx, boolean playing) {
        Intent i = new Intent(ctx, FlutePlaybackService.class)
                .setAction(ACTION_WEB_ENGINE_STATE);
        i.putExtra(EXTRA_PLAYING, playing);
        safeStartService(ctx, i);
    }

    public static void startWebEngineStop(Context ctx) {
        safeStartService(ctx, new Intent(ctx, FlutePlaybackService.class)
                .setAction(ACTION_WEB_ENGINE_STOP));
    }

    private static void putTrack(Intent i, String url, String title, String artist,
                                 String artworkUrl, String videoId) {
        i.putExtra(EXTRA_URL, url);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_ARTIST, artist);
        i.putExtra(EXTRA_ARTWORK, artworkUrl);
        i.putExtra(EXTRA_VIDEO_ID, videoId);
    }

    // ---- service lifecycle ----

    /** #37/#11: headphones unplugged / BT disconnect while
     *  the WEB engine plays (YT fallback/downloaded): ExoPlayer's
     *  setHandleAudioBecomingNoisy only covers native playback,
     *  so web audio kept blasting on the speaker. This receiver
     *  pauses via the same web transport toggle as the card.
     *  Guard: native mode returns immediately — ExoPlayer
     *  already paused itself, a second toggle would RESUME it
     *  (routeWebTransport is web-only, but the explicit guard
     *  keeps exactly one pauser per engine). Registered in
     *  onCreate, unregistered in onDestroy; exactly one. */
    private void registerNoisyReceiver() {
        try {
            if (noisyReceiver != null) return;
            noisyReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx,
                                                Intent intent) {
                    if (!AudioManager.ACTION_AUDIO_BECOMING_NOISY
                            .equals(intent.getAction())) return;
                    if (!sWebEngineActive || !sWebEnginePlaying) {
                        DiagnosticsLog.log("STATE", "noisy: "
                                + "native/idle mode — ExoPlayer "
                                + "handles it, no double pause");
                        return;
                    }
                    DiagnosticsLog.log("STATE", "noisy: web-engine"
                            + " playing — pausing (headphones/BT "
                            + "disconnected)");
                    mainHandler.post(() -> {
                        if (sWebEngineActive && sWebEnginePlaying) {
                            routeWebTransport("toggle");
                        }
                    });
                }
            };
            registerReceiver(noisyReceiver, new IntentFilter(
                    AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        } catch (Throwable t) {
            DiagnosticsLog.log("STATE",
                    "noisy receiver register failed: " + t);
            noisyReceiver = null;
        }
    }

    private void unregisterNoisyReceiver() {
        try {
            if (noisyReceiver != null) {
                unregisterReceiver(noisyReceiver);
            }
        } catch (Throwable ignored) {
        }
        noisyReceiver = null;
    }

    /** #35: memory pressure — drop rebuildable caches only:
     *  resolver alternate stash, WebView RAM cache. Playback,
     *  queue, session and card are untouched.
     *  Gemini tweak 2026-12-22 (log 10:47:03, trim 10/15 right
     *  after pause): the notification artwork bitmap is NOT
     *  dropped any more. It is one notification-size bitmap —
     *  negligible RAM — and dropping it made the next card
     *  re-post reload art async (no-art/blink) exactly while
     *  paused under pressure. The active card's art stays. */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            return;
        }
        try {
            DiagnosticsLog.log("STATE", "onTrimMemory level="
                    + level + " — dropping alternate/"
                    + "WebView caches, playback+card art untouched");
            FluteStreamResolver.dropAlternateStash();
            if (notificationProvider != null) {
                notificationProvider.dropNeighbourArtwork();
            }
            MainActivity a = MainActivity.getCurrent();
            if (a != null) a.dropWebViewCacheForTrim(level);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        registerNetworkDiagnostics();
        registerNoisyReceiver();
        // v1.8.14: restore the persisted native queue (+ repeat mode)
        // BEFORE buildPlayer, so the restored repeat mode is applied
        // when the player is built. Nothing auto-plays here — the web
        // adopts the restored queue from getCurrentStateJson on resume.
        restoreNativeQueue();
        restoreHeartedIds();
        // Parallel Play persisted copy, before buildPlayer decides
        // whether the player handles audio focus.
        isParallelPlay(this);
        applyShakeNext();
        synchronized (sNativeQueueLock) {
            if (!sNativeQueue.isEmpty()) {
                JSONObject cur = sNativeQueue.get(
                        Math.max(0, Math.min(sNativeQueueIndex, sNativeQueue.size() - 1)));
                if (cur != null) sCurrentVideoId = cur.optString("videoId", "");
            }
        }
        // v1.8.1: EXACTLY three notification buttons (Prev / Play-Pause /
        // Next), always — see FluteNotificationProvider. The default
        // provider prepends its own Prev/Pause/Next and caps the expanded
        // view at 5 actions, which cut the custom Next off and duplicated
        // Prev/Pause. Must be set before onCreate() returns (the manager
        // is created lazily, so any point inside onCreate works).
        try {
            notificationProvider = new FluteNotificationProvider(this);
            setMediaNotificationProvider(notificationProvider);
        } catch (Throwable t) {
            DiagnosticsLog.log("SESSION", "custom notification provider failed: " + t);
        }
        // Crash audit (2026-12-04): ExoPlayer/MediaSession creation
        // throwing here used to kill the whole app process (this is the
        // service the old code started on every song tap). A failed
        // player build must degrade to "no native playback" — onStartCommand
        // already guards on player != null.
        try {
            buildPlayer(DEFAULT_UA);
        } catch (Throwable t) {
            // Throwable, not Exception (v1.7.4 hardening): an Error such
            // as NoSuchMethodError from a desugaring gap would otherwise
            // escape onCreate and kill the whole process. onStartCommand
            // already guards on player != null, so a failed build just
            // means "no native playback".
            DiagnosticsLog.log("SESSION", "player build failed in onCreate: " + t);
            // Audit: release a partially built player/session
            // instead of just nulling the refs (leaked player could
            // hold audio focus / wake lock with no way to stop it).
            try { if (mediaSession != null) mediaSession.release(); }
            catch (Throwable ignored) {}
            try { if (player != null) player.release(); }
            catch (Throwable ignored) {}
            player = null;
            mediaSession = null;
            mediaSessionTier = 0;
        }
        // Unified card restore after a process kill: web mode
        // comes back paused on the same Media3 session/channel.
        try {
            if (!persistedNativeActive()) restorePersistedWebEngineCard();
        } catch (Throwable ignored) {
        }
        // Native sleep timer survives a service recreate.
        scheduleSleepTimerFromPrefs();
    }

    /** v1.8.15 (BUG 1): the actions this service handles itself in
     *  onStartCommand. Everything else — Media3 notification taps
     *  (CUSTOM_NOTIFICATION_ACTION), media-button events, and any
     *  future library intent — must reach the base class, whose
     *  onStartCommand is @CallSuper and routes them to the session. */
    private static boolean isFluteAction(String action) {
        return ACTION_PLAY.equals(action)
                || ACTION_PAUSE.equals(action)
                || ACTION_RESUME.equals(action)
                || ACTION_SEEK.equals(action)
                || ACTION_STOP.equals(action)
                || ACTION_HARD_STOP.equals(action)
                || ACTION_WEB_ENGINE_START.equals(action)
                || ACTION_WEB_ENGINE_STATE.equals(action)
                || ACTION_WEB_ENGINE_STOP.equals(action)
                || ACTION_WARM_UP.equals(action);
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        // v1.8.15 (BUG 1): every notification button was dead — Next,
        // Back and Pause did nothing on 1.8.14, although the
        // notification itself showed.
        // ROOT CAUSE (verified against the real Media3 1.4.1 sources
        // jar): a notification tap arrives as an intent with action
        // "androidx.media3.session.CUSTOM_NOTIFICATION_ACTION"
        // (DefaultActionFactory.ACTION_CUSTOM), data = the session URI,
        // extras = the custom action string (e.g.
        // "com.flute.music.ACTION_NEXT"). The ONLY code that turns
        // that intent into an action is the base
        // MediaSessionService.onStartCommand — it is @CallSuper and
        // its custom-action branch calls
        // MediaNotificationManager.onCustomAction -> provider
        // .handleCustomCommand -> FluteNotificationProvider
        // .handleNotificationAction -> onNotificationNext/Prev/Toggle.
        // This override forwarded ONLY ACTION_MEDIA_BUTTON to super
        // (v1.8.14, for the headset receiver), so a notification tap
        // matched none of Flute's own actions, fell into `default:`
        // below, and was silently dropped. The notification still
        // showed — it is posted by the notification manager on
        // playback state, not by onStartCommand — so the buttons were
        // present-but-dead, not missing. Pause died exactly the same
        // way as Next/Prev: all three are custom commands on this one
        // path (there is no separate Pause route).
        // FIX: any intent that is not one of Flute's own actions is
        // forwarded to super (media-button intents included — the base
        // routes those to the session too, and returns START_STICKY
        // for anything it does not recognise, so the forward is safe
        // for unknown actions). Flute's own actions keep the existing
        // handling below; the base is a no-op for them (neither
        // isMediaAction nor isCustomAction), so they stay owned here.
        if (intent == null) {
            // START_STICKY restart after a process kill (long pause
            // / OEM kill). The old code fell through and returned
            // START_STICKY with an empty player: no card, dead
            // buttons, dead headphone target. Restore from the
            // persisted queue + playback intent instead; with
            // nothing to restore, do not linger as a zombie.
            if (sWebEngineActive || restorePersistedWebEngineCard()) {
                schedulePausedForegroundHold(true);
                return START_STICKY;
            }
            if (player != null && player.getCurrentMediaItem() != null) {
                schedulePausedForegroundHold(true);
                return START_STICKY;
            }
            if (restoreAfterRestartIfNeeded()) {
                return START_STICKY;
            }
            DiagnosticsLog.log("NOTIF",
                    "sticky restart with nothing to restore — stopping");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && intent.getAction() != null && !isFluteAction(intent.getAction())) {
            // Media-button / notification-action resurrection after
            // a kill: player is empty and extraction may outlast
            // the foreground-service start deadline. Post the
            // transient card first (no-op when a card/item exists
            // or native was not the active engine), then let the
            // base class route the tap as before.
            // Night hunt 2026-12-20: the old gate skipped web-engine
            // mode entirely — after a process kill in web mode,
            // onCreate restores the web card paused but no card has
            // been BUILT yet (lastMediaNotification == null) and
            // Media3 does not promote a paused placeholder, so a
            // headphone press / detached-card tap that started us
            // as a foreground service missed the ~5s deadline and
            // crashed. Same for a custom notification action (not
            // just MEDIA_BUTTON) when native was not active. Gate
            // on "no built card yet" instead: alive-service taps
            // (card exists, already foreground) stay untouched.
            if (lastMediaNotification == null
                    && (sWebEngineActive || player == null
                        || player.getCurrentMediaItem() == null)) {
                if (!promoteResurrectionForeground()) {
                    // Started as a foreground service but nothing
                    // above promoted us: meet the start deadline
                    // with the transient placeholder on the same
                    // channel/id. Its 20s cleanup removes it only
                    // if no item landed; the media-button
                    // swipe-away case shortens that to 4s as before
                    // (resumption/transport gates refuse playback
                    // there, and a custom-action extraction may
                    // legitimately need longer than 4s).
                    if (promoteResurrectionForeground(true)
                            && !sWebEngineActive
                            && Intent.ACTION_MEDIA_BUTTON
                                    .equals(intent.getAction())) {
                        mainHandler.removeCallbacks(
                                resurrectionCleanupRunnable);
                        mainHandler.postDelayed(
                                resurrectionCleanupRunnable, 4000);
                    }
                }
            }
            DiagnosticsLog.log("NOTIF", "forwarding library intent to super: " + intent.getAction());
            try {
                return super.onStartCommand(intent, flags, startId);
            } catch (Throwable ignored) {
                return START_STICKY;
            }
        }
        // Audit (2026-12-16): the old `player != null` gate made
        // ACTION_PLAY's own buildPlayer retry unreachable — if the
        // onCreate build failed, every later play was silently
        // dropped for the service's whole life. PLAY and HARD_STOP
        // run with no player; the rest still need one.
        if (intent != null && intent.getAction() != null
                && (player != null
                    || ACTION_PLAY.equals(intent.getAction())
                    || ACTION_RESUME.equals(intent.getAction())
                    || ACTION_HARD_STOP.equals(intent.getAction())
                    || ACTION_WEB_ENGINE_START.equals(intent.getAction())
                    || ACTION_WEB_ENGINE_STATE.equals(intent.getAction())
                    || ACTION_WEB_ENGINE_STOP.equals(intent.getAction())
                    || ACTION_WARM_UP.equals(intent.getAction()))) {
            switch (intent.getAction()) {
                case ACTION_PLAY: {
                    setUserPaused(false, "ACTION_PLAY explicit");
                    clearParkedForNetwork("explicit play");
                    // Explicit play supersedes a 2004 retry still
                    // extracting (even for the same song: the URL
                    // in hand is newer than the retry's landing).
                    cancelErrorRetry("ACTION_PLAY");
                    // Audit fix (item 2): bump FIRST, before item
                    // build / any failure path — an explicit play
                    // cancels a pending advance even if this play
                    // then fails to build. (Bridge playNativeTrack
                    // already bumps before extraction; this is the
                    // belt-and-braces for direct ACTION_PLAY.)
                    sNativeAdvanceGen.incrementAndGet();
                    clearPendingAdvance();
                    clearLastAdvanceGrace();
                    // Web mode stays authoritative until a real
                    // native item is built below; then the same
                    // card switches metadata without a swap.
                    sNativePlaying = !sWebEngineActive;
                    if (!sWebEngineActive) {
                        persistPlaybackIntent(true, true, 0);
                    }
                    String ua = intent.getStringExtra(EXTRA_USER_AGENT);
                    // U5: capture pre-dedupe UA state; if the
                    // already-starting item is kept, its UA (not
                    // this intent's) must stay in force.
                    final String prevCurrentUa = currentUserAgent;
                    final String prevItemUa = sUserAgentByMediaId.get(
                            expectedMediaId(intent));
                    // No UA extra = NewPipe/download URL fetched
                    // with the default UA. Keeping a previous
                    // InnerTube track's UA here 403'd (2004) every
                    // such play after an InnerTube-served song.
                    currentUserAgent = ua != null && !ua.isEmpty() ? ua : DEFAULT_UA;
                    // Crash audit (2026-12-04): a throw here kills the
                    // whole process — a failed player build just means
                    // this track cannot play natively.
                    // Known card: promote with it now so a
                    // foreground-service start deadline is met even
                    // if this item errors before Media3's own
                    // BUFFERING promotion. Same card, no visual
                    // change. First-ever play (no card) still
                    // promotes via Media3 on BUFFERING.
                    if (lastMediaNotification != null) {
                        startForegroundWith(lastMediaNotification);
                    }
                    try {
                        buildPlayer(null);
                    } catch (Throwable ignored) {
                        meetForegroundDeadlineOnFailure();
                        break;
                    }
                    if (player == null) {
                        meetForegroundDeadlineOnFailure();
                        break;
                    }
                    MediaItem item = toMediaItem(intent);
                    if (item != null) {
                        clearWebEngineMode("ACTION_PLAY landed");
                        sNativePlaying = true;
                        persistPlaybackIntent(true, true, 0);
                        // (Generation already bumped at the top
                        // of ACTION_PLAY — item 2.)
                        sCurrentVideoId = videoIdOf(item.mediaId);
                        // v1.8.14: align the native queue pointer with
                        // the track that just started, when it is in
                        // the synced queue (instanceId match first, so
                        // a stacked copy lands on the right one). When
                        // it is NOT in the queue the pointer is left
                        // alone — the web re-syncs the queue + index
                        // with the play, and clobbering the pointer
                        // here would misplace the next native advance.
                        int queueMatch;
                        synchronized (sNativeQueueLock) {
                            queueMatch = indexOfQueueEntryLocked(
                                    videoIdOf(item.mediaId), instanceIdOf(item.mediaId));
                            if (queueMatch >= 0) {
                                sNativeQueueIndex = queueMatch;
                                persistNativeQueueLocked(getApplicationContext());
                            }
                        }
                        // Double-start guard: web + native both
                        // advanced into this song (native window
                        // AUTO / ENDED advance started it, then the
                        // web's resolve landed here) — reloading
                        // the singleton restarted it from 0:00.
                        // Same song already starting = adopt it:
                        // keep playing, refill the window, no
                        // reload. Explicit replay later / paused /
                        // ENDED / dead-format loads are untouched
                        // (see isSameSongAlreadyStarting).
                        if (isSameSongAlreadyStarting(item.mediaId)) {
                            player.play();
                            persistPlaybackIntent(true, true,
                                    Math.max(0, player.getCurrentPosition()));
                            updateCustomLayout(true);
                            currentUserAgent = prevCurrentUa;
                            restoreUa(item.mediaId, prevItemUa);
                            DiagnosticsLog.log("ENGINE", "ExoPlayer PLAY deduped — \""
                                    + intent.getStringExtra(EXTRA_TITLE)
                                    + "\" already starting, no reload");
                            reconcileTimeline("ACTION_PLAY dedupe");
                            break;
                        }
                        // Strict Stage 1: queue-matched play seeds
                        // the resolver cache with the intent URL
                        // and seeks the timeline — no singleton
                        // teardown/rebuild double-load. Lone play
                        // (not in queue) loads singleton; the web
                        // sync that follows rebuilds the timeline.
                        String intentUrl = intent.getStringExtra(EXTRA_URL);
                        if (queueMatch >= 0 && intentUrl != null
                                && !intentUrl.isEmpty()) {
                            // Audit batch B: do not reset the
                            // URL age clock to "now" — the intent
                            // URL may be an aged cached link the
                            // web resolved minutes ago. When the
                            // cache already knows this exact URL,
                            // keep its mint time; Cache.putAt
                            // enforces the same for every caller.
                            // (A URL native has never seen still
                            // stamps now — its true mint time is
                            // web-side and not in the intent.)
                            FluteStreamResolver.Cache.Entry known =
                                    FluteStreamResolver.Cache.peek(
                                            videoIdOf(item.mediaId));
                            long mintMs = known != null
                                    && intentUrl.equals(known.url)
                                    ? known.fetchedAtMs
                                    : System.currentTimeMillis();
                            FluteStreamResolver.Cache.putAt(
                                    videoIdOf(item.mediaId), intentUrl,
                                    0, "", "",
                                    mintMs, 0, 0,
                                    currentUserAgent);
                        }
                        if (queueMatch >= 0
                                && applyTimeline("ACTION_PLAY",
                                        queueMatch, 0, true)) {
                            // Card pehle pakka, fir play.
                            ensureCardPosted("ACTION_PLAY timeline");
                            player.seekTo(queueMatch, 0);
                            player.play();
                            sPlayLandingGen.incrementAndGet();
                            DiagnosticsLog.log("ENGINE", "ExoPlayer PLAY (timeline) \""
                                    + intent.getStringExtra(EXTRA_TITLE)
                                    + "\" index=" + queueMatch);
                        } else {
                            player.setMediaItems(
                                    Collections.singletonList(item),
                                    /* resetPosition= */ true);
                            ensureCardPosted("ACTION_PLAY singleton");
                            player.prepare();
                            player.play();
                            sPlayLandingGen.incrementAndGet();
                            DiagnosticsLog.log("ENGINE", "ExoPlayer PLAY \""
                                    + intent.getStringExtra(EXTRA_TITLE) + "\"");
                            reconcileTimeline("ACTION_PLAY");
                        }
                    } else {
                        // Empty URL: nothing will promote us.
                        meetForegroundDeadlineOnFailure();
                    }
                    break;
                }
                case ACTION_PAUSE:
                    setUserPaused(true, "ACTION_PAUSE");
                    clearParkedForNetwork("manual pause");
                    // GPT check2: WebEngine return se pehle pending
                    // native advance cancel — warna landing
                    // player.play() pause ke baad khud baja deta tha.
                    cancelPendingLoad("ACTION_PAUSE");
                    if (sWebEngineActive) {
                        setWebEnginePlaying(false, false);
                        break;
                    }
                    // Item 9: pause (incl. web sleep timer via
                    // bridge pause) cancels a pending load
                    // (upar, WebEngine return se pehle).
                    player.pause();
                    persistPlaybackIntentFromPlayer();
                    schedulePausedForegroundHold(false);
                    break;
                case ACTION_RESUME:
                    setUserPaused(false, "ACTION_RESUME explicit");
                    // Same deadline guard as ACTION_PLAY: known
                    // card promotes now (extraction reload below
                    // can outlast the deadline); failure paths
                    // promote the transient placeholder.
                    if (lastMediaNotification != null) {
                        startForegroundWith(lastMediaNotification);
                    }
                    if (sWebEngineActive) {
                        if (lastMediaNotification == null) {
                            meetForegroundDeadlineOnFailure();
                        }
                        if (!sWebEnginePlaying) routeWebTransport("toggle");
                        break;
                    }
                    if (player == null) {
                        // Build failed earlier: resume retries the
                        // build, then loads the queue entry below.
                        try { buildPlayer(null); } catch (Throwable ignored) {}
                        if (player == null) {
                            meetForegroundDeadlineOnFailure();
                            break;
                        }
                    }
                    // v1.9.46: resume on an empty/ENDED player did
                    // nothing (mini-player Play dead after reopen).
                    // Reload the queue pointer entry instead.
                    if (player.getMediaItemCount() == 0
                            || player.getCurrentMediaItem() == null) {
                        int idx;
                        synchronized (sNativeQueueLock) { idx = sNativeQueueIndex; }
                        DiagnosticsLog.log("STATE", "resume with nothing loaded — loading queue index " + idx);
                        playQueueEntryAt(idx, +1);
                    } else if (player.getPlaybackState() == Player.STATE_ENDED) {
                        cancelPendingLoad("ACTION_RESUME restart");
                        player.seekTo(0);
                        player.play();
                        scheduleQueueNeighbourPrefetch(
                                player.getCurrentMediaItemIndex(), +1);
                    } else if (player.getPlaybackState() == Player.STATE_IDLE) {
                        if (player.getCurrentMediaItem() != null
                                && errorRetryInFlightFor(
                                        player.getCurrentMediaItem().mediaId)) {
                            // 2004 retry extracting: resume is
                            // playWhenReady only — reloading the
                            // queue entry competed with the retry
                            // (double extraction, retry landing
                            // over the reload at the old position).
                            player.play();
                            break;
                        }
                        // Errored player: play() alone does nothing.
                        int idx;
                        synchronized (sNativeQueueLock) { idx = sNativeQueueIndex; }
                        playQueueEntryAt(idx, +1);
                    } else {
                        player.play();
                        // Audit batch B: a plain resume never
                        // scheduled neighbour prefetch, so the
                        // first Next after a long pause paid a
                        // cold extraction. Warm it now (coalesced,
                        // stale-refresh aware).
                        scheduleQueueNeighbourPrefetch(
                                player.getCurrentMediaItemIndex(), +1);
                    }
                    break;
                case ACTION_SEEK:
                    if (sWebEngineActive) break;
                    // Re-check (2026-12-16): a user seek is the newer
                    // action — a pending advance extraction landing
                    // after it must not hijack the seeked song.
                    // (Seek after an advance LANDS has no pending
                    // advance, so resume-position seeks are safe.)
                    if (sPendingAdvanceIndex >= 0) {
                        cancelPendingLoad("ACTION_SEEK");
                    }
                    // Seek during a 2004 retry extraction: record
                    // it (incl. 0) so the retry lands there, not
                    // back at the error position.
                    if (player.getCurrentMediaItem() != null) {
                        noteErrorRetrySeek(
                                player.getCurrentMediaItem().mediaId,
                                intent.getLongExtra(EXTRA_POSITION_MS, 0));
                    }
                    long seekPosMs = Math.max(0,
                            intent.getLongExtra(EXTRA_POSITION_MS, 0));
                    player.seekTo(seekPosMs);
                    // Seek-then-kill must restore at the seek point.
                    persistPlaybackIntent(sNativePlaying,
                            player.getPlayWhenReady(), seekPosMs);
                    break;
                case ACTION_STOP:
                    setUserPaused(true, "ACTION_STOP");
                    clearParkedForNetwork("manual stop");
                    cancelPendingLoad("ACTION_STOP");
                    if (sWebEngineActive) {
                        setWebEnginePlaying(false, true);
                        break;
                    }
                    // 2026-12-16 requirement: controls NEVER turn
                    // off while the app is running. The web's stop()
                    // is the sleep timer and the mini-player dismiss
                    // — both used to land here and tear everything
                    // down (player.stop + clearMediaItems + stopSelf
                    // -> session released, card cancelled, lockscreen
                    // Next dead). Now: pause only. Items, window,
                    // queue pointer, session and service all stay,
                    // sNativePlaying stays true so resume/seek/next
                    // guards pass, and notification/lockscreen/
                    // headset Play-Prev-Next keep working. Only
                    // task removal / app kill ends the session.
                    player.pause();
                    syncWifiLock("ACTION_STOP");
                    persistPlaybackIntentFromPlayer();
                    // Sleep timer / dismiss: even when already
                    // paused (no player event), Media3 has demoted
                    // the service — hold foreground + card so a
                    // lockscreen/headphone Play an hour later works.
                    schedulePausedForegroundHold(true);
                    DiagnosticsLog.log("STATE", "stop -> paused, session+card kept");
                    break;
                case ACTION_HARD_STOP:
                    MixSongPlayer.stopIfActive("hard stop");
                    clearWebEngineMode("hard stop");
                    releaseWifiLock("hard stop");
                    clearRecoveryIntent("hard stop");
                    cancelErrorRetry("ACTION_HARD_STOP");
                    cancelPendingLoad("ACTION_HARD_STOP");
                    cancelPausedForegroundHold();
                    persistPlaybackIntent(false, false, 0);
                    sNativePlaying = false;
                    if (player != null) {
                        player.stop();
                        player.clearMediaItems();
                    }
                    stopSelf();
                    break;
                case ACTION_WEB_ENGINE_START: {
                    // Meet the foreground-service deadline with
                    // the existing exact card when there is one;
                    // otherwise a transient card on the SAME
                    // channel/id, replaced in place by Media3.
                    if (lastMediaNotification != null) {
                        startForegroundWith(lastMediaNotification);
                    } else {
                        promoteResurrectionForeground(true);
                    }
                    enterWebEngine(
                            intent.getStringExtra(EXTRA_TITLE),
                            intent.getStringExtra(EXTRA_ARTIST),
                            intent.getStringExtra(EXTRA_ARTWORK),
                            intent.getLongExtra(EXTRA_DURATION_MS, 0),
                            intent.getBooleanExtra(EXTRA_PLAYING, true));
                    break;
                }
                case ACTION_WEB_ENGINE_STATE: {
                    // Night hunt 2026-12-20: was `else if
                    // (!sWebEngineActive)` — web mode restored in
                    // onCreate after a kill has no built card yet,
                    // so a foreground-service start missed its
                    // deadline. Promote the transient same-id
                    // placeholder whenever no card is known;
                    // Media3 replaces it in place.
                    if (lastMediaNotification != null) {
                        startForegroundWith(lastMediaNotification);
                    } else {
                        promoteResurrectionForeground(true);
                    }
                    setWebEnginePlaying(
                            intent.getBooleanExtra(EXTRA_PLAYING, false),
                            false);
                    break;
                }
                case ACTION_WEB_ENGINE_STOP: {
                    if (lastMediaNotification != null) {
                        startForegroundWith(lastMediaNotification);
                    } else {
                        promoteResurrectionForeground(true);
                    }
                    setWebEnginePlaying(false, true);
                    break;
                }
                case ACTION_WARM_UP: {
                    // Build already happened in onCreate (parallel
                    // with extraction). Nothing plays, no card is
                    // posted for a warm-only start; the real
                    // ACTION_PLAY that follows finds player+session
                    // +cache ready and only buffering remains.
                    DiagnosticsLog.log("ENGINE",
                            "player warm-up ready (player="
                            + (player != null) + ")");
                    // Hunt 2026-12-23: a warm-up whose tap never
                    // landed (extraction failed / user backed out)
                    // left a START_STICKY empty service + session +
                    // receivers alive indefinitely. Idle-stop in
                    // 90s if still nothing loaded; a loaded item,
                    // web mode or a pending advance keeps it, and
                    // a bound controller delays destroy until
                    // unbind, so this cannot cut a live bind.
                    mainHandler.removeCallbacks(warmupIdleStopRunnable);
                    mainHandler.postDelayed(warmupIdleStopRunnable,
                            90_000L);
                    break;
                }
                default:
                    break;
            }
        }
        // Hunt 2026-12-23: a warm-up-only start with nothing
        // loaded must not be sticky — a kill would resurrect an
        // empty service with no card and no playback to restore.
        if (intent != null
                && ACTION_WARM_UP.equals(intent.getAction())
                && !sWebEngineActive
                && (player == null
                        || player.getCurrentMediaItem() == null)) {
            return START_NOT_STICKY;
        }
        // v1.8.13: START_STICKY — if the system kills the service
        // (memory pressure on lock), Android restarts it so playback
        // survives; the old super.onStartCommand default was
        // START_STICKY_COMPATIBILITY, which does not restart a service
        // killed while its process is gone.
        return START_STICKY;
    }

    /** Cover fallback: the video's own YouTube thumbnail. Null when
     *  the id is not a plausible videoId. */
    @Nullable
    private static String ytThumbnailUrl(@Nullable String videoId) {
        if (videoId == null) return null;
        String id = videoId.trim();
        return id.matches("[A-Za-z0-9_-]{6,20}")
                ? "https://i.ytimg.com/vi/" + id + "/hqdefault.jpg"
                : null;
    }

    @Nullable
    private MediaItem toMediaItem(Intent intent) {
        String url = intent.getStringExtra(EXTRA_URL);
        if (url == null || url.isEmpty()) return null;
        // Remember the UA this URL was fetched with so a window
        // auto-advance into it switches currentUserAgent at
        // transition time (see sUserAgentByMediaId).
        String itemUa = intent.getStringExtra(EXTRA_USER_AGENT);
        putUa(expectedMediaId(intent), itemUa);
        // Stale-slot fix: age proof for the slot this item lands
        // in (cache mint time when the URL is cached, else now).
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .setTitle(intent.getStringExtra(EXTRA_TITLE))
                .setArtist(intent.getStringExtra(EXTRA_ARTIST));
        String artwork = intent.getStringExtra(EXTRA_ARTWORK);
        if (artwork == null || artwork.isEmpty()) {
            artwork = ytThumbnailUrl(intent.getStringExtra(EXTRA_VIDEO_ID));
        }
        if (artwork != null && !artwork.isEmpty()) {
            meta.setArtworkUri(Uri.parse(artwork));
        }
        // Format-mix guard + range param (20-audit native): this
        // intent path bypassed withRangeParam and the head guard.
        cancelPrecacheFor(intent.getStringExtra(EXTRA_VIDEO_ID),
                "intent playback open");
        FluteAudioCache.guardPlaybackFormat(getApplicationContext(),
                intent.getStringExtra(EXTRA_VIDEO_ID), url, "");
        return new MediaItem.Builder()
                // v1.8.13: mediaId carries the queue-entry instance id
                // ("videoId#instanceId") so TrackChanged can tell
                // stacked copies of one song apart. The cache key
                // below stays the BARE videoId (signed-URL-proof,
                // shared across copies — the audio bytes are identical).
                .setMediaId(expectedMediaId(intent))
                .setUri(Uri.parse(
                        FluteStreamResolver.withRangeParam(url)))
                // v1.8.12: OFFLINE CACHE KEY. setCustomCacheKey exists
                // in 1.4.1 (MediaItem.java:412-415, @UnstableApi,
                // "only used for progressive streams") and flows
                // through ProgressiveMediaSource.createPeriod, which
                // passes localConfiguration.customCacheKey into the
                // period (ProgressiveMediaSource.java:313), which
                // builds its DataSpec with .setKey(customCacheKey)
                // (ProgressiveMediaPeriod.java:1127, DataSpec.Builder.
                // setKey DataSpec.java:195); CacheDataSource.open then
                // looks the key up via the default CacheKeyFactory
                // (CacheKeyFactory.java: dataSpec.key when set, else
                // the URI; CacheDataSource.java:584). The key MUST be
                // the videoId, not the googlevideo URL: those URLs are
                // signed and expire after hours, so a URL key could
                // never be found again, while the videoId is stable —
                // it is the same key the background CacheWriter stores
                // under, so a downloaded song plays from disk without
                // touching the network even after its URL expired.
                .setCustomCacheKey(intent.getStringExtra(EXTRA_VIDEO_ID))
                .setMediaMetadata(meta.build())
                .build();
    }

    /** v1.8.14: same item, built from a native queue entry instead of
     *  an intent — mediaId "videoId#instanceId" (stacked copies stay
     *  distinct, v1.8.13 invariant) and custom cache key the BARE
     *  videoId (signed-URL-proof, shared across copies). */
    /** U2: record a mediaId's fetch UA without wiping the whole
     *  map on overflow — clear() dropped the CURRENT and
     *  neighbour entries too, so the next transition defaulted
     *  an InnerTube item to the Chrome UA (403). Window items'
     *  entries survive the trim. */
    private void putUa(String mediaId, String ua) {
        if (mediaId == null || mediaId.isEmpty()) return;
        if (sUserAgentByMediaId.size() > 64) {
            // Audit batch B: the timeline IS the whole queue now,
            // so "keep every timeline item" kept everything and
            // the map grew unbounded on a long queue. Keep only
            // the current item and its immediate neighbours —
            // the only UAs a transition can need next; a farther
            // item re-resolves (and re-puts its UA) before it
            // can play.
            java.util.Map<String, String> keep =
                    new java.util.HashMap<>();
            try {
                if (player != null) {
                    int cur = player.getCurrentMediaItemIndex();
                    int from = Math.max(0, cur - 2);
                    int to = Math.min(player.getMediaItemCount() - 1,
                            cur + 2);
                    for (int i = from; i <= to; i++) {
                        MediaItem mi = player.getMediaItemAt(i);
                        if (mi != null && mi.mediaId != null) {
                            String v = sUserAgentByMediaId.get(mi.mediaId);
                            if (v != null) keep.put(mi.mediaId, v);
                        }
                    }
                }
            } catch (Throwable ignored) {}
            sUserAgentByMediaId.clear();
            sUserAgentByMediaId.putAll(keep);
        }
        sUserAgentByMediaId.put(mediaId,
                ua != null && !ua.isEmpty() ? ua : DEFAULT_UA);
    }

    private void restoreUa(String mediaId, String prevUa) {
        if (mediaId == null || mediaId.isEmpty()) return;
        if (prevUa == null) sUserAgentByMediaId.remove(mediaId);
        else sUserAgentByMediaId.put(mediaId, prevUa);
    }

    /** UA a resolved result must be played with: its own fetch UA
     *  (InnerTube fast path), else the NewPipe/download default. */
    private static String uaOf(FluteStreamResolver.AudioResult result) {
        return result != null && result.userAgent != null
                && !result.userAgent.isEmpty()
                ? result.userAgent : DEFAULT_UA;
    }

    @Nullable
    private MediaItem toMediaItem(String url, JSONObject entry) {
        return toMediaItem(url, entry, null);
    }

    @Nullable
    private MediaItem toMediaItem(String url, JSONObject entry,
                                  String userAgent) {
        if (url == null || url.isEmpty() || entry == null) return null;
        String videoId = entry.optString("videoId", "");
        if (videoId.isEmpty()) return null;
        String instanceId = entry.optString("instanceId", "");
        cancelPrecacheFor(videoId, "queue playback open");
        FluteAudioCache.guardPlaybackFormat(getApplicationContext(),
                videoId, url, "");
        putUa(instanceId.isEmpty() ? videoId : videoId + "#" + instanceId,
                userAgent);
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .setTitle(entry.optString("title", ""))
                .setArtist(entry.optString("artist", ""));
        String artwork = entry.optString("artworkUrl", "");
        if (artwork.isEmpty()) {
            artwork = ytThumbnailUrl(videoId);
        }
        if (!artwork.isEmpty()) {
            meta.setArtworkUri(Uri.parse(artwork));
        }
        return new MediaItem.Builder()
                .setMediaId(instanceId.isEmpty() ? videoId : videoId + "#" + instanceId)
                .setUri(Uri.parse(
                        FluteStreamResolver.withRangeParam(url)))
                .setCustomCacheKey(videoId)
                .setMediaMetadata(meta.build())
                .build();
    }

    @Nullable
    @Override
    public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return mediaSession;
    }

    @Override
    public void onDestroy() {
        // Audit hissa-1: pehli teen line unguarded thi — ek
        // throw baaki teardown (session/player release, super)
        // skip kar deta. Har kadam alag guard, jaise neeche
        // release wale pehle se hain.
        try { cancelAllPrecache("onDestroy"); }
        catch (Throwable ignored) {}
        try { if (shakeNext != null) shakeNext.stop(); }
        catch (Throwable ignored) {}
        try {
            if (notificationProvider != null) {
                notificationProvider.clearSession();
            }
        } catch (Throwable ignored) {}
        try { flushNativeQueuePersist(); }
        catch (Throwable ignored) {}
        queuePrefetchGeneration++;
        if (pendingQueuePrefetch != null) {
            mainHandler.removeCallbacks(pendingQueuePrefetch);
            pendingQueuePrefetch = null;
        }
        if (neighbourRefreshTimer != null) {
            mainHandler.removeCallbacks(neighbourRefreshTimer);
            neighbourRefreshTimer = null;
        }
        if (neighbourDepth3Timer != null) {
            mainHandler.removeCallbacks(neighbourDepth3Timer);
            neighbourDepth3Timer = null;
        }
        if (pendingSilentRefresh != null) {
            mainHandler.removeCallbacks(pendingSilentRefresh);
            pendingSilentRefresh = null;
        }
        if (sInstance == this) {
            try { FluteStreamResolver.cancelAllJobs(); }
            catch (Throwable ignored) {}
        }
        // Second Mix song has no card/session of its own: with
        // this service gone it would play on unstoppable.
        MixSongPlayer.stopIfActive("playback service destroy");
        releaseWifiLock("onDestroy");
        releaseWebEngineWakeLock(true);
        sWebEnginePlaying = false;
        sWebEngineActive = false;
        FluteDataUsage.noteIframeActive(false);
        cancelErrorRetry("onDestroy");
        disarmStallWatchdog(true);
        unregisterNetworkDiagnostics();
        unregisterNoisyReceiver();
        clearParkedForNetwork("onDestroy");
        // Item 9: no pending load may land after teardown.
        try { cancelPendingLoad("onDestroy"); } catch (Throwable ignored) {}
        try { cancelPausedForegroundHold(); } catch (Throwable ignored) {}
        // Persisted playback intent deliberately NOT cleared here:
        // a system destroy + sticky restart restores the card.
        // Task removal / hard stop clear it before stopSelf.
        if (sInstance == this) sInstance = null;
        sNativePlaying = false;
        // Audit: each release guarded separately — a throw from
        // session.release() used to skip player.release() AND
        // super.onDestroy() (MediaNotificationManager cleanup),
        // leaving the card up after teardown.
        try {
            if (mediaSession != null) mediaSession.release();
        } catch (Throwable ignored) {
        }
        mediaSession = null;
        mediaSessionTier = 0;
        // No deferred refill may fire into a destroyed service.
        try {
            clearOptimisticCard();
        } catch (Throwable ignored) {
        }
        try {
            if (player != null) player.release();
        } catch (Throwable ignored) {
        }
        player = null;
        // Audit batch B: drop EVERY pending main-handler
        // callback of this instance (refill watchdog, hold,
        // heartbeat, optimistic expiry, prefetch, error-retry
        // timeout, posted lambdas) — several captured this
        // service and could fire into the destroyed instance
        // (or keep it alive) after teardown. Done after the
        // cancel* calls above, which post their own re-posts.
        try { mainHandler.removeCallbacksAndMessages(null); }
        catch (Throwable ignored) {}
        try {
            super.onDestroy();
        } catch (Throwable ignored) {
        }
    }

    /**
     * v1.8.8: when the user removes Flute from recents, playback must
     * stop and the notification must go away. MediaSessionService's
     * DEFAULT onTaskRemoved (media3-session 1.4.1,
     * MediaSessionService.java:521-527) stops the service ONLY when
     * playback is NOT ongoing — while a song plays it deliberately
     * keeps the foreground service (and its notification) alive:
     * isPlaybackOngoing() (:478-480) is just
     * getMediaNotificationManager().isStartedInForeground(). The base
     * class javadoc (same file :497-509) explicitly blesses overriding
     * this without calling super to stop even while playing — so we
     * do the same teardown as ACTION_STOP, then let super run its own
     * (now redundant) check. This fires ONLY on task removal from
     * recents — it is NOT called when the app is merely backgrounded
     * or the screen locks, so normal background listening is
     * untouched. The persisted web queue (flute_queue) is NOT
     * cleared: on the next open the service has no current item and
     * the user-pause latch below keeps it silent until he taps Play
     * himself (2026-12-29 rule — comment corrected 2027-01-02,
     * GPT audit; pehle yahan galat "boot resume plays" likha tha).
     * stopSelf() -> onDestroy() releases the session and the player,
     * and the MediaNotificationManager cancels the notification
     * (MediaNotificationManager.java:239-248 maybeStopForegroundService
     * -> stopForeground(true) + notificationManagerCompat.cancel).
     */
    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        // 2026-12-29 user (2026-12-23 wala rule ulta): app recents
        // se hataya to gaana + kaali notification background se
        // chale jayen, jab tak woh khud app kholkar play na kare
        // kuch upar na rahe, khud na baje. Isliye loaded ho ya
        // khaali, hamesha teardown: user-pause latch ON (persisted,
        // explicit play hi kholega), intent false, card cancel.
        // Background/lock par ye nahi chalta, sirf swipe-away par.
        setUserPaused(true, "task removed swipe-away");
        try {
            cancelAllPrecache("task removed");
            flushNativeQueuePersist();
            DiagnosticsLog.log("TASK", "task removed from recents — stopping playback");
            MixSongPlayer.stopIfActive("task removed");
            clearWebEngineMode("task removed");
            releaseWifiLock("task removed, empty");
            clearRecoveryIntent("task removed empty");
            cancelErrorRetry("task removed");
            cancelPendingLoad("task removed");
            cancelPausedForegroundHold();
            persistPlaybackIntent(false, false, 0);
            sNativePlaying = false;
            if (player != null) {
                player.stop();
                player.clearMediaItems();
            }
        } catch (Throwable ignored) {
        }
        try { stopForeground(true); } catch (Throwable ignored) {}
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(
                    DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID);
        } catch (Throwable ignored) {
        }
        try {
            stopSelf();
        } catch (Throwable ignored) {
        }
        try {
            super.onTaskRemoved(rootIntent);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return super.onBind(intent);
    }
}
