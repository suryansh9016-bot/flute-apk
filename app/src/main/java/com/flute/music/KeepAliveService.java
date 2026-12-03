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

import androidx.annotation.Nullable;

/**
 * Plain foreground service for downloaded songs. Those play in the WebView
 * (ExoPlayer cannot read IndexedDB blob: URLs), so this service's only job
 * is to keep the process in the foreground — with a notification that has
 * working Prev / Play-Pause / Next buttons — while the WebView audio plays.
 * It never plays audio itself.
 */
public class KeepAliveService extends Service {

    public static final String ACTION_START = "com.flute.music.KEEP_ALIVE_START";
    public static final String ACTION_STOP = "com.flute.music.KEEP_ALIVE_STOP";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";

    private static final String CHANNEL_ID = "flute_playback";
    private static final int NOTIFICATION_ID = 2;

    public static void start(Context ctx, String title, String artist) {
        Intent i = new Intent(ctx, KeepAliveService.class).setAction(ACTION_START);
        i.putExtra(EXTRA_TITLE, title);
        i.putExtra(EXTRA_ARTIST, artist);
        ctx.startService(i);
    }

    public static void stop(Context ctx) {
        ctx.startService(new Intent(ctx, KeepAliveService.class).setAction(ACTION_STOP));
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_START.equals(intent.getAction())) {
            String title = intent.getStringExtra(EXTRA_TITLE);
            String artist = intent.getStringExtra(EXTRA_ARTIST);
            Notification notification = buildNotification(
                    title != null ? title : "Flute",
                    artist != null ? artist : "Playing offline");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification(String title, String artist) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Flute playback", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Shows while Flute is playing a downloaded song");
            nm.createNotificationChannel(channel);
        }
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setSmallIcon(R.drawable.ic_note)
                .setContentTitle(title)
                .setContentText(artist)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_previous, "Previous",
                        actionIntent(FluteActionReceiver.ACTION_PREV))
                .addAction(android.R.drawable.ic_media_pause, "Play / Pause",
                        actionIntent(FluteActionReceiver.ACTION_TOGGLE))
                .addAction(android.R.drawable.ic_media_next, "Next",
                        actionIntent(FluteActionReceiver.ACTION_NEXT))
                .build();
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
