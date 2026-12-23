package cc.laobing.homeip;

import java.io.*;
import java.net.*;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * v0.3.1 本地 TCP 转发器: ovpn3 不支持 socks-proxy 选项(v0.3.0 真机 option_error 全灭),
 * 改 ovpn 配置 remote 指向 127.0.0.1:随机端口, 转发器接受连接后经本地 SOCKS5
 * (Mihomo WARP 前置 17891)拨号到家宽节点 IP:端口, 双向转发。
 * 随连接生灭: 换台重建, 断开关闭。ovpn3 内部重连会再次连进来, 每次新拨 SOCKS。
 * 注意 Mihomo 的 SOCKS 回复是乐观的(先回成功再拨号), 拨号失败表现为转发连接被关,
 * ovpn3 收到 reset 走传输错误换台, 不会假连上。
 */
class Forwarder {
    interface Log { void log(String m); }
    final Log log;
    final String targetIp; final int targetPort; final int socksPort;
    ServerSocket server; volatile boolean closed = false;
    final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    int port = -1;

    Forwarder(Log log, String targetIp, int targetPort, int socksPort) {
        this.log = log; this.targetIp = targetIp; this.targetPort = targetPort; this.socksPort = socksPort;
    }

    /** 监听 127.0.0.1 随机端口, 返回端口号; 失败返回 -1。 */
    int start() {
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            port = server.getLocalPort();
            Thread t = new Thread(this::acceptLoop, "laobing-fwd-accept");
            t.setDaemon(true); t.start();
            log.log("本地转发已监听 127.0.0.1:" + port + " → SOCKS 127.0.0.1:" + socksPort
                + " → 家宽节点 " + targetIp + ":" + targetPort + "（WARP链式）");
            return port;
        } catch (Exception e) {
            log.log("本地转发启动失败：" + e);
            return -1;
        }
    }

    void acceptLoop() {
        while (!closed) {
            try {
                Socket client = server.accept();
                sockets.add(client);
                Thread t = new Thread(() -> handle(client), "laobing-fwd-conn");
                t.setDaemon(true); t.start();
            } catch (Exception e) {
                if (!closed) log.log("本地转发 accept 异常：" + e);
                return;
            }
        }
    }

    void handle(Socket client) {
        Socket upstream = null;
        try {
            // 先拨 SOCKS 再读 client 数据: ovpn3 的首包留在内核缓冲, 拨通后原样转发
            upstream = socksConnect(targetIp, targetPort, socksPort, 10000);
            if (upstream == null) {
                log.log("本地转发经 SOCKS 拨号 " + targetIp + ":" + targetPort + " 失败，关连接等换台");
                closeQuiet(client); return;
            }
            upstream.setSoTimeout(0); client.setSoTimeout(0);
            upstream.setTcpNoDelay(true); client.setTcpNoDelay(true);
            sockets.add(upstream);
            final Socket up = upstream;
            Thread t = new Thread(() -> pipe(up, client), "laobing-fwd-up");
            t.setDaemon(true); t.start();
            pipe(client, up);
        } catch (Exception e) {
            // 转发中断(节点死/WARP断/换台关闭)属预期路径, 不刷日志
        } finally {
            closeQuiet(client);
            if (upstream != null) closeQuiet(upstream);
            sockets.remove(client);
            if (upstream != null) sockets.remove(upstream);
        }
    }

    void pipe(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream();
            byte[] buf = new byte[16384]; int r;
            while ((r = in.read(buf)) > 0) { out.write(buf, 0, r); out.flush(); }
        } catch (Exception ignored) {
        } finally {
            // 任一方向断开就关两头, 让 ovpn3 立刻感知传输错误而不是挂死
            closeQuiet(from); closeQuiet(to);
        }
    }

    void close() {
        closed = true;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        for (Socket s : sockets) closeQuiet(s);
        sockets.clear();
    }

    static void closeQuiet(Socket s) { try { if (s != null) s.close(); } catch (Exception ignored) {} }

    static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int r = in.read(buf, off + got, len - got);
            if (r < 0) throw new EOFException("socks eof");
            got += r;
        }
    }

    /**
     * SOCKS5 CONNECT 到目标, 成功返回 Socket。回复按 ATYP 精确解析, 不多读一字节
     * (探活还要在同一连接上做 OpenVPN 硬重置握手, 多读会吃掉回包)。
     * 注意: Mihomo 回复成功不代表目标已拨通(乐观回复), 真伪靠后续握手/数据验证。
     */
    static Socket socksConnect(String host, int port, int socksPort, int timeoutMs) {
        return socksConnect(host, port, socksPort, timeoutMs, null);
    }
    // v0.5.1 带失败原因版: why[0] 写明本地SOCKS连接/握手/CONNECT回复码, 供WARP探活日志定位
    static Socket socksConnect(String host, int port, int socksPort, int timeoutMs, String[] why) {
        Socket s = new Socket();
        String stage = "连本地SOCKS 127.0.0.1:" + socksPort;
        try {
            s.connect(new InetSocketAddress("127.0.0.1", socksPort), timeoutMs);
            s.setSoTimeout(timeoutMs);
            OutputStream os = s.getOutputStream(); InputStream in = s.getInputStream();
            stage = "SOCKS握手";
            os.write(new byte[]{5, 1, 0}); os.flush();
            byte[] h = new byte[2]; readFully(in, h, 0, 2);
            if (h[0] != 5 || h[1] != 0) { if (why != null) why[0] = "SOCKS握手被拒(ver=" + (h[0]&255) + " method=" + (h[1]&255) + ")"; s.close(); return null; }
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            if (host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") || host.contains(":")) {
                byte[] ip = InetAddress.getByName(host).getAddress();
                req.write(new byte[]{5, 1, 0, (byte) (ip.length == 4 ? 1 : 4)}); req.write(ip);
            } else { // v0.5.2 域名走SOCKS ATYP=3远程解析, 不本地DNS(探活www.cloudflare.com)
                byte[] hb = host.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                req.write(new byte[]{5, 1, 0, 3, (byte) hb.length}); req.write(hb);
            }
            req.write((port >> 8) & 255); req.write(port & 255);
            stage = "SOCKS CONNECT " + host + ":" + port;
            os.write(req.toByteArray()); os.flush();
            byte[] head = new byte[4]; readFully(in, head, 0, 4);
            if (head[0] != 5 || head[1] != 0) { if (why != null) why[0] = "SOCKS CONNECT被拒 REP=" + (head[1]&255) + " (" + socksRep(head[1]&255) + ")"; s.close(); return null; }
            int atyp = head[3];
            if (atyp == 1) readFully(in, new byte[6], 0, 6);
            else if (atyp == 3) { int l = in.read(); if (l < 0) { if (why != null) why[0] = "SOCKS回复截断(ATYP域名)"; s.close(); return null; } readFully(in, new byte[l + 2], 0, l + 2); }
            else if (atyp == 4) readFully(in, new byte[18], 0, 18);
            else { if (why != null) why[0] = "SOCKS回复ATYP异常=" + atyp; s.close(); return null; }
            return s;
        } catch (Exception e) {
            if (why != null && why[0] == null) why[0] = stage + "失败: " + e.getClass().getSimpleName()
                + (e.getMessage() != null ? " " + e.getMessage() : "");
            closeQuiet(s);
            return null;
        }
    }
    static String socksRep(int rep) {
        switch (rep) {
            case 1: return "通用失败"; case 2: return "规则不允许"; case 3: return "网络不可达";
            case 4: return "主机不可达"; case 5: return "连接被拒"; case 6: return "TTL过期";
            case 7: return "命令不支持"; case 8: return "地址类型不支持"; default: return "未知";
        }
    }
}
