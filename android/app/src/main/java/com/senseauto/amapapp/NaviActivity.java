package com.senseauto.amapapp;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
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

import com.amap.apis.utils.core.api.AMapUtilCoreApi;
import com.amap.apis.utils.core.api.NetworkErrorInfo;
import com.amap.apis.utils.core.api.NetworkFailureDiagnostics;
import com.amap.api.maps.AMap;
import com.amap.api.maps.CameraUpdateFactory;
import com.amap.api.maps.CoordinateConverter;
import com.amap.api.maps.model.LatLng;
import com.amap.api.maps.model.LatLngBounds;
import com.amap.api.maps.model.Marker;
import com.amap.api.maps.model.MarkerOptions;
import com.amap.api.navi.AMapNaviView;
import com.amap.api.navi.AMapNaviViewListener;
import com.amap.api.navi.AMapNaviViewOptions;
import com.amap.api.navi.enums.PathPlanningStrategy;
import com.amap.api.services.core.LatLonPoint;
import com.amap.api.services.core.PoiItem;
import com.amap.api.services.core.ServiceSettings;
import com.amap.api.services.help.Inputtips;
import com.amap.api.services.help.InputtipsQuery;
import com.amap.api.services.help.Tip;
import com.amap.api.services.poisearch.PoiResult;
import com.amap.api.services.poisearch.PoiSearch;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

/**
 * 原生导航页：AMapNaviView 承担地图与导航显示。
 * 底部面板可收起：搜索目的地、选择方案、开始导航；收起后地图可见，用于对比路线。
 * 导航状态由进程级单例 AmapCollector 持有，切回数据页不中断导航。
 */
public class NaviActivity extends Activity {
    private static final String TAG = "AmapSearch";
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
    private static final int MAX_RESULTS = 5;

    private AMapNaviView naviView;
    private AMap amap;
    private Marker destMarker;
    private AmapCollector core;

    private LinearLayout sheet, sheetBody, resultsBox, manualBox, plansBox, histRow, actRow;
    private ScrollView resultsScroll;
    private LinearLayout manualRow, strategyRow;
    private HorizontalScrollView histWrap;
    private TextView stateLine, destView, emptyHint;
    private EditText edSearch, edLat, edLon;
    private CheckBox cbWgs;
    private Spinner spStrategy;
    private Button btnCalc, btnStart, btnEmu, btnCruise, btnToggle, btnManual;
    private Button btnPauseTop, btnStopTop, btnVoice, btnRecalc;

    private String destName = "";
    private double destLat = 0, destLon = 0;
    private boolean sheetExpanded = true;
    private boolean searchMode = false;
    private int searchToken = 0;

    private String plansSig = "";
    private int layoutSig = -1;
    private boolean overviewPending = false;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AmapCollector.StateListener stateListener = this::refreshUi;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            refreshUi();
            ui.postDelayed(this, 500);
        }
    };
    private final Runnable tipsTask = new Runnable() {
        @Override public void run() {
            requestTips(edSearch.getText().toString().trim());
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        core = AmapCollector.get(this);
        initSearchService();

        setContentView(buildUi());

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
        ui.removeCallbacks(tipsTask);
        core.removeStateListener(stateListener);
        if (naviView != null) naviView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(ticker);
        ui.removeCallbacks(tipsTask);
        if (naviView != null) {
            naviView.onDestroy();
            naviView = null;
        }
        super.onDestroy();
    }

    /**
     * 搜索 SDK 需要单独声明隐私合规并绑定 Key，否则检索请求不会返回结果。
     * 检索域名依赖 assets/Localizable/servers/Localizable.url，缺失时主机为 null。
     * 本机无法解析 HTTPDNS 调度域名，关闭 HTTPDNS 改走系统 DNS。
     */
    private void initSearchService() {
        try {
            boolean ok = ServiceSettings.getInstance().setHttpDnsEnabled(false);
            ServiceSettings.updatePrivacyShow(this, true, true);
            ServiceSettings.updatePrivacyAgree(this, true);
            ApplicationInfo ai = getPackageManager()
                    .getApplicationInfo(getPackageName(), PackageManager.GET_META_DATA);
            String key = ai.metaData == null ? null
                    : ai.metaData.getString("com.amap.api.v2.apikey");
            if (!TextUtils.isEmpty(key)) ServiceSettings.getInstance().setApiKey(key);
            ServiceSettings.getInstance().setProtocol(ServiceSettings.HTTPS);
            Log.i(TAG, "search service ready key=" + (TextUtils.isEmpty(key) ? "none" : "set")
                    + " httpdnsOff=" + ok + " httpdns=" + ServiceSettings.getInstance().isHttpDnsEnabled());
            AMapUtilCoreApi.setNetworkErrorListener(this::logNetworkError);
        } catch (Throwable t) {
            Log.w(TAG, "init search service failed: " + t);
        }
    }

    private void logNetworkError(NetworkErrorInfo info) {
        try {
            StringBuilder sb = new StringBuilder("neterr");
            sb.append(" type=").append(info.getErrorType())
                    .append(" url=").append(info.getRequestUrl())
                    .append(" code=").append(info.getErrorCode())
                    .append(" sdkCode=").append(info.getSdkErrorCode())
                    .append(" http=").append(info.getHttpStatusCode())
                    .append(" msg=").append(info.getErrorMessage())
                    .append(" orig=").append(info.getOriginalErrorMessage())
                    .append(" net=").append(info.getNetworkType());
            NetworkFailureDiagnostics d = info.getDiagnostics();
            if (d != null) {
                sb.append(" phase=").append(d.getFailurePhase())
                        .append(" elapsed=").append(d.getElapsedMillis())
                        .append(" chain=").append(d.getExceptionChain())
                        .append(" summary=").append(d.getSummary());
            }
            Log.w(TAG, sb.toString());
        } catch (Throwable t) {
            Log.w(TAG, "log network error failed: " + t);
        }
    }

    private void attachMap() {        try {
            if (amap != null) return;
            amap = naviView.getMap();
            if (amap != null) {
                amap.addOnMapClickListener(latLng -> {
                    if (latLng == null) return;
                    if (core.naviState == AmapCollector.ST_NAVIGATING
                            || core.naviState == AmapCollector.ST_PAUSED) return;
                    selectDest("地图选点", latLng.latitude, latLng.longitude, true);
                });
            }
        } catch (Throwable ignore) {}
    }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }

    private GradientDrawable roundBg(int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    private Button makeBtn(String text, View.OnClickListener l) {
        return makeBtn(text, l, false);
    }

    /** 手机触控尺寸按钮：高度不小于 44dp，字号 14sp。 */
    private Button makeBtn(String text, View.OnClickListener l, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setTextColor(primary ? 0xFFFFFFFF : 0xFF1F2937);
        b.setBackground(roundBg(primary ? 0xFF1F6FEB : 0xFFF3F4F6,
                primary ? 0xFF1F6FEB : 0xFFE5E7EB, 12));
        if (l != null) b.setOnClickListener(l);
        return b;
    }

    private Button makeChip(String text, View.OnClickListener l) {
        Button b = makeBtn(text, l, false);
        b.setTextSize(13);
        b.setMinHeight(dp(38));
        b.setMinimumHeight(dp(38));
        b.setPadding(dp(12), dp(4), dp(12), dp(4));
        return b;
    }

    private TextView makeText(String text, int sizeSp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sizeSp);
        t.setTextColor(color);
        return t;
    }

    private LinearLayout.LayoutParams weightLp(float w, int marginRightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, w);
        if (marginRightDp > 0) lp.setMargins(0, 0, dp(marginRightDp), 0);
        return lp;
    }

    private LinearLayout.LayoutParams fullLp(int topDp, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(topDp), 0, dp(bottomDp));
        return lp;
    }

    private LinearLayout buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF3F4F6);

        // 顶部操作栏：常驻一行，导航中追加一行暂停/结束；下方一行状态文字
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setBackgroundColor(0xFFFFFFFF);
        top.setPadding(dp(8), dp(6), dp(8), dp(4));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        Button btnData = makeBtn("数据", v -> finish());
        Button btnOverview = makeBtn("全览", v -> showOverview());
        btnVoice = makeBtn("语音:开", v -> { core.setVoiceEnabled(!core.voiceOn); refreshUi(); });
        btnRecalc = makeBtn("重算", v -> core.reCalculateRoute(currentStrategy()));
        btnPauseTop = makeBtn("暂停", v -> {
            if (core.naviState == AmapCollector.ST_PAUSED) core.resumeNavi();
            else core.pauseNavi();
            refreshUi();
        });
        btnStopTop = makeBtn("结束导航", v -> { core.stopNavi(); refreshUi(); });
        btnStopTop.setTextColor(0xFFDC2626);
        btnStopTop.setBackground(roundBg(0xFFFDECEC, 0xFFF5C2C2, 12));

        row1.addView(btnData, weightLp(1f, 6));
        row1.addView(btnOverview, weightLp(1f, 6));
        row1.addView(btnVoice, weightLp(1f, 6));
        row1.addView(btnRecalc, weightLp(1f, 0));
        top.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(btnPauseTop, weightLp(1f, 6));
        row2.addView(btnStopTop, weightLp(1f, 0));
        top.addView(row2, fullLp(6, 0));

        stateLine = makeText("", 12, 0xFF4B5563);
        stateLine.setMaxLines(2);
        stateLine.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(stateLine, fullLp(4, 2));

        root.addView(top, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        FrameLayout mapBox = new FrameLayout(this);
        naviView = new AMapNaviView(this);
        mapBox.addView(naviView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(0xFFFFFFFF);
        int r = dp(16);
        sheetBg.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        sheet.setBackground(sheetBg);
        sheet.setPadding(dp(12), dp(6), dp(12), dp(12));
        sheet.setElevation(dp(8));

        // 把手行：状态摘要 + 收起/展开
        LinearLayout handle = new LinearLayout(this);
        handle.setOrientation(LinearLayout.HORIZONTAL);
        handle.setGravity(Gravity.CENTER_VERTICAL);
        View grip = new View(this);
        grip.setBackground(roundBg(0xFFD1D5DB, 0, 2));
        LinearLayout.LayoutParams gripLp = new LinearLayout.LayoutParams(dp(36), dp(4));
        gripLp.setMargins(0, 0, dp(8), 0);
        handle.addView(grip, gripLp);
        TextView handleTitle = makeText("路线规划", 15, 0xFF111827);
        handleTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        handle.addView(handleTitle, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        btnToggle = makeBtn("收起", v -> setSheetExpanded(!sheetExpanded));
        btnToggle.setTextSize(13);
        btnToggle.setMinHeight(dp(36));
        btnToggle.setMinimumHeight(dp(36));
        handle.addView(btnToggle);
        handle.setOnClickListener(v -> setSheetExpanded(!sheetExpanded));
        sheet.addView(handle, fullLp(0, 6));

        sheetBody = new LinearLayout(this);
        sheetBody.setOrientation(LinearLayout.VERTICAL);

        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        edSearch = new EditText(this);
        edSearch.setHint("搜索目的地，如 光谷广场");
        edSearch.setHintTextColor(0xFF9CA3AF);
        edSearch.setTextSize(15);
        edSearch.setSingleLine(true);
        edSearch.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        edSearch.setPadding(dp(10), dp(8), dp(10), dp(8));
        edSearch.setMinHeight(dp(46));
        edSearch.setBackground(roundBg(0xFFF3F4F6, 0xFFE5E7EB, 12));
        edSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                ui.removeCallbacks(tipsTask);
                if (s.length() >= 2) ui.postDelayed(tipsTask, 400);
                else if (s.length() == 0) exitSearchMode();
            }
        });
        edSearch.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_UNSPECIFIED) {
                doSearch(edSearch.getText().toString().trim());
                return true;
            }
            return false;
        });
        edSearch.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) enterSearchMode();
        });
        Button btnSearch = makeBtn("搜索", v -> doSearch(edSearch.getText().toString().trim()), true);
        searchRow.addView(edSearch, weightLp(1f, 8));
        searchRow.addView(btnSearch, new LinearLayout.LayoutParams(dp(76), dp(46)));
        sheetBody.addView(searchRow, fullLp(0, 6));

        destView = makeText("", 12, 0xFF6B7280);
        destView.setSingleLine(true);
        destView.setEllipsize(TextUtils.TruncateAt.END);
        sheetBody.addView(destView, fullLp(0, 6));

        resultsBox = new LinearLayout(this);
        resultsBox.setOrientation(LinearLayout.VERTICAL);
        // 结果列表限高并可滚动，键盘弹出时地图仍保留可见区域
        resultsScroll = new ScrollView(this);
        resultsScroll.addView(resultsBox);
        sheetBody.addView(resultsScroll, fullLp(0, 6));
        emptyHint = makeText("", 13, 0xFF6B7280);
        emptyHint.setVisibility(View.GONE);
        sheetBody.addView(emptyHint, fullLp(0, 6));

        btnManual = makeChip("手动输入坐标", v -> {
            boolean show = manualBox.getVisibility() != View.VISIBLE;
            manualBox.setVisibility(show ? View.VISIBLE : View.GONE);
            btnManual.setText(show ? "收起坐标输入" : "手动输入坐标");
            applySheetInsets();
        });
        btnManual.setTextSize(12);
        manualRow = new LinearLayout(this);
        manualRow.setOrientation(LinearLayout.HORIZONTAL);
        manualRow.addView(btnManual);
        TextView mapHint = makeText("点击地图也可选目的地", 12, 0xFF6B7280);
        mapHint.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        manualRow.addView(mapHint, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        sheetBody.addView(manualRow, fullLp(0, 4));

        manualBox = new LinearLayout(this);
        manualBox.setOrientation(LinearLayout.VERTICAL);
        manualBox.setVisibility(View.GONE);
        LinearLayout destRow = new LinearLayout(this);
        destRow.setOrientation(LinearLayout.HORIZONTAL);
        edLat = makeCoordEdit("纬度");
        edLon = makeCoordEdit("经度");
        destRow.addView(edLat, weightLp(1f, 8));
        destRow.addView(edLon, weightLp(1f, 0));
        manualBox.addView(destRow, fullLp(4, 4));
        cbWgs = new CheckBox(this);
        cbWgs.setText("输入为 WGS-84");
        cbWgs.setTextSize(13);
        manualBox.addView(cbWgs);
        sheetBody.addView(manualBox, fullLp(0, 4));

        strategyRow = new LinearLayout(this);
        strategyRow.setOrientation(LinearLayout.HORIZONTAL);
        strategyRow.setGravity(Gravity.CENTER_VERTICAL);
        strategyRow.addView(makeText("策略", 13, 0xFF374151));
        spStrategy = new Spinner(this);
        spStrategy.setMinimumHeight(dp(44));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, STRATEGY_NAMES);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spStrategy.setAdapter(adapter);
        btnCalc = makeBtn("算路", v -> doCalc(), true);
        LinearLayout.LayoutParams calcLp = new LinearLayout.LayoutParams(dp(84), dp(44));
        calcLp.setMargins(dp(8), 0, 0, 0);
        strategyRow.addView(spStrategy, new LinearLayout.LayoutParams(0, dp(44), 1f));
        strategyRow.addView(btnCalc, calcLp);
        sheetBody.addView(strategyRow, fullLp(4, 6));

        histWrap = new HorizontalScrollView(this);
        histWrap.setHorizontalScrollBarEnabled(false);
        histRow = new LinearLayout(this);
        histRow.setOrientation(LinearLayout.HORIZONTAL);
        histWrap.addView(histRow, new HorizontalScrollView.LayoutParams(
                HorizontalScrollView.LayoutParams.WRAP_CONTENT,
                HorizontalScrollView.LayoutParams.WRAP_CONTENT));
        sheetBody.addView(histWrap, fullLp(0, 6));

        sheet.addView(sheetBody);

        // 方案列表与操作按钮在收起态保留，便于对照地图选择路线
        plansBox = new LinearLayout(this);
        plansBox.setOrientation(LinearLayout.VERTICAL);
        sheet.addView(plansBox, fullLp(2, 6));

        actRow = new LinearLayout(this);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        btnStart = makeBtn("开始导航", v -> { core.startNavi(AmapCollector.MODE_GPS); refreshUi(); }, true);
        btnEmu = makeBtn("模拟导航", v -> { core.startNavi(AmapCollector.MODE_EMULATOR); refreshUi(); });
        btnCruise = makeBtn("巡航", v -> { core.startCruise(); refreshUi(); });
        btnStart.setTextSize(13);
        btnEmu.setTextSize(13);
        btnCruise.setTextSize(13);
        actRow.addView(btnStart, weightLp(1.1f, 6));
        actRow.addView(btnEmu, weightLp(1f, 6));
        actRow.addView(btnCruise, weightLp(0.8f, 0));
        sheet.addView(actRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));

        sv.addView(sheet);
        // 面板与地图上下排布而不是覆盖在地图上：选路线时地图始终完整可见
        root.addView(mapBox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return root;
    }

    private EditText makeCoordEdit(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(0xFF9CA3AF);
        e.setTextSize(15);
        e.setSingleLine(true);
        e.setPadding(dp(10), dp(8), dp(10), dp(8));
        e.setMinHeight(dp(46));
        e.setBackground(roundBg(0xFFF9FAFB, 0xFFE5E7EB, 10));
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        return e;
    }

    // ---------------------------------------------------------------- 目的地

    private void prefillDestination() {
        double lat = core.destLat, lon = core.destLon;
        if (lat == 0 && lon == 0) {
            lat = 30.443662;
            lon = 114.082832;
        }
        edLat.setText(String.format(java.util.Locale.US, "%.6f", lat));
        edLon.setText(String.format(java.util.Locale.US, "%.6f", lon));
        if (core.destLat != 0 || core.destLon != 0) {
            destLat = core.destLat;
            destLon = core.destLon;
            destName = "上次目的地";
        }
        updateDestView();
    }

    private void updateDestView() {
        if (destLat == 0 && destLon == 0) {
            destView.setText("未选择目的地：可搜索、点地图或手动输入坐标");
            return;
        }
        String coord = String.format(java.util.Locale.US, "%.6f, %.6f", destLat, destLon);
        destView.setText("目的地：" + (TextUtils.isEmpty(destName) ? coord : destName + "（" + coord + "）"));
    }

    /** 选定目的地；autoCalc 为真时立即算路并收起面板。 */
    private void selectDest(String name, double lat, double lon, boolean autoCalc) {
        destName = name == null ? "" : name;
        destLat = lat;
        destLon = lon;
        edLat.setText(String.format(java.util.Locale.US, "%.6f", lat));
        edLon.setText(String.format(java.util.Locale.US, "%.6f", lon));
        cbWgs.setChecked(false);
        updateDestView();
        setDestMarker(lat, lon);
        hideKeyboard();
        edSearch.clearFocus();
        exitSearchMode();
        if (autoCalc) doCalc();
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
            amap.animateCamera(CameraUpdateFactory.newLatLngZoom(ll, 15));
        } catch (Throwable ignore) {}
    }

    // ---------------------------------------------------------------- 搜索

    private void enterSearchMode() {
        if (searchMode) return;
        searchMode = true;
        setSheetExpanded(true);
        applyPanelVisibility();
    }

    private void exitSearchMode() {
        searchMode = false;
        resultsBox.removeAllViews();
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) resultsScroll.getLayoutParams();
        lp.height = 0;
        resultsScroll.setLayoutParams(lp);
        emptyHint.setText("");
        emptyHint.setVisibility(View.GONE);
        applyPanelVisibility();
    }

    /** 关键词联想：输入 2 个字符后自动请求。 */
    private void requestTips(String keyword) {
        if (keyword.length() < 2) return;
        ServiceSettings.getInstance().setHttpDnsEnabled(false);
        emptyHint.setText("");
        emptyHint.setVisibility(View.GONE);
        final int token = ++searchToken;
        try {
            InputtipsQuery q = new InputtipsQuery(keyword, "");
            if (core.locLat != 0) q.setLocation(new LatLonPoint(core.locLat, core.locLon));
            Inputtips tips = new Inputtips(this, q);
            tips.setInputtipsListener((list, code) -> {
                if (token != searchToken) return;
                Log.i(TAG, "tips code=" + code + " n=" + (list == null ? -1 : list.size()));
                if (code != 1000 || list == null) {
                    showResults(new ArrayList<>(), "搜索失败（错误码 " + code + "）");
                    return;
                }
                List<Object[]> rows = new ArrayList<>();
                for (Tip t : list) {
                    if (t == null || t.getPoint() == null) continue;
                    String addr = join(t.getDistrict(), t.getAddress());
                    rows.add(new Object[]{t.getName(), addr, t.getPoint().getLatitude(), t.getPoint().getLongitude()});
                    if (rows.size() >= MAX_RESULTS) break;
                }
                showResults(rows, "未找到相关地点");
            });
            tips.requestInputtipsAsyn();
            Log.i(TAG, "tips request kw=" + keyword);
        } catch (Throwable t) {
            Log.w(TAG, "tips request failed: " + t);
            showResults(new ArrayList<>(), "搜索服务不可用：" + t);
        }
    }

    /** 关键词搜索：按当前定位 50 km 范围、按距离排序。 */
    private void doSearch(String keyword) {
        if (TextUtils.isEmpty(keyword)) {
            Toast.makeText(this, "请输入地点名称", Toast.LENGTH_SHORT).show();
            return;
        }
        hideKeyboard();
        enterSearchMode();
        ServiceSettings.getInstance().setHttpDnsEnabled(false);
        emptyHint.setText("");
        emptyHint.setVisibility(View.GONE);
        final int token = ++searchToken;
        try {
            PoiSearch.Query query = new PoiSearch.Query(keyword, "", "");
            query.setPageSize(10);
            query.setPageNum(1);
            PoiSearch search = new PoiSearch(this, query);
            search.setOnPoiSearchListener(new PoiSearch.OnPoiSearchListener() {
                @Override public void onPoiSearched(PoiResult result, int code) {
                    if (token != searchToken) return;
                    Log.i(TAG, "poi code=" + code + " n="
                            + (result == null || result.getPois() == null ? -1 : result.getPois().size()));
                    if (code != 1000 || result == null || result.getPois() == null) {
                        showResults(new ArrayList<>(), "搜索失败（错误码 " + code + "）");
                        return;
                    }
                    List<Object[]> rows = new ArrayList<>();
                    for (PoiItem p : result.getPois()) {
                        if (p == null || p.getLatLonPoint() == null) continue;
                        String addr = join(p.getAdName(), p.getSnippet());
                        rows.add(new Object[]{p.getTitle(), addr,
                                p.getLatLonPoint().getLatitude(), p.getLatLonPoint().getLongitude()});
                        if (rows.size() >= MAX_RESULTS) break;
                    }
                    showResults(rows, "未找到相关地点");
                }

                @Override public void onPoiItemSearched(PoiItem item, int code) {}
            });
            if (core.locLat != 0) {
                search.setBound(new PoiSearch.SearchBound(
                        new LatLonPoint(core.locLat, core.locLon), 50000, true));
            }
            search.searchPOIAsyn();
            Log.i(TAG, "poi request kw=" + keyword);
        } catch (Throwable t) {
            Log.w(TAG, "poi request failed: " + t);
            showResults(new ArrayList<>(), "搜索服务不可用：" + t);
        }
    }

    private static String join(String a, String b) {
        String x = a == null ? "" : a.trim();
        String y = b == null ? "" : b.trim();
        if (x.isEmpty()) return y;
        if (y.isEmpty()) return x;
        return x + " " + y;
    }

    private void showResults(List<Object[]> rows, String emptyText) {
        resultsBox.removeAllViews();
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) resultsScroll.getLayoutParams();
        if (rows.isEmpty()) {
            lp.height = 0;
            resultsScroll.setLayoutParams(lp);
            emptyHint.setText(emptyText);
            emptyHint.setVisibility(View.VISIBLE);
            applySheetInsets();
            return;
        }
        lp.height = Math.min(rows.size(), 3) * dp(64);
        resultsScroll.setLayoutParams(lp);
        emptyHint.setVisibility(View.GONE);
        for (Object[] row : rows) {
            final String name = (String) row[0];
            final String addr = (String) row[1];
            final double lat = (Double) row[2];
            final double lon = (Double) row[3];
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setPadding(dp(4), dp(8), dp(4), dp(8));
            item.setMinimumHeight(dp(52));
            TextView nameView = makeText(name, 15, 0xFF111827);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            item.addView(nameView);
            if (!TextUtils.isEmpty(addr)) {
                TextView addrView = makeText(addr, 12, 0xFF6B7280);
                addrView.setSingleLine(true);
                addrView.setEllipsize(TextUtils.TruncateAt.END);
                item.addView(addrView);
            }
            View divider = new View(this);
            divider.setBackgroundColor(0xFFE5E7EB);
            resultsBox.addView(item, fullLp(0, 0));
            resultsBox.addView(divider, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
            item.setOnClickListener(v -> selectDest(name, lat, lon, true));
        }
        applySheetInsets();
    }

    // ---------------------------------------------------------------- 算路

    private int currentStrategy() {
        int pos = spStrategy == null ? 0 : spStrategy.getSelectedItemPosition();
        if (pos < 0 || pos >= STRATEGY_VALUES.length) pos = 0;
        return STRATEGY_VALUES[pos];
    }

    private void doCalc() {
        double lat, lon;
        if (destLat != 0 || destLon != 0) {
            lat = destLat;
            lon = destLon;
        } else {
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
                    }
                } catch (Throwable ignore) {}
            }
            destLat = lat;
            destLon = lon;
            destName = "手动坐标";
            updateDestView();
        }
        hideKeyboard();
        overviewPending = true;
        setDestMarker(lat, lon);
        saveHistory(destName, lat, lon);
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

    // ---------------------------------------------------------------- 历史

    private void loadHistory() {
        histRow.removeAllViews();
        JSONArray arr = readHistory();
        for (int i = 0; i < arr.length(); i++) {
            String item = arr.optString(i, "");
            String[] parts = item.split("\\|");
            if (parts.length != 2) continue;
            final String name = parts[0];
            String[] ll = parts[1].split(",");
            if (ll.length != 2) continue;
            final double lat, lon;
            try {
                lat = Double.parseDouble(ll[0]);
                lon = Double.parseDouble(ll[1]);
            } catch (Throwable t) {
                continue;
            }
            String label = TextUtils.isEmpty(name)
                    ? String.format(java.util.Locale.US, "%.4f,%.4f", lat, lon) : name;
            Button b = makeChip(label, v -> selectDest(name, lat, lon, true));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(6), 0);
            histRow.addView(b, lp);
        }
    }

    private JSONArray readHistory() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            return new JSONArray(sp.getString(KEY_HIST, "[]"));
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private void saveHistory(String name, double lat, double lon) {
        try {
            String item = (name == null ? "" : name.replace('|', ' '))
                    + "|" + String.format(java.util.Locale.US, "%.6f,%.6f", lat, lon);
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

    // ---------------------------------------------------------------- 面板状态

    private void setSheetExpanded(boolean expanded) {
        if (sheetExpanded == expanded) return;
        sheetExpanded = expanded;
        btnToggle.setText(expanded ? "收起" : "展开");
        // 面板伸缩会改变地图高度，路线就绪时重新把整条路线缩放到可见区域
        if (core.naviState == AmapCollector.ST_ROUTE_READY) overviewPending = true;
        applyPanelVisibility();
    }

    /** 面板各区块的可见性：搜索态只显示结果，收起态只保留方案与操作按钮。 */
    private void applyPanelVisibility() {
        int st = core.naviState;
        boolean navigating = (st == AmapCollector.ST_NAVIGATING || st == AmapCollector.ST_PAUSED);
        boolean planning = !navigating && st != AmapCollector.ST_ARRIVED;
        sheet.setVisibility(planning ? View.VISIBLE : View.GONE);
        sheetBody.setVisibility(sheetExpanded ? View.VISIBLE : View.GONE);
        boolean searching = searchMode && sheetExpanded;
        resultsBox.setVisibility(searching ? View.VISIBLE : View.GONE);
        emptyHint.setVisibility(searching && resultsBox.getChildCount() == 0
                && !TextUtils.isEmpty(emptyHint.getText()) ? View.VISIBLE : View.GONE);
        // 搜索态只保留搜索框、已选目的地和结果列表
        int planVis = searching ? View.GONE : View.VISIBLE;
        manualRow.setVisibility(planVis);
        strategyRow.setVisibility(planVis);
        histWrap.setVisibility(planVis);
        if (searching) manualBox.setVisibility(View.GONE);
        plansBox.setVisibility(planVis);
        actRow.setVisibility(planVis);
        applySheetInsets();
    }

    /** 路线就绪或切换方案后把整条路线缩放到可见地图内。 */
    private void applySheetInsets() {
        if (naviView == null || !overviewPending) return;
        overviewPending = false;
        ui.postDelayed(this::showOverview, 350);
    }

    /**
     * 全览：先用导航视图自带全览，再按路线坐标计算边界移动相机。
     * 规划态下导航视图的全览会被定位更新拉回自车位置，因此需要自己算一次。
     */
    private void showOverview() {
        try {
            if (naviView != null) naviView.displayOverview();
        } catch (Throwable ignore) {}
        try {
            if (amap == null) return;
            double[] la = core.routeLat, lo = core.routeLon;
            if (la == null || la.length < 2) return;
            LatLngBounds.Builder b = new LatLngBounds.Builder();
            for (int i = 0; i < la.length; i++) b.include(new LatLng(la[i], lo[i]));
            if (core.locLat != 0 && core.locLon != 0) b.include(new LatLng(core.locLat, core.locLon));
            amap.animateCamera(CameraUpdateFactory.newLatLngBounds(b.build(), dp(48)), 500L, null);
        } catch (Throwable t) {
            Log.w(TAG, "overview camera failed: " + t);
        }
    }

    private void refreshUi() {
        if (stateLine == null || core == null) return;
        int st = core.naviState;
        boolean navigating = (st == AmapCollector.ST_NAVIGATING || st == AmapCollector.ST_PAUSED);

        // 规划态隐藏高德内置诱导布局，避免空白 HUD 遮挡顶部按钮与底部面板；
        // 巡航态没有路线，内置转向提示只显示占位文字，同样隐藏
        boolean wantLayout = navigating || st == AmapCollector.ST_ARRIVED;
        boolean cruise = core.naviMode == AmapCollector.MODE_CRUISE;
        int sig = (wantLayout ? 1 : 0) | (cruise ? 2 : 0);
        if (naviView != null && sig != layoutSig) {
            try {
                AMapNaviViewOptions o = naviView.getViewOptions();
                if (o != null) {
                    o.setLayoutVisible(wantLayout && !cruise);
                    o.setAutoLockCar(wantLayout);
                    naviView.setViewOptions(o);
                }
                // 进入导航后退出规划期的全览，回到跟随自车
                if (wantLayout) naviView.recoverLockMode();
                layoutSig = sig;
            } catch (Throwable ignore) {}
        }

        String stateName = (st >= 0 && st < AmapCollector.STATE_NAMES.length)
                ? AmapCollector.STATE_NAMES[st] : ("#" + st);
        StringBuilder sb = new StringBuilder();
        sb.append(stateName);
        if (core.naviMode != 0 && core.naviMode < AmapCollector.MODE_NAMES.length) {
            sb.append(" · ").append(AmapCollector.MODE_NAMES[core.naviMode]);
        }
        if (!navigating && st != AmapCollector.ST_CALCULATING
                && core.routePoints > 0 && !core.plans.isEmpty()) {
            sb.append(" · ").append(core.plans.size()).append(" 个方案 · ")
                    .append(fmtDist(core.routeLength)).append(" ").append(fmtTime(core.routeTime));
        } else if (navigating && core.routePoints > 0) {
            sb.append(" · 剩余 ").append(fmtDist(core.pathRetainDist))
                    .append(" · 本段 ").append(fmtDist(core.stepRetainDist));
            if (!TextUtils.isEmpty(core.ttsText)) sb.append(" · ").append(core.ttsText);
        } else if (!TextUtils.isEmpty(core.state)) {
            sb.append(" · ").append(core.state);
        }
        if (!TextUtils.isEmpty(core.errorText)) sb.append(" ").append(core.errorText);
        stateLine.setText(sb.toString());

        boolean showPause = navigating;
        boolean showStop = navigating || st == AmapCollector.ST_ARRIVED;
        btnPauseTop.setVisibility(showPause ? View.VISIBLE : View.GONE);
        btnPauseTop.setText(st == AmapCollector.ST_PAUSED ? "继续" : "暂停");
        btnStopTop.setVisibility(showStop ? View.VISIBLE : View.GONE);
        ((View) btnPauseTop.getParent()).setVisibility(showStop ? View.VISIBLE : View.GONE);
        btnVoice.setText(core.voiceOn ? "语音:开" : "语音:关");

        boolean hasPlans = !core.plans.isEmpty();
        boolean busy = st == AmapCollector.ST_CALCULATING;
        if (btnCalc != null) btnCalc.setEnabled(!busy);
        if (btnRecalc != null) btnRecalc.setEnabled(!busy && (hasPlans || navigating));
        setEnabledLook(btnStart, hasPlans && !busy);
        setEnabledLook(btnEmu, hasPlans && !busy);
        setEnabledLook(btnCruise, !busy);

        rebuildPlans();
        applyPanelVisibility();

        // 每次进入路线就绪态时收起一次面板，让整条路线落在可见地图上；之后手动展开不再被收起
        if (st != AmapCollector.ST_ROUTE_READY) {
            routeReadySeen = false;
        } else if (!routeReadySeen) {
            routeReadySeen = true;
            if (hasPlans && !searchMode && sheetExpanded) {
                overviewPending = true;
                setSheetExpanded(false);
            }
        }
    }

    private boolean routeReadySeen = false;

    private static void setEnabledLook(Button b, boolean enabled) {
        if (b == null) return;
        b.setEnabled(enabled);
        b.setAlpha(enabled ? 1f : 0.45f);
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
            Button b = new Button(this);
            b.setText(t.toString());
            b.setAllCaps(false);
            b.setTextSize(13);
            b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setPadding(dp(12), dp(6), dp(12), dp(6));
            b.setMinHeight(dp(44));
            b.setMinimumHeight(dp(44));
            b.setTextColor(i == sel ? 0xFF1F5FBF : 0xFF1A1A1A);
            b.setBackground(roundBg(i == sel ? 0xFFE8F0FE : 0xFFF3F4F6,
                    i == sel ? 0xFF1F6FEB : 0xFFE5E7EB, 12));
            b.setEnabled(canSelect);
            b.setOnClickListener(v -> {
                core.selectPlan(idx);
                overviewPending = true;
                setSheetExpanded(false);
                refreshUi();
            });
            plansBox.addView(b, fullLp(2, 2));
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
