package com.senseauto.amapapp;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 手机端轻量 INS：以 GCJ-02 定位（高德融合或原生 GNSS 转 GCJ-02）为观测，
 * 用旋转矢量航向与定位速度在 IMU 事件上高频递推，输出 50 Hz GCJ-02 位姿。
 * 无定位时继续按最后速度/航向递推并增加误差估计，属于航位推算而非纯惯性积分。
 */
public final class InsTracker implements ImuCollector.Listener {
    private static final double M_PER_DEG_LAT = 111319.49079327358;
    private static final long OUT_INTERVAL_NS = 20_000_000L; // 50 Hz
    private static final double A = 6378245.0;
    private static final double EE = 0.00669342162296594323;

    private final NetTransport tx;
    private int locSeq = 0;
    private int insSeq = 0;

    private boolean initialized = false;
    private double lat = 0, lon = 0;
    private float speed = 0f;
    private float headingDeg = 0f;
    private boolean hasImuHeading = false;
    private float baseAcc = 20f;
    private int fixSource = 0;
    private long lastFixNs = 0;
    private long lastImuNs = 0;
    private long lastOutNs = 0;
    private long lastUtcMs = 0;

    public final AtomicLong fixCount = new AtomicLong();
    public final AtomicLong insCount = new AtomicLong();

    public InsTracker(NetTransport tx) {
        this.tx = tx;
    }

    /**
     * 定位观测。source=1 表示坐标已是 GCJ-02（高德），source=2 表示 WGS-84（原生 GNSS），内部转为 GCJ-02。
     */
    public synchronized void onFix(long utcMs, double fixLat, double fixLon, double alt,
                                   float fixSpeed, float bearing, float acc, int source) {
        if (Double.isNaN(fixLat) || Double.isNaN(fixLon)) return;
        double glat = fixLat, glon = fixLon;
        if (source == 2) {
            double[] g = wgs84ToGcj02(fixLat, fixLon);
            glat = g[0];
            glon = g[1];
        }
        if (glat < -90 || glat > 90 || glon < -180 || glon > 180) return;
        long now = TimeSource.nowNs();
        float spd = Float.isNaN(fixSpeed) || fixSpeed < 0 ? 0f : fixSpeed;
        float a = acc > 0 ? acc : 20f;
        if (!initialized) {
            lat = glat;
            lon = glon;
            speed = spd;
            if (bearing >= 0 && spd > 0.5f) {
                headingDeg = normDeg(bearing);
            }
            initialized = true;
        } else {
            double gain = Math.max(0.1, Math.min(0.9, 20.0 / (a + 10.0)));
            lat += gain * (glat - lat);
            lon += gain * (glon - lon);
            speed = 0.5f * speed + 0.5f * spd;
            if (!hasImuHeading && bearing >= 0 && spd > 1.0f) {
                headingDeg = normDeg(bearing);
            }
        }
        baseAcc = a;
        fixSource = source;
        lastFixNs = now;
        lastUtcMs = utcMs;
        fixCount.incrementAndGet();
        try {
            tx.send(Protocol.T_GCJ_LOC, Protocol.gcjLoc(locSeq++, now, utcMs, glat, glon,
                    (float) alt, spd, bearing, a, source));
        } catch (Throwable ignore) {
        }
    }

    @Override
    public synchronized void onImuSample(long tNs, float ax, float ay, float az,
                                         float gx, float gy, float gz,
                                         float heading, float roll, float pitch,
                                         int attitudeSrc) {
        if (lastImuNs == 0) {
            lastImuNs = tNs;
            return;
        }
        double dt = (tNs - lastImuNs) / 1e9;
        lastImuNs = tNs;
        if (dt <= 0 || dt > 0.5) return;
        if (attitudeSrc == 1 || attitudeSrc == 2) {
            headingDeg = normDeg(heading);
            hasImuHeading = true;
        }
        if (!initialized) return;
        double h = Math.toRadians(headingDeg);
        double vn = speed * Math.cos(h);
        double ve = speed * Math.sin(h);
        lat += vn * dt / M_PER_DEG_LAT;
        double cosLat = Math.max(0.2, Math.cos(Math.toRadians(lat)));
        lon += ve * dt / (M_PER_DEG_LAT * cosLat);
        if (lastOutNs == 0 || tNs - lastOutNs >= OUT_INTERVAL_NS) {
            lastOutNs = tNs;
            double age = Math.max(0.0, (tNs - lastFixNs) / 1e9);
            float accOut = (float) (baseAcc + 0.8 * age);
            int status = age > 2.5 ? 3 : (fixSource == 1 ? 1 : 2);
            try {
                tx.send(Protocol.T_INS, Protocol.ins(insSeq++, tNs, lastUtcMs, lat, lon,
                        (float) vn, (float) ve, headingDeg, accOut, (float) age, status));
                insCount.incrementAndGet();
            } catch (Throwable ignore) {
            }
        }
    }

    private static float normDeg(float d) {
        d %= 360f;
        if (d < 0) d += 360f;
        return d;
    }

    /** WGS-84 转 GCJ-02，境外返回原值。 */
    public static double[] wgs84ToGcj02(double lat, double lon) {
        if (lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271) {
            return new double[]{lat, lon};
        }
        double dLat = transformLat(lon - 105.0, lat - 35.0);
        double dLon = transformLon(lon - 105.0, lat - 35.0);
        double radLat = lat / 180.0 * Math.PI;
        double magic = Math.sin(radLat);
        magic = 1 - EE * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * Math.PI);
        dLon = (dLon * 180.0) / (A / sqrtMagic * Math.cos(radLat) * Math.PI);
        return new double[]{lat + dLat, lon + dLon};
    }

    private static double transformLat(double x, double y) {
        double r = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        r += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0;
        r += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320.0 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0;
        return r;
    }

    private static double transformLon(double x, double y) {
        double r = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        r += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0;
        r += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0;
        return r;
    }
}
