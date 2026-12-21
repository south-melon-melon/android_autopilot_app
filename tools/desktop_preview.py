"""桌面预览：本地 HTTP 服务 + 共享 Web 面板（shared/panel.html），与安卓 WebView 同一份界面代码。

用法（conda py312）：
    python tools/desktop_preview.py                 # 自动生成/加载示例录播并打开浏览器
    python tools/desktop_preview.py --rec recordings/run1
    python tools/desktop_preview.py --smoke         # 自测：服务端渲染快照后退出
"""
import argparse
import base64
import bisect
import io
import json
import math
import os
import struct
import sys
import threading
import time
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from receiver import (parse_frame, decode_navi, decode_navi_state, decode_navi_aux,
                      T_IMU, T_GNSS, T_NAVI, T_ROUTE, T_IMAGE, T_STATUS,
                      T_NAVI_STATE, T_NAVI_AUX, NAVI_STATES, NAVI_MODES)

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEMO_DIR = os.path.join(ROOT, 'recordings', 'demo')
PANEL_HTML = os.path.join(ROOT, 'shared', 'panel.html')


def haversine_m(lat1, lon1, lat2, lon2):
    r = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(min(1.0, math.sqrt(a)))


class Recording:
    def __init__(self, path):
        self.path = path
        self.files = {}
        self.records = {k: [] for k in (T_IMU, T_GNSS, T_NAVI, T_ROUTE, T_IMAGE, T_STATUS,
                                        T_NAVI_STATE, T_NAVI_AUX)}
        self.counts = {k: 0 for k in self.records}
        idx = os.path.join(path, 'index.jsonl')
        if not os.path.isfile(idx):
            raise FileNotFoundError('缺少 index.jsonl: ' + path)
        with open(idx, 'r', encoding='utf-8') as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                o = json.loads(line)
                if o.get('type') in self.records:
                    self.records[o['type']].append(o)
        for k in self.records:
            self.records[k].sort(key=lambda o: o['t_mono_ns'])
            self.counts[k] = len(self.records[k])
        all_t = [o['t_mono_ns'] for k in self.records for o in self.records[k]]
        self.t0 = min(all_t) if all_t else 0
        self.duration = max(1e-3, (max(all_t) - self.t0) / 1e9) if all_t else 0.0

    def index_at(self, ftype, t_abs_ns):
        recs = self.records[ftype]
        if not recs:
            return -1
        ts = [o['t_mono_ns'] for o in recs]
        i = bisect.bisect_right(ts, t_abs_ns) - 1
        return i

    def read_frame(self, rec):
        name = rec['file']
        if name not in self.files:
            self.files[name] = open(os.path.join(self.path, name), 'rb')
        f = self.files[name]
        f.seek(rec['offset'])
        data = f.read(rec['len'])
        parsed, _ = parse_frame(data)
        return parsed[3] if parsed else None

    def close(self):
        for f in self.files.values():
            try:
                f.close()
            except Exception:
                pass
        self.files.clear()


def decode_small(rec):
    out = {'imu': [], 'gnss': [], 'navi': [], 'route': [], 'status': [],
           'navi_state': [], 'navi_aux': []}
    for r in rec.records[T_IMU]:
        p = rec.read_frame(r)
        if p and len(p) >= 37:
            vals = struct.unpack_from('<ffffffBfff', p, 0)
            out['imu'].append((r['t_mono_ns'], vals))
    for r in rec.records[T_GNSS]:
        p = rec.read_frame(r)
        if p and len(p) >= 54:
            vals = struct.unpack_from('<qddfffffffBB', p, 0)
            out['gnss'].append((r['t_mono_ns'], vals))
    for r in rec.records[T_NAVI]:
        p = rec.read_frame(r)
        if p:
            try:
                out['navi'].append((r['t_mono_ns'], decode_navi(p)))
            except Exception:
                pass
    for r in rec.records[T_ROUTE]:
        p = rec.read_frame(r)
        if p and len(p) >= 21:
            path_id, rev, csys, n, ci, cc = struct.unpack_from('<qIBIHH', p, 0)
            pts = []
            off = 21
            for i in range(n):
                if off + 16 > len(p):
                    break
                lat, lon = struct.unpack_from('<dd', p, off)
                pts.append((lat, lon))
                off += 16
            out['route'].append((r['t_mono_ns'], {'path_id': path_id, 'rev': rev, 'pts': pts}))
    for r in rec.records[T_NAVI_STATE]:
        p = rec.read_frame(r)
        if p and len(p) >= 28:
            try:
                out['navi_state'].append((r['t_mono_ns'], decode_navi_state(p)))
            except Exception:
                pass
    for r in rec.records[T_NAVI_AUX]:
        p = rec.read_frame(r)
        if p and len(p) >= 8:
            try:
                out['navi_aux'].append((r['t_mono_ns'], decode_navi_aux(p)))
            except Exception:
                pass
    return out


def decode_image(payload):
    if not payload or len(payload) < 33:
        return None
    fid, texp, exposure, iso, w, h, fmt, ci, cc = struct.unpack_from('<IqqiHHBHH', payload, 0)
    body = payload[33:]
    if fmt == 1:
        if w * h != len(body):
            return None
    elif fmt == 2:
        if body[:2] != b'\xff\xd8':
            return None
    else:
        return None
    return fid, texp, exposure, iso, w, h, body, fmt


def make_jpeg_data_url(body, w, h, fmt=1):
    try:
        if fmt == 2:
            return 'data:image/jpeg;base64,' + base64.b64encode(body).decode('ascii')
        from PIL import Image
        im = Image.frombytes('L', (w, h), body).resize((640, 360), Image.BILINEAR)
        buf = io.BytesIO()
        im.save(buf, format='JPEG', quality=60)
        return 'data:image/jpeg;base64,' + base64.b64encode(buf.getvalue()).decode('ascii')
    except Exception:
        return ''


def downsample(arr, max_n):
    n = len(arr)
    if n <= max_n:
        return arr
    step = max(1, n // max_n)
    return arr[::step]


class Playback:
    def __init__(self, rec_path):
        self.source = os.path.basename(rec_path.rstrip('\\/'))
        self.rec = Recording(rec_path)
        self.small = decode_small(self.rec)
        self.route_pts = self.small['route'][-1][1]['pts'] if self.small['route'] else []
        self.points = downsample(self.route_pts, 400)
        self.lock = threading.Lock()
        self.playing = True
        self.paused_at = 0.0
        self.start_wall = time.monotonic()
        self.image_cache_idx = -1
        self.image_cache_url = ''

        imu = self.small['imu']
        gnss = self.small['gnss']
        imu_t = [(t - self.rec.t0) / 1e9 for t, _ in imu]
        self.imu_t = downsample(imu_t, 600)
        self.imu_ax = downsample([v[0] for _, v in imu], 600)
        self.imu_gz = downsample([v[5] for _, v in imu], 600)
        self.gnss_t = downsample([(t - self.rec.t0) / 1e9 for t, _ in gnss], 600)
        self.gnss_speed = downsample([v[4] for _, v in gnss], 600)

        total = 0.0
        for a, b in zip(self.route_pts, self.route_pts[1:]):
            total += haversine_m(a[0], a[1], b[0], b[1])
        self.route_length_m = int(round(total))

    def close(self):
        self.rec.close()

    def current_t(self):
        if not self.playing:
            return self.paused_at
        return self.paused_at + (time.monotonic() - self.start_wall)

    def restart(self):
        with self.lock:
            self.paused_at = 0.0
            self.start_wall = time.monotonic()
            self.playing = True

    def toggle(self):
        with self.lock:
            now = time.monotonic()
            if self.playing:
                self.paused_at = min(self.rec.duration, self.paused_at + (now - self.start_wall))
                self.playing = False
            else:
                self.start_wall = now
                self.playing = True

    def _last(self, arr, t_abs):
        if not arr:
            return None
        ts = [a[0] for a in arr]
        i = bisect.bisect_right(ts, t_abs) - 1
        return arr[i][1] if i >= 0 else None

    def snapshot(self):
        t = self.current_t()
        if t > self.rec.duration + 1.5:
            self.restart()
            t = 0.0
        t = max(0.0, min(t, self.rec.duration))
        t_abs = self.rec.t0 + int(t * 1e9)
        rec = self.rec

        image_url = ''
        img_i = rec.index_at(T_IMAGE, t_abs)
        if img_i >= 0:
            if img_i != self.image_cache_idx:
                dec = decode_image(rec.read_frame(rec.records[T_IMAGE][img_i]))
                if dec:
                    self.image_cache_url = make_jpeg_data_url(dec[6], dec[4], dec[5], dec[7])
                    self.image_cache_idx = img_i
            image_url = self.image_cache_url

        imu_vals = self._last(self.small['imu'], t_abs)
        gnss_vals = self._last(self.small['gnss'], t_abs)
        navi_vals = self._last(self.small['navi'], t_abs)
        ns_vals = self._last(self.small['navi_state'], t_abs)
        aux_vals = self._last(self.small['navi_aux'], t_abs)

        amap_state = '算路成功' if self.route_pts else '未加载路径'
        if ns_vals:
            amap_state = NAVI_STATES[ns_vals['state']] if 0 <= ns_vals['state'] < len(NAVI_STATES) else str(ns_vals['state'])
        amap = {
            'state': amap_state,
            'route_points': len(self.route_pts),
            'route_length_m': ns_vals['route_length_m'] if ns_vals and ns_vals['route_length_m'] else self.route_length_m,
            'route_time_s': ns_vals['route_time_s'] if ns_vals else 0,
            'navi_count': rec.counts[T_NAVI],
            'navi_state': ns_vals['state'] if ns_vals else None,
            'navi_mode': ns_vals['navi_type'] if ns_vals else 0,
            'error_code': ns_vals['error_code'] if ns_vals else 0,
            'plan_count': ns_vals['plan_count'] if ns_vals else 0,
            'selected_index': ns_vals['selected_index'] if ns_vals else 0xFF,
            'dest_lat': 0, 'dest_lon': 0,
            'tts_text': aux_vals['tts_text'] if aux_vals else '',
            'voice_on': True,
            'lane_count': aux_vals['lane_count'] if aux_vals else 0,
            'lane_recommended': aux_vals['lane_recommended'] if aux_vals else 0xFF,
            'lane_back': aux_vals['lane_back'] if aux_vals else [],
            'lane_front': aux_vals['lane_front'] if aux_vals else [],
            'cross_width': aux_vals['cross_width'] if aux_vals else 0,
            'cross_height': aux_vals['cross_height'] if aux_vals else 0,
            'cross_image': '',
            'plans': [],
        }
        if ns_vals and ns_vals['route_length_m'] > 0:
            amap['plans'].append({
                'route_id': 0, 'path_id': ns_vals['selected_path_id'],
                'length_m': ns_vals['route_length_m'], 'time_s': ns_vals['route_time_s'],
                'toll': 0, 'lights': 0, 'label': '', 'selected': True,
            })

        snap = {
            'mode': 'preview',
            'paused': not self.playing,
            'header': {'source': self.source, 'time_s': round(t, 3), 'duration_s': round(rec.duration, 3)},
            'counts': {
                'imu': rec.counts[T_IMU], 'gnss': rec.counts[T_GNSS], 'navi': rec.counts[T_NAVI],
                'image': rec.counts[T_IMAGE], 'route': rec.counts[T_ROUTE],
            },
            'imu': None,
            'gnss': None,
            'navi': None,
            'cam': {'state': '回放', 'info': '1280x720 彩色 JPEG', 'in': rec.counts[T_IMAGE],
                    'sent': rec.counts[T_IMAGE], 'skipped': 0, 'image': image_url},
            'amap': amap,
            'plots': {
                'imu_t': self.imu_t, 'imu_ax': self.imu_ax, 'imu_gz': self.imu_gz,
                'gnss_t': self.gnss_t, 'gnss_speed': self.gnss_speed,
                'cursor_t': round(t, 3), 'duration': round(rec.duration, 3),
            },
            'route': {'points': [list(p) for p in self.points], 'pos': None, 'heading': None},
        }
        if imu_vals:
            ax, ay, az, gx, gy, gz, flags, heading, roll, pitch = imu_vals
            snap['imu'] = {'n': rec.counts[T_IMU], 'ax': ax, 'ay': ay, 'az': az,
                           'gx': gx, 'gy': gy, 'gz': gz,
                           'heading': heading, 'roll': roll, 'pitch': pitch,
                           'attitude_src': (flags >> 1) & 3}
        if gnss_vals:
            utc, lat, lon, alt, spd, course, hacc, vacc, sacc, cacc, sats, fix = gnss_vals
            snap['gnss'] = {'n': rec.counts[T_GNSS], 'lat': lat, 'lon': lon,
                            'speed': spd, 'course': course, 'acc': hacc, 'sats': sats}
            snap['route']['pos'] = [lat, lon]
            snap['route']['heading'] = course
        if navi_vals:
            snap['navi'] = {
                'cur_road': navi_vals['cur_road'], 'next_road': navi_vals['next_road'],
                'path_retain_m': navi_vals['path_dist'], 'step_retain_m': navi_vals['step_dist'],
                'icon': navi_vals['icon'],
            }
        return snap

    def snapshot_json(self):
        return json.dumps(self.snapshot(), ensure_ascii=False)


class PreviewServer:
    def __init__(self, playback, host='127.0.0.1', port=8765):
        self.playback = playback
        self.httpd = None
        self.thread = None
        self.port = port
        self.host = host

    def start(self):
        playback = self.playback

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def _send(self, code, ctype, body):
                self.send_response(code)
                self.send_header('Content-Type', ctype)
                self.send_header('Content-Length', str(len(body)))
                self.send_header('Cache-Control', 'no-store')
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                u = urlparse(self.path)
                if u.path in ('/', '/panel.html'):
                    try:
                        with open(PANEL_HTML, 'rb') as f:
                            self._send(200, 'text/html; charset=utf-8', f.read())
                    except Exception as e:
                        self._send(500, 'text/plain; charset=utf-8', str(e).encode('utf-8'))
                    return
                if u.path == '/snapshot':
                    try:
                        body = playback.snapshot_json().encode('utf-8')
                        self._send(200, 'application/json; charset=utf-8', body)
                    except Exception as e:
                        self._send(500, 'application/json; charset=utf-8',
                                   json.dumps({'error': str(e)}).encode('utf-8'))
                    return
                if u.path == '/cmd':
                    q = parse_qs(u.query)
                    action = (q.get('action') or [''])[0]
                    if action == 'toggle':
                        playback.toggle()
                    elif action == 'restart':
                        playback.restart()
                    elif action == 'pause':
                        if playback.playing:
                            playback.toggle()
                    elif action == 'play':
                        if not playback.playing:
                            playback.toggle()
                    self._send(200, 'application/json; charset=utf-8', b'{"ok":true}')
                    return
                self._send(404, 'text/plain; charset=utf-8', b'not found')

        for off in range(0, 20):
            try:
                self.httpd = ThreadingHTTPServer((self.host, self.port + off), Handler)
                self.port = self.port + off
                break
            except OSError:
                continue
        if self.httpd is None:
            raise RuntimeError('无法绑定本地端口')
        self.httpd.daemon_threads = True
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        return 'http://%s:%d/' % (self.host, self.port)

    def stop(self):
        if self.httpd:
            self.httpd.shutdown()
            self.httpd.server_close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--rec', default=None)
    ap.add_argument('--port', type=int, default=8765)
    ap.add_argument('--no-browser', action='store_true')
    ap.add_argument('--smoke', action='store_true', help='请求一次快照后退出（自测）')
    args = ap.parse_args()

    rec_path = args.rec
    if not rec_path:
        if not os.path.isfile(os.path.join(DEMO_DIR, 'index.jsonl')):
            import make_demo
            make_demo.build_demo(DEMO_DIR, 8)
        rec_path = DEMO_DIR
    if not os.path.isfile(os.path.join(rec_path, 'index.jsonl')):
        print('录播目录缺少 index.jsonl: ' + rec_path, file=sys.stderr)
        sys.exit(2)

    playback = Playback(rec_path)
    server = PreviewServer(playback, port=args.port)
    url = server.start()
    print('preview: %s  (rec=%s)' % (url, rec_path), flush=True)
    if args.smoke:
        time.sleep(0.4)
        with urllib.request.urlopen(url + 'snapshot', timeout=5) as resp:
            snap = json.loads(resp.read().decode('utf-8'))
        print('smoke ok: mode=%s counts=%s has_image=%s route_pts=%d duration=%.2f' % (
            snap['mode'], snap['counts'], bool(snap['cam']['image']),
            len(snap['route']['points']), snap['header']['duration_s']), flush=True)
        server.stop()
        playback.close()
        return
    if not args.no_browser:
        webbrowser.open(url)
    print('按 Ctrl+C 退出', flush=True)
    try:
        while True:
            time.sleep(0.5)
    except KeyboardInterrupt:
        pass
    finally:
        server.stop()
        playback.close()


if __name__ == '__main__':
    main()
