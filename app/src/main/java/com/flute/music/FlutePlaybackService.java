package com.flute.music;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;

import java.util.Collections;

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
    public static final String ACTION_PAUSE = "com.flute.music.PAUSE";
    public static final String ACTION_RESUME = "com.flute.music.RESUME";
    public static final String ACTION_SEEK = "com.flute.music.SEEK";
    public static final String ACTION_STOP = "com.flute.music.STOP";

    public static final String EXTRA_URL = "url";
    /** v2.7: the exact User-Agent that fetched this stream — ExoPlayer
     *  must send the SAME UA or YouTube's CDN rejects it with HTTP 403
     *  (ExoPlayer code 2004). */
    public static final String EXTRA_USER_AGENT = "userAgent";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";
    public static final String EXTRA_ARTWORK = "artwork";
    public static final String EXTRA_VIDEO_ID = "videoId";
    public static final String EXTRA_POSITION_MS = "positionMs";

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
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(httpFactory))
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
        mediaSession = new MediaSession.Builder(this, player).build();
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
        if (!sNativePlaying) return; // native never started: nothing to queue
        Intent i = new Intent(ctx, FlutePlaybackService.class).setAction(ACTION_SET_NEXT);
        putTrack(i, url, title, artist, artworkUrl, videoId);
        if (userAgent != null && !userAgent.isEmpty()) i.putExtra(EXTRA_USER_AGENT, userAgent);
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
        // Crash audit (2026-12-04): ExoPlayer/MediaSession creation
        // throwing here used to kill the whole app process (this is the
        // service the old code started on every song tap). A failed
        // player build must degrade to "no native playback" — onStartCommand
        // already guards on player != null.
        try {
            buildPlayer(DEFAULT_UA);
        } catch (Throwable ignored) {
            // Throwable, not Exception (v1.7.4 hardening): an Error such
            // as NoSuchMethodError from a desugaring gap would otherwise
            // escape onCreate and kill the whole process. onStartCommand
            // already guards on player != null, so a failed build just
            // means "no native playback".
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
                    // Rolling window: keep at most current + next. ExoPlayer
                    // auto-advances to the next item on its own.
                    MediaItem item = toMediaItem(intent);
                    if (item != null && player.getMediaItemCount() > 0) {
                        if (player.getMediaItemCount() == 1) {
                            player.addMediaItem(item);
                        } else {
                            player.replaceMediaItem(1, item);
                        }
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
        return super.onStartCommand(intent, flags, startId);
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
                .setMediaId(intent.getStringExtra(EXTRA_VIDEO_ID))
                .setUri(Uri.parse(url))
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

    @Override
    public IBinder onBind(Intent intent) {
        return super.onBind(intent);
    }
}
