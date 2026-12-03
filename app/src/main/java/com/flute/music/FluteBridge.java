package com.flute.music;

import android.webkit.JavascriptInterface;

import java.lang.ref.WeakReference;

/**
 * The "FluteNative" object the web app sees as window.FluteNative.
 * The web side (web/flute-native-bridge.js) only calls these when the
 * object exists — in a normal browser it does not, and the site plays
 * through <audio> exactly as before.
 *
 * NOTE: @JavascriptInterface methods are called on a background thread,
 * never the main thread, so every method posts its work to the activity.
 * Keep the signatures to types the JS bridge supports (String / long).
 */
public class FluteBridge {

    private final WeakReference<MainActivity> activityRef;

    FluteBridge(MainActivity activity) {
        this.activityRef = new WeakReference<>(activity);
    }

    /** Play a resolved stream URL natively (ExoPlayer + foreground service). */
    @JavascriptInterface
    public void play(String url, String title, String artist, String artworkUrl,
                     long durationMs, String videoId) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.playNative(url, title, artist, artworkUrl, durationMs, videoId));
    }

    /** Give the native player the next track so it can auto-advance. */
    @JavascriptInterface
    public void setNext(String url, String title, String artist, String artworkUrl,
                        long durationMs, String videoId) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.setNativeNext(url, title, artist, artworkUrl, durationMs, videoId));
    }

    @JavascriptInterface
    public void pause() {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::pauseNative);
    }

    @JavascriptInterface
    public void resume() {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::resumeNative);
    }

    @JavascriptInterface
    public void seekTo(long positionMs) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.seekNative(positionMs));
    }

    @JavascriptInterface
    public void stop() {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::stopNative);
    }

    /**
     * A downloaded song is playing in the WebView (ExoPlayer cannot read
     * IndexedDB blob: URLs). Hold a foreground service open so the process
     * — and the WebView audio — survives the lock screen.
     */
    @JavascriptInterface
    public void keepAliveStart(String title, String artist) {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(() -> a.keepAliveStart(title, artist));
    }

    @JavascriptInterface
    public void keepAliveStop() {
        MainActivity a = activityRef.get();
        if (a == null) return;
        a.runOnUiThread(a::keepAliveStop);
    }
}
