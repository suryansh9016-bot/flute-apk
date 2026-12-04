package com.flute.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.annotation.Nullable;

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
 * Two Android 13+ gotchas this service used to hit (both fixed here):
 *  - Without the POST_NOTIFICATIONS runtime permission the foreground
 *    service still runs, but its notification is silently suppressed
 *    from the drawer (visible only in the system's Task Manager).
 *    MainActivity requests the permission; see AndroidManifest.xml.
 *  - A foreground service alone does NOT keep the CPU awake. Without
 *    the wake lock below, Doze sleeps the CPU on lock and the WebView
 *    audio stops even though the process is alive.
 */
public class KeepAliveService extends Service {

    public static final String ACTION_START = "com.flute.music.KEEP_ALIVE_START";
    public static final String ACTION_STOP = "com.flute.music.KEEP_ALIVE_STOP";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";

    // New channel id (was "flute_playback"): a channel's importance is
    // fixed at creation, so the old IMPORTANCE_LOW channel could never be
    // raised for existing installs. A fresh id gets IMPORTANCE_DEFAULT.
    private static final String CHANNEL_ID = "flute_playback_media";
    private static final int NOTIFICATION_ID = 2;

    private PowerManager.WakeLock wakeLock;

    public static void start(Context ctx, String title, String artist) {
        Intent i = new Intent(ctx, KeepAliveService.class).setAction(ACTION_START);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_ARTIST, artist);
        startAsForeground(ctx, i);
    }

    public static void stop(Context ctx) {
        startAsForeground(ctx,
                new Intent(ctx, KeepAliveService.class).setAction(ACTION_STOP));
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
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            // Crash audit (2026-12-04): the STOP branch was the one part
            // of onStartCommand without a guard — stopForeground/stopSelf
            // must never be the thing that kills the app.
            try {
                releaseWakeLock();
                stopForeground(true);
                stopSelf();
            } catch (Exception ignored) {
            }
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_START.equals(intent.getAction())) {
            // Crash fix (2026-12-04): ANY throw in a service kills the
            // whole app process. A failed foreground start must degrade
            // to "no notification, audio may stop on lock" — never to a
            // crash that kicks the user out of the app mid-song.
            try {
                String title = intent.getStringExtra(EXTRA_TITLE);
                String artist = intent.getStringExtra(EXTRA_ARTIST);
                Notification notification = buildNotification(
                        title != null ? title : "Flute",
                        artist != null ? artist : "Playing");
                // Hold the CPU awake while audio plays: a foreground
                // service alone keeps the process alive but does NOT stop
                // Doze from sleeping the CPU, which is what killed
                // WebView audio on lock.
                if (wakeLock != null && !wakeLock.isHeld()) {
                    wakeLock.acquire();
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIFICATION_ID, notification);
                }
            } catch (Throwable e) {
                // Catch Throwable, not just Exception: a missing-method
                // error (NoSuchMethodError — an Error, not an Exception)
                // is exactly what killed the app on Android 11, and an
                // Exception-only catch lets it escape and kill the process.
                releaseWakeLock();
                stopForeground(true);
                stopSelf();
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        super.onDestroy();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (RuntimeException ignored) {
                // Already released (reference counting is off, so this
                // should not happen — never crash the service over it).
            }
        }
    }

    private Notification buildNotification(String title, String artist) {
        try {
            return buildFullNotification(title, artist);
        } catch (Throwable e) {
            // Throwable, not Exception — see onStartCommand: Errors such
            // as NoSuchMethodError must fall back, never crash the app.
            // Minimal fallback: icon + title only. A notification build
            // must never be the thing that crashes the app mid-song.
            return buildMinimalNotification(title);
        }
    }

    private Notification buildMinimalNotification(String title) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null) {
                    nm.createNotificationChannel(new NotificationChannel(
                            CHANNEL_ID, "Flute playback",
                            NotificationManager.IMPORTANCE_DEFAULT));
                }
            } catch (Exception ignored) {
                // Channel creation failed; the Builder below still works
                // on most devices, and the outer catch handles the rest.
            }
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setSmallIcon(R.drawable.ic_note)
                .setContentTitle(title)
                .setOngoing(true)
                .build();
    }

    private Notification buildFullNotification(String title, String artist) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Flute playback", NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription("Shows while Flute is playing");
            nm.createNotificationChannel(channel);
        }
        Intent openApp = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_note)
                .setContentTitle(title)
                .setContentText(artist)
                .setContentIntent(contentIntent)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_media_previous, "Previous",
                        actionIntent(FluteActionReceiver.ACTION_PREV))
                .addAction(android.R.drawable.ic_media_pause, "Play / Pause",
                        actionIntent(FluteActionReceiver.ACTION_TOGGLE))
                .addAction(android.R.drawable.ic_media_next, "Next",
                        actionIntent(FluteActionReceiver.ACTION_NEXT));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Show the notification at once instead of after the system's
            // 10-second foreground-service grace delay. This method exists
            // only from API 31 (Android 12) — the old guard used Q (29)
            // and crashed Android 11 with NoSuchMethodError the instant
            // a song started (v1.2 crash, 2026-12-04).
            b.setForegroundServiceBehavior(
                    Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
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
