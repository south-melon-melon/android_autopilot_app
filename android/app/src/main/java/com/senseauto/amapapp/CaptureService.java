package com.senseauto.amapapp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;

/** 前台服务：承载所有采集器与传输。 */
public final class CaptureService extends Service {
    private static final String TAG = "CaptureService";
    private static final int NOTIF_ID = 1;
    private static final String CHANNEL = "capture";

    private static volatile CaptureService instance;
    public static CaptureService get() { return instance; }

    public NetTransport tx;
    public ImuCollector imu;
    public GnssCollector gnss;
    public CameraCollector camera;
    private volatile InsTracker ins;
    public AmapCollector amap;

    public volatile String host = "";
    public volatile int udpPort = 9100;
    public volatile int tcpPort = 9101;
    /** 通道：0 Wi-Fi（UDP+TCP），1 ADB（单条 TCP，配合 adb reverse）。 */
    public volatile int transportMode = NetTransport.MODE_WIFI;

    private HandlerThread imuThread, gnssThread, camThread;
    private boolean started = false;

    private final Object histLock = new Object();
    private final ArrayDeque<double[]> imuHist = new ArrayDeque<>();
    private final ArrayDeque<double[]> gnssHist = new ArrayDeque<>();
    private volatile long runStartNs = TimeSource.nowNs();
    private volatile boolean histRun = false;
    private Thread histThread;
    private volatile boolean statusRun = false;
    private Thread statusThread;
    private int statusSeq = 0;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        amap = AmapCollector.get(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 一次采集只对应一个传输实例；运行中重复下发 intent 时忽略新参数，
        // 否则界面/STATUS 显示的通道会与实际运行中的 tx 不一致（换通道须先停止采集）
        if (!started) {
            if (intent != null) {
                host = intent.getStringExtra("host") != null ? intent.getStringExtra("host") : host;
                udpPort = intent.getIntExtra("udpPort", udpPort);
                tcpPort = intent.getIntExtra("tcpPort", tcpPort);
                transportMode = intent.getIntExtra("mode", transportMode);
            }
            startForegroundCompat();
            started = true;
            startCapture();
        }
        return START_STICKY;
    }

    private void startForegroundCompat() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "导航采集", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("高德导航采集")
                .setContentText("相机/GNSS/IMU 采集中，发送到 " + host)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    | ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void startCapture() {
        runStartNs = TimeSource.nowNs();
        tx = new NetTransport(host, udpPort, tcpPort, transportMode, msg -> {});
        tx.start();

        imuThread = new HandlerThread("imu"); imuThread.start();
        gnssThread = new HandlerThread("gnss"); gnssThread.start();
        camThread = new HandlerThread("cam"); camThread.start();

        ins = new InsTracker(tx);
        imu = new ImuCollector(this, tx, imuThread);
        imu.setListener(ins);
        gnss = new GnssCollector(this, tx, gnssThread);
        gnss.setInsTracker(ins);
        camera = new CameraCollector(this, tx, camThread);
        amap = AmapCollector.get(this);
        amap.setTransport(tx);
        amap.setInsTracker(ins);

        imu.start();
        gnss.start();
        camera.start();

        histRun = true;
        histThread = new Thread(this::historyLoop, "hist");
        histThread.start();
        statusRun = true;
        statusThread = new Thread(this::statusLoop, "status");
        statusThread.start();
        Log.i(TAG, "capture started host=" + host + " udp=" + udpPort + " tcp=" + tcpPort
                + " mode=" + (transportMode == NetTransport.MODE_ADB ? "adb" : "wifi"));
    }

    /** 每秒发送一帧 STATUS 文本，供车端确认手机端采集与链路状态。 */
    private void statusLoop() {
        while (statusRun) {
            try {
                NetTransport t = tx;
                if (t != null) {
                    String text = "android t=" + ((TimeSource.nowNs() - runStartNs) / 1e9)
                            + " cam=" + (camera != null ? camera.state : "-")
                            + " imu=" + (imu != null ? imu.count.get() : 0)
                            + " gnss=" + (gnss != null ? gnss.count.get() : 0)
                            + " navi=" + (amap != null ? amap.naviCount.get() : 0)
                            + " image=" + (camera != null ? camera.framesSent.get() : 0)
                            + " route=" + (amap != null ? amap.routePoints : 0)
                            + " navi_state=" + (amap != null ? amap.naviState : -1)
                            + " tcp=" + t.tcpConnected
                            + " mode=" + (t.isAdbMode() ? "adb" : "wifi");
                    t.send(Protocol.T_STATUS, Protocol.status(statusSeq++, TimeSource.nowNs(), text));
                }
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                Log.w(TAG, "status loop", t);
            }
        }
    }

    /** 每 200ms 采样一次面板曲线数据，保留最近 20s。 */
    private void historyLoop() {
        while (histRun) {
            try { Thread.sleep(200); } catch (InterruptedException e) { return; }
            if (!histRun) return;
            double t = (TimeSource.nowNs() - runStartNs) / 1e9;
            synchronized (histLock) {
                if (imu != null && imu.count.get() > 0) {
                    imuHist.addLast(new double[]{t, imu.lastAx, imu.lastGz});
                    while (imuHist.size() > 100) imuHist.removeFirst();
                }
                if (gnss != null && gnss.count.get() > 0) {
                    gnssHist.addLast(new double[]{t, gnss.lastSpeed});
                    while (gnssHist.size() > 100) gnssHist.removeFirst();
                }
            }
        }
    }

    /** 生成共享 Web 面板的快照 JSON，字段与桌面预览一致。 */
    public String snapshotJson() {
        try {
            JSONObject root = new JSONObject();
            root.put("mode", "android");
            double nowT = (TimeSource.nowNs() - runStartNs) / 1e9;
            JSONObject header = new JSONObject();
            header.put("time_s", nowT);
            root.put("header", header);

            JSONObject counts = new JSONObject();
            counts.put("imu", imu != null ? imu.count.get() : 0);
            counts.put("gnss", gnss != null ? gnss.count.get() : 0);
            counts.put("navi", amap != null ? amap.naviCount.get() : 0);
            counts.put("image", camera != null ? camera.framesSent.get() : 0);
            counts.put("route", amap != null && amap.routePoints > 0 ? 1 : 0);
            root.put("counts", counts);

            if (tx != null) {
                JSONObject link = new JSONObject();
                link.put("host", host);
                link.put("udp_port", udpPort);
                link.put("tcp_port", tcpPort);
                link.put("mode", tx.isAdbMode() ? "adb" : "wifi");
                link.put("udp_sent", tx.udpSent.get());
                link.put("tcp_connected", tx.tcpConnected);
                link.put("tcp_sent", tx.tcpSent.get());
                link.put("tcp_drop", tx.tcpDropped.get());
                link.put("offset_ms", tx.offsetMs);
                link.put("rtt_ms", tx.rttMs);
                link.put("error", tx.lastError == null ? "" : tx.lastError);
                root.put("link", link);
            }

            if (imu != null && imu.count.get() > 0) {
                JSONObject o = new JSONObject();
                o.put("n", imu.count.get());
                o.put("ax", imu.lastAx); o.put("ay", imu.lastAy); o.put("az", imu.lastAz);
                o.put("gx", imu.lastGx); o.put("gy", imu.lastGy); o.put("gz", imu.lastGz);
                o.put("heading", imu.lastHeading); o.put("roll", imu.lastRoll);
                o.put("pitch", imu.lastPitch); o.put("attitude_src", imu.attitudeSrc);
                root.put("imu", o);
            } else {
                root.put("imu", JSONObject.NULL);
            }

            if (gnss != null && gnss.count.get() > 0) {
                JSONObject o = new JSONObject();
                o.put("n", gnss.count.get());
                o.put("lat", gnss.lastLat); o.put("lon", gnss.lastLon);
                o.put("speed", gnss.lastSpeed); o.put("course", gnss.lastCourse);
                long speedFixNs = gnss.lastSpeedFixNs;
                long speedAgeNs = TimeSource.nowNs() - speedFixNs;
                o.put("speed_valid", speedFixNs > 0 && speedAgeNs >= 0 && speedAgeNs <= 3_000_000_000L);
                o.put("acc", gnss.lastAcc); o.put("sats", gnss.lastSats);
                root.put("gnss", o);
            } else {
                root.put("gnss", JSONObject.NULL);
            }

            if (camera != null) {
                JSONObject o = new JSONObject();
                o.put("state", camera.state);
                o.put("info", camera.info);
                o.put("in", camera.framesIn.get());
                o.put("sent", camera.framesSent.get());
                o.put("skipped", camera.framesSkipped.get());
                String jpg = camera.previewJpeg;
                o.put("image", jpg == null || jpg.isEmpty() ? "" : "data:image/jpeg;base64," + jpg);
                root.put("cam", o);
            }

            if (amap != null) {
                JSONObject o = new JSONObject();
                o.put("state", amap.state);
                o.put("route_points", amap.routePoints);
                o.put("route_length_m", amap.routeLength);
                o.put("route_time_s", amap.routeTime);
                o.put("navi_count", amap.naviCount.get());
                o.put("loc_lat", amap.locLat); o.put("loc_lon", amap.locLon);
                o.put("loc_speed", amap.locSpeed); o.put("loc_bearing", amap.locBearing);
                o.put("loc_acc", amap.locAcc);
                o.put("navi_state", amap.naviState);
                o.put("navi_mode", amap.naviMode);
                o.put("error_code", amap.errorCode);
                o.put("error_text", amap.errorText == null ? "" : amap.errorText);
                o.put("selected_index", amap.selectedIndex);
                o.put("plan_count", amap.plans.size());
                o.put("dest_lat", amap.destLat);
                o.put("dest_lon", amap.destLon);
                o.put("tts_text", amap.ttsText == null ? "" : amap.ttsText);
                o.put("voice_on", amap.voiceOn);
                o.put("lane_count", amap.laneCount);
                o.put("lane_recommended", amap.laneRecommended);
                o.put("lane_back", intArray(amap.laneBack));
                o.put("lane_front", intArray(amap.laneFront));
                o.put("cross_width", amap.crossWidth);
                o.put("cross_height", amap.crossHeight);
                o.put("cross_image", amap.crossImage == null ? "" : amap.crossImage);
                JSONArray plans = new JSONArray();
                int sel = amap.selectedIndex;
                for (int i = 0; i < amap.plans.size(); i++) {
                    AmapCollector.Plan p = amap.plans.get(i);
                    JSONObject po = new JSONObject();
                    po.put("route_id", p.routeId);
                    po.put("path_id", p.pathId);
                    po.put("length_m", p.length);
                    po.put("time_s", p.time);
                    po.put("toll", p.toll);
                    po.put("lights", p.lights);
                    po.put("label", p.label == null ? "" : p.label);
                    po.put("selected", i == sel);
                    plans.put(po);
                }
                o.put("plans", plans);
                root.put("amap", o);
                if (amap.naviCount.get() > 0 || !amap.curRoad.isEmpty() || !amap.nextRoad.isEmpty()) {
                    JSONObject n = new JSONObject();
                    n.put("cur_road", amap.curRoad);
                    n.put("next_road", amap.nextRoad);
                    n.put("path_retain_m", amap.pathRetainDist);
                    n.put("step_retain_m", amap.stepRetainDist);
                    n.put("path_retain_s", amap.pathRetainTime);
                    n.put("step_retain_s", amap.stepRetainTime);
                    n.put("icon", amap.iconType);
                    root.put("navi", n);
                } else {
                    root.put("navi", JSONObject.NULL);
                }
            } else {
                root.put("navi", JSONObject.NULL);
            }

            // 曲线：最近 10s 滑动窗口
            double dur = 10.0;
            double winStart = Math.max(0.0, nowT - dur);
            JSONArray imuT = new JSONArray(), imuAx = new JSONArray(), imuGz = new JSONArray();
            JSONArray gnssT = new JSONArray(), gnssSp = new JSONArray();
            synchronized (histLock) {
                for (double[] s : imuHist) {
                    if (s[0] < winStart) continue;
                    imuT.put(round3(s[0] - winStart));
                    imuAx.put(round3(s[1]));
                    imuGz.put(round3(s[2]));
                }
                for (double[] s : gnssHist) {
                    if (s[0] < winStart) continue;
                    gnssT.put(round3(s[0] - winStart));
                    gnssSp.put(round3(s[1]));
                }
            }
            JSONObject plots = new JSONObject();
            plots.put("imu_t", imuT); plots.put("imu_ax", imuAx); plots.put("imu_gz", imuGz);
            plots.put("gnss_t", gnssT); plots.put("gnss_speed", gnssSp);
            plots.put("cursor_t", round3(Math.max(0.0, Math.min(dur, nowT - winStart))));
            plots.put("duration", dur);
            root.put("plots", plots);

            JSONObject route = new JSONObject();
            JSONArray pts = new JSONArray();
            if (amap != null && amap.routePoints > 0) {
                double[] lat = amap.routeLat, lon = amap.routeLon;
                int n = Math.min(amap.routePoints, Math.min(lat.length, lon.length));
                int step = Math.max(1, n / 400);
                for (int i = 0; i < n; i += step) {
                    JSONArray p = new JSONArray();
                    p.put(lat[i]); p.put(lon[i]);
                    pts.put(p);
                }
                if (n > 0 && (n - 1) % step != 0) {
                    JSONArray p = new JSONArray();
                    p.put(lat[n - 1]); p.put(lon[n - 1]);
                    pts.put(p);
                }
            }
            route.put("points", pts);
            if (gnss != null && gnss.lastUtcMs > 0) {
                JSONArray pos = new JSONArray();
                pos.put(gnss.lastLat); pos.put(gnss.lastLon);
                route.put("pos", pos);
                route.put("heading", gnss.lastCourse);
            } else {
                route.put("pos", JSONObject.NULL);
            }
            root.put("route", route);
            return root.toString();
        } catch (Throwable t) {
            Log.e(TAG, "snapshotJson", t);
            return "{\"mode\":\"android\",\"header\":{\"time_s\":0},\"counts\":{},\"plots\":{\"imu_t\":[],\"imu_ax\":[],\"imu_gz\":[],\"gnss_t\":[],\"gnss_speed\":[],\"cursor_t\":0,\"duration\":1},\"route\":{\"points\":[]}}";
        }
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static JSONArray intArray(int[] a) {
        JSONArray arr = new JSONArray();
        if (a != null) {
            for (int v : a) arr.put(v);
        }
        return arr;
    }

    @Override
    public void onDestroy() {
        histRun = false;
        if (histThread != null) histThread.interrupt();
        statusRun = false;
        if (statusThread != null) statusThread.interrupt();
        try { if (imu != null) imu.stop(); } catch (Throwable ignore) {}
        try { if (gnss != null) gnss.stop(); } catch (Throwable ignore) {}
        try { if (camera != null) camera.stop(); } catch (Throwable ignore) {}
        // 停止采集只卸载传输，不销毁进程级导航核心，导航继续运行
        try { if (amap != null) amap.setTransport(null); } catch (Throwable ignore) {}
        try { if (tx != null) tx.stop(); } catch (Throwable ignore) {}
        if (imuThread != null) imuThread.quitSafely();
        if (gnssThread != null) gnssThread.quitSafely();
        if (camThread != null) camThread.quitSafely();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
