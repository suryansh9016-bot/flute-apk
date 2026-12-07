package com.flute.music;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.session.CommandButton;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionResult;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The real audio player. ExoPlayer inside a MediaSessionService is the
 * canonical Android pattern for background music: Media3 turns the session
 * into a foreground service and builds the lock-screen / notification
 * controls (play, pause, next, previous, seek) by itself. Nothing here
 * depends on the WebView staying awake, which is exactly why a plain
 * WebView wrapper pauses on lock and this one does not.
 *
 * The web app owns the queue and resolves stream URLs (Piped). It hands
 * this service one track at a time through FluteBridge, plus the next
 * track when it has resolved it, so ExoPlayer can auto-advance natively
 * even if the WebView is throttled in the background.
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
     *  dropped (forwardToWeb / forwardEndedToWeb just returned). */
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

    /** v1.8.9: set the native repeat mode ('one' -> REPEAT_MODE_ONE,
     *  anything else -> OFF). Safe before the player exists — the mode
     *  is stored and applied in buildPlayer. Must be called on the main
     *  thread (ExoPlayer verifies the application thread); the bridge
     *  posts here via runOnUiThread. */
    public static void setRepeatMode(String mode) {
        try {
            int m = "one".equals(mode) ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF;
            sRepeatMode = m;
            FlutePlaybackService s = sInstance;
            if (s != null && s.player != null) {
                s.player.setRepeatMode(m);
                DiagnosticsLog.log("STATE", "native repeat mode: " + ("one".equals(mode) ? "ONE" : "OFF"));
            }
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
            s.player.seekToNextMediaItem();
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
            if (s == null || s.player == null) return null;
            MediaItem item = s.player.getCurrentMediaItem();
            if (item == null) return null;
            org.json.JSONObject out = new org.json.JSONObject();
            out.put("playing", s.player.isPlaying());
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
            return out;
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
            s.player.seekToPreviousMediaItem();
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
            SessionCommands commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(CMD_PREV)
                    .add(CMD_TOGGLE)
                    .add(CMD_NEXT)
                    .build();
            return new MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(commands)
                    .setCustomLayout(buildCustomLayout(player != null && player.isPlaying()))
                    .build();
        }

        @Override
        public ListenableFuture<SessionResult> onCustomCommand(
                MediaSession session, MediaSession.ControllerInfo controller,
                SessionCommand customCommand, Bundle args) {
            String action = customCommand.customAction;
            if (CUSTOM_ACTION_NEXT.equals(action)) {
                onNotificationNext();
            } else if (CUSTOM_ACTION_PREV.equals(action)) {
                onNotificationPrev();
            } else if (CUSTOM_ACTION_TOGGLE.equals(action)) {
                onNotificationToggle();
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
            if ((playerCommand == Player.COMMAND_SEEK_TO_NEXT
                    || playerCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    && player != null
                    && player.getRepeatMode() == Player.REPEAT_MODE_ONE
                    && player.getCurrentMediaItem() != null) {
                try {
                    player.seekTo(0);
                    player.play();
                    DiagnosticsLog.log("NOTIF", "session next -> restart (repeat-one)");
                } catch (Throwable ignored) {
                }
                return SessionResult.RESULT_ERROR_NOT_SUPPORTED;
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
    List<CommandButton> buildCustomLayout(boolean isPlaying) {
        List<CommandButton> layout = new ArrayList<>(3);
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

    /** v1.7.7: tap the notification body -> open the app. Same flags as
     *  KeepAliveService.contentPendingIntent (whose tap works). */
    private PendingIntent sessionActivityPendingIntent() {
        Intent openApp = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, 0, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Keeps the custom play/pause icon in step with the player. */
    private final Player.Listener layoutListener = new Player.Listener() {
        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            updateCustomLayout(isPlaying);
        }
    };

    /**
     * v1.8.3: STALL FIX backstop + instrumentation. There was
     * previously NO transition/state listener on the player, so the
     * only advance signal was the MainActivity MediaController — and
     * onStop() disconnected it, so a track ending while the phone was
     * locked fired ENDED into the void and playback sat stuck on the
     * finished song (2026-12-05 stall log: only notification Next
     * could un-stick it). onPlaybackStateChanged(STATE_ENDED) here
     * forwards to the web through the same proven path the
     * notification uses (see forwardEndedToWeb), and
     * onMediaItemTransition + BUFFERING logs make the next stall
     * diagnosable from Settings → Diagnostics instead of guesswork.
     * APIs verified against real media3-common 1.4.1 sources
     * (Player.java): onMediaItemTransition(@Nullable MediaItem,
     * @MediaItemTransitionReason int) :833, onPlaybackStateChanged
     * (@State int) :920, STATE_BUFFERING = 2 :1230, STATE_ENDED = 4
     * :1239, MEDIA_ITEM_TRANSITION_REASON_REPEAT = 0 / AUTO = 1 /
     * SEEK = 2 / PLAYLIST_CHANGED = 3 :1455-1473. */
    private boolean wasBuffering = false;
    private final Player.Listener playbackStateListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_ENDED) {
                DiagnosticsLog.log("STATE", "native ENDED (ExoPlayer playlist ran out)");
                forwardEndedToWeb();
            } else if (state == Player.STATE_BUFFERING) {
                wasBuffering = true;
                DiagnosticsLog.log("STATE", "native BUFFERING");
            } else if (state == Player.STATE_READY && wasBuffering) {
                wasBuffering = false;
                DiagnosticsLog.log("STATE", "native READY (buffering done)");
            }
        }

        @Override
        public void onMediaItemTransition(@Nullable MediaItem mediaItem, int reason) {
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
            // v1.8.13 (BUG 1): TrackChanged backstop — the service's own
            // transition is the one event that ALWAYS fires when the
            // native playlist moves, even with the phone locked and the
            // controller disconnected. Mirror forwardEndedToWeb: when
            // the controller is connected it already reports the move
            // to the web (MainActivity controllerListener), so firing
            // here too would double-deliver; with it disconnected this
            // is the only path, and without it a lockscreen auto-advance
            // left the web pointer on the finished song. REPEAT and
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
     * v1.8.3: STALL FIX backstop. When the native playlist runs out,
     * the web must advance — but the MainActivity MediaController is
     * the only path that used to carry ENDED, and onStop() used to
     * disconnect it, so a track ending while the phone was locked
     * fired into the void and playback sat stuck on the finished song
     * (2026-12-05 stall log: only notification Next could un-stick
     * it, because that path bypasses the controller entirely).
     * Forwarding here uses that same proven path:
     * MainActivity.onNotificationAction("next") →
     * window.__fluteNativeCommand('next').
     *
     * The forward is CONDITIONAL on the controller being disconnected:
     * firing it unconditionally would double-advance in the foreground,
     * where the controller's ENDED callback also calls the web's next()
     * — and the web reads its queue from stateRef, which only updates
     * on re-render, so two next() calls in the same JS task would
     * advance twice from the same queue. With the controller connected
     * the controller path is the only advance; with it disconnected
     * (native started while stopped, controller build failed, or the
     * phone locked before the controller bound) this backstop is the
     * only advance. Exactly one advance either way. */
    private void forwardEndedToWeb() {
        try {
            MainActivity a = MainActivity.getCurrent();
            if (a == null) {
                // v1.8.13 (BUG 1): don't drop the command — queue it
                // and relaunch the activity; MainActivity drains it
                // from onPageFinished once the web handlers exist.
                DiagnosticsLog.log("STATE", "native ENDED backstop: no activity — queueing next + relaunching");
                queuePendingWebCommand("next");
                relaunchActivity();
                return;
            }
            if (MainActivity.isControllerConnected()) {
                DiagnosticsLog.log("STATE", "native ENDED via controller path (backstop skipped)");
                return;
            }
            DiagnosticsLog.log("STATE", "native ENDED backstop -> web next (no controller)");
            a.onNotificationAction("next");
        } catch (Throwable ignored) {
        }
    }

    /** v1.8.13: bring the activity back (lockscreen command with the
     *  activity gone) — SINGLE_TOP so an existing instance is reused
     *  rather than stacked. */
    private void relaunchActivity() {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        } catch (Throwable ignored) {
        }
    }

    private void updateCustomLayout(boolean isPlaying) {
        if (mediaSession == null) return;
        try {
            mediaSession.setCustomLayout(buildCustomLayout(isPlaying));
        } catch (Throwable ignored) {
            // A layout refresh must never break playback.
        }
    }

    private void onNotificationToggle() {
        try {
            if (player == null) return;
            if (player.isPlaying()) player.pause();
            else player.play();
        } catch (Throwable ignored) {
        }
    }

    private void onNotificationNext() {
        // v1.9.18: repeat-one manual Next RESTARTS the current song
        // (user 2026-12-06: "even if i click next song start again").
        // Media3 1.4.1 Player.java:1344-1348: REPEAT_MODE_ONE repeats
        // the current item on natural end, but "Previous" and "Next"
        // behave as in OFF mode — the native advance does NOT stop
        // itself, so the service must check the mode first. Exactly
        // one restart: seekTo(0) + play() on the current item, then
        // return WITHOUT forwarding to the web (the web's next()
        // would restart too, and only after the advance already
        // moved). Guarded on a current item: after a YT fallback the
        // native player was stopped and has no current item, so the
        // tap falls through to forwardToWeb("next") and the web
        // restarts the YT player instead.
        try {
            if (player != null
                    && player.getRepeatMode() == Player.REPEAT_MODE_ONE
                    && player.getCurrentMediaItem() != null) {
                player.seekTo(0);
                player.play();
                DiagnosticsLog.log("NOTIF", "notification next -> restart (repeat-one)");
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (player != null && player.hasNextMediaItem()) {
                // Next track already queued natively: instant advance;
                // __fluteNativeTrackChanged syncs the web UI.
                player.seekToNextMediaItem();
                return;
            }
        } catch (Throwable ignored) {
        }
        // No native next item (the usual case — the web owns the queue):
        // forward to the web's next(), the same path the in-app next
        // button uses (MainActivity.onNotificationAction ->
        // window.__fluteNativeCommand('next')).
        forwardToWeb("next");
    }

    private void onNotificationPrev() {
        try {
            if (player != null && player.getCurrentPosition() > 3000) {
                player.seekTo(0); // restart, like the web's prev
                return;
            }
        } catch (Throwable ignored) {
        }
        // v1.8.4: position is <= 3s, so this tap means "previous song",
        // not "restart". Forward a distinct command so the web goes
        // straight to its back-stack instead of re-checking position
        // with its 1s-stale progress value — that re-check could read
        // >3s and restart a second time, making Prev need three taps
        // to go back once instead of the standard two (restart, then
        // previous).
        forwardToWeb("prev-back");
    }

    /**
     * v1.8.1: FluteNotificationProvider routes notification taps here
     * directly (its handleCustomCommand returns true), bypassing
     * MediaNotificationManager.sendCustomCommandIfCommandIsAvailable —
     * the availability check that can silently drop a tap whose command
     * is not in the notification controller's available set. Returns
     * true if the action was one of ours.
     */
    boolean handleNotificationAction(String action) {
        if (CUSTOM_ACTION_NEXT.equals(action)) {
            onNotificationNext();
            return true;
        } else if (CUSTOM_ACTION_PREV.equals(action)) {
            onNotificationPrev();
            return true;
        } else if (CUSTOM_ACTION_TOGGLE.equals(action)) {
            onNotificationToggle();
            return true;
        }
        return false;
    }

    private void forwardToWeb(String action) {
        try {
            MainActivity a = MainActivity.getCurrent();
            if (a != null) {
                a.onNotificationAction(action);
            } else {
                // v1.8.13 (BUG 1): a lockscreen Prev/Next/toggle with
                // the activity gone used to vanish silently — queue it
                // and relaunch; MainActivity drains it onPageFinished.
                DiagnosticsLog.log("NOTIF", "notification " + action + " — no activity, queueing + relaunching");
                queuePendingWebCommand(action);
                relaunchActivity();
            }
        } catch (Throwable ignored) {
        }
        DiagnosticsLog.log("NOTIF", "notification " + action + " -> web");
    }

    private void buildPlayer(String userAgent) {
        if (userAgent != null && !userAgent.isEmpty()) currentUserAgent = userAgent;
        if (player != null) return;
        // Media3 1.4.1 has no DefaultHttpDataSource.Builder — the correct
        // API is DefaultHttpDataSource.Factory. A fresh Factory is built
        // per data-source request so the UA is read from the volatile
        // currentUserAgent AT REQUEST TIME (v2.7 intent): the track
        // fetched with the ANDROID_VR Oculus UA is played with that SAME
        // UA, without rebuilding the player or breaking the MediaSession
        // binding. A Factory fixed at player creation would stamp the
        // first track's UA on every later track and YouTube's CDN would
        // 403 the mismatched ones (ExoPlayer code 2004).
        androidx.media3.datasource.DataSource.Factory httpFactory =
                () -> new DefaultHttpDataSource.Factory()
                        .setUserAgent(currentUserAgent)
                        .setAllowCrossProtocolRedirects(true)
                        .createDataSource();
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
                FluteAudioCache.newCacheDataSourceFactory(this, httpFactory);
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(cacheFactory))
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
                .setLoadControl(new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(15_000, 180_000, 1_000, 2_000)
                        .setBackBuffer(30_000, true)
                        .build())
                .setAudioAttributes(
                        new AudioAttributes.Builder()
                                .setUsage(C.USAGE_MEDIA)
                                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                                .build(),
                        /* handleAudioFocus= */ true)
                .setHandleAudioBecomingNoisy(true) // pause when headphones unplug
                .setWakeMode(C.WAKE_MODE_NETWORK)  // keep streaming with screen off
                .build();
        player.addListener(playerErrorListener);
        player.addListener(layoutListener);
        player.addListener(playbackStateListener); // v1.8.3: ENDED backstop + transition/buffering logs
        // v1.8.9: apply the repeat mode the web asked for (or OFF when
        // the service was recreated after a swipe-away stop — the web
        // re-applies it on the next native play via tryPlayNative).
        try { player.setRepeatMode(sRepeatMode); } catch (Throwable ignored) {}
        // v1.7.7: session activity (tap-to-open) + custom layout
        // (always-visible prev/play-pause/next). Wrapped so a failure
        // here degrades to a plain session instead of breaking the
        // player build — buildPlayer is also called from onCreate, where
        // a throw would kill the whole process.
        try {
            mediaSession = new MediaSession.Builder(this, player)
                    .setSessionActivity(sessionActivityPendingIntent())
                    .setCallback(sessionCallback)
                    .build();
            mediaSession.setCustomLayout(buildCustomLayout(false));
        } catch (Throwable t) {
            // v1.7.9: log it — a silent fallback hides the next crash.
            // DiagnosticsLog never throws, so this cannot make it worse.
            DiagnosticsLog.log("SESSION", "custom session build failed, plain fallback: " + t);
            try {
                if (mediaSession != null) mediaSession.release();
            } catch (Throwable ignored2) {
            }
            try {
                mediaSession = new MediaSession.Builder(this, player).build();
            } catch (Throwable ignored2) {
                mediaSession = null;
            }
        }
    }

    private final Player.Listener playerErrorListener = new Player.Listener() {
        @Override
        public void onPlayerError(PlaybackException error) {
            String msg = error.getMessage() != null ? error.getMessage() : "playback error";
            String detail = ("ExoPlayer: " + msg + " (code " + error.errorCode + ")")
                    .replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ");
            DiagnosticsLog.log("ERROR", "ExoPlayer error: " + msg + " (code " + error.errorCode + ")");
            MainActivity a = MainActivity.getCurrent();
            if (a != null) {
                a.callJs("window.__fluteNativeError && window.__fluteNativeError('"
                        + detail + "')");
            }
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
        } catch (IllegalStateException | SecurityException ignored) {
            // Background-restricted (or permission denied): nothing to do.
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
        if (!sNativePlaying) return;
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
        if (!sNativePlaying) return; // never started: do not start it just to stop it
        safeStartService(ctx,
                new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_STOP));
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
            player = null;
            mediaSession = null;
        }
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null && player != null) {
            switch (intent.getAction()) {
                case ACTION_PLAY: {
                    sNativePlaying = true;
                    String ua = intent.getStringExtra(EXTRA_USER_AGENT);
                    if (ua != null && !ua.isEmpty()) currentUserAgent = ua;
                    // Crash audit (2026-12-04): a throw here kills the
                    // whole process — a failed player build just means
                    // this track cannot play natively.
                    try {
                        buildPlayer(null);
                    } catch (Exception ignored) {
                        break;
                    }
                    MediaItem item = toMediaItem(intent);
                    if (item != null) {
                        player.setMediaItems(Collections.singletonList(item),
                                /* resetPosition= */ true);
                        player.prepare();
                        player.play();
                        DiagnosticsLog.log("ENGINE", "ExoPlayer PLAY \"" + intent.getStringExtra(EXTRA_TITLE) + "\"");
                    }
                    break;
                }
                case ACTION_SET_NEXT: {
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
                    MediaItem item = toMediaItem(intent);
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
                                        && expectedMediaId(intent).equals(existing.mediaId)) {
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
                    MediaItem item = toMediaItem(intent);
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
                                        && expectedMediaId(intent).equals(existing.mediaId)) {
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
                    MediaItem item = toMediaItem(intent);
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
                                if (existing != null && videoId != null && expectedMediaId(intent).equals(existing.mediaId)) {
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
                    player.pause();
                    break;
                case ACTION_RESUME:
                    player.play();
                    break;
                case ACTION_SEEK:
                    player.seekTo(intent.getLongExtra(EXTRA_POSITION_MS, 0));
                    break;
                case ACTION_STOP:
                    sNativePlaying = false;
                    player.stop();
                    player.clearMediaItems();
                    stopSelf();
                    break;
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

    @Nullable
    private MediaItem toMediaItem(Intent intent) {
        String url = intent.getStringExtra(EXTRA_URL);
        if (url == null || url.isEmpty()) return null;
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .setTitle(intent.getStringExtra(EXTRA_TITLE))
                .setArtist(intent.getStringExtra(EXTRA_ARTIST));
        String artwork = intent.getStringExtra(EXTRA_ARTWORK);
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

    @Nullable
    @Override
    public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return mediaSession;
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        sNativePlaying = false;
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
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
