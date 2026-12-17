package com.flute.music;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Engagement notification alarms + boot re-arm (2026-12-17).
 * Exported only because BOOT_COMPLETED is a system broadcast;
 * the fire action is sent by explicit-component PendingIntent
 * from EngagementNotifications, and a forged fire intent can at
 * worst trigger the guardrail check for a stored plan id — it
 * cannot create a notification that was not already planned.
 * This is NOT a media button receiver — MEDIA_BUTTON count
 * stays exactly 1 (see AndroidManifest warning).
 */
public class EngagementAlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                    || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                DiagnosticsLog.log("ENGAGE", "boot/update — re-arming alarms");
                EngagementNotifications.rearm(context);
            } else if (EngagementNotifications.ACTION_FIRE.equals(action)) {
                EngagementNotifications.onAlarm(
                        context, intent.getStringExtra(EngagementNotifications.EXTRA_ID));
            }
        } catch (Throwable e) {
            try {
                DiagnosticsLog.log("ENGAGE", "receiver failed: " + e);
            } catch (Throwable ignored) {
            }
        }
    }
}
