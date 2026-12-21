package com.flute.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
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
 * v1.8.14: NATIVE QUEUE OWNERSHIP. The service now owns the full
 * queue (see syncNativeQueue / sNativeQueue below): the web sends its
 * queue + pointer, the service persists it, and notification /
 * headset / natural-end advances resolve and play from it natively
 * instead of asking the WebView. The [prev, current, next, next2]
 * window (SET_NEXT / SET_PREV / SET_NEXT2) still works as before —
 * the web keeps sending window hints and they pre-warm stream URLs —
 * but no Next/Prev/auto-advance DECISION reads the window any more.
 * Root cause fixed (verified on 1.8.13, installed on the user's
 * phone 2026-12-07): notification Prev ALWAYS forwarded to the
 * WebView and notification Next did so whenever no next item was
 * queued, and the 1.8.13 keep-the-WebView-alive changes did NOT fix
 * it — the WebView-dependent path is proven broken on his phone, so
 * the queue must live here.
 *
 * Stage 1 ExoPlayer single-queue-owner checkpoint (2026-12-20):
 * the ownership protocol + shadow invariant live in
 * FluteQueueOwner. Web syncs carry session+revision (stale
 * same-session syncs are rejected), every native queue/pointer
 * mutation bumps a persisted native revision the web adopts back,
 * and the ExoPlayer window is shadow-checked against the queue
 * store in diagnostics. Playback still uses the proven
 * [prev, current, next, next2] window — the full-queue timeline
 * cutover is Stage 2, behind this same revision contract.
 *
 * Stage 2 checkpoint (2026-12-20, separate, NOT live): the
 * full-queue timeline code lives in FluteQueueTimeline + the
 * stage2 methods below, dormant behind the persisted
 * queue_owner_stage2 flag (default OFF). Flag OFF, or a player
 * built without the resolver factory, keeps the Stage 1 window
 * path exactly. Flag ON at player build: every queue entry is
 * one timeline MediaItem with a flute-queue:// resolver URI,
 * resolved just-in-time by ResolvingDataSource; queue edits
 * diff the timeline without reloading the current item,
 * Next/Prev/auto-advance are timeline seeks, repeat-all is
 * REPEAT_MODE_ALL, and neighbour hints become no-ops.
 */
public class FlutePlaybackService extends MediaSessionService {

    public static final String ACTION_PLAY = "com.flute.music.PLAY";
    public static final String ACTION_SET_NEXT = "com.flute.music.SET_NEXT";
    /** v1.8.5: pre-queue the PREVIOUS track — the native playlist
     *  keeps a rolling [prev, current, next] window so Prev is a
     *  pre-buffered seek (instant) instead of a full re-extract
     *  (~1s of nothing while Next was instant). */
    public static final String ACTION_SET_PREV = "com.flute.music.SET_PREV";
    /** v1.8.7: the SECOND-next slot — the window is now
     *  [prev, current, next, next2], so a rapid second Next tap can
     *  seek to an already-queued item instead of falling back to a
     *  full re-extract + ACTION_PLAY teardown (the play ->
     *  micro-stop -> play stutter on every fast tap). */
    public static final String ACTION_SET_NEXT2 = "com.flute.music.SET_NEXT2";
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

    public static final String EXTRA_URL = "url";
    /** v1.8.5: with a SET_NEXT / SET_PREV intent — drop that slot's
     *  item instead of writing one (the track there was removed or
     *  reordered away on the web side). Without the clear, the
     *  current song ending would auto-advance into the removed track. */
    public static final String EXTRA_CLEAR_SLOT = "clearSlot";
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
     *  #instanceId when the web supplied one. The SET_NEXT / SET_NEXT2
     *  / SET_PREV dedup compares against this (not the bare videoId). */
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

    public static void queuePendingWebCommand(String action) {
        sPendingWebCommand = action;
    }

    public static String takePendingWebCommand() {
        String action = sPendingWebCommand;
        sPendingWebCommand = null;
        return action;
    }

    private ExoPlayer player;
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
     *  string (StreamUrlCache), and YouTube's CDN 403s a mismatched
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
            boolean sameTrack = sWebEngineActive
                    && nextTitle.equals(webEngineTitle);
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
            sWebEnginePlaying = playing;
            sNativePlaying = false;
            persistPlaybackIntent(false, false, 0);
            persistWebEngineCard();
            // A late native advance/retry must not fight the web
            // audio. Cancelling the load is not a teardown: the
            // player/session/card all stay exactly where they are.
            cancelErrorRetry("web engine fallback");
            cancelPendingLoad("web engine fallback");
            clearOptimisticCard();
            try { disarmStallWatchdog(false); } catch (Throwable ignored) {}
            try { disarmFreshLinkRefresh(); } catch (Throwable ignored) {}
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
                    player.setMediaItem(placeholder);
                    player.pause();
                }
            }
            if (playing) acquireWebEngineWakeLock();
            else releaseWebEngineWakeLock(true);
            updateCustomLayout(playing);
            schedulePausedForegroundHold(true);
            DiagnosticsLog.log("NOTIFY",
                    "unified media card — web engine \"" + webEngineTitle
                    + "\" " + (playing ? "PLAYING" : "paused")
                    + " on flute_media_playback_v2 id=1001"
                    + " (same session, no channel swap)");
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIFY",
                    "unified web-engine card failed: " + t);
        }
    }

    private void setWebEnginePlaying(boolean playing, boolean softStop) {
        if (!sWebEngineActive) {
            // State/stop can arrive after a process restart before
            // the start intent: restore the persisted card paused
            // rather than starting a second service/card.
            if (!restorePersistedWebEngineCard()) return;
        }
        webEnginePositionBaseMs = webEnginePositionMs();
        webEnginePositionUpdatedAtMs = System.currentTimeMillis();
        sWebEnginePlaying = playing;
        sNativePlaying = false;
        if (player != null) {
            try { player.pause(); } catch (Throwable ignored) {}
        }
        if (playing) acquireWebEngineWakeLock();
        else releaseWebEngineWakeLock(true);
        updateCustomLayout(playing);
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
        sWebEnginePlaying = false;
        releaseWebEngineWakeLock(true);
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

    private final Runnable foregroundHoldRunnable = () -> {
        boolean repost = foregroundHoldRepost;
        foregroundHoldRepost = false;
        runPausedForegroundHold(repost, true);
    };

    /** One verification re-post ~750ms after the hold: if Media3's
     *  demote/cancel update landed after our (now earlier) hold,
     *  this puts the exact card back and re-promotes. Runs once
     *  per hold — the re-post is a direct notify(), which builds
     *  no new card, so it cannot loop. */
    private final Runnable foregroundHoldVerifyRunnable = () -> {
        foregroundHoldVerifyArmed = false;
        runPausedForegroundHold(true, false);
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
        } catch (Throwable ignored) {
        }
    }

    private void cancelPausedForegroundHold() {
        try {
            foregroundHeldNotification = null;
            foregroundHoldRepost = false;
            foregroundHoldVerifyArmed = false;
            mainHandler.removeCallbacks(foregroundHoldRunnable);
            mainHandler.removeCallbacks(foregroundHoldVerifyRunnable);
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
                            || state == Player.STATE_BUFFERING);
            if (media3Foreground) {
                foregroundHeldNotification = null;
                return; // Media3 owns foreground now
            }
            Notification notification = lastMediaNotification;
            if (notification == null) return;
            if (notification == foregroundHeldNotification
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
                && notification == foregroundHeldNotification
                && isCardPosted()) {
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
            boolean wasPlaying = player.getPlayWhenReady()
                    && state != Player.STATE_ENDED
                    && state != Player.STATE_IDLE;
            long position = state == Player.STATE_ENDED
                    ? 0 : player.getCurrentPosition();
            persistPlaybackIntent(sNativePlaying, wasPlaying, position);
        } catch (Throwable ignored) {
        }
    }

    /** While playing, refresh the persisted position so a kill
     *  mid-song resumes near the kill point, not at 0:00. */
    private final Runnable positionHeartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                if (sInstance == FlutePlaybackService.this
                        && player != null && player.isPlaying()) {
                    persistPlaybackIntentFromPlayer();
                    mainHandler.postDelayed(this, 15000);
                }
            } catch (Throwable ignored) {
            }
        }
    };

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
            String title = entry != null ? entry.optString("title", "") : "";
            String artist = entry != null ? entry.optString("artist", "") : "";
            Notification notification = builder
                    .setSmallIcon(androidx.media3.session.R.drawable
                            .media3_notification_small_icon)
                    .setContentTitle(title.isEmpty() ? "Flute" : title)
                    .setContentText(artist)
                    .setContentIntent(sessionActivityPendingIntent())
                    .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                    .setSilent(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build();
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
     *  button-less zombie foreground card up forever. */
    private final Runnable resurrectionCleanupRunnable = () -> {
        try {
            if (sInstance != this || resurrectionNotification == null) return;
            if (sWebEngineActive) {
                // Web audio owns this same card/service now; a
                // stale placeholder cleanup must never stop it.
                resurrectionNotification = null;
                return;
            }
            if (player != null && player.getCurrentMediaItem() != null) {
                resurrectionNotification = null;
                return;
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
    };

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
            boolean wasPlaying = getSharedPreferences(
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

    /** Load one queue entry paused (restart restore). Generation-
     *  guarded like an advance: a web ACTION_PLAY landing during
     *  the resolve wins and this load is discarded. */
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
            final String videoId = entry.optString("videoId", "");
            if (videoId.isEmpty()) return;
            final long gen = sNativeAdvanceGen.incrementAndGet();
            resolveQueueStream(videoId, result -> {
                try {
                    if (gen != sNativeAdvanceGen.get() || player == null
                            || player.getCurrentMediaItem() != null) {
                        return; // a newer play won
                    }
                    if (result == null || result.url == null
                            || result.url.isEmpty()) {
                        DiagnosticsLog.log("NOTIF",
                                "paused restore resolve failed for \"" + videoId + "\"");
                        return; // cleanup runnable removes placeholder
                    }
                    MediaItem item = toMediaItem(result.url, entry, uaOf(result));
                    if (item == null) return;
                    sCurrentVideoId = videoId;
                    currentUserAgent = uaOf(result);
                    clearWebEngineMode("native restart restore");
                    sNativePlaying = true;
                    player.setMediaItem(item, Math.max(0, positionMs));
                    player.pause();
                    player.prepare();
                    updateCustomLayout(false);
                    // Replace the placeholder with the exact card
                    // and keep the service foreground while paused.
                    schedulePausedForegroundHold(true);
                    refillWindowFromQueue("restart restore");
                    DiagnosticsLog.log("NOTIF", "paused card restored — \""
                            + entry.optString("title", "") + "\"");
                } catch (Throwable ignored) {
                }
            });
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
    private static final int MAX_ERROR_RETRIES = 2;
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
    /** Stage 2 full-queue timeline flag (separate checkpoint,
     *  default OFF, not live). Lifecycle: ON only when the
     *  persisted pref is set true AND the player was built with
     *  the resolver factory (sStage2PlayerBuilt, captured in
     *  buildPlayer) — toggling the pref under a window-built
     *  player logs "pending player rebuild" and changes nothing,
     *  so flute-queue:// items can never land in a player that
     *  cannot resolve them. OFF (pref false) returns sync/refill
     *  to the Stage 1 window immediately; the resolver stays in
     *  the factory for the player's life so an already-loaded
     *  timeline item never strands. Readers: isStage2Active,
     *  buildPlayer, getCurrentStateJson, bridge getter. */
    public static final String NATIVE_QUEUE_KEY_STAGE2 =
            "queue_owner_stage2";
    private static volatile boolean sQueueOwnerStage2 = false;
    private static volatile boolean sQueueOwnerStage2Loaded = false;
    private boolean sStage2PlayerBuilt = false;

    public static boolean isQueueOwnerStage2(Context ctx) {
        if (!sQueueOwnerStage2Loaded && ctx != null) {
            try {
                sQueueOwnerStage2 = ctx.getSharedPreferences(
                        NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE)
                        .getBoolean(NATIVE_QUEUE_KEY_STAGE2, false);
            } catch (Throwable ignored) {
            }
            sQueueOwnerStage2Loaded = true;
        }
        return sQueueOwnerStage2;
    }

    /** Stage 2 is active only when the flag is ON and THIS
     *  player was built with the resolver factory. */
    private boolean isStage2Active() {
        return sStage2PlayerBuilt && sQueueOwnerStage2;
    }

    /** Bridge setter (main thread). Persist + apply/rollback on
     *  the live player when it can honour the flag; otherwise
     *  the change waits for the next player build. */
    public static void setQueueOwnerStage2(Context ctx, boolean on) {
        try {
            sQueueOwnerStage2 = on;
            sQueueOwnerStage2Loaded = true;
            if (ctx != null) {
                ctx.getSharedPreferences(NATIVE_QUEUE_PREFS,
                        Context.MODE_PRIVATE).edit()
                        .putBoolean(NATIVE_QUEUE_KEY_STAGE2, on).apply();
            }
            FlutePlaybackService s = sInstance;
            if (s == null || s.player == null) {
                DiagnosticsLog.log("STATE", "queue-owner stage2 "
                        + (on ? "ON" : "OFF")
                        + " — applies at next player build");
                return;
            }
            if (on && !s.sStage2PlayerBuilt) {
                DiagnosticsLog.log("STATE", "queue-owner stage2 ON"
                        + " — pending player rebuild (window player"
                        + " cannot resolve flute-queue URIs),"
                        + " Stage 1 window kept");
                return;
            }
            s.applyEffectiveRepeatMode("stage2 toggle");
            if (on) {
                s.applyStage2Timeline("stage2 toggle", -1, 0, false);
            } else {
                // Rollback: window refill trims the full timeline
                // back to [prev, current, next, next2] around the
                // current item; resolver stays for its URI.
                s.refillWindowFromQueue("stage2 off");
            }
            DiagnosticsLog.log("STATE", "queue-owner stage2 "
                    + (on ? "ON — full-queue timeline" : "OFF — Stage 1 window"));
        } catch (Throwable ignored) {
        }
    }

    /** Player repeat mode for the current repeat name + stage:
     *  Stage 2 repeat-all loops the full timeline in ExoPlayer;
     *  Stage 1 must never see REPEAT_MODE_ALL (wrap neighbours
     *  are materialised by window refill instead). */
    private int effectivePlayerRepeatMode() {
        if (isStage2Active()) {
            switch (FluteQueueTimeline.repeatForMode(sRepeatModeName)) {
                case ALL:
                    return Player.REPEAT_MODE_ALL;
                case ONE:
                    return Player.REPEAT_MODE_ONE;
                default:
                    return Player.REPEAT_MODE_OFF;
            }
        }
        return ("one".equals(sRepeatModeName) || sRepeatTwo)
                ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF;
    }

    private void applyEffectiveRepeatMode(String why) {
        try {
            sRepeatMode = effectivePlayerRepeatMode();
            if (player != null) player.setRepeatMode(sRepeatMode);
            DiagnosticsLog.log("STATE", "repeat mode applied (" + why
                    + "): name=" + sRepeatModeName
                    + " playerMode=" + sRepeatMode
                    + " stage2=" + isStage2Active());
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
     *  restarts) EXCEPT a DOUBLE Next/Prev within 800ms changes
     *  song, and the new song then repeats. Web sends the
     *  distinct name "two" (APK >= 1.8.33; older APKs got "one"
     *  from the web, so notification double-taps restarted). */
    private static volatile boolean sRepeatTwo = false;
    private static volatile long sLastRepeat2NextAtMs = 0;
    private static volatile long sLastRepeat2PrevAtMs = 0;
    private static final long REPEAT2_DOUBLE_MS = 800;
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
     *  the web pointer snapped 4->8. A sync whose entry AT the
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
        s.mainHandler.post(() -> {
            try {
                if (s.player == null
                        || s.player.getCurrentMediaItem() == null) return;
                // Tap on a DIFFERENT song supersedes a 2004 retry
                // still extracting for the old one — its landing
                // must not resurrect the old song over the tap.
                if (!videoId.equals(videoIdOf(
                        s.player.getCurrentMediaItem().mediaId))) {
                    s.cancelErrorRetry("explicit play tap");
                }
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
        s.mainHandler.post(() -> {
            try {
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
            if (!sRepeatTwo) { sLastRepeat2NextAtMs = 0; sLastRepeat2PrevAtMs = 0; }
            FlutePlaybackService s = sInstance;
            // Stage 2: repeat-all loops the full timeline inside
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
                        + " stage2=" + s.isStage2Active());
                // Audit (shuffle/repeat): reconcile the window with
                // the new mode. Entering repeat-all must ADD the
                // wrap neighbours at the queue ends; leaving it
                // (all -> two -> off) must CLEAR them, or natural
                // end auto-advances into the stale wrap item q[0]
                // instead of ENDED -> refill/stop. A repeat toggle
                // changes no queue entry, so no sync/refill was
                // triggered before. No-op when nothing is loaded.
                s.refillWindowFromQueue("repeat mode " + m);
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

    private static void persistNativeQueueLocked(Context ctx,
                                                 boolean queueMutation) {
        if (queueMutation) sNativeQueueRevision++;
        if (ctx == null) return;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(
                    NATIVE_QUEUE_PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = prefs.edit();
            ed.putString(NATIVE_QUEUE_KEY_JSON, nativeQueueJsonLocked().toString());
            ed.putInt(NATIVE_QUEUE_KEY_INDEX, sNativeQueueIndex);
            ed.putString(NATIVE_QUEUE_KEY_REPEAT, sRepeatModeName);
            ed.putFloat(NATIVE_QUEUE_KEY_SPEED, sPlaybackSpeed);
            ed.putBoolean(NATIVE_QUEUE_KEY_IS_PLAYLIST, sQueueIsPlaylist);
            ed.putBoolean(NATIVE_QUEUE_KEY_NO_REFILL, sQueueNoRefillAtEnd);
            ed.putLong(NATIVE_QUEUE_KEY_REVISION, sNativeQueueRevision);
            ed.putString(NATIVE_QUEUE_KEY_WEB_SESSION, sQueueWebSessionId);
            ed.putLong(NATIVE_QUEUE_KEY_WEB_REVISION, sQueueWebRevision);
            ed.putString(NATIVE_QUEUE_KEY_SIGNATURE, sQueueSignature);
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
                    + e.optLong("durationMs", 0));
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
            boolean payloadNoRefill = payload.optBoolean("noRefillAtEnd", false);
            boolean payloadIsPlaylist = payload.optBoolean("isPlaylist", false)
                    || "playlist".equals(payload.optString("queueContext", ""))
                    || "playlist".equals(payload.optString("source", ""));
            // Stage 1 owner protocol: session + monotonic revision.
            // A same-session stale revision is rejected whole — an
            // old debounced sync must never overwrite a newer queue.
            // Same revision + same signature is idempotent (already
            // applied): no queue replace, no generation bump, but
            // the window refill safety below still runs. Legacy
            // payloads (older web) accept exactly as before.
            String incomingSession = payload.optString("queueSessionId", "");
            long incomingRevision = payload.optLong("queueRevision", 0);
            long baseNativeRevision = payload.optLong("baseNativeRevision", 0);
            int clampedForSignature = next.isEmpty() ? 0
                    : Math.max(0, Math.min(index, next.size() - 1));
            String incomingSignature = FluteQueueOwner.signature(
                    queueSignatureRows(next), clampedForSignature,
                    payloadIsPlaylist, payloadNoRefill);
            FluteQueueOwner.SyncDecision ownerDecision;
            synchronized (sNativeQueueLock) {
                ownerDecision = FluteQueueOwner.decideSync(
                        incomingSession, incomingRevision,
                        sQueueWebSessionId, sQueueWebRevision,
                        incomingSignature.equals(sQueueSignature));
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
                if (svcIdem != null) svcIdem.refillWindowFromQueue("queue sync");
                return;
            }
            synchronized (sNativeQueueLock) {
                // Stamp the applied web sync before persist so the
                // revision triple survives process death with the
                // queue it describes.
                if (incomingRevision > 0 && !incomingSession.isEmpty()) {
                    sQueueWebSessionId = incomingSession;
                    sQueueWebRevision = incomingRevision;
                } else {
                    sQueueWebSessionId = "";
                    sQueueWebRevision = 0;
                }
                sQueueSignature = incomingSignature;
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
                // A sync that CONFIRMS the intended index/entry is
                // not stale and must not discard the in-flight
                // advance (generation bump) before it lands.
                boolean confirmsAdvance = advanceInFlight
                        && clamped == intended && intendedEntryIntact;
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
            if (svc != null) svc.refillWindowFromQueue("queue sync");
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
     * FluteBridge.resolveAudio does — StreamUrlCache first (8-min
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

    private void resolveQueueStream(final String videoId,
                                    final NewPipeAudio.AudioCallback cb) {
        resolveQueueStream(videoId, false, true, false, cb);
    }

    private void resolveQueueStreamBg(final String videoId,
                                      final NewPipeAudio.AudioCallback cb) {
        // Stale-slot fix (2026-12-20, Wanting You): a background
        // neighbour refill must NOT re-serve a cache hit aged past
        // the fresh-link stale threshold (opus 100s / m4a 240s)
        // into the window slot — the slot was then born stale and
        // only aged further. Refresh it in the background; the
        // aged entry stays as last-resort fallback below.
        resolveQueueStream(videoId, false, false, true, cb);
    }

    private void resolveQueueStream(final String videoId, boolean forceFresh, boolean urgent,
                                    boolean refreshStaleForPrefetch,
                                    final NewPipeAudio.AudioCallback cb) {
        // Item 12: downloaded tracks advance from disk first —
        // before the stream-URL cache (which can hold a stale,
        // soon-403 URL) and before any network extraction.
        String offline = downloadedUrl(videoId);
        if (offline != null) {
            DiagnosticsLog.log("ENGINE", "advance from download cache for \""
                    + videoId + "\" — no extraction");
            final NewPipeAudio.AudioResult hit = new NewPipeAudio.AudioResult();
            hit.url = offline;
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .post(() -> cb.onResult(hit));
            return;
        }
        // Fresh-link guard (2026-12-18 evening): an URGENT advance
        // must not gamble on an aged cached link (opus >120s /
        // m4a >300s — the 403-on-advance shape). It extracts
        // fresh; the aged entry stays cached for background
        // resolve (full TTL) and as a last-resort fallback below
        // if the fresh extraction fails. Background neighbour
        // refill keeps the full TTL exactly as before.
        StreamUrlCache.Entry agedFallback = null;
        if (forceFresh) {
            // Item 8 retry: never reuse the cached URL that just
            // failed / went stale — extract fresh.
            StreamUrlCache.invalidate(videoId);
            NewPipeAudio.markStreamFailed(videoId);
        } else {
            StreamUrlCache.Entry cached = urgent
                    ? StreamUrlCache.getForUrgent(videoId)
                    : StreamUrlCache.get(videoId);
            if (cached != null && refreshStaleForPrefetch
                    && cached.isStaleForPrefetch(
                            System.currentTimeMillis())) {
                DiagnosticsLog.log("ENGINE", "window refill refreshing stale cached link for \""
                        + videoId + "\" ("
                        + (cached.ageMs(System.currentTimeMillis()) / 1000)
                        + "s old, " + cached.formatClass
                        + ") — slot must not be born stale");
                cached = null;
            }
            if (cached != null) {
                DiagnosticsLog.log("ENGINE", "stream URL cache hit for \"" + videoId + "\"");
                final NewPipeAudio.AudioResult hit = new NewPipeAudio.AudioResult();
                hit.url = cached.url;
                hit.bitrate = cached.bitrate;
                hit.mimeType = cached.mimeType;
                hit.formatName = cached.formatName;
                hit.formatClass = cached.formatClass;
                hit.itag = cached.itag;
                hit.durationSec = cached.durationSec;
                // Mint proof: refill accepts a fresh-age cache
                // hit of a per-video-dead format instead of
                // backing off (freshExtraction stays false).
                hit.mintedAtMs = cached.fetchedAtMs;
                hit.userAgent = cached.userAgent;
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .post(() -> cb.onResult(hit));
                return;
            }
            if (urgent || refreshStaleForPrefetch) {
                agedFallback = StreamUrlCache.peek(videoId);
            }
        }
        final StreamUrlCache.Entry fallback = agedFallback;
        NewPipeAudio.extractAudio(videoId, result -> {
            if (result.url != null && !result.url.isEmpty()) {
                // putResult, not put (extraction audit 2026-12-19):
                // a joined/late extraction keeps its real mint
                // age instead of resetting the URL age clock.
                StreamUrlCache.putResult(videoId, result);
                cb.onResult(result);
                return;
            }
            // Fresh extraction failed: aged cached link as last
            // resort beats skipping the song (a 403 on it still
            // lands in the 2004 in-place retry). Never first.
            if (fallback != null
                    && !fallback.isExpired(System.currentTimeMillis())
                    && !NewPipeAudio.isFormatDead(videoId,
                            fallback.formatClass)) {
                DiagnosticsLog.log("ENGINE", "fresh extraction failed for \""
                        + videoId + "\" — aged cached link as last resort");
                final NewPipeAudio.AudioResult hit =
                        new NewPipeAudio.AudioResult();
                hit.url = fallback.url;
                hit.bitrate = fallback.bitrate;
                hit.mimeType = fallback.mimeType;
                hit.formatName = fallback.formatName;
                hit.formatClass = fallback.formatClass;
                hit.itag = fallback.itag;
                hit.durationSec = fallback.durationSec;
                hit.mintedAtMs = fallback.fetchedAtMs;
                hit.userAgent = fallback.userAgent;
                cb.onResult(hit);
                return;
            }
            cb.onResult(result);
        }, urgent);
    }

    /** Fresh-link prefetch extraction: bypasses the stream-URL
     *  cache WITHOUT invalidating it or marking the format failed
     *  (the neighbour's link merely aged — it is not dead, and it
     *  stays in the slot + cache until a fresh link actually
     *  lands). Background priority: never competes with a tap.
     *  Success is cached like every other extraction. */
    private void resolveQueueStreamFreshPrefetch(
            final String videoId, final NewPipeAudio.AudioCallback cb) {
        NewPipeAudio.extractAudio(videoId, result -> {
            if (result.url != null && !result.url.isEmpty()) {
                StreamUrlCache.putResult(videoId, result);
            }
            cb.onResult(result);
        }, false);
    }

    /** Abyss Watchers 2026-12-18: an extraction result whose
     *  format is dead FOR THIS VIDEO (joined a pre-mark
     *  extraction, or both-dead ranking) used to be discarded /
     *  re-extracted even though the same extraction carried the
     *  other format. Swap to that alternate in place when it is
     *  per-video alive (global-only death does not block a fresh
     *  mint); cache it so the window age proof matches the slot.
     *  Returns true when the result now carries the alternate. */
    private boolean swapResultToLiveAlternate(
            String videoId, NewPipeAudio.AudioResult result, String why) {
        try {
            if (result == null || result.alternateUrl == null
                    || result.alternateUrl.isEmpty()
                    || result.alternateFormatClass == null
                    || result.alternateFormatClass.isEmpty()
                    || result.alternateFormatClass.equals(result.formatClass)
                    || NewPipeAudio.isFormatDeadForVideo(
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
            NewPipeAudio.noteChosenFormat(videoId, result.formatClass);
            // Alternate shares the extraction's mintedAtMs, so
            // putResult caches its real age, not swap time.
            StreamUrlCache.putResult(videoId, result);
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
     * refillWindowFromQueue; the old "web re-sends the hints"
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

    /** Re-check (2026-12-16) slow-load fix: notification / session /
     *  headphone Next-Prev always went through playQueueEntryAt,
     *  which re-resolves (cache hit at best) and reloads a SINGLETON
     *  — discarding the pre-buffered [prev,current,next,next2]
     *  window item ExoPlayer already holds. That turned a gapless
     *  seek (~0.1-0.3s, like the in-app advance) into a
     *  prepare+rebuffer (~0.5-1.5s) on every lockscreen/headphone
     *  skip. When the window slot beside the current item IS the
     *  target queue entry (exact mediaId, live format or fully
     *  downloaded), seek to it instead. Pointer + last-advance
     *  grace are set exactly as onAdvanceResolved sets them, so a
     *  stale web sync cannot revert the move; the SEEK transition
     *  also aligns the pointer and refills the window. Returns
     *  false (caller falls back to playQueueEntryAt) when the slot
     *  does not hold the target, the format is dead, or the player
     *  is ENDED/IDLE/errored (a window seek there is unreliable —
     *  the queue resolve reloads fresh). Main thread only. */
    // ---- Optimistic card metadata (2026-12-20 speed audit) ----
    // When Next/Prev cannot window-seek, the target resolves in
    // the background while the card kept showing the OLD song —
    // perceived slowness even when audio landed fast. The queue
    // entry's title/artist/artwork are known at the tap, so the
    // notification provider shows them at 0ms until the real item
    // loads. Lifecycle: ON in playQueueEntryAt (entry known,
    // resolve starting); OFF on landing (onAdvanceResolved
    // success), on give-up, on cancelPendingLoad, on any real
    // media-item transition, on window seek (real metadata is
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
            MediaMetadata opt = optimisticCardMetadata();
            if (opt != null && opt.title != null) return opt.title.toString();
            if (sWebEngineActive && !webEngineTitle.isEmpty()) {
                return webEngineTitle;
            }
            if (player != null) {
                MediaMetadata real = player.getMediaMetadata();
                if (real != null && real.title != null) {
                    return real.title.toString();
                }
            }
        } catch (Throwable ignored) {}
        return "";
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

    private boolean tryWindowSeekToQueueIndex(int targetIndex, int step) {
        try {
            if (player == null || step == 0) return false;
            int state = player.getPlaybackState();
            if (state != Player.STATE_READY
                    && state != Player.STATE_BUFFERING) return false;
            final JSONObject entry;
            synchronized (sNativeQueueLock) {
                if (targetIndex < 0 || targetIndex >= sNativeQueue.size()) {
                    return false;
                }
                entry = copyQueueEntry(sNativeQueue.get(targetIndex));
            }
            String expectedId = queueEntryMediaId(entry);
            if (expectedId.isEmpty()) return false;
            int cur = player.getCurrentMediaItemIndex();
            int slot = cur + (step > 0 ? 1 : -1);
            if (cur < 0 || slot < 0 || slot >= player.getMediaItemCount()) {
                return false;
            }
            MediaItem slotItem = player.getMediaItemAt(slot);
            if (slotItem == null || !expectedId.equals(slotItem.mediaId)) {
                return false;
            }
            if (isDeadWindowItem(slotItem)) {
                DiagnosticsLog.log("ENGINE", "window seek miss: slot format dead for \""
                        + entry.optString("videoId", "") + "\" — resolving fresh alternate");
                return false;
            }
            // Stale-slot fix: never seek into an aged prefetched
            // link (Wanting You 403) — miss on purpose so the
            // urgent queue resolve re-extracts fresh.
            if (isStaleWindowItem(slotItem, true)) {
                DiagnosticsLog.log("ENGINE", "window seek miss: slot link stale for \""
                        + entry.optString("videoId", "") + "\" (age="
                        + windowItemAgeSec(slotItem)
                        + "s) — resolving fresh");
                return false;
            }
            // Latest tap wins over a pending advance / radio refill.
            clearOptimisticCard();
            cancelPendingLoad(step > 0 ? "window seek next" : "window seek prev");
            clearWebEngineMode("native window seek");
            sNativePlaying = true;
            if (step > 0) player.seekToNextMediaItem();
            else player.seekToPreviousMediaItem();
            player.play();
            // Keep the card: re-publish layout so Media3 re-posts
            // the notification for the new item instead of the
            // card vanishing across the transition/load.
            updateCustomLayout(true);
            synchronized (sNativeQueueLock) {
                sNativeQueueIndex = targetIndex;
                persistNativeQueueLocked(getApplicationContext());
            }
            clearPendingAdvance();
            sLastAdvanceIndex = targetIndex;
            sLastAdvanceVideoId = entry.optString("videoId", "");
            sLastAdvanceInstanceId = entry.optString("instanceId", "");
            sLastAdvanceAtMs = System.currentTimeMillis();
            sCurrentVideoId = entry.optString("videoId", "");
            DiagnosticsLog.log("ENGINE", "window seek "
                    + (step > 0 ? "NEXT" : "PREV") + " \""
                    + entry.optString("title", "") + "\" index=" + targetIndex
                    + " (pre-buffered, no re-resolve)");
            notifyTrackChangedIfNoController(entry);
            refillWindowFromQueue(step > 0 ? "window seek+next" : "window seek+prev");
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "window seek failed: " + t);
            return false;
        }
    }

    /** Window-seek first, queue resolve otherwise. Every explicit
     *  Next/Prev surface (notification, session/headphone, Repeat-2
     *  double-tap) goes through here so they all get the gapless
     *  path; ENDED/radio/restart keep playQueueEntryAt directly. */
    /** Next-instant silence (2026-12-18 20:45 IST report, Abyss
     *  re-check same night): a manual Next/Prev whose target is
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
        // Explicit Next/Prev supersedes a 2004 retry extraction
        // still running for the old item (its landing must not
        // hijack the advance, even back to the same mediaId).
        cancelErrorRetry(step > 0 ? "advance next" : "advance prev");
        noteExplicitPlaySuperseded(step > 0 ? "next" : "prev");
        // Stage 2: timeline seek (resolver loads just-in-time).
        if (tryStage2SeekToQueueIndex(targetIndex, step, 0)) return;
        if (tryWindowSeekToQueueIndex(targetIndex, step)) return;
        // No live window slot: silence the old song at the tap
        // while the target resolves (see helper above).
        pauseOldAudioForManualAdvance("advance "
                + (step > 0 ? "NEXT" : "PREV") + " miss");
        playQueueEntryAt(targetIndex, step);
    }

    private void playQueueEntryAt(final int targetIndex, final int step,
                                  final int skipsLeft,
                                  final long startPositionMs) {
        // A queue play (advance / terminal skip / toggle reload /
        // restore) supersedes any 2004 retry still extracting.
        cancelErrorRetry("queue play");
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
        // Fallback (no live window slot): old item stays loaded
        // while resolving — reassert the card (now showing the
        // target), never stop/clear.
        try { updateCustomLayout(showPauseIcon()); }
        catch (Throwable ignored) {}
        // Stage 2: ENDED / radio / restart landings seek the
        // timeline directly; resolve path remains the fallback.
        if (tryStage2SeekToQueueIndex(playableIndex, step,
                startPositionMs)) {
            return;
        }
        resolveQueueStream(videoId, result -> onAdvanceResolved(
                entry, playableIndex, step, skipsLeft, false, gen, result,
                startPositionMs));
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
                                   NewPipeAudio.AudioResult result,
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
            if (result == null || result.url == null || result.url.isEmpty()) {
                DiagnosticsLog.log("ENGINE", "native advance FAILED for \"" + videoId
                        + "\" (" + (result == null || result.error == null
                        ? "extraction failed" : result.error) + ")"
                        + (retriedFresh ? "" : " — retrying fresh once"));
                if (!retriedFresh) {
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
                    resolveQueueStream(videoId, true, true, false, retry -> onAdvanceResolved(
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
                return;
            }
            clearPendingAdvance();
            clearOptimisticCard();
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
            // and the window (or a web advance) already started
            // this song — reloading it as a singleton would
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
                refillWindowFromQueue("native advance");
                return;
            }
            // Stage 2 landing: full timeline at the playable
            // index (resolver cache-hits the result just resolved)
            // instead of a singleton + window refill.
            if (isStage2Active() && applyStage2Timeline(
                    "native advance resolved", playableIndex,
                    startPositionMs, true)) {
                player.seekTo(playableIndex,
                        Math.max(0, startPositionMs));
                player.play();
                persistPlaybackIntent(true, true, startPositionMs);
                updateCustomLayout(true);
                DiagnosticsLog.log("ENGINE", "stage2 advance PLAY \""
                        + entry.optString("title", "") + "\" (" + videoId
                        + ") index=" + playableIndex);
                notifyTrackChangedIfNoController(entry);
                return;
            }
            // Play with the UA THIS result was fetched with
            // (InnerTube fast path or NewPipe/download default) —
            // never keep a previous track's UA (CDN 403 / 2004).
            currentUserAgent = uaOf(result);
            if (startPositionMs > 0) {
                player.setMediaItem(item, startPositionMs);
            } else {
                player.setMediaItems(Collections.singletonList(item),
                        /* resetPosition= */ true);
            }
            player.prepare();
            player.play();
            persistPlaybackIntent(true, true, startPositionMs);
            updateCustomLayout(true); // card re-post across load
            DiagnosticsLog.log("ENGINE", "native advance PLAY \""
                    + entry.optString("title", "") + "\" (" + videoId
                    + ") index=" + playableIndex);
            notifyTrackChangedIfNoController(entry);
            // Window refill (2026-12-16): the advance just replaced
            // the playlist with a singleton — rebuild prev/next/
            // next2 from the queue so the window never stays
            // count=1 (this also pre-warms the next URL).
            refillWindowFromQueue("native advance");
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

    // ---- Window refill from the synced queue (2026-12-16) ----
    // ROOT CAUSE of the count=1 collapse (log 2026-12-16 14:38):
    // sleep-timer stop = FluteNative.stop() -> ACTION_STOP ->
    // player.stop() + clearMediaItems() + stopSelf(), keepAliveStop
    // alongside. The queue itself survives (web state + persisted
    // native queue, index intact), but the next Play reloads ONE
    // item (ACTION_PLAY / playQueueEntryAt both setMediaItems with
    // a singleton) and NOTHING rebuilt the [prev, current, next,
    // next2] window: syncNativeQueue deliberately never touched
    // the window, and the web only re-sends neighbours on
    // TrackChanged / queue mutation — a resume of the SAME track
    // after a stop fires neither. Result: every in-app Next logged
    // "advance NEXT miss: no next item (count=1, current=0)" and
    // fell back to web resolve-and-play (dead with the app closed),
    // ExoPlayer reported no COMMAND_SEEK_TO_NEXT, and gapless /
    // natural-end window advance had nowhere to go. Boot re-sync
    // adopted the 13-entry queue the same way — pointer right,
    // player still count=1.
    // FIX: native rebuilds the window from its OWN synced queue
    // around whatever item is loaded — on queue sync, on
    // ACTION_PLAY, after a native advance lands, and on AUTO/SEEK
    // transitions (so the window keeps rolling in the background
    // with the WebView frozen). Neighbour URLs resolve through the
    // same resolveQueueStream path (download cache -> stream-URL
    // cache -> NewPipe); inserts/replaces touch only NON-current
    // slots, so playback never jumps. The web's SET_NEXT/PREV/
    // NEXT2 hints still work exactly as before — both sides write
    // the same slots with the same mediaIds and dedupe on match.
    private static final java.util.Set<String> sWindowRefillInFlight =
            java.util.Collections.synchronizedSet(new HashSet<>());
    private static final java.util.Map<String, Long> sWindowRefillFailedAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long WINDOW_REFILL_RETRY_MS = 60000;
    // Load-path fix (2026-12-16): neighbour refill used to extract
    // prev/next/next2 IMMEDIATELY on ACTION_PLAY/transition while
    // the tapped song was still buffering (log 20:28:16-18) —
    // three extractions competing with the current load. Now a
    // refill that lands while BUFFERING only fills cache/download
    // hits immediately; extraction slots defer until READY (2.5s
    // timer backstop). Duplicate triggers for the same current
    // item inside a short window coalesce, and an already-correct
    // window is a no-op — the transition churn of duplicate cache
    // hits is gone.
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private String pendingRefillReason = null;
    private final Runnable pendingRefillRunnable = () -> {
        String reason = pendingRefillReason;
        // Keep pendingRefillReason SET: the READY handler still
        // owes the extraction refill, and refillWindowFromQueue
        // only arms a new backstop timer when it is null — so a
        // song stuck BUFFERING (paused mid-buffer, network stall,
        // sleep-timer pause) cannot re-defer itself every 2.5s
        // forever. The timer is a one-shot backstop, not a loop.
        if (reason != null) refillWindowFromQueue(reason + "+deferred");
    };
    private String lastRefillMediaId = "";
    private long lastRefillAtMs = 0;
    private static final long REFILL_COALESCE_MS = 750;
    // Fix 3+4: chain refills only unblock next2 after next lands —
    // 3 hops cover prev/next/next2. Uncapped, a dead-format slot
    // re-chained forever (reason suffix "+chain+chain+..." in log).
    private static final int MAX_REFILL_CHAIN = 3;
    private static int refillChainDepth(String reason) {
        int depth = 0, i = 0;
        while (reason != null && (i = reason.indexOf("+chain", i)) >= 0) {
            depth++; i += 6;
        }
        return depth;
    }
    private static final long REFILL_DEFER_BACKSTOP_MS = 2500;

    /** True while the current item is still buffering — the bridge
     *  delays background neighbour extraction until this clears so
     *  it cannot steal bandwidth from the tapped song's load. */
    public static boolean isBufferingCurrent() {
        FlutePlaybackService s = sInstance;
        return s != null && s.player != null
                && s.player.getPlaybackState() == Player.STATE_BUFFERING;
    }

    /** A window item whose stream format recently 2004'd —
     *  seeking into it would replay the dead URL. Such items are
     *  purged/replaced, never seeked into. Per-video death always
     *  counts. Global-only death (Abyss Watchers 2026-12-18:
     *  both formats globally dead from other songs, every
     *  neighbour backed off) counts only for an AGED link: a
     *  slot URL the cache proves fresh (same URL, inside the
     *  fresh-link stale threshold) is seekable, which is also
     *  what stops the refill re-resolving it in a loop. No cache
     *  proof / aged / mismatched URL stays conservative-dead. */
    private boolean isDeadWindowItem(MediaItem item) {
        if (item == null || item.mediaId == null) return false;
        String url = item.localConfiguration != null
                && item.localConfiguration.uri != null
                ? item.localConfiguration.uri.toString() : "";
        String cls = NewPipeAudio.formatClassOfUrl(url);
        String videoId = videoIdOf(item.mediaId);
        if (!NewPipeAudio.isFormatDead(videoId, cls)) {
            return false;
        }
        // Stale-flag fix 22:02: a slot URL the cache proves
        // FRESH (same URL, inside stale threshold) is seekable
        // whatever dead mark its format carries — the mark is
        // about the aged URL that 403'd. Without this the slot
        // never matched and refill backed off forever.
        {
            StreamUrlCache.Entry cached = StreamUrlCache.peek(videoId);
            long nowMs = System.currentTimeMillis();
            // Audit 2026-12-19: fresh AGE alone is not proof —
            // an entry minted BEFORE this video's dead mark is
            // the pre-mark shape that just failed, however young.
            // Only a post-mark mint (both-dead fresh extraction)
            // is seekable. Global-only death has no per-video
            // mark (0), so the age rule alone decides there.
            if (cached != null && !cached.isExpired(nowMs)
                    && !cached.isStaleForPrefetch(nowMs)
                    && cached.fetchedAtMs >= NewPipeAudio
                            .videoFormatDeadMarkAtMs(videoId, cls)
                    && Uri.parse(cached.url).toString().equals(url)) {
                return false; // fresh mint, dead mark is about aged urls
            }
            // Fresh hint proof (rejectDeadHintItem): a just-minted
            // InnerTube hint has no cache entry (its URL must
            // never enter StreamUrlCache — different UA), so its
            // acceptance time is the age proof. Global-only death
            // only: a per-video mark set after acceptance (proof
            // predates it) kills the slot again.
            if (!NewPipeAudio.isFormatDeadForVideo(videoId, cls)) {
                Long hintAt = sFreshHintProofAtMs.get(videoId + "|" + url);
                if (hintAt != null
                        && nowMs - hintAt < staleThresholdMs(cls)
                        && hintAt >= NewPipeAudio
                                .videoFormatDeadMarkAtMs(videoId, cls)) {
                    return false;
                }
            }
        }
        // Re-check (2026-12-16): a fully-downloaded item serves its
        // bytes from disk by videoId cache key — the stored URL's
        // format being marked dead cannot 2004 it, so seek-back to
        // a downloaded song stays an instant window seek.
        return downloadedUrl(videoIdOf(item.mediaId)) == null;
    }

    /** Track-end double-start guard (2026-12-16 live report:
     *  next song started, then started again): true when the
     *  player is already starting the SAME song a second advance
     *  is about to load — web + native both advancing (ENDED
     *  forward race, trim-end + natural end, stale YT ENDED), or
     *  a native advance resolving after the window already
     *  auto-advanced into the entry. The old guards compared the
     *  exact mediaId, but the bridge play path carries no
     *  instanceId (bare videoId) while queue/window items carry
     *  videoId#instanceId, so the overlap never matched and
     *  ACTION_PLAY reloaded the song from 0:00. Compatible =
     *  same videoId and instanceIds equal or either side empty
     *  (two different stacked copies both carrying ids never
     *  dedupe). Narrow on purpose: only while playWhenReady in
     *  READY/BUFFERING inside the first seconds — an explicit
     *  replay later in the song, a paused reload, a repeat-one
     *  ENDED reload and a dead-format retry all load as before. */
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
            return !isDeadWindowItem(current);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Fresh-link stale threshold for a format class (same
     *  values StreamUrlCache.Entry.isStaleForPrefetch uses). */
    private static long staleThresholdMs(String formatClass) {
        return NewPipeAudio.FORMAT_OPUS.equals(formatClass)
                ? StreamUrlCache.PREFETCH_OPUS_STALE_MS
                : StreamUrlCache.PREFETCH_M4A_STALE_MS;
    }

    /** Urgent-use age limit for a window slot (same values
     *  StreamUrlCache.Entry.isTooOldForUrgent uses): a manual
     *  Next/Prev must not seek into a link older than this. */
    private static long urgentThresholdMs(String formatClass) {
        return NewPipeAudio.FORMAT_OPUS.equals(formatClass)
                ? StreamUrlCache.URGENT_OPUS_MAX_AGE_MS
                : StreamUrlCache.URGENT_M4A_MAX_AGE_MS;
    }

    private static String windowItemUrl(MediaItem item) {
        return item != null && item.localConfiguration != null
                && item.localConfiguration.uri != null
                ? item.localConfiguration.uri.toString() : "";
    }

    /** Record when a window item's link was minted (see
     *  sFreshHintProofAtMs lifecycle). Called from both
     *  toMediaItem overloads, so hints, refills, fresh-link
     *  swaps and the current item (tomorrow's prev slot) all
     *  carry proof. A cache-matching URL records the cache
     *  mint time; an uncached URL (InnerTube mint / aged
     *  fallback whose cache entry is gone) records now ONLY if
     *  no proof exists yet — the earliest proof wins. */
    private static void noteWindowItemAgeProof(String videoId, String url) {
        try {
            if (videoId == null || videoId.isEmpty()
                    || url == null || url.isEmpty()) return;
            String normUrl = Uri.parse(url).toString();
            String key = videoId + "|" + normUrl;
            long nowMs = System.currentTimeMillis();
            long proof = nowMs;
            StreamUrlCache.Entry cached = StreamUrlCache.peek(videoId);
            if (cached != null
                    && Uri.parse(cached.url).toString().equals(normUrl)) {
                proof = cached.fetchedAtMs;
            }
            Long existing = sFreshHintProofAtMs.get(key);
            if (existing != null && existing <= proof) return;
            if (sFreshHintProofAtMs.size() > 128) {
                sFreshHintProofAtMs.entrySet().removeIf(
                        e -> nowMs - e.getValue()
                                >= StreamUrlCache.URGENT_M4A_MAX_AGE_MS);
            }
            sFreshHintProofAtMs.put(key, proof);
        } catch (Throwable ignored) {
        }
    }

    /** Mint time of a window slot's link, or 0 when unknown:
     *  cache entry carrying the same URL first (real mint),
     *  else the acceptance proof. */
    private long windowItemMintedAtMs(MediaItem item) {
        if (item == null || item.mediaId == null) return 0;
        String videoId = videoIdOf(item.mediaId);
        String url = windowItemUrl(item);
        if (url.isEmpty()) return 0;
        StreamUrlCache.Entry cached = StreamUrlCache.peek(videoId);
        if (cached != null
                && Uri.parse(cached.url).toString().equals(url)) {
            return cached.fetchedAtMs;
        }
        Long proof = sFreshHintProofAtMs.get(videoId + "|" + url);
        return proof != null ? proof : 0;
    }

    /** Stale-slot fix (2026-12-20, Wanting You both-format 403):
     *  the refill / match / seek checks were age-blind — a slot
     *  holding the right mediaId with a live format counted as
     *  correct forever, so a link prefetched 10-14 min earlier
     *  (cache long expired, fresh-link tick gated on playing)
     *  was seeked into and 403'd on both formats. A slot is
     *  stale when its link's age passes the prefetch threshold
     *  (background correctness: refill/match, opus 100s /
     *  m4a 240s) or the urgent threshold (manual seek, opus
     *  120s / m4a 300s). Unknown age counts as stale: every
     *  insertion path records proof now, so an unproven slot
     *  predates the proof or outlived it — either way its link
     *  cannot be trusted, and the caller re-extracts instead
     *  of gambling. Downloaded / local-file items are exempt
     *  (bytes from disk cannot 403). */
    private boolean isStaleWindowItem(MediaItem item, boolean forUrgentUse) {
        if (item == null || item.mediaId == null) return false;
        String url = windowItemUrl(item);
        if (url.isEmpty() || url.startsWith("file:")
                || url.startsWith("content:")) return false;
        if (downloadedUrl(videoIdOf(item.mediaId)) != null) return false;
        long mintedAt = windowItemMintedAtMs(item);
        if (mintedAt <= 0) return true;
        String cls = NewPipeAudio.formatClassOfUrl(url);
        long limit = forUrgentUse ? urgentThresholdMs(cls)
                : staleThresholdMs(cls);
        return System.currentTimeMillis() - mintedAt > limit;
    }

    /** Age of a slot link in seconds for logs (-1 = unknown). */
    private long windowItemAgeSec(MediaItem item) {
        long mintedAt = windowItemMintedAtMs(item);
        return mintedAt > 0
                ? Math.max(0, (System.currentTimeMillis() - mintedAt) / 1000)
                : -1;
    }

    /** True when a resolve result is a fresh mint for refill
     *  purposes: minted by this extraction, OR a cache hit whose
     *  mint age is inside the stale threshold and postdates this
     *  video's dead mark (both-dead fresh mint re-served from
     *  cache). Audit 2026-12-19: freshExtraction=false alone
     *  made refill back off 60s + invalidate a fresh-age
     *  per-video-dead cache hit, emptying the slot it had just
     *  pre-buffered. No mint proof (0) = not fresh. */
    private static boolean isFreshMint(NewPipeAudio.AudioResult result,
                                       String videoId, String formatClass) {
        if (result == null) return false;
        if (result.freshExtraction) return true;
        return result.mintedAtMs > 0
                && System.currentTimeMillis() - result.mintedAtMs
                        < staleThresholdMs(formatClass)
                && result.mintedAtMs >= NewPipeAudio
                        .videoFormatDeadMarkAtMs(videoId, formatClass);
    }

    /** Acceptance-time age proof for window items with no cache
     *  entry (InnerTube mint — its URL carries a different UA
     *  and must never enter StreamUrlCache). Key videoId|url.
     *  Lifecycle: ON in noteWindowItemAgeProof, called from both
     *  toMediaItem overloads at construction (cache-matching URL
     *  records the cache mint time, never construction time; an
     *  existing proof for the same URL is never refreshed — the
     *  earliest proof wins, so re-sending an aged URL cannot
     *  reset its age clock); OFF by age in isDeadWindowItem /
     *  isStaleWindowItem (past the urgent threshold the slot is
     *  stale with or without proof) + prune on insert; a later
     *  per-video dead mark also voids it in isDeadWindowItem. */
    private static final java.util.Map<String, Long> sFreshHintProofAtMs =
            new java.util.HashMap<>();

    /** Fix 3+4: web neighbour hint carrying a dead-format URL
     *  must not enter the window (same poison as refill loop:
     *  slot never matches, chain re-resolves, Next can't seek).
     *  Purges the cache entry so a later resolve is fresh.
     *  Audit 2026-12-19: GLOBAL-only death does not reject a
     *  hint that is not the aged cached URL — hints arrive
     *  straight from a bridge resolve (cache-age-filtered) or a
     *  just-minted InnerTube extraction, and the global mark is
     *  evidence about other songs' aged urls, not this mint.
     *  Per-video death, and re-sending the aged cached URL
     *  itself, still reject exactly as before. */
    private boolean rejectDeadHintItem(MediaItem item, String slot) {
        if (item == null || !isDeadWindowItem(item)) return false;
        String videoId = videoIdOf(item.mediaId);
        String url = item.localConfiguration != null
                && item.localConfiguration.uri != null
                ? item.localConfiguration.uri.toString() : "";
        String cls = NewPipeAudio.formatClassOfUrl(url);
        StreamUrlCache.Entry cached = StreamUrlCache.peek(videoId);
        boolean agedCachedUrl = cached != null
                && Uri.parse(cached.url).toString().equals(url);
        if (!cls.isEmpty() && !agedCachedUrl
                && !NewPipeAudio.isFormatDeadForVideo(videoId, cls)
                && NewPipeAudio.isFormatDeadGlobally(cls)
                && downloadedUrl(videoId) == null) {
            long nowMs = System.currentTimeMillis();
            if (sFreshHintProofAtMs.size() > 128) {
                sFreshHintProofAtMs.entrySet().removeIf(
                        e -> nowMs - e.getValue()
                                >= StreamUrlCache.URGENT_M4A_MAX_AGE_MS);
            }
            sFreshHintProofAtMs.put(videoId + "|" + Uri.parse(url).toString(), nowMs);
            DiagnosticsLog.log("ENGINE", "SET_" + slot
                    + " accepted fresh hint for \"" + videoId
                    + "\" (" + cls + " globally dead only, no aged"
                    + " cache proof — fresh mint, age proof recorded)");
            return false;
        }
        StreamUrlCache.invalidate(videoId);
        DiagnosticsLog.log("ENGINE", "SET_" + slot
                + " rejected dead-format hint for \""
                + videoId + "\" — slot cleared, cache purged");
        return true;
    }

    private static String queueEntryMediaId(JSONObject e) {
        String vid = e.optString("videoId", "");
        String inst = e.optString("instanceId", "");
        return inst.isEmpty() ? vid : vid + "#" + inst;
    }

    /** Rebuild [prev, current, next, next2] around the loaded item
     *  from the synced queue. Main thread only (all callers are).
     *  No-op when nothing is loaded (post-stop / pre-play: loading
     *  items here would resurrect a paused media card the sleep
     *  timer just dismissed), when the loaded item is not in the
     *  queue, or while a native advance is still resolving (its
     *  landing refills). Repeat-all neighbours wrap, mirroring the
     *  web's preResolveNeighbors. Empty-videoId placeholders get
     *  no slot — the queue-advance paths skip them at play time. */
    // Deferred refill (2026-12-20 speed audit): a tap-triggered
    // refill (window seek / transition / native advance / queue
    // sync) used to run its trims + slot checks + cache-hit fills
    // on the main thread in the same millisecond as the switch.
    // Now it runs 400ms after the LAST such trigger, so audio
    // start owns the tap moment; extraction slots additionally
    // still wait for READY via pendingRefillReason below.
    // Lifecycle: ON at a tap-triggered refill call; latest reason
    // replaces (rapid taps coalesce, timer re-arms); OFF when the
    // runnable fires (reason re-enters with +deferred, exempt),
    // onDestroy cancels; expiry is the 400ms itself. Immediate
    // next-tap safety: the window already holds next2/prev, so a
    // second tap inside 400ms still window-seeks; a refill owed
    // at natural end is covered by the ENDED advance path.
    private String deferredRefillReason = null;
    private long deferredRefillFirstAtMs = 0;
    private int deferredRefillRearms = 0;
    private final Runnable deferredRefillRunnable = new Runnable() {
        @Override public void run() {
        String reason = deferredRefillReason;
        if (reason == null) return;
        // R3: firing into a pending advance / ENDED / IDLE used
        // to lose the refill silently (early return, no re-arm)
        // and drain the window. Re-arm bounded (5 x 400ms).
        boolean blocked = player == null
                || player.getCurrentMediaItem() == null
                || player.getPlaybackState() == Player.STATE_ENDED
                || player.getPlaybackState() == Player.STATE_IDLE
                || sPendingAdvanceIndex >= 0;
        if (blocked && deferredRefillRearms < 5) {
            deferredRefillRearms++;
            mainHandler.postDelayed(this, 400);
            return;
        }
        deferredRefillReason = null;
        deferredRefillFirstAtMs = 0;
        deferredRefillRearms = 0;
        refillWindowFromQueue(reason + "+deferred");
        }
    };

    private void refillWindowFromQueue(String reason) {
        // Web audio owns playback in unified mode; neighbour
        // extraction would compete with the fallback/network
        // retry. Native landing clears web mode first, then the
        // normal +1/+2 refill resumes unchanged.
        if (sWebEngineActive) return;
        // Stage 2: the timeline IS the queue — reconcile it
        // instead of rebuilding a neighbour window. No neighbour
        // extraction; resolver loads just-in-time.
        if (isStage2Active()) {
            applyStage2Timeline(reason, -1, 0, false);
            return;
        }
        try {
            // R1: "window seek+next" contains "+" — the old
            // !contains("+") gate never deferred the common fast
            // path. Exempt only our own suffixes. R2: "queue sync"
            // is NOT deferred — a shuffle/queue-edit sync must
            // trim stale neighbours NOW or natural end inside
            // 400ms auto-advances into a removed song.
            if (reason != null
                    && !reason.contains("+deferred")
                    && !reason.contains("+chain")
                    && !reason.contains("+ready")
                    && (reason.startsWith("window seek")
                        || reason.startsWith("transition")
                        || reason.equals("native advance"))) {
                long now = System.currentTimeMillis();
                if (deferredRefillReason == null) {
                    deferredRefillFirstAtMs = now;
                    deferredRefillRearms = 0;
                }
                deferredRefillReason = reason;
                mainHandler.removeCallbacks(deferredRefillRunnable);
                // R4/R5: cap at first-trigger +400ms — rapid taps
                // / repeated triggers cannot starve the refill.
                long delay = Math.max(0,
                        400 - (now - deferredRefillFirstAtMs));
                mainHandler.postDelayed(deferredRefillRunnable, delay);
                return;
            }
            if (refillChainDepth(reason) > MAX_REFILL_CHAIN) {
                DiagnosticsLog.log("ENGINE", "window refill chain capped ("
                        + reason + ")");
                return;
            }
            if (player == null) return;
            MediaItem current = player.getCurrentMediaItem();
            if (current == null || current.mediaId == null) return;
            if (player.getPlaybackState() == Player.STATE_ENDED
                    || player.getPlaybackState() == Player.STATE_IDLE) return;
            if (sPendingAdvanceIndex >= 0) return;
            final String currentMediaId = current.mediaId;
            // Coalesce duplicate triggers (transition + queue sync
            // + web hints all fire within ms for the same current
            // item). Chain/deferred/repeat-mode refills are exempt:
            // they carry new information.
            long refillNow = System.currentTimeMillis();
            if (currentMediaId.equals(lastRefillMediaId)
                    && refillNow - lastRefillAtMs < REFILL_COALESCE_MS
                    && !reason.contains("+")
                    && !reason.startsWith("repeat mode")
                    // A queue sync can carry CHANGED neighbours
                    // (shuffle / queue edit) for the same current
                    // item — coalescing it away left the old
                    // neighbours in the window to auto-advance
                    // into. The already-correct check below makes
                    // an unchanged sync a cheap no-op anyway.
                    && !"queue sync".equals(reason)) {
                int coalesced = DiagnosticsLog.count("window-refill-coalesced");
                if (coalesced % 50 == 0) {
                    DiagnosticsLog.log("REFILL", "window refill coalesced "
                            + coalesced + " duplicate triggers this session");
                }
                return;
            }
            final JSONObject[] neighbours =
                    windowNeighbours(currentMediaId); // prev, next, next2
            if (neighbours == null) return;
            // Only a refill that actually reached the window work
            // starts the coalesce clock — an early return above
            // (queue not synced yet) must not swallow the sync's
            // own refill moments later.
            lastRefillMediaId = currentMediaId;
            lastRefillAtMs = refillNow;
            int windowRefills = DiagnosticsLog.count("window-refill");
            if (windowRefills % 25 == 0) {
                DiagnosticsLog.log("REFILL", "window refill #" + windowRefills
                        + " this session (last reason \"" + reason
                        + "\", coalesced " + DiagnosticsLog.countOf("window-refill-coalesced")
                        + ") — high counts = refill loop, check reasons");
            }
            // Already-correct window: every slot holds its intended
            // entry with a live format and nothing stale sits
            // outside — no trims, no resolves, no churn.
            {
                int c0 = player.getCurrentMediaItemIndex();
                int count0 = player.getMediaItemCount();
                if (c0 >= 0 && c0 <= 1 && count0 <= c0 + 3
                        && windowSlotMatches(c0 - 1, neighbours[0])
                        && windowSlotMatches(c0 + 1, neighbours[1])
                        && windowSlotMatches(c0 + 2, neighbours[2])) {
                    verifyQueueOwnerTimeline("refill already-correct");
                    return;
                }
            }
            // While the current song is still buffering, neighbour
            // EXTRACTION waits for READY (timer backstop); only
            // cache/download-hit neighbours fill immediately.
            boolean buffering =
                    player.getPlaybackState() == Player.STATE_BUFFERING;
            if (buffering && pendingRefillReason == null) {
                pendingRefillReason = reason;
                mainHandler.postDelayed(pendingRefillRunnable,
                        REFILL_DEFER_BACKSTOP_MS);
                DiagnosticsLog.log("ENGINE", "window refill deferred until READY ("
                        + reason + ") — current still buffering");
            }
            // Trim stale items outside the window (mirrors the
            // SET_PREV tail trim) so a leftover from an older queue
            // can never slide into a slot.
            int cur = player.getCurrentMediaItemIndex();
            if (cur > 1) player.removeMediaItems(0, cur - 1);
            cur = player.getCurrentMediaItemIndex();
            if (cur >= 0 && player.getMediaItemCount() > cur + 3) {
                player.removeMediaItems(cur + 3, player.getMediaItemCount());
            }
            // Audit (2026-12-16): a null neighbour (queue end/start
            // or an empty-videoId placeholder) used to leave the
            // STALE item from the previous queue in that slot —
            // natural end then auto-advanced into a removed song
            // instead of ENDED -> native queue advance (which skips
            // placeholders). Clear slots the queue says are empty.
            cur = player.getCurrentMediaItemIndex();
            if (neighbours[1] == null && cur >= 0
                    && player.getMediaItemCount() > cur + 1) {
                player.removeMediaItems(cur + 1, player.getMediaItemCount());
            } else if (neighbours[2] == null && cur >= 0
                    && player.getMediaItemCount() > cur + 2) {
                player.removeMediaItems(cur + 2, player.getMediaItemCount());
            }
            if (neighbours[0] == null && cur > 0) {
                player.removeMediaItems(0, cur);
            }
            String[] slots = {"prev", "next", "next2"};
            for (int i = 0; i < 3; i++) {
                if (neighbours[i] != null) {
                    refillWindowSlot(slots[i], neighbours[i], currentMediaId,
                            reason, buffering);
                }
            }
            verifyQueueOwnerTimeline("refill " + reason);
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "window refill failed (" + reason + "): " + t);
        }
    }

    /** [prev, next, next2] queue entries around the loaded item
     *  (repeat-all wraps), or null when the queue is not synced /
     *  the loaded item is not in it. Shared by the window refill
     *  and the fresh-link prefetch so both agree on the slots. */
    private JSONObject[] windowNeighbours(String currentMediaId) {
        JSONObject[] neighbours = new JSONObject[3];
        synchronized (sNativeQueueLock) {
            if (!sNativeQueueSynced || sNativeQueue.isEmpty()) return null;
            int idx = indexOfQueueEntryLocked(
                    videoIdOf(currentMediaId), instanceIdOf(currentMediaId));
            if (idx < 0) return null;
            int size = sNativeQueue.size();
            boolean wrap = sRepeatAll && size > 1;
            int prevIdx = idx - 1 >= 0 ? idx - 1 : (wrap ? size - 1 : -1);
            int nextIdx = idx + 1 < size ? idx + 1 : (wrap ? 0 : -1);
            int next2Idx = idx + 2 < size ? idx + 2
                    : (wrap && size > 2 ? (idx + 2) % size : -1);
            int[] idxs = {prevIdx, nextIdx, next2Idx};
            for (int i = 0; i < 3; i++) {
                if (idxs[i] < 0 || idxs[i] == idx) continue;
                JSONObject e = sNativeQueue.get(idxs[i]);
                if (e != null && !e.optString("videoId", "").isEmpty()) {
                    neighbours[i] = copyQueueEntry(e);
                }
            }
        }
        return neighbours;
    }

    // Stage 1 shadow invariant: last mismatch signature + time, so
    // a persistent drift logs once per 30s instead of every refill.
    // Lifecycle: ON when classifyTimeline reports MISMATCH; OFF
    // (cleared) on the next OK; PENDING neither sets nor clears it
    // (a neighbour extraction landing must not erase the proof
    // that drift existed, and OK is the only all-clear).
    private String lastOwnerMismatchKey = "";
    private long lastOwnerMismatchAtMs = 0;

    /** Stage 1: shadow-check the ExoPlayer window against the
     *  queue store. Diagnostics only — never mutates playback.
     *  Main thread only. Skips web-engine mode (web audio owns
     *  playback, native timeline is retained/paused), pending
     *  advances (current item is legitimately the pre-advance
     *  song), and a current item not in the queue yet (explicit
     *  play landed before its 150ms sync). */
    private void verifyQueueOwnerTimeline(String reason) {
        try {
            // Stage 2 timeline is the full queue, not the window;
            // the Stage 1 window invariant does not apply.
            if (isStage2Active()) return;
            if (sWebEngineActive || player == null) return;
            if (sPendingAdvanceIndex >= 0) return;
            MediaItem current = player.getCurrentMediaItem();
            if (current == null || current.mediaId == null
                    || current.mediaId.isEmpty()) return;
            List<String> queueMediaIds = new ArrayList<>();
            int queueIndex;
            boolean repeatAll;
            synchronized (sNativeQueueLock) {
                if (!sNativeQueueSynced || sNativeQueue.isEmpty()) return;
                queueIndex = indexOfQueueEntryLocked(
                        videoIdOf(current.mediaId),
                        instanceIdOf(current.mediaId));
                if (queueIndex < 0) return;
                for (JSONObject e : sNativeQueue) {
                    String vid = e == null ? "" : e.optString("videoId", "");
                    queueMediaIds.add(vid.isEmpty() ? ""
                            : queueEntryMediaId(e));
                }
                repeatAll = sRepeatAll;
            }
            List<String> expected = FluteQueueOwner.expectedWindow(
                    queueMediaIds, queueIndex, repeatAll);
            List<String> actual = new ArrayList<>();
            for (int i = 0; i < player.getMediaItemCount(); i++) {
                MediaItem item = player.getMediaItemAt(i);
                actual.add(item == null ? "" : item.mediaId);
            }
            int currentTimelineIndex = player.getCurrentMediaItemIndex();
            // Bare-videoId current item (bridge play, no instance):
            // same song as the queue entry, not drift.
            if (currentTimelineIndex >= 0
                    && currentTimelineIndex < actual.size()
                    && expected.get(1) != null
                    && videoIdOf(expected.get(1)).equals(
                            actual.get(currentTimelineIndex))) {
                actual.set(currentTimelineIndex, expected.get(1));
            }
            FluteQueueOwner.TimelineStatus status =
                    FluteQueueOwner.classifyTimeline(
                            expected, actual, currentTimelineIndex);
            if (status == FluteQueueOwner.TimelineStatus.OK) {
                lastOwnerMismatchKey = "";
                lastOwnerMismatchAtMs = 0;
                return;
            }
            if (status == FluteQueueOwner.TimelineStatus.PENDING) return;
            String key = expected + "|" + actual + "|" + currentTimelineIndex;
            long now = System.currentTimeMillis();
            if (key.equals(lastOwnerMismatchKey)
                    && now - lastOwnerMismatchAtMs < 30_000) return;
            lastOwnerMismatchKey = key;
            lastOwnerMismatchAtMs = now;
            int mismatches = DiagnosticsLog.count("queue-owner-mismatch");
            DiagnosticsLog.log("STATE", "queue-owner stage1 timeline MISMATCH #"
                    + mismatches + " (" + reason + ") expected=" + expected
                    + " actual=" + actual + " cur=" + currentTimelineIndex
                    + " queueIndex=" + queueIndex
                    + " nativeRev=" + sNativeQueueRevision
                    + " webRev=" + sQueueWebRevision);
        } catch (Throwable ignored) {
            // Shadow check must never break playback.
        }
    }


    // ---- Stage 2 full-queue timeline (separate checkpoint) ----
    // Dormant unless isStage2Active(): flag ON + player built with
    // the resolver factory. Every method here is a no-op / false
    // return otherwise, so Stage 1 window behaviour is untouched.

    /** One timeline MediaItem for a queue entry: resolver URI, no
     *  stream URL (resolved per open, never stale), mediaId keeps
     *  the Stage 1 videoId#instanceId identity, custom cache key
     *  stays the bare videoId so downloaded/streamed bytes are
     *  found exactly as today. Placeholders keep their slot. */
    private MediaItem stage2MediaItem(JSONObject entry, int queueIndex) {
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
        MediaItem.Builder item = new MediaItem.Builder()
                .setMediaId(FluteQueueTimeline.mediaId(
                        videoId, instanceId, queueIndex))
                .setUri(Uri.parse(FluteQueueTimeline.resolverUri(
                        videoId, instanceId)))
                .setMediaMetadata(meta.build());
        if (!videoId.isEmpty()) item.setCustomCacheKey(videoId);
        return item.build();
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
    private boolean applyStage2Timeline(String reason, int seekIndex,
                                        long seekPositionMs,
                                        boolean startPlaying) {
        if (!isStage2Active() || player == null || sWebEngineActive) {
            return false;
        }
        try {
            List<JSONObject> entries = new ArrayList<>();
            int pointer;
            synchronized (sNativeQueueLock) {
                if (!sNativeQueueSynced || sNativeQueue.isEmpty()) {
                    return false;
                }
                for (JSONObject e : sNativeQueue) {
                    entries.add(copyQueueEntry(e));
                }
                pointer = sNativeQueueIndex;
            }
            List<String> targetIds = new ArrayList<>();
            List<MediaItem> targetItems = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                JSONObject e = entries.get(i);
                targetIds.add(FluteQueueTimeline.mediaId(
                        e.optString("videoId", ""),
                        e.optString("instanceId", ""), i));
                targetItems.add(stage2MediaItem(e, i));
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
            switch (plan.action) {
                case NONE:
                    break;
                case APPEND:
                    player.addMediaItems(plan.fromIndex,
                            targetItems.subList(plan.fromIndex,
                                    targetItems.size()));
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
                    if (plan.currentTargetIndex + 1 < targetItems.size()) {
                        player.addMediaItems(cur + 1, targetItems.subList(
                                plan.currentTargetIndex + 1,
                                targetItems.size()));
                    }
                    cur = player.getCurrentMediaItemIndex();
                    if (cur > 0) player.removeMediaItems(0, cur);
                    if (plan.currentTargetIndex > 0) {
                        player.addMediaItems(0, targetItems.subList(
                                0, plan.currentTargetIndex));
                    }
                    break;
                }
                case REBUILD:
                default: {
                    boolean sameCurrent = current != null
                            && targetIds.get(targetPointer)
                                    .equals(current.mediaId);
                    player.setMediaItems(targetItems, targetPointer,
                            sameCurrent ? positionMs
                                    : Math.max(0, seekPositionMs));
                    player.prepare();
                    break;
                }
            }
            int nowIndex = player.getCurrentMediaItemIndex();
            boolean targetPlayable = FluteQueueTimeline
                    .isPlayableMediaId(targetIds.get(targetPointer));
            if (targetPlayable && nowIndex != targetPointer
                    && (seekIndex >= 0 || sPendingAdvanceIndex < 0)) {
                player.seekTo(targetPointer,
                        Math.max(0, seekPositionMs));
            } else if (seekIndex >= 0 && targetPlayable
                    && seekPositionMs > 0
                    && plan.action != FluteQueueTimeline.PlanAction.REBUILD) {
                player.seekTo(targetPointer, seekPositionMs);
            }
            if (startPlaying || (wasPlayWhenReady
                    && plan.action
                            == FluteQueueTimeline.PlanAction.REBUILD)) {
                player.play();
            }
            updateCustomLayout(startPlaying || wasPlayWhenReady);
            DiagnosticsLog.log("STATE", "queue-owner stage2 timeline ("
                    + reason + ") plan=" + plan
                    + " count=" + player.getMediaItemCount()
                    + " pointer=" + targetPointer
                    + " nativeRev=" + sNativeQueueRevision);
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "stage2 timeline failed ("
                    + reason + "): " + t);
            return false;
        }
    }

    /** Stage 2 advance: seek the full timeline to the target
     *  queue entry (resolver loads it just-in-time). Returns false
     *  when Stage 2 is inactive or the timeline cannot be made
     *  exact — caller falls back to the proven resolve path. */
    private boolean tryStage2SeekToQueueIndex(int targetIndex,
                                              int step,
                                              long startPositionMs) {
        if (!isStage2Active() || player == null) return false;
        try {
            final JSONObject entry;
            final int playableIndex;
            synchronized (sNativeQueueLock) {
                playableIndex = findPlayableIndexLocked(targetIndex, step);
                if (playableIndex < 0) return false;
                entry = copyQueueEntry(sNativeQueue.get(playableIndex));
            }
            if (!applyStage2Timeline("seek", playableIndex,
                    startPositionMs, true)) {
                return false;
            }
            // Explicit seek even when already on the target (repeat
            // wrap to the same entry / resume position).
            player.seekTo(playableIndex, Math.max(0, startPositionMs));
            player.play();
            clearPendingAdvance();
            clearOptimisticCard();
            clearWebEngineMode("stage2 timeline seek");
            sNativePlaying = true;
            synchronized (sNativeQueueLock) {
                sNativeQueueIndex = playableIndex;
                persistNativeQueueLocked(getApplicationContext());
            }
            sLastAdvanceIndex = playableIndex;
            sLastAdvanceVideoId = entry.optString("videoId", "");
            sLastAdvanceInstanceId = entry.optString("instanceId", "");
            sLastAdvanceAtMs = System.currentTimeMillis();
            sCurrentVideoId = entry.optString("videoId", "");
            persistPlaybackIntent(true, true, startPositionMs);
            updateCustomLayout(true);
            DiagnosticsLog.log("ENGINE", "stage2 timeline seek "
                    + (step > 0 ? "NEXT" : step < 0 ? "PREV" : "PLAY")
                    + " \"" + entry.optString("title", "")
                    + "\" index=" + playableIndex);
            notifyTrackChangedIfNoController(entry);
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "stage2 seek failed: " + t);
            return false;
        }
    }

    /** Synchronous resolve for the Stage 2 data-source resolver.
     *  Runs on the ExoPlayer loader thread (resolveDataSpec is
     *  allowed to block); the resolveQueueStream callback always
     *  lands on the main thread, so the latch cannot deadlock
     *  unless this is called FROM the main thread — guarded.
     *  One fresh retry mirrors onAdvanceResolved. */
    private NewPipeAudio.AudioResult resolveQueueStreamSync(
            String videoId) throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IOException(
                    "stage2 resolver called on main thread");
        }
        NewPipeAudio.AudioResult result = resolveQueueStreamOnce(
                videoId, false);
        if (result == null || result.url == null
                || result.url.isEmpty()) {
            result = resolveQueueStreamOnce(videoId, true);
        }
        if (result != null && result.url != null
                && !result.url.isEmpty()
                && NewPipeAudio.isFormatDeadForVideo(
                        videoId, result.formatClass)) {
            swapResultToLiveAlternate(videoId, result,
                    "stage2 resolver");
        }
        if (result == null || result.url == null
                || result.url.isEmpty()) {
            throw new IOException("stage2 resolve failed for "
                    + videoId + (result != null && result.error != null
                            ? ": " + result.error : ""));
        }
        return result;
    }

    private NewPipeAudio.AudioResult resolveQueueStreamOnce(
            String videoId, boolean forceFresh) throws IOException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<NewPipeAudio.AudioResult> ref =
                new AtomicReference<>();
        NewPipeAudio.AudioCallback cb = result -> {
            ref.set(result);
            latch.countDown();
        };
        if (forceFresh) {
            resolveQueueStream(videoId, true, true, false, cb);
        } else {
            resolveQueueStream(videoId, cb);
        }
        try {
            if (!latch.await(25, TimeUnit.SECONDS)) {
                throw new IOException(
                        "stage2 resolve timeout for " + videoId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(
                    "stage2 resolve interrupted for " + videoId);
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
     *  (the Stage 2 HTTP factory sets no factory UA, because
     *  DefaultHttpDataSource applies the factory UA AFTER the
     *  DataSpec headers and would override the per-track UA).
     *  Direct URLs pass through with the current UA header, so
     *  ACTION_PLAY items keep today's behaviour. Position /
     *  length / flags / customData are preserved via buildUpon;
     *  the cache key is pinned to the bare videoId. */
    private DataSpec resolveStage2DataSpec(DataSpec spec)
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
        NewPipeAudio.AudioResult result =
                resolveQueueStreamSync(videoId);
        String mediaId = instanceId.isEmpty()
                ? videoId : videoId + "#" + instanceId;
        putUa(mediaId, uaOf(result));
        noteWindowItemAgeProof(videoId, result.url);
        return spec.buildUpon()
                .setUri(Uri.parse(result.url))
                .setKey(videoId)
                .setHttpRequestHeaders(
                        headersWithUa(spec, uaOf(result)))
                .build();
    }

    // ---- Fresh-link prefetch (2026-12-18 evening) ----
    // ROOT CAUSE: a neighbour item inserted once was considered
    // correct forever (windowSlotMatches checks mediaId + dead
    // format only). StreamUrlCache TTL never applied to the URL
    // already sitting in the player, so during a long song the
    // next/prev link aged and 403'd on advance (Brothers of
    // Blood prev-seek -> 403 -> READY after 4620ms; As the World
    // Caves In opus 403 -> m4a ~10s).
    // FIX: while the current song is READY + playing, a 45s tick
    // checks next -> prev -> next2 (next first) and re-extracts
    // ONE stale slot per tick in the background, replacing only
    // that non-current slot. Stale = no cache entry, entry
    // expired/dead-format, opus older than 100s, m4a older than
    // 240s, or the slot URL no longer matches the cache URL.
    // Downloaded neighbours are exempt (bytes from disk). On
    // failure / dead-format result the OLD item stays exactly as
    // it was (slot never cleared) and the slot backs off 60s via
    // sWindowRefillFailedAt. No extraction while the current
    // song is BUFFERING; disarmed on ENDED/IDLE/onDestroy. First
    // check ~4s after READY / resume so a long pause's aged
    // neighbours refresh before the next tap, not 45s later.
    private static final long FRESH_LINK_TICK_MS = 45_000;
    private static final long FRESH_LINK_FIRST_CHECK_MS = 4_000;
    private static final Set<String> sFreshLinkInFlight =
            Collections.synchronizedSet(new HashSet<>());

    private final Runnable freshLinkRunnable = new Runnable() {
        @Override public void run() {
        try {
            if (sInstance != FlutePlaybackService.this || player == null) return;
            int state = player.getPlaybackState();
            if (state == Player.STATE_ENDED || state == Player.STATE_IDLE) {
                return; // disarmed; READY/resume re-arms
            }
            // Extraction only while READY — never competing with
            // the current load (BUFFERING). Paused READY counts
            // too (stale-slot fix 2026-12-20): neighbour links
            // age through a long pause, and gating on isPlaying
            // meant the first Next after resume seeked into the
            // aged slot before any tick could refresh it. One
            // stale slot per tick, same backoff, while paused.
            if (state == Player.STATE_READY) {
                refreshOneStaleNeighbour();
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("ENGINE", "fresh-link tick failed: " + t);
        } finally {
            // Keep the 45s cadence while a song is loaded (paused
            // ticks are a cheap no-op); ENDED/IDLE/onDestroy stop
            // it via the checks above / removeCallbacks.
            try {
                if (sInstance == FlutePlaybackService.this && player != null
                        && player.getPlaybackState() != Player.STATE_ENDED
                        && player.getPlaybackState() != Player.STATE_IDLE) {
                    mainHandler.postDelayed(this, FRESH_LINK_TICK_MS);
                }
            } catch (Throwable ignored) {
            }
        }
        }
    };

    /** (Re)arm the fresh-link tick: first check shortly after
     *  READY/resume, then every 45s. Safe to call repeatedly. */
    private void armFreshLinkRefresh() {
        try {
            mainHandler.removeCallbacks(freshLinkRunnable);
            mainHandler.postDelayed(freshLinkRunnable,
                    FRESH_LINK_FIRST_CHECK_MS);
        } catch (Throwable ignored) {
        }
    }

    private void disarmFreshLinkRefresh() {
        try {
            mainHandler.removeCallbacks(freshLinkRunnable);
        } catch (Throwable ignored) {
        }
    }

    private static String freshLinkSlotPlain(String slot) {
        if ("next".equals(slot)) return "next gaane";
        if ("prev".equals(slot)) return "pichhle gaane";
        return "next ke baad wale gaane";
    }

    /** One tick's work: find the highest-priority stale neighbour
     *  slot and refresh it. At most ONE extraction per tick, and
     *  none while a previous fresh-link extraction is in flight.
     *  Main thread only (handler + extraction callbacks are). */
    private void refreshOneStaleNeighbour() {
        if (!sFreshLinkInFlight.isEmpty()) return;
        if (sPendingAdvanceIndex >= 0) return; // advance owns the window
        MediaItem current = player.getCurrentMediaItem();
        if (current == null || current.mediaId == null) return;
        final String currentMediaId = current.mediaId;
        JSONObject[] neighbours = windowNeighbours(currentMediaId);
        if (neighbours == null) return;
        // Priority: next, prev, next2 (indices into neighbours[]).
        String[] slots = {"next", "prev", "next2"};
        int[] order = {1, 0, 2};
        int cur = player.getCurrentMediaItemIndex();
        if (cur < 0) return;
        long now = System.currentTimeMillis();
        for (int k = 0; k < 3; k++) {
            JSONObject entry = neighbours[order[k]];
            if (entry == null) continue;
            String slot = slots[k];
            int target = "prev".equals(slot) ? cur - 1
                    : "next".equals(slot) ? cur + 1 : cur + 2;
            // Slot must already hold exactly this neighbour — a
            // missing/wrong slot is the refill's job, not ours.
            if (target < 0 || target >= player.getMediaItemCount()) continue;
            MediaItem existing = player.getMediaItemAt(target);
            final String expectedId = queueEntryMediaId(entry);
            if (existing == null || !expectedId.equals(existing.mediaId)) {
                continue;
            }
            final String videoId = entry.optString("videoId", "");
            if (videoId.isEmpty()) continue;
            // Downloaded: bytes serve from disk by videoId key,
            // the stored URL's age cannot 403 it. Exempt.
            if (downloadedUrl(videoId) != null) continue;
            final String itemUrl = existing.localConfiguration != null
                    && existing.localConfiguration.uri != null
                    ? existing.localConfiguration.uri.toString() : "";
            // Local file item: never swapped for a stream link.
            if (itemUrl.startsWith("file:") || itemUrl.startsWith("content:")) {
                continue;
            }
            StreamUrlCache.Entry cached = StreamUrlCache.peek(videoId);
            // Global-only death condemns the cached link only once
            // aged past the stale threshold (Abyss 2026-12-18);
            // a fresh both-globally-dead link is usable and must
            // not re-extract every 45s tick.
            // Master batch 2026-12-18 lifecycle: per-video death
            // condemns the AGED link, not a fresh mint — the old
            // test made every 45s tick re-extract a neighbour
            // whose fresh link was already in the slot.
            boolean cacheUsable = cached != null
                    && !cached.isExpired(now)
                    && !(NewPipeAudio.isFormatDead(
                            videoId, cached.formatClass)
                            && cached.isStaleForPrefetch(now));
            // Compare Uri-normalised on both sides: the slot URL
            // round-tripped through Uri.parse, the cache URL did
            // not — a raw string compare could differ forever and
            // re-swap the same link every tick.
            boolean urlMatchesCache = cached != null
                    && Uri.parse(cached.url).toString().equals(itemUrl);
            boolean stale = !cacheUsable
                    || cached.isStaleForPrefetch(now)
                    || !urlMatchesCache;
            if (!stale) continue;
            // Shared 60s backoff with the window refill: a slot
            // that just failed (either path) is left alone.
            Long failedAt = sWindowRefillFailedAt.get(expectedId);
            if (failedAt != null && now - failedAt < WINDOW_REFILL_RETRY_MS) {
                continue;
            }
            // Cache already holds a FRESH link but the slot carries
            // a different (older) URL: swap from cache, no
            // extraction needed at all.
            if (cacheUsable && !cached.isStaleForPrefetch(now)
                    && !urlMatchesCache) {
                MediaItem item = toMediaItem(cached.url, entry, cached.userAgent);
                if (item == null) continue;
                player.replaceMediaItem(target, item);
                DiagnosticsLog.log("ENGINE", "fresh-link " + slot
                        + " swapped to cached fresh link for \""
                        + entry.optString("title", "") + "\" ("
                        + (cached.ageMs(now) / 1000) + "s old, "
                        + cached.formatClass + ")");
                DiagnosticsLog.log("PLAY", freshLinkSlotPlain(slot)
                        + " ka fresh link taiyaar: \""
                        + entry.optString("title", "") + "\"");
                return; // one slot per tick
            }
            if (!sFreshLinkInFlight.add(expectedId)) continue;
            final JSONObject entryCopy = entry;
            final String slotCopy = slot;
            DiagnosticsLog.log("ENGINE", "fresh-link " + slot
                    + " re-extracting stale link for \""
                    + entry.optString("title", "") + "\" ("
                    + (cached == null ? "no cache entry"
                            : (cached.ageMs(now) / 1000) + "s old, "
                                    + cached.formatClass) + ")");
            resolveQueueStreamFreshPrefetch(videoId, result -> {
                sFreshLinkInFlight.remove(expectedId);
                try {
                    String resultClass = result == null ? ""
                            : result.formatClass != null
                                    && !result.formatClass.isEmpty()
                                    ? result.formatClass
                                    : NewPipeAudio.formatClassOfUrl(
                                            result.url == null ? "" : result.url);
                    // Per-video death only (Abyss 2026-12-18): a
                    // fresh global-only-dead link replaces the aged
                    // slot link instead of backing off; a per-video-
                    // dead primary tries its same-extraction
                    // alternate before this counts as failed.
                    if (result != null && result.url != null
                            && !result.url.isEmpty()
                            && NewPipeAudio.isFormatDeadForVideo(
                                    videoId, resultClass)
                            && downloadedUrl(videoId) == null
                            && swapResultToLiveAlternate(videoId, result,
                                    "fresh-link " + slotCopy)) {
                        resultClass = result.formatClass;
                    }
                    boolean failed = result == null || result.url == null
                            || result.url.isEmpty()
                            || (!isFreshMint(result, videoId, resultClass)
                                    && NewPipeAudio.isFormatDeadForVideo(
                                            videoId, resultClass)
                                    && downloadedUrl(videoId) == null);
                    if (failed) {
                        // KEEP the old item exactly as it was —
                        // an aged link that might work beats an
                        // empty slot. Back off 60s, no storm.
                        if (sWindowRefillFailedAt.size() > 128) {
                            long failNow = System.currentTimeMillis();
                            sWindowRefillFailedAt.entrySet().removeIf(
                                    e -> failNow - e.getValue()
                                            >= WINDOW_REFILL_RETRY_MS);
                        }
                        sWindowRefillFailedAt.put(expectedId,
                                System.currentTimeMillis());
                        DiagnosticsLog.log("ENGINE", "fresh-link " + slotCopy
                                + " refresh failed for \""
                                + entryCopy.optString("title", "")
                                + "\" — old item kept, backoff 60s");
                        DiagnosticsLog.log("PLAY", freshLinkSlotPlain(slotCopy)
                                + " ka fresh link nahi mila, purana rakha: \""
                                + entryCopy.optString("title", "") + "\"");
                        return;
                    }
                    if (player == null) return;
                    int state = player.getPlaybackState();
                    if (state == Player.STATE_ENDED
                            || state == Player.STATE_IDLE) return;
                    MediaItem nowCurrent = player.getCurrentMediaItem();
                    if (nowCurrent == null
                            || !currentMediaId.equals(nowCurrent.mediaId)) {
                        return; // pointer moved — its window, its rules
                    }
                    int c = player.getCurrentMediaItemIndex();
                    int t = "prev".equals(slotCopy) ? c - 1
                            : "next".equals(slotCopy) ? c + 1 : c + 2;
                    if (t < 0 || t >= player.getMediaItemCount()
                            || t == c) return;
                    MediaItem slotNow = player.getMediaItemAt(t);
                    String slotUrlNow = slotNow != null
                            && slotNow.localConfiguration != null
                            && slotNow.localConfiguration.uri != null
                            ? slotNow.localConfiguration.uri.toString() : "";
                    // Replace only if the slot is unchanged since
                    // the tick (same entry, same old URL) — a
                    // refill/web hint that landed meanwhile wins.
                    if (slotNow == null
                            || !expectedId.equals(slotNow.mediaId)
                            || !itemUrl.equals(slotUrlNow)) return;
                    MediaItem item = toMediaItem(result.url, entryCopy, uaOf(result));
                    if (item == null) return;
                    player.replaceMediaItem(t, item);
                    sWindowRefillFailedAt.remove(expectedId);
                    DiagnosticsLog.log("ENGINE", "fresh-link " + slotCopy
                            + " replaced with fresh " + resultClass
                            + " link for \""
                            + entryCopy.optString("title", "") + "\"");
                    DiagnosticsLog.log("PLAY", freshLinkSlotPlain(slotCopy)
                            + " ka fresh link taiyaar: \""
                            + entryCopy.optString("title", "") + "\"");
                } catch (Throwable t) {
                    DiagnosticsLog.log("ENGINE",
                            "fresh-link " + slotCopy + " land failed: " + t);
                }
            });
            return; // one slot per tick
        }
    }

    /** Slot already holds exactly this neighbour (or correctly
     *  holds nothing) with a live, FRESH stream link. Age-blind
     *  matching was the Wanting You root cause: a 10-14 min old
     *  slot link counted as correct and was never refreshed. */
    private boolean windowSlotMatches(int index, JSONObject neighbour) {
        int count = player.getMediaItemCount();
        if (neighbour == null) return index < 0 || index >= count;
        if (index < 0 || index >= count) return false;
        MediaItem existing = player.getMediaItemAt(index);
        return existing != null
                && queueEntryMediaId(neighbour).equals(existing.mediaId)
                && !isDeadWindowItem(existing)
                && !isStaleWindowItem(existing, false);
    }

    private void refillWindowSlot(final String slot, final JSONObject entry,
                                  final String currentMediaId, final String reason,
                                  boolean cacheOnly) {
        final String expectedId = queueEntryMediaId(entry);
        final String videoId = entry.optString("videoId", "");
        // Already correct? (web hint landed first, or a prior refill)
        // A dead-format item in the slot is NOT correct — it gets
        // replaced below instead of seeked into later.
        int cur = player.getCurrentMediaItemIndex();
        int target = "prev".equals(slot) ? cur - 1
                : "next".equals(slot) ? cur + 1 : cur + 2;
        if (target >= 0 && target < player.getMediaItemCount()) {
            MediaItem existing = player.getMediaItemAt(target);
            if (existing != null && expectedId.equals(existing.mediaId)
                    && !isDeadWindowItem(existing)
                    && !isStaleWindowItem(existing, false)) return;
            if (existing != null && expectedId.equals(existing.mediaId)
                    && isStaleWindowItem(existing, false)) {
                DiagnosticsLog.log("ENGINE", "window refill " + slot
                        + " slot link stale for \""
                        + entry.optString("title", "") + "\" (age="
                        + windowItemAgeSec(existing)
                        + "s) — re-extracting");
            }
        }
        // Current still buffering: only neighbours that resolve
        // with no extraction (download / FRESH stream-URL cache
        // hit) fill now; a stale cache hit would need the
        // refresh extraction, so it waits for the deferred
        // refill at READY like any other extraction slot.
        if (cacheOnly && downloadedUrl(videoId) == null) {
            StreamUrlCache.Entry cacheHit = StreamUrlCache.get(videoId);
            if (cacheHit == null || cacheHit.isStaleForPrefetch(
                    System.currentTimeMillis())) {
                return;
            }
        }
        Long failedAt = sWindowRefillFailedAt.get(expectedId);
        if (failedAt != null
                && System.currentTimeMillis() - failedAt < WINDOW_REFILL_RETRY_MS) return;
        // Dead item sitting in the slot: purge its cache entry so
        // the resolve below is a fresh extraction of the alternate
        // format, never a re-serve of the dead URL.
        if (target >= 0 && target < player.getMediaItemCount()) {
            MediaItem existingDead = player.getMediaItemAt(target);
            if (existingDead != null && expectedId.equals(existingDead.mediaId)
                    && isDeadWindowItem(existingDead)) {
                StreamUrlCache.invalidate(videoId);
            }
        }
        String flightKey = slot + "|" + currentMediaId + "|" + expectedId;
        if (!sWindowRefillInFlight.add(flightKey)) return;
        resolveQueueStreamBg(videoId, result -> {
            sWindowRefillInFlight.remove(flightKey);
            try {
                if (result == null || result.url == null || result.url.isEmpty()) {
                    long failNow = System.currentTimeMillis();
                    if (sWindowRefillFailedAt.size() > 128) {
                        // Never let failure bookkeeping grow for the
                        // whole session: drop expired entries.
                        sWindowRefillFailedAt.entrySet().removeIf(
                                e -> failNow - e.getValue() >= WINDOW_REFILL_RETRY_MS);
                    }
                    sWindowRefillFailedAt.put(expectedId, failNow);
                    DiagnosticsLog.log("ENGINE", "window refill " + slot
                            + " resolve failed for \"" + entry.optString("title", "")
                            + "\" (" + reason + ")");
                    // Audit: a failed refill left the previous
                    // queue's item in this slot, so natural end
                    // auto-advanced into the wrong song. If the
                    // slot does not already hold the intended
                    // entry, clear it — ENDED/native advance is
                    // the correct fallback, not a stale song.
                    if (player != null) {
                        MediaItem nowCur = player.getCurrentMediaItem();
                        if (nowCur != null
                                && currentMediaId.equals(nowCur.mediaId)) {
                            int c = player.getCurrentMediaItemIndex();
                            int t = "prev".equals(slot) ? c - 1
                                    : "next".equals(slot) ? c + 1 : c + 2;
                            if (t >= 0 && t < player.getMediaItemCount()) {
                                MediaItem existing = player.getMediaItemAt(t);
                                if (existing == null
                                        || !expectedId.equals(existing.mediaId)) {
                                    if ("prev".equals(slot)) {
                                        player.removeMediaItems(t, t + 1);
                                    } else {
                                        player.removeMediaItems(
                                                t, player.getMediaItemCount());
                                    }
                                }
                            }
                        }
                    }
                    return;
                }
                // Fix 3+4 ROOT LOOP: extraction "succeeded" with a
                // dead-format URL (both formats dead / only dead
                // class offered). Inserting it made the slot never
                // match (isDeadWindowItem), so the chain refill
                // re-resolved it every 1-2s forever and headphone
                // Next could never window-seek. Treat as a failed
                // neighbour: purge cache, clear the dead slot,
                // back off 60s, NO chain. Downloaded items exempt
                // (bytes from disk, format cannot 2004 them).
                // Abyss Watchers 2026-12-18: only PER-VIDEO death
                // backs off now. Global-only death (other songs'
                // 403s) with a URL minted by this extraction is
                // pre-buffered — cache put + age-aware
                // isDeadWindowItem keep the slot matching, so no
                // loop returns. A per-video-dead primary first
                // tries the same extraction's alternate.
                String resultClass = result.formatClass != null
                        && !result.formatClass.isEmpty() ? result.formatClass
                        : NewPipeAudio.formatClassOfUrl(result.url);
                if (NewPipeAudio.isFormatDeadForVideo(videoId, resultClass)
                        && downloadedUrl(videoId) == null
                        && swapResultToLiveAlternate(videoId, result,
                                "window refill " + slot)) {
                    resultClass = result.formatClass;
                }
                // Stale-flag fix 22:02: a FRESH extraction mint
                // pre-buffers even when its format is dead-marked
                // (background both-dead now mints fresh m4a);
                // backing off left count=1 and every Next paid
                // full load. Only an aged/cache result backs off.
                if (!isFreshMint(result, videoId, resultClass)
                        && NewPipeAudio.isFormatDeadForVideo(videoId, resultClass)
                        && downloadedUrl(videoId) == null) {
                    StreamUrlCache.invalidate(videoId);
                    sWindowRefillFailedAt.put(expectedId,
                            System.currentTimeMillis());
                    DiagnosticsLog.log("ENGINE", "window refill " + slot
                            + " dead-format " + resultClass + " for \""
                            + entry.optString("title", "")
                            + "\" — backed off, no chain (" + reason + ")");
                    if (player != null) {
                        MediaItem nowCur2 = player.getCurrentMediaItem();
                        if (nowCur2 != null
                                && currentMediaId.equals(nowCur2.mediaId)) {
                            int c2 = player.getCurrentMediaItemIndex();
                            int t2 = "prev".equals(slot) ? c2 - 1
                                    : "next".equals(slot) ? c2 + 1 : c2 + 2;
                            if (t2 >= 0 && t2 < player.getMediaItemCount()) {
                                MediaItem ex2 = player.getMediaItemAt(t2);
                                if (ex2 != null && isDeadWindowItem(ex2)) {
                                    if ("prev".equals(slot)) {
                                        player.removeMediaItems(t2, t2 + 1);
                                    } else {
                                        player.removeMediaItems(
                                                t2, player.getMediaItemCount());
                                    }
                                }
                            }
                        }
                    }
                    return;
                }
                if (player == null) return;
                MediaItem nowCurrent = player.getCurrentMediaItem();
                if (nowCurrent == null || !currentMediaId.equals(nowCurrent.mediaId)) {
                    return; // pointer moved while resolving — its refill owns the window
                }
                // Aged-fallback land (refresh extraction failed,
                // aged cached link served): the slot stays stale,
                // so without a backoff the chain refill would
                // re-extract in a loop. Back off 60s; if the slot
                // already holds this entry keep the old item
                // untouched, else still land the aged link (it
                // beats an empty slot at natural end, and the
                // seek age gate re-extracts on a manual tap).
                boolean agedResult = result.mintedAtMs > 0
                        && System.currentTimeMillis() - result.mintedAtMs
                                > staleThresholdMs(resultClass)
                        && downloadedUrl(videoId) == null;
                if (agedResult) {
                    sWindowRefillFailedAt.put(expectedId,
                            System.currentTimeMillis());
                    int ca = player.getCurrentMediaItemIndex();
                    int ta = "prev".equals(slot) ? ca - 1
                            : "next".equals(slot) ? ca + 1 : ca + 2;
                    if (ta >= 0 && ta < player.getMediaItemCount()) {
                        MediaItem exa = player.getMediaItemAt(ta);
                        if (exa != null
                                && expectedId.equals(exa.mediaId)) {
                            DiagnosticsLog.log("ENGINE", "window refill " + slot
                                    + " refresh failed for \""
                                    + entry.optString("title", "")
                                    + "\" — aged slot kept, backoff 60s");
                            return;
                        }
                    }
                } else {
                    // Fresh land clears any earlier backoff so the
                    // next stale cycle refreshes immediately.
                    sWindowRefillFailedAt.remove(expectedId);
                }
                MediaItem item = toMediaItem(result.url, entry, uaOf(result));
                if (item == null) return;
                int c = player.getCurrentMediaItemIndex();
                if (c < 0) return;
                int t = "prev".equals(slot) ? c - 1
                        : "next".equals(slot) ? c + 1 : c + 2;
                if ("prev".equals(slot) && t < 0) {
                    player.addMediaItem(0, item);
                } else if (t >= 0 && t < player.getMediaItemCount()) {
                    MediaItem existing = player.getMediaItemAt(t);
                    if (existing != null && expectedId.equals(existing.mediaId)
                            && !isDeadWindowItem(existing)
                            && !isStaleWindowItem(existing, false)) return;
                    player.replaceMediaItem(t, item);
                } else if (t == player.getMediaItemCount()) {
                    player.addMediaItem(item);
                } else {
                    // next2 before next landed — the chain call
                    // below re-runs once next is in.
                    return;
                }
                DiagnosticsLog.log("ENGINE", "window refill " + slot + " \""
                        + entry.optString("title", "") + "\" current="
                        + player.getCurrentMediaItemIndex() + " count="
                        + player.getMediaItemCount() + " (" + reason + ")");
                // Chain: filling next may unblock next2 (capped).
                if (refillChainDepth(reason) < MAX_REFILL_CHAIN) {
                    refillWindowFromQueue(reason + "+chain");
                }
            } catch (Throwable t) {
                DiagnosticsLog.log("ENGINE", "window refill " + slot + " failed: " + t);
            }
        });
    }

    /** v1.8.14: tell the web the native pointer moved — but ONLY when
     *  the MediaController is disconnected. When it is connected its
     *  onMediaMetadataChanged already reports the move, and firing
     *  here too would double-deliver TrackChanged (and double-count
     *  the play for the web's auto-cache counter). Same guard as the
     *  transition backstop in playbackStateListener. */
    private void notifyTrackChangedIfNoController(JSONObject entry) {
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
                    + vid + "'" + (inst.isEmpty() ? "" : ", '" + inst + "'") + ")");
        } catch (Throwable ignored) {
        }
    }

    /**
     * v1.8.2: GAPLESS manual Next. If the requested videoId is already
     * the queued next item, seek to it — ExoPlayer has it pre-buffered,
     * so the transition is seamless with no stop/re-prepare. Returns
     * false when it is not queued (the web then falls back to the
     * normal resolve-and-play path). MUST be called on the main thread:
     * ExoPlayerImpl verifies the application thread in (nearly) every
     * public method (1.4.1 ExoPlayerImpl.java — verifyApplicationThread
     * at the head of replaceMediaItems / removeMediaItems / seekToNext
     * etc.), so the bridge posts here via runOnUiThread and gets the
     * answer through __fluteNativeAdvanceResult. APIs used (Player.java,
     * media3-common 1.4.1): hasNextMediaItem() :2752,
     * getCurrentMediaItemIndex() :2978, getMediaItemCount() :3041,
     * getMediaItemAt(int) :3049, seekToNextMediaItem() :2780.
     */
    public static boolean advanceToNextIfQueued(String videoId) {
        try {
            FlutePlaybackService s = sInstance;
            if (s == null || s.player == null) return false;
            if (videoId == null || videoId.isEmpty()) return false;
            if (!s.player.hasNextMediaItem()) {
                // v1.9.12: a miss used to be silent — the web logged
                // "not queued" with no way to tell an empty slot from
                // a wrong one. Log the actual slot contents so the
                // next diagnosis is instant.
                DiagnosticsLog.log("ENGINE", "advance NEXT miss: no next item (count="
                        + s.player.getMediaItemCount() + ", current="
                        + s.player.getCurrentMediaItemIndex() + ")");
                return false;
            }
            int current = s.player.getCurrentMediaItemIndex();
            int nextIndex = current + 1;
            if (nextIndex < 0 || nextIndex >= s.player.getMediaItemCount()) return false;
            MediaItem next = s.player.getMediaItemAt(nextIndex);
            if (next == null || !videoId.equals(videoIdOf(next.mediaId))) {
                DiagnosticsLog.log("ENGINE", "advance NEXT miss: expected " + videoId
                        + " but slot holds " + (next == null ? "(null)" : next.mediaId));
                return false;
            }
            if (!s.isStage2Active() && s.isDeadWindowItem(next)) {
                // Dead-format URL in the slot: miss on purpose so
                // the queue advance resolves a fresh alternate
                // instead of seeking into a 2004.
                DiagnosticsLog.log("ENGINE", "advance NEXT miss: slot item format dead for "
                        + videoId + " — resolving fresh alternate");
                return false;
            }
            if (!s.isStage2Active() && s.isStaleWindowItem(next, true)) {
                // Aged prefetched link: miss so the caller
                // re-extracts fresh instead of seeking into a 403.
                DiagnosticsLog.log("ENGINE", "advance NEXT miss: slot link stale for "
                        + videoId + " (age=" + s.windowItemAgeSec(next)
                        + "s) — resolving fresh");
                return false;
            }
            // An explicit window seek wins over any native
            // advance / radio refill still resolving — otherwise
            // its callback lands afterwards and reloads/skips.
            s.cancelPendingLoad("window advance next");
            s.clearWebEngineMode("native window advance next");
            sNativePlaying = true;
            s.player.seekToNextMediaItem();
            s.player.play();
            s.updateCustomLayout(true);
            return true;
        } catch (Throwable ignored) {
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
                    out.put("queueOwnerStage", s.isStage2Active()
                        ? FluteQueueTimeline.STAGE : FluteQueueOwner.STAGE);
                    out.put("queueStage2Enabled", sQueueOwnerStage2);
                    out.put("queueStage2Active", s.isStage2Active());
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
                out.put("queueOwnerStage", s != null && s.isStage2Active()
                        ? FluteQueueTimeline.STAGE : FluteQueueOwner.STAGE);
                    out.put("queueStage2Enabled", sQueueOwnerStage2);
                    out.put("queueStage2Active", s != null && s.isStage2Active());
                out.put("queueWebRevision", sQueueWebRevision);
                out.put("supersededAtMs", sExplicitPlaySupersededAtMs);
                out.put("supersededReason", sExplicitPlaySupersededReason);
                return out;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * v1.8.5: INSTANT manual Prev — mirror of advanceToNextIfQueued.
     * If the requested videoId is already the queued PREVIOUS item
     * (the [prev, current, next] window), seek to it — ExoPlayer has
     * it pre-buffered, so the transition is seamless with no
     * stop/re-prepare and no NewPipe extraction. Returns false when
     * it is not queued (the web then falls back to the normal
     * resolve-and-play path). MUST be called on the main thread, same
     * as advanceToNextIfQueued. APIs verified against the real
     * media3-common 1.4.1 sources jar (Player.java):
     * hasPreviousMediaItem() :2663, getCurrentMediaItemIndex() :2978,
     * getMediaItemCount() :3041, getMediaItemAt(int) :3049,
     * seekToPreviousMediaItem() :2691.
     */
    public static boolean advanceToPreviousIfQueued(String videoId) {
        try {
            FlutePlaybackService s = sInstance;
            if (s == null || s.player == null) return false;
            if (videoId == null || videoId.isEmpty()) return false;
            if (!s.player.hasPreviousMediaItem()) {
                // v1.9.12: same miss diagnostics as Next (see above).
                DiagnosticsLog.log("ENGINE", "advance PREV miss: no previous item (count="
                        + s.player.getMediaItemCount() + ", current="
                        + s.player.getCurrentMediaItemIndex() + ")");
                return false;
            }
            int current = s.player.getCurrentMediaItemIndex();
            int prevIndex = current - 1;
            if (prevIndex < 0 || prevIndex >= s.player.getMediaItemCount()) return false;
            MediaItem prev = s.player.getMediaItemAt(prevIndex);
            if (prev == null || !videoId.equals(videoIdOf(prev.mediaId))) {
                DiagnosticsLog.log("ENGINE", "advance PREV miss: expected " + videoId
                        + " but slot holds " + (prev == null ? "(null)" : prev.mediaId));
                return false;
            }
            if (!s.isStage2Active() && s.isDeadWindowItem(prev)) {
                // Seek-back into a dead-format item was the 20:28
                // Company loop. Miss -> queue advance resolves a
                // fresh alternate format instead.
                DiagnosticsLog.log("ENGINE", "advance PREV miss: slot item format dead for "
                        + videoId + " — resolving fresh alternate");
                return false;
            }
            if (!s.isStage2Active() && s.isStaleWindowItem(prev, true)) {
                DiagnosticsLog.log("ENGINE", "advance PREV miss: slot link stale for "
                        + videoId + " (age=" + s.windowItemAgeSec(prev)
                        + "s) — resolving fresh");
                return false;
            }
            s.cancelPendingLoad("window advance prev");
            s.clearWebEngineMode("native window advance prev");
            sNativePlaying = true;
            s.player.seekToPreviousMediaItem();
            s.player.play();
            s.updateCustomLayout(true);
            return true;
        } catch (Throwable ignored) {
            return false;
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
                // ENDED / IDLE / nothing loaded first: playWhenReady
                // stays TRUE at ENDED and after an error, so the
                // pause-intent check below would misread the tap
                // (the card shows Play) as a pause. The toggle
                // owns restart/reload/retry-pause for these states.
                int pbState = player.getPlaybackState();
                if (pbState == Player.STATE_ENDED
                        || pbState == Player.STATE_IDLE
                        || player.getCurrentMediaItem() == null) {
                    onNotificationToggle();
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
                // playWhenReady, not isPlaying: a headset pause
                // while BUFFERING (isPlaying false) or while a
                // native advance is still extracting must still
                // cancel the pending load, or its callback calls
                // play() and overrides the pause.
                if (player.getPlayWhenReady()
                        || sPendingAdvanceIndex >= 0) {
                    // O4: manual advance paused the old audio, so
                    // playWhenReady is false while a resolve is
                    // pending — a headphone tap then meant "pause
                    // the incoming song", not resume the old one
                    // under the new title.
                    cancelPendingLoad("session pause/stop");
                    try { player.pause(); } catch (Throwable ignored) {}
                }
                return SessionResult.RESULT_SUCCESS;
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
                            DiagnosticsLog.log("NOTIF", "session next — end of native queue, doing nothing");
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
                // v1.8.33 Repeat 2: single Prev restarts, double
                // Prev goes back (overrides the 3s rule, web parity).
                if (sRepeatTwo) {
                    if (repeat2DoubleTap(false)) repeat2AdvancePrev("session prev");
                    else restartCurrentForRepeat("session prev");
                    return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
                }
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
            return sWebEngineActive
                    ? Player.STATE_READY : super.getPlaybackState();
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
            if (sWebEngineActive) {
                if (!sWebEnginePlaying) routeWebTransport("toggle");
                return;
            }
            super.play();
        }

        @Override
        public void pause() {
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
     *  changes its own set (window refill/empty) — otherwise the
     *  session would push the raw set to controllers and the system
     *  lockscreen would disable Next again mid-song. */
    private final Player.Listener layoutListener = new Player.Listener() {
        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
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
            if (isPlaying) armFreshLinkRefresh();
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
                mainHandler.removeCallbacks(positionHeartbeatRunnable);
                if (isPlaying) {
                    mainHandler.postDelayed(positionHeartbeatRunnable, 15000);
                } else {
                    // Paused (incl. sleep timer): Media3 demotes
                    // the service on this update — hold foreground.
                    schedulePausedForegroundHold(false);
                }
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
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
                schedulePausedForegroundHold(false);
                disarmStallWatchdog(false);
            } else {
                armStallWatchdog();
            }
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
     * >=250ms between 5s checks, 20s of ZERO progress per stage:
     *   stage 1: seek-kick to the current position (restarts the
     *     loader on the same URL; no format is marked dead for
     *     what may be a plain network stall);
     *   stage 2/3: the existing 2004 path (alternate format /
     *     fresh extraction, its own MAX_ERROR_RETRIES budget);
     *   stage 4: handleTerminalError (web YT fallback, or native
     *     skip when no activity — same bounded path as errors).
     * Stage is monotonic per mediaId and resets only on READY or
     * a different item, so it cannot loop. Downloaded/local items
     * get the kick only (never replaced by a stream re-extract);
     * a pending user advance owns the next song, so stages >=2
     * stand down for it. */
    private static final long STALL_CHECK_MS = 5_000;
    private static final long STALL_NO_PROGRESS_MS = 20_000;
    private String stallMediaId = "";
    private int stallStage = 0;
    private long stallLastProgressAtMs = 0;
    private long stallLastBufferedMs = -1;
    private long stallLastPositionMs = -1;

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
                    if (buffered >= stallLastBufferedMs + 250
                            || position >= stallLastPositionMs + 250) {
                        stallLastProgressAtMs = now;
                    }
                    stallLastBufferedMs = buffered;
                    stallLastPositionMs = position;
                }
                if (now - stallLastProgressAtMs < STALL_NO_PROGRESS_MS) {
                    mainHandler.postDelayed(this, STALL_CHECK_MS);
                    return;
                }
                stallStage++;
                stallLastProgressAtMs = now;
                String vid = videoIdOf(mediaId);
                if (stallStage == 1) {
                    long pos = Math.max(0, player.getCurrentPosition());
                    DiagnosticsLog.log("RECONNECT", "stall watchdog: BUFFERING "
                            + (STALL_NO_PROGRESS_MS / 1000) + "s no progress for \""
                            + vid + "\" — seek-kick at " + pos + "ms");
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
                    // it gets kicked again after another 20s of
                    // zero progress instead of once ever.
                    if (local) stallStage = 0;
                    else stallStage--;
                    mainHandler.postDelayed(this, STALL_CHECK_MS);
                    return;
                }
                if (stallStage <= 3 && handleStreamError2004(item)) {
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
            }
            stallLastProgressAtMs = System.currentTimeMillis();
            stallLastBufferedMs = player.getBufferedPosition();
            stallLastPositionMs = player.getCurrentPosition();
            mainHandler.removeCallbacks(stallWatchdogRunnable);
            mainHandler.postDelayed(stallWatchdogRunnable, STALL_CHECK_MS);
        } catch (Throwable ignored) {
        }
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
                }
                @Override public void onLost(Network network) {
                    lastNetworkDesc = "no network";
                    DiagnosticsLog.log("NETWORK", "LOST — no default network (change #"
                            + DiagnosticsLog.count("network-change")
                            + ") — stream will stall/reconnect");
                }
                @Override public void onCapabilitiesChanged(
                        Network network, NetworkCapabilities caps) {
                    String desc = describeNetwork(caps);
                    if (desc.equals(lastNetworkDesc)) return;
                    DiagnosticsLog.log("NETWORK", lastNetworkDesc + " -> " + desc
                            + " (change #" + DiagnosticsLog.count("network-change") + ")");
                    lastNetworkDesc = desc;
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
            if (sWebEngineActive) {
                // Paused native/placeholder events must not
                // auto-advance, refill or demote the web card.
                schedulePausedForegroundHold(false);
                return;
            }
            if (state == Player.STATE_ENDED || state == Player.STATE_IDLE) {
                disarmStallWatchdog(false);
                disarmFreshLinkRefresh();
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
                armStallWatchdog();
            } else if (state == Player.STATE_READY) {
                disarmStallWatchdog(true);
                // Paused load landed (restart restore): replace any
                // resurrection placeholder with the exact card and
                // hold foreground. Playing loads are Media3's.
                if (player != null && !player.getPlayWhenReady()) {
                    schedulePausedForegroundHold(true);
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
                        NewPipeAudio.markStreamSucceeded(
                                videoIdOf(readyNow.mediaId),
                                NewPipeAudio.formatClassOfUrl(readyUrl));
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
                sLastEndedMediaId = "";
                sTerminalErrorSkips = 0;
                // Deferred neighbour refill: current load is done,
                // extraction no longer competes with it.
                if (pendingRefillReason != null) {
                    mainHandler.removeCallbacks(pendingRefillRunnable);
                    String reason = pendingRefillReason;
                    pendingRefillReason = null;
                    refillWindowFromQueue(reason + "+ready");
                }
                // Fresh-link prefetch: first neighbour check ~4s
                // after READY (refill lands first), then 45s ticks
                // while playing. Catches links aged during a long
                // buffering stall / previous song.
                armFreshLinkRefresh();
                // Stage 1 shadow invariant at the moment the song
                // actually sounds (diagnostics only).
                verifyQueueOwnerTimeline("ready");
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
            // The item now current dictates the request UA (see
            // sUserAgentByMediaId); unknown items use the default
            // their NewPipe/download URL was fetched with.
            if (mediaItem != null && mediaItem.mediaId != null
                    && !mediaItem.mediaId.isEmpty()) {
                String itemUa = sUserAgentByMediaId.get(mediaItem.mediaId);
                currentUserAgent = itemUa != null && !itemUa.isEmpty()
                        ? itemUa : DEFAULT_UA;
            }
            // Audit fix (item 6): background window auto-advance
            // (AUTO) / gapless seek (SEEK) moved the player but
            // never the native queue pointer — with the WebView
            // frozen, notification Next then computed from the
            // finished track and replayed/skipped. Align the
            // pointer with the entry now playing. Exact
            // instanceId match first (stacked copies); with no
            // instanceId, only the expected next playable entry
            // (or the repeat-all wrap entry) may claim the
            // pointer, never a bare first-videoId match.
            if ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                    || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
                    && mediaItem != null && mediaItem.mediaId != null) {
                String vid = videoIdOf(mediaItem.mediaId);
                String inst = instanceIdOf(mediaItem.mediaId);
                synchronized (sNativeQueueLock) {
                    int match = -1;
                    if (!inst.isEmpty()) {
                        for (int i = 0; i < sNativeQueue.size(); i++) {
                            JSONObject e = sNativeQueue.get(i);
                            if (e != null && vid.equals(e.optString("videoId", ""))
                                    && inst.equals(e.optString("instanceId", ""))) {
                                match = i;
                                break;
                            }
                        }
                    } else if (!vid.isEmpty()) {
                        int next = findPlayableIndexLocked(sNativeQueueIndex + 1, +1);
                        if (next >= 0 && vid.equals(
                                sNativeQueue.get(next).optString("videoId", ""))) {
                            match = next;
                        } else if (sRepeatAll) {
                            int wrap = findPlayableIndexLocked(0, +1);
                            if (wrap >= 0 && vid.equals(
                                    sNativeQueue.get(wrap).optString("videoId", ""))) {
                                match = wrap;
                            }
                        }
                        int prev = reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                                ? findPlayableIndexLocked(sNativeQueueIndex - 1, -1) : -1;
                        if (match < 0 && prev >= 0 && vid.equals(
                                sNativeQueue.get(prev).optString("videoId", ""))) {
                            match = prev;
                        }
                    }
                    if (match >= 0 && match != sNativeQueueIndex) {
                        sNativeQueueIndex = match;
                        persistNativeQueueLocked(getApplicationContext());
                        DiagnosticsLog.log("STATE", "native pointer aligned to index "
                                + match + " on " + reasonName + " transition");
                    }
                }
            }
            // Window refill (2026-12-16): a gapless AUTO/SEEK move
            // consumed the next slot; with the WebView frozen no
            // SET_NEXT2 ever refills it and the window shrinks to
            // count=1 within two songs. Rebuild from the queue
            // (pointer already aligned above).
            if ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                    || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
                    && mediaItem != null) {
                refillWindowFromQueue("transition " + reasonName);
            }
            // v1.9.47: heart follows the CURRENT song even with the
            // WebView dead (notification Next / auto-advance).
            {
                boolean heartBefore = isNotificationHeartRed();
                sCurrentVideoId = mediaItem != null ? videoIdOf(mediaItem.mediaId) : "";
                if (isNotificationHeartRed() != heartBefore) {
                    refreshHeartNotifications(getApplicationContext());
                }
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
                        a.callJs("window.__fluteNativeTrackChanged && window.__fluteNativeTrackChanged('"
                                + vid + "'" + (inst.isEmpty() ? "" : ", '" + inst + "'") + ")");
                    } else {
                        DiagnosticsLog.log("STATE", "native transition backstop skipped — no activity");
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    };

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
                    player.play();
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
    private boolean tryNativeRadioRefill() {
        if (sWebEngineActive) return false;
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
                + ": fetching RDAMVM for \"" + seedVideoId + "\" (seed refill #"
                + seedRefills + ")"
                + (seedRefills >= 3 ? " — LOOP? same seed refilled " + seedRefills + "x" : ""));
        try {
        sRadioClient.getRadio(seedVideoId, result -> {
            try {
                if (gen != sNativeAdvanceGen.get()) {
                    DiagnosticsLog.log("ENGINE", "stale radio batch discarded for \"" + seedVideoId + "\" (generation moved)");
                    return;
                }
                if (result == null || result.tracks == null || result.tracks.isEmpty()) {
                    DiagnosticsLog.log("STATE", "native radio refill: empty/failed for \"" + seedVideoId + "\""
                            + (result != null && result.error != null && !result.error.isEmpty() ? " (" + result.error + ")" : "")
                            + " — " + (sRepeatAll ? "wrapping (repeat-all)" : "stopping"));
                    if (sRepeatAll) wrapRepeatAll();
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
                    for (InnerTubeClient.Track t : result.tracks) {
                        if (t == null || t.videoId == null || t.videoId.isEmpty()) continue;
                        if (queued.contains(t.videoId)) continue;
                        JSONObject e = new JSONObject();
                        e.put("videoId", t.videoId);
                        e.put("instanceId", UUID.randomUUID().toString());
                        e.put("title", t.title != null ? t.title : "");
                        e.put("artist", t.artist != null ? t.artist : "");
                        e.put("artworkUrl", t.thumbnail != null ? t.thumbnail : "");
                        e.put("durationMs", t.durationSec > 0 ? t.durationSec * 1000 : 0);
                        sNativeQueue.add(e);
                        queued.add(t.videoId);
                        out[1]++;
                    }
                    if (out[1] == 0) {
                        DiagnosticsLog.log("STATE", "native radio refill: batch all duplicates for \"" + seedVideoId + "\" — "
                                + (sRepeatAll ? "wrapping (repeat-all)" : "stopping"));
                        if (sRepeatAll) wrapRepeatAll();
                        return;
                    }
                    persistNativeQueueLocked(getApplicationContext());
                }
                DiagnosticsLog.log("REFILL", "native radio refill appended " + out[1]
                        + " tracks, playing index " + out[0]
                        + " (session radio refills " + DiagnosticsLog.countOf("native-radio-refill") + ")");
                playQueueEntryAt(out[0], +1);
            } catch (Throwable t) {
                DiagnosticsLog.log("ENGINE", "native radio refill failed: " + t);
            } finally {
                if (seedVideoId.equals(sRadioRefillSeed)
                        && sRadioRefillAtMs == refillNowMs
                        && sRadioRefillGen == gen) {
                    sRadioRefillSeed = "";
                    sRadioRefillAtMs = 0;
                    sRadioRefillGen = -1;
                }
            }
        });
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


    /** v1.8.33 Repeat 2 double-tap gate: true on the second tap
     *  within 800ms (and resets, so a third tap is a fresh single
     *  restart on the new song — web parity). */
    private boolean repeat2DoubleTap(boolean next) {
        long now = System.currentTimeMillis();
        long last = next ? sLastRepeat2NextAtMs : sLastRepeat2PrevAtMs;
        if (now - last > REPEAT2_DOUBLE_MS) {
            if (next) sLastRepeat2NextAtMs = now; else sLastRepeat2PrevAtMs = now;
            return false;
        }
        if (next) sLastRepeat2NextAtMs = 0; else sLastRepeat2PrevAtMs = 0;
        return true;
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

    /** v1.8.33 Repeat 2 double Next: advance to the next playable
     *  entry (it then repeats — player stays REPEAT_MODE_ONE). At
     *  the queue end the web's double Next runs the similar-songs
     *  refill, so native does the same; if no refill can start,
     *  restart current rather than stopping dead. The advance
     *  fires TrackChanged, which syncs the web pointer — the web
     *  double-tap handler is not involved, so no double-advance. */
    private void repeat2AdvanceNext(String surface) {
        int target;
        synchronized (sNativeQueueLock) {
            target = findPlayableIndexLocked(sNativeQueueIndex + 1, +1);
        }
        if (target >= 0) {
            DiagnosticsLog.log("NOTIF", surface + " — repeat-2 double Next, advancing to index " + target);
            advanceToQueueIndex(target, +1);
            return;
        }
        DiagnosticsLog.log("NOTIF", surface + " — repeat-2 double Next at queue end, radio refill");
        if (tryNativeRadioRefill()) return;
        restartCurrentForRepeat(surface);
    }

    /** v1.8.33 Repeat 2 double Prev: previous playable entry (it
     *  then repeats). At the queue start the web restarts current
     *  (goBack seekToStart) — same here, no wrap (wrap is
     *  repeat-all only). */
    private void repeat2AdvancePrev(String surface) {
        int target;
        synchronized (sNativeQueueLock) {
            target = findPlayableIndexLocked(sNativeQueueIndex - 1, -1);
        }
        if (target >= 0) {
            DiagnosticsLog.log("NOTIF", surface + " — repeat-2 double Prev, going back to index " + target);
            advanceToQueueIndex(target, -1);
            return;
        }
        restartCurrentForRepeat(surface);
    }

    private void onNotificationToggle() {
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
                        cancelPendingLoad("notification toggle pause");
                        player.pause();
                    } else {
                        player.play();
                    }
                    return;
                }
                // Nothing loaded / errored player: play() alone
                // does nothing — reload the queue pointer entry
                // (fresh resolve, same as ACTION_RESUME).
                int idx;
                synchronized (sNativeQueueLock) { idx = sNativeQueueIndex; }
                DiagnosticsLog.log("STATE", "toggle play with nothing playable loaded — loading queue index " + idx);
                playQueueEntryAt(idx, +1);
            } else if (player.getPlayWhenReady()) {
                // playWhenReady, not isPlaying: while BUFFERING
                // isPlaying is false, so the old toggle called
                // play() (a no-op) and a buffering song could not
                // be paused from the notification at all.
                // Item 9: pausing cancels a pending advance load.
                cancelPendingLoad("notification toggle pause");
                player.pause();
            } else player.play();
        } catch (Throwable ignored) {
        }
    }

    private void onNotificationNext() {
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
                DiagnosticsLog.log("NOTIF", "notification next — end of native queue, doing nothing");
            }
            return;
        }
        DiagnosticsLog.log("NOTIF", "notification next — advancing to index " + target);
        advanceToQueueIndex(target, +1);
    }

    private void onNotificationPrev() {
        // v1.8.14: NATIVE QUEUE OWNERSHIP — same as onNotificationNext:
        // no forwardToWeb anywhere in this path. The 3s restart rule
        // is unchanged (position > 3000ms -> seekTo(0)); otherwise the
        // previous entry in the authoritative native queue plays. At
        // the start of the queue — or with no queue at all — the tap
        // does nothing. The old forwardToWeb("prev-back") is gone by
        // design: on 1.8.13 EVERY previous-song tap went to the WebView
        // and died there when it was frozen.
        // v1.8.33 Repeat 2 overrides the 3s rule (web parity):
        // single Prev restarts, double Prev goes back.
        if (sRepeatTwo) {
            if (repeat2DoubleTap(false)) repeat2AdvancePrev("notification prev");
            else restartCurrentForRepeat("notification prev");
            return;
        }
        try {
            if (player != null && player.getCurrentPosition() > 3000) {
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
        // Stage 2 capture: resolver factory only when the flag
        // was ON at build time. Toggling later under this player
        // is pending-rebuild (setQueueOwnerStage2), never a
        // half-applied timeline this factory cannot resolve.
        sStage2PlayerBuilt = isQueueOwnerStage2(this);
        final boolean stage2Built = sStage2PlayerBuilt;
        androidx.media3.datasource.DataSource.Factory httpFactory =
                () -> {
                    DefaultHttpDataSource.Factory factory =
                            new DefaultHttpDataSource.Factory()
                                    .setAllowCrossProtocolRedirects(true);
                    // Stage 2: NO factory UA — the resolver stamps
                    // the per-track fetch UA into DataSpec headers,
                    // and DefaultHttpDataSource would otherwise
                    // override it with the factory UA after the
                    // headers (verified in Media3 source).
                    if (!stage2Built) {
                        factory.setUserAgent(currentUserAgent);
                    }
                    return factory.createDataSource();
                };
        DataSource.Factory upstreamFactory = httpFactory;
        if (stage2Built) {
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
                            return resolveStage2DataSpec(spec);
                        }
                    });
            DiagnosticsLog.log("STATE", "queue-owner stage2 player"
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
                // pass: 15000 >= 1000, 15000 >= 2000, 180000 >=
                // 15000): maxBuffer 180s fetches the whole current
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
                .setLoadControl(new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(15_000, 180_000, 500, 1_000)
                        .setBackBuffer(30_000, true)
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
        // Stage 2: effective mode (repeat-all = REPEAT_MODE_ALL on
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
    private boolean handleStreamError2004(MediaItem failedItem) {
        String tombstoneVid = "";
        try {
            if (player == null || failedItem == null
                    || failedItem.mediaId == null) return false;
            final String vid = videoIdOf(failedItem.mediaId);
            if (vid.isEmpty()) return false;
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
            String failedClass = NewPipeAudio.formatClassOfUrl(failedUrl);
            if (failedClass.isEmpty()) {
                // Audit 2026-12-19: trust the cache peek ONLY when
                // it is the failed URL itself. A newer neighbour
                // re-resolve may have replaced the entry with the
                // other format — marking/purging that class on a
                // guess punished a format that never failed.
                StreamUrlCache.Entry cached = StreamUrlCache.peek(vid);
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
            String marked = NewPipeAudio.markStreamFailed(vid, failedClass, true);
            // For the plain [PLAY] READY line's reason.
            if (sRecent403AtMs.size() > 128) {
                long pruneNow = System.currentTimeMillis();
                sRecent403AtMs.entrySet().removeIf(
                        e -> pruneNow - e.getValue() >= RECENT_403_WINDOW_MS);
            }
            sRecent403AtMs.put(vid, System.currentTimeMillis());
            StreamUrlCache.invalidate(vid);
            int purgedCache = explicitClass
                    ? StreamUrlCache.invalidateFormat(marked) : 0;
            // Same-video window items purge either way; the
            // by-format purge needs the explicit class too.
            int purgedWindow = purgeDeadWindowItems(vid,
                    explicitClass ? marked : "");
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
            NewPipeAudio.AudioResult alt = downloadedUrl(vid) == null
                    ? NewPipeAudio.takeFreshAlternate(vid, marked) : null;
            if (alt != null) {
                MediaItem current = player.getCurrentMediaItem();
                if (current != null && failedMediaId.equals(current.mediaId)) {
                    schedulePausedForegroundHold(true);
                    // alt.mintedAtMs = first extraction's mint:
                    // an alternate swapped in minutes later is
                    // that old, not fresh (audit 2026-12-19).
                    StreamUrlCache.putResult(vid, alt);
                    NewPipeAudio.noteChosenFormat(vid, alt.formatClass);
                    currentUserAgent = uaOf(alt);
                    putUa(failedMediaId, uaOf(alt));
                    noteWindowItemAgeProof(vid, alt.url);
                    MediaItem replacement = new MediaItem.Builder()
                            .setMediaId(current.mediaId)
                            .setUri(Uri.parse(alt.url))
                            .setCustomCacheKey(vid)
                            .setMediaMetadata(current.mediaMetadata)
                            .build();
                    int index = player.getCurrentMediaItemIndex();
                    player.replaceMediaItem(index, replacement);
                    player.seekTo(index, resumePosMs);
                    player.prepare();
                    if (player.getPlayWhenReady()) player.play();
                    DiagnosticsLog.log("RECONNECT", "2004 instant alternate for \""
                            + vid + "\": " + marked + " -> " + alt.formatClass
                            + " itag=" + alt.itag
                            + " (stashed from first extraction, no re-extract)"
                            + " pos=" + resumePosMs + "ms");
                    refillWindowFromQueue("2004+retry");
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
            NewPipeAudio.extractAudio(vid, result -> {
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
                                || NewPipeAudio.isFormatDeadForVideo(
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
                            && NewPipeAudio.isFormatDead(vid,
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
                    StreamUrlCache.putResult(vid, result);
                    // The retry URL carries its own fetch UA
                    // (InnerTube fast path or NewPipe default),
                    // whatever UA the failed item was fetched with.
                    currentUserAgent = uaOf(result);
                    putUa(failedMediaId, uaOf(result));
                    noteWindowItemAgeProof(vid, result.url);
                    MediaItem replacement = new MediaItem.Builder()
                            .setMediaId(current.mediaId)
                            .setUri(Uri.parse(result.url))
                            .setCustomCacheKey(vid)
                            .setMediaMetadata(current.mediaMetadata)
                            .build();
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
                    player.replaceMediaItem(index, replacement);
                    player.seekTo(index, landingPosMs);
                    player.prepare();
                    // Play only if the user still wants playback:
                    // a pause tapped during the retry extraction
                    // (toggle now flips playWhenReady correctly)
                    // must not be overridden by the retry landing;
                    // conversely a play tapped during it is honoured
                    // even if the song was paused when it errored.
                    if (player.getPlayWhenReady()) player.play();
                    DiagnosticsLog.log("RECONNECT", "2004 retry playing \""
                            + vid + "\" as " + result.formatClass
                            + " itag=" + result.itag + " at index=" + index
                            + " pos=" + landingPosMs + "ms");
                    // Neighbours purged above rebuild after READY
                    // (refill defers itself while buffering).
                    refillWindowFromQueue("2004+retry"); // "+" exempts it from refill coalescing
                } catch (Throwable t) {
                    DiagnosticsLog.log("ERROR", "2004 in-place retry failed: " + t);
                    tombstoneErrorIncident(vid);
                    disarmStallWatchdog(false);
                    handleTerminalError(
                            "ExoPlayer: in-place retry failed (code 2004) yt-fallback");
                }
            }, true);
    }

    /** Remove non-current window items that must never be seeked
     *  into again: same videoId as the failure, or carrying the
     *  format that just died globally. The queue itself is
     *  untouched — Prev/Next resolve from it fresh, and the
     *  deferred refill rebuilds the slots. Returns the count. */
    private int purgeDeadWindowItems(String failedVideoId, String deadClass) {
        int removed = 0;
        try {
            if (player == null) return 0;
            // Backwards so indices stay valid; current index is
            // re-read each step because removing prev shifts it.
            for (int i = player.getMediaItemCount() - 1; i >= 0; i--) {
                if (i == player.getCurrentMediaItemIndex()) continue;
                MediaItem item = player.getMediaItemAt(i);
                if (item == null || item.mediaId == null) continue;
                String url = item.localConfiguration != null
                        && item.localConfiguration.uri != null
                        ? item.localConfiguration.uri.toString() : "";
                boolean sameVideo = failedVideoId.equals(videoIdOf(item.mediaId));
                boolean deadFormat = !deadClass.isEmpty()
                        && deadClass.equals(NewPipeAudio.formatClassOfUrl(url));
                if (sameVideo || deadFormat) {
                    player.removeMediaItem(i);
                    removed++;
                }
            }
        } catch (Throwable t) {
            DiagnosticsLog.log("ERROR", "window purge failed: " + t);
        }
        return removed;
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
        if (MainActivity.getCurrent() != null) {
            sendNativeErrorToWeb(detail);
            return;
        }
        try {
            if (player == null || !player.getPlayWhenReady()) {
                DiagnosticsLog.log("ERROR", "terminal error, no web + paused — staying: " + detail);
                return;
            }
            if (sTerminalErrorSkips >= MAX_TERMINAL_ERROR_SKIPS) {
                DiagnosticsLog.log("ERROR", "terminal error, no web — skip cap "
                        + MAX_TERMINAL_ERROR_SKIPS + " reached, stopping: " + detail);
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
                DiagnosticsLog.log("ERROR", "terminal error, no web — skipping to index "
                        + target + " (" + sTerminalErrorSkips + "/"
                        + MAX_TERMINAL_ERROR_SKIPS + "): " + detail);
                playQueueEntryAt(target, +1);
            } else if (tryNativeRadioRefill()) {
                DiagnosticsLog.log("ERROR", "terminal error, no web — radio refill: " + detail);
            } else if (sRepeatAll && wrapRepeatAll()) {
                DiagnosticsLog.log("ERROR", "terminal error, no web — repeat-all wrap: " + detail);
            } else {
                DiagnosticsLog.log("ERROR", "terminal error, no web — end of queue, stopping: " + detail);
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
            String errFormat = NewPipeAudio.formatClassOfUrl(errUrl);
            if (errFormat.isEmpty()) {
                StreamUrlCache.Entry cachedErr =
                        StreamUrlCache.peek(videoIdOf(errVid));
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
            // 2004: native in-place alternate-format retry first
            // (see handleStreamError2004). The web is only told
            // when the budget is exhausted / retry impossible —
            // then its plain-error path falls to YT immediately.
            // (Old APKs' web retry-fresh prefix is no longer sent;
            // the current web handles the plain error as YT
            // fallback, which is exactly the exhausted case.)
            if (error.errorCode == 2004 && player != null
                    && handleStreamError2004(player.getCurrentMediaItem())) {
                return;
            }
            // Both formats dead / budget exhausted: tell the web
            // explicitly so it escalates straight to YT iframe
            // instead of spending its own native-reconnect budget
            // re-trying formats native already proved dead.
            if (error.errorCode == 2004) {
                handleTerminalError("ExoPlayer: " + msg
                        + " (code 2004) yt-fallback");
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

    public static void startSetNext(Context ctx, String url, String title, String artist,
                                    String artworkUrl, String videoId) {
        startSetNext(ctx, url, title, artist, artworkUrl, videoId, null);
    }

    public static void startSetNext(Context ctx, String url, String title, String artist,
                                    String artworkUrl, String videoId, String userAgent) {
        startSetNext(ctx, url, title, artist, artworkUrl, videoId, userAgent, null);
    }

    /** v1.8.13: instanceId threads the web queue entry's id through
     *  so toMediaItem can stamp it on the MediaItem (videoId#id). */
    public static void startSetNext(Context ctx, String url, String title, String artist,
                                    String artworkUrl, String videoId, String userAgent, String instanceId) {
        if (!sNativePlaying) return; // native never started: nothing to queue
        Intent i = new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_SET_NEXT);
        putTrack(i, url, title, artist, artworkUrl, videoId);
        if (userAgent != null && !userAgent.isEmpty()) i.putExtra(EXTRA_USER_AGENT, userAgent);
        if (instanceId != null && !instanceId.isEmpty()) i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        safeStartService(ctx, i);
    }

    /** v1.8.5: mirror of startSetNext for the previous track — the
     *  [prev, current, next] window that makes Prev instant. */
    public static void startSetPrev(Context ctx, String url, String title, String artist,
                                    String artworkUrl, String videoId) {
        startSetPrev(ctx, url, title, artist, artworkUrl, videoId, null);
    }

    public static void startSetPrev(Context ctx, String url, String title, String artist,
                                    String artworkUrl, String videoId, String userAgent) {
        startSetPrev(ctx, url, title, artist, artworkUrl, videoId, userAgent, null);
    }

    /** v1.8.13: instanceId — see startSetNext. */
    public static void startSetPrev(Context ctx, String url, String title, String artist,
                                    String artworkUrl, String videoId, String userAgent, String instanceId) {
        if (!sNativePlaying) return; // native never started: nothing to queue
        Intent i = new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_SET_PREV);
        putTrack(i, url, title, artist, artworkUrl, videoId);
        if (userAgent != null && !userAgent.isEmpty()) i.putExtra(EXTRA_USER_AGENT, userAgent);
        if (instanceId != null && !instanceId.isEmpty()) i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        safeStartService(ctx, i);
    }

    /** v1.8.7: mirror of startSetNext for the second-next track —
     *  the [prev, current, next, next2] window. */
    public static void startSetNext2(Context ctx, String url, String title, String artist,
                                     String artworkUrl, String videoId) {
        startSetNext2(ctx, url, title, artist, artworkUrl, videoId, null);
    }

    public static void startSetNext2(Context ctx, String url, String title, String artist,
                                     String artworkUrl, String videoId, String userAgent) {
        startSetNext2(ctx, url, title, artist, artworkUrl, videoId, userAgent, null);
    }

    /** v1.8.13: instanceId — see startSetNext. */
    public static void startSetNext2(Context ctx, String url, String title, String artist,
                                     String artworkUrl, String videoId, String userAgent, String instanceId) {
        if (!sNativePlaying) return; // native never started: nothing to queue
        Intent i = new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_SET_NEXT2);
        putTrack(i, url, title, artist, artworkUrl, videoId);
        if (userAgent != null && !userAgent.isEmpty()) i.putExtra(EXTRA_USER_AGENT, userAgent);
        if (instanceId != null && !instanceId.isEmpty()) i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        safeStartService(ctx, i);
    }

    /** v1.8.5: drop the queued next item (the track there was removed
     *  or reordered away on the web side). Same guard as the set
     *  calls — never start the service just to clear a slot. */
    public static void startClearNext(Context ctx) {
        if (!sNativePlaying) return;
        Intent i = new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_SET_NEXT);
        i.putExtra(EXTRA_CLEAR_SLOT, true);
        safeStartService(ctx, i);
    }

    /** v1.8.5: drop the queued previous item. */
    public static void startClearPrev(Context ctx) {
        if (!sNativePlaying) return;
        Intent i = new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_SET_PREV);
        i.putExtra(EXTRA_CLEAR_SLOT, true);
        safeStartService(ctx, i);
    }

    /** v1.8.7: drop the queued second-next item. */
    public static void startClearNext2(Context ctx) {
        if (!sNativePlaying) return;
        Intent i = new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_SET_NEXT2);
        i.putExtra(EXTRA_CLEAR_SLOT, true);
        safeStartService(ctx, i);
    }

    public static void startPause(Context ctx) {
        // Item 9: a pending advance must be cancellable even if
        // sNativePlaying already dropped (service-restart advance).
        if (!sNativePlaying && sPendingAdvanceIndex < 0) return;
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
        if (!sNativePlaying && sPendingAdvanceIndex < 0) return; // never started: do not start it just to stop it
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

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        registerNetworkDiagnostics();
        // v1.8.14: restore the persisted native queue (+ repeat mode)
        // BEFORE buildPlayer, so the restored repeat mode is applied
        // when the player is built. Nothing auto-plays here — the web
        // adopts the restored queue from getCurrentStateJson on resume.
        restoreNativeQueue();
        restoreHeartedIds();
        // Parallel Play persisted copy, before buildPlayer decides
        // whether the player handles audio focus.
        isParallelPlay(this);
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
            setMediaNotificationProvider(new FluteNotificationProvider(this));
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
    }

    /** v1.8.15 (BUG 1): the actions this service handles itself in
     *  onStartCommand. Everything else — Media3 notification taps
     *  (CUSTOM_NOTIFICATION_ACTION), media-button events, and any
     *  future library intent — must reach the base class, whose
     *  onStartCommand is @CallSuper and routes them to the session. */
    private static boolean isFluteAction(String action) {
        return ACTION_PLAY.equals(action)
                || ACTION_SET_NEXT.equals(action)
                || ACTION_SET_PREV.equals(action)
                || ACTION_SET_NEXT2.equals(action)
                || ACTION_PAUSE.equals(action)
                || ACTION_RESUME.equals(action)
                || ACTION_SEEK.equals(action)
                || ACTION_STOP.equals(action)
                || ACTION_HARD_STOP.equals(action)
                || ACTION_WEB_ENGINE_START.equals(action)
                || ACTION_WEB_ENGINE_STATE.equals(action)
                || ACTION_WEB_ENGINE_STOP.equals(action);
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
                    || ACTION_WEB_ENGINE_STOP.equals(intent.getAction()))) {
            switch (intent.getAction()) {
                case ACTION_PLAY: {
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
                        synchronized (sNativeQueueLock) {
                            int match = indexOfQueueEntryLocked(
                                    videoIdOf(item.mediaId), instanceIdOf(item.mediaId));
                            if (match >= 0) {
                                sNativeQueueIndex = match;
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
                            refillWindowFromQueue("ACTION_PLAY dedupe");
                            break;
                        }
                        player.setMediaItems(Collections.singletonList(item),
                                /* resetPosition= */ true);
                        player.prepare();
                        player.play();
                        DiagnosticsLog.log("ENGINE", "ExoPlayer PLAY \"" + intent.getStringExtra(EXTRA_TITLE) + "\"");
                        // Window refill (2026-12-16): ACTION_PLAY
                        // loads a singleton; after a sleep-timer
                        // stop / boot resume nobody re-sent the
                        // neighbours, so the window stayed count=1
                        // and Next fell back to the web. Rebuild
                        // from the synced queue around this item.
                        refillWindowFromQueue("ACTION_PLAY");
                    } else {
                        // Empty URL: nothing will promote us.
                        meetForegroundDeadlineOnFailure();
                    }
                    break;
                }
                case ACTION_SET_NEXT: {
                    // Stage 2: neighbour hints are no-ops — the
                    // timeline already holds the full queue and
                    // the resolver loads just-in-time. A hint must
                    // never trim/replace timeline items.
                    if (isStage2Active()) {
                        DiagnosticsLog.log("ENGINE", "ACTION_SET_NEXT ignored"
                                + " — stage2 full-queue timeline");
                        break;
                    }
                    // v1.8.2: GAPLESS FIX — the old code always wrote
                    // index 1 ("keep at most current + next"). After an
                    // auto-advance the playlist is [old, current] with
                    // the CURRENT item at index 1, so replaceMediaItem(1)
                    // replaced the item currently playing: ExoPlayer
                    // 1.4.1 replaceMediaItems() computes
                    // positionDiscontinuity from the periodUid
                    // (ExoPlayerImpl.java ~line 775), so playback jumped
                    // to the new item mid-song — the "next song cut"
                    // the user feels at every change. Now: trim played
                    // items behind the current index first (removing
                    // non-current periods keeps the periodUid, so no
                    // discontinuity — removeMediaItems, same file),
                    // then write at current+1.
                    // v1.8.5: WINDOW — keep ONE item behind the current
                    // index (the previous track), so the playlist is
                    // [prev, current, next] and Prev is a pre-buffered
                    // seek. The old trim removed everything before
                    // current, which is exactly why the previous song
                    // was never queued and Prev had to re-extract.
                    if (intent.getBooleanExtra(EXTRA_CLEAR_SLOT, false)) {
                        try {
                            int current = player.getCurrentMediaItemIndex();
                            if (current >= 0 && current + 1 < player.getMediaItemCount()) {
                                // Drop the whole tail, not just one item:
                                // a stale next-next would otherwise slide
                                // into the next slot after the remove.
                                player.removeMediaItems(current + 1, player.getMediaItemCount());
                                DiagnosticsLog.log("ENGINE", "SET_NEXT cleared tail after current=" + current);
                            }
                        } catch (Throwable t) {
                            DiagnosticsLog.log("ENGINE", "SET_NEXT clear failed: " + t);
                        }
                        break;
                    }
                    // U5: capture slot UA before toMediaItem
                    // overwrites it; dedupe-skip keeps the old
                    // item, so its UA must be restored.
                    final String prevSlotUa = sUserAgentByMediaId.get(
                            expectedMediaId(intent));
                    MediaItem item = toMediaItem(intent);
                    if (rejectDeadHintItem(item, "NEXT")) {
                        int cDead = player.getCurrentMediaItemIndex();
                        if (cDead >= 0 && cDead + 1 < player.getMediaItemCount()) {
                            player.removeMediaItems(cDead + 1, player.getMediaItemCount());
                        }
                        refillWindowFromQueue("dead-hint+refill");
                        break;
                    }
                    if (item != null && player.getMediaItemCount() > 0) {
                        try {
                            int current = player.getCurrentMediaItemIndex();
                            if (current < 0) current = 0;
                            if (current > 1) player.removeMediaItems(0, current - 1);
                            // v1.8.3: RACE HARDENING — re-read the current
                            // index AFTER the trim. A transition landing
                            // between the first read and the replace (e.g.
                            // the current track ending while this intent
                            // was queued) would otherwise retarget the
                            // playing item with a hard-coded index 1. The
                            // replace target is always current+1, never a
                            // fixed index.
                            int afterTrim = player.getCurrentMediaItemIndex();
                            if (afterTrim < 0) afterTrim = 0;
                            int target = afterTrim + 1;
                            if (target < player.getMediaItemCount()) {
                                // v1.8.5: skip when the slot already holds
                                // this track — a repeat call must not
                                // re-extract or touch a buffered item.
                                // v1.8.13: dedup by INSTANCE (the full
                                // mediaId, videoId#instanceId), not the
                                // bare videoId — the same song stacked
                                // twice is two different entries, and
                                // the slot must be rewritten when the
                                // pointer moves from copy 1 to copy 2.
                                MediaItem existing = player.getMediaItemAt(target);
                                if (existing != null && intent.getStringExtra(EXTRA_VIDEO_ID) != null
                                        && expectedMediaId(intent).equals(existing.mediaId)
                                        && !isDeadWindowItem(existing)
                                        && !isStaleWindowItem(existing, false)) {
                                    restoreUa(expectedMediaId(intent), prevSlotUa);
                                    DiagnosticsLog.log("ENGINE", "SET_NEXT skipped — \"" + intent.getStringExtra(EXTRA_TITLE) + "\" already queued");
                                    break;
                                }
                                player.replaceMediaItem(target, item);
                            } else {
                                player.addMediaItem(item);
                            }
                            DiagnosticsLog.log("ENGINE", "SET_NEXT \"" + intent.getStringExtra(EXTRA_TITLE) + "\" current=" + afterTrim + " count=" + player.getMediaItemCount() + " target=" + target);
                        } catch (Throwable t) {
                            DiagnosticsLog.log("ENGINE", "SET_NEXT failed: " + t);
                        }
                    } else {
                        DiagnosticsLog.log("ENGINE", "SET_NEXT skipped — " + (item == null ? "no item" : "empty playlist"));
                    }
                    break;
                }
                case ACTION_SET_NEXT2: {
                    // Stage 2: neighbour hints are no-ops — the
                    // timeline already holds the full queue and
                    // the resolver loads just-in-time. A hint must
                    // never trim/replace timeline items.
                    if (isStage2Active()) {
                        DiagnosticsLog.log("ENGINE", "ACTION_SET_NEXT2 ignored"
                                + " — stage2 full-queue timeline");
                        break;
                    }
                    // v1.8.7: the second-next slot — [prev, current,
                    // next, next2]. Same rules as SET_NEXT: trim
                    // behind to one prev item, re-read the index
                    // after the trim, write at current+2, skip when
                    // the slot already holds it. The addMediaItem
                    // path only runs when target == count (the slot
                    // does not exist yet); when target > count the
                    // next slot is not filled yet (intents are
                    // delivered in order, so SET_NEXT normally lands
                    // first — but never write a next2 into the next
                    // slot by mistake), so skip and wait for the
                    // next sync instead of misplacing the item.
                    if (intent.getBooleanExtra(EXTRA_CLEAR_SLOT, false)) {
                        try {
                            int current = player.getCurrentMediaItemIndex();
                            if (current >= 0 && current + 2 < player.getMediaItemCount()) {
                                player.removeMediaItems(current + 2, player.getMediaItemCount());
                                DiagnosticsLog.log("ENGINE", "SET_NEXT2 cleared tail after current=" + current);
                            }
                        } catch (Throwable t) {
                            DiagnosticsLog.log("ENGINE", "SET_NEXT2 clear failed: " + t);
                        }
                        break;
                    }
                    // U5: capture slot UA before toMediaItem
                    // overwrites it; dedupe-skip keeps the old
                    // item, so its UA must be restored.
                    final String prevSlotUa = sUserAgentByMediaId.get(
                            expectedMediaId(intent));
                    MediaItem item = toMediaItem(intent);
                    if (rejectDeadHintItem(item, "NEXT2")) {
                        int cDead = player.getCurrentMediaItemIndex();
                        if (cDead >= 0 && cDead + 2 < player.getMediaItemCount()) {
                            player.removeMediaItems(cDead + 2, player.getMediaItemCount());
                        }
                        refillWindowFromQueue("dead-hint+refill");
                        break;
                    }
                    if (item != null && player.getMediaItemCount() > 0) {
                        try {
                            int current = player.getCurrentMediaItemIndex();
                            if (current < 0) current = 0;
                            if (current > 1) player.removeMediaItems(0, current - 1);
                            int afterTrim = player.getCurrentMediaItemIndex();
                            if (afterTrim < 0) afterTrim = 0;
                            int target = afterTrim + 2;
                            if (target < player.getMediaItemCount()) {
                                MediaItem existing = player.getMediaItemAt(target);
                                if (existing != null && intent.getStringExtra(EXTRA_VIDEO_ID) != null
                                        && expectedMediaId(intent).equals(existing.mediaId)
                                        && !isDeadWindowItem(existing)
                                        && !isStaleWindowItem(existing, false)) {
                                    restoreUa(expectedMediaId(intent), prevSlotUa);
                                    DiagnosticsLog.log("ENGINE", "SET_NEXT2 skipped — \"" + intent.getStringExtra(EXTRA_TITLE) + "\" already queued");
                                    break;
                                }
                                player.replaceMediaItem(target, item);
                            } else if (target == player.getMediaItemCount()) {
                                player.addMediaItem(item);
                            } else {
                                DiagnosticsLog.log("ENGINE", "SET_NEXT2 skipped — next slot not filled yet (target=" + target + " count=" + player.getMediaItemCount() + ")");
                                break;
                            }
                            DiagnosticsLog.log("ENGINE", "SET_NEXT2 \"" + intent.getStringExtra(EXTRA_TITLE) + "\" current=" + afterTrim + " count=" + player.getMediaItemCount() + " target=" + target);
                        } catch (Throwable t) {
                            DiagnosticsLog.log("ENGINE", "SET_NEXT2 failed: " + t);
                        }
                    } else {
                        DiagnosticsLog.log("ENGINE", "SET_NEXT2 skipped — " + (item == null ? "no item" : "empty playlist"));
                    }
                    break;
                }
                case ACTION_SET_PREV: {
                    // Stage 2: neighbour hints are no-ops — the
                    // timeline already holds the full queue and
                    // the resolver loads just-in-time. A hint must
                    // never trim/replace timeline items.
                    if (isStage2Active()) {
                        DiagnosticsLog.log("ENGINE", "ACTION_SET_PREV ignored"
                                + " — stage2 full-queue timeline");
                        break;
                    }
                    // v1.8.5: the other half of the [prev, current,
                    // next] window. The previous track is written at
                    // current-1 (inserted at 0 when there is no slot
                    // yet — the current index shifts right by one, but
                    // the current periodUid is unchanged, so playback
                    // does not jump). Replacing / inserting a
                    // NON-current period never fires a media-item
                    // transition, so the web is not told twice. The
                    // tail is trimmed to current+2 so stale next-next
                    // entries from back-seeks can't accumulate.
                    if (intent.getBooleanExtra(EXTRA_CLEAR_SLOT, false)) {
                        try {
                            int current = player.getCurrentMediaItemIndex();
                            if (current > 0) {
                                player.removeMediaItems(current - 1, current);
                                DiagnosticsLog.log("ENGINE", "SET_PREV cleared slot before current=" + current);
                            }
                        } catch (Throwable t) {
                            DiagnosticsLog.log("ENGINE", "SET_PREV clear failed: " + t);
                        }
                        break;
                    }
                    // U5: capture slot UA before toMediaItem
                    // overwrites it; dedupe-skip keeps the old
                    // item, so its UA must be restored.
                    final String prevSlotUa = sUserAgentByMediaId.get(
                            expectedMediaId(intent));
                    MediaItem item = toMediaItem(intent);
                    if (rejectDeadHintItem(item, "PREV")) {
                        int cDead = player.getCurrentMediaItemIndex();
                        if (cDead > 0) player.removeMediaItems(cDead - 1, cDead);
                        refillWindowFromQueue("dead-hint+refill");
                        break;
                    }
                    if (item != null && player.getMediaItemCount() > 0) {
                        try {
                            int current = player.getCurrentMediaItemIndex();
                            if (current < 0) current = 0;
                            String videoId = intent.getStringExtra(EXTRA_VIDEO_ID);
                            if (current == 0) {
                                player.addMediaItem(0, item);
                            } else {
                                MediaItem existing = player.getMediaItemAt(current - 1);
                                // v1.8.13: instance-aware dedup, same as
                                // SET_NEXT (see above).
                                if (existing != null && videoId != null && expectedMediaId(intent).equals(existing.mediaId)
                                        && !isDeadWindowItem(existing)
                                        && !isStaleWindowItem(existing, false)) {
                                    restoreUa(expectedMediaId(intent), prevSlotUa);
                                    DiagnosticsLog.log("ENGINE", "SET_PREV skipped — \"" + intent.getStringExtra(EXTRA_TITLE) + "\" already queued");
                                    break;
                                }
                                player.replaceMediaItem(current - 1, item);
                            }
                            int after = player.getCurrentMediaItemIndex();
                            if (after < 0) after = 0;
                            int count = player.getMediaItemCount();
                            // v1.8.7: the tail is now current+3 (next2),
                            // not current+2 — trimming to +2 would drop
                            // the second-next item on every back-seek.
                            if (count > after + 3) player.removeMediaItems(after + 3, count);
                            DiagnosticsLog.log("ENGINE", "SET_PREV \"" + intent.getStringExtra(EXTRA_TITLE) + "\" current=" + after + " count=" + player.getMediaItemCount());
                        } catch (Throwable t) {
                            DiagnosticsLog.log("ENGINE", "SET_PREV failed: " + t);
                        }
                    } else {
                        DiagnosticsLog.log("ENGINE", "SET_PREV skipped — " + (item == null ? "no item" : "empty playlist"));
                    }
                    break;
                }
                case ACTION_PAUSE:
                    if (sWebEngineActive) {
                        setWebEnginePlaying(false, false);
                        break;
                    }
                    // Item 9: pause (incl. web sleep timer via
                    // bridge pause) cancels a pending load.
                    cancelPendingLoad("ACTION_PAUSE");
                    player.pause();
                    persistPlaybackIntentFromPlayer();
                    schedulePausedForegroundHold(false);
                    break;
                case ACTION_RESUME:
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
                    player.seekTo(intent.getLongExtra(EXTRA_POSITION_MS, 0));
                    // Seek-then-kill must restore at the seek point.
                    persistPlaybackIntent(sNativePlaying,
                            player.getPlayWhenReady(),
                            intent.getLongExtra(EXTRA_POSITION_MS, 0));
                    break;
                case ACTION_STOP:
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
                    cancelPendingLoad("ACTION_STOP");
                    player.pause();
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
                default:
                    break;
            }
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
        noteWindowItemAgeProof(intent.getStringExtra(EXTRA_VIDEO_ID), url);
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
        return new MediaItem.Builder()
                // v1.8.13: mediaId carries the queue-entry instance id
                // ("videoId#instanceId") so TrackChanged can tell
                // stacked copies of one song apart. The cache key
                // below stays the BARE videoId (signed-URL-proof,
                // shared across copies — the audio bytes are identical).
                .setMediaId(expectedMediaId(intent))
                .setUri(Uri.parse(url))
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
            java.util.Map<String, String> keep =
                    new java.util.HashMap<>();
            try {
                if (player != null) {
                    for (int i = 0; i < player.getMediaItemCount(); i++) {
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
    private static String uaOf(NewPipeAudio.AudioResult result) {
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
        putUa(instanceId.isEmpty() ? videoId : videoId + "#" + instanceId,
                userAgent);
        noteWindowItemAgeProof(videoId, url);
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
                .setUri(Uri.parse(url))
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
        // Second Mix song has no card/session of its own: with
        // this service gone it would play on unstoppable.
        MixSongPlayer.stopIfActive("playback service destroy");
        releaseWebEngineWakeLock(true);
        sWebEnginePlaying = false;
        sWebEngineActive = false;
        cancelErrorRetry("onDestroy");
        disarmStallWatchdog(true);
        disarmFreshLinkRefresh();
        unregisterNetworkDiagnostics();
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
            mainHandler.removeCallbacks(pendingRefillRunnable);
            pendingRefillReason = null;
            mainHandler.removeCallbacks(deferredRefillRunnable);
            deferredRefillReason = null;
            deferredRefillFirstAtMs = 0;
            deferredRefillRearms = 0;
            clearOptimisticCard();
        } catch (Throwable ignored) {
        }
        try {
            if (player != null) player.release();
        } catch (Throwable ignored) {
        }
        player = null;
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
     * cleared: on the next open the service has no current item, so
     * the existing boot resume path plays the saved last song.
     * stopSelf() -> onDestroy() releases the session and the player,
     * and the MediaNotificationManager cancels the notification
     * (MediaNotificationManager.java:239-248 maybeStopForegroundService
     * -> stopForeground(true) + notificationManagerCompat.cancel).
     */
    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        try {
            DiagnosticsLog.log("TASK", "task removed from recents — stopping playback");
            MixSongPlayer.stopIfActive("task removed");
            clearWebEngineMode("task removed");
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
