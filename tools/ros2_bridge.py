"""ROS 2 桥接节点：接收手机 App 的 UDP/TCP 帧，解码后发布为 ROS 2 话题供 Foxglove 查看。

运行环境为 ROS 2 安装包配套的 conda 环境 ros2_lyrical（见 C:\\dev\\ros2_lyrical），
并加载本项目 ros2_ws/install 中的 phone_msgs 接口包：
    conda activate ros2_lyrical
    . C:\\dev\\ros2_lyrical\\local_setup.ps1
    . ros2_ws\\install\\local_setup.ps1
    python tools/ros2_bridge.py --udp-port 9100 --tcp-port 9101
"""
import argparse
import collections
import math
import os
import struct
import sys
import threading
import time
import zlib

import rclpy
from rclpy.node import Node
from rclpy.qos import QoSProfile, ReliabilityPolicy, HistoryPolicy
from rclpy.serialization import serialize_message
from sensor_msgs.msg import CompressedImage, Image, Imu, NavSatFix
from nav_msgs.msg import Path
from geometry_msgs.msg import PoseStamped
from phone_msgs.msg import (
    NaviInfo, NaviState, NaviAux, RouteStep, RouteMeta,
    PhoneStatus, GcjLocation, InsState, StatCount, BridgeStats, CameraMeta,
)

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from receiver import (  # noqa: E402
    parse_frame, make_frame,
    decode_navi, decode_navi_state, decode_navi_aux,
    T_IMU, T_GNSS, T_NAVI, T_ROUTE, T_IMAGE, T_STATUS,
    T_NAVI_STATE, T_NAVI_AUX, T_ROUTE_STEPS, T_GCJ_LOC, T_INS, T_PING, T_PONG,
    NAMES, NAVI_STATES, NAVI_MODES,
)

EARTH_R = 6378137.0
D2R = math.pi / 180.0
# 取窗口内 PING 接收时间与手机发送时间之差的最小值。
CLOCK_OFFSET_WINDOW_NS = 30 * 1_000_000_000
CLOCK_PING_MAX_AGE_NS = 3 * 1_000_000_000
SAMPLE_MAX_AGE_NS = 500_000_000
CLOCK_LEAD_TOLERANCE_NS = 5_000_000

TOPIC_IMAGE = '/phone/camera/front/image/compressed'
TOPIC_IMAGE_RAW = '/phone/camera/front/image_raw'
TOPIC_IMAGE_CAPTURE = '/phone/camera/front/image_capture'
TOPIC_CAMERA_META = '/phone/camera/front/meta'
TOPIC_IMU = '/phone/imu/data'
TOPIC_GNSS = '/phone/gnss/fix'
TOPIC_NAVI_INFO = '/phone/navigation/info'
TOPIC_NAVI_STATE = '/phone/navigation/state'
TOPIC_NAVI_AUX = '/phone/navigation/aux'
TOPIC_ROUTE = '/phone/navigation/route'
TOPIC_ROUTE_META = '/phone/navigation/route_meta'
TOPIC_GCJ_LOC = '/phone/location/gcj02'
TOPIC_INS = '/phone/localization/ins'
TOPIC_STATUS = '/phone/diagnostics/status'
TOPIC_STATS = '/phone_bridge/stats'

# ROS 2 消息定义，供 Foxglove 以 ros2msg + cdr 方式解析标准消息。
# 字段类型与会话名统一写全限定形式（pkg/msg/Type），Foxglove 解析器按名称精确匹配依赖定义。
MSG_DEFS = {
    'std_msgs/msg/Header': 'builtin_interfaces/msg/Time stamp\nstring frame_id\n',
    'builtin_interfaces/msg/Time': 'int32 sec\nuint32 nanosec\n',
    'geometry_msgs/msg/Quaternion': 'float64 x\nfloat64 y\nfloat64 z\nfloat64 w\n',
    'geometry_msgs/msg/Vector3': 'float64 x\nfloat64 y\nfloat64 z\n',
    'geometry_msgs/msg/Point': 'float64 x\nfloat64 y\nfloat64 z\n',
    'geometry_msgs/msg/Pose': 'geometry_msgs/msg/Point position\ngeometry_msgs/msg/Quaternion orientation\n',
    'geometry_msgs/msg/PoseStamped': 'std_msgs/msg/Header header\ngeometry_msgs/msg/Pose pose\n',
    'sensor_msgs/msg/CompressedImage':
        'std_msgs/msg/Header header\nstring format\nuint8[] data\n',
    'sensor_msgs/msg/Imu':
        'std_msgs/msg/Header header\n'
        'geometry_msgs/msg/Quaternion orientation\n'
        'float64[9] orientation_covariance\n'
        'geometry_msgs/msg/Vector3 angular_velocity\n'
        'float64[9] angular_velocity_covariance\n'
        'geometry_msgs/msg/Vector3 linear_acceleration\n'
        'float64[9] linear_acceleration_covariance\n',
    'sensor_msgs/msg/NavSatStatus':
        'int8 STATUS_UNKNOWN=-2\nint8 STATUS_NO_FIX=-1\nint8 STATUS_FIX=0\n'
        'int8 STATUS_SBAS_FIX=1\nint8 STATUS_GBAS_FIX=2\n'
        'uint16 SERVICE_UNKNOWN=0\nuint16 SERVICE_GPS=1\nuint16 SERVICE_GLONASS=2\n'
        'uint16 SERVICE_COMPASS=4\nuint16 SERVICE_GALILEO=8\n'
        'int8 status\nuint16 service\n',
    'sensor_msgs/msg/NavSatFix':
        'std_msgs/msg/Header header\nsensor_msgs/msg/NavSatStatus status\n'
        'float64 latitude\nfloat64 longitude\nfloat64 altitude\n'
        'float64[9] position_covariance\n'
        'uint8 COVARIANCE_TYPE_UNKNOWN=0\nuint8 COVARIANCE_TYPE_APPROXIMATED=1\n'
        'uint8 COVARIANCE_TYPE_DIAGONAL_KNOWN=2\nuint8 COVARIANCE_TYPE_KNOWN=3\n'
        'uint8 position_covariance_type\n',
    'nav_msgs/msg/Path': 'std_msgs/msg/Header header\ngeometry_msgs/msg/PoseStamped[] poses\n',
    'phone_msgs/msg/NaviInfo':
        'std_msgs/msg/Header header\nuint16 cur_step\nuint16 cur_link\nuint16 icon\n'
        'uint32 step_dist\nuint32 step_time\nuint32 link_dist\nuint32 path_dist\n'
        'uint32 path_time\nstring cur_road\nstring next_road\n',
    'phone_msgs/msg/NaviState':
        'std_msgs/msg/Header header\nuint8 state\nuint8 navi_type\nuint8 plan_count\n'
        'int16 error_code\nint64 selected_path_id\nint32 route_length_m\n'
        'int32 route_time_s\nuint8 selected_index\nstring state_name\nstring mode_name\n',
    'phone_msgs/msg/NaviAux':
        'std_msgs/msg/Header header\nuint8 lane_count\nuint8 lane_recommended\n'
        'uint16 cross_width\nuint16 cross_height\nstring tts_text\n'
        'int32[] lane_back\nint32[] lane_front\n',
    'phone_msgs/msg/RouteStep':
        'uint32 start\nuint32 end\nuint32 length\nuint32 time\nuint16 lights\nstring road\n',
    'phone_msgs/msg/RouteMeta':
        'std_msgs/msg/Header header\nint64 path_id\nuint32 revision\nstring coord_sys\n'
        'uint32 points\nphone_msgs/msg/RouteStep[] steps\n',
    'phone_msgs/msg/PhoneStatus': 'std_msgs/msg/Header header\nstring text\n',
    'phone_msgs/msg/GcjLocation':
        'std_msgs/msg/Header header\nstring coord_sys\nint64 utc_ms\n'
        'float64 latitude\nfloat64 longitude\nfloat32 altitude_m\n'
        'float32 speed_mps\nfloat32 bearing_deg\nfloat32 h_acc_m\nuint8 source\n',
    'phone_msgs/msg/InsState':
        'std_msgs/msg/Header header\nstring coord_sys\nint64 utc_ms\n'
        'float64 latitude\nfloat64 longitude\nfloat32 v_north_mps\n'
        'float32 v_east_mps\nfloat32 heading_deg\nfloat32 accuracy_est_m\n'
        'float32 age_s\nuint8 status\n',
    'phone_msgs/msg/CameraMeta':
        'std_msgs/msg/Header header\nuint32 frame_id\nint64 t_exp_ns\n'
        'int64 exposure_ns\nint32 iso\nuint16 width\nuint16 height\n'
        'uint8 format\nint64 clock_offset_ns\n',
    'phone_msgs/msg/StatCount': 'string name\nuint64 count\n',
    'phone_msgs/msg/BridgeStats':
        'std_msgs/msg/Header header\nstring udp_source\nstring[] tcp_clients\n'
        'uint32 bad_frames\nuint32 pings\nfloat64 last_ping_phone_uptime_s\n'
        'phone_msgs/msg/StatCount[] counts\n',
}

_HEADER_DEPS = ('std_msgs/msg/Header', 'builtin_interfaces/msg/Time')
SCHEMAS = {
    TOPIC_IMAGE: ('sensor_msgs/msg/CompressedImage', _HEADER_DEPS),
    TOPIC_CAMERA_META: ('phone_msgs/msg/CameraMeta', _HEADER_DEPS),
    TOPIC_IMU: ('sensor_msgs/msg/Imu', _HEADER_DEPS + (
        'geometry_msgs/msg/Quaternion', 'geometry_msgs/msg/Vector3')),
    TOPIC_GNSS: ('sensor_msgs/msg/NavSatFix', _HEADER_DEPS + ('sensor_msgs/msg/NavSatStatus',)),
    TOPIC_ROUTE: ('nav_msgs/msg/Path', _HEADER_DEPS + (
        'geometry_msgs/msg/PoseStamped', 'geometry_msgs/msg/Pose',
        'geometry_msgs/msg/Point', 'geometry_msgs/msg/Quaternion')),
    TOPIC_NAVI_INFO: ('phone_msgs/msg/NaviInfo', _HEADER_DEPS),
    TOPIC_NAVI_STATE: ('phone_msgs/msg/NaviState', _HEADER_DEPS),
    TOPIC_NAVI_AUX: ('phone_msgs/msg/NaviAux', _HEADER_DEPS),
    TOPIC_ROUTE_META: ('phone_msgs/msg/RouteMeta', _HEADER_DEPS + ('phone_msgs/msg/RouteStep',)),
    TOPIC_GCJ_LOC: ('phone_msgs/msg/GcjLocation', _HEADER_DEPS),
    TOPIC_INS: ('phone_msgs/msg/InsState', _HEADER_DEPS),
    TOPIC_STATUS: ('phone_msgs/msg/PhoneStatus', _HEADER_DEPS),
    TOPIC_STATS: ('phone_msgs/msg/BridgeStats', _HEADER_DEPS + ('phone_msgs/msg/StatCount',)),
}


def schema_bytes(name, deps):
    parts = [MSG_DEFS[name]]
    for d in deps:
        parts.append('=' * 80 + '\nMSG: %s\n%s' % (d, MSG_DEFS[d]))
    return ''.join(parts).encode()


class FoxgloveServer:
    """Foxglove WebSocket 服务，与 ROS 2 话题同名同类型，直接供 Foxglove 打开。"""

    def __init__(self, host, port):
        import foxglove
        from foxglove import Schema
        self.server = foxglove.start_server(name='app_rx_bridge', host=host, port=port)
        self.channels = {}
        for topic, (name, deps) in SCHEMAS.items():
            schema = Schema(name=name, encoding='ros2msg', data=schema_bytes(name, deps))
            self.channels[topic] = foxglove.Channel(
                topic=topic, schema=schema, message_encoding='cdr')

    def log(self, topic, msg, log_time_ns):
        ch = self.channels.get(topic)
        if ch is None:
            return
        try:
            ch.log(serialize_message(msg), log_time=log_time_ns)
        except Exception:
            pass

    def stop(self):
        try:
            self.server.stop()
        except Exception:
            pass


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
    return {
        'path_id': path_id, 'revision': rev, 'coord_sys': csys,
        'total_points': total, 'chunk_idx': ci, 'chunk_count': cc, 'points': pts,
    }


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
        'iso': iso, 'w': w, 'h': h, 'fmt': fmt, 'ci': ci, 'cc': cc,
        'body': payload[33:],
    }


def euler_to_quaternion(heading_deg, roll_deg, pitch_deg):
    """Android getOrientation 的 heading/roll/pitch 转 ENU 下的四元数 (x, y, z, w)。

    Android 约定 heading 为绕 z 轴正北顺时针，pitch 绕 x 轴、roll 绕 y 轴，
    旋转矩阵为 R = Rz(azimuth) * Rx(pitch) * Ry(roll)，ENU 下 yaw = -heading。
    """
    az = -heading_deg * D2R
    pitch = pitch_deg * D2R
    roll = roll_deg * D2R
    cy, sy = math.cos(az / 2.0), math.sin(az / 2.0)
    cp, sp = math.cos(pitch / 2.0), math.sin(pitch / 2.0)
    cr, sr = math.cos(roll / 2.0), math.sin(roll / 2.0)
    # q = qz(az) * qx(pitch) * qy(roll)
    x = cy * sp * cr - sy * cp * sr
    y = cy * cp * sr + sy * sp * cr
    z = sy * cp * cr + cy * sp * sr
    w = cy * cp * cr - sy * sp * sr
    return x, y, z, w


def gray_to_png(w, h, gray):
    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + \
            struct.pack('>I', zlib.crc32(tag + data) & 0xFFFFFFFF)
    rows = bytearray()
    for y in range(h):
        rows.append(0)
        rows.extend(gray[y * w:(y + 1) * w])
    ihdr = struct.pack('>IIBBBBB', w, h, 8, 0, 0, 0, 0)
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', ihdr) + \
        chunk(b'IDAT', zlib.compress(bytes(rows), 6)) + chunk(b'IEND', b'')


# ---------------------------------------------------------------- ROS 2 节点

class BridgeNode(Node):
    def __init__(self, foxglove_server=None, raw_images=False):
        super().__init__('app_rx_bridge')
        self.fox = foxglove_server
        self.raw_image = None
        self.capture_image = None
        if raw_images:
            import cv2
            import numpy as np

            self._cv2 = cv2
            self._np = np
        self.lock = threading.Lock()
        self.counts = {t: 0 for t in NAMES}
        self.bad = 0
        self.pings = 0
        self.tcp_pings = 0
        self.last_ping_phone_ns = None
        self.udp_src = ''
        self.tcp_clients = set()
        # 事件触发类话题的最后一条消息，定时重发，保证中途接入的订阅端也能拿到
        self.republish = {}
        # ROUTE 与 ROUTE_STEPS 分两帧到达，缓存后按 path_id/revision 配对合并为 RouteMeta
        self.route_src_info = None
        self.route_src_steps = None
        self.route_meta_key = None
        # 电脑时钟相对手机单调时钟的偏移估计，元素为 (电脑接收时刻, 偏移)
        self.clock_offset_samples = collections.deque()
        self.clock_offset_ns = 0
        self.clock_peer = None
        self.last_clock_sample_ns = None
        self.last_ping_received_ns = None

        # 统一用 Reliable：可同时兼容 Reliable 与 Best Effort 订阅端（含 Foxglove Bridge）
        sensor_qos = QoSProfile(
            reliability=ReliabilityPolicy.RELIABLE,
            history=HistoryPolicy.KEEP_LAST, depth=10)
        state_qos = QoSProfile(
            reliability=ReliabilityPolicy.RELIABLE,
            history=HistoryPolicy.KEEP_LAST, depth=20)

        self.pubs = {
            TOPIC_IMAGE: self.create_publisher(CompressedImage, TOPIC_IMAGE, sensor_qos),
            TOPIC_CAMERA_META: self.create_publisher(CameraMeta, TOPIC_CAMERA_META, sensor_qos),
            TOPIC_IMU: self.create_publisher(Imu, TOPIC_IMU, sensor_qos),
            TOPIC_GNSS: self.create_publisher(NavSatFix, TOPIC_GNSS, state_qos),
            TOPIC_ROUTE: self.create_publisher(Path, TOPIC_ROUTE, state_qos),
            TOPIC_ROUTE_META: self.create_publisher(RouteMeta, TOPIC_ROUTE_META, state_qos),
            TOPIC_NAVI_INFO: self.create_publisher(NaviInfo, TOPIC_NAVI_INFO, state_qos),
            TOPIC_NAVI_STATE: self.create_publisher(NaviState, TOPIC_NAVI_STATE, state_qos),
            TOPIC_NAVI_AUX: self.create_publisher(NaviAux, TOPIC_NAVI_AUX, state_qos),
            TOPIC_GCJ_LOC: self.create_publisher(GcjLocation, TOPIC_GCJ_LOC, state_qos),
            TOPIC_INS: self.create_publisher(InsState, TOPIC_INS, sensor_qos),
            TOPIC_STATUS: self.create_publisher(PhoneStatus, TOPIC_STATUS, state_qos),
            TOPIC_STATS: self.create_publisher(BridgeStats, TOPIC_STATS, state_qos),
        }
        if raw_images:
            self.raw_image = self.create_publisher(Image, TOPIC_IMAGE_RAW, sensor_qos)
            self.capture_image = self.create_publisher(Image, TOPIC_IMAGE_CAPTURE, sensor_qos)
        self.timer = self.create_timer(1.0, self._on_timer)

    def _stamp(self, msg, now_ns=None):
        if now_ns is None:
            now_ns = self.get_clock().now().nanoseconds
        msg.header.stamp.sec = now_ns // 1_000_000_000
        msg.header.stamp.nanosec = now_ns % 1_000_000_000
        return now_ns

    def _emit(self, topic, msg, stamp_ns=None):
        self.pubs[topic].publish(msg)
        if self.fox is not None:
            self.fox.log(topic, msg, stamp_ns if stamp_ns is not None else time.time_ns())

    def _emit_and_cache(self, topic, msg, stamp_ns):
        self.republish[topic] = msg
        self._emit(topic, msg, stamp_ns)

    def _update_clock_offset(self, t_mono_ns, recv_ns, peer):
        """用 PING 的手机单调时钟与电脑接收时刻更新时钟偏移估计。

        偏移取窗口内 (recv_ns - t_mono_ns) 的最小值：接收延迟只会让差值变大，
        最小值对应延迟最小的一帧，误差即该帧的传输延迟。
        """
        if t_mono_ns <= 0 or recv_ns <= t_mono_ns:
            return
        with self.lock:
            samples = self.clock_offset_samples
            if (self.clock_peer != peer or self.last_clock_sample_ns is None
                    or t_mono_ns <= self.last_clock_sample_ns
                    or not 0 <= recv_ns - self.last_ping_received_ns <= CLOCK_PING_MAX_AGE_NS):
                samples.clear()
            self.clock_peer = peer
            self.last_clock_sample_ns = t_mono_ns
            self.last_ping_received_ns = recv_ns
            samples.append((recv_ns, recv_ns - t_mono_ns))
            while recv_ns - samples[0][0] > CLOCK_OFFSET_WINDOW_NS:
                samples.popleft()
            self.clock_offset_ns = min(off for _, off in samples)

    def _clock_offset_at(self, recv_ns, peer):
        with self.lock:
            if (self.clock_peer == peer and self.last_ping_received_ns is not None
                    and 0 <= recv_ns - self.last_ping_received_ns <= CLOCK_PING_MAX_AGE_NS):
                return self.clock_offset_ns
        return 0

    @staticmethod
    def _sample_stamp(t_mono_ns, offset_ns, recv_ns):
        stamp_ns = t_mono_ns + offset_ns
        if (t_mono_ns > 0 and offset_ns > 0
                and -CLOCK_LEAD_TOLERANCE_NS <= recv_ns - stamp_ns <= SAMPLE_MAX_AGE_NS):
            return stamp_ns
        return None

    def handle_frame(self, ftype, seq, t_ns, payload, source, recv_ns=None, peer=None):
        if recv_ns is None:
            recv_ns = time.time_ns()
        offset_ns = self._clock_offset_at(recv_ns, peer)
        name = NAMES.get(ftype, 'unknown_%d' % ftype)
        with self.lock:
            self.counts[ftype] = self.counts.get(ftype, 0) + 1
        try:
            if ftype == T_IMAGE:
                self._on_image(payload, recv_ns, offset_ns)
            elif ftype == T_IMU:
                self._on_imu(payload, self._sample_stamp(t_ns, offset_ns, recv_ns))
            elif ftype == T_GNSS:
                self._on_gnss(payload)
            elif ftype == T_ROUTE:
                self._on_route(payload)
            elif ftype == T_ROUTE_STEPS:
                self._on_route_steps(payload)
            elif ftype == T_NAVI:
                d = decode_navi(payload)
                msg = NaviInfo()
                stamp_ns = self._stamp(msg)
                msg.cur_step = int(d['cur_step'])
                msg.cur_link = int(d['cur_link'])
                msg.icon = int(d['icon'])
                msg.step_dist = int(d['step_dist'])
                msg.step_time = int(d['step_time'])
                msg.link_dist = int(d['link_dist'])
                msg.path_dist = int(d['path_dist'])
                msg.path_time = int(d['path_time'])
                msg.cur_road = d['cur_road']
                msg.next_road = d['next_road']
                self._emit(TOPIC_NAVI_INFO, msg, stamp_ns)
            elif ftype == T_NAVI_STATE:
                d = decode_navi_state(payload)
                msg = NaviState()
                stamp_ns = self._stamp(msg)
                msg.state = int(d['state'])
                msg.navi_type = int(d['navi_type'])
                msg.plan_count = int(d['plan_count'])
                msg.error_code = int(d['error_code'])
                msg.selected_path_id = int(d['selected_path_id'])
                msg.route_length_m = int(d['route_length_m'])
                msg.route_time_s = int(d['route_time_s'])
                msg.selected_index = int(d['selected_index'])
                msg.state_name = NAVI_STATES[d['state']] if 0 <= d['state'] < len(NAVI_STATES) else str(d['state'])
                msg.mode_name = NAVI_MODES[d['navi_type']] if 0 <= d['navi_type'] < len(NAVI_MODES) else str(d['navi_type'])
                self._emit_and_cache(TOPIC_NAVI_STATE, msg, stamp_ns)
            elif ftype == T_NAVI_AUX:
                d = decode_navi_aux(payload)
                msg = NaviAux()
                stamp_ns = self._stamp(msg)
                msg.lane_count = int(d['lane_count'])
                msg.lane_recommended = int(d['lane_recommended'])
                msg.cross_width = int(d['cross_width'])
                msg.cross_height = int(d['cross_height'])
                msg.tts_text = d['tts_text']
                msg.lane_back = [int(x) for x in d['lane_back']]
                msg.lane_front = [int(x) for x in d['lane_front']]
                self._emit_and_cache(TOPIC_NAVI_AUX, msg, stamp_ns)
            elif ftype == T_GCJ_LOC:
                self._on_gcj_loc(payload)
            elif ftype == T_INS:
                self._on_ins(payload, self._sample_stamp(t_ns, offset_ns, recv_ns))
            elif ftype == T_STATUS:
                msg = PhoneStatus()
                stamp_ns = self._stamp(msg)
                msg.text = payload.decode('utf-8', 'ignore')
                self._emit(TOPIC_STATUS, msg, stamp_ns)
        except (struct.error, ValueError) as e:
            self.get_logger().warn('帧解析失败 type=%s: %s' % (name, e))

    def _on_gcj_loc(self, payload):
        if len(payload) < 41:
            return
        utc_ms, lat, lon, alt, speed, bearing, h_acc, source = \
            struct.unpack_from('<qddffffB', payload, 0)
        msg = GcjLocation()
        stamp_ns = self._stamp(msg)
        msg.header.frame_id = 'gcj02'
        msg.coord_sys = 'GCJ-02'
        msg.utc_ms = int(utc_ms)
        msg.latitude = float(lat)
        msg.longitude = float(lon)
        msg.altitude_m = float(alt)
        msg.speed_mps = float(speed)
        msg.bearing_deg = float(bearing)
        msg.h_acc_m = float(h_acc)
        msg.source = int(source)
        self._emit(TOPIC_GCJ_LOC, msg, stamp_ns)

    def _on_ins(self, payload, stamp_ns):
        if stamp_ns is None or len(payload) < 45:
            return
        (utc_ms, lat, lon, vn, ve, heading, acc_est, age_s, status) = \
            struct.unpack_from('<qddfffffB', payload, 0)
        msg = InsState()
        self._stamp(msg, stamp_ns)
        msg.header.frame_id = 'gcj02'
        msg.coord_sys = 'GCJ-02'
        msg.utc_ms = int(utc_ms)
        msg.latitude = float(lat)
        msg.longitude = float(lon)
        msg.v_north_mps = float(vn)
        msg.v_east_mps = float(ve)
        msg.heading_deg = float(heading)
        msg.accuracy_est_m = float(acc_est)
        msg.age_s = float(age_s)
        msg.status = int(status)
        self._emit(TOPIC_INS, msg, stamp_ns)

    def _on_image(self, payload, received_ns, offset_ns):
        d = decode_image(payload)
        msg = CompressedImage()
        stamp_ns = self._stamp(msg, received_ns)
        msg.header.frame_id = 'phone_camera'
        body = d['body']
        if d['fmt'] == 2:
            msg.format = 'jpeg'
        elif d['fmt'] == 1 and d['w'] * d['h'] == len(body):
            msg.format = 'png'
            body = gray_to_png(d['w'], d['h'], body)
        else:
            return
        msg.data = body
        # 压缩图像和元数据保留同一接收时间。感知直接订阅带曝光时间的解码图像。
        meta = CameraMeta()
        meta.header.stamp.sec = stamp_ns // 1_000_000_000
        meta.header.stamp.nanosec = stamp_ns % 1_000_000_000
        meta.header.frame_id = 'phone_camera'
        meta.frame_id = int(d['frame_id'])
        meta.t_exp_ns = int(d['t_exp_ns'])
        meta.exposure_ns = int(d['exposure_ns'])
        meta.iso = int(d['iso'])
        meta.width = int(d['w'])
        meta.height = int(d['h'])
        meta.format = int(d['fmt'])
        meta.clock_offset_ns = offset_ns
        self._emit(TOPIC_CAMERA_META, meta, stamp_ns)
        self._emit(TOPIC_IMAGE, msg, stamp_ns)
        if self.raw_image is not None:
            self._publish_raw_image(body, meta, stamp_ns)

    def _publish_raw_image(self, body, meta, received_ns):
        if not body:
            return
        try:
            pixels = self._cv2.imdecode(self._np.frombuffer(body, self._np.uint8), self._cv2.IMREAD_COLOR)
        except self._cv2.error:
            return
        if pixels is None or pixels.shape[:2] != (meta.height, meta.width):
            return
        exposure_ns = self._sample_stamp(meta.t_exp_ns, meta.clock_offset_ns, received_ns)
        msg = Image()
        msg.header.frame_id = meta.header.frame_id
        self._stamp(msg, exposure_ns or received_ns)
        msg.height, msg.width = pixels.shape[:2]
        msg.encoding = 'bgr8'
        msg.step = msg.width * 3
        msg.data = pixels.tobytes()
        self.raw_image.publish(msg)
        if exposure_ns is not None:
            self.capture_image.publish(msg)

    def _on_imu(self, payload, stamp_ns):
        if stamp_ns is None or len(payload) < 37:
            return
        d = decode_imu(payload)
        msg = Imu()
        self._stamp(msg, stamp_ns)
        msg.header.frame_id = 'phone_imu'
        ox, oy, oz, ow = euler_to_quaternion(d['heading'], d['roll'], d['pitch'])
        msg.orientation.x = ox
        msg.orientation.y = oy
        msg.orientation.z = oz
        msg.orientation.w = ow
        msg.orientation_covariance[0] = -1.0 if d['att_src'] == 0 else 0.0
        msg.angular_velocity.x = float(d['gx'])
        msg.angular_velocity.y = float(d['gy'])
        msg.angular_velocity.z = float(d['gz'])
        msg.linear_acceleration.x = float(d['ax'])
        msg.linear_acceleration.y = float(d['ay'])
        msg.linear_acceleration.z = float(d['az'])
        self._emit(TOPIC_IMU, msg, stamp_ns)

    def _on_gnss(self, payload):
        if len(payload) < 54:
            return
        d = decode_gnss(payload)
        msg = NavSatFix()
        stamp_ns = self._stamp(msg)
        msg.header.frame_id = 'gnss'
        msg.status.status = 0 if d['fix'] else -1
        msg.status.service = 1
        msg.latitude = float(d['lat'])
        msg.longitude = float(d['lon'])
        msg.altitude = float(d['alt'])
        msg.position_covariance_type = 2
        ha = float(d['h_acc']) or 1.0
        va = float(d['v_acc']) or 1.0
        msg.position_covariance = [ha * ha, 0.0, 0.0, 0.0, ha * ha, 0.0, 0.0, 0.0, va * va]
        self._emit(TOPIC_GNSS, msg, stamp_ns)

    def _on_route(self, payload):
        d = decode_route(payload)
        pts = d['points']
        self.route_src_info = {
            'path_id': int(d['path_id']),
            'revision': int(d['revision']),
            'coord_sys': 'GCJ-02' if d['coord_sys'] == 1 else str(d['coord_sys']),
            'points': len(pts),
        }
        self._try_merge_route_meta()
        if not pts:
            return
        lat0, lon0 = pts[0]
        cos_lat0 = math.cos(lat0 * D2R)
        enu = []
        for lat, lon in pts:
            enu.append(((lon - lon0) * D2R * EARTH_R * cos_lat0,
                        (lat - lat0) * D2R * EARTH_R))
        path = Path()
        stamp_ns = self._stamp(path)
        path.header.frame_id = 'route_enu'
        n = len(enu)
        for i, (x, y) in enumerate(enu):
            j0 = max(0, i - 1) if i < n - 1 else max(0, n - 2)
            j1 = min(n - 1, i + 1)
            dx = enu[j1][0] - enu[j0][0]
            dy = enu[j1][1] - enu[j0][1]
            yaw = math.atan2(dy, dx) if (dx or dy) else 0.0
            ps = PoseStamped()
            ps.header = path.header
            ps.pose.position.x = x
            ps.pose.position.y = y
            ps.pose.orientation.z = math.sin(yaw / 2.0)
            ps.pose.orientation.w = math.cos(yaw / 2.0)
            path.poses.append(ps)
        self._emit(TOPIC_ROUTE, path, stamp_ns)

    def _on_route_steps(self, payload):
        d = decode_route_steps(payload)
        steps = []
        for s in d['steps']:
            st = RouteStep()
            st.start = int(s['start'])
            st.end = int(s['end'])
            st.length = int(s['length'])
            st.time = int(s['time'])
            st.lights = int(s['lights'])
            st.road = s['road']
            steps.append(st)
        self.route_src_steps = {
            'path_id': int(d['path_id']),
            'revision': int(d['revision']),
            'steps': steps,
        }
        self._try_merge_route_meta()

    def _try_merge_route_meta(self):
        """ROUTE 与 ROUTE_STEPS 的 path_id/revision 一致时合并发布 RouteMeta。"""
        info = self.route_src_info
        steps = self.route_src_steps
        if not info or not steps:
            return
        key = (info['path_id'], info['revision'])
        if key != (steps['path_id'], steps['revision']):
            return
        if key == self.route_meta_key:
            return
        self.route_meta_key = key
        meta = RouteMeta()
        stamp_ns = self._stamp(meta)
        meta.path_id = info['path_id']
        meta.revision = info['revision']
        meta.coord_sys = info['coord_sys']
        meta.points = info['points']
        meta.steps = list(steps['steps'])
        self._emit_and_cache(TOPIC_ROUTE_META, meta, stamp_ns)

    def _on_timer(self):
        self._publish_stats()
        for topic, msg in list(self.republish.items()):
            stamp_ns = self._stamp(msg)
            self._emit(topic, msg, stamp_ns)

    def _publish_stats(self):
        with self.lock:
            snap = {
                'udp_source': self.udp_src,
                'tcp_clients': sorted(self.tcp_clients),
                'bad_frames': self.bad,
                'pings': self.pings,
                'tcp_pings': self.tcp_pings,
                'uptime_s': None if self.last_ping_phone_ns is None else self.last_ping_phone_ns / 1e9,
                'counts': [(NAMES[k], v) for k, v in self.counts.items() if k in NAMES and v],
            }
        msg = BridgeStats()
        stamp_ns = self._stamp(msg)
        msg.udp_source = snap['udp_source']
        msg.tcp_clients = list(snap['tcp_clients'])
        msg.bad_frames = int(snap['bad_frames'])
        msg.pings = int(snap['pings'])
        msg.last_ping_phone_uptime_s = -1.0 if snap['uptime_s'] is None else float(snap['uptime_s'])
        msg.counts = [StatCount(name=n, count=int(c)) for n, c in snap['counts']]
        self._emit(TOPIC_STATS, msg, stamp_ns)

    # ------------------------------------------------------------ 网络接收

    def serve_udp(self, port, stop):
        import socket
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
        s.bind(('0.0.0.0', port))
        s.settimeout(0.5)
        self.get_logger().info('[udp] listening :%d' % port)
        while not stop.is_set():
            try:
                data, addr = s.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                break
            recv_ns = time.time_ns()
            parsed, _ = parse_frame(data)
            if parsed is None:
                with self.lock:
                    self.bad += 1
                continue
            ftype, seq, t_ns, payload = parsed
            if ftype == T_PING:
                t1 = t_ns
                t2 = time.time_ns()
                t3 = time.time_ns()
                pong = make_frame(T_PONG, seq, t3, struct.pack('<qqq', t1, t2, t3))
                try:
                    s.sendto(pong, addr)
                except OSError:
                    pass
                self._update_clock_offset(t1, recv_ns, addr[0])
                with self.lock:
                    self.pings += 1
                    self.last_ping_phone_ns = t1
                    self.udp_src = '%s:%d' % (addr[0], addr[1])
                continue
            with self.lock:
                self.udp_src = '%s:%d' % (addr[0], addr[1])
            self.handle_frame(ftype, seq, t_ns, payload, 'udp', recv_ns, peer=addr[0])
        s.close()

    def serve_tcp(self, port, stop):
        import socket
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(('0.0.0.0', port))
        srv.listen(4)
        srv.settimeout(0.5)
        self.get_logger().info('[tcp] listening :%d' % port)
        while not stop.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            conn.settimeout(60.0)
            key = '%s:%d' % (addr[0], addr[1])
            with self.lock:
                self.tcp_clients.add(key)
            threading.Thread(target=self._tcp_conn, args=(conn, key, addr[0]), daemon=True).start()
        srv.close()

    def _tcp_conn(self, conn, key, peer):
        try:
            while True:
                head = self._recv_exact(conn, 4)
                if head is None:
                    break
                n = struct.unpack('<I', head)[0]
                if n <= 0 or n > 64 * 1024 * 1024:
                    break
                data = self._recv_exact(conn, n)
                if data is None:
                    break
                recv_ns = time.time_ns()
                parsed, _ = parse_frame(data)
                if parsed is None:
                    with self.lock:
                        self.bad += 1
                    continue
                ftype, seq, t_ns, payload = parsed
                if ftype == T_PING:
                    # ADB 通道（adb reverse）只有 TCP，PING 从这条连接进来，PONG 原路回写
                    t1 = t_ns
                    t2 = time.time_ns()
                    t3 = time.time_ns()
                    pong = make_frame(T_PONG, seq, t3, struct.pack('<qqq', t1, t2, t3))
                    conn.sendall(struct.pack('<I', len(pong)) + pong)
                    self._update_clock_offset(t1, recv_ns, peer)
                    with self.lock:
                        self.pings += 1
                        self.last_ping_phone_ns = t1
                        self.tcp_pings += 1
                    continue
                self.handle_frame(ftype, seq, t_ns, payload, 'tcp', recv_ns, peer=peer)
        except (OSError, ValueError, struct.error):
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass
            with self.lock:
                self.tcp_clients.discard(key)

    @staticmethod
    def _recv_exact(conn, n):
        buf = bytearray()
        while len(buf) < n:
            chunk = conn.recv(n - len(buf))
            if not chunk:
                return None
            buf.extend(chunk)
        return bytes(buf)


def main():
    ap = argparse.ArgumentParser(description='手机 App 数据转 ROS 2 话题')
    ap.add_argument('--udp-port', type=int, default=9100)
    ap.add_argument('--tcp-port', type=int, default=9101)
    ap.add_argument('--domain-id', type=int, default=None)
    ap.add_argument('--foxglove-host', default='127.0.0.1')
    ap.add_argument('--raw-images', action=argparse.BooleanOptionalAction,
                    default=os.environ.get('AP_CAMERA_SOURCE', 'legacy') in ('legacy', 'phone'),
                    help='Publish decoded bgr8 ROS images for direct camera subscribers')
    ap.add_argument('--foxglove-port', type=int, default=8765, help='Foxglove WebSocket 端口，0 表示关闭')
    args, ros_args = ap.parse_known_args()
    if args.domain_id is not None:
        os.environ['ROS_DOMAIN_ID'] = str(args.domain_id)

    rclpy.init(args=ros_args or None)
    fox = FoxgloveServer(args.foxglove_host, args.foxglove_port) if args.foxglove_port else None
    node = BridgeNode(fox, raw_images=args.raw_images)
    if fox is not None:
        node.get_logger().info('[foxglove] ws://%s:%d' % (args.foxglove_host, args.foxglove_port))
    stop = threading.Event()
    threading.Thread(target=node.serve_udp, args=(args.udp_port, stop), daemon=True).start()
    threading.Thread(target=node.serve_tcp, args=(args.tcp_port, stop), daemon=True).start()
    try:
        rclpy.spin(node)
    except KeyboardInterrupt:
        pass
    finally:
        stop.set()
        if fox is not None:
            fox.stop()
        node.destroy_node()
        rclpy.shutdown()


if __name__ == '__main__':
    main()
