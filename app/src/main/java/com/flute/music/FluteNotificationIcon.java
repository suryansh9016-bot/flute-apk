package com.flute.music;

import android.content.Context;
import android.graphics.Bitmap;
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
 * Fix: small icon is ic_stat_flute — a white silhouette on
 * transparency (density PNGs, alpha from luminance + vector
 * fallback, same resource name). 2026-12-24 user chose the
 * safe-zone bold circle logo for the notification small icon
 * (red area) and as the ENGAGE/broadcast large icon
 * (drawable-nodpi/flute_logo_bold_circle.png, art at 70% so
 * no mask crops the flute ends). Launcher/splash art is NOT
 * changed by this — home-screen icon choice stays his.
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
    private static volatile Bitmap cachedBigPictureLogo;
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
            // 2026-12-24: large icon = safe-zone bold circle logo
            // (user: notification me yahi logo aaye). Media card
            // par ye kabhi nahi jata — wahan song cover, na mile
            // to grey-note placeholder (purana niyam waisa hi).
            // Drawn from shapes, not a PNG resource: binary PNGs
            // cannot ride the UTF-8 snapshot push, and a missing
            // drawable would fail the whole APK build at resource
            // linking. Same art as ic_stat_flute vector: white
            // circle + diagonal flute at 70% safe zone on black.
            Bitmap drawn = drawBoldCircleLogo();
            if (drawn != null) {
                cachedLargeIcon = drawn;
                return drawn;
            }
            logDecodeFailedOnce("drawBoldCircleLogo returned null");
        } catch (Throwable t) {
            logDecodeFailedOnce(String.valueOf(t));
        }
        return null;
    }

    /** Safe-zone bold circle logo drawn from shapes (512px):
     *  black tile, white glowing circle, diagonal white flute
     *  with dark finger holes, art inside the central 70% so no
     *  mask crops the flute ends. */
    private static Bitmap drawBoldCircleLogo() {
        int size = 512;
        Bitmap bmp = Bitmap.createBitmap(size, size,
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(0xFF000000);
        float c = size / 2f;
        float r = size * 0.325f;
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(size * 0.045f);
        paint.setColor(0xFFFFFFFF);
        canvas.drawCircle(c, c, r, paint);
        // Diagonal flute: thick white line corner to corner of
        // the safe zone, round caps.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(size * 0.085f);
        float inset = size * 0.15f;
        canvas.drawLine(inset, size - inset, size - inset, inset, paint);
        // Finger holes: dark dots along the flute.
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFF000000);
        for (int i = 0; i < 4; i++) {
            float t = 0.32f + i * 0.12f;
            float x = inset + (size - 2 * inset) * t;
            float y = (size - inset) - (size - 2 * inset) * t;
            canvas.drawCircle(x, y, size * 0.016f, paint);
        }
        return bmp;
    }

    /** Original Flute note logo for the expanded engagement
     *  notification (2026-12-29, user pointed at
     *  flute-logo-current.png: "Ye wala"). Drawn from shapes
     *  because binary art cannot ride the UTF-8 snapshot push.
     *  The canvas is deliberately WIDE (1024x512, the shape
     *  Android's BigPicture area crops to) with the whole note
     *  inside the central height and black space at the sides,
     *  so nothing is cut at the top or bottom — the previous
     *  square bold-circle art lost its top and bottom there.
     *  ON: first call. Clear: memory trim. Reader:
     *  EngagementNotifications BigPicture fallback (no cover). */
    static Bitmap bigPictureLogo() {
        Bitmap cached = cachedBigPictureLogo;
        if (cached != null) return cached;
        int w = 1024;
        int h = 512;
        Bitmap bmp = Bitmap.createBitmap(w, h,
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(0xFF000000);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFFFFFFFF);
        // Note geometry mirrors the original logo: two stems,
        // a beam sloping down to the right, two oval heads.
        // Whole mark spans y 56..456 of 512 — fully inside.
        float leftStemX = w * 0.452f;
        float rightStemX = w * 0.588f;
        float stemW = w * 0.030f;
        float beamTopLeft = h * 0.110f;
        float beamTopRight = h * 0.195f;
        float beamH = h * 0.135f;
        float leftHeadCx = w * 0.425f;
        float rightHeadCx = w * 0.562f;
        float leftHeadCy = h * 0.790f;
        float rightHeadCy = h * 0.835f;
        float headRx = w * 0.068f;
        float headRy = h * 0.090f;
        // Stems first, heads and beam over their ends.
        canvas.drawRect(leftStemX, beamTopLeft,
                leftStemX + stemW, leftHeadCy, paint);
        canvas.drawRect(rightStemX, beamTopRight,
                rightStemX + stemW, rightHeadCy, paint);
        android.graphics.Path beam = new android.graphics.Path();
        beam.moveTo(leftStemX, beamTopLeft);
        beam.lineTo(rightStemX + stemW, beamTopRight);
        beam.lineTo(rightStemX + stemW, beamTopRight + beamH);
        beam.lineTo(leftStemX, beamTopLeft + beamH);
        beam.close();
        canvas.drawPath(beam, paint);
        canvas.save();
        canvas.rotate(-16f, leftHeadCx, leftHeadCy);
        canvas.drawOval(leftHeadCx - headRx, leftHeadCy - headRy,
                leftHeadCx + headRx, leftHeadCy + headRy, paint);
        canvas.restore();
        canvas.save();
        canvas.rotate(-16f, rightHeadCx, rightHeadCy);
        canvas.drawOval(rightHeadCx - headRx, rightHeadCy - headRy,
                rightHeadCx + headRx, rightHeadCy + headRy, paint);
        canvas.restore();
        cachedBigPictureLogo = bmp;
        return bmp;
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

    /** Lightweight trim (2026-12-24): dono cached 512px bitmap
     *  (~1MB har ek) memory pressure par chhod do — dono
     *  shapes se dobara bante hain, posted card apni rendered
     *  photo rakhta hai, gaana/card design chhua nahi. */
    static void dropCachedBitmapsForTrim() {
        cachedLargeIcon = null;
        cachedBigPictureLogo = null;
        cachedCoverPlaceholder = null;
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
