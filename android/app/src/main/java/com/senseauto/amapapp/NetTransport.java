package com.senseauto.amapapp;

import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 传输层：UDP 发高频小帧，TCP 发图像与路径。
 * TCP 采用 4 字节小端长度前缀分帧；队列满时丢最旧帧画像。
 */
public final class NetTransport {
    public interface Listener {
        void onTransportError(String msg);
    }

    private final String host;
    private final int udpPort;
    private final int tcpPort;
    private final Listener listener;

    private volatile boolean running;
    private DatagramSocket udp;
    private Socket tcp;
    private OutputStream tcpOut;
    // 图像只留最新一帧：链路带宽不足时丢弃旧帧，避免 8 帧积压造成约 2 s 的显示延迟
    private final ArrayBlockingQueue<byte[]> tcpImageQueue = new ArrayBlockingQueue<>(1);
    private final ArrayBlockingQueue<byte[]> tcpRouteQueue = new ArrayBlockingQueue<>(16);
    private final ArrayBlockingQueue<byte[]> udpQueue = new ArrayBlockingQueue<>(1024);
    private Thread udpRxThread, udpPingThread, udpTxThread, tcpThread;

    public final AtomicLong udpSent = new AtomicLong();
    public final AtomicLong udpDropped = new AtomicLong();
    public final AtomicLong tcpSent = new AtomicLong();
    public final AtomicLong tcpDropped = new AtomicLong();
    public volatile boolean tcpConnected = false;
    public volatile double offsetMs = 0.0;
    public volatile double rttMs = 0.0;
    public volatile String lastError = "";

    public NetTransport(String host, int udpPort, int tcpPort, Listener listener) {
        this.host = host;
        this.udpPort = udpPort;
        this.tcpPort = tcpPort;
        this.listener = listener;
    }

    public void start() {
        running = true;
        try {
            udp = new DatagramSocket();
            udp.setReceiveBufferSize(1 << 20);
            udp.setSendBufferSize(1 << 20);
        } catch (Exception e) {
            lastError = "udp init: " + e;
            return;
        }
        udpRxThread = new Thread(this::udpRxLoop, "udp-rx");
        udpPingThread = new Thread(this::udpPingLoop, "udp-ping");
        udpTxThread = new Thread(this::udpTxLoop, "udp-tx");
        tcpThread = new Thread(this::tcpLoop, "tcp-tx");
        udpRxThread.start();
        udpPingThread.start();
        udpTxThread.start();
        tcpThread.start();
    }

    public void stop() {
        running = false;
        if (udp != null) udp.close();
        closeTcp();
        if (udpRxThread != null) udpRxThread.interrupt();
        if (udpPingThread != null) udpPingThread.interrupt();
        if (udpTxThread != null) udpTxThread.interrupt();
        if (tcpThread != null) tcpThread.interrupt();
    }

    public void send(byte type, byte[] frame) {
        if (!running) return;
        if (type == Protocol.T_IMAGE) {
            enqueueTcp(tcpImageQueue, frame, true);
        } else if (type == Protocol.T_ROUTE || type == Protocol.T_ROUTE_STEPS) {
            // 路径与分段元信息是一次性的，走独立队列，不能被图像挤掉
            enqueueTcp(tcpRouteQueue, frame, false);
        } else {
            // 高德回调在主线程，网络发送必须走后台线程，否则触发 NetworkOnMainThreadException
            enqueueUdp(frame);
        }
    }

    private void enqueueTcp(ArrayBlockingQueue<byte[]> q, byte[] frame, boolean dropOldest) {
        if (q.offer(frame)) return;
        if (dropOldest) {
            if (q.poll() != null) tcpDropped.incrementAndGet();
            q.offer(frame);
        } else {
            tcpDropped.incrementAndGet();
            lastError = "tcp queue full, route dropped";
        }
    }

    private void enqueueUdp(byte[] frame) {
        if (!udpQueue.offer(frame)) {
            byte[] dropped = udpQueue.poll();
            if (dropped != null) udpDropped.incrementAndGet();
            udpQueue.offer(frame);
        }
    }

    private void udpTxLoop() {
        while (running) {
            try {
                byte[] frame = udpQueue.take();
                InetAddress addr = InetAddress.getByName(host);
                udp.send(new DatagramPacket(frame, frame.length, addr, udpPort));
                udpSent.incrementAndGet();
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (running) lastError = "udp send: " + e;
            }
        }
    }

    private void udpPingLoop() {
        int seq = 0;
        while (running) {
            long t = TimeSource.nowNs();
            enqueueUdp(Protocol.ping(seq++, t));
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }

    private void udpRxLoop() {
        byte[] buf = new byte[2048];
        while (running) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                udp.receive(p);
                if (p.getLength() < Protocol.HEADER_LEN) continue;
                ByteBuffer b = ByteBuffer.wrap(buf, 0, p.getLength()).order(ByteOrder.LITTLE_ENDIAN);
                b.getShort();
                b.get();
                byte type = b.get();
                if (type != Protocol.T_PONG) continue;
                b.getInt();
                b.getLong();
                int len = b.getInt();
                b.getInt(); // crc
                if (len != 24 || p.getLength() < Protocol.HEADER_LEN + 24) continue;
                long t1 = b.getLong();
                long t2 = b.getLong();
                long t3 = b.getLong();
                long t4 = TimeSource.nowNs();
                rttMs = (t4 - t1) / 1e6;
                offsetMs = (((t2 - t1) + (t3 - t4)) / 2.0) / 1e6;
            } catch (Exception e) {
                if (running) lastError = "udp rx: " + e;
            }
        }
    }

    private void closeTcp() {
        tcpConnected = false;
        try { if (tcpOut != null) tcpOut.close(); } catch (Exception ignore) {}
        try { if (tcp != null) tcp.close(); } catch (Exception ignore) {}
        tcpOut = null;
        tcp = null;
    }

    private void tcpLoop() {
        while (running) {
            try {
                if (tcp == null || !tcpConnected) {
                    closeTcp();
                    Socket s = new Socket();
                    s.setTcpNoDelay(true);
                    // 256 KB 约等于 1/4 帧图像，限制内核发送队列中滞留的数据量
                    s.setSendBufferSize(256 * 1024);
                    s.setReceiveBufferSize(256 * 1024);
                    s.connect(new InetSocketAddress(host, tcpPort), 1000);
                    tcp = s;
                    tcpOut = s.getOutputStream();
                    tcpConnected = true;
                    if (listener != null) listener.onTransportError("");
                }
                byte[] frame = tcpRouteQueue.poll();
                if (frame == null) frame = tcpImageQueue.poll(200, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    byte[] len = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                            .putInt(frame.length).array();
                    tcpOut.write(len);
                    tcpOut.write(frame);
                    tcpOut.flush();
                    tcpSent.incrementAndGet();
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (running) {
                    lastError = "tcp: " + e;
                    closeTcp();
                    try { Thread.sleep(1000); } catch (InterruptedException ie) { return; }
                }
            }
        }
        closeTcp();
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
