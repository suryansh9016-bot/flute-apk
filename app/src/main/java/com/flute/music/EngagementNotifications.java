package com.flute.music;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * Engagement notifications (Spotify-style, 2026-12-17): taste-based
 * reminders picked by the web app from THIS phone's listening data
 * (lib/engagement.ts) and handed over as a 3-day plan. Native owns
 * persistence + alarms + the final guardrail check at fire time.
 *
 * Delivery honesty:
 *  - AlarmManager inexact alarms (setAndAllowWhileIdle, no exact-
 *    alarm permission): fire backgrounded or app-killed, re-armed
 *    after reboot (EngagementAlarmReceiver + FluteApplication).
 *  - Force-stop from system Settings cancels alarms until the app
 *    is opened again — an Android rule, not a Flute choice.
 *  - OEM battery savers may shift inexact alarms by minutes.
 *  - FCM is not involved: these are personal, per-phone picks.
 *
 * Guardrails re-checked HERE at fire time (the web plan is never
 * trusted blindly): user toggle on, owner cap for today not yet
 * reached, quiet hours 22:00-08:00, 14-day per-song cooldown, and
 * deferral while Flute is on screen. Clock-five entries (funny
 * Hindi nudge when 12-hour clock digits sum to 5, e.g. 4:01) are
 * stricter: max one per day inside the same cap, and dropped —
 * never deferred — when quiet, on screen, >15 min late, or fired
 * >2 min early, because the joke is the time itself. Separate channel from the
 * media card and announcements — media notification design,
 * buttons and channels are untouched. Tap opens Flute and plays
 * the promised song (payload via MainActivity -> web manager).
 */
final class EngagementNotifications {

    static final String CHANNEL_ID = "flute_engagement_v1";
    static final String ACTION_FIRE = "com.flute.music.ENGAGEMENT_FIRE";
    static final String EXTRA_ID = "engagement_id";
    static final String EXTRA_PAYLOAD = "engagement_payload";
    static final String PREFS = "flute_engagement";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_PER_DAY = "per_day";
    private static final String KEY_PLAN = "plan_json";
    private static final String KEY_SENT = "sent_json";
    static final String KEY_PENDING_TAP = "pending_tap";
    private static final int REQUEST_BASE = 9300;
    private static final int MAX_PLAN = 15; // owner cap 5/day x 3 days
    private static final long COOLDOWN_MS = 14L * 24 * 3600 * 1000;
    private static final int QUIET_START_HOUR = 22;
    private static final int QUIET_END_HOUR = 8;

    private EngagementNotifications() {}

    static void ensureChannel(Context ctx) {
        try {
            if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return;
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Music for you",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("New songs from singers you follow and favourites from your taste");
            nm.createNotificationChannel(ch);
        } catch (Throwable e) {
            // Audit 2026-12-22: channel fail chup tha — notification
            // gayab hota aur log me wajah nahi dikhti thi.
            try { DiagnosticsLog.log("ENGAGE", "channel create failed: " + e); } catch (Throwable ignored) {}
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static JSONArray loadArray(SharedPreferences p, String key) {
        try {
            String raw = p.getString(key, null);
            if (raw == null || raw.isEmpty()) return new JSONArray();
            return new JSONArray(raw);
        } catch (Throwable ignored) {
            return new JSONArray();
        }
    }

    private static PendingIntent alarmIntent(Context ctx, String id, int requestCode) {
        Intent intent = new Intent(ctx, EngagementAlarmReceiver.class);
        intent.setAction(ACTION_FIRE);
        intent.putExtra(EXTRA_ID, id);
        return PendingIntent.getBroadcast(
                ctx, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void cancelAlarms(Context ctx, JSONArray plan) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            for (int i = 0; i < plan.length(); i++) {
                JSONObject e = plan.optJSONObject(i);
                if (e == null) continue;
                int rc = e.optInt("requestCode", -1);
                if (rc < 0) continue;
                am.cancel(alarmIntent(ctx, e.optString("id", ""), rc));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void armAlarms(Context ctx, JSONArray plan) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long now = System.currentTimeMillis();
            for (int i = 0; i < plan.length(); i++) {
                JSONObject e = plan.optJSONObject(i);
                if (e == null) continue;
                long fireAt = e.optLong("fireAt", 0);
                if (fireAt <= now) continue;
                PendingIntent pi = alarmIntent(
                        ctx, e.optString("id", ""), e.optInt("requestCode", REQUEST_BASE + i));
                // Inexact on purpose: no SCHEDULE_EXACT_ALARM
                // permission, and a taste reminder does not need
                // second precision. setAndAllowWhileIdle still
                // wakes through Doze (quota is far above 5/day).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAt, pi);
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, fireAt, pi);
                }
            }
        } catch (Throwable e) {
            DiagnosticsLog.log("ENGAGE", "arming alarms failed: " + e);
        }
    }

    /**
     * Replace the stored plan with the web app's fresh one.
     * enabled=false (user toggle) or perDay=0 (owner cap) clears
     * the plan and every alarm — off means off.
     */
    static synchronized void schedule(Context ctx, String planJson,
                                      boolean enabled, int perDay) {
        try {
            if (ctx == null) return;
            ensureChannel(ctx);
            // Owner cap is one of Off/1/2/3/5 — anything else is a
            // web bug and fails CLOSED (off), never a bigger cap.
            // (Web planEngagement already returns [] for invalid
            // values; native must not trust the bridge blindly.)
            if (perDay != 0 && perDay != 1 && perDay != 2
                    && perDay != 3 && perDay != 5) {
                DiagnosticsLog.log("ENGAGE", "invalid cap " + perDay + " — treating as off");
                perDay = 0;
            }
            SharedPreferences p = prefs(ctx);
            cancelAlarms(ctx, loadArray(p, KEY_PLAN));
            JSONArray plan = new JSONArray();
            if (enabled && perDay > 0) {
                JSONArray incoming = new JSONArray(
                        planJson == null || planJson.isEmpty() ? "[]" : planJson);
                long now = System.currentTimeMillis();
                List<JSONObject> entries = new ArrayList<>();
                java.util.Set<String> seenIds = new java.util.HashSet<>();
                for (int i = 0; i < incoming.length() && entries.size() < MAX_PLAN; i++) {
                    JSONObject e = incoming.optJSONObject(i);
                    if (e == null) continue;
                    String id = e.optString("id", "");
                    String title = e.optString("title", "");
                    long fireAt = e.optLong("fireAt", 0);
                    if (id.isEmpty() || title.isEmpty() || fireAt <= now) continue;
                    if (!seenIds.add(id)) continue; // one entry per candidate
                    if (isQuiet(fireAt)) continue; // web bug must not wake anyone
                    JSONObject clean = new JSONObject();
                    clean.put("id", id);
                    clean.put("kind", e.optString("kind", ""));
                    clean.put("title", title);
                    clean.put("body", e.optString("body", ""));
                    clean.put("fireAt", fireAt);
                    clean.put("deferCount", 0);
                    JSONObject track = e.optJSONObject("track");
                    if (track != null) clean.put("track", track);
                    entries.add(clean);
                }
                entries.sort((a, b) -> Long.compare(
                        a.optLong("fireAt", 0), b.optLong("fireAt", 0)));
                for (int i = 0; i < entries.size(); i++) {
                    entries.get(i).put("requestCode", REQUEST_BASE + i);
                    plan.put(entries.get(i));
                }
            }
            p.edit()
                    .putBoolean(KEY_ENABLED, enabled)
                    .putInt(KEY_PER_DAY, perDay)
                    .putString(KEY_PLAN, plan.toString())
                    .apply();
            armAlarms(ctx, plan);
            DiagnosticsLog.log("ENGAGE", "schedule stored: enabled=" + enabled
                    + " cap=" + perDay + "/day planned=" + plan.length());
        } catch (Throwable e) {
            DiagnosticsLog.log("ENGAGE", "schedule failed: " + e);
        }
    }

    static synchronized void cancelAll(Context ctx) {
        try {
            if (ctx == null) return;
            SharedPreferences p = prefs(ctx);
            cancelAlarms(ctx, loadArray(p, KEY_PLAN));
            p.edit().putBoolean(KEY_ENABLED, false)
                    .putString(KEY_PLAN, "[]").apply();
            DiagnosticsLog.log("ENGAGE", "schedule cancelled (toggle off)");
        } catch (Throwable ignored) {
        }
    }

    /** Re-arm after reboot / process start. Entries that went past
     *  while the phone was off are dropped (never a catch-up burst),
     *  except one missed by <90 min in daytime, shifted +15 min. */
    static synchronized void rearm(Context ctx) {
        try {
            if (ctx == null) return;
            ensureChannel(ctx);
            SharedPreferences p = prefs(ctx);
            if (!p.getBoolean(KEY_ENABLED, true) || p.getInt(KEY_PER_DAY, 2) <= 0) return;
            JSONArray plan = loadArray(p, KEY_PLAN);
            if (plan.length() == 0) return;
            long now = System.currentTimeMillis();
            JSONArray kept = new JSONArray();
            boolean shifted = false;
            for (int i = 0; i < plan.length(); i++) {
                JSONObject e = plan.optJSONObject(i);
                if (e == null) continue;
                long fireAt = e.optLong("fireAt", 0);
                if (fireAt > now) {
                    kept.put(e);
                } else if (!shifted && !e.optBoolean("rearmShifted", false)
                        && now - fireAt < 90L * 60 * 1000
                        && !isQuiet(now + 15L * 60 * 1000)) {
                    // Shift a missed entry ONCE only: rearm runs on
                    // every process start, and re-shifting reset the
                    // 90-min age each time, so a repeatedly-missed
                    // alarm could be pushed +15min forever.
                    e.put("rearmShifted", true);
                    e.put("fireAt", now + 15L * 60 * 1000);
                    kept.put(e);
                    shifted = true;
                }
            }
            if (kept.length() != plan.length() || shifted) {
                p.edit().putString(KEY_PLAN, kept.toString()).apply();
            }
            armAlarms(ctx, kept);
            DiagnosticsLog.log("ENGAGE", "re-armed " + kept.length() + " alarms");
        } catch (Throwable e) {
            DiagnosticsLog.log("ENGAGE", "rearm failed: " + e);
        }
    }

    static boolean isQuiet(long at) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(at);
        int h = c.get(Calendar.HOUR_OF_DAY);
        return h >= QUIET_START_HOUR || h < QUIET_END_HOUR;
    }

    private static boolean sameLocalDay(long a, long b) {
        Calendar ca = Calendar.getInstance();
        Calendar cb = Calendar.getInstance();
        ca.setTimeInMillis(a);
        cb.setTimeInMillis(b);
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR)
                && ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR);
    }

    private static JSONArray prunedSent(SharedPreferences p, long now) {
        JSONArray sent = loadArray(p, KEY_SENT);
        JSONArray kept = new JSONArray();
        long cutoff = now - 60L * 24 * 3600 * 1000;
        for (int i = 0; i < sent.length(); i++) {
            JSONObject e = sent.optJSONObject(i);
            if (e != null && e.optLong("at", 0) >= cutoff) kept.put(e);
        }
        return kept;
    }

    /** Alarm fired: re-check every guardrail, then notify or drop. */
    static synchronized void onAlarm(Context ctx, String id) {
        try {
            if (ctx == null || id == null || id.isEmpty()) return;
            SharedPreferences p = prefs(ctx);
            JSONArray plan = loadArray(p, KEY_PLAN);
            JSONObject entry = null;
            JSONArray rest = new JSONArray();
            for (int i = 0; i < plan.length(); i++) {
                JSONObject e = plan.optJSONObject(i);
                if (e == null) continue;
                if (entry == null && id.equals(e.optString("id", ""))) entry = e;
                else rest.put(e);
            }
            if (entry == null) {
                DiagnosticsLog.log("ENGAGE", "alarm for unknown id " + id + " — ignored");
                return;
            }
            long now = System.currentTimeMillis();
            // Night hunt 2026-12-18: due-time check at FIRE time.
            // This receiver is exported and onAlarm never compared
            // now vs fireAt — a forged/early fire burned the daily
            // cap + 14-day cooldown for a reminder that was not due.
            // 10 min tolerance covers inexact-alarm earliness.
            long fireAt = entry.optLong("fireAt", 0);
            if (fireAt > now + 10L * 60 * 1000) {
                rest.put(entry);
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                armAlarms(ctx, rest);
                DiagnosticsLog.log("ENGAGE", "early fire ignored (due "
                        + fireAt + ", now " + now + "): " + entry.optString("title", ""));
                return;
            }
            boolean clockFive = "clock_five".equals(entry.optString("kind", ""));
            if (clockFive && fireAt > now + 2L * 60 * 1000) {
                // Inexact alarm fired minutes early: the digits do
                // not sum to 5 yet. Re-arm for the real minute.
                rest.put(entry);
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                armAlarms(ctx, rest);
                DiagnosticsLog.log("ENGAGE", "clock-five early — re-armed for its minute: "
                        + entry.optString("title", ""));
                return;
            }
            if (clockFive && now > fireAt + 15L * 60 * 1000) {
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                DiagnosticsLog.log("ENGAGE", "clock-five dropped (stale, >15 min late): "
                        + entry.optString("title", ""));
                return;
            }
            boolean enabled = p.getBoolean(KEY_ENABLED, true);
            int perDay = p.getInt(KEY_PER_DAY, 2);
            if (!enabled || perDay <= 0) {
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                DiagnosticsLog.log("ENGAGE", "dropped (off): " + entry.optString("title", ""));
                return;
            }
            if (isQuiet(now)) {
                if (clockFive) {
                    p.edit().putString(KEY_PLAN, rest.toString()).apply();
                    DiagnosticsLog.log("ENGAGE", "clock-five dropped (quiet hours): "
                            + entry.optString("title", ""));
                    return;
                }
                // Alarm shifted into the night (OEM delay / timezone
                // change): never notify, never burn the candidate —
                // move it to tomorrow 09:30, cap re-checked then.
                Calendar c = Calendar.getInstance();
                c.setTimeInMillis(now);
                if (c.get(Calendar.HOUR_OF_DAY) >= QUIET_START_HOUR) {
                    c.add(Calendar.DAY_OF_YEAR, 1);
                }
                c.set(Calendar.HOUR_OF_DAY, 9);
                c.set(Calendar.MINUTE, 30);
                c.set(Calendar.SECOND, 0);
                entry.put("fireAt", c.getTimeInMillis());
                rest.put(entry);
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                armAlarms(ctx, rest);
                DiagnosticsLog.log("ENGAGE", "quiet hours — moved to "
                        + c.getTime() + ": " + entry.optString("title", ""));
                return;
            }
            JSONArray sent = prunedSent(p, now);
            int sentToday = 0;
            int clockSentToday = 0;
            long lastSame = 0;
            for (int i = 0; i < sent.length(); i++) {
                JSONObject e = sent.optJSONObject(i);
                if (e == null) continue;
                if (sameLocalDay(e.optLong("at", 0), now)) {
                    sentToday++;
                    if (e.optString("id", "").startsWith("clock_five:")) clockSentToday++;
                }
                if (id.equals(e.optString("id", ""))) {
                    lastSame = Math.max(lastSame, e.optLong("at", 0));
                }
            }
            if (sentToday >= perDay) {
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                DiagnosticsLog.log("ENGAGE", "dropped (owner cap " + perDay
                        + "/day reached): " + entry.optString("title", ""));
                return;
            }
            if (clockFive && clockSentToday > 0) {
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                DiagnosticsLog.log("ENGAGE", "clock-five dropped (already one today): "
                        + entry.optString("title", ""));
                return;
            }
            if (lastSame > 0 && now - lastSame < COOLDOWN_MS) {
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                DiagnosticsLog.log("ENGAGE", "dropped (14-day cooldown): " + id);
                return;
            }
            if (MainActivity.isForeground()) {
                if (clockFive) {
                    // Already listening: the nudge did its job by
                    // itself. Drop, never defer the joke an hour.
                    p.edit().putString(KEY_PLAN, rest.toString()).apply();
                    DiagnosticsLog.log("ENGAGE", "clock-five dropped (app on screen): "
                            + entry.optString("title", ""));
                    return;
                }
                // He is in Flute right now — a notification on top
                // of the open app is noise. Try again in an hour
                // (or tomorrow morning if that crosses quiet hours).
                // No defer cap: the old <2 cap popped the
                // notification onto the open app after ~2h of
                // continuous listening, breaking the guardrail.
                // The web replan on next open/foreground replaces
                // the plan anyway, so this cannot loop for days.
                long next = now + 3600L * 1000;
                if (isQuiet(next)) {
                    Calendar c = Calendar.getInstance();
                    c.setTimeInMillis(now);
                    c.add(Calendar.DAY_OF_YEAR, 1);
                    c.set(Calendar.HOUR_OF_DAY, 9);
                    c.set(Calendar.MINUTE, 30);
                    c.set(Calendar.SECOND, 0);
                    next = c.getTimeInMillis();
                }
                entry.put("fireAt", next);
                entry.put("deferCount", entry.optInt("deferCount", 0) + 1);
                rest.put(entry);
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                armAlarms(ctx, rest);
                DiagnosticsLog.log("ENGAGE", "app on screen — deferred: "
                        + entry.optString("title", ""));
                return;
            }
            boolean shown = show(ctx, entry);
            if (shown) {
                JSONObject record = new JSONObject();
                record.put("id", id);
                record.put("at", now);
                sent.put(record);
                p.edit().putString(KEY_SENT, sent.toString()).apply();
            }
            // Shown or permission-blocked, this slot is spent: do
            // not retry the same reminder later today.
            p.edit().putString(KEY_PLAN, rest.toString()).apply();
        } catch (Throwable e) {
            DiagnosticsLog.log("ENGAGE", "alarm handling failed: " + e);
        }
    }

    private static boolean show(Context ctx, JSONObject entry) {
        try {
            ensureChannel(ctx);
            String title = entry.optString("title", "Flute");
            String body = entry.optString("body", "");
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
                DiagnosticsLog.log("ENGAGE",
                        "notification NOT shown (notifications off for Flute): \"" + title + "\"");
                return false;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
                if (ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                    DiagnosticsLog.log("ENGAGE",
                            "notification NOT shown (music channel off): \"" + title + "\"");
                    return false;
                }
            }
            JSONObject payload = new JSONObject();
            payload.put("tapId", entry.optString("id", "") + "|"
                    + entry.optLong("fireAt", System.currentTimeMillis()));
            payload.put("kind", entry.optString("kind", ""));
            payload.put("title", title);
            payload.put("body", body);
            JSONObject track = entry.optJSONObject("track");
            if (track != null) payload.put("track", track);

            Intent open = new Intent(ctx, MainActivity.class);
            open.setAction("com.flute.music.ENGAGEMENT_TAP");
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            open.putExtra(EXTRA_PAYLOAD, payload.toString());
            // Night hunt 2026-12-18: 400-bucket hash collided taps
            // (second show overwrote the first notification's
            // PendingIntent → wrong song opened). Mask to 16384
            // buckets; also avoids Math.abs(Integer.MIN_VALUE).
            int requestCode = 9400 + (entry.optString("id", "").hashCode() & 0x3FFF);
            PendingIntent pi = PendingIntent.getActivity(
                    ctx, requestCode, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            // Aura-style icon (2026-12-22): small + large both the
            // Flute icon. Timing/caps/algorithm untouched — user
            // decides those later.
            NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(FluteNotificationIcon.SMALL_ICON)
                    .setLargeIcon(FluteNotificationIcon.largeIcon(ctx))
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT);
            // Night hunt 2026-12-20: id range must not overlap the
            // broadcast range (9200..109199) or the media card
            // (1001) — same id + null tag REPLACES the other
            // notification even across channels, so an engagement
            // reminder could silently eat an unread announcement
            // (and vice versa). 200000..1248575 is disjoint.
            int notifId = 200000 + (entry.optString("id", "").hashCode() & 0xFFFFF);
            nm.notify(notifId, builder.build());
            DiagnosticsLog.log("ENGAGE", "notification shown: \"" + title + "\"");
            return true;
        } catch (Throwable e) {
            DiagnosticsLog.log("ENGAGE", "notification failed: " + e);
            return false;
        }
    }

    /** Owner test button: immediate, does not count toward cap or
     *  cooldown, clearly labelled as a test. */
    static boolean showTest(Context ctx) {
        try {
            JSONObject entry = new JSONObject();
            entry.put("id", "test:" + System.currentTimeMillis());
            entry.put("kind", "test");
            entry.put("title", "Music notifications are on");
            entry.put("body", "Test — real ones are picked from your taste, "
                    + "a few a day at most, never at night. Tap opens Flute.");
            entry.put("fireAt", System.currentTimeMillis());
            return show(ctx, entry);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** JSON for the owner card + web cooldown merge. */
    static String statusJson(Context ctx) {
        try {
            SharedPreferences p = prefs(ctx);
            long now = System.currentTimeMillis();
            JSONArray plan = loadArray(p, KEY_PLAN);
            long nextAt = 0;
            int scheduled = 0;
            for (int i = 0; i < plan.length(); i++) {
                JSONObject e = plan.optJSONObject(i);
                if (e == null) continue;
                long fireAt = e.optLong("fireAt", 0);
                if (fireAt > now) {
                    scheduled++;
                    if (nextAt == 0 || fireAt < nextAt) nextAt = fireAt;
                }
            }
            JSONArray sent = prunedSent(p, now);
            int sentToday = 0;
            int clockSentToday = 0;
            JSONObject notifiedAt = new JSONObject();
            for (int i = 0; i < sent.length(); i++) {
                JSONObject e = sent.optJSONObject(i);
                if (e == null) continue;
                if (sameLocalDay(e.optLong("at", 0), now)) {
                    sentToday++;
                    if (e.optString("id", "").startsWith("clock_five:")) clockSentToday++;
                }
                String id = e.optString("id", "");
                if (!id.isEmpty()) {
                    notifiedAt.put(id, Math.max(
                            notifiedAt.optLong(id, 0), e.optLong("at", 0)));
                }
            }
            JSONObject out = new JSONObject();
            out.put("enabled", p.getBoolean(KEY_ENABLED, true));
            out.put("perDay", p.getInt(KEY_PER_DAY, 2));
            out.put("scheduled", scheduled);
            out.put("sentToday", sentToday);
            out.put("clockSentToday", clockSentToday);
            out.put("nextAt", nextAt);
            out.put("notifiedAt", notifiedAt);
            return out.toString();
        } catch (Throwable ignored) {
            return "{}";
        }
    }

    static void storePendingTap(Context ctx, String payload) {
        try {
            if (ctx == null || payload == null || payload.isEmpty()) return;
            prefs(ctx).edit().putString(KEY_PENDING_TAP, payload).apply();
        } catch (Throwable ignored) {
        }
    }

    static String consumePendingTap(Context ctx) {
        try {
            if (ctx == null) return "";
            SharedPreferences p = prefs(ctx);
            String payload = p.getString(KEY_PENDING_TAP, "");
            if (payload != null && !payload.isEmpty()) {
                p.edit().remove(KEY_PENDING_TAP).apply();
                return payload;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    static boolean hasPendingTap(Context ctx) {
        try {
            String payload = prefs(ctx).getString(KEY_PENDING_TAP, "");
            return payload != null && !payload.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
