package com.senseauto.amapapp;

import android.os.SystemClock;

/** 统一时间基准：CLOCK_BOOTTIME（elapsedRealtimeNanos）。 */
public final class TimeSource {
    private TimeSource() {}

    public static long nowNs() {
        return SystemClock.elapsedRealtimeNanos();
    }

    /** 传感器时间戳若与 elapsedRealtimeNanos 偏差过大（非同源），退回当前时刻。 */
    public static long sensorNs(long eventNs) {
        long now = nowNs();
        if (eventNs > 0 && Math.abs(now - eventNs) < 5_000_000_000L) return eventNs;
        return now;
    }
}
