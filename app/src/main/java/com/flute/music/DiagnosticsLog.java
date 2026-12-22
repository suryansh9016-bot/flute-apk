package com.flute.music;

import android.app.KeyguardManager;
import android.content.Context;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * v1.7.2: live playback diagnostics — an in-memory ring buffer of
 * timestamped native events (audio focus, notification posts,
 * NewPipe extraction results, ExoPlayer errors). The web app's
 * Playback Diagnostics panel reads it through
 * FluteBridge.getNativeDiagnostics() and merges it with the web log,
 * so the user can see exactly which engine played the last track and
 * why a track stopped — instead of guessing.
 *
 * Thread-safe (all methods synchronized); never throws; capped at
 * 400 entries so it can never grow unboundedly.
 */
public final class DiagnosticsLog {

    // 2026-12-22 detailed diagnostics: 200 -> 400, taaki native
    // late/baja-nahi gaane panel window me rahein. Memory chhoti
    // hai (msg cap 1000 chars, aam line ~150) aur panel ka
    // 2-sec poll parse bhi halka rehta hai.
    private static final int MAX_ENTRIES = 400;
    private static final ArrayDeque<String[]> ENTRIES = new ArrayDeque<>();

    private DiagnosticsLog() {
    }

    /**
     * Where a notification/headphone click came from, for the
     * plain-words click ledger (2026-12-19 user ask: home par
     * click, lockscreen par click, kitne click par kaam kiya).
     * Android cannot tell home-screen shade from in-app shade, so
     * unlocked is honestly "home/shade", never guessed finer.
     * Logging only — never throws, never changes behaviour.
     */
    public static String clickSurface(Context ctx) {
        try {
            if (ctx == null) return "surface=pata-nahi";
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return "surface=screen-off";
            KeyguardManager kg = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            if (kg != null && kg.isKeyguardLocked()) return "surface=lockscreen";
            return "surface=home/shade";
        } catch (Throwable t) {
            return "surface=pata-nahi";
        }
    }

    // Session counters (refill / reconnect / network loop proof):
    // a single log line cannot show repetition; the count in the
    // line can. Web mirror: diagCount in lib/diagnostics.ts.
    private static final Map<String, Integer> COUNTERS = new HashMap<>();

    /** Bump and return the session count for key. */
    public static synchronized int count(String key) {
        int n = COUNTERS.getOrDefault(key, 0) + 1;
        if (COUNTERS.size() > 256) COUNTERS.clear();
        COUNTERS.put(key, n);
        return n;
    }

    public static synchronized int countOf(String key) {
        return COUNTERS.getOrDefault(key, 0);
    }

    public static synchronized void log(String tag, String msg) {
        try {
            String t = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            // Cap each message: a caller logging a stack trace or a
            // huge payload must not bloat the ring (and
            // every toJson() poll the diagnostics panel makes).
            String m = msg == null ? "" : msg;
            if (m.length() > 1000) m = m.substring(0, 1000) + "…";
            ENTRIES.addLast(new String[]{
                    t,
                    tag == null ? "" : tag,
                    m});
            while (ENTRIES.size() > MAX_ENTRIES) ENTRIES.removeFirst();
        } catch (Throwable ignored) {
        }
    }

    /** JSON array of {t, tag, msg} — oldest first. Never null. */
    public static synchronized String toJson() {
        try {
            JSONArray arr = new JSONArray();
            for (String[] e : ENTRIES) {
                JSONObject o = new JSONObject();
                o.put("t", e[0]);
                o.put("tag", e[1]);
                o.put("msg", e[2]);
                arr.put(o);
            }
            return arr.toString();
        } catch (Throwable ignored) {
            return "[]";
        }
    }
}
