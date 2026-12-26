"""电脑端实时接收软件（Tkinter）：接收手机侧 UDP/TCP 帧并实时显示图像、传感器与导航反馈。

用法（conda py312）：
    python tools/pc_receiver.py
    python tools/pc_receiver.py --udp-port 9100 --tcp-port 9101 --autostart --record
    python tools/pc_receiver.py --self-test
"""
import argparse
import io
import math
import os
import queue
import shutil
import socket
import struct
import sys
import threading
import time
import urllib.request
from collections import deque

import tkinter as tk
from tkinter import filedialog, messagebox
from PIL import Image, ImageTk

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from receiver import (  # noqa: E402
    Recorder, parse_frame, make_frame,
    decode_navi, decode_navi_state, decode_navi_aux,
    T_IMU, T_GNSS, T_NAVI, T_ROUTE, T_IMAGE, T_STATUS,
    T_NAVI_STATE, T_NAVI_AUX, T_ROUTE_STEPS, T_PING, T_PONG,
)

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ICON_PATH = os.path.join(ROOT, 'assets', 'ico.ico')

MAP_TILE_URL = 'https://wprd0%d.is.autonavi.com/appmaptile?style=7&x=%d&y=%d&z=%d'
MAP_CACHE_DIR = os.path.join(os.path.expanduser('~'), '.cache', 'pc_receiver_map')
TILE_SIZE = 256
MIN_MAP_ZOOM = 3
MAX_MAP_ZOOM = 18

BG = '#f2f4f8'
CARD = '#ffffff'
BORDER = '#d8dee9'
TEXT = '#1f2937'
MUTED = '#6b7280'
PRIMARY = '#1f6feb'
OK = '#16a34a'
WARN = '#d97706'
BAD = '#dc2626'

F8 = ('Microsoft YaHei UI', 8)
F9 = ('Microsoft YaHei UI', 9)
F10 = ('Microsoft YaHei UI', 10)

NAVI_STATES_CN = ['未算路', '算路中', '路线就绪', '导航中', '已暂停', '已到达', '出错']
NAVI_MODES_CN = ['无', 'GPS 导航', '模拟导航', '巡航']
ATT_SRC_CN = ['无', '旋转矢量', '加计+磁力', '仅加计']

STAT_ITEMS = [
    ('IMU', T_IMU), ('GNSS', T_GNSS), ('图像', T_IMAGE), ('NAVI', T_NAVI),
    ('STATE', T_NAVI_STATE), ('AUX', T_NAVI_AUX), ('ROUTE', T_ROUTE),
    ('STEPS', T_ROUTE_STEPS), ('STATUS', T_STATUS), ('坏帧', -1),
]


# ---------------------------------------------------------------- 解码

def decode_imu(payload):
    ax, ay, az, gx, gy, gz = struct.unpack_from('<6f', payload, 0)
    flags = payload[24]
    heading, roll, pitch = struct.unpack_from('<3f', payload, 25)
    mag = None
    if (flags & 1) and len(payload) >= 49:
        mag = struct.unpack_from('<3f', payload, 37)
    return {
        'ax': ax, 'ay': ay, 'az': az, 'gx': gx, 'gy': gy, 'gz': gz,
        'has_mag': bool(flags & 1), 'att_src': (flags >> 1) & 3,
        'heading': heading, 'roll': roll, 'pitch': pitch, 'mag': mag,
    }


def decode_gnss(payload):
    (utc, lat, lon, alt, speed, course, hacc, vacc, sacc, cacc,
     sats, fix) = struct.unpack_from('<qddfffffffBB', payload, 0)
    return {
        'utc_ms': utc, 'lat': lat, 'lon': lon, 'alt': alt, 'speed': speed,
        'course': course, 'h_acc': hacc, 'v_acc': vacc, 'speed_acc': sacc,
        'course_acc': cacc, 'sats': sats, 'fix': fix,
    }


def decode_route(payload):
    path_id, rev, csys, total, ci, cc = struct.unpack_from('<qIBIHH', payload, 0)
    off = 21
    n = max(0, (len(payload) - off) // 16)
    pts = []
    for i in range(n):
        lat, lon = struct.unpack_from('<dd', payload, off + i * 16)
        pts.append((lat, lon))
    return path_id, rev, csys, total, ci, cc, pts


def decode_route_steps(payload):
    path_id, rev, n = struct.unpack_from('<qII', payload, 0)
    off = 16
    steps = []
    for _ in range(n):
        if off + 20 > len(payload):
            break
        s, e, ln, tm, lights, rl = struct.unpack_from('<IIIIHH', payload, off)
        off += 20
        road = payload[off:off + rl].decode('utf-8', 'ignore')
        off += rl
        steps.append({'start': s, 'end': e, 'length': ln, 'time': tm,
                      'lights': lights, 'road': road})
    return {'path_id': path_id, 'revision': rev, 'steps': steps}


def decode_image(payload):
    frame_id, t_exp, exposure, iso, w, h, fmt, ci, cc = \
        struct.unpack_from('<IqqiHHBHH', payload, 0)
    return {
        'frame_id': frame_id, 't_exp_ns': t_exp, 'exposure_ns': exposure,
        'iso': iso, 'w': w, 'h': h, 'fmt': fmt, 'gray': payload[33:],
    }


def haversine_m(lat1, lon1, lat2, lon2):
    r = 6371000.0
    p1 = math.radians(lat1)
    p2 = math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2.0) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2.0) ** 2
    return 2.0 * r * math.asin(min(1.0, math.sqrt(a)))


def route_point_at(points, cum, dist):
    """按沿路线距离 dist（m）在点列上插值，返回 (lat, lon, course 度)。"""
    if len(points) < 2 or len(cum) != len(points):
        return points[0][0], points[0][1], 0.0
    total = cum[-1]
    dist = max(0.0, min(total, dist))
    lo, hi = 0, len(cum) - 1
    while lo < hi - 1:
        mid = (lo + hi) // 2
        if cum[mid] <= dist:
            lo = mid
        else:
            hi = mid
    seg = cum[hi] - cum[lo]
    k = 0.0 if seg <= 1e-9 else (dist - cum[lo]) / seg
    lat1, lon1 = points[lo]
    lat2, lon2 = points[hi]
    lat = lat1 + (lat2 - lat1) * k
    lon = lon1 + (lon2 - lon1) * k
    course = math.degrees(math.atan2((lon2 - lon1) * math.cos(math.radians(lat)),
                                     lat2 - lat1)) % 360.0
    return lat, lon, course


def wgs84_to_gcj02(lat, lon):
    """WGS-84 转 GCJ-02，用于把 GNSS 自车点叠加到 GCJ-02 路径上；境外返回原值。"""
    if lon < 72.004 or lon > 137.8347 or lat < 0.8293 or lat > 55.8271:
        return lat, lon
    a = 6378245.0
    ee = 0.00669342162296594323

    def tlat(x, y):
        r = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * math.sqrt(abs(x))
        r += (20.0 * math.sin(6.0 * x * math.pi) + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
        r += (20.0 * math.sin(y * math.pi) + 40.0 * math.sin(y / 3.0 * math.pi)) * 2.0 / 3.0
        r += (160.0 * math.sin(y / 12.0 * math.pi) + 320.0 * math.sin(y * math.pi / 30.0)) * 2.0 / 3.0
        return r

    def tlon(x, y):
        r = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * math.sqrt(abs(x))
        r += (20.0 * math.sin(6.0 * x * math.pi) + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
        r += (20.0 * math.sin(x * math.pi) + 40.0 * math.sin(x / 3.0 * math.pi)) * 2.0 / 3.0
        r += (150.0 * math.sin(x / 12.0 * math.pi) + 300.0 * math.sin(x / 30.0 * math.pi)) * 2.0 / 3.0
        return r

    dlat = tlat(lon - 105.0, lat - 35.0)
    dlon = tlon(lon - 105.0, lat - 35.0)
    radlat = lat / 180.0 * math.pi
    magic = math.sin(radlat)
    magic = 1 - ee * magic * magic
    sqrtmagic = math.sqrt(magic)
    dlat = (dlat * 180.0) / ((a * (1 - ee)) / (magic * sqrtmagic) * math.pi)
    dlon = (dlon * 180.0) / (a / sqrtmagic * math.cos(radlat) * math.pi)
    return lat + dlat, lon + dlon


def fmt_dist(m):
    if m is None:
        return '--'
    m = float(m)
    if m >= 1000.0:
        return '%.2f km' % (m / 1000.0)
    return '%d m' % int(round(m))


def fmt_time(s):
    if s is None:
        return '--'
    s = int(round(float(s)))
    if s >= 3600:
        return '%d:%02d:%02d' % (s // 3600, (s % 3600) // 60, s % 60)
    if s >= 60:
        return '%d:%02d' % (s // 60, s % 60)
    return '%d秒' % s


# ---------------------------------------------------------------- 实时状态

class LiveState:
    def __init__(self):
        self.lock = threading.Lock()
        self.t0 = time.time()
        self.counts = {}
        self.bytes_in = {}
        self.bad = 0
        self.pings = 0
        self.pongs = 0
        self.udp_src = ''
        self.tcp_pings = 0
        self.tcp_clients = {}
        self.imu = None
        self.imu_t = 0.0
        self.gnss = None
        self.gnss_t = 0.0
        self.navi = None
        self.navi_t = 0.0
        self.navi_state = None
        self.navi_state_t = 0.0
        self.navi_aux = None
        self.navi_aux_t = 0.0
        self.status = ''
        self.status_t = 0.0
        self.route_steps = None
        self.route_steps_t = 0.0
        self._route_chunks = {}
        self.route = None
        self.image_meta = None
        self._image_gray = None
        self.image_t = 0.0
        self.image_seq = 0
        self.image_mono_ns = 0
        self.clock_offset_ns = None
        self.last_t = {}
        self.imu_hist = deque(maxlen=1600)
        self.speed_hist = deque(maxlen=400)

    def tcp_close(self, key):
        with self.lock:
            self.tcp_clients.pop(key, None)

    def update(self, parsed):
        ftype, seq, t_ns, payload = parsed
        now = time.time()
        with self.lock:
            self.counts[ftype] = self.counts.get(ftype, 0) + 1
            self.bytes_in[ftype] = self.bytes_in.get(ftype, 0) + len(payload)
            self.last_t[ftype] = now
            try:
                if ftype == T_IMU and len(payload) >= 37:
                    d = decode_imu(payload)
                    self.imu = d
                    self.imu_t = now
                    self.imu_hist.append((now, d['ax']))
                elif ftype == T_GNSS and len(payload) >= 54:
                    d = decode_gnss(payload)
                    self.gnss = d
                    self.gnss_t = now
                    if d['fix']:
                        self.speed_hist.append((now, d['speed']))
                elif ftype == T_NAVI:
                    self.navi = decode_navi(payload)
                    self.navi_t = now
                elif ftype == T_NAVI_STATE and len(payload) >= 28:
                    self.navi_state = decode_navi_state(payload)
                    self.navi_state_t = now
                elif ftype == T_NAVI_AUX and len(payload) >= 8:
                    self.navi_aux = decode_navi_aux(payload)
                    self.navi_aux_t = now
                elif ftype == T_STATUS:
                    self.status = payload.decode('utf-8', 'ignore')
                    self.status_t = now
                elif ftype == T_ROUTE_STEPS:
                    self.route_steps = decode_route_steps(payload)
                    self.route_steps_t = now
                elif ftype == T_ROUTE:
                    path_id, rev, csys, total, ci, cc, pts = decode_route(payload)
                    key = (path_id, rev)
                    if key not in self._route_chunks:
                        self._route_chunks = {key: {}}
                    self._route_chunks[key][ci] = pts
                    got = self._route_chunks[key]
                    if len(got) >= cc:
                        merged = []
                        ok = True
                        for i in range(cc):
                            if i not in got:
                                ok = False
                                break
                            merged.extend(got[i])
                        if ok:
                            cum = [0.0]
                            geo_len = 0.0
                            for i in range(1, len(merged)):
                                geo_len += haversine_m(merged[i - 1][0], merged[i - 1][1],
                                                       merged[i][0], merged[i][1])
                                cum.append(geo_len)
                            self.route = {
                                'path_id': path_id, 'revision': rev, 'coord_sys': csys,
                                'total': total, 'points': merged, 'chunks': cc, 'recv_t': now,
                                'cum': cum, 'geo_len': geo_len,
                            }
                elif ftype == T_IMAGE and len(payload) >= 33:
                    d = decode_image(payload)
                    self.image_meta = d
                    self._image_gray = d['gray']
                    self.image_seq += 1
                    self.image_t = now
                    self.image_mono_ns = t_ns
            except Exception:
                self.bad += 1

    def snapshot(self):
        with self.lock:
            return {
                'counts': dict(self.counts), 'bytes_in': dict(self.bytes_in),
                'bad': self.bad, 'pings': self.pings, 'pongs': self.pongs,
                'udp_src': self.udp_src, 'tcp_pings': self.tcp_pings, 'tcp_clients': list(self.tcp_clients),
                'imu': self.imu, 'imu_t': self.imu_t,
                'gnss': self.gnss, 'gnss_t': self.gnss_t,
                'navi': self.navi, 'navi_t': self.navi_t,
                'navi_state': self.navi_state, 'navi_state_t': self.navi_state_t,
                'navi_aux': self.navi_aux, 'navi_aux_t': self.navi_aux_t,
                'status': self.status, 'status_t': self.status_t,
                'route': self.route, 'route_steps': self.route_steps,
                'route_steps_t': self.route_steps_t,
                'image_meta': self.image_meta, 'image_t': self.image_t,
                'image_seq': self.image_seq, 'image_mono_ns': self.image_mono_ns,
                'clock_offset_ns': self.clock_offset_ns,
                'last_t': dict(self.last_t),
                'imu_hist': list(self.imu_hist), 'speed_hist': list(self.speed_hist),
                'now': time.time(),
            }

    def get_image(self):
        with self.lock:
            return self._image_gray, self.image_meta


# ---------------------------------------------------------------- 接收器

class Receiver:
    def __init__(self, udp_port, tcp_port, state, record_dir=None):
        self.udp_port = udp_port
        self.tcp_port = tcp_port
        self.state = state
        self.record_dir = record_dir
        self.recorder = Recorder(record_dir) if record_dir else None
        self.stop_evt = threading.Event()
        self.udp_sock = None
        self.tcp_sock = None
        self.conns = {}
        self.threads = []
        self.error = ''

    def start(self):
        try:
            u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            u.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
            u.bind(('0.0.0.0', self.udp_port))
            u.settimeout(0.3)
            self.udp_sock = u
        except OSError as e:
            self.error = 'UDP 端口 %d 绑定失败：%s' % (self.udp_port, e)
            self._release_sockets()
            return False
        try:
            t = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            t.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            t.bind(('0.0.0.0', self.tcp_port))
            t.listen(4)
            t.settimeout(0.3)
            self.tcp_sock = t
        except OSError as e:
            self.error = 'TCP 端口 %d 绑定失败：%s' % (self.tcp_port, e)
            self._release_sockets()
            if self.recorder:
                self.recorder.close()
            return False
        for fn in (self._udp_loop, self._tcp_accept_loop):
            th = threading.Thread(target=fn, daemon=True)
            th.start()
            self.threads.append(th)
        return True

    def _release_sockets(self):
        for s, name in ((self.udp_sock, 'udp_sock'), (self.tcp_sock, 'tcp_sock')):
            try:
                if s:
                    s.close()
            except OSError:
                pass
            setattr(self, name, None)
        for c in list(self.conns.values()):
            try:
                c.close()
            except OSError:
                pass

    def stop(self):
        self.stop_evt.set()
        self._release_sockets()
        for th in self.threads:
            th.join(timeout=1.0)
        if self.recorder:
            self.recorder.close()

    def _udp_loop(self):
        while not self.stop_evt.is_set():
            try:
                data, addr = self.udp_sock.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                break
            parsed, _ = parse_frame(data)
            if parsed is None:
                with self.state.lock:
                    self.state.bad += 1
                continue
            src = '%s:%d' % (addr[0], addr[1])
            if parsed[0] == T_PING:
                t1 = parsed[2]
                t2 = time.time_ns()
                t3 = time.time_ns()
                pong = make_frame(T_PONG, parsed[1], t3, struct.pack('<qqq', t1, t2, t3))
                try:
                    self.udp_sock.sendto(pong, addr)
                except OSError:
                    pass
                with self.state.lock:
                    self.state.pings += 1
                    self.state.pongs += 1
                    self.state.udp_src = src
                    self.state.clock_offset_ns = t1 - t2
                continue
            if self.recorder:
                self.recorder.handle(data, 'udp')
            with self.state.lock:
                self.state.udp_src = src
            self.state.update(parsed)

    def _tcp_accept_loop(self):
        while not self.stop_evt.is_set():
            try:
                conn, addr = self.tcp_sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            conn.settimeout(60.0)
            try:
                conn.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 256 * 1024)
            except OSError:
                pass
            key = '%s:%d' % (addr[0], addr[1])
            with self.state.lock:
                self.state.tcp_clients[key] = time.time()
            self.conns[key] = conn
            th = threading.Thread(target=self._tcp_conn_loop, args=(conn, key), daemon=True)
            th.start()
            self.threads.append(th)

    def _tcp_conn_loop(self, conn, key):
        try:
            while not self.stop_evt.is_set():
                head = self._recv_exact(conn, 4)
                if head is None:
                    break
                n = struct.unpack('<I', head)[0]
                if n <= 0 or n > 64 * 1024 * 1024:
                    with self.state.lock:
                        self.state.bad += 1
                    break
                data = self._recv_exact(conn, n)
                if data is None:
                    break
                parsed, _ = parse_frame(data)
                if parsed is None:
                    with self.state.lock:
                        self.state.bad += 1
                    continue
                if parsed[0] == T_PING:
                    # ADB 通道（adb reverse）只有 TCP，PING 从这条连接进来，PONG 原路回写
                    t1 = parsed[2]
                    t2 = time.time_ns()
                    t3 = time.time_ns()
                    pong = make_frame(T_PONG, parsed[1], t3, struct.pack('<qqq', t1, t2, t3))
                    conn.sendall(struct.pack('<I', len(pong)) + pong)
                    with self.state.lock:
                        self.state.pings += 1
                        self.state.pongs += 1
                        self.state.tcp_pings += 1
                        self.state.clock_offset_ns = t1 - t2
                    continue
                if self.recorder:
                    self.recorder.handle(data, 'tcp')
                self.state.update(parsed)
        except (OSError, ValueError):
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass
            self.conns.pop(key, None)
            self.state.tcp_close(key)

    @staticmethod
    def _recv_exact(conn, n):
        buf = bytearray()
        while len(buf) < n:
            chunk = conn.recv(n - len(buf))
            if not chunk:
                return None
            buf.extend(chunk)
        return bytes(buf)


def make_record_dir(base):
    base = (base or '').strip() or 'recordings'
    if not os.path.isabs(base):
        base = os.path.join(ROOT, base)
    os.makedirs(base, exist_ok=True)
    stamp = time.strftime('%Y%m%d_%H%M%S')
    out = os.path.join(base, 'pc_' + stamp)
    k = 1
    while os.path.exists(out):
        out = os.path.join(base, 'pc_%s_%d' % (stamp, k))
        k += 1
    return out


def dpi_scale():
    """开启进程 DPI 感知并返回缩放系数（96 dpi = 1.0）；失败返回 1.0。"""
    try:
        import ctypes
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except Exception:
            ctypes.windll.user32.SetProcessDPIAware()
        hdc = ctypes.windll.user32.GetDC(0)
        dpi = ctypes.windll.gdi32.GetDeviceCaps(hdc, 88)
        ctypes.windll.user32.ReleaseDC(0, hdc)
        if dpi and dpi > 0:
            return dpi / 96.0
    except Exception:
        pass
    return 1.0


def local_ips():
    ips = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in ips and not ip.startswith('127.'):
                ips.append(ip)
    except OSError:
        pass
    if not ips:
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect(('8.8.8.8', 80))
            ips.append(s.getsockname()[0])
            s.close()
        except OSError:
            pass
    return ips


def lnglat_to_merc(lat, lon):
    """经纬度（GCJ-02）转 Web 墨卡托归一化坐标，与高德栅格瓦片对应。"""
    lat = max(-85.05112878, min(85.05112878, lat))
    x = (lon + 180.0) / 360.0
    lat_rad = math.radians(lat)
    y = (1.0 - math.log(math.tan(lat_rad) + 1.0 / math.cos(lat_rad)) / math.pi) / 2.0
    return x, y


class TileLoader:
    """后台下载高德栅格瓦片（style=7 路网图），磁盘缓存到 ~/.cache/pc_receiver_map。"""

    def __init__(self):
        self.lock = threading.Lock()
        self.bytes = {}
        self.pending = set()
        self.failed = {}
        self.q = queue.Queue()
        th = threading.Thread(target=self._worker, daemon=True)
        th.start()

    def request(self, keys):
        with self.lock:
            now = time.time()
            for key in keys:
                if key in self.bytes or key in self.pending:
                    continue
                if key in self.failed and now - self.failed[key] < 20.0:
                    continue
                self.pending.add(key)
                self.q.put(key)

    def get(self, key):
        with self.lock:
            return self.bytes.get(key)

    def _worker(self):
        while True:
            key = self.q.get()
            z, x, y = key
            data = None
            path = os.path.join(MAP_CACHE_DIR, str(z), str(x), '%d.png' % y)
            try:
                if os.path.exists(path):
                    with open(path, 'rb') as fp:
                        d = fp.read()
                    if d[:8] == b'\x89PNG\r\n\x1a\n':
                        data = d
                if not data:
                    for sub in (1, 2, 3, 4):
                        url = MAP_TILE_URL % (sub, x, y, z)
                        try:
                            req = urllib.request.Request(url, headers={
                                'User-Agent': 'Mozilla/5.0',
                                'Referer': 'https://www.amap.com/',
                            })
                            with urllib.request.urlopen(req, timeout=5) as resp:
                                d = resp.read()
                            if d[:8] == b'\x89PNG\r\n\x1a\n':
                                data = d
                                os.makedirs(os.path.dirname(path), exist_ok=True)
                                with open(path, 'wb') as fp:
                                    fp.write(d)
                                break
                        except Exception:
                            continue
            except Exception:
                pass
            with self.lock:
                self.pending.discard(key)
                if data:
                    self.bytes[key] = data
                else:
                    self.failed[key] = time.time()


# ---------------------------------------------------------------- 界面

class ReceiverApp:
    def __init__(self, root, udp_port, tcp_port, record=False, dpi=1.0):
        self.root = root
        self.dpi = dpi
        self.receiver = None
        self.state = LiveState()
        self.recorder = None
        self.record_dir = None
        self._cam_gray = None
        self._cam_meta = None
        self._cam_photo = None
        self._img_latency = None
        self._img_lat_txt = '--'
        self._img_seq = 0
        self._rate_hist = deque()
        self._prev_total = 0
        self._last_data_t = 0.0
        self._plot_tick = 0
        self._tick_n = 0
        self._pill_cache = None
        self._status_cache = ''
        self._tiles = TileLoader()
        self._tile_photos = {}

        root.title('车端数据接收 · 自动驾驶采集')
        root.tk.call('tk', 'scaling', dpi * 96.0 / 72.0)
        root.geometry('%dx%d' % (int(1300 * dpi), int(880 * dpi)))
        root.minsize(int(1080 * dpi), int(760 * dpi))
        root.configure(bg=BG)
        if os.path.exists(ICON_PATH):
            try:
                root.iconbitmap(ICON_PATH)
            except tk.TclError:
                pass
        root.protocol('WM_DELETE_WINDOW', self._on_close)

        self.udp_var = tk.StringVar(value=str(udp_port))
        self.tcp_var = tk.StringVar(value=str(tcp_port))
        self.record_var = tk.BooleanVar(value=record)
        self.dir_var = tk.StringVar(value='recordings')

        self._build_top()
        self._build_main()
        self._build_statusbar()

        self.root.after(100, self._tick)

    # ---- 顶栏
    def _build_top(self):
        top = tk.Frame(self.root, bg=CARD, highlightbackground=BORDER, highlightthickness=1)
        top.pack(side='top', fill='x')
        inner = tk.Frame(top, bg=CARD)
        inner.pack(fill='x', padx=12, pady=8)

        self.pill = tk.Label(inner, text='● 未接收', bg='#e5e7eb', fg=MUTED,
                             font=('Microsoft YaHei UI', 10, 'bold'), padx=10, pady=2)
        self.pill.pack(side='right')
        ips = local_ips()
        self.ip_lbl = tk.Label(inner, text='本机 IP  ' + (ips[0] if ips else '--'),
                               bg=CARD, fg=MUTED, font=F9)
        self.ip_lbl.pack(side='right', padx=(0, 10))

        tk.Label(inner, text='车端数据接收', bg=CARD, fg=TEXT,
                 font=('Microsoft YaHei UI', 13, 'bold')).pack(side='left')
        tk.Label(inner, text='手机 → 电脑', bg=CARD, fg=MUTED, font=F9).pack(side='left', padx=(8, 14))

        tk.Label(inner, text='UDP', bg=CARD, fg=MUTED, font=F9).pack(side='left')
        self.udp_entry = tk.Entry(inner, textvariable=self.udp_var, width=6, font=F10,
                                  relief='solid', bd=1, highlightthickness=0)
        self.udp_entry.pack(side='left', padx=(4, 10))
        tk.Label(inner, text='TCP', bg=CARD, fg=MUTED, font=F9).pack(side='left')
        self.tcp_entry = tk.Entry(inner, textvariable=self.tcp_var, width=6, font=F10,
                                  relief='solid', bd=1, highlightthickness=0)
        self.tcp_entry.pack(side='left', padx=(4, 10))

        self.btn = tk.Button(inner, text='开始接收', command=self.toggle_receive, bg=PRIMARY,
                             fg='white', activebackground='#1a5fd0', activeforeground='white',
                             relief='flat', font=('Microsoft YaHei UI', 10, 'bold'),
                             padx=14, pady=3, cursor='hand2', highlightthickness=0, bd=0)
        self.btn.pack(side='left', padx=(2, 12))

        self.rec_chk = tk.Checkbutton(inner, text='保存录制', variable=self.record_var, bg=CARD,
                                      activebackground=CARD, fg=TEXT, font=F10,
                                      highlightthickness=0, selectcolor='white')
        self.rec_chk.pack(side='left')
        self.dir_entry = tk.Entry(inner, textvariable=self.dir_var, width=18, font=F9,
                                  relief='solid', bd=1, highlightthickness=0)
        self.dir_entry.pack(side='left', padx=(4, 4))
        self.browse_btn = tk.Button(inner, text='浏览', command=self.browse_dir, bg='#eef2f7',
                                    fg=TEXT, activebackground='#dde5f0', relief='flat',
                                    font=F9, padx=8, pady=2, cursor='hand2',
                                    highlightthickness=0, bd=0)
        self.browse_btn.pack(side='left')

    # ---- 主体
    def _card(self, parent, title, info=''):
        card = tk.Frame(parent, bg=CARD, highlightbackground=BORDER, highlightthickness=1)
        head = tk.Frame(card, bg=CARD)
        head.pack(fill='x', padx=10, pady=(7, 3))
        tk.Label(head, text=title, bg=CARD, fg=TEXT,
                 font=('Microsoft YaHei UI', 11, 'bold')).pack(side='left')
        info_lbl = tk.Label(head, text=info, bg=CARD, fg=MUTED, font=F9)
        info_lbl.pack(side='right')
        body = tk.Frame(card, bg=CARD)
        body.pack(fill='both', expand=True, padx=10, pady=(0, 8))
        return card, body, info_lbl

    def _build_main(self):
        main = tk.Frame(self.root, bg=BG)
        main.pack(side='top', fill='both', expand=True, padx=10, pady=8)
        main.columnconfigure(0, weight=52, uniform='col')
        main.columnconfigure(1, weight=48, uniform='col')
        main.rowconfigure(0, weight=1)
        left = tk.Frame(main, bg=BG)
        left.grid(row=0, column=0, sticky='nsew', padx=(0, 8))
        right = tk.Frame(main, bg=BG)
        right.grid(row=0, column=1, sticky='nsew')
        left.columnconfigure(0, weight=1)
        left.rowconfigure(0, weight=60, uniform='lrow')
        left.rowconfigure(1, weight=40, uniform='lrow')
        right.columnconfigure(0, weight=1)
        right.rowconfigure(0, weight=40, uniform='rrow')
        right.rowconfigure(1, weight=37, uniform='rrow')
        right.rowconfigure(2, weight=23, uniform='rrow')

        # 前视相机
        cam_card, cam_body, self.cam_info = self._card(left, '前视相机 · 图像', '等待图像')
        cam_card.grid(row=0, column=0, sticky='nsew', pady=(0, 8))
        self.cam_cv = tk.Canvas(cam_body, bg='#0b1220', highlightthickness=0)
        self.cam_cv.pack(fill='both', expand=True)
        self.cam_cv.bind('<Configure>', self._on_cam_configure)

        # 全局路径
        route_card, route_body, self.route_info = self._card(left, '全局路径与自车位置', '等待 ROUTE')
        route_card.grid(row=1, column=0, sticky='nsew')
        self.route_cv = tk.Canvas(route_body, bg='#f8fafc', highlightthickness=0)
        self.route_cv.pack(fill='both', expand=True)

        # 导航反馈
        navi_card, nbody, self.navi_info = self._card(right, '导航反馈', 'NAVI / 状态 / 车道')
        navi_card.grid(row=0, column=0, sticky='nsew', pady=(0, 8))
        self.state_lbl = tk.Label(nbody, text='等待导航状态…', bg=CARD, fg=MUTED,
                                  font=('Microsoft YaHei UI', 13, 'bold'), anchor='w')
        self.state_lbl.pack(fill='x')
        self.banner = tk.Label(nbody, text='当前路  →  下一路', bg='#e8f0fe', fg='#1e3a8a',
                               font=('Microsoft YaHei UI', 12, 'bold'), anchor='w', padx=10, pady=6)
        self.banner.pack(fill='x', pady=(5, 6))
        metrics = tk.Frame(nbody, bg=CARD)
        metrics.pack(fill='x')
        self.navi_vals = {}
        specs = [('step_dist', '本段剩余'), ('step_time', '本段用时'),
                 ('path_dist', '全程剩余'), ('path_time', '全程用时')]
        for i, (key, cap) in enumerate(specs):
            metrics.columnconfigure(i, weight=1, uniform='m')
            col = tk.Frame(metrics, bg=CARD)
            col.grid(row=0, column=i, sticky='w')
            tk.Label(col, text=cap, bg=CARD, fg=MUTED, font=F8, anchor='w').pack(anchor='w')
            v = tk.Label(col, text='--', bg=CARD, fg=TEXT,
                         font=('Microsoft YaHei UI', 13, 'bold'), anchor='w')
            v.pack(anchor='w')
            self.navi_vals[key] = v
        self.lane_cv = tk.Canvas(nbody, bg=CARD, height=int(34 * self.dpi), highlightthickness=0)
        self.lane_cv.pack(fill='x', pady=(6, 2))
        self.tts_lbl = tk.Label(nbody, text='语音：--', bg=CARD, fg=MUTED, font=F10,
                                anchor='w', justify='left')
        self.tts_lbl.pack(fill='x')
        self.sub_lbl = tk.Label(nbody, text='', bg=CARD, fg=MUTED, font=F8,
                                anchor='w', justify='left')
        self.sub_lbl.pack(fill='x', pady=(2, 0))
        nbody.bind('<Configure>', self._on_nbody_configure)

        # 传感器
        sen_card, sbody, self.sen_info = self._card(right, '传感器', 'IMU 100 Hz · GNSS 1 Hz')
        sen_card.grid(row=1, column=0, sticky='nsew', pady=(0, 8))
        srows = [('IMU 加速度', '--'), ('IMU 角速度', '--'), ('IMU 姿态', '--'),
                 ('GNSS 位置', '--'), ('GNSS 速度', '--')]
        self.sen_vals = []
        for cap, val in srows:
            row = tk.Frame(sbody, bg=CARD)
            row.pack(fill='x')
            tk.Label(row, text=cap, bg=CARD, fg=MUTED, font=F9, width=11, anchor='w').pack(side='left')
            v = tk.Label(row, text=val, bg=CARD, fg=TEXT, font=F9, anchor='w')
            v.pack(side='left')
            self.sen_vals.append(v)
        plots = tk.Frame(sbody, bg=CARD)
        plots.pack(fill='both', expand=True, pady=(5, 0))
        plots.columnconfigure(0, weight=1, uniform='p')
        plots.columnconfigure(1, weight=1, uniform='p')
        plots.rowconfigure(0, weight=1)
        self.plot_ax = tk.Canvas(plots, bg='#f8fafc', height=int(64 * self.dpi), highlightthickness=0)
        self.plot_ax.grid(row=0, column=0, sticky='nsew', padx=(0, 5))
        self.plot_sp = tk.Canvas(plots, bg='#f8fafc', height=int(64 * self.dpi), highlightthickness=0)
        self.plot_sp.grid(row=0, column=1, sticky='nsew', padx=(5, 0))

        # 链路与统计
        link_card, lbody, self.link_info = self._card(right, '链路与帧统计', '未录制')
        link_card.grid(row=2, column=0, sticky='nsew')
        self.link_line = tk.Label(lbody, text='UDP --  ·  TCP --  ·  PING 0/0  ·  坏帧 0',
                                  bg=CARD, fg=TEXT, font=F9, anchor='w')
        self.link_line.pack(fill='x')
        sgrid = tk.Frame(lbody, bg=CARD)
        sgrid.pack(fill='x', pady=(3, 0))
        self.stat_labels = []
        for i, (nm, tp) in enumerate(STAT_ITEMS):
            r, c = divmod(i, 2)
            sgrid.columnconfigure(c, weight=1, uniform='s')
            lb = tk.Label(sgrid, text='%s  0.0/s (0)' % nm, bg=CARD, fg=MUTED,
                          font=F9, anchor='w')
            lb.grid(row=r, column=c, sticky='w')
            self.stat_labels.append((nm, tp, lb))
        self.phone_lbl = tk.Label(lbody, text='手机状态：--', bg=CARD, fg=MUTED,
                                  font=F9, anchor='w')
        self.phone_lbl.pack(fill='x', pady=(3, 0))

    def _build_statusbar(self):
        bar = tk.Frame(self.root, bg='#e6ebf2', highlightbackground=BORDER, highlightthickness=1)
        bar.pack(side='bottom', fill='x')
        self.status_lbl = tk.Label(bar, text='未接收', bg='#e6ebf2', fg=MUTED,
                                   font=F9, anchor='w')
        self.status_lbl.pack(side='left', padx=10, pady=3)
        self.right_lbl = tk.Label(bar, text='20 Hz 刷新', bg='#e6ebf2', fg=MUTED, font=F9)
        self.right_lbl.pack(side='right', padx=10, pady=3)

    # ---- 交互
    def _on_cam_configure(self, _event):
        if self._cam_gray:
            self._redraw_camera()

    def _on_nbody_configure(self, event):
        wl = max(120, event.width - 6)
        self.tts_lbl.config(wraplength=wl)
        self.sub_lbl.config(wraplength=wl)

    def _enable_controls(self, enabled):
        st = 'normal' if enabled else 'disabled'
        for w in (self.udp_entry, self.tcp_entry, self.dir_entry):
            w.config(state=st)
        for w in (self.rec_chk, self.browse_btn):
            w.config(state=st)

    def _set_pill(self, text, fg, bg):
        key = (text, fg, bg)
        if self._pill_cache == key:
            return
        self._pill_cache = key
        self.pill.config(text=text, fg=fg, bg=bg)

    def browse_dir(self):
        cur = self.dir_var.get().strip() or 'recordings'
        if not os.path.isabs(cur):
            cur = os.path.join(ROOT, cur)
        d = filedialog.askdirectory(initialdir=cur if os.path.isdir(cur) else ROOT,
                                    title='选择录制根目录')
        if d:
            self.dir_var.set(d)

    def toggle_receive(self):
        if self.receiver:
            self.stop_receive()
        else:
            self.start_receive()

    def start_receive(self):
        if self.receiver:
            return
        try:
            udp = int(self.udp_var.get())
            tcp = int(self.tcp_var.get())
            if not (1 <= udp <= 65535 and 1 <= tcp <= 65535):
                raise ValueError
        except ValueError:
            messagebox.showerror('端口错误', 'UDP/TCP 端口必须是 1–65535 的整数')
            return
        rec_dir = None
        if self.record_var.get():
            try:
                rec_dir = make_record_dir(self.dir_var.get())
            except OSError as e:
                messagebox.showerror('录制目录', '无法创建录制目录：%s' % e)
                return
        state = LiveState()
        r = Receiver(udp, tcp, state, rec_dir)
        if not r.start():
            messagebox.showerror('启动失败', r.error)
            return
        self.state = state
        self.receiver = r
        self.recorder = r.recorder
        self.record_dir = rec_dir
        self._reset_view()
        self._enable_controls(False)
        self.btn.config(text='停止接收', bg=BAD, activebackground='#b91c1c')
        self._set_pill('● 监听中', '#1e3a8a', '#dbeafe')
        self.right_lbl.config(text='监听中 · 20 Hz 刷新')
        self._status_cache = ''

    def stop_receive(self):
        if not self.receiver:
            return
        r = self.receiver
        rec_dir = self.record_dir
        self.receiver = None
        self.recorder = None
        r.stop()
        self._enable_controls(True)
        self.btn.config(text='开始接收', bg=PRIMARY, activebackground='#1a5fd0')
        self._set_pill('● 未接收', MUTED, '#e5e7eb')
        self.right_lbl.config(text='已停止 · 保留最后画面')
        if rec_dir:
            self.status_lbl.config(text='已停止 · 录制目录：' + rec_dir)
        else:
            self.status_lbl.config(text='已停止')
        self._status_cache = ''

    def _reset_view(self):
        self._cam_gray = None
        self._cam_meta = None
        self._cam_photo = None
        self._img_latency = None
        self._img_lat_txt = '--'
        self._img_seq = 0
        self._rate_hist.clear()
        self._prev_total = 0
        self._last_data_t = 0.0
        self._plot_tick = 0
        self.cam_info.config(text='等待图像')
        self.route_info.config(text='等待 ROUTE')
        self._redraw_camera()
        self.route_cv.delete('all')
        self.state_lbl.config(text='等待导航状态…', fg=MUTED)
        self.banner.config(text='当前路  →  下一路')
        for v in self.navi_vals.values():
            v.config(text='--')
        self.tts_lbl.config(text='语音：--', fg=MUTED)
        self.sub_lbl.config(text='')
        self.lane_cv.delete('all')
        for lb in self.sen_vals:
            lb.config(text='--')
        for nm, _tp, lb in self.stat_labels:
            lb.config(text='%s  0.0/s (0)' % nm, fg=MUTED)
        self.link_line.config(text='UDP --  ·  TCP --  ·  PING 0/0  ·  坏帧 0')
        self.link_info.config(text='未录制')
        self.phone_lbl.config(text='手机状态：--', fg=MUTED)
        self.plot_ax.delete('all')
        self.plot_sp.delete('all')

    def _on_close(self):
        try:
            if self.receiver:
                self.stop_receive()
        finally:
            self.root.destroy()

    # ---- 定时刷新
    def _tick(self):
        try:
            self._refresh()
        except Exception as e:
            try:
                self.right_lbl.config(text='刷新异常：%s' % e)
            except Exception:
                pass
        finally:
            self.root.after(50, self._tick)

    def _compute_rates(self, snap, now):
        self._rate_hist.append((now, dict(snap['counts']), dict(snap['bytes_in'])))
        while len(self._rate_hist) > 1 and now - self._rate_hist[0][0] > 2.5:
            self._rate_hist.popleft()
        t0, c0, b0 = self._rate_hist[0]
        dt = now - t0
        rates, brates = {}, {}
        for k, v in snap['counts'].items():
            rates[k] = (v - c0.get(k, 0)) / dt if dt >= 0.4 else 0.0
        for k, v in snap['bytes_in'].items():
            brates[k] = (v - b0.get(k, 0)) / dt if dt >= 0.4 else 0.0
        return rates, brates

    def _refresh(self):
        if not self.receiver:
            return
        self._tick_n += 1
        snap = self.state.snapshot()
        now = snap['now']
        rates, _brates = self._compute_rates(snap, now)

        total = sum(snap['counts'].values())
        if total > self._prev_total:
            self._last_data_t = now
        self._prev_total = total
        receiving = bool(self._last_data_t) and (now - self._last_data_t) < 1.5
        if receiving:
            self._set_pill('● 接收中', '#065f46', '#d1fae5')
            self.right_lbl.config(text='接收中 · 20 Hz 刷新')
        else:
            self._set_pill('● 监听中', '#1e3a8a', '#dbeafe')
            self.right_lbl.config(text='监听中 · 20 Hz 刷新')

        st = 'UDP :%d · TCP :%d · ' % (self.receiver.udp_port, self.receiver.tcp_port)
        st += ('录制：' + self.record_dir) if self.record_dir else '录制：关闭'
        if st != self._status_cache:
            self._status_cache = st
            self.status_lbl.config(text=st)

        self._update_camera(snap, rates)
        self._update_navi(snap)
        self._update_sensor(snap)
        self._update_link(snap, now, rates)

        self._plot_tick += 1
        if self._plot_tick % 2 == 0:
            self._update_route(snap)
        if self._plot_tick % 4 == 0:
            self._draw_plot(self.plot_ax, snap['imu_hist'], now, PRIMARY, 'm/s²',
                            '加速度 ax · 10 s')
            self._draw_plot(self.plot_sp, snap['speed_hist'], now, OK, 'm/s',
                            '车速 · 10 s')

        if self.recorder and self._tick_n % 20 == 0:
            self.recorder.flush_index()

    def _update_camera(self, snap, rates):
        meta = snap['image_meta']
        self._img_latency = None
        self._img_lat_txt = '--'
        if meta:
            offset = snap.get('clock_offset_ns')
            now_ns = time.time_ns()
            if offset is not None:
                ts = meta.get('t_exp_ns') or 0
                if not ts or abs((now_ns + offset) - ts) > 10_000_000_000:
                    ts = snap.get('image_mono_ns') or 0
                if ts:
                    age = ((now_ns + offset) - ts) / 1e9
                    if -0.5 <= age <= 60.0:
                        self._img_latency = max(0.0, age)
                        self._img_lat_txt = ('%d ms' % int(self._img_latency * 1000)
                                             if self._img_latency < 1.0
                                             else '%.2f s' % self._img_latency)
        if snap['image_seq'] != self._img_seq:
            self._img_seq = snap['image_seq']
            self._cam_gray, self._cam_meta = self.state.get_image()
            self._redraw_camera()
        if meta:
            ir = rates.get(T_IMAGE, 0.0)
            mode = '彩色 JPEG' if meta.get('fmt') == 2 else '灰度'
            self.cam_info.config(
                text='%d×%d %s · %.1f 帧/s · 帧 #%d · 曝光 %.1f ms · ISO %d' % (
                    meta['w'], meta['h'], mode, ir, meta['frame_id'],
                    meta['exposure_ns'] / 1e6, meta['iso']))
        else:
            self.cam_info.config(text='等待图像')

    def _redraw_camera(self):
        cv = self.cam_cv
        w = cv.winfo_width()
        h = cv.winfo_height()
        if w < 20 or h < 20:
            return
        cv.delete('all')
        data = self._cam_gray
        meta = self._cam_meta
        if not data or not meta:
            cv.create_text(w / 2, h / 2, text='等待前视相机图像（IMAGE）',
                           fill='#5b6b82', font=('Microsoft YaHei UI', 11))
            return
        mw, mh = meta['w'], meta['h']
        if mw <= 0 or mh <= 0:
            return
        fmt = meta.get('fmt', 1)
        if fmt == 2:
            try:
                img = Image.open(io.BytesIO(data)).convert('RGB')
                iw, ih = img.size
            except Exception:
                cv.create_text(w / 2, h / 2, text='彩色图像解码失败',
                               fill='#f87171', font=F10)
                return
            mode_txt = '彩色'
        else:
            if len(data) < mw * mh:
                return
            img = Image.frombytes('L', (mw, mh), data[:mw * mh])
            iw, ih = mw, mh
            mode_txt = '灰度'
        scale = min(w / float(iw), h / float(ih))
        nw = max(1, int(iw * scale))
        nh = max(1, int(ih * scale))
        try:
            img = img.resize((nw, nh), Image.BILINEAR)
        except Exception:
            pass
        self._cam_photo = ImageTk.PhotoImage(img)
        ox = (w - nw) // 2
        oy = (h - nh) // 2
        cv.create_image(ox, oy, anchor='nw', image=self._cam_photo)
        s = self.dpi
        cv.create_rectangle(4, h - int(24 * s), int(360 * s), h - 4, fill='#0b1220', outline='')
        cv.create_text(int(8 * s), h - int(14 * s), anchor='w',
                       text='%dx%d %s · 帧 #%d · 延迟 %s' % (iw, ih, mode_txt, meta['frame_id'],
                                                           self._img_lat_txt),
                       fill='#cbd5e1', font=F9)

    def _update_navi(self, snap):
        st = snap['navi_state']
        nv = snap['navi']
        aux = snap['navi_aux']
        if st is None:
            self.state_lbl.config(text='等待导航状态…', fg=MUTED)
        else:
            s = st['state']
            cn = NAVI_STATES_CN[s] if 0 <= s < len(NAVI_STATES_CN) else '状态 %d' % s
            md = NAVI_MODES_CN[st['navi_type']] if 0 <= st['navi_type'] < len(NAVI_MODES_CN) else ''
            parts = [cn]
            if md and md != '无':
                parts.append(md)
            if st['plan_count']:
                parts.append('方案 %d 个' % st['plan_count'])
            if st['selected_index'] != 0xFF:
                parts.append('已选第 %d 个' % (st['selected_index'] + 1))
            if s == 6:
                parts.append('错误码 %d' % st['error_code'])
            color = TEXT
            if s == 3:
                color = OK
            elif s in (2, 5):
                color = PRIMARY
            elif s == 1:
                color = WARN
            elif s == 6:
                color = BAD
            self.state_lbl.config(text=' · '.join(parts), fg=color)

        if nv is None:
            self.banner.config(text='当前路  →  下一路')
            for k in self.navi_vals:
                self.navi_vals[k].config(text='--')
        else:
            cur = (nv['cur_road'] or '当前路')[:16]
            nxt = (nv['next_road'] or '下一路')[:16]
            self.banner.config(text='%s  →  %s' % (cur, nxt))
            self.navi_vals['step_dist'].config(text=fmt_dist(nv['step_dist']))
            self.navi_vals['step_time'].config(text=fmt_time(nv['step_time']))
            self.navi_vals['path_dist'].config(text=fmt_dist(nv['path_dist']))
            self.navi_vals['path_time'].config(text=fmt_time(nv['path_time']))

        self._draw_lanes(aux)
        if aux and aux.get('tts_text'):
            self.tts_lbl.config(text='语音：' + aux['tts_text'], fg=PRIMARY)
        else:
            self.tts_lbl.config(text='语音：--', fg=MUTED)

        bits = []
        if st is not None and st['selected_path_id']:
            bits.append('path_id %d' % st['selected_path_id'])
            bits.append('路径 %s / %s' % (fmt_dist(st['route_length_m']),
                                          fmt_time(st['route_time_s'])))
        route = snap['route']
        if route:
            bits.append('路线 %d 点' % len(route['points']))
        rs = snap['route_steps']
        if rs:
            bits.append('分段 %d' % len(rs['steps']))
        if aux and (aux['cross_width'] or aux['cross_height']):
            bits.append('路口放大 %d×%d' % (aux['cross_width'], aux['cross_height']))
        self.sub_lbl.config(text=' · '.join(bits))

    def _draw_lanes(self, aux):
        cv = self.lane_cv
        cv.delete('all')
        w = cv.winfo_width()
        h = cv.winfo_height()
        if w < 10 or h < 10:
            return
        cy = h / 2.0
        if not aux or not aux.get('lane_count'):
            cv.create_text(2, cy, anchor='w', text='车道：--', fill=MUTED, font=F9)
            return
        n = min(aux['lane_count'], 8)
        rec = aux.get('lane_recommended', 0xFF)
        s = self.dpi
        cv.create_text(2, cy, anchor='w', text='车道', fill=MUTED, font=F8)
        bw, bh, gap = int(34 * s), int(20 * s), int(6 * s)
        half = int(6 * s)
        x = int(40 * s)
        for i in range(n):
            is_rec = (rec == i)
            fill = PRIMARY if is_rec else '#e5eaf2'
            outline = PRIMARY if is_rec else '#c3ccd9'
            cv.create_rectangle(x, cy - bh / 2.0, x + bw, cy + bh / 2.0,
                                fill=fill, outline=outline)
            ac = 'white' if is_rec else '#7c8aa0'
            cv.create_line(x + bw / 2.0, cy + half, x + bw / 2.0, cy - half,
                           fill=ac, width=2, arrow='last')
            x += bw + gap

    def _update_sensor(self, snap):
        imu = snap['imu']
        if imu is None:
            texts = ['等待 IMU…', '--', '--']
        else:
            src = ATT_SRC_CN[imu['att_src']] if 0 <= imu['att_src'] < len(ATT_SRC_CN) else '?'
            texts = [
                'ax %+.2f m/s² · ay %+.2f · az %+.2f' % (imu['ax'], imu['ay'], imu['az']),
                'gx %+.2f °/s · gy %+.2f · gz %+.2f' % (imu['gx'], imu['gy'], imu['gz']),
                'heading %6.1f° · roll %+.1f° · pitch %+.1f° · %s' % (
                    imu['heading'], imu['roll'], imu['pitch'], src),
            ]
        g = snap['gnss']
        if g is None:
            gtexts = ['等待 GNSS…', '--']
        else:
            gtexts = [
                'lat %.6f · lon %.6f · 海拔 %.1f m' % (g['lat'], g['lon'], g['alt']),
                '%.1f km/h · 航向 %.0f° · hAcc %.1f m · 卫星 %d · fix %d' % (
                    g['speed'] * 3.6, g['course'], g['h_acc'], g['sats'], g['fix']),
            ]
        for lb, tx in zip(self.sen_vals[0:3], texts):
            lb.config(text=tx)
        for lb, tx in zip(self.sen_vals[3:5], gtexts):
            lb.config(text=tx)

    def _update_route(self, snap):
        route = snap['route']
        rs = snap['route_steps']
        if route is None:
            self.route_info.config(text='等待 ROUTE')
        else:
            csys = route.get('coord_sys', 0)
            csys_txt = 'GCJ-02' if csys == 1 else ('WGS-84' if csys == 0 else '坐标系 %d' % csys)
            bits = ['path %d r%d %s' % (route['path_id'], route['revision'], csys_txt),
                    '点 %d' % len(route['points'])]
            if route.get('chunks', 1) > 1:
                bits.append('分片 %d' % route['chunks'])
            if rs and rs['path_id'] == route['path_id']:
                total_len = sum(s['length'] for s in rs['steps'])
                total_time = sum(s['time'] for s in rs['steps'])
                bits.append('长 %s' % fmt_dist(total_len))
                bits.append('时 %s' % fmt_time(total_time))
                bits.append('分段 %d' % len(rs['steps']))
            elif rs:
                bits.append('分段 path_id 不一致')
            self.route_info.config(text=' · '.join(bits))
        self._draw_route(snap)

    def _draw_route(self, snap):
        cv = self.route_cv
        w = cv.winfo_width()
        h = cv.winfo_height()
        if w < 60 or h < 40:
            return
        route = snap['route']
        gnss = snap['gnss']
        cv.delete('all')
        if route is None or not route['points']:
            cv.create_text(w / 2.0, h / 2.0, text='等待全局路径（ROUTE）',
                           fill='#9aa7b8', font=F10)
            return
        pts = route['points']
        merc = [lnglat_to_merc(p[0], p[1]) for p in pts]
        minx = min(p[0] for p in merc)
        maxx = max(p[0] for p in merc)
        miny = min(p[1] for p in merc)
        maxy = max(p[1] for p in merc)
        pos = None
        navi = snap.get('navi')
        nst = snap.get('navi_state')
        if navi and nst and nst.get('state') in (3, 4) and route.get('cum'):
            geo_len = route.get('geo_len', 0.0)
            if geo_len > 0:
                rem = navi.get('path_dist', 0) or 0
                nlat, nlon, ncourse = route_point_at(pts, route['cum'], geo_len - rem)
                pos = lnglat_to_merc(nlat, nlon) + (ncourse,)
        if pos is None and gnss and gnss['fix']:
            plat, plon = gnss['lat'], gnss['lon']
            if route.get('coord_sys') == 1:
                plat, plon = wgs84_to_gcj02(plat, plon)
            px, py = lnglat_to_merc(plat, plon)
            dx = (maxx - minx) or 1e-9
            dy = (maxy - miny) or 1e-9
            if minx - dx * 0.5 <= px <= maxx + dx * 0.5 and \
               miny - dy * 0.5 <= py <= maxy + dy * 0.5:
                pos = (px, py, gnss['course'])
        if pos:
            minx = min(minx, pos[0])
            maxx = max(maxx, pos[0])
            miny = min(miny, pos[1])
            maxy = max(maxy, pos[1])
        dpi = self.dpi
        pad = int(18 * dpi)
        avail_w = max(40, w - 2 * pad)
        avail_h = max(30, h - 2 * pad)
        span_x = max(maxx - minx, 1e-12)
        span_y = max(maxy - miny, 1e-12)
        z = MIN_MAP_ZOOM
        for zz in range(MAX_MAP_ZOOM, MIN_MAP_ZOOM - 1, -1):
            wp = TILE_SIZE * (1 << zz)
            if span_x * wp <= avail_w and span_y * wp <= avail_h:
                z = zz
                break
        wp = TILE_SIZE * (1 << z)
        cx = (minx + maxx) / 2.0 * wp
        cy = (miny + maxy) / 2.0 * wp
        left = cx - w / 2.0
        top = cy - h / 2.0

        def to_xy(mx, my):
            return (mx * wp - left, my * wp - top)

        # 底图瓦片：只请求画布覆盖范围
        n = 1 << z
        tx0 = max(0, int(math.floor(left / TILE_SIZE)))
        tx1 = min(n - 1, int(math.floor((left + w) / TILE_SIZE)))
        ty0 = max(0, int(math.floor(top / TILE_SIZE)))
        ty1 = min(n - 1, int(math.floor((top + h) / TILE_SIZE)))
        keys = [(z, tx, ty) for ty in range(ty0, ty1 + 1) for tx in range(tx0, tx1 + 1)]
        self._tiles.request(keys)
        if len(self._tile_photos) > 400:
            self._tile_photos.clear()
        drawn_tiles = 0
        for key in keys:
            data = self._tiles.get(key)
            if not data:
                continue
            photo = self._tile_photos.get(key)
            if photo is None:
                try:
                    img = Image.open(io.BytesIO(data)).convert('RGB')
                    photo = ImageTk.PhotoImage(img)
                    self._tile_photos[key] = photo
                except Exception:
                    continue
            _, tx, ty = key
            cv.create_image(tx * TILE_SIZE - left, ty * TILE_SIZE - top,
                            anchor='nw', image=photo)
            drawn_tiles += 1
        if drawn_tiles:
            cv.create_text(6, h - 5, anchor='sw', text='© 高德地图',
                           fill='#4b5563', font=F8)

        # 路线折线：白色描边 + 蓝色主线
        coords = []
        for mx, my in merc:
            px2, py2 = to_xy(mx, my)
            coords.extend((px2, py2))
        if len(coords) >= 4:
            cv.create_line(*coords, fill='white', width=max(4, int(6 * dpi)),
                           capstyle='round', joinstyle='round')
            cv.create_line(*coords, fill=PRIMARY, width=max(2, int(3 * dpi)),
                           capstyle='round', joinstyle='round')
        mk = max(3, int(5 * dpi))
        off = int(8 * dpi)
        sxy = to_xy(merc[0][0], merc[0][1])
        exy = to_xy(merc[-1][0], merc[-1][1])
        cv.create_oval(sxy[0] - mk, sxy[1] - mk, sxy[0] + mk, sxy[1] + mk,
                       fill=OK, outline='white', width=2)
        cv.create_oval(exy[0] - mk, exy[1] - mk, exy[0] + mk, exy[1] + mk,
                       fill=BAD, outline='white', width=2)
        cv.create_text(sxy[0] + off, sxy[1] - off, anchor='w', text='起点', fill=OK, font=F8)
        cv.create_text(exy[0] + off, exy[1] - off, anchor='w', text='终点', fill=BAD, font=F8)
        if pos:
            cx2, cy2 = to_xy(pos[0], pos[1])
            ang = math.radians(pos[2])
            dx = math.sin(ang)
            dy = -math.cos(ang)
            arr = 14 * dpi
            cv.create_line(cx2, cy2, cx2 + dx * arr, cy2 + dy * arr,
                           fill=WARN, width=max(2, int(3 * dpi)))
            cv.create_oval(cx2 - mk, cy2 - mk, cx2 + mk, cy2 + mk, fill=WARN,
                           outline='white', width=2)
            cv.create_text(cx2 + off, cy2 + off, anchor='nw', text='自车', fill='#b45309',
                           font=('Microsoft YaHei UI', 8, 'bold'))

    def _update_link(self, snap, now, rates):
        src = snap['udp_src'] or '--'
        if snap['tcp_clients']:
            tcp_txt = '已连接 %d 个' % len(snap['tcp_clients'])
        else:
            tcp_txt = '未连接'
        # ADB 通道没有 UDP 小帧进来，全部帧在同一条 TCP 上，用这一点判断来源
        channel = 'ADB(TCP)' if (snap['udp_src'] == '' or snap.get('tcp_pings')) and snap['tcp_clients'] else 'Wi-Fi'
        self.link_line.config(
            text='%s  ·  UDP %s  ·  TCP %s  ·  PING %d/%d  ·  坏帧 %d' % (
                channel, src, tcp_txt, snap['pings'], snap['pongs'], snap['bad']))
        if self.record_dir:
            self.link_info.config(text='录制：' + os.path.basename(self.record_dir))
        else:
            self.link_info.config(text='未录制')
        for nm, tp, lb in self.stat_labels:
            if tp < 0:
                lb.config(text='%s  -- (%d)' % (nm, snap['bad']), fg=MUTED)
                continue
            n = snap['counts'].get(tp, 0)
            rate = rates.get(tp, 0.0)
            lb.config(text='%s  %.1f/s (%d)' % (nm, rate, n),
                      fg=TEXT if rate > 0.05 else MUTED)
        st = snap['status'] or '--'
        if len(st) > 110:
            st = st[:110] + '…'
        fresh = snap['status_t'] and (now - snap['status_t']) < 5.0
        self.phone_lbl.config(text='手机状态：' + st, fg=TEXT if fresh else MUTED)

    def _draw_plot(self, cv, hist, now, color, unit, title):
        w = cv.winfo_width()
        h = cv.winfo_height()
        if w < 40 or h < 30:
            return
        cv.delete('all')
        cv.create_rectangle(0, 0, w - 1, h - 1, outline=BORDER)
        cv.create_text(6, 5, anchor='nw', text=title, fill=MUTED, font=F8)
        data = [(t, v) for (t, v) in hist if now - t <= 10.0]
        if len(data) < 2:
            cv.create_text(w / 2.0, h / 2.0 + 6, text='等待数据',
                           fill='#b6c0cf', font=F9)
            return
        vals = [v for _, v in data]
        lo, hi = min(vals), max(vals)
        if hi - lo < 1e-6:
            lo -= 1.0
            hi += 1.0
        else:
            pad = (hi - lo) * 0.15
            lo -= pad
            hi += pad
        left, right, top, bottom = 8, w - 8, 24, h - 8
        t0 = now - 10.0
        t1 = now
        flat = []
        for t, v in data:
            x = left + (t - t0) / (t1 - t0) * (right - left)
            y = bottom - (v - lo) / (hi - lo) * (bottom - top)
            flat.extend((x, y))
        if len(flat) >= 4:
            cv.create_line(*flat, fill=color, width=2)
        cv.create_text(right, top, anchor='ne', text='%.2f %s' % (hi, unit),
                       fill=MUTED, font=F8)
        cv.create_text(right, bottom, anchor='se', text='%.2f %s' % (lo, unit),
                       fill=MUTED, font=F8)


# ---------------------------------------------------------------- 自测

def self_test():
    udp_port, tcp_port = 19100, 19101
    base = os.path.join(ROOT, 'recordings', '_selftest_pc')
    shutil.rmtree(base, ignore_errors=True)
    state = LiveState()
    rec = Receiver(udp_port, tcp_port, state, base)
    if not rec.start():
        print('self-test FAILED:', rec.error)
        return 1
    time.sleep(0.3)
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    u.settimeout(2.0)
    dst = ('127.0.0.1', udp_port)
    t0 = time.time_ns()
    try:
        u.sendto(make_frame(T_PING, 1, t0, b''), dst)
        resp, _ = u.recvfrom(4096)
        parsed, err = parse_frame(resp)
        assert parsed and parsed[0] == T_PONG, 'no PONG: %r' % (err,)
        assert len(parsed[3]) == 24, 'PONG len'
        p1, p2, p3 = struct.unpack('<qqq', parsed[3])
        assert p1 == t0 and p2 >= p1 and p3 >= p2, 'PONG times'

        imu = struct.pack('<6fB6f', 0.1, -0.2, 9.8, 1.0, 2.0, 3.0,
                          1 | (1 << 1), 90.0, 1.5, -0.5, 20.0, 5.0, -30.0)
        u.sendto(make_frame(T_IMU, 2, t0, imu), dst)
        gnss = struct.pack('<qddfffffffBB', 1700000000000, 31.2304, 121.4737,
                           12.0, 8.5, 95.0, 2.0, 3.0, 0.5, 1.0, 18, 1)
        u.sendto(make_frame(T_GNSS, 3, t0, gnss), dst)
        cur = '人民大道'.encode('utf-8')
        nxt = '建设路'.encode('utf-8')
        navi = struct.pack('<HHHIIIII', 2, 3, 4, 350, 45, 320, 5200, 640) + \
            struct.pack('<H', len(cur)) + cur + struct.pack('<H', len(nxt)) + nxt
        u.sendto(make_frame(T_NAVI, 4, t0, navi), dst)
        st = struct.pack('<BBHiqiiBBH', 3, 2, 2, 0, 123456789, 5200, 640, 1, 0, 0)
        u.sendto(make_frame(T_NAVI_STATE, 5, t0, st), dst)
        tts = '直行通过路口'.encode('utf-8')
        aux = struct.pack('<BBHHH', 3, 1, 0, 0, len(tts)) + tts + \
            struct.pack('<iiiiii', 0, 1, 1, 1, 1, 1)
        u.sendto(make_frame(T_NAVI_AUX, 6, t0, aux), dst)
        u.sendto(make_frame(T_STATUS, 7, t0, '{"amap":"ok","cam":"ok"}'.encode('utf-8')), dst)

        tc = socket.create_connection(('127.0.0.1', tcp_port), timeout=2.0)

        def send_tcp(frame):
            tc.sendall(struct.pack('<I', len(frame)) + frame)

        pts = [(31.2300 + i * 0.0005, 121.4700 + i * 0.0008) for i in range(10)]
        rp = struct.pack('<qIBIHH', 42, 1, 1, len(pts), 0, 1) + \
            b''.join(struct.pack('<dd', la, lo) for la, lo in pts)
        send_tcp(make_frame(T_ROUTE, 8, t0, rp))
        road = '人民大道'.encode('utf-8')
        steps = struct.pack('<qII', 42, 1, 2)
        steps += struct.pack('<IIIIHH', 0, 4, 300, 40, 1, len(road)) + road
        steps += struct.pack('<IIIIHH', 5, 9, 400, 60, 0, len(road)) + road
        send_tcp(make_frame(T_ROUTE_STEPS, 9, t0, steps))
        w, h = 64, 48
        gray = bytes((i * 7) % 256 for i in range(w * h))
        img = struct.pack('<IqqiHHBHH', 7, t0, 12000000, 200, w, h, 1, 0, 1) + gray
        send_tcp(make_frame(T_IMAGE, 10, t0, img))

        # ADB 通道：PING 走 TCP，接收端必须在同一连接上按长度前缀回写 PONG
        t_ping = time.time_ns()
        send_tcp(make_frame(T_PING, 11, t_ping, b''))
        tc.settimeout(2.0)
        pong_head = tc.recv(4)
        assert len(pong_head) == 4, 'PONG 分帧头缺失'
        pong_len = struct.unpack('<I', pong_head)[0]
        pong_body = b''
        while len(pong_body) < pong_len:
            more = tc.recv(pong_len - len(pong_body))
            assert more, 'PONG 载荷截断'
            pong_body += more
        pong_parsed, pong_err = parse_frame(pong_body)
        assert pong_parsed and pong_parsed[0] == T_PONG, 'TCP 上未回 PONG: %r' % (pong_err,)
        assert len(pong_parsed[3]) == 24 and struct.unpack('<q', pong_parsed[3][:8])[0] == t_ping, 'PONG 时间戳'

        time.sleep(0.6)
        snap = state.snapshot()
        assert snap['pings'] == 2 and snap['pongs'] == 2, 'ping counts'
        assert snap['tcp_pings'] == 1, 'tcp ping count'
        assert snap['udp_src'].startswith('127.0.0.1'), 'udp src'
        assert abs(snap['imu']['az'] - 9.8) < 1e-3, 'imu az'
        assert snap['imu']['att_src'] == 1 and abs(snap['imu']['mag'][0] - 20.0) < 1e-3, 'imu att'
        assert abs(snap['gnss']['lat'] - 31.2304) < 1e-9 and snap['gnss']['sats'] == 18, 'gnss'
        assert snap['navi']['cur_road'] == '人民大道' and snap['navi']['next_road'] == '建设路', 'navi'
        assert snap['navi_state']['state'] == 3 and snap['navi_state']['selected_path_id'] == 123456789, 'state'
        assert snap['navi_aux']['lane_count'] == 3 and snap['navi_aux']['tts_text'] == '直行通过路口', 'aux'
        assert 'amap' in snap['status'], 'status'
        assert snap['route'] and len(snap['route']['points']) == 10, 'route'
        assert snap['route_steps'] and len(snap['route_steps']['steps']) == 2, 'steps'
        assert snap['image_meta']['w'] == 64 and snap['image_meta']['h'] == 48, 'image meta'
        gray2, _meta = state.get_image()
        assert gray2 is not None and len(gray2) == 64 * 48, 'image gray'
        u.close()
        tc.close()
    finally:
        u.close()
        rec.stop()
    time.sleep(0.2)
    for fn in ('index.jsonl', 'imu.bin', 'gnss.bin', 'navi.bin', 'image.bin', 'route.bin'):
        assert os.path.exists(os.path.join(base, fn)), 'missing ' + fn
    with open(os.path.join(base, 'index.jsonl'), encoding='utf-8') as fp:
        lines = [ln for ln in fp.read().split('\n') if ln.strip()]
    assert len(lines) >= 9, 'index lines %d' % len(lines)
    shutil.rmtree(base, ignore_errors=True)
    print('self-test ok: %d frames recorded, image %dx%d, route %d pts, steps %d' % (
        len(lines), snap['image_meta']['w'], snap['image_meta']['h'],
        len(snap['route']['points']), len(snap['route_steps']['steps'])))
    return 0


def main():
    ap = argparse.ArgumentParser(description='电脑端实时接收软件（手机侧图像、传感器、导航反馈）')
    ap.add_argument('--udp-port', type=int, default=9100)
    ap.add_argument('--tcp-port', type=int, default=9101)
    ap.add_argument('--autostart', action='store_true', help='启动后立即开始接收')
    ap.add_argument('--record', action='store_true', help='开始接收时同时录制到录制目录')
    ap.add_argument('--self-test', action='store_true', help='无界面自测：本机回环发送各类帧并校验')
    args = ap.parse_args()
    if args.self_test:
        sys.exit(self_test())
    dpi = dpi_scale()
    root = tk.Tk()
    app = ReceiverApp(root, args.udp_port, args.tcp_port, args.record, dpi)
    if args.autostart:
        root.after(120, app.start_receive)
    root.mainloop()


if __name__ == '__main__':
    main()
