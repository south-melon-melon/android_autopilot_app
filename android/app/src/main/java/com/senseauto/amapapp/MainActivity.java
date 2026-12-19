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

import com.amap.api.navi.enums.PathPlanningStrategy;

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

        webView = new WebView(this);
        webView.setBackgroundColor(0xFFFFFFFF);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/panel.html");

        requestPerms();
        ui.postDelayed(ticker, 500);
    }

    private void pushSnapshot() {
        if (webView == null) return;
        CaptureService s = CaptureService.get();
        String json = (s != null) ? s.snapshotJson() : IDLE_JSON;
        webView.evaluateJavascript("window.updatePanel && window.updatePanel(" + json + ");", null);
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
        public void startCapture(String host, int udp, int tcp) {
            ui.post(() -> {
                Intent i = new Intent(MainActivity.this, CaptureService.class)
                        .putExtra("host", host).putExtra("udpPort", udp).putExtra("tcpPort", tcp);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
                else startService(i);
                Log.i(TAG, "startCapture " + host + " " + udp + "/" + tcp);
            });
        }

        @JavascriptInterface
        public void stopCapture() {
            ui.post(() -> {
                stopService(new Intent(MainActivity.this, CaptureService.class));
                Log.i(TAG, "stopCapture");
            });
        }

        @JavascriptInterface
        public void calculateRoute(double lat, double lon) {
            ui.post(() -> {
                AmapCollector core = AmapCollector.get(MainActivity.this);
                core.startRouteWithCurrent(lat, lon, PathPlanningStrategy.DRIVING_MULTIPLE_ROUTES_DEFAULT);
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
