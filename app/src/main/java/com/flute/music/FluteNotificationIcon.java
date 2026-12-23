package com.flute.music;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;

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
 * song artwork (large icon when present) are untouched.
 *
 * Cover fallback (2026-12-23, user: "Notification me bhi app ka
 * logo aa jata hai jab gane ka cover load nahi hota"): the media
 * card's no-cover face is NOT the app logo any more. While the
 * cover loads, when it fails, and when the song has none, the
 * card shows coverPlaceholder() — a plain dark tile with a grey
 * music note, nothing like the bansuri logo — and the real cover
 * replaces it the moment it lands. The full-colour logo large
 * icon stays only on non-song cards (broadcast / engagement).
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
    private static volatile Bitmap cachedCoverPlaceholder;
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

    /** No-cover face for the media card: plain dark tile, grey
     *  music note drawn from shapes (no logo, no bansuri, no
     *  feather). Explicit bitmap, never null — a null large icon
     *  lets Android's media controls fall back to the app icon in
     *  the artwork slot, which is exactly what the user reported.
     *  Drawn once, cached for the process (~1MB at 512px).
     *  ON: first coverPlaceholder() call. Clear: never.
     *  Reader: media card / resurrection / KeepAlive builders. */
    static Bitmap coverPlaceholder() {
        Bitmap cached = cachedCoverPlaceholder;
        if (cached != null) return cached;
        int size = 512;
        Bitmap bmp = Bitmap.createBitmap(size, size,
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(0xFF161616);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xFF8A8A8A);
        // Eighth note from shapes: two note heads, two stems, beam.
        float headRx = size * 0.085f;
        float headRy = size * 0.062f;
        float leftHeadX = size * 0.40f;
        float rightHeadX = size * 0.63f;
        float leftHeadY = size * 0.66f;
        float rightHeadY = size * 0.61f;
        float stemW = size * 0.028f;
        float beamTopLeft = size * 0.34f;
        float beamTopRight = size * 0.29f;
        canvas.save();
        canvas.rotate(-18f, leftHeadX, leftHeadY);
        canvas.drawOval(leftHeadX - headRx, leftHeadY - headRy,
                leftHeadX + headRx, leftHeadY + headRy, paint);
        canvas.restore();
        canvas.save();
        canvas.rotate(-18f, rightHeadX, rightHeadY);
        canvas.drawOval(rightHeadX - headRx, rightHeadY - headRy,
                rightHeadX + headRx, rightHeadY + headRy, paint);
        canvas.restore();
        float leftStemX = leftHeadX + headRx - stemW;
        float rightStemX = rightHeadX + headRx - stemW;
        canvas.drawRect(leftStemX, beamTopLeft,
                leftStemX + stemW, leftHeadY, paint);
        canvas.drawRect(rightStemX, beamTopRight,
                rightStemX + stemW, rightHeadY, paint);
        android.graphics.Path beam = new android.graphics.Path();
        beam.moveTo(leftStemX, beamTopLeft);
        beam.lineTo(rightStemX + stemW, beamTopRight);
        beam.lineTo(rightStemX + stemW,
                beamTopRight + size * 0.075f);
        beam.lineTo(leftStemX, beamTopLeft + size * 0.075f);
        beam.close();
        canvas.drawPath(beam, paint);
        cachedCoverPlaceholder = bmp;
        return bmp;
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
