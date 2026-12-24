package com.flute.music;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

/**
 * Broadcast notifications (owner -> all Flute users, 2026-12-17).
 * One helper for both delivery paths: the Firestore listener in
 * the WebView (FluteBridge.showBroadcastNotification, app alive)
 * and FCM topic flute_all (FluteMessagingService, app killed).
 * Separate channel from the unified media card
 * (flute_media_playback_v2) — media notification design, buttons and
 * channels are untouched. Tap opens Flute.
 */
final class BroadcastNotifications {

    static final String CHANNEL_ID = "flute_broadcast_v1";
    static final String TOPIC = "flute_all";

    private BroadcastNotifications() {}

    /**
     * Create the announcements channel up front (FluteApplication).
     * The manifest points FCM's default_notification_channel_id at
     * this channel, but FCM only honours that if the channel already
     * exists when a killed-app notification lands — otherwise it
     * falls back to FCM's own "Miscellaneous" channel, which the
     * user cannot control from Flute's announcement toggle.
     */
    static void ensureChannel(Context ctx) {
        try {
            if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel existing = nm.getNotificationChannel(CHANNEL_ID);
            if (existing != null) {
                // Sound/importance pehli baar freeze — user ki
                // setting code se nahi badli jati, sirf sach log.
                if (existing.getSound() == null
                        || existing.getImportance()
                                < NotificationManager.IMPORTANCE_DEFAULT) {
                    DiagnosticsLog.log("BROADCAST", "channel sound/importance"
                            + " phone par band/low hai (sound="
                            + existing.getSound() + " importance="
                            + existing.getImportance() + ") — Settings >"
                            + " Apps > Flute > Notifications > Flute"
                            + " announcements me sound on karo");
                }
                return;
            }
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Flute announcements",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("Updates and announcements from Flute");
            // Sound sahi (2026-12-24): explicit default sound +
            // vibration, ENGAGE channel jaisa hi. Media card
            // alag channel par silent rehta hai.
            ch.setSound(RingtoneManager.getDefaultUri(
                            RingtoneManager.TYPE_NOTIFICATION),
                    new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build());
            ch.enableVibration(true);
            nm.createNotificationChannel(ch);
        } catch (Throwable e) {
            // Audit 2026-12-22: channel fail chup tha — notification
            // gayab hota aur log me wajah nahi dikhti thi.
            try { DiagnosticsLog.log("BROADCAST", "channel create failed: " + e); } catch (Throwable ignored) {}
        }
    }

    static void show(Context ctx, String title, String body) {
        try {
            if (ctx == null) return;
            String t = (title == null || title.trim().isEmpty()) ? "Flute" : title.trim();
            String b = body == null ? "" : body.trim();
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            ensureChannel(ctx);
            // Honest diagnostics: notify() silently no-ops when the
            // user denied POST_NOTIFICATIONS or turned the channel
            // off — log that instead of a fake "notification shown".
            if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
                DiagnosticsLog.log("BROADCAST",
                        "notification NOT shown (notifications off for Flute): \"" + t + "\"");
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
                if (ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                    DiagnosticsLog.log("BROADCAST",
                            "notification NOT shown (announcements channel off): \"" + t + "\"");
                    return;
                }
            }
            Intent open = new Intent(ctx, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(
                    ctx, 9101, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            // Aura-style icon (2026-12-22): small + large both the
            // Flute icon. Delivery/timing untouched.
            NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(FluteNotificationIcon.SMALL_ICON)
                    .setLargeIcon(FluteNotificationIcon.largeIcon(ctx))
                    .setContentTitle(t)
                    .setContentText(b)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(b))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    // Pre-Oreo: bina defaults silent. Oreo+ par
                    // channel sound chalti hai, double nahi.
                    // onlyAlertOnce: wahi broadcast dobara deliver
                    // ho to card replace ho, sound dobara na baje.
                    .setDefaults(NotificationCompat.DEFAULT_SOUND
                            | NotificationCompat.DEFAULT_VIBRATE)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT);
            // Stable id per message so a re-delivery replaces, not
            // stacks. Wide range: % 500 collided different broadcasts
            // into each other (unread one silently replaced) far too
            // often; media card id 1001 stays far away either way.
            // Hunt 2026-12-23: widened from %100000 — the old range
            // also overlapped engagement ids (200000+) never, but
            // two different broadcasts collided far too easily and
            // the unread one was silently replaced. 4M range in a
            // band clear of media (1001) and engagement (200k-1.25M).
            int id = 2_000_000 + ((t + "|" + b).hashCode() & 0x3FFFFF);
            nm.notify(id, builder.build());
            DiagnosticsLog.log("BROADCAST", "notification shown: \"" + t + "\"");
        } catch (Throwable e) {
            try {
                DiagnosticsLog.log("BROADCAST", "notification failed: " + e);
            } catch (Throwable ignored) {}
        }
    }
}
