package com.senseauto.amapapp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.util.Base64;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** 主摄 1280x720 Y 平面灰度，5 Hz 抽帧发送。 */
@SuppressLint("MissingPermission")
public final class CameraCollector {
    private static final String TAG = "CameraCollector";
    public static final int SEND_HZ = 5;
    private static final long SEND_INTERVAL_NS = 1_000_000_000L / SEND_HZ;
    private static final long DEFAULT_EXPOSURE_NS = 5_000_000L;
    private static final int DEFAULT_ISO = 200;

    private final Context ctx;
    private final NetTransport tx;
    private final HandlerThread thread;
    private final Handler handler;

    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private int width, height;
    private boolean manual = false;
    private boolean awbOffSupported = false;
    private volatile long exposureNs = DEFAULT_EXPOSURE_NS;
    private volatile int sensitivity = DEFAULT_ISO;

    private int seq = 0;
    private int frameId = 0;
    private long lastSendNs = 0;

    public final AtomicLong framesIn = new AtomicLong();
    public final AtomicLong framesSent = new AtomicLong();
    public final AtomicLong framesSkipped = new AtomicLong();
    public volatile boolean running = false;
    public volatile String state = "未启动";
    public volatile String info = "";
    /** 供 WebView 面板显示的低分辨率 JPEG（无 data 前缀的 base64） */
    public volatile String previewJpeg = "";
    public volatile long previewStamp = 0;

    public CameraCollector(Context ctx, NetTransport tx, HandlerThread thread) {
        this.ctx = ctx;
        this.tx = tx;
        this.thread = thread;
        this.handler = new Handler(thread.getLooper());
    }

    public void start() {
        handler.post(this::open);
    }

    private void open() {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            String camId = null;
            for (String id : cm.getCameraIdList()) {
                Integer facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    camId = id;
                    break;
                }
            }
            if (camId == null) {
                state = "未找到后置相机";
                return;
            }
            CameraCharacteristics ch = cm.getCameraCharacteristics(camId);
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size pick = null;
            if (map != null) {
                Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                if (sizes != null) {
                    for (Size s : sizes) {
                        if (s.getWidth() == 1280 && s.getHeight() == 720) { pick = s; break; }
                    }
                    if (pick == null && sizes.length > 0) pick = sizes[0];
                }
            }
            if (pick == null) { state = "无 YUV 输出尺寸"; return; }
            width = pick.getWidth();
            height = pick.getHeight();

            int[] caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            manual = false;
            if (caps != null) {
                for (int c : caps) {
                    if (c == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) manual = true;
                }
            }
            int afMode = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO;
            if (manual) {
                Range<Long> er = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
                if (er != null) exposureNs = Math.max(er.getLower(), Math.min(er.getUpper(), DEFAULT_EXPOSURE_NS));
                Range<Integer> sr = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
                if (sr != null) sensitivity = Math.max(sr.getLower(), Math.min(sr.getUpper(), DEFAULT_ISO));
                afMode = CaptureRequest.CONTROL_AF_MODE_OFF;
                int[] awbModes = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
                if (awbModes != null) {
                    for (int m : awbModes) {
                        if (m == CaptureRequest.CONTROL_AWB_MODE_OFF) awbOffSupported = true;
                    }
                }
            }
            Range<Integer>[] fpsRanges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            Range<Integer> fps30 = null;
            if (fpsRanges != null) {
                for (Range<Integer> r : fpsRanges) {
                    if (r.getUpper() == 30 && r.getLower() <= 30) fps30 = r;
                }
            }

            reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this::onImage, handler);

            final int afFinal = afMode;
            final Range<Integer> fpsFinal = fps30;
            state = "打开中";
            cm.openCamera(camId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice camera) {
                    device = camera;
                    createSession(afFinal, fpsFinal);
                }
                @Override public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    device = null;
                    state = "相机断开";
                }
                @Override public void onError(CameraDevice camera, int error) {
                    camera.close();
                    device = null;
                    state = "相机错误 " + error;
                }
            }, handler);
        } catch (Exception e) {
            state = "相机初始化失败: " + e;
            Log.e(TAG, "open", e);
        }
    }

    @SuppressLint("MissingPermission")
    private void createSession(int afMode, Range<Integer> fpsRange) {
        try {
            Surface surface = reader.getSurface();
            CaptureRequest.Builder req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(surface);
            if (manual) {
                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                req.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs);
                req.set(CaptureRequest.SENSOR_SENSITIVITY, sensitivity);
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                req.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f);
                if (awbOffSupported) {
                    req.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF);
                }
            } else {
                req.set(CaptureRequest.CONTROL_AF_MODE, afMode);
            }
            if (fpsRange != null) {
                req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
            }
            device.createCaptureSession(Arrays.asList(surface), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    session = s;
                    try {
                        s.setRepeatingRequest(req.build(), new CameraCaptureSession.CaptureCallback() {
                            @Override public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
                                                                     TotalCaptureResult result) {
                                Long e = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                                Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
                                if (e != null) exposureNs = e;
                                if (iso != null) sensitivity = iso;
                            }
                        }, handler);
                        running = true;
                        state = "运行";
                        info = width + "x" + height + (manual ? " 手动曝光" : " 自动曝光");
                    } catch (Exception e) {
                        state = "启动预览失败: " + e;
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    state = "会话配置失败";
                }
            }, handler);
        } catch (Exception e) {
            state = "创建会话失败: " + e;
            Log.e(TAG, "session", e);
        }
    }

    private void onImage(ImageReader r) {
        Image img;
        try {
            img = r.acquireLatestImage();
        } catch (Exception e) {
            return;
        }
        if (img == null) return;
        try {
            framesIn.incrementAndGet();
            long now = TimeSource.nowNs();
            if (now - lastSendNs < SEND_INTERVAL_NS) {
                framesSkipped.incrementAndGet();
                return;
            }
            lastSendNs = now;
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int rowStride = plane.getRowStride();
            byte[] gray = new byte[width * height];
            buf.rewind();
            for (int y = 0; y < height; y++) {
                int off = y * rowStride;
                if (off + width > buf.limit()) break;
                buf.position(off);
                buf.get(gray, y * width, width);
            }
            long tExposure = TimeSource.sensorNs(img.getTimestamp());
            byte[] f = Protocol.image(seq++, now, frameId++, tExposure, exposureNs, sensitivity,
                    width, height, gray);
            tx.send(Protocol.T_IMAGE, f);
            framesSent.incrementAndGet();
            updatePreview(gray);
        } catch (Exception e) {
            Log.w(TAG, "onImage: " + e);
        } finally {
            img.close();
        }
    }

    /** 2x 下采样为 640x360 灰度并压成 JPEG，供面板显示。 */
    private void updatePreview(byte[] gray) {
        try {
            int pw = width / 2, ph = height / 2;
            int[] px = new int[pw * ph];
            for (int y = 0; y < ph; y++) {
                int srow = (y * 2) * width;
                int drow = y * pw;
                for (int x = 0; x < pw; x++) {
                    int g = gray[srow + x * 2] & 0xFF;
                    px[drow + x] = 0xFF000000 | (g << 16) | (g << 8) | g;
                }
            }
            Bitmap bmp = Bitmap.createBitmap(px, pw, ph, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 60, bos);
            previewJpeg = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            previewStamp = System.nanoTime();
        } catch (Throwable t) {
            Log.w(TAG, "preview encode: " + t);
        }
    }

    public void stop() {
        running = false;
        try { if (session != null) session.close(); } catch (Exception ignore) {}
        try { if (device != null) device.close(); } catch (Exception ignore) {}
        try { if (reader != null) reader.close(); } catch (Exception ignore) {}
        session = null; device = null; reader = null;
        state = "已停止";
    }
}
