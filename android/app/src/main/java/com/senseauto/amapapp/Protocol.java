package com.senseauto.amapapp;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/** 帧编码。小端序，帧头 24 字节，CRC32 覆盖帧头前 20 字节与载荷。 */
public final class Protocol {
    public static final int MAGIC = 0xA55A;
    public static final byte VERSION = 1;
    public static final int HEADER_LEN = 24;

    public static final byte T_IMU = 0x01;
    public static final byte T_GNSS = 0x02;
    public static final byte T_NAVI = 0x03;
    public static final byte T_ROUTE = 0x04;
    public static final byte T_IMAGE = 0x05;
    public static final byte T_STATUS = 0x06;
    public static final byte T_NAVI_STATE = 0x07;
    public static final byte T_NAVI_AUX = 0x08;
    public static final byte T_ROUTE_STEPS = 0x09;
    public static final byte T_GCJ_LOC = 0x0A;
    public static final byte T_INS = 0x0B;
    public static final byte T_PING = 0x10;
    public static final byte T_PONG = 0x11;

    private Protocol() {}

    public static byte[] frame(byte type, int seq, long tMonoNs, byte[] payload) {
        ByteBuffer b = ByteBuffer.allocate(HEADER_LEN + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) MAGIC);
        b.put(VERSION);
        b.put(type);
        b.putInt(seq);
        b.putLong(tMonoNs);
        b.putInt(payload.length);
        CRC32 crc = new CRC32();
        crc.update(b.array(), 0, 20);
        crc.update(payload, 0, payload.length);
        b.putInt((int) crc.getValue());
        b.put(payload);
        return b.array();
    }

    /**
     * IMU 帧：6 轴原始量 + 姿态（heading/roll/pitch，度，手机机体系）。
     * flags: bit0 含磁力计；bit1-2 姿态来源（0 无、1 旋转矢量、2 加计+磁力、3 仅加计）。
     */
    public static byte[] imu(int seq, long tMonoNs, float ax, float ay, float az,
                             float gx, float gy, float gz,
                             boolean hasMag, int attitudeSrc,
                             float heading, float roll, float pitch,
                             float mx, float my, float mz) {
        int flags = (hasMag ? 1 : 0) | ((attitudeSrc & 3) << 1);
        ByteBuffer p = ByteBuffer.allocate(6 * 4 + 1 + 12 + (hasMag ? 12 : 0)).order(ByteOrder.LITTLE_ENDIAN);
        p.putFloat(ax).putFloat(ay).putFloat(az);
        p.putFloat(gx).putFloat(gy).putFloat(gz);
        p.put((byte) flags).putFloat(heading).putFloat(roll).putFloat(pitch);
        if (hasMag) p.putFloat(mx).putFloat(my).putFloat(mz);
        return frame(T_IMU, seq, tMonoNs, p.array());
    }

    public static byte[] gnss(int seq, long tMonoNs, long utcMs, double lat, double lon,
                              float alt, float speed, float course,
                              float hAcc, float vAcc, float speedAcc, float courseAcc,
                              int satellites, int fixState) {
        ByteBuffer p = ByteBuffer.allocate(54).order(ByteOrder.LITTLE_ENDIAN);
        p.putLong(utcMs).putDouble(lat).putDouble(lon);
        p.putFloat(alt).putFloat(speed).putFloat(course);
        p.putFloat(hAcc).putFloat(vAcc).putFloat(speedAcc).putFloat(courseAcc);
        p.put((byte) satellites).put((byte) fixState);
        return frame(T_GNSS, seq, tMonoNs, p.array());
    }

    public static byte[] navi(int seq, long tMonoNs,
                              int curStep, int curLink, int iconType,
                              int stepRetainDist, int stepRetainTime, int linkRetainDist,
                              int pathRetainDist, int pathRetainTime,
                              String curRoad, String nextRoad) {
        byte[] a = safe(curRoad);
        byte[] c = safe(nextRoad);
        ByteBuffer p = ByteBuffer.allocate(26 + 4 + a.length + c.length).order(ByteOrder.LITTLE_ENDIAN);
        p.putShort((short) curStep).putShort((short) curLink).putShort((short) iconType);
        p.putInt(stepRetainDist).putInt(stepRetainTime).putInt(linkRetainDist);
        p.putInt(pathRetainDist).putInt(pathRetainTime);
        p.putShort((short) a.length).put(a);
        p.putShort((short) c.length).put(c);
        return frame(T_NAVI, seq, tMonoNs, p.array());
    }

    public static byte[] route(int seq, long tMonoNs, long pathId, int revision,
                               double[] lat, double[] lon, int from, int count) {
        ByteBuffer p = ByteBuffer.allocate(8 + 4 + 1 + 4 + 2 + 2 + count * 16).order(ByteOrder.LITTLE_ENDIAN);
        p.putLong(pathId).putInt(revision).put((byte) 1); // 1 = GCJ-02
        p.putInt(count).putShort((short) 0).putShort((short) 1);
        for (int i = 0; i < count; i++) {
            p.putDouble(lat[from + i]).putDouble(lon[from + i]);
        }
        return frame(T_ROUTE, seq, tMonoNs, p.array());
    }

    /**
     * 路径分段元信息帧（0x09）：与 ROUTE 同 path_id/revision。
     * path_id i64, revision u32, step_count u32,
     * 每段：start_idx u32, end_idx u32, length_m u32, time_s u32, lights u16,
     *       road_len u16, road UTF-8。
     */
    public static byte[] routeSteps(int seq, long tMonoNs, long pathId, int revision,
                                    int[] start, int[] end, int[] len, int[] time,
                                    int[] lights, String[] road) {
        int n = Math.min(start.length, 256);
        byte[][] roads = new byte[n][];
        int total = 16;
        for (int i = 0; i < n; i++) {
            byte[] r = safe(i < road.length ? road[i] : "");
            if (r.length > 1024) {
                byte[] cut = new byte[1024];
                System.arraycopy(r, 0, cut, 0, cut.length);
                r = cut;
            }
            roads[i] = r;
            total += 20 + r.length;
        }
        ByteBuffer p = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        p.putLong(pathId).putInt(revision).putInt(n);
        for (int i = 0; i < n; i++) {
            p.putInt(start[i]).putInt(end[i]).putInt(len[i]).putInt(time[i])
                    .putShort((short) (i < lights.length ? lights[i] : 0))
                    .putShort((short) roads[i].length).put(roads[i]);
        }
        return frame(T_ROUTE_STEPS, seq, tMonoNs, p.array());
    }

    /**
     * 图像帧（0x05）：载荷头 33 字节后为图像数据。fmt=1 为灰度 Y 平面原始字节，
     * fmt=2 为彩色 JPEG 字节；头部仍带 width/height/fmt，便于接收端按格式解码。
     */
    public static byte[] image(int seq, long tMonoNs, int frameId, long tExposureNs,
                               long exposureNs, int sensitivity, int width, int height,
                               byte[] gray) {
        return imageWithFormat(seq, tMonoNs, frameId, tExposureNs, exposureNs,
                sensitivity, width, height, 1, gray);
    }

    public static byte[] imageJpeg(int seq, long tMonoNs, int frameId, long tExposureNs,
                                   long exposureNs, int sensitivity, int width, int height,
                                   byte[] jpeg) {
        return imageWithFormat(seq, tMonoNs, frameId, tExposureNs, exposureNs,
                sensitivity, width, height, 2, jpeg);
    }

    private static byte[] imageWithFormat(int seq, long tMonoNs, int frameId, long tExposureNs,
                                          long exposureNs, int sensitivity, int width, int height,
                                          int fmt, byte[] body) {
        ByteBuffer p = ByteBuffer.allocate(33 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        p.putInt(frameId).putLong(tExposureNs).putLong(exposureNs).putInt(sensitivity);
        p.putShort((short) width).putShort((short) height).put((byte) fmt);
        p.putShort((short) 0).putShort((short) 1);
        p.put(body);
        return frame(T_IMAGE, seq, tMonoNs, p.array());
    }

    /**
     * 导航状态帧（0x07），固定 28 字节：
     * state u8, naviType u8, planCount u16, errorCode i32, selectedPathId i64,
     * routeLengthM i32, routeTimeS i32, selectedIndex u8, reserved u8+u16。
     */
    public static byte[] naviState(int seq, long tMonoNs, int state, int naviType,
                                   int planCount, int errorCode, long selectedPathId,
                                   int routeLengthM, int routeTimeS, int selectedIndex) {
        ByteBuffer p = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN);
        p.put((byte) state).put((byte) naviType);
        p.putShort((short) planCount);
        p.putInt(errorCode);
        p.putLong(selectedPathId);
        p.putInt(routeLengthM).putInt(routeTimeS);
        p.put((byte) selectedIndex).put((byte) 0).putShort((short) 0);
        return frame(T_NAVI_STATE, seq, tMonoNs, p.array());
    }

    /**
     * 导航辅助帧（0x08）：车道、路口放大尺寸、最新语音文本。
     * u8 laneCount, u8 recommendedIdx, u16 crossW, u16 crossH, u16 ttsLen,
     * tts UTF-8, laneCount × (i32 backgroundLane, i32 frontLane)。
     */
    public static byte[] naviAux(int seq, long tMonoNs,
                                 int laneCount, int recommendedLane,
                                 int crossWidth, int crossHeight,
                                 String ttsText, int[] laneBack, int[] laneFront) {
        byte[] t = safe(ttsText);
        if (t.length > 60000) {
            byte[] cut = new byte[60000];
            System.arraycopy(t, 0, cut, 0, cut.length);
            t = cut;
        }
        int n = Math.max(0, Math.min(255, laneCount));
        ByteBuffer p = ByteBuffer.allocate(8 + t.length + n * 8).order(ByteOrder.LITTLE_ENDIAN);
        p.put((byte) n).put((byte) recommendedLane);
        p.putShort((short) crossWidth).putShort((short) crossHeight);
        p.putShort((short) t.length).put(t);
        for (int i = 0; i < n; i++) {
            p.putInt(laneBack != null && i < laneBack.length ? laneBack[i] : 0);
            p.putInt(laneFront != null && i < laneFront.length ? laneFront[i] : 0);
        }
        return frame(T_NAVI_AUX, seq, tMonoNs, p.array());
    }

    /**
     * GCJ-02 实时定位帧（0x0A），41 字节载荷：
     * utcMs i64, lat f64, lon f64, alt f32, speed f32, bearing f32, hAcc f32, source u8
     * （source：1 高德融合定位，2 原生 GNSS 转 GCJ-02）。
     */
    public static byte[] gcjLoc(int seq, long tMonoNs, long utcMs, double lat, double lon,
                                float alt, float speed, float bearing, float hAcc, int source) {
        ByteBuffer p = ByteBuffer.allocate(41).order(ByteOrder.LITTLE_ENDIAN);
        p.putLong(utcMs).putDouble(lat).putDouble(lon);
        p.putFloat(alt).putFloat(speed).putFloat(bearing).putFloat(hAcc).put((byte) source);
        return frame(T_GCJ_LOC, seq, tMonoNs, p.array());
    }

    /**
     * 手机端 INS 高频位姿帧（0x0B），45 字节载荷，坐标为 GCJ-02：
     * utcMs i64, lat f64, lon f64, vNorth f32, vEast f32, heading f32, accEst f32, age f32, status u8
     * （status：1 高德定位校正，2 GNSS 转 GCJ 校正，3 无定位递推）。
     */
    public static byte[] ins(int seq, long tMonoNs, long utcMs, double lat, double lon,
                             float vNorth, float vEast, float heading,
                             float accEst, float ageS, int status) {
        ByteBuffer p = ByteBuffer.allocate(45).order(ByteOrder.LITTLE_ENDIAN);
        p.putLong(utcMs).putDouble(lat).putDouble(lon);
        p.putFloat(vNorth).putFloat(vEast).putFloat(heading).putFloat(accEst).putFloat(ageS)
                .put((byte) status);
        return frame(T_INS, seq, tMonoNs, p.array());
    }

    public static byte[] status(int seq, long tMonoNs, String text) {
        return frame(T_STATUS, seq, tMonoNs, text.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] ping(int seq, long tMonoNs) {
        return frame(T_PING, seq, tMonoNs, new byte[0]);
    }

    private static byte[] safe(String s) {
        return s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8);
    }
}
