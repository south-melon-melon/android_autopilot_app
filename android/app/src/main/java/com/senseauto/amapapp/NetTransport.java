package com.senseauto.amapapp;

import android.util.Log;

import java.io.InputStream;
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
import java.util.concurrent.atomic.AtomicLong;

/**
 * 传输层。两种通道：
 * <ul>
 *   <li>MODE_WIFI：UDP 发高频小帧，TCP 发图像与路径，两端口并存。</li>
 *   <li>MODE_ADB：只建一条 TCP，全部帧（含 IMU/GNSS/PING 小帧）都走它，PONG 在同一连接上回读。
 *       配合电脑端 `adb reverse tcp:9101 tcp:9101`，数据走 USB 不再经过 Wi-Fi。</li>
 * </ul>
 * TCP 采用 4 字节小端长度前缀分帧；队列满时丢最旧帧画像。
 */
public final class NetTransport {
    public static final int MODE_WIFI = 0;
    public static final int MODE_ADB = 1;

    public interface Listener {
        void onTransportError(String msg);
    }

    private final String host;
    private final int udpPort;
    private final int tcpPort;
    private final int mode;
    private final Listener listener;

    private volatile boolean running;
    private DatagramSocket udp;
    private Socket tcp;
    private InputStream tcpIn;
    private OutputStream tcpOut;
    // 图像只留最新一帧：链路带宽不足时丢弃旧帧，避免积压造成数秒显示延迟
    private final ArrayBlockingQueue<byte[]> tcpImageQueue = new ArrayBlockingQueue<>(1);
    private final ArrayBlockingQueue<byte[]> tcpRouteQueue = new ArrayBlockingQueue<>(16);
    // Wi-Fi 模式的 UDP 队列 / ADB 模式的小帧队列，二者同构：满时丢最旧
    private final ArrayBlockingQueue<byte[]> udpQueue = new ArrayBlockingQueue<>(1024);
    private final Object tcpWake = new Object();
    private Thread udpRxThread, udpPingThread, udpTxThread, tcpThread, tcpRxThread;

    public final AtomicLong udpSent = new AtomicLong();
    public final AtomicLong udpDropped = new AtomicLong();
    public final AtomicLong tcpSent = new AtomicLong();
    public final AtomicLong tcpDropped = new AtomicLong();
    public volatile boolean tcpConnected = false;
    public volatile double offsetMs = 0.0;
    public volatile double rttMs = 0.0;
    public volatile String lastError = "";

    public NetTransport(String host, int udpPort, int tcpPort, int mode, Listener listener) {
        this.host = host;
        this.udpPort = udpPort;
        this.tcpPort = tcpPort;
        this.mode = mode == MODE_ADB ? MODE_ADB : MODE_WIFI;
        this.listener = listener;
    }

    /** 便于旧调用点：默认 Wi-Fi 双通道。 */
    public NetTransport(String host, int udpPort, int tcpPort, Listener listener) {
        this(host, udpPort, tcpPort, MODE_WIFI, listener);
    }

    public boolean isAdbMode() { return mode == MODE_ADB; }
    public int getMode() { return mode; }
    public String getHost() { return host; }
    public int getUdpPort() { return udpPort; }
    public int getTcpPort() { return tcpPort; }

    public void start() {
        running = true;
        if (mode == MODE_WIFI) {
            try {
                udp = new DatagramSocket();
                udp.setReceiveBufferSize(1 << 20);
                udp.setSendBufferSize(1 << 20);
            } catch (Exception e) {
                lastError = "udp init: " + e;
                return;
            }
            udpRxThread = new Thread(this::udpRxLoop, "udp-rx");
            udpTxThread = new Thread(this::udpTxLoop, "udp-tx");
            udpRxThread.start();
            udpTxThread.start();
        } else {
            tcpRxThread = new Thread(this::tcpRxLoop, "tcp-rx");
            tcpRxThread.start();
        }
        udpPingThread = new Thread(this::pingLoop, "ping");
        tcpThread = new Thread(this::tcpLoop, "tcp-tx");
        udpPingThread.start();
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
        if (tcpRxThread != null) tcpRxThread.interrupt();
    }

    public void send(byte type, byte[] frame) {
        if (!running) return;
        if (type == Protocol.T_IMAGE) {
            enqueueTcp(tcpImageQueue, frame, true);
        } else if (type == Protocol.T_ROUTE || type == Protocol.T_ROUTE_STEPS) {
            // 路径与分段元信息是一次性的，走独立队列，不能被图像挤掉
            enqueueTcp(tcpRouteQueue, frame, false);
        } else {
            // 小帧队列：Wi-Fi 模式由 udp-tx 发出，ADB 模式由 tcp-tx 发出。
            // 高德回调在主线程，网络发送必须走后台线程，否则触发 NetworkOnMainThreadException
            enqueueUdp(frame);
            return;
        }
        wakeTcp();
    }

    private void wakeTcp() {
        synchronized (tcpWake) {
            tcpWake.notify();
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
        if (mode == MODE_ADB) wakeTcp();
    }

    // ---------------------------------------------------------------- Wi-Fi：UDP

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

    private void udpRxLoop() {
        byte[] buf = new byte[2048];
        while (running) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                udp.receive(p);
                handleControl(buf, p.getLength());
            } catch (Exception e) {
                if (running) lastError = "udp rx: " + e;
            }
        }
    }

    // ---------------------------------------------------------------- 对时

    private void pingLoop() {
        int seq = 0;
        while (running) {
            long t = TimeSource.nowNs();
            // 两种通道都靠 PING/PONG 估计 RTT 与时钟偏移；PONG 在 UDP 或同一 TCP 上回读
            enqueueUdp(Protocol.ping(seq++, t));
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }

    /** 处理对端回写的 PONG（UDP 报文体或 TCP 分帧内的字节流）。 */
    private void handleControl(byte[] data, int len) {
        if (len < Protocol.HEADER_LEN) return;
        ByteBuffer b = ByteBuffer.wrap(data, 0, len).order(ByteOrder.LITTLE_ENDIAN);
        b.getShort();
        b.get();
        byte type = b.get();
        if (type != Protocol.T_PONG) return;
        b.getInt();
        b.getLong();
        int plen = b.getInt();
        b.getInt(); // crc
        if (plen != 24 || len < Protocol.HEADER_LEN + 24) return;
        long t1 = b.getLong();
        long t2 = b.getLong();
        long t3 = b.getLong();
        long t4 = TimeSource.nowNs();
        rttMs = (t4 - t1) / 1e6;
        offsetMs = (((t2 - t1) + (t3 - t4)) / 2.0) / 1e6;
    }

    // ---------------------------------------------------------------- TCP

    private void closeTcp() {
        tcpConnected = false;
        try { if (tcpIn != null) tcpIn.close(); } catch (Exception ignore) {}
        try { if (tcpOut != null) tcpOut.close(); } catch (Exception ignore) {}
        try { if (tcp != null) tcp.close(); } catch (Exception ignore) {}
        tcpIn = null;
        tcpOut = null;
        tcp = null;
    }

    private boolean ensureTcp() throws Exception {
        if (tcp != null && tcpConnected) return true;
        closeTcp();
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        // 256 KB 约等于 1/4 帧图像，限制内核发送队列中滞留的数据量
        s.setSendBufferSize(256 * 1024);
        s.setReceiveBufferSize(256 * 1024);
        s.connect(new InetSocketAddress(host, tcpPort), 1000);
        tcp = s;
        tcpOut = s.getOutputStream();
        tcpIn = s.getInputStream();
        tcpConnected = true;
        if (listener != null) listener.onTransportError("");
        return true;
    }

    private byte[] takeTcpFrame() throws InterruptedException {
        synchronized (tcpWake) {
            while (running) {
                // 路径、ADB 小帧和图像共用一个唤醒信号，任一队列入帧都能唤醒发送线程。
                byte[] frame = tcpRouteQueue.poll();
                if (frame == null && mode == MODE_ADB) frame = udpQueue.poll();
                if (frame == null) frame = tcpImageQueue.poll();
                if (frame != null) return frame;
                tcpWake.wait();
            }
            return null;
        }
    }

    private void tcpLoop() {
        ByteBuffer length = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        while (running) {
            try {
                if (!ensureTcp()) return;
                byte[] frame = takeTcpFrame();
                if (frame == null) break;
                length.putInt(0, frame.length);
                boolean trace = frame.length >= Protocol.HEADER_LEN && frame[3] == Protocol.T_IMAGE
                        && Log.isLoggable("CameraTiming", Log.DEBUG);
                long startNs = trace ? TimeSource.nowNs() : 0;
                tcpOut.write(length.array());
                tcpOut.write(frame);
                tcpOut.flush();
                tcpSent.incrementAndGet();
                if (trace) {
                    long endNs = TimeSource.nowNs();
                    int seq = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).getInt(4);
                    Log.d("CameraTiming", "seq=" + seq + " tcp_start_ns=" + startNs + " tcp_end_ns=" + endNs);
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

    /** ADB 通道的对时回包在同一 TCP 连接上，需要独立读线程，否则发送阻塞时读不到 PONG。 */
    private void tcpRxLoop() {
        byte[] head = new byte[4];
        while (running) {
            try {
                if (tcpIn == null) {
                    try { Thread.sleep(100); } catch (InterruptedException e) { return; }
                    continue;
                }
                if (!readFully(head, 4)) { failTcp(); continue; }
                int n = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).getInt();
                if (n <= 0 || n > 64 * 1024 * 1024) { failTcp(); continue; }
                byte[] body = new byte[n];
                if (!readFully(body, n)) { failTcp(); continue; }
                handleControl(body, n);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (running) {
                    lastError = "tcp rx: " + e;
                    failTcp();
                    try { Thread.sleep(1000); } catch (InterruptedException ie) { return; }
                }
            }
        }
    }

    private void failTcp() {
        tcpConnected = false;
        try { if (tcp != null) tcp.close(); } catch (Exception ignore) {}
    }

    private boolean readFully(byte[] dst, int n) throws Exception {
        InputStream in = tcpIn;
        if (in == null) return false;
        int off = 0;
        while (off < n) {
            int r = in.read(dst, off, n - off);
            if (r < 0) return false;
            off += r;
        }
        return true;
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
