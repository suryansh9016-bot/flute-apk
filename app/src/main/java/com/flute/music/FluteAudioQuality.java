package com.flute.music;

import android.content.Context;

/**
 * Audio quality setting (2026-12-25, user): low / medium /
 * high / ultra, default high = ab wali quality bilkul waisi.
 * Badalna sirf user ke haath me (Settings), app khud kabhi
 * nahi badalta — metered par bhi nahi.
 *
 * Quality badalne par bajta gaana NAHI rukta: link cache
 * quality-stamped hai (FluteStreamResolver.Cache), agla
 * gaana nayi quality par extract hota hai. Downloaded gaane
 * disk se waise hi bajte hain (quality un par lagu nahi).
 */
final class FluteAudioQuality {

    static final String LOW = "low";
    static final String MEDIUM = "medium";
    static final String HIGH = "high";
    static final String ULTRA = "ultra";
    private static final String PREFS = "flute_audio_quality";
    private static final String KEY = "quality";

    private static volatile String sQuality = HIGH;
    private static volatile boolean sLoaded = false;

    private FluteAudioQuality() {}

    static boolean isValid(String q) {
        return LOW.equals(q) || MEDIUM.equals(q)
                || HIGH.equals(q) || ULTRA.equals(q);
    }

    // User 2026-12-25: sirf Low/High. Purana medium->low,
    // ultra->high, native me bhi (web akela map kare to
    // extraction purani quality par chalta rehta).
    static String normalize(String q) {
        if (MEDIUM.equals(q)) return LOW;
        if (ULTRA.equals(q)) return HIGH;
        return isValid(q) ? q : HIGH;
    }

    /** Process me ek baar prefs se; uske baad volatile hi sach. */
    static String get(Context ctx) {
        if (!sLoaded && ctx != null) {
            try {
                String v = ctx.getApplicationContext()
                        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .getString(KEY, HIGH);
                sQuality = normalize(v);
            } catch (Throwable ignored) {
            }
            sLoaded = true;
        }
        return sQuality;
    }

    /** Bridge se set. Galat value = purani hi rehti hai. */
    static String set(Context ctx, String q) {
        if (!isValid(q)) return get(ctx);
        q = normalize(q);
        sQuality = q;
        sLoaded = true;
        try {
            if (ctx != null) {
                ctx.getApplicationContext()
                        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putString(KEY, q).apply();
            }
        } catch (Throwable ignored) {
        }
        DiagnosticsLog.log("ENGINE", "audio quality set: " + q
                + " (bajta gaana waisa hi, agla gaana nayi quality par)");
        return sQuality;
    }
}
