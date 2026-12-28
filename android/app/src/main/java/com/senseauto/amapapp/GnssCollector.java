package com.senseauto.amapapp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.HandlerThread;
import android.util.Log;

import java.util.concurrent.atomic.AtomicLong;

/** 原生 GPS_PROVIDER（WGS-84），约 1 Hz。 */
public final class GnssCollector implements LocationListener {
    private static final String TAG = "GnssCollector";

    private final LocationManager lm;
    private final NetTransport tx;
    private final HandlerThread thread;
    private int seq = 0;
    private volatile int satellites = 0;
    private volatile InsTracker ins;

    public final AtomicLong count = new AtomicLong();
    public volatile double lastLat, lastLon, lastSpeed, lastCourse, lastAlt, lastAcc;
    public volatile int lastSats;
    public volatile long lastUtcMs;
    public volatile long lastSpeedFixNs;

    @SuppressLint("MissingPermission")
    public GnssCollector(Context ctx, NetTransport tx, HandlerThread thread) {
        this.lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        this.tx = tx;
        this.thread = thread;
    }

    @SuppressLint("MissingPermission")
    public void setInsTracker(InsTracker tracker) {
        this.ins = tracker;
    }

    public void start() {
        try {
            lm.registerGnssStatusCallback(new GnssStatus.Callback() {
                @Override
                public void onSatelliteStatusChanged(GnssStatus status) {
                    int n = 0;
                    for (int i = 0; i < status.getSatelliteCount(); i++) {
                        if (status.usedInFix(i)) n++;
                    }
                    satellites = n;
                }
            }, new android.os.Handler(thread.getLooper()));
        } catch (Exception e) {
            Log.w(TAG, "gnss status: " + e);
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, thread.getLooper());
        } catch (Exception e) {
            Log.e(TAG, "requestLocationUpdates: " + e);
        }
    }

    public void stop() {
        try { lm.removeUpdates(this); } catch (Exception ignore) {}
    }

    @Override
    public void onLocationChanged(Location loc) {
        if (loc == null) return;
        long t = TimeSource.sensorNs(loc.getElapsedRealtimeNanos());
        int fix = loc.hasAccuracy() && loc.getAccuracy() > 0 ? 1 : 0;
        float courseAcc = loc.hasBearingAccuracy() ? loc.getBearingAccuracyDegrees() : 0f;
        float speedAcc = loc.hasSpeedAccuracy() ? loc.getSpeedAccuracyMetersPerSecond() : 0f;
        byte[] f = Protocol.gnss(seq++, t, loc.getTime(),
                loc.getLatitude(), loc.getLongitude(),
                (float) (loc.hasAltitude() ? loc.getAltitude() : 0),
                loc.hasSpeed() ? loc.getSpeed() : 0f,
                loc.hasBearing() ? loc.getBearing() : 0f,
                loc.getAccuracy(),
                (float) (loc.hasVerticalAccuracy() ? loc.getVerticalAccuracyMeters() : 0),
                speedAcc, courseAcc, satellites, fix);
        tx.send(Protocol.T_GNSS, f);
        count.incrementAndGet();
        lastLat = loc.getLatitude();
        lastLon = loc.getLongitude();
        lastSpeed = loc.hasSpeed() ? loc.getSpeed() : 0f;
        lastSpeedFixNs = loc.hasSpeed() ? loc.getElapsedRealtimeNanos() : 0;
        lastCourse = loc.hasBearing() ? loc.getBearing() : 0f;
        lastAlt = loc.hasAltitude() ? loc.getAltitude() : 0;
        lastAcc = loc.getAccuracy();
        lastSats = satellites;
        lastUtcMs = loc.getTime();
        InsTracker it = ins;
        if (it != null) {
            it.onFix(loc.getTime(), loc.getLatitude(), loc.getLongitude(),
                    loc.hasAltitude() ? loc.getAltitude() : 0,
                    loc.hasSpeed() ? loc.getSpeed() : 0f,
                    loc.hasBearing() ? loc.getBearing() : 0f,
                    loc.getAccuracy(), 2);
        }
    }

    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onProviderDisabled(String provider) {}
}
