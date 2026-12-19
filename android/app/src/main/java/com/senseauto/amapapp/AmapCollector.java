package com.senseauto.amapapp;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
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
import com.amap.api.navi.model.AMapNaviLocation;
import com.amap.api.navi.model.AMapNaviPath;
import com.amap.api.navi.model.NaviInfo;
import com.amap.api.navi.model.NaviLatLng;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** 高德导航 SDK：算路与实时诱导；高德定位仅作界面显示。 */
public final class AmapCollector implements AMapLocationListener {
    private static final String TAG = "AmapCollector";

    private final Context ctx;
    private final NetTransport tx;

    private AMapNavi navi;
    private AMapLocationClient locClient;

    private int naviSeq = 0;
    private int routeSeq = 0;
    private int revision = 0;

    public volatile String state = "未初始化";
    public volatile boolean initOk = false;
    public volatile int routePoints = 0;
    public volatile int routeLength = 0;
    public volatile int routeTime = 0;
    public volatile double[] routeLat = new double[0];
    public volatile double[] routeLon = new double[0];
    public volatile String curRoad = "";
    public volatile String nextRoad = "";
    public volatile int pathRetainDist = 0;
    public volatile int stepRetainDist = 0;
    public volatile int iconType = 0;
    public volatile double naviLat = 0, naviLon = 0;
    public volatile double locLat = 0, locLon = 0, locAcc = 0, locSpeed = 0, locBearing = 0;
    public final AtomicLong naviCount = new AtomicLong();

    public AmapCollector(Context ctx, NetTransport tx) {
        this.ctx = ctx.getApplicationContext();
        this.tx = tx;
    }

    public void start() {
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
            initOk = true;
            state = "SDK " + AMapNavi.getVersion() + " 就绪";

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
    }

    public void stop() {
        try { if (navi != null) navi.stopNavi(); } catch (Throwable ignore) {}
        try { if (navi != null) navi.removeAMapNaviListener(naviListener); } catch (Throwable ignore) {}
        try { if (locClient != null) { locClient.stopLocation(); locClient.onDestroy(); } } catch (Throwable ignore) {}
    }

    /** 计算驾车路线；起终点为 GCJ-02 经纬度。 */
    public boolean startRoute(double sLat, double sLon, double dLat, double dLon, int strategy) {
        if (navi == null) { state = "导航未初始化"; return false; }
        try {
            List<NaviLatLng> from = new ArrayList<>();
            from.add(new NaviLatLng(sLat, sLon));
            List<NaviLatLng> to = new ArrayList<>();
            to.add(new NaviLatLng(dLat, dLon));
            boolean ok = navi.calculateDriveRoute(from, to, new ArrayList<>(), strategy);
            state = ok ? "算路中" : "算路请求失败";
            return ok;
        } catch (Throwable t) {
            state = "算路异常: " + t;
            Log.e(TAG, "startRoute", t);
            return false;
        }
    }

    public boolean startRouteWithCurrent(double dLat, double dLon, int strategy) {
        double sLat = locLat != 0 ? locLat : 30.533215;
        double sLon = locLon != 0 ? locLon : 114.170620;
        return startRoute(sLat, sLon, dLat, dLon, strategy);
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

    private void onRoute() {
        try {
            AMapNaviPath path = navi.getNaviPath();
            if (path == null) { state = "算路成功但无路径"; return; }
            List<NaviLatLng> coords = path.getCoordList();
            if (coords == null || coords.isEmpty()) { state = "路径无坐标点"; return; }
            int n = coords.size();
            double[] lat = new double[n], lon = new double[n];
            for (int i = 0; i < n; i++) {
                lat[i] = coords.get(i).getLatitude();
                lon[i] = coords.get(i).getLongitude();
            }
            byte[] f = Protocol.route(routeSeq++, TimeSource.nowNs(), path.getPathid(), ++revision,
                    lat, lon, 0, n);
            tx.send(Protocol.T_ROUTE, f);
            routeLat = lat;
            routeLon = lon;
            routePoints = n;
            routeLength = path.getAllLength();
            routeTime = path.getAllTime();
            state = "算路成功 点数=" + n + " 长度=" + routeLength + "m";
            boolean navStarted = navi.startNavi(NaviType.GPS);
            state = state + (navStarted ? " 导航中" : " 启动导航失败");
        } catch (Throwable t) {
            state = "路径编码失败: " + t;
            Log.e(TAG, "onRoute", t);
        }
    }

    private final SimpleNaviListener naviListener = new SimpleNaviListener() {
        @Override public void onInitNaviSuccess() {
            initOk = true;
            state = "导航初始化成功";
        }
        @Override public void onInitNaviFailure() {
            initOk = false;
            state = "导航初始化失败";
        }
        @Override public void onCalculateRouteSuccess(AMapCalcRouteResult result) {
            onRoute();
        }
        @Override public void onCalculateRouteSuccess(int[] ids) {
            onRoute();
        }
        @Override public void onCalculateRouteFailure(int code) {
            state = "算路失败 code=" + code;
        }
        @Override public void onCalculateRouteFailure(AMapCalcRouteResult r) {
            state = "算路失败 code=" + (r == null ? -1 : r.getErrorCode());
        }
        @Override public void onNaviInfoUpdate(NaviInfo info) {
            if (info == null) return;
            curRoad = info.getCurrentRoadName() == null ? "" : info.getCurrentRoadName();
            nextRoad = info.getNextRoadName() == null ? "" : info.getNextRoadName();
            pathRetainDist = info.getPathRetainDistance();
            stepRetainDist = info.getCurStepRetainDistance();
            iconType = info.getIconType();
            byte[] f = Protocol.navi(naviSeq++, TimeSource.nowNs(),
                    info.getCurStep(), info.getCurLink(), info.getIconType(),
                    info.getCurStepRetainDistance(), info.getCurStepRetainTime(), 0,
                    info.getPathRetainDistance(), info.getPathRetainTime(), curRoad, nextRoad);
            tx.send(Protocol.T_NAVI, f);
            naviCount.incrementAndGet();
        }
        @Override public void onLocationChange(AMapNaviLocation loc) {
            if (loc != null && loc.getCoord() != null) {
                naviLat = loc.getCoord().getLatitude();
                naviLon = loc.getCoord().getLongitude();
            }
        }
        @Override public void onArriveDestination() {
            state = "到达目的地";
        }
    };

    @Override
    public void onLocationChanged(AMapLocation loc) {
        if (loc == null || loc.getErrorCode() != 0) return;
        locLat = loc.getLatitude();
        locLon = loc.getLongitude();
        locAcc = loc.getAccuracy();
        locSpeed = loc.getSpeed();
        locBearing = loc.getBearing();
    }
}
