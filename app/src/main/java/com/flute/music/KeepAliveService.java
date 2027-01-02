package com.flute.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
// NOTE: androidx.media:media is the one AndroidX artifact that was never
// Jetified — its classes still live in android.support.v4.media.* (verified
// in the 1.7.0 AAR's classes.jar). Importing androidx.media.* fails to
// compile with "cannot find symbol" (run #26, 2026-12-05). MediaStyle is
// the exception: it IS androidx.media.app.NotificationCompat (fully
// qualified at the use site below).
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service that keeps Flute playing with the screen off.
 *
 * Streamed songs play in the WebView (YouTube iframe) and downloaded
 * songs play from IndexedDB blobs — ExoPlayer can read neither — so this
 * service's only job is to hold the process in the foreground (with a
 * PARTIAL_WAKE_LOCK so the CPU does not sleep in Doze) and show a
 * notification with working Prev / Play-Pause / Next buttons while the
 * WebView audio plays. It never plays audio itself.
 *
 * v1.4: the notification is now a REAL Android media notification —
 * MediaSessionCompat + NotificationCompat.MediaStyle with the album-art
 * bitmap, so Android promotes it to the top Media Player card (album
 * art, icon buttons, Bluetooth output switcher) instead of leaving it
 * under "Alerting notifications" with plain text buttons. The session
 * callbacks drive the web player through the same
 * window.__fluteNativeCommand path the notification buttons use.
 *
 * Two Android 13+ gotchas this service used to hit (both fixed here):
 *  - Without the POST_NOTIFICATIONS runtime permission the foreground
 *    service still runs, but its notification is silently suppressed
 *    from the drawer (visible only in the system's Task Manager).
 *    MainActivity requests the permission; see AndroidManifest.xml.
 *  - A foreground service alone does NOT keep the CPU awake. Without
 *    the wake lock below, Doze sleeps the CPU on lock and the WebView
 *    audio stops even though the process is alive.
 *
 * v1.3 lesson (kept): setForegroundServiceBehavior exists only from
 * API 31 — the guard MUST be S, not Q — and every catch around
 * notification/service work MUST be Throwable, because
 * NoSuchMethodError is an Error, not an Exception, and an
 * Exception-only catch lets it escape and kill the whole process.
 */
public class KeepAliveService extends Service {

    public static final String ACTION_START = "com.flute.music.KEEP_ALIVE_START";
    public static final String ACTION_STOP = "com.flute.music.KEEP_ALIVE_STOP";
    /** With ACTION_STOP: true only for engine switch (native taking
     *  over posts its own card). Web keepAliveStop (sleep timer,
     *  dismiss, YT ended/error) and card swipe are soft: pause-and-
     *  keep, session+card stay (2026-12-16 never-off requirement). */
    public static final String EXTRA_HARD_STOP = "hardStop";
    /** v1.4: pause/resume without killing the service (the media card
     *  stays up while paused, like Brain.fm). */
    public static final String ACTION_STATE = "com.flute.music.KEEP_ALIVE_STATE";
    public static final String ACTION_REFRESH_HEART = "com.flute.music.KEEP_ALIVE_REFRESH_HEART";
    /** v1.9.46: only refresh the heart when actually running —
     *  starting the service just to recolour would post a stray
     *  placeholder notification. */
    private static volatile boolean sRunning = false;
    /** Mirror of isPlaying for FluteActionReceiver media-button
     *  PLAY/PAUSE disambiguation (headphone buttons). */
    static volatile boolean sPlaying = false;

    public static void refreshHeart(Context ctx) {
        if (!sRunning) return;
        startAsForeground(ctx,
                new Intent(ctx, KeepAliveService.class).setAction(ACTION_REFRESH_HEART));
    }
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";
    public static final String EXTRA_ARTWORK = "artwork";
    public static final String EXTRA_DURATION_MS = "durationMs";
    public static final String EXTRA_PLAYING = "playing";

    // v1.7.2: SILENT channel. The old id "flute_playback_media" was
    // created with IMPORTANCE_DEFAULT, so the first notification post
    // played the system chime — the chime stole audio focus and the
    // focus listener paused the song ~1 second in (user heard the
    // chime on first play). A channel's sound is fixed at creation,
    // so the old id can never be silenced for existing installs: a
    // fresh id is mandatory. The old channel simply stops being used.
    // IMPORTANCE_LOW + setSound(null) + no vibration/badge = the media
    // card still shows, but nothing ever chimes.
    // Lock-screen fix (2026-12-16): LOW channels are hidden from the
    // lock screen / media center on OEM builds (ColorOS & friends) —
    // shade card fine, lock-screen controls absent. v3 is
    // IMPORTANCE_DEFAULT with sound/vibration/badge off +
    // lockscreen VISIBILITY_PUBLIC (still silent, see
    // ensureSilentChannel); a fresh id is mandatory because channel
    // importance/lockscreen visibility freeze at creation.
    private static final String CHANNEL_ID = "flute_media_silent_v3";
    private static final String OLD_CHANNEL_ID = "flute_media_silent_v2";
    private static final int NOTIFICATION_ID = 2;

    private static final int MAX_ART_PX = 512;

    private PowerManager.WakeLock wakeLock;
    /** When the current 4h wake-lock grant started (renewal clock). */
    private long wakeLockAcquiredAtMs = 0;
    /** Persisted card (disconnect audit 2026-12-16): if the process
     *  is killed despite the foreground service (OEM battery
     *  managers do this on long lock), START_STICKY restarts us with
     *  a null intent and NO track/session — the old code cleaned up
     *  and the card/controls were simply gone. The last card is now
     *  persisted so the restart can restore it paused. Cleared on
     *  every deliberate teardown (hard stop / task removal). */
    private static final String CARD_PREFS = "flute_keepalive_card";
    private static final String KEY_CARD_TITLE = "title";
    private static final String KEY_CARD_ARTIST = "artist";
    private static final String KEY_CARD_ARTWORK = "artwork";
    private static final String KEY_CARD_DURATION = "durationMs";
    private static volatile KeepAliveService sInstance;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private boolean hasAudioFocus = false;
    /** True from request until abandon, incl. a DELAYED grant —
     *  abandon must run for those too or focus is held forever. */
    private boolean audioFocusRequested = false;

    /** v1.4: the media session behind the system media card. */
    private MediaSessionCompat mediaSession;
    /** Audit fix (item 19): true only after an ACTION_START posted
     *  a real media card. Placeholder-only starts (refresh/state/
     *  system restart with no track) must clean up instead of
     *  leaving a zombie "Flute" notification in the foreground. */
    private boolean hasActiveCard = false;
    private boolean isPlaying = false;
    private String currentTitle = "Flute";
    private String currentArtist = "Playing";
    private String currentArtworkUrl = "";
    private long currentDurationMs = 0;
    private Bitmap currentArtwork;
    /** Bumps on every track change so a slow cover download for the old
     *  track can never overwrite the new track's art. */
    private int artGeneration = 0;

    private final ExecutorService artExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public static void start(Context ctx, String title, String artist) {
        start(ctx, title, artist, "", 0);
    }

    /** v1.4: artwork URL + duration so the media card shows the cover. */
    public static void start(Context ctx, String title, String artist,
                             String artworkUrl, long durationMs) {
        Intent i = new Intent(ctx, KeepAliveService.class).setAction(ACTION_START);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_ARTIST, artist);
        i.putExtra(EXTRA_ARTWORK, artworkUrl == null ? "" : artworkUrl);
        i.putExtra(EXTRA_DURATION_MS, durationMs);
        startAsForeground(ctx, i);
    }

    public static void stop(Context ctx) {
        stop(ctx, false);
    }

    public static void stop(Context ctx, boolean hard) {
        Intent i = new Intent(ctx, KeepAliveService.class).setAction(ACTION_STOP);
        i.putExtra(EXTRA_HARD_STOP, hard);
        startAsForeground(ctx, i);
    }

    /** v1.4: pause (false) / resume (true) without stopping the service. */
    public static void updateState(Context ctx, boolean playing) {
        Intent i = new Intent(ctx, KeepAliveService.class).setAction(ACTION_STATE);
        i.putExtra(EXTRA_PLAYING, playing);
        startAsForeground(ctx, i);
    }

    /**
     * Start a service that will promote itself to foreground. On API 26+
     * that MUST be startForegroundService: plain startService is
     * background-restricted on Android 12+ and throws
     * ForegroundServiceStartNotAllowedException. Never let that crash the
     * app — the web player can call keepAliveStop() after the phone is
     * already locked, i.e. from the background.
     */
    private static void startAsForeground(Context ctx, Intent i) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (IllegalStateException | SecurityException e) {
            try {
                ctx.startService(i);
            } catch (IllegalStateException | SecurityException ignored) {
                // Background-restricted and no foreground service running:
                // nothing we can do from here; audio will stop on lock.
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        sRunning = true;
        // Crash audit (2026-12-04): a throw in onCreate kills the whole
        // app process. newWakeLock only throws for bad arguments, but a
        // missing wake lock must degrade to "no lock" — never to a crash.
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "Flute::KeepAlive");
                wakeLock.setReferenceCounted(false);
            }
        } catch (Exception ignored) {
            wakeLock = null;
        }
        try {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        } catch (Exception ignored) {
            audioManager = null;
        }
    }

    /**
     * Promote to foreground with the given notification. On API 29+ the
     * mediaPlayback type must be declared (it is — see the manifest);
     * below that the plain two-arg call is used.
     */
    private void startForegroundNow(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        // v1.7.4: go foreground FIRST, before any branching. Android
        // kills the app (~5s RemoteServiceException) when a service
        // started with startForegroundService() never calls
        // startForeground() — and the old code had THREE paths that
        // never did:
        //   1. ACTION_STOP on a service that was never started:
        //      stopEverything() calls stopForeground() + stopSelf() but
        //      never startForeground(). That is exactly the 1.7.3 crash
        //      (2026-12-05 12:31:45): native play calls
        //      MainActivity.playNative() -> stopKeepAlive() -> ACTION_STOP
        //      on a cold service, because 1.7.3 fixed NewPipe so the
        //      native path ran for the first time — in 1.7.2 every tap
        //      went through keepAliveStart (ACTION_START) first, so the
        //      hole was unreachable. Pre-existing bug, newly exposed.
        //   2. ACTION_STATE with no session yet: returns early.
        //   3. Null intent: returns early.
        // A minimal placeholder notification on the silent channel
        // satisfies the contract instantly; the full MediaStyle
        // notification replaces it (same id) in the ACTION_START path
        // below. stopForeground() on a not-yet-foreground service does
        // NOT satisfy the contract — that was the old mistake.
        try {
            // Audit: with a card already up, posting the minimal
            // placeholder first stripped buttons/art/title on every
            // STATE/REFRESH/START command (visible flicker, dead
            // lockscreen buttons for a beat). Already foreground:
            // re-post the FULL current card to satisfy the contract.
            startForegroundNow(hasActiveCard
                    ? buildNotification()
                    : buildMinimalNotification(currentTitle));
        } catch (Throwable ignored) {
            // startForeground itself failed (e.g. bad notification) —
            // nothing else can satisfy the contract; still run the
            // action below so the service at least stops itself.
        }
        if (intent == null) {
            // Null intent = system restart after a kill. Restore
            // the persisted card PAUSED (session + foreground +
            // buttons) so lockscreen/headphone controls survive
            // the kill; a Play tap then queues the web command and
            // relaunches the activity (FluteActionReceiver /
            // sendSessionCommand), which resumes the web player.
            // Never auto-play here: the WebView that owns the audio
            // died with the old process. No persisted card = the
            // old item-19 zombie cleanup.
            if (!hasActiveCard && restorePersistedCard()) {
                return START_STICKY;
            }
            if (!hasActiveCard) {
                try { stopForeground(true); } catch (Throwable ignored) {}
                cancelNotification();
                sRunning = false;
                stopSelf();
                return START_NOT_STICKY;
            }
            return START_STICKY;
        }
        try {
            if (ACTION_STOP.equals(intent.getAction())) {
                if (intent.getBooleanExtra(EXTRA_HARD_STOP, false)
                        || !hasActiveCard) {
                    stopEverything();
                } else {
                    // Soft stop (sleep/dismiss/swipe/ended): pause
                    // state only — session, card and service stay so
                    // notification/lockscreen/headset controls keep
                    // working. setPlaying(false) also re-posts the
                    // card if this came from a swipe-dismiss.
                    setPlaying(false);
                    DiagnosticsLog.log("NOTIFY", "keepAlive soft stop -> paused, card kept");
                }
                return START_STICKY;
            }
            if (ACTION_REFRESH_HEART.equals(intent.getAction())) {
                if (hasActiveCard && mediaSession != null) {
                    refreshNotification();
                } else if (!hasActiveCard) {
                    // Item 19: refresh with no card — the
                    // placeholder posted above must not linger.
                    stopEverything();
                    return START_NOT_STICKY;
                }
                return START_STICKY;
            }
            if (ACTION_STATE.equals(intent.getAction())) {
                // Pause/resume: only meaningful while a card exists.
                if (hasActiveCard && mediaSession != null) {
                    setPlaying(intent.getBooleanExtra(EXTRA_PLAYING, false));
                } else if (!hasActiveCard) {
                    stopEverything(); // item 19 zombie cleanup
                    return START_NOT_STICKY;
                }
                return START_STICKY;
            }
            if (ACTION_START.equals(intent.getAction())) {
                // Crash fix (2026-12-04, kept): ANY throw in a service
                // kills the whole app process. But the old fallback here
                // — stopEverything() on failure — is itself the 1.7.3
                // crash: after startForegroundService(), stopping without
                // ever having gone foreground is what Android kills the
                // app for. We are ALREADY foreground with the placeholder
                // above, so a failed full notification just keeps the
                // placeholder and the audio carries on.
                try {
                    String title = intent.getStringExtra(EXTRA_TITLE);
                    String artist = intent.getStringExtra(EXTRA_ARTIST);
                    String artwork = intent.getStringExtra(EXTRA_ARTWORK);
                    long durationMs = intent.getLongExtra(EXTRA_DURATION_MS, 0);
                    currentTitle = title != null ? title : "Flute";
                    currentArtist = artist != null ? artist : "Playing";
                    String newArtworkUrl = artwork == null ? "" : artwork;
                    // Same cover as already loaded: keep the bitmap
                    // instead of blanking the card and re-downloading
                    // it on every start (pause/resume/reassert path).
                    boolean sameArtwork = newArtworkUrl.equals(currentArtworkUrl)
                            && currentArtwork != null;
                    currentArtworkUrl = newArtworkUrl;
                    currentDurationMs = durationMs;
                    if (!sameArtwork) {
                        currentArtwork = null;
                        artGeneration++;
                    }

                    ensureSession();
                    hasActiveCard = true;
                    sRunning = true;
                    isPlaying = true;
                    sPlaying = true;
                    persistCard();
                    startReassert();
                    setSessionMetadata();
                    setSessionPlaybackState();
                    requestAudioFocus();
                    acquireWakeLock();
                    Notification notification = buildNotification();
                    startForegroundNow(notification);
                    DiagnosticsLog.log("NOTIFY", "foreground media notification posted (silent channel) — \"" + currentTitle + "\"");
                    if (currentArtwork == null) {
                        fetchCoverAsync(currentArtworkUrl, artGeneration);
                    }
                } catch (Throwable e) {
                    // Catch Throwable, not just Exception: a missing-method
                    // error (NoSuchMethodError — an Error, not an Exception)
                    // is exactly what killed the app on Android 11, and an
                    // Exception-only catch lets it escape and kill the process.
                    // Already foreground (placeholder) — keep it, don't stop.
                    DiagnosticsLog.log("NOTIFY", "full media notification failed, keeping placeholder: " + e);
                }
            }
        } catch (Throwable ignored) {
            // Never let onStartCommand itself throw.
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) sInstance = null;
        sRunning = false;
        stopEverything();
        try {
            artExecutor.shutdownNow();
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    /**
     * v1.8.8: when the user removes Flute from recents, this service
     * (the YT-iframe path's foreground service + media card) must stop
     * and its notification must go away. A plain Service's default
     * onTaskRemoved does nothing, so without this the service kept the
     * process alive and the card stayed up after a swipe-away. Fires
     * ONLY on task removal — backgrounded/locked listening is untouched
     * (onTaskRemoved is not called for that). stopEverything() is the
     * existing teardown: wake lock, audio focus, session, then
     * stopForeground(true) + stopSelf(). The web queue is not touched.
     */
    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        try {
            DiagnosticsLog.log("TASK", "task removed from recents — stopping keep-alive");
            stopEverything();
        } catch (Throwable ignored) {
        }
        try {
            super.onTaskRemoved(rootIntent);
        } catch (Throwable ignored) {
        }
    }

    private void cancelNotification() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTIFICATION_ID);
        } catch (Throwable ignored) {
        }
    }

    /** Release everything: session, focus, wake lock, foreground state. */
    private void stopEverything() {
        // Item 19: no zombie card / stale running flag after stop.
        // Deliberate teardown also clears the persisted card, so a
        // sticky restart cannot resurrect controls after a
        // swipe-away / engine switch. (A process kill never runs
        // this, which is exactly the case restore exists for.)
        clearPersistedCard();
        artGeneration++; // late cover download must not land post-stop
        hasActiveCard = false;
        sRunning = false;
        sPlaying = false;
        stopReassert();
        try {
            releaseWakeLock();
        } catch (Throwable ignored) {
        }
        try {
            abandonAudioFocus();
        } catch (Throwable ignored) {
        }
        try {
            if (mediaSession != null) {
                mediaSession.setActive(false);
                mediaSession.release();
                mediaSession = null;
            }
        } catch (Throwable ignored) {
        }
        isPlaying = false;
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        cancelNotification();
        try {
            stopSelf();
        } catch (Throwable ignored) {
        }
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) {
                // Bounded: if the web dies while isPlaying stays
                // true, an untimed lock drains the battery forever.
                // 4h per grant; the 15s reassert renews it while
                // playing (see reassertRunnable), so a >4h listening
                // session no longer loses the CPU at the 4h mark —
                // the old code only re-acquired on a play/state
                // command, and a song playing through the expiry
                // could stall in Doze with the card still up.
                wakeLock.acquire(4 * 60 * 60 * 1000L);
                wakeLockAcquiredAtMs = System.currentTimeMillis();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Renew the bounded wake lock before it expires (playing only). */
    private void renewWakeLockIfNeeded() {
        try {
            if (wakeLock == null) return;
            if (!wakeLock.isHeld()) {
                acquireWakeLock();
            } else if (System.currentTimeMillis() - wakeLockAcquiredAtMs
                    > 3 * 60 * 60 * 1000L) {
                // Re-grant a fresh 4h window well before expiry.
                // Release+acquire on the main thread; the gap is
                // sub-millisecond and the foreground service holds
                // the process regardless.
                wakeLock.release();
                wakeLock.acquire(4 * 60 * 60 * 1000L);
                wakeLockAcquiredAtMs = System.currentTimeMillis();
            }
        } catch (Throwable ignored) {
        }
    }

    private void persistCard() {
        try {
            getSharedPreferences(CARD_PREFS, MODE_PRIVATE).edit()
                    .putString(KEY_CARD_TITLE, currentTitle)
                    .putString(KEY_CARD_ARTIST, currentArtist)
                    .putString(KEY_CARD_ARTWORK, currentArtworkUrl)
                    .putLong(KEY_CARD_DURATION, currentDurationMs)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private void clearPersistedCard() {
        try {
            getSharedPreferences(CARD_PREFS, MODE_PRIVATE).edit().clear().apply();
        } catch (Throwable ignored) {
        }
    }

    /** Sticky-restart restore: rebuild session + paused card from
     *  the persisted track. False when nothing was persisted. */
    private boolean restorePersistedCard() {
        try {
            SharedPreferences prefs = getSharedPreferences(CARD_PREFS, MODE_PRIVATE);
            String title = prefs.getString(KEY_CARD_TITLE, null);
            if (title == null || title.isEmpty()) return false;
            currentTitle = title;
            String artist = prefs.getString(KEY_CARD_ARTIST, null);
            currentArtist = artist != null ? artist : "Playing";
            String artwork = prefs.getString(KEY_CARD_ARTWORK, null);
            currentArtworkUrl = artwork != null ? artwork : "";
            currentDurationMs = prefs.getLong(KEY_CARD_DURATION, 0);
            currentArtwork = null;
            artGeneration++;
            ensureSession();
            hasActiveCard = true;
            sRunning = true;
            isPlaying = false;
            sPlaying = false;
            if (mediaSession != null) mediaSession.setActive(true);
            setSessionMetadata();
            setSessionPlaybackState();
            startForegroundNow(buildNotification());
            DiagnosticsLog.log("NOTIFY",
                    "keepAlive restored paused card after restart — \"" + currentTitle + "\"");
            if (!currentArtworkUrl.isEmpty()) {
                fetchCoverAsync(currentArtworkUrl, artGeneration);
            }
            return true;
        } catch (Throwable t) {
            DiagnosticsLog.log("NOTIFY", "keepAlive card restore failed: " + t);
            hasActiveCard = false;
            return false;
        }
    }

    private void releaseWakeLock() {
        wakeLockAcquiredAtMs = 0;
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (RuntimeException ignored) {
                // Already released (reference counting is off, so this
                // should not happen — never crash the service over it).
            }
        }
    }

    // ------------------------------------------------------------------
    // MediaSession (v1.4) — the system media card + lock-screen controls.
    // ------------------------------------------------------------------

    private void ensureSession() {
        if (mediaSession != null) return;
        try {
            mediaSession = new MediaSessionCompat(this, "Flute");
            // Headphone/Bluetooth buttons (2026-12-16: lockscreen
            // worked, headphone buttons dead). Lockscreen uses the
            // notification PendingIntents; headphone buttons go to
            // the TOP media session — in YT mode the WebView/YT
            // iframe session (it owns audio focus) wins that spot
            // and its handlers are dead. Two defences: (1) an
            // explicit media-button receiver so a button targeted
            // at this session lands in FluteActionReceiver (same
            // handler as the lockscreen buttons), (2) periodic
            // re-assert while playing (see reassertRunnable) so
            // this session stays most-recent/top.
            try {
                Intent mb = new Intent(Intent.ACTION_MEDIA_BUTTON);
                mb.setClass(this, FluteActionReceiver.class);
                int mbFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // System fills in EXTRA_KEY_EVENT — must be mutable.
                    mbFlags |= PendingIntent.FLAG_MUTABLE;
                }
                mediaSession.setMediaButtonReceiver(
                        PendingIntent.getBroadcast(this, 7, mb, mbFlags));
            } catch (Throwable ignored) {
            }
            mediaSession.setCallback(new MediaSessionCompat.Callback() {
                @Override
                public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                    DiagnosticsLog.log("NOTIF", "keepalive session media button event");
                    return super.onMediaButtonEvent(mediaButtonIntent);
                }

                @Override
                public void onPlay() {
                    // Only toggle when we are actually paused — the web
                    // player owns the true state; a stray onPlay while
                    // already playing would pause the song.
                    DiagnosticsLog.log("NOTIF", "keepalive session play (headphone/system) " + DiagnosticsLog.clickSurface(KeepAliveService.this));
                    if (!isPlaying) sendSessionCommand("toggle");
                }

                @Override
                public void onPause() {
                    DiagnosticsLog.log("NOTIF", "keepalive session pause (headphone/system) " + DiagnosticsLog.clickSurface(KeepAliveService.this));
                    if (isPlaying) sendSessionCommand("toggle");
                }

                @Override
                public void onSkipToNext() {
                    DiagnosticsLog.log("NOTIF", "keepalive session next (headphone/system) " + DiagnosticsLog.clickSurface(KeepAliveService.this));
                    sendSessionCommand("next");
                }

                @Override
                public void onStop() {
                    // Bluetooth disconnect / system stop: pause the
                    // web player instead of the default no-op, which
                    // left audio playing with no session control.
                    DiagnosticsLog.log("NOTIF", "keepalive session stop (system) " + DiagnosticsLog.clickSurface(KeepAliveService.this));
                    if (isPlaying) sendSessionCommand("toggle");
                }

                @Override
                public void onSkipToPrevious() {
                    DiagnosticsLog.log("NOTIF", "keepalive session prev (headphone/system) " + DiagnosticsLog.clickSurface(KeepAliveService.this));
                    sendSessionCommand("prev");
                }
            });
            try {
                mediaSession.setSessionActivity(contentPendingIntent());
            } catch (Throwable ignored) {
            }
            mediaSession.setActive(true);
        } catch (Throwable e) {
            // No session: the notification still builds (plain fallback
            // in buildNotification), playback is unaffected.
            mediaSession = null;
        }
    }

    /** While YT/downloaded playback runs, re-assert this session
     *  as active + playing every 15s so headphone/Bluetooth media
     *  buttons keep targeting it instead of the WebView/YT iframe
     *  session (which owns audio focus in this mode and swallows
     *  buttons). Cheap: two binder calls, no notification repost. */
    private final Runnable reassertRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                if (hasActiveCard && isPlaying) {
                    // Wake-lock renewal must run even if session
                    // creation failed — otherwise that degraded
                    // path still loses the CPU at the 4h expiry.
                    if (mediaSession != null) {
                        mediaSession.setActive(true);
                        setSessionPlaybackState();
                    }
                    // 4h wake-lock grant must not expire mid-song.
                    renewWakeLockIfNeeded();
                    mainHandler.postDelayed(this, 15000);
                }
            } catch (Throwable ignored) {
            }
        }
    };

    private void startReassert() {
        try {
            mainHandler.removeCallbacks(reassertRunnable);
            mainHandler.postDelayed(reassertRunnable, 15000);
        } catch (Throwable ignored) {
        }
    }

    private void stopReassert() {
        try {
            mainHandler.removeCallbacks(reassertRunnable);
        } catch (Throwable ignored) {
        }
    }

    /** Pause/resume: session state + wake lock + focus + notification. */
    private void setPlaying(boolean playing) {
        try {
            isPlaying = playing;
            sPlaying = playing;
            setSessionPlaybackState();
            if (playing) {
                // Session creation can fail at ACTION_START; retry
                // here or the card stays session-less (no lockscreen
                // transport / headphone target) for the whole run.
                ensureSession();
                setSessionMetadata();
                setSessionPlaybackState();
                if (mediaSession != null) mediaSession.setActive(true);
                startReassert();
                requestAudioFocus();
                acquireWakeLock();
            } else {
                stopReassert();
                releaseWakeLock();
                abandonAudioFocus();
                // Long pause / sleep timer: the session must stay
                // ACTIVE (paused state) or the system drops it as
                // the headphone/Bluetooth target and the lockscreen
                // card loses its transport. The foreground service
                // + ongoing card stay up; no wake lock is held
                // while paused, so the CPU can sleep — a button
                // tap wakes the process through the PendingIntent /
                // session callback. No periodic re-assert while
                // paused: that would steal buttons back from
                // another app the user switched to.
                ensureSession();
                if (mediaSession != null) mediaSession.setActive(true);
                setSessionMetadata();
                setSessionPlaybackState();
            }
            refreshNotification();
        } catch (Throwable ignored) {
        }
    }

    private void setSessionMetadata() {
        if (mediaSession == null) return;
        try {
            MediaMetadataCompat.Builder b = new MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, currentArtist);
            if (currentDurationMs > 0) {
                b.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, currentDurationMs);
            }
            if (currentArtwork != null) {
                b.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, currentArtwork);
            }
            mediaSession.setMetadata(b.build());
        } catch (Throwable ignored) {
        }
    }

    private void setSessionPlaybackState() {
        if (mediaSession == null) return;
        try {
            int state = isPlaying
                    ? PlaybackStateCompat.STATE_PLAYING
                    : PlaybackStateCompat.STATE_PAUSED;
            long actions = PlaybackStateCompat.ACTION_PLAY
                    | PlaybackStateCompat.ACTION_PAUSE
                    | PlaybackStateCompat.ACTION_PLAY_PAUSE
                    | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                    | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS;
            mediaSession.setPlaybackState(new PlaybackStateCompat.Builder()
                    .setActions(actions)
                    .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN,
                            isPlaying ? 1.0f : 0.0f)
                    .build());
        } catch (Throwable ignored) {
        }
    }

    /** Route a session callback into the web player. Same path as the
     *  notification buttons (FluteActionReceiver → MainActivity →
     *  window.__fluteNativeCommand). If the activity is gone the
     *  command is dropped — same as today. */
    private void sendSessionCommand(String command) {
        try {
            MainActivity activity = MainActivity.getCurrent();
            if (activity != null) {
                activity.onNotificationAction(command);
            } else {
                // Audit fix (item 20): activity dead — queue the
                // command and relaunch instead of dropping the tap.
                FlutePlaybackService.queueWebCommandAndRelaunch(
                        getApplicationContext(), command);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Download the cover on a background thread; the notification and
     *  the session metadata pick it up when it arrives. A slow download
     *  for an old track never overwrites the new track (generation). */
    private void fetchCoverAsync(final String artworkUrl, final int generation) {
        if (artworkUrl == null || artworkUrl.isEmpty()) return;
        if (artExecutor.isShutdown()) return;
        try {
        artExecutor.execute(() -> {
            Bitmap bitmap = null;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(artworkUrl).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", "Flute/1.4");
                if (conn.getResponseCode() == 200) {
                    // Bounded read + sampled decode: decodeStream on
                    // an unbounded response could OOM the process on
                    // a huge/malicious image before the 512px cap
                    // below ever ran.
                    InputStream in = conn.getInputStream();
                    try {
                        java.io.ByteArrayOutputStream bos =
                                new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[16 * 1024];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            bos.write(buf, 0, n);
                            if (bos.size() > 3 * 1024 * 1024) break;
                        }
                        // Data-usage (2027-01-02 audit): ye cover
                        // bytes pehle gin-ti me aate hi nahi the
                        // (EngagementNotifications gin-ta tha, ye
                        // nahi) — Baaki/unknown me girte the.
                        // Oversized/decode-fail par bhi bytes
                        // asal me aaye hain, isliye size check
                        // se pehle gin do. Design/behaviour
                        // bilkul waisa hi.
                        FluteDataUsage.noteArtworkBytes(bos.size());
                        if (bos.size() <= 3 * 1024 * 1024) {
                            byte[] bytes = bos.toByteArray();
                            BitmapFactory.Options bounds =
                                    new BitmapFactory.Options();
                            bounds.inJustDecodeBounds = true;
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                            BitmapFactory.Options opts =
                                    new BitmapFactory.Options();
                            int sample = 1;
                            while (bounds.outWidth / (sample * 2) >= MAX_ART_PX
                                    && bounds.outHeight / (sample * 2) >= MAX_ART_PX) {
                                sample *= 2;
                            }
                            opts.inSampleSize = sample;
                            bitmap = BitmapFactory.decodeByteArray(
                                    bytes, 0, bytes.length, opts);
                        }
                    } finally {
                        try { in.close(); } catch (Exception ignored) {}
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            if (bitmap == null) return;
            // Cap at 512px so the notification + session stay light.
            try {
                int w = bitmap.getWidth(), h = bitmap.getHeight();
                if (w > MAX_ART_PX || h > MAX_ART_PX) {
                    float scale = Math.min((float) MAX_ART_PX / w, (float) MAX_ART_PX / h);
                    Bitmap scaled = Bitmap.createScaledBitmap(bitmap,
                            Math.max(1, Math.round(w * scale)),
                            Math.max(1, Math.round(h * scale)), true);
                    if (scaled != bitmap) bitmap.recycle();
                    bitmap = scaled;
                }
            } catch (Throwable ignored) {
            }
            final Bitmap art = bitmap;
            mainHandler.post(() -> {
                try {
                    if (generation != artGeneration) return; // stale track
                    currentArtwork = art;
                    setSessionMetadata();
                    refreshNotification();
                } catch (Throwable ignored) {
                }
            });
        });
        } catch (Throwable ignored) {
            // Executor shut down between the check and execute
            // (service destroying) — no cover, never a crash.
        }
    }

    private void refreshNotification() {
        if (!hasActiveCard) return; // item 19: never post a zombie card
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification());
            DiagnosticsLog.log("NOTIFY", "media card updated (" + (isPlaying ? "PLAYING" : "paused") + ") — silent channel " + CHANNEL_ID);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Audio focus (v1.4, fixed v1.7.2) — the WebView's YT iframe plays
    // the audio, but the service owns the lifecycle: gain focus on
    // play, give it up on pause/stop, and pause the web player when
    // another app takes it.
    //
    // v1.7.2: ONLY a real AUDIOFOCUS_LOSS pauses. The old code also
    // paused on LOSS_TRANSIENT — and a notification chime (our own
    // IMPORTANCE_DEFAULT channel, now replaced by the silent channel)
    // is exactly a transient loss, so the song stopped ~1s in. A
    // transient loss or a duck request is now logged and ignored;
    // posting/updating the notification never pauses anything.
    // ------------------------------------------------------------------

    private final AudioManager.OnAudioFocusChangeListener focusListener =
            new AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int focusChange) {
                    try {
                        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                            if (FlutePlaybackService.isParallelPlay(
                                    KeepAliveService.this)) {
                                // Parallel Play: another app took
                                // focus on purpose — both keep
                                // playing, never pause for it.
                                DiagnosticsLog.log("FOCUS", "LOSS — ignored, parallel play ON");
                            } else {
                                DiagnosticsLog.log("FOCUS", "LOSS — pausing web player");
                                if (isPlaying) sendSessionCommand("toggle");
                            }
                        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            DiagnosticsLog.log("FOCUS", "LOSS_TRANSIENT — ignored, no pause (v1.7.2)");
                        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                            DiagnosticsLog.log("FOCUS", "CAN_DUCK — ignored, no pause (v1.7.2)");
                        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
                            DiagnosticsLog.log("FOCUS", "GAIN — not auto-resuming");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };

    private void requestAudioFocus() {
        // v1.7.3: NEVER request focus while the YT/WebView engine is
        // playing. The WebView manages its own audio focus; when this
        // service requested AUDIOFOCUS_GAIN ~1ms after YT PLAYING
        // started, Android sent FOCUS LOSS to the WebView and YT
        // paused the song ~1s in (Diagnostics log 2026-12-05
        // 12:12:57). Only request focus when ExoPlayer (NewPipe
        // native playback) actually started — the WebView is not the
        // engine then, and Media3 already manages focus for the
        // native path. In practice keepAliveStart only runs for the
        // YT engine (the bridge logs it as "(YT engine)"), so this
        // gate normally skips the request; it keeps the call safe if
        // any path ever starts KeepAlive while native is playing.
        // The web's YT fallback calls FluteNative.stop() before
        // loading the iframe, so sNativePlaying is already false by
        // the time keepAliveStart runs.
        if (FlutePlaybackService.isParallelPlay(this)) {
            // Parallel Play: requesting focus would pause the
            // other app (YouTube/browser) — never ask.
            DiagnosticsLog.log("FOCUS", "requestAudioFocus skipped — parallel play ON");
            return;
        }
        if (!FlutePlaybackService.isNativePlaying()) {
            DiagnosticsLog.log("FOCUS", "requestAudioFocus skipped — YT/WebView engine owns audio focus (v1.7.3)");
            return;
        }
        if (audioManager == null || hasAudioFocus || audioFocusRequested) return;
        audioFocusRequested = true;
        try {
            int result;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
                result = audioManager.requestAudioFocus(audioFocusRequest);
            } else {
                @SuppressWarnings("deprecation")
                int r = audioManager.requestAudioFocus(focusListener,
                        AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
                result = r;
            }
            hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            DiagnosticsLog.log("FOCUS", "requestAudioFocus → " + (hasAudioFocus ? "GRANTED" : "DENIED"));
        } catch (Throwable ignored) {
            hasAudioFocus = false;
            audioFocusRequested = false;
        }
    }

    /** Parallel Play turned ON while this service holds focus:
     *  give it up so nothing we hold can pause another app.
     *  No-op when the service is not running (never starts it). */
    public static void abandonFocusIfRunning() {
        KeepAliveService s = sInstance;
        if (s != null) {
            try { s.abandonAudioFocus(); } catch (Throwable ignored) {}
        }
    }

    private void abandonAudioFocus() {
        if (audioManager == null || (!hasAudioFocus && !audioFocusRequested)) return;
        DiagnosticsLog.log("FOCUS", "abandonAudioFocus");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
                audioManager.abandonAudioFocusRequest(audioFocusRequest);
            } else {
                @SuppressWarnings("deprecation")
                int ignored = audioManager.abandonAudioFocus(focusListener);
            }
        } catch (Throwable ignored) {
        } finally {
            hasAudioFocus = false;
            audioFocusRequested = false;
            audioFocusRequest = null;
        }
    }

    // ------------------------------------------------------------------
    // Notification — MediaStyle when a session exists, minimal fallback.
    // v1.7.2: every playback notification goes through the SILENT
    // channel (IMPORTANCE_LOW, no sound, no vibration, no badge).
    // A channel's sound is fixed at creation, so the old
    // IMPORTANCE_DEFAULT id is abandoned, never reused.
    // ------------------------------------------------------------------

    /** Create the silent playback channel if it does not exist yet. */
    private static boolean channelStateLogged;

    private static void ensureSilentChannel(NotificationManager nm) {
        if (nm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            // Audit: this runs on EVERY card build. Creating the
            // channel + deleting the old one each time was two
            // binder calls per update for nothing; only create when
            // missing (also restores it if the user deleted it in
            // Settings, which a cached "ensured" flag would miss).
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, "Flute playback", NotificationManager.IMPORTANCE_DEFAULT);
                channel.setDescription("Shows while Flute is playing — silent, no sound or vibration");
                channel.setSound(null, null);
                channel.enableVibration(false);
                channel.setShowBadge(false);
                channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(channel);
                try {
                    nm.deleteNotificationChannel(OLD_CHANNEL_ID);
                } catch (Throwable ignored) {
                }
            }
            // Audit: log the effective channel state once, like the
            // native provider — a user/OEM-lowered importance is
            // otherwise invisible in diagnostics (lockscreen card
            // missing with no clue in the log).
            if (!channelStateLogged) {
                channelStateLogged = true;
                NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
                DiagnosticsLog.log("NOTIFY", "keepalive channel " + CHANNEL_ID
                        + " importance=" + (ch != null ? ch.getImportance() : -1)
                        + " lockscreenVisibility="
                        + (ch != null ? ch.getLockscreenVisibility() : -999)
                        + " notificationsEnabled=" + nm.areNotificationsEnabled());
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification() {
        try {
            return buildMediaNotification();
        } catch (Throwable e) {
            // Throwable, not Exception — see onStartCommand: Errors such
            // as NoSuchMethodError must fall back, never crash the app.
            // Minimal fallback: icon + title only. A notification build
            // must never be the thing that crashes the app mid-song.
            return buildMinimalNotification(currentTitle);
        }
    }

    private Notification buildMinimalNotification(String title) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                NotificationManager nm = getSystemService(NotificationManager.class);
                ensureSilentChannel(nm);
            } catch (Exception ignored) {
                // Channel creation failed; the Builder below still works
                // on most devices, and the outer catch handles the rest.
            }
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setSmallIcon(FluteNotificationIcon.SMALL_ICON)
                .setLargeIcon(FluteNotificationIcon.coverPlaceholder())
                .setContentTitle(title)
                // Audit: placeholder card tap did nothing.
                .setContentIntent(contentPendingIntent())
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .build();
    }

    /**
     * The real media notification (v1.4): MediaStyle linked to the
     * session token is what makes Android promote this out of
     * "Alerting notifications" into the top Media Player card, with the
     * album art, icon buttons and the Bluetooth output switcher.
     */
    private Notification buildMediaNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ensureSilentChannel(nm);
        }
        NotificationCompat.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new NotificationCompat.Builder(this, CHANNEL_ID);
        } else {
            b = new NotificationCompat.Builder(this);
        }
        b.setSmallIcon(FluteNotificationIcon.SMALL_ICON)
                .setContentTitle(currentTitle)
                .setContentText(currentArtist)
                .setContentIntent(contentPendingIntent())
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setSilent(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true) // never-off while app runs
                .setOnlyAlertOnce(true)
                .setDeleteIntent(deletePendingIntent());
        // Song photo wins; dark placeholder when no artwork,
        // never the app logo (2026-12-23).
        b.setLargeIcon(currentArtwork != null
                ? currentArtwork
                : FluteNotificationIcon.coverPlaceholder());
        // Icon actions: add-to-liked / previous / play-or-pause / next.
        b.addAction(new NotificationCompat.Action.Builder(
                FlutePlaybackService.isNotificationHeartRed()
                        ? R.drawable.ic_heart : R.drawable.ic_heart_outline,
                "Add to Liked Songs",
                actionIntent(FluteActionReceiver.ACTION_ADD)).build());
        b.addAction(new NotificationCompat.Action.Builder(
                R.drawable.ic_skip_previous, "Previous",
                actionIntent(FluteActionReceiver.ACTION_PREV)).build());
        b.addAction(new NotificationCompat.Action.Builder(
                isPlaying ? R.drawable.ic_pause : R.drawable.ic_play,
                "Play / Pause",
                actionIntent(FluteActionReceiver.ACTION_TOGGLE)).build());
        b.addAction(new NotificationCompat.Action.Builder(
                R.drawable.ic_skip_next, "Next",
                actionIntent(FluteActionReceiver.ACTION_NEXT)).build());
        if (mediaSession != null) {
            b.setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(mediaSession.getSessionToken())
                    .setShowActionsInCompactView(1, 2, 3));
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Show the notification at once instead of after the system's
            // 10-second foreground-service grace delay. This method exists
            // only from API 31 (Android 12) — the old guard used Q (29)
            // and crashed Android 11 with NoSuchMethodError the instant
            // a song started (v1.2 crash, 2026-12-04). Kept on the
            // compat builder with the corrected S guard.
            b.setForegroundServiceBehavior(
                    NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    private PendingIntent contentPendingIntent() {
        Intent openApp = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("flute_open_from", "notification-card");
        return PendingIntent.getActivity(this, 0, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Swiping the card: soft stop — pause-and-keep, card re-posts. */
    private PendingIntent deletePendingIntent() {
        Intent stop = new Intent(this, KeepAliveService.class).setAction(ACTION_STOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | PendingIntent.FLAG_IMMUTABLE;
        // Audit: plain getService can hit background-start
        // restrictions when the card is swiped with the app
        // backgrounded; onStartCommand goes foreground first, so
        // the foreground-service PendingIntent is the safe form.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return PendingIntent.getForegroundService(this, 0, stop, flags);
        }
        return PendingIntent.getService(this, 0, stop, flags);
    }

    private PendingIntent actionIntent(String action) {
        Intent i = new Intent(this, FluteActionReceiver.class).setAction(action);
        return PendingIntent.getBroadcast(this, action.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
