package com.flute.music;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Receives the Prev / Play-Pause / Next buttons on the keep-alive
 * notification (downloaded songs playing in the WebView) and forwards
 * them into the web UI, which owns play/pause/next for that mode.
 * Not exported — only our own notifications can send these.
 */
public class FluteActionReceiver extends BroadcastReceiver {

    public static final String ACTION_TOGGLE = "com.flute.music.ACTION_TOGGLE";
    public static final String ACTION_NEXT = "com.flute.music.ACTION_NEXT";
    public static final String ACTION_PREV = "com.flute.music.ACTION_PREV";
    public static final String ACTION_ADD = "com.flute.music.ACTION_ADD";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String command;
        switch (intent.getAction()) {
            case ACTION_TOGGLE: command = "toggle"; break;
            case ACTION_NEXT: command = "next"; break;
            case ACTION_PREV: command = "prev"; break;
            case ACTION_ADD: command = "add"; break;
            default: return;
        }
        // Log parity with the Media3 notification path: a KeepAlive
        // (YT-fallback/downloaded) Next/Prev tap must be visible in
        // diagnostics exactly like a native one.
        DiagnosticsLog.log("NOTIF", "keepalive notification " + command + " tapped");
        if ("add".equals(command)) {
            // v1.8.29: optimistic heart flip, instant feedback;
            // web sync recomputes truthful state behind it.
            FlutePlaybackService.optimisticHeartFlip(context);
        }
        MainActivity activity = MainActivity.getCurrent();
        if (activity != null) {
            activity.onNotificationAction(command);
        } else {
            // Audit fix (item 20): activity dead — the buttons
            // used to do nothing. Queue the command and relaunch;
            // MainActivity drains it once the page is ready.
            FlutePlaybackService.queueWebCommandAndRelaunch(context, command);
        }
    }
}
