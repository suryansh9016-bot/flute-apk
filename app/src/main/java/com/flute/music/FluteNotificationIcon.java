package com.flute.music;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

/**
 * Flute icon on notifications, Aura-style (2026-12-22, user asked:
 * "add this icon in notification as Aura have ... make it look like
 * Aura notification").
 *
 * Aura's recipe (Reminders.kt / Alarm.kt): small icon =
 * ic_launcher_foreground, large icon = the same bitmap decoded.
 * Flute followed it exactly — and the phone showed a solid WHITE
 * SQUARE instead of the logo (2026-12-22 screenshot, user: "Ise bhi
 * fix flute logo laga"). Root cause: Android renders a small icon
 * from its alpha channel only and tints it; Flute's launcher art is
 * fully opaque RGB (white bansuri on black, alpha 255 everywhere),
 * so the mask was the whole square. Aura's art has transparency,
 * which is why the same recipe worked there.
 *
 * Fix: small icon is now ic_stat_flute — the same logo as a white
 * silhouette on transparency (density PNGs with alpha from the
 * logo's luminance + a vector fallback in drawable/, same resource
 * name). Large icon stays the full-colour logo bitmap decoded from
 * drawable-nodpi/ic_launcher_foreground (launcher + splash art).
 *
 * Scope fence: this is ONLY the icon. Notification timing, caps,
 * cooldowns and the taste/broadcast algorithm are untouched — the
 * user decides those later. Media card buttons/order/heart and the
 * song artwork (large icon when present) are untouched; the Flute
 * icon is the large icon only where a card would otherwise show
 * nothing on the right.
 */
final class FluteNotificationIcon {

    /** Small icon for every Flute notification surface. Must stay a
     *  transparent-background silhouette (ic_stat_flute) — never the
     *  opaque launcher art, or Android tints the whole square white. */
    static final int SMALL_ICON = R.drawable.ic_stat_flute;

    // Decoded once, reused: notifications re-post often (media card),
    // decoding a 432px PNG per post would be waste on the hot path.
    // ON: first largeIcon() call. Clear: never (process lifetime,
    // ~0.7MB). Reader: every notification builder below.
    private static volatile Bitmap cachedLargeIcon;
    private static volatile boolean decodeFailedLogged;

    private FluteNotificationIcon() {}

    /** Large icon bitmap (Aura-style right-side icon), or null if the
     *  resource cannot be decoded — caller then posts without it,
     *  exactly like before, but the failure is logged once instead
     *  of failing silently. */
    static Bitmap largeIcon(Context ctx) {
        Bitmap cached = cachedLargeIcon;
        if (cached != null) return cached;
        if (ctx == null) return null;
        try {
            Bitmap decoded = BitmapFactory.decodeResource(
                    ctx.getResources(), R.mipmap.ic_launcher_foreground);
            if (decoded != null) {
                cachedLargeIcon = decoded;
                return decoded;
            }
            logDecodeFailedOnce("decodeResource returned null");
        } catch (Throwable t) {
            logDecodeFailedOnce(String.valueOf(t));
        }
        return null;
    }

    private static void logDecodeFailedOnce(String why) {
        if (decodeFailedLogged) return;
        decodeFailedLogged = true;
        try {
            DiagnosticsLog.log("NOTIF",
                    "notification icon decode failed (" + why
                            + ") — card bina bade icon ke jayegi");
        } catch (Throwable ignored) {}
    }
}
