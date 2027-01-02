package com.flute.music;

import android.app.Application;
import android.content.ComponentCallbacks2;

import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import com.google.firebase.messaging.FirebaseMessaging;

/**
 * App entry — ONLY job is guarded Firebase/FCM init for broadcast
 * notifications (2026-12-17). Everything is try/catch: if Firebase
 * init or topic subscription fails for any reason, the app must
 * still open and play exactly as before. Playback, notification
 * card and session code do not depend on this class.
 *
 * No google-services.json in the repo yet, so Firebase is
 * initialised manually with the same public config the web app
 * ships (project chaturanga-e90de). When the Android app is
 * registered in Firebase console and google-services.json +
 * plugin land, the default init runs first and this manual init
 * is skipped (getApps() check).
 */
public class FluteApplication extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        // Crash catcher FIRST, at process level: cold starts that
        // never create MainActivity (FCM wake, media-button
        // resumption, playback service) previously had no handler,
        // so those crashes left no report for Diagnostics -> Crash.
        // Guarded/idempotent in MainActivity; MainActivity's own
        // call becomes a no-op. Never throws.
        MainActivity.installCrashCatcher(this);
        // Data audit (2026-12-24): session data-usage baseline
        // process start par hi pakdo (TrafficStats delta), aur
        // visitor-session persist + resolver format-prefer ko
        // app context do. Teeno guarded/idempotent, koi network
        // ya playback kaam yahan nahi hota.
        try { FluteDataUsage.init(this); } catch (Throwable ignored) {}
        try { InnerTubeClient.initContext(this); } catch (Throwable ignored) {}
        try { FluteStreamResolver.initContext(this); } catch (Throwable ignored) {}
        // Announcements channel must exist before any killed-app
        // FCM notification lands (manifest default channel id).
        BroadcastNotifications.ensureChannel(this);
        // Night hunt 2026-12-20: retire stale media channels from
        // older builds. KeepAliveService (flute_media_silent_v3/v2)
        // is dormant/not declared since the unified card, and
        // Media3's default channel is superseded by
        // flute_media_playback_v2 — but all three lingered in
        // system Settings on upgraded phones (the provider only
        // deleted the Media3 default in the same breath as first
        // creating v2), where toggling a dead channel looks like
        // it should affect the card and does nothing. Deleting is
        // safe: nothing posts to these ids any more, and a rollback
        // build recreates its channel on first use.
        // Lightweight startup (2026-12-24): purane channel
        // delete + FCM topic subscribe har process start par
        // hota tha (FCM wake / media-button resume samet).
        // Dono ek baar per app version kaafi hain — prefs
        // stamp versionCode se, update par dobara chalega.
        boolean firstStartThisVersion = false;
        try {
            android.content.SharedPreferences bootPrefs =
                    getSharedPreferences("flute_boot",
                            MODE_PRIVATE);
            if (bootPrefs.getInt("boot_version_code", -1)
                    != BuildConfig.VERSION_CODE) {
                firstStartThisVersion = true;
                bootPrefs.edit().putInt("boot_version_code",
                        BuildConfig.VERSION_CODE).apply();
            }
        } catch (Throwable ignored) {
            firstStartThisVersion = true;
        }
        try {
            if (firstStartThisVersion
                    && android.os.Build.VERSION.SDK_INT
                    >= android.os.Build.VERSION_CODES.O) {
                android.app.NotificationManager nm =
                        (android.app.NotificationManager) getSystemService(
                                NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.deleteNotificationChannel("flute_media_silent_v3");
                    nm.deleteNotificationChannel("flute_media_silent_v2");
                    nm.deleteNotificationChannel(
                            androidx.media3.session
                                    .DefaultMediaNotificationProvider
                                    .DEFAULT_CHANNEL_ID);
                }
            }
        } catch (Throwable ignored) {
        }
        // Engagement reminders: channel up front + re-arm any stored
        // alarms (covers update/reinstall paths BOOT_COMPLETED
        // misses). Guarded inside; never blocks app start.
        EngagementNotifications.ensureChannel(this);
        EngagementNotifications.rearm(this);
        try {
            if (FirebaseApp.getApps(this).isEmpty()) {
                FirebaseOptions options = new FirebaseOptions.Builder()
                        .setApiKey("AIzaSyB2A585KIUqbBT8T3bNXsgVNKLxPin4_jQ")
                        .setApplicationId("1:819876383529:web:811ee9bc954d96decc8538")
                        .setProjectId("chaturanga-e90de")
                        .setGcmSenderId("819876383529")
                        .setStorageBucket("chaturanga-e90de.firebasestorage.app")
                        .build();
                FirebaseApp.initializeApp(this, options);
            }
            // Topic subscribe safal ho tabhi stamp — fail par
            // agla start dobara try karega (purana behaviour),
            // safal ke baad har start ka network kaam band.
            final android.content.SharedPreferences topicPrefs =
                    getSharedPreferences("flute_boot", MODE_PRIVATE);
            if (topicPrefs.getInt("topic_version_code", -1)
                    == BuildConfig.VERSION_CODE) {
                return;
            }
            FirebaseMessaging.getInstance()
                    .subscribeToTopic(BroadcastNotifications.TOPIC)
                    .addOnCompleteListener(task -> {
                        try {
                            if (task.isSuccessful()) {
                                topicPrefs.edit().putInt(
                                        "topic_version_code",
                                        BuildConfig.VERSION_CODE)
                                        .apply();
                            }
                            DiagnosticsLog.log("BROADCAST", task.isSuccessful()
                                    ? "FCM subscribed to topic " + BroadcastNotifications.TOPIC
                                    : "FCM topic subscribe failed: " + task.getException());
                        } catch (Throwable ignored) {}
                    });
        } catch (Throwable e) {
            try {
                DiagnosticsLog.log("BROADCAST", "Firebase init failed (broadcast off, app unaffected): " + e);
            } catch (Throwable ignored) {}
        }
    }

    /** Artist-page native data cache (FluteArtistNative) is
     *  memory-only display data — drop it under pressure, at
     *  the same RUNNING_LOW bar the playback service uses for
     *  its alternate/WebView caches. Application-level because
     *  the artist page runs whether or not playback ever
     *  started. The iTunes cooldown inside is deliberately
     *  kept (rate-limit state, not cache). */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            return;
        }
        try {
            FluteArtistNative.clearCaches();
        } catch (Throwable ignored) {
        }
        // Lightweight trim (2026-12-24, user: RAM bojh kam
        // taaki phone app mare hi na): sirf rebuildable cache
        // — resolver alternate stash, notification icon
        // bitmap (~1MB har ek), WebView RAM cache. Disk
        // cache/localStorage/queue/bajta gaana/card art
        // bilkul chhue nahi.
        try {
            DiagnosticsLog.log("STATE", "app onTrimMemory level="
                    + level + " — rebuildable cache saaf, "
                    + "gaana/card/queue untouched");
            FluteStreamResolver.dropAlternateStash();
            FluteNotificationIcon.dropCachedBitmapsForTrim();
            MainActivity a = MainActivity.getCurrent();
            if (a != null) a.dropWebViewCacheForTrim(level);
        } catch (Throwable ignored) {
        }
    }
}
