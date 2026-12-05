package com.flute.music;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.webkit.WebView;

/**
 * WebView that keeps playing while the app is minimized or the screen
 * is locked (v1.4).
 *
 * Why: the YouTube IFrame player pauses itself the moment the page
 * becomes hidden — document.hidden flips true when the WebView's window
 * visibility drops (app minimized / screen locked), and the player
 * stops. Forcing onWindowVisibilityChanged to VISIBLE while music is
 * playing keeps document.hidden false, so the iframe keeps playing.
 *
 * The override is gated on a flag: MainActivity sets it true on every
 * play (keepAliveStart) and false on pause/stop, so when nothing is
 * playing the WebView behaves exactly like a normal one (timers pause,
 * battery saved). Never throws — a failure here must degrade to a
 * normal WebView, never crash the app.
 */
public class BackgroundWebView extends WebView {

    private volatile boolean keepVisible = false;

    public BackgroundWebView(Context context) {
        super(context);
    }

    public BackgroundWebView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public BackgroundWebView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    /** True while music is playing — the WebView then always reports VISIBLE. */
    public void setKeepVisible(boolean keepVisible) {
        this.keepVisible = keepVisible;
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        try {
            if (keepVisible) {
                super.onWindowVisibilityChanged(View.VISIBLE);
            } else {
                super.onWindowVisibilityChanged(visibility);
            }
        } catch (Throwable ignored) {
            // Degrade to the real visibility rather than crash.
            try {
                super.onWindowVisibilityChanged(visibility);
            } catch (Throwable ignored2) {
            }
        }
    }
}
