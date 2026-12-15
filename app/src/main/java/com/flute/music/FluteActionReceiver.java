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
        MainActivity activity = MainActivity.getCurrent();
        if (activity == null) return;
        switch (intent.getAction()) {
            case ACTION_TOGGLE:
                activity.onNotificationAction("toggle");
                break;
            case ACTION_NEXT:
                activity.onNotificationAction("next");
                break;
            case ACTION_PREV:
                activity.onNotificationAction("prev");
                break;
            case ACTION_ADD:
                // v1.8.29: optimistic heart flip, instant feedback;
                // web sync recomputes truthful state behind it.
                FlutePlaybackService.optimisticHeartFlip(context);
                activity.onNotificationAction("add");
                break;
            default:
                break;
        }
    }
}
