package com.flute.music;

/**
 * Repeat 2 double-tap gate — ONE native source of truth for every
 * Next/Prev surface (in-app buttons via the bridge, notification,
 * lockscreen / headphone / system card via the MediaSession).
 *
 * Settled behaviour (user correction 2026-12-16, v1.9.53 web /
 * v1.8.33 native): Repeat 2 is like repeat-one — natural end
 * repeats, a SINGLE Next restarts the current song (Prev normal) — EXCEPT
 * a second Next within {@link #DOUBLE_MS} (5s, user
 * 2026-12-22: not a fast double-click) moves one song forward, and that song then repeats. This class
 * only decides single-vs-double; the caller performs the restart
 * or the one-step advance (FlutePlaybackService.repeat2AdvanceNext
 * natively, playAtIndex in the web). Prev is NORMAL in Repeat 2
 * (user 2026-12-22) — no caller gates Prev; the prev direction
 * below is kept only so the gate API stays symmetric/testable.
 *
 * Why this exists (2026-12-22): the gate used to live in TWO
 * places with separate timestamps — native fields in
 * FlutePlaybackService for notification/session taps, and a web
 * timer in usePlaybackControls.ts for in-app taps. A first tap on
 * one surface did not arm the other, so notification-then-in-app
 * (or the reverse) inside the window restarted twice instead of
 * advancing. Now every surface asks this gate; the web keeps its
 * old timer ONLY as a fallback for browsers / APKs without the
 * bridge method (feature-detected, never both).
 *
 * Track key: taps are tied to the track they were armed on, so a
 * force swipe / queue tap to a NEW song inside the window does
 * not turn the first Next on the new song into a "double" that
 * skips it (web rule since v1.9.53; native previously had no key
 * and could skip). Canonical key both sides: "videoId#instanceId"
 * (native MediaItem.mediaId; web youtubeId + '#' + queueInstanceId,
 * which syncs to native as instanceId). Either side may pass a
 * shorter key when parts are missing (bare videoId, instance id,
 * track id) — a mismatch then simply reads as a fresh single tap
 * (restart + re-arm), never as a wrong advance.
 *
 * Pure Java, no Android dependencies, so the gate is unit-testable
 * off-device. All state is static + synchronized: taps arrive on
 * the main thread (notification/session) and on the bridge thread
 * (in-app), and the 5s window must mean the same thing on both.
 */
public final class FluteRepeatNative {

    /** Double-tap window. Unchanged from both previous gates
     *  (web REPEAT2_DOUBLE_MS and native REPEAT2_DOUBLE_MS were
     *  both 800ms; user 2026-12-22 retimed it to 5s —
     *  Next, then Next again within 5s, plays the next song.) */
    public static final long DOUBLE_MS = 5000L;

    private static long sLastNextAtMs = 0L;
    private static long sLastPrevAtMs = 0L;
    private static String sLastNextTrackKey = "";
    private static String sLastPrevTrackKey = "";

    private FluteRepeatNative() {
    }

    /**
     * Record one Repeat-2 Next/Prev tap.
     *
     * @param next     true for Next, false for Prev (the two
     *                 directions arm independently — Next then
     *                 Prev inside the window is two singles)
     * @param trackKey canonical key of the track the tap was made
     *                 on ("" / null = unknown; unknown keys only
     *                 match unknown keys, so an unidentified tap
     *                 can never complete a double armed on a
     *                 known track, or vice versa)
     * @param nowMs    tap time, System.currentTimeMillis()
     * @return true if this tap completes a double (caller advances
     *         one song; gate resets so a third tap is a fresh
     *         single restart on the new song), false if it is a
     *         single (caller restarts current; gate is now armed)
     */
    public static synchronized boolean onTap(boolean next, String trackKey, long nowMs) {
        String key = trackKey == null ? "" : trackKey;
        long lastAt = next ? sLastNextAtMs : sLastPrevAtMs;
        String lastKey = next ? sLastNextTrackKey : sLastPrevTrackKey;
        // lastAt == 0 means disarmed (never armed, reset, or a
        // double just consumed it). Without this check a tap in
        // the first 5s after boot/process start could read as
        // a double against the zero initial value.
        boolean isDouble = lastAt != 0L
                && nowMs - lastAt >= 0L
                && nowMs - lastAt <= DOUBLE_MS
                && key.equals(lastKey);
        if (isDouble) {
            if (next) {
                sLastNextAtMs = 0L;
                sLastNextTrackKey = "";
            } else {
                sLastPrevAtMs = 0L;
                sLastPrevTrackKey = "";
            }
            return true;
        }
        if (next) {
            sLastNextAtMs = nowMs;
            sLastNextTrackKey = key;
        } else {
            sLastPrevAtMs = nowMs;
            sLastPrevTrackKey = key;
        }
        return false;
    }

    /** Convenience overload stamping the tap with the wall clock. */
    public static boolean onTap(boolean next, String trackKey) {
        return onTap(next, trackKey, System.currentTimeMillis());
    }

    /** Disarm both directions. Called when Repeat 2 is switched
     *  off (any other repeat mode), so re-entering Repeat 2 never
     *  inherits a half-armed double from before. */
    public static synchronized void reset() {
        sLastNextAtMs = 0L;
        sLastPrevAtMs = 0L;
        sLastNextTrackKey = "";
        sLastPrevTrackKey = "";
    }
}
