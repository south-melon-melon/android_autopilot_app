package com.senseauto.amapapp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.util.Base64;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 主摄 1280x720 彩色 JPEG（fmt=2），目标 10 Hz。 */
@SuppressLint("MissingPermission")
public final class CameraCollector {
    private static final String TAG = "CameraCollector";
    public static final int SEND_HZ = 10;
    private static final long SEND_INTERVAL_NS = 1_000_000_000L / SEND_HZ;
    private static final long PREVIEW_INTERVAL_NS = 200_000_000L;
    private static final String TIMING_TAG = "CameraTiming";
    private static final long DEFAULT_EXPOSURE_NS = 5_000_000L;
    private static final int DEFAULT_ISO = 200;
    private static final int JPEG_QUALITY = 70;

    private final Context ctx;
    private final NetTransport tx;
    private final Handler handler;
    private final HandlerThread previewThread = new HandlerThread("cam-preview",
            android.os.Process.THREAD_PRIORITY_BACKGROUND);
    private final Handler previewHandler;
    private final AtomicBoolean previewBusy = new AtomicBoolean();
    private final ByteArrayOutputStream jpegBuffer = new ByteArrayOutputStream(192 * 1024);
    private byte[] nv21;
    private byte[] uRowBuffer;
    private byte[] vRowBuffer;

    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private int width, height;
    private boolean manual = false;
    private boolean exposureClockRealtime;
    private boolean awbAutoSupported = false;
    private volatile long exposureNs = DEFAULT_EXPOSURE_NS;
    private volatile int sensitivity = DEFAULT_ISO;

    private int seq = 0;
    private int frameId = 0;
    private long nextSendNs;
    private long lastPreviewNs;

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
        this.handler = new Handler(thread.getLooper());
        previewThread.start();
        previewHandler = new Handler(previewThread.getLooper());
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
            Integer clock = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            exposureClockRealtime = clock != null
                    && clock == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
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
            nv21 = new byte[width * height * 3 / 2];
            uRowBuffer = new byte[width];
            vRowBuffer = new byte[width];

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
                        if (m == CaptureRequest.CONTROL_AWB_MODE_AUTO) awbAutoSupported = true;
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
                if (awbAutoSupported) {
                    req.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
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
            long sensorNs = img.getTimestamp();
            long tExposure = exposureClockRealtime && sensorNs > 0 && sensorNs <= now
                    && now - sensorNs < 500_000_000L ? sensorNs : 0;
            long cadenceNs = tExposure > 0 ? tExposure : now;
            if (cadenceNs < nextSendNs) {
                framesSkipped.incrementAndGet();
                return;
            }
            // 按曝光时间推进固定节拍，允许 10 ms 抖动，避免 30 fps 的第三帧略早而被跳过。
            nextSendNs = Math.max(nextSendNs + SEND_INTERVAL_NS, cadenceNs + SEND_INTERVAL_NS - 10_000_000L);
            toNv21(img);
            YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
            jpegBuffer.reset();
            if (!yuv.compressToJpeg(new Rect(0, 0, width, height), JPEG_QUALITY, jpegBuffer)) {
                framesSkipped.incrementAndGet();
                return;
            }
            long encodedNs = TimeSource.nowNs();
            byte[] jpeg = jpegBuffer.toByteArray();
            int imageSeq = seq++;
            byte[] f = Protocol.imageJpeg(imageSeq, encodedNs, frameId++, tExposure, exposureNs, sensitivity,
                    width, height, jpeg);
            tx.send(Protocol.T_IMAGE, f);
            framesSent.incrementAndGet();
            if (Log.isLoggable(TIMING_TAG, Log.DEBUG)) {
                Log.d(TIMING_TAG, "seq=" + imageSeq + " exposure_ns=" + tExposure
                        + " acquired_ns=" + now + " encoded_ns=" + encodedNs + " bytes=" + jpeg.length);
            }
            if (now - lastPreviewNs >= PREVIEW_INTERVAL_NS && previewBusy.compareAndSet(false, true)) {
                lastPreviewNs = now;
                previewHandler.post(() -> {
                    try {
                        updatePreview(jpeg);
                    } finally {
                        previewBusy.set(false);
                    }
                });
            }
        } catch (Exception e) {
            Log.w(TAG, "onImage: " + e);
        } finally {
            img.close();
        }
    }

    /** YUV_420_888 转 NV21（Y 平面 + VU 交错），兼容行/像素跨度填充。 */
    private void toNv21(Image img) {
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer y = planes[0].getBuffer();
        ByteBuffer u = planes[1].getBuffer();
        ByteBuffer v = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int yPix = planes[0].getPixelStride();
        int uRow = planes[1].getRowStride();
        int vRow = planes[2].getRowStride();
        int uPix = planes[1].getPixelStride();
        int vPix = planes[2].getPixelStride();
        int yBase = y.position();
        int uBase = u.position();
        int vBase = v.position();
        int pos = 0;
        for (int row = 0; row < height; row++) {
            int off = yBase + row * yRow;
            if (yPix == 1) {
                y.position(off);
                y.get(nv21, pos, width);
                pos += width;
            } else {
                for (int col = 0; col < width; col++) {
                    nv21[pos++] = y.get(off + col * yPix);
                }
            }
        }
        int cw = width / 2;
        int ch = height / 2;
        for (int row = 0; row < ch; row++) {
            // 最后一行可能没有尾部填充，只读到最后一个有效像素。
            u.position(uBase + row * uRow);
            v.position(vBase + row * vRow);
            u.get(uRowBuffer, 0, (cw - 1) * uPix + 1);
            v.get(vRowBuffer, 0, (cw - 1) * vPix + 1);
            for (int col = 0; col < cw; col++) {
                nv21[pos++] = vRowBuffer[col * vPix];
                nv21[pos++] = uRowBuffer[col * uPix];
            }
        }
    }

    /** 2x 下采样为 640x360 彩色 JPEG，供面板显示。 */
    private void updatePreview(byte[] jpeg) {
        try {
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = 2;
            Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opt);
            if (bmp == null) return;
            Bitmap small = Bitmap.createScaledBitmap(bmp, width / 2, height / 2, true);
            if (small != bmp) bmp.recycle();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            small.compress(Bitmap.CompressFormat.JPEG, 60, bos);
            previewJpeg = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            previewStamp = System.nanoTime();
            small.recycle();
        } catch (Throwable t) {
            Log.w(TAG, "preview encode: " + t);
        }
    }

    public void stop() {
        running = false;
        previewThread.quitSafely();
        try { if (session != null) session.close(); } catch (Exception ignore) {}
        try { if (device != null) device.close(); } catch (Exception ignore) {}
        try { if (reader != null) reader.close(); } catch (Exception ignore) {}
        session = null; device = null; reader = null;
        state = "已停止";
    }
}
