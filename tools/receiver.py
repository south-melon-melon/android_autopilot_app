"""车端接收程序：UDP 收高频小帧，TCP 收图像与路径，落盘原始帧与索引。

用法（conda py312）：
    python tools/receiver.py --out recordings/demo --udp-port 9100 --tcp-port 9101
"""
import argparse
import json
import os
import socket
import struct
import threading
import time
import zlib

HEADER = struct.Struct('<HBBIqII')
MAGIC = 0xA55A
VERSION = 1
T_IMU, T_GNSS, T_NAVI, T_ROUTE, T_IMAGE, T_STATUS = 1, 2, 3, 4, 5, 6
T_NAVI_STATE, T_NAVI_AUX = 7, 8
T_ROUTE_STEPS = 9
T_GCJ_LOC = 0x0A
T_INS = 0x0B
T_PING, T_PONG = 0x10, 0x11
NAMES = {
    T_IMU: 'imu', T_GNSS: 'gnss', T_NAVI: 'navi', T_ROUTE: 'route',
    T_IMAGE: 'image', T_STATUS: 'status', T_NAVI_STATE: 'navi_state',
    T_NAVI_AUX: 'navi_aux', T_ROUTE_STEPS: 'route_steps',
    T_GCJ_LOC: 'gcj_loc', T_INS: 'ins', T_PING: 'ping', T_PONG: 'pong',
}
NAVI_STATES = ['idle', 'calculating', 'route_ready', 'navigating', 'paused', 'arrived', 'error']
NAVI_MODES = ['none', 'gps', 'emulator', 'cruise']


def make_frame(ftype, seq, t_mono_ns, payload):
    head = struct.pack('<HBBIqI', MAGIC, VERSION, ftype, seq, t_mono_ns, len(payload))
    crc = zlib.crc32(head)
    crc = zlib.crc32(payload, crc) & 0xFFFFFFFF
    return head + struct.pack('<I', crc) + payload


def parse_frame(data):
    if len(data) < HEADER.size:
        return None, 'short'
    magic, ver, ftype, seq, t_ns, plen, crc = HEADER.unpack_from(data, 0)
    if magic != MAGIC or ver != VERSION:
        return None, 'magic/version'
    if len(data) != HEADER.size + plen:
        return None, 'length'
    calc = zlib.crc32(data[:20])
    calc = zlib.crc32(data[HEADER.size:], calc) & 0xFFFFFFFF
    if calc != crc:
        return None, 'crc'
    return (ftype, seq, t_ns, data[HEADER.size:]), None


class Recorder:
    def __init__(self, out_dir):
        self.out_dir = out_dir
        os.makedirs(out_dir, exist_ok=True)
        self.lock = threading.Lock()
        self.files = {}
        self.counts = {k: 0 for k in NAMES}
        self.bad = 0
        self.bytes_in = {k: 0 for k in NAMES}
        self.index = open(os.path.join(out_dir, 'index.jsonl'), 'w', encoding='utf-8')
        self.first_image = False
        self.t0 = time.time()
        self.last_gnss = None
        self.last_navi = None
        self.last_navi_state = None
        self.last_navi_aux = None
        self.last_status = None
        self.last_route_steps = None
        self.pings = 0

    def _file(self, name):
        if name not in self.files:
            self.files[name] = open(os.path.join(self.out_dir, name + '.bin'), 'ab', buffering=0)
        return self.files[name]

    def handle(self, data, source='udp'):
        parsed, err = parse_frame(data)
        if parsed is None:
            self.bad += 1
            return None
        ftype, seq, t_ns, payload = parsed
        name = NAMES.get(ftype, 'unknown_%d' % ftype)
        recv_ns = time.time_ns()
        line = json.dumps({
            'type': ftype, 'name': name, 'seq': seq, 't_mono_ns': t_ns,
            'recv_ns': recv_ns, 'file': name + '.bin', 'len': len(data),
        }, ensure_ascii=False)
        with self.lock:
            f = self._file(name)
            off = f.tell()
            f.write(data)
            self.counts[ftype] = self.counts.get(ftype, 0) + 1
            self.bytes_in[ftype] = self.bytes_in.get(ftype, 0) + len(data)
            line = line[:-1] + ', "offset": %d}\n' % off
            self.index.write(line)
            # 图像帧 5 Hz，逐条 flush 索引会拖慢落盘；其余帧立即可见
            if ftype != T_IMAGE:
                self.index.flush()
        self._side_effects(ftype, payload)
        return ftype, seq, t_ns, payload

    def _side_effects(self, ftype, payload):
        if ftype == T_IMAGE and not self.first_image:
            try:
                if len(payload) >= 33:
                    w, h = struct.unpack_from('<HH', payload, 24)
                    fmt = payload[28]
                    body = payload[33:]
                    if fmt == 2 and body[:2] == b'\xff\xd8':
                        with open(os.path.join(self.out_dir, 'image_first.jpg'), 'wb') as fp:
                            fp.write(body)
                        self.first_image = True
                    elif fmt == 1 and w * h == len(body):
                        with open(os.path.join(self.out_dir, 'image_first.pgm'), 'wb') as fp:
                            fp.write(('P5\n%d %d\n255\n' % (w, h)).encode())
                            fp.write(body)
                        self.first_image = True
            except Exception:
                pass
        elif ftype == T_GNSS and len(payload) >= 54:
            utc, lat, lon = struct.unpack_from('<qdd', payload, 0)
            alt, speed, course = struct.unpack_from('<fff', payload, 24)
            self.last_gnss = (lat, lon, speed, course, alt)
        elif ftype == T_NAVI:
            try:
                self.last_navi = decode_navi(payload)
            except Exception:
                pass
        elif ftype == T_NAVI_STATE and len(payload) >= 28:
            try:
                self.last_navi_state = decode_navi_state(payload)
            except Exception:
                pass
        elif ftype == T_NAVI_AUX and len(payload) >= 8:
            try:
                self.last_navi_aux = decode_navi_aux(payload)
            except Exception:
                pass
        elif ftype == T_STATUS:
            try:
                self.last_status = payload.decode('utf-8', 'ignore')
            except Exception:
                pass
        elif ftype == T_ROUTE_STEPS and len(payload) >= 16:
            try:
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
                self.last_route_steps = {'path_id': path_id, 'revision': rev, 'steps': steps}
            except Exception:
                pass

    def summary(self):
        dt = max(1e-3, time.time() - self.t0)
        parts = []
        for t in (T_IMU, T_GNSS, T_NAVI, T_NAVI_STATE, T_NAVI_AUX, T_ROUTE,
                  T_ROUTE_STEPS, T_IMAGE, T_STATUS):
            n = self.counts.get(t, 0)
            if n:
                parts.append('%s=%d(%.1f/s %.1fKB/s)' % (
                    NAMES[t], n, n / dt, self.bytes_in[t] / dt / 1024))
        if self.pings:
            parts.append('ping=%d' % self.pings)
        if self.bad:
            parts.append('bad=%d' % self.bad)
        return ' '.join(parts) if parts else 'idle'

    def flush_index(self):
        with self.lock:
            try:
                self.index.flush()
            except Exception:
                pass

    def close(self):
        for f in self.files.values():
            try:
                f.close()
            except Exception:
                pass
        try:
            self.index.close()
        except Exception:
            pass


def decode_navi(payload):
    cur_step, cur_link, icon = struct.unpack_from('<HHH', payload, 0)
    step_d, step_t, link_d, path_d, path_t = struct.unpack_from('<IIIII', payload, 6)
    off = 26
    n1 = struct.unpack_from('<H', payload, off)[0]
    cur_road = payload[off + 2:off + 2 + n1].decode('utf-8', 'ignore')
    off += 2 + n1
    n2 = struct.unpack_from('<H', payload, off)[0]
    next_road = payload[off + 2:off + 2 + n2].decode('utf-8', 'ignore')
    return {
        'cur_step': cur_step, 'cur_link': cur_link, 'icon': icon,
        'step_dist': step_d, 'step_time': step_t, 'link_dist': link_d,
        'path_dist': path_d, 'path_time': path_t,
        'cur_road': cur_road, 'next_road': next_road,
    }


def decode_navi_state(payload):
    state, mode, plan_count, err, path_id, length, time_s, sel, _r0, _r1 = \
        struct.unpack_from('<BBHiqiiBBH', payload, 0)
    return {
        'state': state, 'navi_type': mode, 'plan_count': plan_count,
        'error_code': err, 'selected_path_id': path_id,
        'route_length_m': length, 'route_time_s': time_s,
        'selected_index': sel,
    }


def decode_navi_aux(payload):
    lane_count, rec, cross_w, cross_h, tts_len = struct.unpack_from('<BBHHH', payload, 0)
    off = 8
    tts = payload[off:off + tts_len].decode('utf-8', 'ignore')
    off += tts_len
    back, front = [], []
    for _ in range(lane_count):
        if off + 8 > len(payload):
            break
        b, f = struct.unpack_from('<ii', payload, off)
        back.append(b)
        front.append(f)
        off += 8
    return {
        'lane_count': lane_count, 'lane_recommended': rec,
        'cross_width': cross_w, 'cross_height': cross_h,
        'tts_text': tts, 'lane_back': back, 'lane_front': front,
    }


def udp_thread(rec, port, stop):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
    s.bind(('0.0.0.0', port))
    s.settimeout(0.5)
    print('[udp] listening :%d' % port, flush=True)
    while not stop.is_set():
        try:
            data, addr = s.recvfrom(65535)
        except socket.timeout:
            continue
        except OSError:
            break
        parsed, _ = parse_frame(data)
        if parsed and parsed[0] == T_PING:
            rec.pings += 1
            t1 = parsed[2]
            t2 = time.time_ns()
            t3 = time.time_ns()
            pong = make_frame(T_PONG, parsed[1], t3, struct.pack('<qqq', t1, t2, t3))
            try:
                s.sendto(pong, addr)
            except OSError:
                pass
            continue
        rec.handle(data, 'udp')
    s.close()


def recv_exact(conn, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


def tcp_conn_thread(rec, conn, addr):
    # 相机首帧前可能数秒无数据，超时不能太短，否则手机端写图时报 Broken pipe
    conn.settimeout(60.0)
    try:
        while True:
            head = recv_exact(conn, 4)
            if head is None:
                break
            length = struct.unpack('<I', head)[0]
            if length <= 0 or length > 16 * 1024 * 1024:
                break
            data = recv_exact(conn, length)
            if data is None:
                break
            parsed, _ = parse_frame(data)
            # ADB 通道（adb reverse）只有 TCP，PING 也从这条连接进来，PONG 必须原路回写
            if parsed and parsed[0] == T_PING:
                rec.pings += 1
                t1 = parsed[2]
                t2 = time.time_ns()
                t3 = time.time_ns()
                pong = make_frame(T_PONG, parsed[1], t3, struct.pack('<qqq', t1, t2, t3))
                conn.sendall(struct.pack('<I', len(pong)) + pong)
                continue
            rec.handle(data, 'tcp')
    except Exception as e:
        print('[tcp] %s closed: %s' % (addr, e), flush=True)
    finally:
        try:
            conn.close()
        except Exception:
            pass


def tcp_thread(rec, port, stop):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(('0.0.0.0', port))
    srv.listen(4)
    srv.settimeout(0.5)
    print('[tcp] listening :%d' % port, flush=True)
    while not stop.is_set():
        try:
            conn, addr = srv.accept()
        except socket.timeout:
            continue
        except OSError:
            break
        print('[tcp] accept %s' % (addr,), flush=True)
        threading.Thread(target=tcp_conn_thread, args=(rec, conn, addr), daemon=True).start()
    srv.close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', default='recordings/rec')
    ap.add_argument('--udp-port', type=int, default=9100)
    ap.add_argument('--tcp-port', type=int, default=9101)
    ap.add_argument('--print-interval', type=float, default=2.0)
    args = ap.parse_args()

    rec = Recorder(args.out)
    stop = threading.Event()
    threading.Thread(target=udp_thread, args=(rec, args.udp_port, stop), daemon=True).start()
    threading.Thread(target=tcp_thread, args=(rec, args.tcp_port, stop), daemon=True).start()
    print('recording to %s' % os.path.abspath(args.out), flush=True)
    last_stat_printed = None
    try:
        while True:
            time.sleep(args.print_interval)
            if rec.last_status and rec.last_status != last_stat_printed:
                last_stat_printed = rec.last_status
                print('[status] ' + rec.last_status, flush=True)
            print('[stat] ' + rec.summary(), flush=True)
            rec.flush_index()
            if rec.last_gnss:
                lat, lon, spd, hdg, alt = rec.last_gnss
                print('[gnss] lat=%.6f lon=%.6f v=%.2f hdg=%.1f alt=%.1f' % (lat, lon, spd, hdg, alt), flush=True)
            if rec.last_navi:
                n = rec.last_navi
                print('[navi] %s -> %s step=%dm path=%dm icon=%d' % (
                    n['cur_road'], n['next_road'], n['step_dist'], n['path_dist'], n['icon']), flush=True)
            if rec.last_navi_state:
                st = rec.last_navi_state
                st_name = NAVI_STATES[st['state']] if 0 <= st['state'] < len(NAVI_STATES) else str(st['state'])
                print('[navi_state] %s mode=%s plans=%d len=%dm time=%ds' % (
                    st_name, st['navi_type'], st['plan_count'], st['route_length_m'],
                    st['route_time_s']), flush=True)
            if rec.last_route_steps:
                rs = rec.last_route_steps
                roads = [s['road'] for s in rs['steps'] if s['road']][:3]
                print('[route_steps] path=%d rev=%d steps=%d roads=%s' % (
                    rs['path_id'], rs['revision'], len(rs['steps']), ','.join(roads)), flush=True)
    except KeyboardInterrupt:
        pass
    finally:
        stop.set()
        print('[final] ' + rec.summary(), flush=True)
        rec.close()


if __name__ == '__main__':
    main()
