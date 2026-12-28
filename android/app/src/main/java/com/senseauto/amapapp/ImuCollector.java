package com.senseauto.amapapp;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.HandlerThread;
import android.util.Log;

import java.util.concurrent.atomic.AtomicLong;

/** 采集加速度计、陀螺仪和磁力计，以陀螺仪采样时间组帧，最高约 100 Hz。 */
public final class ImuCollector implements SensorEventListener {
    private static final String TAG = "ImuCollector";
    /** 加速度计/陀螺仪请求周期 10 ms（100 Hz）。部分机型按 FASTEST 会输出 500 Hz，发送侧再按时间戳节流。 */
    private static final int PERIOD_US = 10_000;
    /** 组帧发送的最小间隔，纳秒。 */
    private static final long MIN_SEND_INTERVAL_NS = 9_500_000L;

    public interface Listener {
        void onImuSample(long tNs, float ax, float ay, float az,
                         float gx, float gy, float gz,
                         float heading, float roll, float pitch, int attitudeSrc);
    }

    private final SensorManager sm;
    private final NetTransport tx;
    private final HandlerThread thread;
    private volatile Listener listener;
    private long lastSendNs = 0;

    private final float[] acc = new float[3];
    private final float[] gyr = new float[3];
    private final float[] mag = new float[3];
    private final float[] rot = new float[9];
    private final float[] ori = new float[3];
    private volatile boolean hasAcc = false;
    private volatile boolean hasMag = false;
    private volatile boolean hasRotVec = false;
    public volatile int attitudeSrc = 0;
    private int seq = 0;

    public final AtomicLong count = new AtomicLong();
    public volatile float lastAx, lastAy, lastAz, lastGx, lastGy, lastGz;
    public volatile float lastHeading, lastRoll, lastPitch;

    public ImuCollector(Context ctx, NetTransport tx, HandlerThread thread) {
        this.sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        this.tx = tx;
        this.thread = thread;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void start() {
        Sensor a = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor g = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        Sensor m = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        Sensor rv = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (a == null || g == null) {
            Log.e(TAG, "missing accelerometer or gyroscope");
            return;
        }
        lastSendNs = 0;
        android.os.Handler h = new android.os.Handler(thread.getLooper());
        sm.registerListener(this, a, PERIOD_US, h);
        sm.registerListener(this, g, PERIOD_US, h);
        if (m != null) sm.registerListener(this, m, PERIOD_US, h);
        if (rv != null) sm.registerListener(this, rv, SensorManager.SENSOR_DELAY_GAME, h);
    }

    public void stop() {
        sm.unregisterListener(this);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        switch (e.sensor.getType()) {
            case Sensor.TYPE_ACCELEROMETER:
                acc[0] = e.values[0]; acc[1] = e.values[1]; acc[2] = e.values[2];
                hasAcc = true;
                lastAx = acc[0]; lastAy = acc[1]; lastAz = acc[2];
                return;
            case Sensor.TYPE_GYROSCOPE:
                gyr[0] = e.values[0]; gyr[1] = e.values[1]; gyr[2] = e.values[2];
                lastGx = gyr[0]; lastGy = gyr[1]; lastGz = gyr[2];
                break;
            case Sensor.TYPE_MAGNETIC_FIELD:
                mag[0] = e.values[0]; mag[1] = e.values[1]; mag[2] = e.values[2];
                hasMag = true;
                return;
            case Sensor.TYPE_ROTATION_VECTOR:
                updateAttitudeFromRotVec(e.values);
                return;
            default:
                return;
        }
        if (!hasAcc) return;
        // 部分机型即使请求 10 ms 周期仍按 500 Hz 回调，按事件时间戳节流到约 100 Hz 再发送
        long t = e.timestamp;
        long now = TimeSource.nowNs();
        if (t <= 0 || t > now || now - t > 500_000_000L) return;
        if (lastSendNs != 0 && t - lastSendNs < MIN_SEND_INTERVAL_NS) return;
        lastSendNs = t;
        if (!hasRotVec) updateAttitudeFromAccMag();
        int src = hasRotVec ? 1 : (hasMag ? 2 : 3);
        byte[] f = Protocol.imu(seq++, t, acc[0], acc[1], acc[2], gyr[0], gyr[1], gyr[2],
                hasMag, src, lastHeading, lastRoll, lastPitch, mag[0], mag[1], mag[2]);
        tx.send(Protocol.T_IMU, f);
        count.incrementAndGet();
        Listener l = listener;
        if (l != null) {
            try {
                l.onImuSample(t, acc[0], acc[1], acc[2], gyr[0], gyr[1], gyr[2],
                        lastHeading, lastRoll, lastPitch, src);
            } catch (Throwable ignore) {
            }
        }
    }

    private void updateAttitudeFromRotVec(float[] v) {
        try {
            SensorManager.getRotationMatrixFromVector(rot, v);
            SensorManager.getOrientation(rot, ori);
            lastHeading = normDeg((float) Math.toDegrees(ori[0]));
            lastPitch = (float) Math.toDegrees(ori[1]);
            lastRoll = (float) Math.toDegrees(ori[2]);
            hasRotVec = true;
            attitudeSrc = 1;
        } catch (Throwable ignore) {
            hasRotVec = false;
        }
    }

    /** 无旋转矢量时：加计+磁力求姿态；只有加计时只求 roll/pitch，heading 置 0。 */
    private void updateAttitudeFromAccMag() {
        if (hasMag && SensorManager.getRotationMatrix(rot, null, acc, mag)) {
            SensorManager.getOrientation(rot, ori);
            lastHeading = normDeg((float) Math.toDegrees(ori[0]));
            lastPitch = (float) Math.toDegrees(ori[1]);
            lastRoll = (float) Math.toDegrees(ori[2]);
            attitudeSrc = 2;
            return;
        }
        double ax = acc[0], ay = acc[1], az = acc[2];
        lastRoll = (float) Math.toDegrees(Math.atan2(ay, az));
        lastPitch = (float) Math.toDegrees(Math.atan2(-ax, Math.sqrt(ay * ay + az * az)));
        lastHeading = 0f;
        attitudeSrc = 3;
    }

    private static float normDeg(float d) {
        d %= 360f;
        if (d < 0) d += 360f;
        return d;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}
}
