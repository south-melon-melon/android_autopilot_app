"""模拟发送端：无手机时验证 receiver 解码与落盘。"""
import argparse
import socket
import struct
import time
import zlib

MAGIC = 0xA55A
VERSION = 1


def frame(ftype, seq, t_ns, payload):
    head = struct.pack('<HBBIqI', MAGIC, VERSION, ftype, seq, t_ns, len(payload))
    crc = zlib.crc32(head)
    crc = zlib.crc32(payload, crc) & 0xFFFFFFFF
    return head + struct.pack('<I', crc) + payload


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--host', default='127.0.0.1')
    ap.add_argument('--udp-port', type=int, default=9100)
    ap.add_argument('--tcp-port', type=int, default=9101)
    args = ap.parse_args()

    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    now = time.monotonic_ns()
    imu = struct.pack('<ffffffBfff', 0.1, -0.2, 9.8, 0.001, -0.002, 0.0, 2, 45.0, 1.0, -0.5)
    udp.sendto(frame(1, 0, now, imu), (args.host, args.udp_port))
    gnss = struct.pack('<qddfffffffBB', int(time.time() * 1000), 30.533215, 114.170620,
                       120.0, 5.5, 45.0, 3.2, 5.0, 0.1, 2.0, 12, 1)
    udp.sendto(frame(2, 0, now, gnss), (args.host, args.udp_port))
    cur = '测试路'.encode()
    nxt = '下一路'.encode()
    navi = struct.pack('<HHHIIIII', 1, 2, 4, 120, 15, 0, 3000, 180) + \
        struct.pack('<H', len(cur)) + cur + struct.pack('<H', len(nxt)) + nxt
    udp.sendto(frame(3, 0, now, navi), (args.host, args.udp_port))

    tcp = socket.create_connection((args.host, args.tcp_port), timeout=3)
    pts = struct.pack('<qIBIHH', 12345, 1, 1, 3, 0, 1) + \
        struct.pack('<dd', 30.0, 114.0) + struct.pack('<dd', 30.1, 114.1) + struct.pack('<dd', 30.2, 114.2)
    rf = frame(4, 0, now, pts)
    tcp.sendall(struct.pack('<I', len(rf)) + rf)
    w, h = 64, 48
    gray = bytes((x + y) % 256 for y in range(h) for x in range(w))
    ip = struct.pack('<IqqiHHBHH', 1, now, 5_000_000, 200, w, h, 1, 0, 1) + gray
    imf = frame(5, 0, now, ip)
    tcp.sendall(struct.pack('<I', len(imf)) + imf)
    tcp.close()
    print('sent mock frames to %s' % args.host)


if __name__ == '__main__':
    main()
