package com.flute.music;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/**
 * Shake to change song (2026-12-25, user: Settings toggle,
 * default OFF). Native sensor, web sirf toggle dikhata hai.
 *
 * Galti se na ho isliye teen bandish:
 *  - Threshold uncha: gravity hata kar linear acceleration
 *    16 m/s2 se upar (halka hilna/chalna ~2-5, jeb me phone
 *    ~5-10, asal shake 20+).
 *  - Do peak 700ms ke andar chahiye (ek jhatka girne/rakhne
 *    ka ho sakta hai, shake me aage-peeche do jhatke hote hain).
 *  - Cooldown 3s: ek shake par ek hi Next, lagatar skip nahi.
 *
 * Battery halki: listener sirf toggle ON par register hota
 * hai, SENSOR_DELAY_UI + 200ms batching. OFF/destroy par
 * unregister pakka. Screen off par bhi kaam karta hai jab
 * service zinda hai (gaana baj raha ho tabhi callback Next
 * karta hai — service check karta hai, paused par shake
 * kuch nahi karta taaki jeb me gaana shuru na ho jaye).
 */
final class FluteShakeNext implements SensorEventListener {

    interface OnShake { void onShake(); }

    private static final float THRESHOLD = 16.0f;
    private static final long DOUBLE_PEAK_MS = 700L;
    private static final long COOLDOWN_MS = 3_000L;

    private final SensorManager sensorManager;
    private final Sensor accelerometer;
    private final OnShake callback;
    private boolean registered = false;
    private final float[] gravity = new float[3];
    private boolean gravitySeeded = false;
    private long firstPeakAtMs = 0L;
    private long lastShakeAtMs = 0L;

    FluteShakeNext(Context ctx, OnShake callback) {
        this.callback = callback;
        SensorManager sm = null;
        Sensor acc = null;
        try {
            sm = (SensorManager) ctx.getApplicationContext()
                    .getSystemService(Context.SENSOR_SERVICE);
            if (sm != null) {
                acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            }
        } catch (Throwable ignored) {
        }
        this.sensorManager = sm;
        this.accelerometer = acc;
    }

    boolean available() {
        return sensorManager != null && accelerometer != null;
    }

    synchronized void start() {
        if (registered || !available()) return;
        try {
            registered = sensorManager.registerListener(this,
                    accelerometer, SensorManager.SENSOR_DELAY_UI,
                    200_000);
        } catch (Throwable ignored) {
            registered = false;
        }
    }

    synchronized void stop() {
        if (!registered) return;
        try {
            sensorManager.unregisterListener(this);
        } catch (Throwable ignored) {
        }
        registered = false;
        firstPeakAtMs = 0L;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        try {
            if (event == null || event.values == null
                    || event.values.length < 3) return;
            if (!gravitySeeded) {
                System.arraycopy(event.values, 0, gravity, 0, 3);
                gravitySeeded = true;
                return;
            }
            // Low-pass gravity, baaki linear acceleration.
            float alpha = 0.8f;
            float lx = 0f, ly = 0f, lz = 0f;
            float[] linear = new float[3];
            for (int i = 0; i < 3; i++) {
                gravity[i] = alpha * gravity[i]
                        + (1f - alpha) * event.values[i];
                linear[i] = event.values[i] - gravity[i];
            }
            lx = linear[0]; ly = linear[1]; lz = linear[2];
            float magnitude = (float) Math.sqrt(
                    lx * lx + ly * ly + lz * lz);
            if (magnitude < THRESHOLD) return;
            long now = System.currentTimeMillis();
            if (now - lastShakeAtMs < COOLDOWN_MS) return;
            if (firstPeakAtMs == 0L
                    || now - firstPeakAtMs > DOUBLE_PEAK_MS) {
                firstPeakAtMs = now;
                return;
            }
            // Dusra peak samay par — asal shake.
            firstPeakAtMs = 0L;
            lastShakeAtMs = now;
            if (callback != null) callback.onShake();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
