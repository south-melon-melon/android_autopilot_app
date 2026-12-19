package com.senseauto.amapapp;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.amap.api.maps.AMap;
import com.amap.api.maps.CoordinateConverter;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.Marker;
import com.amap.api.maps.model.MarkerOptions;
import com.amap.api.navi.AMapNaviView;
import com.amap.api.navi.AMapNaviViewListener;
import com.amap.api.navi.AMapNaviViewOptions;
import com.amap.api.navi.enums.PathPlanningStrategy;

import org.json.JSONArray;

/**
 * 原生导航页：AMapNaviView 承担地图与导航显示，叠加目的地输入、方案选择与操作按钮。
 * 导航状态由进程级单例 AmapCollector 持有，切回数据页不中断导航。
 */
public class NaviActivity extends Activity {
    private static final String PREFS = "navi_hist";
    private static final String KEY_HIST = "items";
    private static final String[] STRATEGY_NAMES = {"默认(多方案)", "躲避拥堵", "距离优先", "少收费", "不走高速"};
    private static final int[] STRATEGY_VALUES = {
            PathPlanningStrategy.DRIVING_MULTIPLE_ROUTES_DEFAULT,
            PathPlanningStrategy.DRIVING_AVOID_CONGESTION,
            PathPlanningStrategy.DRIVING_SHORTEST_DISTANCE,
            PathPlanningStrategy.DRIVING_SAVE_MONEY,
            PathPlanningStrategy.DRIVING_NO_EXPRESS_WAYS
    };

    private AMapNaviView naviView;
    private AMap amap;
    private Marker destMarker;
    private AmapCollector core;

    private LinearLayout planPanel;
    private TextView stateView;
    private EditText edLat, edLon;
    private CheckBox cbWgs;
    private Spinner spStrategy;
    private LinearLayout plansBox;
    private LinearLayout histRow;
    private Button btnCalc, btnStart, btnEmu, btnCruise;
    private Button btnPauseTop, btnStopTop, btnVoice, btnRecalc;

    private String plansSig = "";
    private boolean layoutShown = true;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AmapCollector.StateListener stateListener = this::refreshUi;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            refreshUi();
            ui.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        core = AmapCollector.get(this);

        FrameLayout root = buildUi();
        setContentView(root);

        naviView.onCreate(savedInstanceState);
        AMapNaviViewOptions opt = naviView.getViewOptions();
        if (opt != null) {
            opt.setAutoLockCar(true);
            opt.setLaneInfoShow(true);
            opt.setModeCrossDisplayShow(true);
            opt.setTrafficInfoUpdateEnabled(true);
            opt.setTrafficLine(true);
            opt.setLayoutVisible(true);
            opt.setScreenAlwaysBright(true);
            opt.setCompassEnabled(true);
            opt.setTrafficBarEnabled(true);
            opt.setAutoChangeZoom(true);
            opt.setSettingMenuEnabled(false);
            naviView.setViewOptions(opt);
        }
        naviView.setAMapNaviViewListener(new AMapNaviViewListener() {
            @Override public void onNaviSetting() {}
            @Override public void onNaviCancel() {
                if (core.naviState == AmapCollector.ST_NAVIGATING
                        || core.naviState == AmapCollector.ST_PAUSED) {
                    core.stopNavi();
                }
                refreshUi();
            }
            @Override public boolean onNaviBackClick() { return false; }
            @Override public void onNaviMapMode(int i) {}
            @Override public void onNaviTurnClick() {}
            @Override public void onNextRoadClick() {}
            @Override public void onScanViewButtonClick() {}
            @Override public void onLockMap(boolean b) {}
            @Override public void onNaviViewLoaded() { attachMap(); }
            @Override public void onMapTypeChanged(int i) {}
            @Override public void onNaviViewShowMode(int i) {}
        });
        attachMap();

        prefillDestination();
        loadHistory();
        refreshUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (naviView != null) naviView.onResume();
        core.addStateListener(stateListener);
        ui.removeCallbacks(ticker);
        ui.post(ticker);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(ticker);
        core.removeStateListener(stateListener);
        if (naviView != null) naviView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(ticker);
        if (naviView != null) {
            naviView.onDestroy();
            naviView = null;
        }
        super.onDestroy();
    }

    private void attachMap() {
        try {
            if (amap != null) return;
            amap = naviView.getMap();
            if (amap != null) {
                amap.addOnMapClickListener(latLng -> {
                    if (latLng == null) return;
                    if (core.naviState == AmapCollector.ST_NAVIGATING
                            || core.naviState == AmapCollector.ST_PAUSED) return;
                    cbWgs.setChecked(false);
                    edLat.setText(String.format(java.util.Locale.US, "%.6f", latLng.latitude));
                    edLon.setText(String.format(java.util.Locale.US, "%.6f", latLng.longitude));
                    setDestMarker(latLng.latitude, latLng.longitude);
                    Toast.makeText(this, "已选目的地", Toast.LENGTH_SHORT).show();
                });
            }
        } catch (Throwable ignore) {}
    }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }

    private Button makeBtn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(8), dp(3), dp(8), dp(3));
        b.setBackgroundColor(0xFFF2F2F2);
        if (l != null) b.setOnClickListener(l);
        return b;
    }

    private EditText makeEdit(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextSize(12);
        e.setSingleLine(true);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        return e;
    }

    private FrameLayout buildUi() {
        FrameLayout root = new FrameLayout(this);
        naviView = new AMapNaviView(this);
        root.addView(naviView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 顶部悬浮栏
        HorizontalScrollView topWrap = new HorizontalScrollView(this);
        topWrap.setHorizontalScrollBarEnabled(false);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setBackgroundColor(0xCCFFFFFF);
        top.setPadding(dp(4), dp(4), dp(4), dp(4));
        Button btnData = makeBtn("数据", v -> finish());
        Button btnOverview = makeBtn("全览", v -> { if (naviView != null) naviView.displayOverview(); });
        btnVoice = makeBtn("语音:开", v -> { core.setVoiceEnabled(!core.voiceOn); refreshUi(); });
        btnRecalc = makeBtn("重算", v -> core.reCalculateRoute(currentStrategy()));
        btnPauseTop = makeBtn("暂停", v -> {
            if (core.naviState == AmapCollector.ST_PAUSED) core.resumeNavi();
            else core.pauseNavi();
            refreshUi();
        });
        btnStopTop = makeBtn("结束导航", v -> { core.stopNavi(); refreshUi(); });
        top.addView(btnData);
        top.addView(btnOverview);
        top.addView(btnVoice);
        top.addView(btnRecalc);
        top.addView(btnPauseTop);
        top.addView(btnStopTop);
        topWrap.addView(top, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP;
        root.addView(topWrap, topLp);

        // 底部规划面板
        ScrollView sv = new ScrollView(this);
        planPanel = new LinearLayout(this);
        planPanel.setOrientation(LinearLayout.VERTICAL);
        planPanel.setBackgroundColor(0xEEFFFFFF);
        planPanel.setPadding(dp(8), dp(6), dp(8), dp(8));

        stateView = new TextView(this);
        stateView.setTextSize(12);
        stateView.setTextColor(0xFF1A1A1A);
        planPanel.addView(stateView);

        LinearLayout destRow = new LinearLayout(this);
        destRow.setOrientation(LinearLayout.HORIZONTAL);
        edLat = makeEdit("目的地纬度");
        edLon = makeEdit("目的地经度");
        destRow.addView(edLat, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        destRow.addView(edLon, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        planPanel.addView(destRow);

        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        optRow.setGravity(Gravity.CENTER_VERTICAL);
        cbWgs = new CheckBox(this);
        cbWgs.setText("输入为 WGS-84");
        cbWgs.setTextSize(11);
        Button btnPick = makeBtn("地图选点", v ->
                Toast.makeText(this, "在规划状态点击地图选择目的地", Toast.LENGTH_SHORT).show());
        btnCalc = makeBtn("算路", v -> doCalc());
        optRow.addView(cbWgs);
        optRow.addView(btnPick);
        optRow.addView(btnCalc);
        planPanel.addView(optRow);

        histRow = new LinearLayout(this);
        histRow.setOrientation(LinearLayout.HORIZONTAL);
        planPanel.addView(histRow);

        LinearLayout strategyRow = new LinearLayout(this);
        strategyRow.setOrientation(LinearLayout.HORIZONTAL);
        strategyRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView strategyLabel = new TextView(this);
        strategyLabel.setText("策略 ");
        strategyLabel.setTextSize(12);
        spStrategy = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, STRATEGY_NAMES);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spStrategy.setAdapter(adapter);
        strategyRow.addView(strategyLabel);
        strategyRow.addView(spStrategy, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        planPanel.addView(strategyRow);

        plansBox = new LinearLayout(this);
        plansBox.setOrientation(LinearLayout.VERTICAL);
        planPanel.addView(plansBox);

        LinearLayout actRow = new LinearLayout(this);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        btnStart = makeBtn("开始导航(GPS)", v -> { core.startNavi(AmapCollector.MODE_GPS); refreshUi(); });
        btnEmu = makeBtn("模拟导航", v -> { core.startNavi(AmapCollector.MODE_EMULATOR); refreshUi(); });
        btnCruise = makeBtn("巡航", v -> { core.startCruise(); refreshUi(); });
        actRow.addView(btnStart, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        actRow.addView(btnEmu, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        actRow.addView(btnCruise, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        planPanel.addView(actRow);

        sv.addView(planPanel);
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        panelLp.gravity = Gravity.BOTTOM;
        root.addView(sv, panelLp);
        return root;
    }

    private int currentStrategy() {
        int pos = spStrategy == null ? 0 : spStrategy.getSelectedItemPosition();
        if (pos < 0 || pos >= STRATEGY_VALUES.length) pos = 0;
        return STRATEGY_VALUES[pos];
    }

    private void prefillDestination() {
        double lat = core.destLat, lon = core.destLon;
        if (lat == 0 && lon == 0) {
            lat = 30.443662;
            lon = 114.082832;
        }
        edLat.setText(String.format(java.util.Locale.US, "%.6f", lat));
        edLon.setText(String.format(java.util.Locale.US, "%.6f", lon));
    }

    private void doCalc() {
        double lat, lon;
        try {
            lat = Double.parseDouble(edLat.getText().toString().trim());
            lon = Double.parseDouble(edLon.getText().toString().trim());
        } catch (Throwable t) {
            Toast.makeText(this, "目的地坐标格式错误", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!isFinite(lat) || !isFinite(lon)) {
            Toast.makeText(this, "目的地坐标格式错误", Toast.LENGTH_SHORT).show();
            return;
        }
        if (cbWgs.isChecked()) {
            try {
                LatLng g = new CoordinateConverter(this)
                        .from(CoordinateConverter.CoordType.GPS)
                        .coord(new LatLng(lat, lon))
                        .convert();
                if (g != null) {
                    lat = g.latitude;
                    lon = g.longitude;
                    cbWgs.setChecked(false);
                    edLat.setText(String.format(java.util.Locale.US, "%.6f", lat));
                    edLon.setText(String.format(java.util.Locale.US, "%.6f", lon));
                }
            } catch (Throwable ignore) {}
        }
        hideKeyboard();
        setDestMarker(lat, lon);
        saveHistory(lat, lon);
        core.startRouteWithCurrent(lat, lon, currentStrategy());
        refreshUi();
    }

    private static boolean isFinite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            View f = getCurrentFocus();
            if (imm != null && f != null) imm.hideSoftInputFromWindow(f.getWindowToken(), 0);
        } catch (Throwable ignore) {}
    }

    private void setDestMarker(double lat, double lon) {
        try {
            if (amap == null) attachMap();
            if (amap == null) return;
            LatLng ll = new LatLng(lat, lon);
            if (destMarker != null) {
                destMarker.setPosition(ll);
            } else {
                destMarker = amap.addMarker(new MarkerOptions().position(ll).title("目的地"));
            }
        } catch (Throwable ignore) {}
    }

    private void loadHistory() {
        histRow.removeAllViews();
        JSONArray arr = readHistory();
        for (int i = 0; i < arr.length(); i++) {
            String item = arr.optString(i, "");
            String[] parts = item.split(",");
            if (parts.length != 2) continue;
            final double lat, lon;
            try {
                lat = Double.parseDouble(parts[0]);
                lon = Double.parseDouble(parts[1]);
            } catch (Throwable t) {
                continue;
            }
            String label = String.format(java.util.Locale.US, "历史 %.4f,%.4f", lat, lon);
            Button b = makeBtn(label, v -> {
                edLat.setText(String.format(java.util.Locale.US, "%.6f", lat));
                edLon.setText(String.format(java.util.Locale.US, "%.6f", lon));
                cbWgs.setChecked(false);
                doCalc();
            });
            incHistRow(b);
        }
    }

    private void incHistRow(Button b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(4), 0);
        histRow.addView(b, lp);
    }

    private JSONArray readHistory() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            return new JSONArray(sp.getString(KEY_HIST, "[]"));
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private void saveHistory(double lat, double lon) {
        try {
            String item = String.format(java.util.Locale.US, "%.6f,%.6f", lat, lon);
            JSONArray old = readHistory();
            JSONArray arr = new JSONArray();
            arr.put(item);
            for (int i = 0; i < old.length() && arr.length() < 5; i++) {
                String s = old.optString(i, "");
                if (!s.isEmpty() && !s.equals(item)) arr.put(s);
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_HIST, arr.toString()).apply();
            loadHistory();
        } catch (Throwable ignore) {}
    }

    private void refreshUi() {
        if (stateView == null || core == null) return;
        int st = core.naviState;
        boolean navigating = (st == AmapCollector.ST_NAVIGATING || st == AmapCollector.ST_PAUSED);
        boolean planning = !navigating;

        // 规划态隐藏高德内置诱导布局，避免空白 HUD 遮挡顶部按钮与底部面板
        boolean wantLayout = navigating || st == AmapCollector.ST_ARRIVED;
        if (naviView != null && wantLayout != layoutShown) {
            try {
                AMapNaviViewOptions o = naviView.getViewOptions();
                if (o != null) {
                    o.setLayoutVisible(wantLayout);
                    naviView.setViewOptions(o);
                }
                layoutShown = wantLayout;
            } catch (Throwable ignore) {}
        }

        String stateName = (st >= 0 && st < AmapCollector.STATE_NAMES.length)
                ? AmapCollector.STATE_NAMES[st] : ("#" + st);
        StringBuilder sb = new StringBuilder();
        sb.append("状态: ").append(stateName);
        if (core.naviMode != 0 && core.naviMode < AmapCollector.MODE_NAMES.length) {
            sb.append("  方式: ").append(AmapCollector.MODE_NAMES[core.naviMode]);
        }
        sb.append("  ").append(core.state);
        if (!TextUtils.isEmpty(core.errorText)) sb.append(" ").append(core.errorText);
        if (core.routePoints > 0) {
            sb.append("\n路径: 点=").append(core.routePoints)
                    .append(" 长=").append(core.routeLength).append("m")
                    .append(" 时=").append(core.routeTime).append("s");
        }
        if (core.naviState == AmapCollector.ST_NAVIGATING || core.naviState == AmapCollector.ST_PAUSED) {
            sb.append("\n诱导: ").append(core.curRoad).append(" -> ").append(core.nextRoad)
                    .append("  剩余=").append(core.pathRetainDist).append("m")
                    .append("  段余=").append(core.stepRetainDist).append("m");
        }
        if (core.laneCount > 0) {
            sb.append("\n车道: ").append(core.laneCount).append(" 条");
            if (core.laneRecommended >= 0) sb.append(" 推荐第").append(core.laneRecommended + 1).append("条");
        }
        if (!TextUtils.isEmpty(core.ttsText)) sb.append("\n语音: ").append(core.ttsText);
        stateView.setText(sb.toString());

        planPanel.setVisibility(planning ? View.VISIBLE : View.GONE);
        boolean showPause = (st == AmapCollector.ST_NAVIGATING || st == AmapCollector.ST_PAUSED);
        boolean showStop = showPause || st == AmapCollector.ST_ARRIVED;
        btnPauseTop.setVisibility(showPause ? View.VISIBLE : View.GONE);
        btnPauseTop.setText(st == AmapCollector.ST_PAUSED ? "继续" : "暂停");
        btnStopTop.setVisibility(showStop ? View.VISIBLE : View.GONE);
        btnVoice.setText(core.voiceOn ? "语音:开" : "语音:关");

        boolean hasPlans = !core.plans.isEmpty();
        boolean busy = st == AmapCollector.ST_CALCULATING;
        if (btnCalc != null) btnCalc.setEnabled(!busy);
        if (btnStart != null) btnStart.setEnabled(hasPlans && !busy);
        if (btnEmu != null) btnEmu.setEnabled(hasPlans && !busy);
        if (btnCruise != null) btnCruise.setEnabled(!busy);

        rebuildPlans();
    }

    private void rebuildPlans() {
        java.util.List<AmapCollector.Plan> list = core.plans;
        int sel = core.selectedIndex;
        StringBuilder sig = new StringBuilder();
        sig.append(sel).append('|');
        for (AmapCollector.Plan p : list) {
            sig.append(p.routeId).append(',').append(p.pathId).append(',')
                    .append(p.length).append(',').append(p.time).append(';');
        }
        if (sig.toString().equals(plansSig)) return;
        plansSig = sig.toString();
        plansBox.removeAllViews();
        boolean canSelect = core.naviState == AmapCollector.ST_ROUTE_READY;
        for (int i = 0; i < list.size(); i++) {
            final int idx = i;
            AmapCollector.Plan p = list.get(i);
            StringBuilder t = new StringBuilder();
            t.append(i == sel ? "● " : "○ ").append("方案").append(i + 1)
                    .append("  ").append(fmtDist(p.length)).append("  ").append(fmtTime(p.time));
            if (p.lights > 0) t.append("  灯").append(p.lights);
            if (p.toll > 0) t.append("  ").append(p.toll).append("元");
            if (!TextUtils.isEmpty(p.label)) t.append("  ").append(p.label);
            Button b = makeBtn(t.toString(), v -> { core.selectPlan(idx); refreshUi(); });
            b.setTextColor(i == sel ? 0xFF1F5FBF : 0xFF1A1A1A);
            b.setBackgroundColor(i == sel ? 0xFFE8F0FE : 0xFFF2F2F2);
            b.setEnabled(canSelect);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(2), 0, dp(2));
            plansBox.addView(b, lp);
        }
    }

    private static String fmtDist(int m) {
        if (m >= 1000) return String.format(java.util.Locale.US, "%.1fkm", m / 1000.0);
        return m + "m";
    }

    private static String fmtTime(int s) {
        if (s >= 3600) return (s / 3600) + "h" + ((s % 3600) / 60) + "min";
        return Math.max(1, s / 60) + "min";
    }
}
