package com.flute.music;

import androidx.annotation.NonNull;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

/**
 * FCM receiver for broadcast notifications (2026-12-17). The owner
 * sends to topic "flute_all" from Firebase console -> Cloud
 * Messaging (or any FCM sender with the project service account);
 * this service shows it even when the app was killed — the path
 * the Firestore/WebView listener cannot cover.
 *
 * Setup still needed in Firebase console (honest list, also in
 * the release checklist): register Android app com.flute.music in
 * project chaturanga-e90de, download google-services.json into
 * app/, apply the google-services Gradle plugin. Until then
 * FluteApplication initialises Firebase manually with the web
 * config values, fully guarded — if that init is rejected, FCM
 * simply stays off and playback is unaffected.
 */
public class FluteMessagingService extends FirebaseMessagingService {

    @Override
    public void onMessageReceived(@NonNull RemoteMessage message) {
        try {
            String title = null;
            String body = null;
            if (message.getNotification() != null) {
                title = message.getNotification().getTitle();
                body = message.getNotification().getBody();
            }
            if (title == null) title = message.getData().get("title");
            if (body == null) body = message.getData().get("body");
            DiagnosticsLog.log("BROADCAST", "FCM received from=" + message.getFrom());
            // A data message with no title/body is not an announcement
            // (silent/sync payload) — never post a blank "Flute"
            // notification for it.
            if ((title == null || title.trim().isEmpty())
                    && (body == null || body.trim().isEmpty())) {
                DiagnosticsLog.log("BROADCAST", "FCM data message with no title/body — no notification");
                return;
            }
            BroadcastNotifications.show(this, title, body);
        } catch (Throwable e) {
            try {
                DiagnosticsLog.log("BROADCAST", "FCM handling failed: " + e);
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onNewToken(@NonNull String token) {
        // Topic delivery needs no token bookkeeping; log only so
        // diagnostics can prove FCM registered on this phone.
        try {
            DiagnosticsLog.log("BROADCAST", "FCM token refreshed (topic "
                    + BroadcastNotifications.TOPIC + ")");
        } catch (Throwable ignored) {}
    }
}
