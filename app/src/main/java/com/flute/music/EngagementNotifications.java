package com.flute.music;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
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
    // Badi alerting shape ka alag channel (2026-12-24 user:
    // Aura jaisi badi alerting, Snooze ki jagah Play). Purana
    // channel IMPORTANCE_DEFAULT par freeze hai — heads-up ke
    // liye naya HIGH channel zaroori hai. Media card channel/
    // design/heart isse bilkul alag, untouched. Config alert
    // off ho to purana channel + purani shape hi chalti hai.
    static final String ALERT_CHANNEL_ID = "flute_alert_v1";
    static final String ACTION_FIRE = "com.flute.music.ENGAGEMENT_FIRE";
    static final String EXTRA_ID = "engagement_id";
    static final String EXTRA_PAYLOAD = "engagement_payload";
    static final String PREFS = "flute_engagement";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_PER_DAY = "per_day";
    private static final String KEY_PLAN = "plan_json";
    private static final String KEY_SENT = "sent_json";
    private static final String KEY_LAST_OPEN = "last_open_at";
    static final String KEY_PENDING_TAP = "pending_tap";
    private static final int REQUEST_BASE = 9300;
    private static final int MAX_PLAN = 12; // owner cap max 3/day x 3 days + slack
    // Timings web se (2026-12-24, user: "notification timings
    // bagera web se hi change ho jani chaiye"): slot windows web
    // plan me aate hain; quiet/suppression/cooldown/late-night
    // start web config (Firestore fluteConfig/engagement.timings)
    // se bridge par aakar prefs me save hote hain. Ye constants
    // sirf FALLBACK default hain — web se badlo, bina APK update
    // ke agle app-open sync se asar. Har value clamp hoti hai,
    // galat config par default, kabhi crash/spam nahi.
    private static final String KEY_TIMINGS = "timings_json";
    // Alert config web se (bridge V3): enabled/headsUp/playLabel.
    // Text (title/body) plan me hi config se aata hai. Ye prefs
    // fire-time par padhe jate hain; na mile to fallback default
    // (badi shape on, heads-up on, "▶ Play") — purana web bhi
    // naye APK par badi shape dega, text uske plan wala.
    private static final String KEY_ALERT = "alert_json";

    private static JSONObject alertConfig(Context ctx) {
        try {
            String raw = prefs(ctx).getString(KEY_ALERT, null);
            if (raw != null && !raw.isEmpty()) return new JSONObject(raw);
        } catch (Throwable ignored) {}
        return new JSONObject();
    }

    static boolean alertEnabled(Context ctx) {
        JSONObject a = alertConfig(ctx);
        return !a.has("enabled") || a.optBoolean("enabled", true);
    }

    static boolean alertHeadsUp(Context ctx) {
        JSONObject a = alertConfig(ctx);
        return !a.has("headsUp") || a.optBoolean("headsUp", true);
    }

    static String alertPlayLabel(Context ctx) {
        String label = alertConfig(ctx).optString("playLabel", "").trim();
        if (label.isEmpty() || label.length() > 24) return "▶ Play";
        return label;
    }
    private static final long DEFAULT_COOLDOWN_MS = 14L * 24 * 3600 * 1000;
    private static final int DEFAULT_QUIET_START_HOUR = 22;
    private static final int DEFAULT_QUIET_END_HOUR = 8;
    private static final long DEFAULT_SUPPRESS_OPEN_MS = 3L * 3600 * 1000;

    private static JSONObject timings(Context ctx) {
        try {
            String raw = prefs(ctx).getString(KEY_TIMINGS, null);
            if (raw != null && !raw.isEmpty()) return new JSONObject(raw);
        } catch (Throwable ignored) {}
        return new JSONObject();
    }

    private static int clampInt(int v, int lo, int hi, int dflt) {
        return (v < lo || v > hi) ? dflt : v;
    }

    static int quietStartHour(Context ctx) {
        return clampInt(timings(ctx).optInt("quietStartHour",
                DEFAULT_QUIET_START_HOUR), 0, 23, DEFAULT_QUIET_START_HOUR);
    }

    static int quietEndHour(Context ctx) {
        return clampInt(timings(ctx).optInt("quietEndHour",
                DEFAULT_QUIET_END_HOUR), 0, 23, DEFAULT_QUIET_END_HOUR);
    }

    static long cooldownMs(Context ctx) {
        int days = clampInt(timings(ctx).optInt("cooldownDays", 14),
                1, 60, 14);
        return days * 24L * 3600 * 1000;
    }

    static long suppressOpenMs(Context ctx) {
        double h = timings(ctx).optDouble("suppressOpenHours", 3);
        if (h < 0 || h > 24) h = 3;
        return (long) (h * 3600 * 1000);
    }

    /** Late-night window start (minutes of day) web timings se,
     *  default 22:30. Slot window web plan banata hai; native
     *  sirf quiet-exception ki seema yahan se padhta hai. */
    static int lateNightStartMin(Context ctx) {
        try {
            JSONObject slots = timings(ctx).optJSONObject("slots");
            JSONObject ln = slots != null
                    ? slots.optJSONObject("late_night") : null;
            String start = ln != null ? ln.optString("start", "") : "";
            String[] parts = start.split(":");
            if (parts.length == 2) {
                int mins = Integer.parseInt(parts[0]) * 60
                        + Integer.parseInt(parts[1]);
                if (mins >= 18 * 60 && mins < 24 * 60) return mins;
            }
        } catch (Throwable ignored) {}
        return 22 * 60 + 30;
    }

    private EngagementNotifications() {}

    static void ensureChannel(Context ctx) {
        try {
            if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel existing = nm.getNotificationChannel(CHANNEL_ID);
            if (existing != null) {
                // Channel sound/importance phone par pehli baar
                // banne par freeze ho jate hain — code se badle
                // nahi ja sakte, aur user ki setting ulta karna
                // breach hoga. Sirf sach log karo taaki "sound
                // nahi aaya" ki wajah diagnostics me dikhe.
                if (existing.getSound() == null
                        || existing.getImportance()
                                < NotificationManager.IMPORTANCE_DEFAULT) {
                    DiagnosticsLog.log("ENGAGE", "channel sound/importance"
                            + " phone par band/low hai (sound="
                            + existing.getSound() + " importance="
                            + existing.getImportance() + ") — Settings >"
                            + " Apps > Flute > Notifications > Music for"
                            + " you me sound on karo");
                }
                return;
            }
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Music for you",
                    NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("New songs from singers you follow and favourites from your taste");
            // Sound sahi (2026-12-24): pehle channel bina explicit
            // sound ke banta tha — kuch OEM builds par aisi channel
            // silent reh jati hai. Ab default notification sound
            // + vibration saaf taur par. Media card isse alag hai,
            // wo silent hi rehta hai (gaana bajte hue awaaz nahi).
            ch.setSound(RingtoneManager.getDefaultUri(
                            RingtoneManager.TYPE_NOTIFICATION),
                    new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build());
            ch.enableVibration(true);
            nm.createNotificationChannel(ch);
        } catch (Throwable e) {
            // Audit 2026-12-22: channel fail chup tha — notification
            // gayab hota aur log me wajah nahi dikhti thi.
            try { DiagnosticsLog.log("ENGAGE", "channel create failed: " + e); } catch (Throwable ignored) {}
        }
    }

    /** Alert channel: HIGH importance = screen par heads-up
     *  alert (Aura alarm jaisa), sound+vibration explicit.
     *  Channel ek baar banne par freeze — user ne band/low kiya
     *  ho to code ulta nahi karega, sirf log me sach. */
    static void ensureAlertChannel(Context ctx) {
        try {
            if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel existing =
                    nm.getNotificationChannel(ALERT_CHANNEL_ID);
            if (existing != null) {
                if (existing.getSound() == null
                        || existing.getImportance()
                                < NotificationManager.IMPORTANCE_HIGH) {
                    DiagnosticsLog.log("ENGAGE", "alert channel sound/"
                            + "importance phone par band/low hai (sound="
                            + existing.getSound() + " importance="
                            + existing.getImportance() + ") — Settings >"
                            + " Apps > Flute > Notifications > Music alert"
                            + " me on karo, tab tak normal notification"
                            + " jayegi");
                }
                return;
            }
            NotificationChannel ch = new NotificationChannel(
                    ALERT_CHANNEL_ID, "Music alert",
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Badi alerting notification — pasandeeda gaana, Play button ke saath");
            ch.setSound(RingtoneManager.getDefaultUri(
                            RingtoneManager.TYPE_NOTIFICATION),
                    new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build());
            ch.enableVibration(true);
            ch.setLockscreenVisibility(
                    android.app.Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        } catch (Throwable e) {
            try { DiagnosticsLog.log("ENGAGE", "alert channel create failed: " + e); } catch (Throwable ignored) {}
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** MainActivity.onStart stamps every app open — smart
     *  suppression (opened <3h ago = skip) and the inactivity
     *  copy swap (unopened 24h+) both read this. */
    static void noteAppOpened(Context ctx) {
        try {
            if (ctx != null) prefs(ctx).edit()
                    .putLong(KEY_LAST_OPEN, System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {}
    }

    static long lastOpenAt(Context ctx) {
        try { return prefs(ctx).getLong(KEY_LAST_OPEN, 0); }
        catch (Throwable ignored) { return 0; }
    }

    /** Late-night is the ONE deliberate quiet-hours exception
     *  (22:30-23:59, owner asked for the slot 2026-12-23). */
    private static boolean isLateNightSlot(Context ctx, JSONObject e, long at) {
        if (!"late_night".equals(e.optString("slot", ""))) return false;
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(at);
        int mins = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        return mins >= lateNightStartMin(ctx);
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
        schedule(ctx, planJson, enabled, perDay, null);
    }

    static synchronized void schedule(Context ctx, String planJson,
                                      boolean enabled, int perDay,
                                      String timingsJson) {
        schedule(ctx, planJson, enabled, perDay, timingsJson, null);
    }

    static synchronized void schedule(Context ctx, String planJson,
                                      boolean enabled, int perDay,
                                      String timingsJson,
                                      String alertJson) {
        // Alert config pehle save: is plan ki notification bhi
        // nayi shape/label se jaye. Galat JSON = purana/default.
        try {
            if (ctx != null && alertJson != null && !alertJson.isEmpty()) {
                new JSONObject(alertJson); // validate
                prefs(ctx).edit().putString(KEY_ALERT, alertJson).apply();
                DiagnosticsLog.log("ENGAGE",
                        "alert config web se update: " + alertJson);
            }
        } catch (Throwable e) {
            DiagnosticsLog.log("ENGAGE",
                    "alert JSON galat, default chalega: " + e);
        }
        // Web timings pehle save karo taaki is plan ki quiet
        // jaanch bhi naye timings se ho. Galat JSON = purane/
        // default timings, plan phir bhi banta hai.
        try {
            if (ctx != null && timingsJson != null
                    && !timingsJson.isEmpty()) {
                new JSONObject(timingsJson); // validate
                prefs(ctx).edit().putString(KEY_TIMINGS, timingsJson)
                        .apply();
                DiagnosticsLog.log("ENGAGE",
                        "timings web se update: " + timingsJson);
            }
        } catch (Throwable e) {
            DiagnosticsLog.log("ENGAGE",
                    "timings JSON galat, default chalega: " + e);
        }
        try {
            if (ctx == null) return;
            ensureChannel(ctx);
            // Owner cap is one of Off/1/2/3/5 — anything else is a
            // web bug and fails CLOSED (off), never a bigger cap.
            // (Web planEngagement already returns [] for invalid
            // values; native must not trust the bridge blindly.)
            if (perDay == 5) perDay = 3; // legacy cap clamps to new max
            if (perDay != 0 && perDay != 1 && perDay != 2
                    && perDay != 3) {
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
                    if (isQuiet(ctx, fireAt) && !isLateNightSlot(ctx, e, fireAt)) continue;
                    JSONObject clean = new JSONObject();
                    clean.put("id", id);
                    clean.put("kind", e.optString("kind", ""));
                    clean.put("slot", e.optString("slot", ""));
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
                        && !isQuiet(ctx, now + 15L * 60 * 1000)) {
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

    static boolean isQuiet(Context ctx, long at) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(at);
        int h = c.get(Calendar.HOUR_OF_DAY);
        int start = quietStartHour(ctx);
        int end = quietEndHour(ctx);
        // Raat wala aam case start>end (22->8). Owner ulta set
        // kare to bhi matlab saaf rahe, kabhi hamesha-quiet nahi
        // jab tak start==end na ho (wo bhi quiet nahi mana jata).
        if (start == end) return false;
        return start > end ? (h >= start || h < end)
                : (h >= start && h < end);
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
            if (isQuiet(ctx, now) && !isLateNightSlot(ctx, entry, now)) {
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
                if (c.get(Calendar.HOUR_OF_DAY) >= quietStartHour(ctx)) {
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
            if (lastSame > 0 && now - lastSame < cooldownMs(ctx)) {
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                DiagnosticsLog.log("ENGAGE", "dropped (cooldown " + (cooldownMs(ctx) / 86400000L) + "-day): " + id);
                return;
            }
            // Smart suppression (2026-12-23): audio baj raha ho ya
            // app pichhle 3 ghante me khula ho to ENGAGE mat bhejo.
            // Playing state is READ ONLY here — playback service /
            // ExoPlayer / media card untouched.
            boolean playing = false;
            try {
                playing = FlutePlaybackService.isActuallyPlaying();
            } catch (Throwable ignored) {}
            long lastOpen = lastOpenAt(ctx);
            if (playing || (lastOpen > 0 && now - lastOpen < suppressOpenMs(ctx))) {
                p.edit().putString(KEY_PLAN, rest.toString()).apply();
                DiagnosticsLog.log("ENGAGE", "suppressed ("
                        + (playing ? "audio playing" : "app opened recently (suppression window)")
                        + "): " + entry.optString("title", ""));
                return;
            }
            // Inactivity copy: app 24h+ se nahi khula to slot copy
            // ki jagah personal/FOMO hook, gaana wahi rehta hai.
            if (lastOpen > 0 && now - lastOpen >= 24L * 3600 * 1000
                    && !clockFive) {
                JSONObject trackObj = entry.optJSONObject("track");
                String song = trackObj != null
                        ? trackObj.optString("title", "") : "";
                String[][] hooks = {
                    {"Queue khali padi hai...",
                     "\"" + song + "\" aur naye tracks aapke taste ke hisaab se ready hain."},
                    {"Flute yaad kar raha hai 🎧",
                     "\"" + song + "\" wahi se shuru karein jahan chhoda tha?"},
                    {"Kuch din ho gaye...",
                     "\"" + song + "\" aur aapke pasandeeda gaane wait kar rahe hain."},
                };
                int hi = (int) ((now / (24L * 3600 * 1000)) % hooks.length);
                if (!song.isEmpty()) {
                    entry.put("title", hooks[hi][0]);
                    entry.put("body", hooks[hi][1]);
                }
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
                if (isQuiet(ctx, next)) {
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
            // Slot spent either way; sent ledger records only on
            // a proven show (cover fetch is async, 3s timeout).
            p.edit().putString(KEY_PLAN, rest.toString()).apply();
            final JSONArray sentFinal = sent;
            showAsync(ctx, entry, shown -> {
                if (!shown) return;
                synchronized (EngagementNotifications.class) {
                    try {
                        JSONObject record = new JSONObject();
                        record.put("id", id);
                        record.put("at", System.currentTimeMillis());
                        sentFinal.put(record);
                        prefs(ctx).edit()
                                .putString(KEY_SENT, sentFinal.toString()).apply();
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable e) {
            DiagnosticsLog.log("ENGAGE", "alarm handling failed: " + e);
        }
    }

    interface ShownCallback { void onShown(boolean shown); }

    /** HD cover: googleusercontent size bump + iTunes 600px. */
    private static String hdArtworkUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            String u = url.replaceAll("=w\\d+-h\\d+", "=w544-h544")
                    .replaceAll("=s\\d+", "=s544")
                    .replace("100x100bb", "600x600bb")
                    .replace("60x60bb", "600x600bb")
                    .replace("30x30bb", "600x600bb");
            return u;
        } catch (Throwable ignored) { return url; }
    }

    /** Async cover fetch, hard 3s timeout. Null on any failure —
     *  caller falls back to the Flute icon only then. */
    private static Bitmap fetchCover(String url) {
        HttpURLConnection conn = null;
        try {
            if (url == null || url.isEmpty()) return null;
            conn = (HttpURLConnection) new URL(hdArtworkUrl(url)).openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() != 200) return null;
            // Hunt 2026-12-23: decodeStream on an unbounded body —
            // artworkUrl comes from the web plan, and one huge /
            // hostile image decoded at full size could OOM the
            // process from a background alarm. Bounded read (2MB)
            // + sampled decode to <=1024px, same shape as
            // KeepAliveService's artwork loader.
            byte[] bytes;
            try (InputStream in = conn.getInputStream()) {
                java.io.ByteArrayOutputStream out =
                        new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 2 * 1024 * 1024) return null;
                }
                bytes = out.toByteArray();
            }
            // Data-usage: yahan download bytes asal me haath
            // me hain, isliye artworkBytes me sachhe gine jate
            // hain (notification loader wale sirf loads ginte).
            FluteDataUsage.noteArtworkBytes(bytes.length);
            FluteDataUsage.noteHostBytes(url, bytes.length);
            FluteDataUsage.noteArtworkLoad();
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth < 32 || bounds.outHeight < 32) return null;
            int sample = 1;
            while (bounds.outWidth / sample > 1024
                    || bounds.outHeight / sample > 1024) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.length, opts);
            if (bmp == null || bmp.getWidth() < 32) return null;
            return bmp;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static void showAsync(Context ctx, JSONObject entry,
                                  ShownCallback cb) {
        // Permission/channel pre-checks stay synchronous so a
        // blocked slot reports honestly without a thread.
        try {
            ensureChannel(ctx);
            if (alertEnabled(ctx) && alertHeadsUp(ctx)) {
                ensureAlertChannel(ctx);
            }
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null
                    || !NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
                DiagnosticsLog.log("ENGAGE",
                        "notification NOT shown (notifications off): \""
                                + entry.optString("title", "") + "\"");
                cb.onShown(false);
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Jo channel asal me use hoga wahi check karo:
                // alert on+headsUp = alert channel, warna purana.
                // Alert channel band ho to notification gayab nahi
                // hogi — post() normal channel par gir jayega.
                boolean useAlert = alertEnabled(ctx) && alertHeadsUp(ctx);
                NotificationChannel ch = nm.getNotificationChannel(
                        useAlert ? ALERT_CHANNEL_ID : CHANNEL_ID);
                if (ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE
                        && !useAlert) {
                    DiagnosticsLog.log("ENGAGE",
                            "notification NOT shown (music channel off): \""
                                    + entry.optString("title", "") + "\"");
                    cb.onShown(false);
                    return;
                }
            }
        } catch (Throwable e) {
            DiagnosticsLog.log("ENGAGE", "notification pre-check failed: " + e);
            cb.onShown(false);
            return;
        }
        final Context appCtx = ctx.getApplicationContext();
        new Thread(() -> {
            boolean shown = false;
            try {
                JSONObject track = entry.optJSONObject("track");
                Bitmap cover = track != null
                        ? fetchCover(track.optString("artworkUrl", "")) : null;
                shown = post(appCtx, entry, cover);
            } catch (Throwable e) {
                DiagnosticsLog.log("ENGAGE", "notification failed: " + e);
            }
            cb.onShown(shown);
        }, "flute-engage-cover").start();
    }

    private static boolean post(Context ctx, JSONObject entry, Bitmap cover) {
        try {
            ensureChannel(ctx);
            boolean alert = alertEnabled(ctx);
            boolean headsUp = alert && alertHeadsUp(ctx);
            if (headsUp) ensureAlertChannel(ctx);
            String title = entry.optString("title", "Flute");
            String body = entry.optString("body", "");
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            JSONObject payload = new JSONObject();
            payload.put("tapId", entry.optString("id", "") + "|"
                    + entry.optLong("fireAt", System.currentTimeMillis()));
            payload.put("kind", entry.optString("kind", ""));
            payload.put("slot", entry.optString("slot", ""));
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
            // Hunt 2026-12-23: 14-bit request codes collided across
            // songs; PendingIntent identity ignores extras, so a
            // collision overwrote the older notification's tap
            // payload (tap played the newer song). 18-bit, and the
            // Play-Now code lives in its own band below.
            int requestCode = 9400 + (entry.optString("id", "").hashCode() & 0x3FFFF);
            PendingIntent pi = PendingIntent.getActivity(
                    ctx, requestCode, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            // Song HD cover as large icon; Flute icon ONLY when the
            // cover fetch failed/timed out. Small icon stays the
            // safe-zone monochrome Flute silhouette. Own channel,
            // media card untouched.
            // Badi alerting shape (2026-12-24 user, Aura jaisi):
            // badi photo right (largeIcon cover, fail par Flute
            // bold-circle logo), expanded me BigPicture wahi
            // photo badi, neeche Play action (Snooze NAHI).
            // Alert config off = purani shape (BigText, normal
            // channel). Heads-up on = alert channel, lekin wo
            // channel user ne band kiya ho to normal channel par
            // gir jao — notification gayab kabhi nahi.
            String channelId = CHANNEL_ID;
            if (headsUp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel alertCh =
                        nm.getNotificationChannel(ALERT_CHANNEL_ID);
                if (alertCh != null && alertCh.getImportance()
                        != NotificationManager.IMPORTANCE_NONE) {
                    channelId = ALERT_CHANNEL_ID;
                }
            }
            Bitmap large = cover != null ? cover
                    : FluteNotificationIcon.largeIcon(ctx);
            NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, channelId)
                    .setSmallIcon(FluteNotificationIcon.SMALL_ICON)
                    .setLargeIcon(large)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .setCategory(alert
                            ? NotificationCompat.CATEGORY_ALARM
                            : NotificationCompat.CATEGORY_RECOMMENDATION)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
            if (alert) {
                // 2026-12-29 user: expanded picture me original
                // note logo, pura dikhe. Cover ho to cover hi
                // badi photo; cover na ho (test/fallback) to
                // wide-canvas logo — square art BigPicture me
                // upar-neeche kat jata tha.
                Bitmap big = cover != null ? cover
                        : FluteNotificationIcon.bigPictureLogo();
                builder.setStyle(new NotificationCompat.BigPictureStyle()
                        .bigPicture(big)
                        .bigLargeIcon((Bitmap) null)
                        .setSummaryText(body));
            } else {
                builder.setStyle(new NotificationCompat.BigTextStyle()
                        .bigText(body));
            }
            builder
                    // Pre-Oreo phones par channel hota hi nahi —
                    // bina defaults ke notification silent jati thi.
                    // Oreo+ par channel ki sound hi chalti hai,
                    // ye defaults ignore hote hain (double nahi).
                    .setDefaults(NotificationCompat.DEFAULT_SOUND
                            | NotificationCompat.DEFAULT_VIBRATE)
                    .setOnlyAlertOnce(true)
                    .setPriority(headsUp
                            ? NotificationCompat.PRIORITY_HIGH
                            : NotificationCompat.PRIORITY_DEFAULT);
            if (track != null) {
                // Play Now: same payload PendingIntent as body tap —
                // opens Flute and immediately plays THIS song
                // (web manager consumes the tap payload), never an
                // empty home screen. Distinct request code so the
                // two intents never overwrite each other.
                PendingIntent playPi = PendingIntent.getActivity(
                        ctx, requestCode + 300000, open,
                        PendingIntent.FLAG_UPDATE_CURRENT
                                | PendingIntent.FLAG_IMMUTABLE);
                // Play button neeche (Snooze ki jagah, user
                // 2026-12-24). Label web-config se, default ▶ Play.
                builder.addAction(android.R.drawable.ic_media_play,
                        alertPlayLabel(ctx), playPi);
            }
            int notifId = 200000 + (entry.optString("id", "").hashCode() & 0xFFFFF);
            nm.notify(notifId, builder.build());
            DiagnosticsLog.log("ENGAGE", "notification shown: \"" + title
                    + "\" cover=" + (cover != null ? "song" : "flute-icon-fallback")
                    + " shape=" + (alert ? "badi-alerting" : "normal")
                    + " channel=" + channelId);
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
            showAsync(ctx, entry, shown -> {});
            return true;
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
