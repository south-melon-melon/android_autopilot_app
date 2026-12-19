"""生成示例录播数据（无需手机），供桌面预览界面加载。

用法：
    python tools/make_demo.py --out recordings/demo --seconds 8
"""
import argparse
import math
import os
import struct
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from receiver import (Recorder, make_frame, T_IMU, T_GNSS, T_NAVI, T_ROUTE, T_IMAGE, T_STATUS)

W, H = 1280, 720
CAM_HZ = 5
IMU_HZ = 100


def road_image(t, frame_idx):
    import numpy as np
    img = np.zeros((H, W), dtype=np.uint8)
    img[:H // 2] = 70
    img[H // 2:] = 95
    horizon = H // 2
    phase = 2.0 * math.pi * t / 6.0
    shift = 60.0 * math.sin(phase)

    def draw_line(x_bottom, slope_to_horizon, thick=6, value=230):
        for y in range(horizon, H):
            k = (y - horizon) / (H - horizon)
            x = int(x_bottom + slope_to_horizon * k + shift * k)
            x0 = max(0, x - thick // 2)
            x1 = min(W, x + thick // 2)
            img[y, x0:x1] = value

    draw_line(180, 420, 7, 235)
    draw_line(470, 90, 5, 210)
    draw_line(810, -90, 5, 210)
    draw_line(1100, -420, 7, 235)
    # 虚线中线随车速滚动
    for i in range(10):
        k0 = (i - (t * 0.8) % 1.0) / 10.0
        if k0 < 0.02:
            continue
        y0 = int(horizon + (H - horizon) * k0)
        y1 = min(H, y0 + 28)
        x = int(640 - shift * k0 + 40 * math.sin(k0 * 3))
        img[y0:y1, x - 3:x + 3] = 240
    # 左上角帧号条
    img[10:22, 10:10 + (frame_idx % 40) * 8 + 8] = 200
    return img.tobytes()


def build_demo(out_dir, seconds=8):
    rec = Recorder(out_dir)
    t0 = 5_000_000_000
    n_img = seconds * CAM_HZ
    n_imu = seconds * IMU_HZ
    n_low = seconds

    # 路线：沿纬度方向带轻微 S 弯
    pts = []
    lat0, lon0 = 30.5330, 114.1705
    for i in range(120):
        s = i / 119.0
        lat = lat0 + s * 0.0020
        lon = lon0 + 0.00035 * math.sin(s * math.pi * 2.0)
        pts.append((lat, lon))
    path_payload = struct.pack('<qIBIHH', 10001, 1, 1, len(pts), 0, 1)
    for lat, lon in pts:
        path_payload += struct.pack('<dd', lat, lon)

    frames = []
    # 路线帧
    frames.append((0.0, 0, make_frame(T_ROUTE, 0, t0, path_payload)))
    # 图像
    for i in range(n_img):
        t = i / CAM_HZ
        gray = road_image(t, i)
        payload = struct.pack('<IqqiHHBHH', i, t0 + int(t * 1e9), 5_000_000, 200,
                              W, H, 1, 0, 1) + gray
        frames.append((t, 1, make_frame(T_IMAGE, i, t0 + int(t * 1e9), payload)))
    # IMU
    for i in range(n_imu):
        t = i / IMU_HZ
        yaw_rate = 0.15 * math.sin(2 * math.pi * t / 6.0)
        ax = 0.35 * math.sin(2 * math.pi * t / 4.0) + 0.05 * math.sin(t * 17.0)
        ay = 0.12 * math.cos(2 * math.pi * t / 5.0)
        az = 9.81 + 0.05 * math.sin(t * 11.0)
        heading = 5.0 + 20.0 * math.sin(2 * math.pi * t / 8.0)
        roll = 1.2 * math.sin(2 * math.pi * t / 5.0)
        pitch = -0.8 * math.sin(2 * math.pi * t / 7.0)
        payload = struct.pack('<ffffffBfff', ax, ay, az, 0.005, -0.004, yaw_rate, 2, heading, roll, pitch)
        frames.append((t, 2, make_frame(T_IMU, i, t0 + int(t * 1e9), payload)))
    # GNSS / NAVI / STATUS 1 Hz
    for i in range(n_low):
        t = float(i)
        k = min(len(pts) - 1, int(i / max(1, n_low - 1) * (len(pts) - 1)))
        lat, lon = pts[k]
        speed = 8.0 + 0.5 * math.sin(t)
        course = 5.0 + 20.0 * math.sin(t / 3.0)
        gp = struct.pack('<qddfffffffBB', int((time.time() + i) * 1000), lat, lon,
                         120.0, speed, course, 3.2, 5.0, 0.1, 2.0, 14, 1)
        frames.append((t + 0.01, 3, make_frame(T_GNSS, i, t0 + int(t * 1e9), gp)))
        cur = '测试大道'.encode('utf-8')
        nxt = '前方路口'.encode('utf-8')
        remain = max(40, 600 - i * 70)
        np_ = struct.pack('<HHHIIIII', i, 1, 4, min(remain, 120), 8, 0, remain + 2000, 120 + i * 10) + \
            struct.pack('<H', len(cur)) + cur + struct.pack('<H', len(nxt)) + nxt
        frames.append((t + 0.02, 4, make_frame(T_NAVI, i, t0 + int(t * 1e9), np_)))
        st = ('{"gnss":"ok","camera":"ok","amap":"ok","imu_hz":100,"image_hz":%d}' % CAM_HZ).encode()
        frames.append((t + 0.03, 5, make_frame(T_STATUS, i, t0 + int(t * 1e9), st)))

    frames.sort(key=lambda x: x[0])
    for _, _, data in frames:
        rec.handle(data, 'demo')
    rec.close()
    print('demo written to %s, frames=%d' % (os.path.abspath(out_dir), len(frames)))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', default='recordings/demo')
    ap.add_argument('--seconds', type=int, default=8)
    args = ap.parse_args()
    build_demo(args.out, args.seconds)


if __name__ == '__main__':
    main()
