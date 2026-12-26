package com.senseauto.amapapp;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.util.Base64;
import android.util.Log;

import com.amap.api.location.AMapLocation;
import com.amap.api.location.AMapLocationClient;
import com.amap.api.location.AMapLocationClientOption;
import com.amap.api.location.AMapLocationListener;
import com.amap.api.maps.MapsInitializer;
import com.amap.api.navi.AMapNavi;
import com.amap.api.navi.SimpleNaviListener;
import com.amap.api.navi.enums.NaviType;
import com.amap.api.navi.enums.PathPlanningStrategy;
import com.amap.api.navi.model.AMapCalcRouteResult;
import com.amap.api.navi.model.AMapLaneInfo;
import com.amap.api.navi.model.AMapNaviCross;
import com.amap.api.navi.model.AMapNaviLocation;
import com.amap.api.navi.model.AMapNaviPath;
import com.amap.api.navi.model.NaviInfo;
import com.amap.api.navi.model.NaviLatLng;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 高德导航核心：进程级单例，负责算路、多方案、诱导、车道/路口、语音、重算与车端上报。
 * 采集服务启动时挂载 NetTransport，停止时置空；导航不依赖采集服务运行。
 */
public final class AmapCollector implements AMapLocationListener {
    private static final String TAG = "AmapCollector";

    public interface StateListener {
        void onNaviChanged();
    }

    public static final int ST_IDLE = 0;
    public static final int ST_CALCULATING = 1;
    public static final int ST_ROUTE_READY = 2;
    public static final int ST_NAVIGATING = 3;
    public static final int ST_PAUSED = 4;
    public static final int ST_ARRIVED = 5;
    public static final int ST_ERROR = 6;

    public static final int MODE_NONE = 0;
    public static final int MODE_GPS = 1;
    public static final int MODE_EMULATOR = 2;
    public static final int MODE_CRUISE = 3;

    public static final String[] STATE_NAMES = {
            "未算路", "算路中", "路线就绪", "导航中", "已暂停", "已到达", "出错"
    };
    public static final String[] MODE_NAMES = {"无", "GPS", "模拟", "巡航"};

    /** 路径分段元信息：对应路线点数组的下标区间、长度、耗时、红绿灯数与主路名。 */
    public static final class Step {
        public final int start, end, length, time, lights;
        public final String road;

        Step(int start, int end, int length, int time, int lights, String road) {
            this.start = start;
            this.end = end;
            this.length = length;
            this.time = time;
            this.lights = lights;
            this.road = road == null ? "" : road;
        }
    }

    public static final class Plan {
        public final int routeId;
        public final long pathId;
        public final int length;
        public final int time;
        public final int toll;
        public final int lights;
        public final String label;
        public final double[] lat;
        public final double[] lon;
        public final Step[] steps;

        Plan(int routeId, long pathId, int length, int time, int toll, int lights,
             String label, double[] lat, double[] lon, Step[] steps) {
            this.routeId = routeId;
            this.pathId = pathId;
            this.length = length;
            this.time = time;
            this.toll = toll;
            this.lights = lights;
            this.label = label == null ? "" : label;
            this.lat = lat;
            this.lon = lon;
            this.steps = steps == null ? new Step[0] : steps;
        }
    }

    private static volatile AmapCollector instance;

    public static synchronized AmapCollector get(Context ctx) {
        if (instance == null) {
            instance = new AmapCollector(ctx.getApplicationContext());
            instance.start();
        }
        return instance;
    }

    public static AmapCollector getInstance() {
        return instance;
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile NetTransport tx;
    private volatile boolean started = false;

    private AMapNavi navi;
    private AMapLocationClient locClient;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private long lastRouteHandledMs = 0;

    private int naviSeq = 0;
    private int routeSeq = 0;
    private int stateSeq = 0;
    private int auxSeq = 0;
    private int revision = 0;
    private volatile int startingMode = MODE_NONE;

    private double pendingSLat, pendingSLon, pendingDLat, pendingDLon;
    private int pendingStrategy = PathPlanningStrategy.DRIVING_MULTIPLE_ROUTES_DEFAULT;
    private volatile boolean hasPendingRoute = false;

    public volatile String state = "未初始化";
    public volatile boolean initOk = false;
    private volatile boolean naviReady = false;

    public volatile int naviState = ST_IDLE;
    public volatile int naviMode = MODE_NONE;
    public volatile int errorCode = 0;
    public volatile String errorText = "";

    public volatile double destLat = 0, destLon = 0;
    public volatile List<Plan> plans = Collections.emptyList();
    public volatile int selectedIndex = -1;
    public volatile long selectedPathId = 0;

    public volatile int routePoints = 0;
    public volatile int routeLength = 0;
    public volatile int routeTime = 0;
    public volatile double[] routeLat = new double[0];
    public volatile double[] routeLon = new double[0];
    private volatile Step[] routeSteps = new Step[0];
    private long lastRouteSentMs = 0;
    private static final long ROUTE_RESEND_MS = 2000;

    public volatile String curRoad = "";
    public volatile String nextRoad = "";
    public volatile int pathRetainDist = 0;
    public volatile int stepRetainDist = 0;
    public volatile int pathRetainTime = 0;
    public volatile int stepRetainTime = 0;
    public volatile int iconType = 0;
    public volatile double naviLat = 0, naviLon = 0;

    public volatile double locLat = 0, locLon = 0, locAcc = 0, locSpeed = 0, locBearing = 0;
    private volatile InsTracker insTracker;

    public void setInsTracker(InsTracker tracker) {
        this.insTracker = tracker;
    }
    public final AtomicLong naviCount = new AtomicLong();

    public volatile String ttsText = "";
    public volatile boolean voiceOn = true;
    private String lastTts = "";
    private long lastTtsMs = 0;

    public volatile int laneCount = 0;
    public volatile int laneRecommended = -1;
    public volatile int[] laneBack = new int[0];
    public volatile int[] laneFront = new int[0];
    public volatile String crossImage = "";
    public volatile int crossWidth = 0;
    public volatile int crossHeight = 0;

    private final CopyOnWriteArraySet<StateListener> listeners = new CopyOnWriteArraySet<>();

    private AmapCollector(Context ctx) {
        this.ctx = ctx;
    }

    public void addStateListener(StateListener l) {
        if (l != null) listeners.add(l);
    }

    public void removeStateListener(StateListener l) {
        if (l != null) listeners.remove(l);
    }

    public void setTransport(NetTransport t) {
        this.tx = t;
        if (t != null) publishState();
    }

    public synchronized void start() {
        if (started) return;
        started = true;
        try {
            MapsInitializer.updatePrivacyShow(ctx, true, true);
            MapsInitializer.updatePrivacyAgree(ctx, true);
            AMapLocationClient.updatePrivacyShow(ctx, true, true);
            AMapLocationClient.updatePrivacyAgree(ctx, true);

            String key = readApiKey();
            if (key != null && !key.isEmpty()) {
                MapsInitializer.setApiKey(key);
                AMapNavi.setApiKey(ctx, key);
                AMapLocationClient.setApiKey(key);
            } else {
                state = "缺少高德 key";
            }
            navi = AMapNavi.getInstance(ctx);
            navi.addAMapNaviListener(naviListener);
            // 语音由本类用系统 TTS 播报 onGetNavigationText 文本，关闭 SDK 内置语音避免重复
            try { navi.setUseInnerVoice(false); } catch (Throwable ignore) {}
            initOk = true;
            state = "SDK " + AMapNavi.getVersion() + " 就绪";

            initTts();

            locClient = new AMapLocationClient(ctx);
            AMapLocationClientOption opt = new AMapLocationClientOption();
            opt.setLocationMode(AMapLocationClientOption.AMapLocationMode.Hight_Accuracy);
            opt.setInterval(1000);
            opt.setNeedAddress(false);
            locClient.setLocationOption(opt);
            locClient.setLocationListener(this);
            locClient.startLocation();
        } catch (Throwable t) {
            state = "初始化失败: " + t;
            Log.e(TAG, "start", t);
        }
        scheduleRouteResend();
    }

    /** ROUTE/ROUTE_STEPS/NAVI_STATE/NAVI_AUX 周期重发（0.5 Hz），状态变化时另有立即发送；revision 只在路径变化时递增。 */
    private void scheduleRouteResend() {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (!started) return;
                try {
                    long nowMs = System.currentTimeMillis();
                    if (tx != null && routeLat != null && routeLat.length > 0
                            && nowMs - lastRouteSentMs >= 1500) {
                        sendRouteFrames(TimeSource.nowNs());
                    }
                    publishState(false);
                    sendAux();
                } catch (Throwable t) {
                    Log.w(TAG, "resend route", t);
                }
                main.postDelayed(this, ROUTE_RESEND_MS);
            }
        }, ROUTE_RESEND_MS);
    }

    public void stop() {
        startingMode = MODE_NONE;
        try { if (navi != null) navi.stopNavi(); } catch (Throwable ignore) {}
        try { if (navi != null) navi.removeAMapNaviListener(naviListener); } catch (Throwable ignore) {}
        try { if (locClient != null) { locClient.stopLocation(); locClient.onDestroy(); } } catch (Throwable ignore) {}
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Throwable ignore) {}
        started = false;
    }

    private String readApiKey() {
        try {
            ApplicationInfo ai = ctx.getPackageManager()
                    .getApplicationInfo(ctx.getPackageName(), PackageManager.GET_META_DATA);
            return ai.metaData == null ? null : ai.metaData.getString("com.amap.api.v2.apikey");
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 对外操作

    /** 计算驾车路线；起终点为 GCJ-02 经纬度。算路成功只进入方案预览，不自动开始导航。 */
    public boolean startRoute(double sLat, double sLon, double dLat, double dLon, int strategy) {
        if (navi == null) { state = "导航未初始化"; return false; }
        destLat = dLat;
        destLon = dLon;
        if (!naviReady) {
            pendingSLat = sLat; pendingSLon = sLon; pendingDLat = dLat; pendingDLon = dLon;
            pendingStrategy = strategy;
            hasPendingRoute = true;
            state = "等待导航初始化后算路";
            notifyListeners();
            return true;
        }
        try {
            startingMode = MODE_NONE;
            if (naviState == ST_NAVIGATING || naviState == ST_PAUSED || naviState == ST_ARRIVED) {
                try { navi.stopNavi(); } catch (Throwable ignore) {}
            }
            naviMode = MODE_NONE;
            clearNaviIndicators(false);
            stopSpeak();
            errorCode = 0;
            errorText = "";
            naviState = ST_CALCULATING;
            state = "算路中";
            publishState();

            List<NaviLatLng> from = new ArrayList<>();
            from.add(new NaviLatLng(sLat, sLon));
            List<NaviLatLng> to = new ArrayList<>();
            to.add(new NaviLatLng(dLat, dLon));
            boolean ok = navi.calculateDriveRoute(from, to, new ArrayList<>(), strategy);
            if (!ok) {
                naviState = ST_ERROR;
                errorCode = -1;
                state = "算路请求失败";
                publishState();
            }
            return ok;
        } catch (Throwable t) {
            naviState = ST_ERROR;
            errorCode = -3;
            state = "算路异常: " + t;
            Log.e(TAG, "startRoute", t);
            publishState();
            return false;
        }
    }

    public boolean startRouteWithCurrent(double dLat, double dLon, int strategy) {
        double sLat = locLat != 0 ? locLat : 30.533215;
        double sLon = locLon != 0 ? locLon : 114.170620;
        return startRoute(sLat, sLon, dLat, dLon, strategy);
    }

    /** 在方案预览态切换方案，并重发 ROUTE 帧。 */
    public boolean selectPlan(int idx) {
        List<Plan> cur = plans;
        if (navi == null || idx < 0 || idx >= cur.size()) return false;
        if (naviState != ST_ROUTE_READY && naviState != ST_IDLE && naviState != ST_ERROR) return false;
        Plan p = cur.get(idx);
        boolean ok = true;
        if (cur.size() > 1 && naviState == ST_ROUTE_READY) {
            try { ok = navi.selectRouteId(p.routeId); } catch (Throwable t) { ok = false; }
        }
        if (!ok) {
            state = "切换方案失败";
            notifyListeners();
            return false;
        }
        selectedIndex = idx;
        applyPlanRoute(p);
        state = "已选方案" + (idx + 1) + " 长度=" + routeLength + "m";
        publishState();
        return true;
    }

    /** mode: MODE_GPS / MODE_EMULATOR / MODE_CRUISE。 */
    public boolean startNavi(int mode) {
        if (navi == null) { state = "导航未初始化"; return false; }
        if (naviState == ST_NAVIGATING || naviState == ST_PAUSED) return true;
        if (mode == MODE_GPS || mode == MODE_EMULATOR) {
            if (plans.isEmpty() || routePoints <= 0) {
                state = "请先算路";
                notifyListeners();
                return false;
            }
        }
        if (mode != MODE_GPS && mode != MODE_EMULATOR && mode != MODE_CRUISE) return false;
        if (mode == MODE_CRUISE) {
            try { navi.stopNavi(); } catch (Throwable ignore) {}
            clearNaviIndicators(true);
        }
        startingMode = mode;
        state = mode == MODE_GPS ? "启动导航中" : (mode == MODE_EMULATOR ? "启动模拟导航中" : "启动巡航中");
        notifyListeners();
        startNaviWithRetry(mode, 3);
        return true;
    }

    public boolean startCruise() {
        return startNavi(MODE_CRUISE);
    }

    private void startNaviWithRetry(final int mode, final int attemptsLeft) {
        main.postDelayed(() -> {
            try {
                if (navi == null || startingMode != mode) return;
                if (mode == MODE_GPS || mode == MODE_CRUISE) {
                    if (!navi.isGpsReady()) navi.startGPS();
                }
                if (mode == MODE_EMULATOR) {
                    try { navi.setEmulatorNaviSpeed(60); } catch (Throwable ignore) {}
                }
                int type = mode == MODE_GPS ? NaviType.GPS
                        : (mode == MODE_EMULATOR ? NaviType.EMULATOR : NaviType.CRUISE);
                boolean ok = navi.startNavi(type);
                Log.i(TAG, "startNavi mode=" + mode + " ok=" + ok + " isGpsReady=" + navi.isGpsReady());
                if (ok) {
                    startingMode = MODE_NONE;
                    naviMode = mode;
                    naviState = ST_NAVIGATING;
                    errorCode = 0;
                    errorText = "";
                    state = mode == MODE_GPS ? "导航中"
                            : (mode == MODE_EMULATOR ? "模拟导航中" : "巡航中");
                    publishState();
                } else if (attemptsLeft > 0) {
                    startNaviWithRetry(mode, attemptsLeft - 1);
                } else {
                    startingMode = MODE_NONE;
                    naviMode = MODE_NONE;
                    naviState = ST_ERROR;
                    errorCode = -2;
                    state = "启动导航失败";
                    publishState();
                }
            } catch (Throwable t) {
                startingMode = MODE_NONE;
                naviState = ST_ERROR;
                errorCode = -3;
                state = "启动导航异常: " + t;
                publishState();
            }
        }, 500);
    }

    public void pauseNavi() {
        if (navi == null || naviState != ST_NAVIGATING) return;
        try {
            navi.pauseNavi();
            naviState = ST_PAUSED;
            state = "导航已暂停";
            publishState();
        } catch (Throwable t) {
            Log.w(TAG, "pauseNavi", t);
        }
    }

    public void resumeNavi() {
        if (navi == null || naviState != ST_PAUSED) return;
        try {
            navi.resumeNavi();
            naviState = ST_NAVIGATING;
            state = "导航中";
            publishState();
        } catch (Throwable t) {
            Log.w(TAG, "resumeNavi", t);
        }
    }

    public void stopNavi() {
        startingMode = MODE_NONE;
        boolean wasCruise = naviMode == MODE_CRUISE;
        try { if (navi != null) navi.stopNavi(); } catch (Throwable ignore) {}
        naviMode = MODE_NONE;
        clearNaviIndicators(true);
        stopSpeak();
        if (routePoints > 0 && !wasCruise) {
            naviState = ST_ROUTE_READY;
            state = "已结束导航";
        } else {
            naviState = ST_IDLE;
            state = wasCruise ? "已结束巡航" : "未算路";
        }
        publishState();
    }

    public boolean reCalculateRoute(int strategy) {
        if (navi == null) return false;
        if (naviState == ST_NAVIGATING || naviState == ST_PAUSED) {
            try {
                boolean ok = navi.reCalculateRoute(strategy);
                state = ok ? "重新算路中" : "重算请求失败";
                notifyListeners();
                return ok;
            } catch (Throwable t) {
                state = "重算异常: " + t;
                notifyListeners();
                return false;
            }
        }
        if (destLat == 0 && destLon == 0) {
            state = "无目的地";
            notifyListeners();
            return false;
        }
        return startRouteWithCurrent(destLat, destLon, strategy);
    }

    public void setVoiceEnabled(boolean on) {
        voiceOn = on;
        if (!on) stopSpeak();
        notifyListeners();
    }

    // ---------------------------------------------------------------- 内部处理

    private Plan toPlan(int routeId, AMapNaviPath path) {
        if (path == null) return null;
        List<NaviLatLng> coords = path.getCoordList();
        if (coords == null || coords.isEmpty()) return null;
        int n = coords.size();
        double[] lat = new double[n], lon = new double[n];
        for (int i = 0; i < n; i++) {
            lat[i] = coords.get(i).getLatitude();
            lon[i] = coords.get(i).getLongitude();
        }
        String label = "";
        try {
            String m = path.getMainRoadInfo();
            if (m != null) label = m;
        } catch (Throwable ignore) {}
        return new Plan(routeId, path.getPathid(), path.getAllLength(), path.getAllTime(),
                path.getTollCost(), path.getTrafficLightCount(), label, lat, lon, toSteps(path));
    }

    private static Step[] toSteps(AMapNaviPath path) {
        try {
            List<com.amap.api.navi.model.AMapNaviStep> raw = path.getSteps();
            if (raw == null || raw.isEmpty()) return new Step[0];
            int n = Math.min(raw.size(), 256);
            List<Step> out = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                com.amap.api.navi.model.AMapNaviStep s = raw.get(i);
                if (s == null) continue;
                int lights = 0;
                try { lights = s.getTrafficLightCount(); } catch (Throwable ignore) {}
                String road = "";
                try {
                    List<com.amap.api.navi.model.AMapNaviLink> links = s.getLinks();
                    if (links != null) {
                        for (com.amap.api.navi.model.AMapNaviLink l : links) {
                            if (l == null) continue;
                            String rn = l.getRoadName();
                            if (rn != null && !rn.trim().isEmpty()) { road = rn.trim(); break; }
                        }
                    }
                } catch (Throwable ignore) {}
                out.add(new Step(s.getStartIndex(), s.getEndIndex(), s.getLength(),
                        s.getTime(), lights, road));
            }
            return out.toArray(new Step[0]);
        } catch (Throwable t) {
            return new Step[0];
        }
    }

    private void applyPlanRoute(Plan p) {
        selectedPathId = p.pathId;
        routeLat = p.lat;
        routeLon = p.lon;
        routePoints = p.lat.length;
        routeLength = p.length;
        routeTime = p.time;
        routeSteps = p.steps == null ? new Step[0] : p.steps;
        revision++;
        try {
            sendRouteFrames(TimeSource.nowNs());
        } catch (Throwable t) {
            Log.e(TAG, "send route", t);
        }
    }

    private void sendRouteFrames(long nowNs) {
        NetTransport t = tx;
        if (t == null) return;
        double[] lat = routeLat;
        double[] lon = routeLon;
        if (lat == null || lon == null || lat.length == 0 || lon.length != lat.length) return;
        byte[] f = Protocol.route(routeSeq++, nowNs, selectedPathId, revision,
                lat, lon, 0, lat.length);
        t.send(Protocol.T_ROUTE, f);
        Step[] steps = routeSteps;
        if (steps != null && steps.length > 0) {
            int n = Math.min(steps.length, 256);
            int[] start = new int[n], end = new int[n], len = new int[n],
                    time = new int[n], lights = new int[n];
            String[] roads = new String[n];
            for (int i = 0; i < n; i++) {
                Step s = steps[i];
                start[i] = s.start; end[i] = s.end; len[i] = s.length;
                time[i] = s.time; lights[i] = s.lights; roads[i] = s.road;
            }
            t.send(Protocol.T_ROUTE_STEPS, Protocol.routeSteps(
                    routeSeq++, nowNs, selectedPathId, revision, start, end, len, time, lights, roads));
        }
        lastRouteSentMs = System.currentTimeMillis();
    }

    private void onRoute() {
        try {
            // 算路成功会同时回调两种签名，只处理一次
            long now = System.currentTimeMillis();
            if (now - lastRouteHandledMs < 1000) return;
            lastRouteHandledMs = now;

            boolean navigating = (naviState == ST_NAVIGATING || naviState == ST_PAUSED);
            AMapNaviPath mainPath = navi.getNaviPath();
            HashMap<Integer, AMapNaviPath> pathMap = navi.getNaviPaths();
            List<Plan> newPlans = new ArrayList<>();
            if (pathMap != null && !pathMap.isEmpty()) {
                for (Map.Entry<Integer, AMapNaviPath> e : pathMap.entrySet()) {
                    Plan p = toPlan(e.getKey(), e.getValue());
                    if (p != null) newPlans.add(p);
                }
                Collections.sort(newPlans, (a, b) -> Integer.compare(a.time, b.time));
            } else if (mainPath != null) {
                Plan p = toPlan(0, mainPath);
                if (p != null) newPlans.add(p);
            }
            if (newPlans.isEmpty()) {
                if (navigating) {
                    state = "重算成功但无路径";
                    notifyListeners();
                } else {
                    naviState = ST_ERROR;
                    errorCode = -1;
                    state = "算路成功但无路径";
                    publishState();
                }
                return;
            }
            plans = Collections.unmodifiableList(newPlans);
            int sel = 0;
            if (mainPath != null) {
                for (int i = 0; i < newPlans.size(); i++) {
                    if (newPlans.get(i).pathId == mainPath.getPathid()) { sel = i; break; }
                }
            }
            selectedIndex = sel;
            applyPlanRoute(newPlans.get(sel));
            if (navigating) {
                state = "重算成功 点数=" + routePoints + " 长度=" + routeLength + "m";
                publishState();
            } else {
                naviState = ST_ROUTE_READY;
                errorCode = 0;
                errorText = "";
                state = "算路成功 方案=" + newPlans.size() + " 点数=" + routePoints + " 长度=" + routeLength + "m";
                publishState();
            }
        } catch (Throwable t) {
            state = "路径编码失败: " + t;
            Log.e(TAG, "onRoute", t);
            notifyListeners();
        }
    }

    private void handleRouteFailure(int code, String desc) {
        errorCode = code;
        errorText = desc == null ? "" : desc;
        String msg = "算路失败 code=" + code + (errorText.isEmpty() ? "" : " " + errorText);
        if (naviState == ST_NAVIGATING || naviState == ST_PAUSED) {
            // 导航中重算失败，保持原有导航状态
            state = "重算失败 code=" + code + (errorText.isEmpty() ? "" : " " + errorText);
            notifyListeners();
        } else {
            naviState = ST_ERROR;
            plans = Collections.emptyList();
            selectedIndex = -1;
            state = msg;
            publishState();
        }
        Log.w(TAG, msg);
    }

    private void clearNaviIndicators(boolean notify) {
        curRoad = "";
        nextRoad = "";
        pathRetainDist = 0;
        stepRetainDist = 0;
        pathRetainTime = 0;
        stepRetainTime = 0;
        iconType = 0;
        laneCount = 0;
        laneRecommended = -1;
        laneBack = new int[0];
        laneFront = new int[0];
        crossImage = "";
        crossWidth = 0;
        crossHeight = 0;
        ttsText = "";
        if (notify) {
            sendAux();
            notifyListeners();
        }
    }

    private void publishState() {
        publishState(true);
    }

    private void publishState(boolean notify) {
        try {
            NetTransport t = tx;
            if (t != null) {
                int sel = selectedIndex < 0 ? 0xFF : selectedIndex;
                byte[] f = Protocol.naviState(stateSeq++, TimeSource.nowNs(), naviState, naviMode,
                        plans.size(), errorCode, selectedPathId, routeLength, routeTime, sel);
                t.send(Protocol.T_NAVI_STATE, f);
            }
        } catch (Throwable t) {
            Log.w(TAG, "send navi state", t);
        }
        if (notify) notifyListeners();
    }

    private void sendAux() {
        try {
            NetTransport t = tx;
            if (t == null) return;
            byte[] f = Protocol.naviAux(auxSeq++, TimeSource.nowNs(), laneCount,
                    laneRecommended < 0 ? 0xFF : laneRecommended,
                    crossWidth, crossHeight, ttsText, laneBack, laneFront);
            t.send(Protocol.T_NAVI_AUX, f);
        } catch (Throwable t) {
            Log.w(TAG, "send navi aux", t);
        }
    }

    private void notifyListeners() {
        if (listeners.isEmpty()) return;
        Runnable r = () -> {
            for (StateListener l : listeners) {
                try { l.onNaviChanged(); } catch (Throwable ignore) {}
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else main.post(r);
    }

    // ---------------------------------------------------------------- 语音

    private void initTts() {
        try {
            tts = new TextToSpeech(ctx, status -> {
                try {
                    if (status == TextToSpeech.SUCCESS && tts != null) {
                        int r = tts.setLanguage(Locale.CHINA);
                        ttsReady = r != TextToSpeech.LANG_MISSING_DATA
                                && r != TextToSpeech.LANG_NOT_SUPPORTED;
                        Log.i(TAG, "TTS init ready=" + ttsReady + " result=" + r);
                    }
                } catch (Throwable t) {
                    ttsReady = false;
                }
            });
        } catch (Throwable t) {
            ttsReady = false;
            Log.w(TAG, "TTS init failed", t);
        }
    }

    private void speak(String text) {
        if (!voiceOn || text == null || text.isEmpty()) return;
        TextToSpeech t = tts;
        if (t == null || !ttsReady) return;
        try {
            t.speak(text, TextToSpeech.QUEUE_ADD, null, "navi");
        } catch (Throwable ignore) {}
    }

    private void stopSpeak() {
        try { if (tts != null) tts.stop(); } catch (Throwable ignore) {}
    }

    private void handleNaviText(String text) {
        if (text == null) return;
        text = text.trim();
        if (text.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (text.equals(lastTts) && now - lastTtsMs < 1000) return;
        lastTts = text;
        lastTtsMs = now;
        ttsText = text;
        speak(text);
        sendAux();
        notifyListeners();
    }

    // ---------------------------------------------------------------- 高德回调

    private final SimpleNaviListener naviListener = new SimpleNaviListener() {
        @Override public void onInitNaviSuccess() {
            initOk = true;
            naviReady = true;
            state = "导航初始化成功";
            try { navi.setMultipleRouteNaviMode(true); } catch (Throwable ignore) {}
            if (hasPendingRoute) {
                hasPendingRoute = false;
                startRoute(pendingSLat, pendingSLon, pendingDLat, pendingDLon, pendingStrategy);
            } else {
                notifyListeners();
            }
        }

        @Override public void onInitNaviFailure() {
            initOk = false;
            state = "导航初始化失败";
            notifyListeners();
        }

        @Override public void onCalculateRouteSuccess(AMapCalcRouteResult result) {
            onRoute();
        }

        @Override public void onCalculateRouteSuccess(int[] ids) {
            onRoute();
        }

        @Override public void onCalculateRouteFailure(int code) {
            handleRouteFailure(code, "");
        }

        @Override public void onCalculateRouteFailure(AMapCalcRouteResult r) {
            String desc = r == null ? "" : r.getErrorDescription();
            handleRouteFailure(r == null ? -1 : r.getErrorCode(), desc);
        }

        @Override public void onNaviInfoUpdate(NaviInfo info) {
            if (info == null) return;
            curRoad = info.getCurrentRoadName() == null ? "" : info.getCurrentRoadName();
            nextRoad = info.getNextRoadName() == null ? "" : info.getNextRoadName();
            pathRetainDist = info.getPathRetainDistance();
            stepRetainDist = info.getCurStepRetainDistance();
            pathRetainTime = info.getPathRetainTime();
            stepRetainTime = info.getCurStepRetainTime();
            iconType = info.getIconType();
            try {
                NetTransport t = tx;
                if (t != null) {
                    byte[] f = Protocol.navi(naviSeq++, TimeSource.nowNs(),
                            info.getCurStep(), info.getCurLink(), info.getIconType(),
                            info.getCurStepRetainDistance(), info.getCurStepRetainTime(), 0,
                            info.getPathRetainDistance(), info.getPathRetainTime(), curRoad, nextRoad);
                    t.send(Protocol.T_NAVI, f);
                }
            } catch (Throwable e) {
                Log.w(TAG, "send navi", e);
            }
            naviCount.incrementAndGet();
        }

        @Override public void onLocationChange(AMapNaviLocation loc) {
            if (loc != null && loc.getCoord() != null) {
                naviLat = loc.getCoord().getLatitude();
                naviLon = loc.getCoord().getLongitude();
            }
        }

        @Override public void onArriveDestination() {
            naviState = ST_ARRIVED;
            naviMode = MODE_NONE;
            state = "已到达目的地";
            publishState();
        }

        @Override public void onEndEmulatorNavi() {
            naviState = ST_ARRIVED;
            naviMode = MODE_NONE;
            state = "模拟导航结束";
            publishState();
        }

        @Override public void onReCalculateRouteForYaw() {
            state = "偏航重算";
            notifyListeners();
        }

        @Override public void onReCalculateRouteForTrafficJam() {
            state = "拥堵重算";
            notifyListeners();
        }

        @Override public void onGetNavigationText(int type, String text) {
            handleNaviText(text);
        }

        @Override public void onGetNavigationText(String text) {
            handleNaviText(text);
        }

        @Override public void showLaneInfo(AMapLaneInfo[] laneInfos, byte[] laneBackground, byte[] laneSelect) {
            if (laneInfos == null || laneInfos.length == 0) {
                clearLaneInfo();
                return;
            }
            int n = laneInfos.length;
            int[] back = new int[n];
            int[] front = new int[n];
            int rec = -1;
            for (int i = 0; i < n; i++) {
                back[i] = (laneBackground != null && i < laneBackground.length) ? laneBackground[i] : 0;
                front[i] = (laneSelect != null && i < laneSelect.length) ? laneSelect[i] : 0;
                if (rec < 0 && laneSelect != null && i < laneSelect.length && laneSelect[i] != 0) rec = i;
            }
            if (rec < 0) {
                for (int i = 0; i < n; i++) {
                    try {
                        if (laneInfos[i] != null && laneInfos[i].isRecommended()) { rec = i; break; }
                    } catch (Throwable ignore) {}
                }
            }
            laneCount = n;
            laneBack = back;
            laneFront = front;
            laneRecommended = rec;
            sendAux();
            notifyListeners();
        }

        @Override public void showLaneInfo(AMapLaneInfo laneInfo) {
            if (laneInfo == null) {
                clearLaneInfo();
                return;
            }
            int n = Math.max(1, laneInfo.laneCount);
            int[] back = new int[n];
            int[] front = new int[n];
            if (laneInfo.backgroundLane != null) {
                for (int i = 0; i < n && i < laneInfo.backgroundLane.length; i++) back[i] = laneInfo.backgroundLane[i];
            }
            if (laneInfo.frontLane != null) {
                for (int i = 0; i < n && i < laneInfo.frontLane.length; i++) front[i] = laneInfo.frontLane[i];
            }
            laneCount = n;
            laneBack = back;
            laneFront = front;
            laneRecommended = -1;
            sendAux();
            notifyListeners();
        }

        @Override public void hideLaneInfo() {
            clearLaneInfo();
        }

        @Override public void showCross(AMapNaviCross cross) {
            if (cross == null) return;
            Bitmap bmp = null;
            try { bmp = cross.getBitmap(); } catch (Throwable ignore) {}
            if (bmp != null) {
                crossWidth = bmp.getWidth();
                crossHeight = bmp.getHeight();
                crossImage = encodeJpeg(bmp);
            } else {
                crossWidth = cross.getWidth();
                crossHeight = cross.getHeight();
                crossImage = "";
            }
            sendAux();
            notifyListeners();
        }

        @Override public void hideCross() {
            crossWidth = 0;
            crossHeight = 0;
            crossImage = "";
            sendAux();
            notifyListeners();
        }
    };

    private void clearLaneInfo() {
        laneCount = 0;
        laneRecommended = -1;
        laneBack = new int[0];
        laneFront = new int[0];
        sendAux();
        notifyListeners();
    }

    private static String encodeJpeg(Bitmap bmp) {
        try {
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w <= 0 || h <= 0) return "";
            int maxSide = 160;
            float scale = Math.min(1f, maxSide / (float) Math.max(w, h));
            Bitmap scaled = scale < 1f
                    ? Bitmap.createScaledBitmap(bmp, Math.max(1, (int) (w * scale)),
                    Math.max(1, (int) (h * scale)), true)
                    : bmp;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 60, bos);
            String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            return "data:image/jpeg;base64," + b64;
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public void onLocationChanged(AMapLocation loc) {
        if (loc == null || loc.getErrorCode() != 0) return;
        locLat = loc.getLatitude();
        locLon = loc.getLongitude();
        locAcc = loc.getAccuracy();
        locSpeed = loc.getSpeed();
        locBearing = loc.getBearing();
        InsTracker it = insTracker;
        if (it != null) {
            it.onFix(loc.getTime(), loc.getLatitude(), loc.getLongitude(), loc.getAltitude(),
                    (float) loc.getSpeed(), (float) loc.getBearing(),
                    (float) loc.getAccuracy(), 1);
        }
    }
}
