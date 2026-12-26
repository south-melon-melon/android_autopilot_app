package com.senseauto.amapapp;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 安卓界面：WebView 加载 shared/panel.html，与 Windows 桌面预览使用同一份面板代码。
 * 每 200ms 把 CaptureService 的状态快照推给页面渲染；页面按钮通过 AndroidBridge 回调原生。
 */
public class MainActivity extends Activity {
    private static final String TAG = "MainActivity";
    private static final String IDLE_JSON =
            "{\"mode\":\"android\",\"header\":{\"time_s\":0},"
            + "\"counts\":{\"imu\":0,\"gnss\":0,\"navi\":0,\"image\":0,\"route\":0},"
            + "\"cam\":{\"state\":\"未启动\",\"info\":\"\",\"in\":0,\"sent\":0,\"skipped\":0,\"image\":\"\"},"
            + "\"amap\":{\"state\":\"未启动\",\"route_points\":0,\"route_length_m\":0,\"route_time_s\":0,"
            + "\"navi_count\":0,\"loc_lat\":0,\"loc_lon\":0,\"loc_speed\":0,\"loc_bearing\":0,\"loc_acc\":0},"
            + "\"plots\":{\"imu_t\":[],\"imu_ax\":[],\"imu_gz\":[],\"gnss_t\":[],\"gnss_speed\":[],"
            + "\"cursor_t\":0,\"duration\":1},\"route\":{\"points\":[]}}";

    private WebView webView;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final long uiStartMs = System.currentTimeMillis();

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            pushSnapshot();
            ui.postDelayed(this, 200);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // 提前初始化高德导航核心与隐私合规，保证导航页地图可用
        AmapCollector.get(this);

        final String launchHost = getIntent().getStringExtra("host");
        final int launchUdp = getIntent().getIntExtra("udp", 9100);
        final int launchTcp = getIntent().getIntExtra("tcp", 9101);
        final int launchMode = getIntent().getIntExtra("mode", NetTransport.MODE_WIFI);
        final boolean autostart = getIntent().getBooleanExtra("autostart", false);

        webView = new WebView(this);
        webView.setBackgroundColor(0xFFFFFFFF);
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                if (launchHost != null && !launchHost.isEmpty()) {
                    // 把 adb 启动参数回填到页面输入框，避免界面显示的地址与实际链路不一致
                    String js = "window.setLaunchConfig && window.setLaunchConfig("
                            + JSONObject.quote(launchHost) + "," + launchUdp + "," + launchTcp
                            + "," + (launchMode == NetTransport.MODE_ADB ? "\"adb\"" : "\"wifi\"") + ");";
                    view.evaluateJavascript(js, null);
                }
            }
        });
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setTextZoom(100);
        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/panel.html");

        // 也允许 adb 触发采集，跳过 UI 点击：
        // adb shell am start -n com.autopilot.sdk/com.senseauto.amapapp.MainActivity \
        //     --es host 127.0.0.1 --ei udp 9100 --ei tcp 9101 --ez autostart true
        // 走 USB 时加 --ei mode 1（ADB 单 TCP 通道），host 填 127.0.0.1
        if (autostart) {
            int mode = launchMode == NetTransport.MODE_ADB ? NetTransport.MODE_ADB : NetTransport.MODE_WIFI;
            startCaptureService(launchHost == null || launchHost.isEmpty() ? "127.0.0.1" : launchHost,
                    launchUdp, launchTcp, mode);
        }

        requestPerms();
        ui.postDelayed(ticker, 500);
    }

    private void startCaptureService(String host, int udp, int tcp, int mode) {
        Intent i = new Intent(this, CaptureService.class)
                .putExtra("host", host).putExtra("udpPort", udp).putExtra("tcpPort", tcp)
                .putExtra("mode", mode);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
        else startService(i);
        Log.i(TAG, "startCaptureService " + host + " " + udp + "/" + tcp
                + " mode=" + (mode == NetTransport.MODE_ADB ? "adb" : "wifi"));
    }

    private void pushSnapshot() {
        if (webView == null) return;
        CaptureService s = CaptureService.get();
        String json = (s != null) ? s.snapshotJson() : idleSnapshot();
        webView.evaluateJavascript("window.updatePanel && window.updatePanel(" + json + ");", null);
    }

    /** 未采集时仍推送高德状态与算路结果，使算路/诱导在停止采集后仍有界面反馈。 */
    private String idleSnapshot() {
        try {
            AmapCollector a = AmapCollector.get(this);
            JSONObject root = new JSONObject();
            root.put("mode", "android");
            JSONObject header = new JSONObject();
            header.put("time_s", (System.currentTimeMillis() - uiStartMs) / 1000.0);
            root.put("header", header);
            JSONObject counts = new JSONObject();
            counts.put("imu", 0);
            counts.put("gnss", 0);
            counts.put("navi", a != null ? a.naviCount.get() : 0);
            counts.put("image", 0);
            counts.put("route", a != null && a.routePoints > 0 ? 1 : 0);
            root.put("counts", counts);
            JSONObject cam = new JSONObject();
            cam.put("state", "未启动");
            cam.put("info", "");
            cam.put("in", 0);
            cam.put("sent", 0);
            cam.put("skipped", 0);
            cam.put("image", "");
            root.put("cam", cam);
            if (a != null) {
                JSONObject o = new JSONObject();
                o.put("state", a.state);
                o.put("route_points", a.routePoints);
                o.put("route_length_m", a.routeLength);
                o.put("route_time_s", a.routeTime);
                o.put("navi_count", a.naviCount.get());
                o.put("loc_lat", a.locLat);
                o.put("loc_lon", a.locLon);
                o.put("loc_speed", a.locSpeed);
                o.put("loc_bearing", a.locBearing);
                o.put("loc_acc", a.locAcc);
                o.put("navi_state", a.naviState);
                o.put("navi_mode", a.naviMode);
                o.put("error_code", a.errorCode);
                o.put("error_text", a.errorText == null ? "" : a.errorText);
                o.put("selected_index", a.selectedIndex);
                o.put("plan_count", a.plans.size());
                o.put("dest_lat", a.destLat);
                o.put("dest_lon", a.destLon);
                o.put("tts_text", a.ttsText == null ? "" : a.ttsText);
                o.put("voice_on", a.voiceOn);
                o.put("lane_count", a.laneCount);
                o.put("lane_recommended", a.laneRecommended);
                o.put("cross_width", a.crossWidth);
                o.put("cross_height", a.crossHeight);
                o.put("cross_image", a.crossImage == null ? "" : a.crossImage);
                JSONArray plans = new JSONArray();
                int sel = a.selectedIndex;
                for (int i = 0; i < a.plans.size(); i++) {
                    AmapCollector.Plan p = a.plans.get(i);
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
                if (a.naviCount.get() > 0 || !a.curRoad.isEmpty() || !a.nextRoad.isEmpty()) {
                    JSONObject n = new JSONObject();
                    n.put("cur_road", a.curRoad);
                    n.put("next_road", a.nextRoad);
                    n.put("path_retain_m", a.pathRetainDist);
                    n.put("step_retain_m", a.stepRetainDist);
                    n.put("path_retain_s", a.pathRetainTime);
                    n.put("step_retain_s", a.stepRetainTime);
                    n.put("icon", a.iconType);
                    root.put("navi", n);
                } else {
                    root.put("navi", JSONObject.NULL);
                }
            } else {
                root.put("navi", JSONObject.NULL);
            }
            JSONObject plots = new JSONObject();
            plots.put("imu_t", new JSONArray());
            plots.put("imu_ax", new JSONArray());
            plots.put("imu_gz", new JSONArray());
            plots.put("gnss_t", new JSONArray());
            plots.put("gnss_speed", new JSONArray());
            plots.put("cursor_t", 0);
            plots.put("duration", 1);
            root.put("plots", plots);
            JSONObject route = new JSONObject();
            JSONArray pts = new JSONArray();
            if (a != null && a.routePoints > 0) {
                double[] lat = a.routeLat, lon = a.routeLon;
                int n = Math.min(a.routePoints, Math.min(lat.length, lon.length));
                int step = Math.max(1, n / 400);
                for (int i = 0; i < n; i += step) {
                    JSONArray p = new JSONArray();
                    p.put(lat[i]);
                    p.put(lon[i]);
                    pts.put(p);
                }
            }
            route.put("points", pts);
            route.put("pos", JSONObject.NULL);
            root.put("route", route);
            return root.toString();
        } catch (Throwable t) {
            Log.e(TAG, "idleSnapshot", t);
            return IDLE_JSON;
        }
    }

    private void requestPerms() {
        List<String> need = new ArrayList<>();
        String[] perms = {Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION};
        for (String p : perms) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
    }

    /** 供 panel.html 调用的原生桥。 */
    private final class Bridge {
        @JavascriptInterface
        public void startCapture(String host, int udp, int tcp, int mode) {
            Log.i(TAG, "bridge startCapture host=" + host + " udp=" + udp + " tcp=" + tcp
                    + " mode=" + mode);
            ui.post(() -> startCaptureService(host, udp, tcp,
                    mode == NetTransport.MODE_ADB ? NetTransport.MODE_ADB : NetTransport.MODE_WIFI));
        }

        @JavascriptInterface
        public void stopCapture() {
            Log.i(TAG, "bridge stopCapture");
            ui.post(() -> {
                stopService(new Intent(MainActivity.this, CaptureService.class));
                Log.i(TAG, "stopCapture");
            });
        }

        @JavascriptInterface
        public void openNavi() {
            ui.post(() -> {
                try {
                    startActivity(new Intent(MainActivity.this, NaviActivity.class));
                } catch (Throwable t) {
                    Log.e(TAG, "openNavi", t);
                }
            });
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(ticker);
        if (webView != null) {
            webView.removeJavascriptInterface("AndroidBridge");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
