package cc.laobing.homeip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import net.openvpn.ovpn3.ClientAPI_Config;
import net.openvpn.ovpn3.ClientAPI_EvalConfig;
import net.openvpn.ovpn3.ClientAPI_Event;
import net.openvpn.ovpn3.ClientAPI_LogInfo;
import net.openvpn.ovpn3.ClientAPI_OpenVPNClient;
import net.openvpn.ovpn3.ClientAPI_ProvideCreds;
import net.openvpn.ovpn3.ClientAPI_Status;
import net.openvpn.ovpn3.ClientAPI_StringVec;

import java.util.ArrayList;
import java.util.List;

/**
 * 自研 VpnService 直调 ovpn3 ClientAPI（v0.1.9）。
 * 弃用 tim 库的 OpenVPNService：其 setConfig 失败只写空实现 logger 后静默 return，
 * 且 enableLegacyAlgorithms=false，VPNGate 的 AES-128-CBC/SHA1 握手永远起不来，
 * 界面只看到 DISCONNECTED + 超时。这里 eval 错误、内核 log/event 全部进 logcat
 * (tag LaobingOvpn) 并广播状态给界面，不再盲猜。
 */
public class OvpnService extends VpnService {
    public static final String ACTION_START = "cc.laobing.homeip.START";
    public static final String ACTION_STOP = "cc.laobing.homeip.STOP";
    public static final String ACTION_STATE = "cc.laobing.homeip.STATE";
    static final String TAG = "LaobingOvpn";

    static { try { System.loadLibrary("ovpn3"); } catch (Throwable t) { Log.e(TAG, "loadLibrary ovpn3 失败: " + t); } }

    // v0.2.3 单飞: 串行执行器 + generation, 旧实例回调丢弃, tun 状态 per-client 不串话
    final java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newSingleThreadExecutor();
    volatile Client activeClient; volatile Thread activeThread; volatile int activeGen = -1;
    volatile String excludeIp = null; // v0.3.0 WARP端点IP
    volatile java.util.List<Long> excludeIps = new ArrayList<>(); // v0.3.2 全部候选端点/32排除, TUN已起时WARP的WG UDP不被吞(connection refused教训)
    volatile boolean chinaDirect = true; // v0.6.5 国内直连(IP层路由排除CN段), 界面开关经intent传入

    void blog(int gen, String m) {
        Log.i(TAG, "[gen=" + gen + "] " + m);
        if (gen != activeGen) return; // 旧实例日志丢弃
        Intent i = new Intent(ACTION_STATE); i.setPackage(getPackageName());
        i.putExtra("log", m); i.putExtra("gen", gen); sendBroadcast(i);
    }
    void bstate(int gen, String s) {
        Log.i(TAG, "[gen=" + gen + "] state=" + s);
        // v0.6.4 服务侧记真实状态: Activity重建后从ConnState恢复, 不误报未连接
        if ("CONNECTED".equals(s)) ConnState.setPhase(ConnState.MODE_FREE, gen, ConnState.PHASE_CONNECTED);
        else if (s.startsWith("CONNECTING")) ConnState.setPhase(ConnState.MODE_FREE, gen, ConnState.PHASE_CONNECTING);
        else if ("DISCONNECTED".equals(s) || s.startsWith("ERROR:"))
            ConnState.setPhase(ConnState.MODE_FREE, gen, ConnState.PHASE_HELD); // tunPersist保持防回落
        if (gen != activeGen && !"DISCONNECTED".equals(s) && !s.startsWith("ERROR:")) return;
        Intent i = new Intent(ACTION_STATE); i.setPackage(getPackageName());
        i.putExtra("state", s); i.putExtra("gen", gen); sendBroadcast(i);
    }

    class Client extends ClientAPI_OpenVPNClient {
        final int gen; ParcelFileDescriptor tunFd;
        String localAddr; int localPrefix = 32; int mtu = 1500; String session = "laobing";
        final List<String[]> routes = new ArrayList<>();
        final List<String> dns = new ArrayList<>();
        boolean rerouteV4 = false, rerouteV6 = false;
        Client(int gen) { this.gen = gen; }
        void blog(String m) { OvpnService.this.blog(gen, m); }
        void bstate(String s) { OvpnService.this.bstate(gen, s); }
        @Override public boolean socket_protect(int fd, String remote, boolean ipv6) {
            boolean ok = protect(fd); blog("socket_protect fd=" + fd + " -> " + ok); return ok;
        }
        @Override public void log(ClientAPI_LogInfo li) {
            String t = li.getText(); if (t != null) blog("ovpn3 " + t.trim());
        }
        @Override public void event(ClientAPI_Event ev) {
            blog("event " + ev.getName() + " " + ev.getInfo() + (ev.getError() ? " [error]" : ""));
            String n = ev.getName();
            if ("CONNECTED".equals(n)) bstate("CONNECTED");
            else if ("DISCONNECTED".equals(n)) bstate("DISCONNECTED");
            else if (ev.getError() || ev.getFatal()) bstate("ERROR:" + n + " " + ev.getInfo());
            else bstate("CONNECTING:" + n);
        }
        @Override public boolean pause_on_connection_timeout() { blog("pause_on_connection_timeout -> false(继续重连)"); return false; }
        @Override public boolean tun_builder_new() {
            routes.clear(); dns.clear(); localAddr = null; localPrefix = 32; mtu = 1400; rerouteV4 = rerouteV6 = false; return true;
        }
        @Override public boolean tun_builder_set_layer(int layer) { return layer == 3; }
        @Override public boolean tun_builder_set_remote_address(String a, boolean ipv6) { blog("remote=" + a); return true; }
        @Override public boolean tun_builder_add_address(String a, int prefix, String gw, boolean ipv6, boolean net30) {
            if (!ipv6) { localAddr = a; localPrefix = prefix; } blog("addr " + a + "/" + prefix); return true;
        }
        @Override public boolean tun_builder_reroute_gw(boolean ipv4, boolean ipv6, long flags) {
            rerouteV4 = ipv4; rerouteV6 = ipv6; blog("reroute_gw回调 ipv4=" + ipv4 + " ipv6=" + ipv6 + " flags=" + flags); return true;
        }
        @Override public boolean tun_builder_add_route(String a, int prefix, int metric, boolean ipv6) {
            if (!"remote_host".equals(a)) routes.add(new String[]{a, String.valueOf(prefix), ipv6 ? "6" : "4"});
            return true;
        }
        @Override public boolean tun_builder_exclude_route(String a, int prefix, int metric, boolean ipv6) { return true; }
        @Override public boolean tun_builder_add_dns_server(String a, boolean ipv6) { dns.add(a); return true; }
        @Override public boolean tun_builder_add_search_domain(String d) { return true; }
        @Override public boolean tun_builder_set_mtu(int m) { mtu = m; return true; }
        @Override public boolean tun_builder_set_session_name(String n) { session = n; return true; }
        @Override public boolean tun_builder_set_allow_family(int af, boolean allow) { return true; }
        @Override public int tun_builder_establish() {
            // v0.6.5 国内直连先试带CN路由排除建TUN; 失败(低版本补集路由过多/
            // OEM限制等)降级全隧道重试并明说, 不假装分流生效, 也不让连接直接死
            if (chinaDirect) {
                int fd = buildTun(true);
                if (fd >= 0) return fd;
                blog("[国内直连] ⚠ 带CN路由排除建TUN失败, 降级全隧道(国内也走家宽)重试");
            } else blog("[国内直连] 关: 全隧道, 国内也走家宽出口");
            return buildTun(false);
        }
        int buildTun(boolean withCn) {
            try {
                Builder b = new Builder();
                b.setSession(session).setMtu(mtu > 0 && mtu <= 1400 ? mtu : 1400).setBlocking(false);
                if (localAddr != null) b.addAddress(localAddr, localPrefix);
                else b.addAddress("10.8.0.2", 32);
                // v0.3.5 真机: 服务器下发redirect-gateway def1但reroute_gw回调未置位(rerouteV4=false,
                // Add Routes为空, VPN标志不出/流量不走隧道)。本App恒为全隧道, 不再依赖回调:
                // 无条件加0.0.0.0/0拆分路由, 排除全部WARP候选端点/32(usque/mihomo子进程
                // 同UID流量到端点走物理网防回环reset; 本App不排除, 出口/保活探活仍走隧道)。
                // v0.6.5 withCn时再排除全部CN网段(IP层国内直连, 见ChinaDirect说明:
                // 免费模式OpenVPN直占TUN, 域名级GEOSITE分流做不到, DNS仍经隧道)
                if (withCn) {
                    blog(ChinaDirect.addRoutesChinaDirect(b, OvpnService.this, excludeIps));
                    blog("[国内直连] 免费模式按IP分流: 国内IP直走本地网络, 域名解析仍走隧道"
                            + "(解析到境外CDN IP的国内站仍走家宽); IPv6仍全走隧道");
                } else {
                    int[] cnt = {0};
                    if (!excludeIps.isEmpty()) addRoutesExcluding(b, 0L, 0, excludeIps, cnt);
                    else { b.addRoute("0.0.0.0", 0); cnt[0] = 1; }
                    blog("TUN默认路由已加: 拆分路由 " + cnt[0] + " 条, 排除WARP端点 " + excludeIps.size() + " 个/32");
                }
                if (rerouteV6) b.addRoute("::", 0);
                // 服务器推送路由: def1的/1对与我们自加默认路由重复且会盖掉端点/CN排除, 跳过;
                // withCn时落在CN段内的推送路由也跳过(更具体路由会把国内流量拽回隧道)
                int skipped = 0;
                List<long[]> cn = withCn ? ChinaDirect.cnRoutes(OvpnService.this) : null;
                for (String[] r : routes) {
                    try {
                        int prefix = Integer.parseInt(r[1]);
                        long ip = ipToLong(r[0]);
                        if (prefix == 1 && (ip == 0L || ip == 0x80000000L)) { skipped++; continue; }
                        if (cn != null && ChinaDirect.overlapsCn(cn, ip, prefix)) { skipped++; continue; }
                        b.addRoute(r[0], prefix);
                    } catch (Exception ignored) {}
                }
                if (skipped > 0) blog("服务器推送路由跳过 " + skipped + " 条(def1重复/CN段内, 防盖掉排除)");
                for (String d : dns) { try { b.addDnsServer(d); } catch (Exception ignored) {} }
                // v0.3.5 推送DNS(10.233.254.254)无路由时解析全灭, 恒加公共DNS兜底
                try { b.addDnsServer("8.8.8.8"); } catch (Exception ignored) {}
                try { b.addDnsServer("1.1.1.1"); } catch (Exception ignored) {}
                // v0.5.4 排除本App全部流量出TUN: usque/mihomo子进程同UID, 端点/32排除不够
                // (真机TUN起来后MASQUE健康探活SOCKS CONNECT超时6秒重启循环, 数据面全灭)。
                // 子进程出站恒走物理网; 界面层自检/出口回读/保活改绑VPN网络(Network.bindSocket/
                // openConnection)测隧道, 不靠默认路由, 日志明示走哪条路。OpenVPN套接字仍protect()。
                try { b.addDisallowedApplication(getPackageName());
                      blog("TUN已排除本App(" + getPackageName() + "): usque/mihomo子进程绕TUN走物理网, 自检/回读绑VPN网络测隧道");
                } catch (Throwable t) { blog("addDisallowedApplication失败(子进程可能被TUN捕获): " + t); }
                blog("tun params addr=" + localAddr + "/" + localPrefix + " mtu=" + (mtu > 0 && mtu <= 1400 ? mtu : 1400) + " dns=" + dns + " rerouteV4=" + rerouteV4);
                tunFd = b.establish();
                blog("tun establish -> " + (tunFd != null ? "ok" : "NULL"));
                return tunFd != null ? tunFd.detachFd() : -1;
            } catch (Throwable t) { blog("tun establish 异常: " + t); return -1; }
        }
        @Override public boolean tun_builder_persist() { return true; }
        @Override public ClientAPI_StringVec tun_builder_get_local_networks(boolean ipv6) { return new ClientAPI_StringVec(); }
        @Override public void tun_builder_teardown(boolean disconnect) {
            blog("tun teardown disconnect=" + disconnect);
            if (tunFd != null) { try { tunFd.close(); } catch (Exception ignored) {} tunFd = null; }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            activeGen = -1; ConnState.clear(ConnState.MODE_FREE); // 先失效 generation, 旧回调全丢弃(DISCONNECTED 除外作放行信号)
            Client c = activeClient; if (c != null) { try { c.stop(); } catch (Throwable ignored) {} }
            if (intent.getBooleanExtra("final", false)) stopSelf();
            return START_NOT_STICKY;
        }
        excludeIp = intent != null ? intent.getStringExtra("excludeIp") : null;
        excludeIps = new ArrayList<>();
        String exList = intent != null ? intent.getStringExtra("excludeIps") : null;
        if (exList != null) for (String ip : exList.split(",")) if (!ip.trim().isEmpty())
            try { excludeIps.add(ipToLong(ip.trim())); } catch (Exception ignored) {}
        if (excludeIps.isEmpty() && excludeIp != null) excludeIps.add(ipToLong(excludeIp));
        chinaDirect = intent != null && intent.hasExtra("chinaDirect")
                ? intent.getBooleanExtra("chinaDirect", true) : ChinaDirect.enabled(this); // v0.6.5
        String config = intent != null ? intent.getStringExtra("config") : null;
        if (config == null) { Log.i(TAG, "无 config，忽略"); return START_NOT_STICKY; }
        final int gen = intent.getIntExtra("gen", 0);
        ConnState.beginFree(gen, intent.getIntExtra("connMode", 0), intent.getStringExtra("ip"),
            intent.getStringExtra("country"), intent.getStringExtra("cc"), intent.getStringExtra("purity"));
        startForeground(1, notification());
        Client old = activeClient;
        activeGen = gen;
        if (old != null && old.gen != gen) { try { old.stop(); } catch (Throwable ignored) {} } // 立即停旧, 不等串行队列
        exec.execute(() -> { joinOld(gen); runClient(config, gen); });
        return START_NOT_STICKY;
    }

    void joinOld(int gen) {
        Thread t = activeThread;
        if (t != null && t != Thread.currentThread() && t.isAlive()) {
            blog(gen, "等旧连接线程退出…");
            try { t.join(5000); } catch (InterruptedException ignored) {}
            if (t.isAlive()) blog(gen, "旧线程5秒未退出, 强制继续(旧回调已被gen丢弃)");
        }
    }

    void runClient(String configText, int gen) {
        activeThread = Thread.currentThread();
        Client client = new Client(gen);
        activeClient = client;
        try {
            ClientAPI_Config cfg = new ClientAPI_Config();
            cfg.setContent(configText);
            cfg.setTunPersist(true);
            cfg.setEnableLegacyAlgorithms(true);
            cfg.setEnableNonPreferredDCAlgorithms(true);
            cfg.setRetryOnAuthFailed(false);
            cfg.setCompressionMode("no");
            cfg.setConnTimeout(20); // v0.2.5 与界面进度式超时上限20秒对齐, PUSH慢响应不被内核先放弃
            cfg.setInfo(true);
            ClientAPI_EvalConfig ev = client.eval_config(cfg);
            blog(gen, "legacy=" + cfg.getEnableLegacyAlgorithms() + " nonPreferredDC=" + cfg.getEnableNonPreferredDCAlgorithms());
            blog(gen, "eval_config error=" + ev.getError() + " msg=" + ev.getMessage()
                + " remote=" + ev.getRemoteHost() + ":" + ev.getRemotePort() + "/" + ev.getRemoteProto()
                + " autologin=" + ev.getAutologin());
            if (ev.getError()) { bstate(gen, "ERROR:配置被内核拒绝 " + ev.getMessage()); return; }
            ClientAPI_ProvideCreds creds = new ClientAPI_ProvideCreds();
            creds.setUsername("vpn"); creds.setPassword("vpn"); creds.setCachePassword(true);
            ClientAPI_Status ps = client.provide_creds(creds);
            blog(gen, "provide_creds error=" + ps.getError() + " " + ps.getStatus() + " " + ps.getMessage());
            if (gen != activeGen) { blog(gen, "已被新连接取代, 放弃启动"); return; }
            bstate(gen, "CONNECTING:WAIT");
            ClientAPI_Status st = client.connect();
            blog(gen, "connect() 返回 error=" + st.getError() + " status=" + st.getStatus() + " msg=" + st.getMessage());
            if (st.getError()) bstate(gen, "ERROR:" + st.getStatus() + " " + st.getMessage());
            else bstate(gen, "DISCONNECTED");
        } catch (Throwable t) {
            blog(gen, "runClient 异常: " + t); bstate(gen, "ERROR:" + t);
        } finally {
            if (activeClient == client) activeClient = null;
            if (client.tunFd != null) { try { client.tunFd.close(); } catch (Exception ignored) {} client.tunFd = null; }
        }
    }

    /** 把 0.0.0.0/0 拆成不含 excluded 中任一/32 的 CIDR 集合(递归二分)。 */
    static void addRoutesExcluding(Builder b, long net, int prefix, java.util.List<Long> excluded, int[] cnt) {
        long size = 1L << (32 - prefix);
        boolean any = false;
        for (long ex : excluded) if (ex >= net && ex < net + size) { any = true; break; }
        if (!any) { b.addRoute(longToIp(net), prefix); cnt[0]++; return; }
        if (prefix == 32) return; // 该/32正是要排除的端点
        long half = size >> 1;
        addRoutesExcluding(b, net, prefix + 1, excluded, cnt);
        addRoutesExcluding(b, net + half, prefix + 1, excluded, cnt);
    }
    static long ipToLong(String ip) { long v = 0;
        for (String part : ip.split("\\.")) v = (v << 8) | (Long.parseLong(part) & 255); return v; }
    static String longToIp(long v) { return ((v >> 24) & 255) + "." + ((v >> 16) & 255) + "." + ((v >> 8) & 255) + "." + (v & 255); }
    void stopClient() {
        activeGen = -1;
        Client c = activeClient; if (c != null) { try { c.stop(); } catch (Throwable ignored) {} }
    }

    @Override public void onRevoke() { Log.i(TAG, "onRevoke"); ConnState.clear(ConnState.MODE_FREE); stopClient(); super.onRevoke(); }
    @Override public void onDestroy() { ConnState.clear(ConnState.MODE_FREE); stopClient(); super.onDestroy(); }

    Notification notification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (android.os.Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(new NotificationChannel("vpn", "家宽 VPN", NotificationManager.IMPORTANCE_LOW));
        Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, "vpn") : new Notification.Builder(this);
        return b.setContentTitle("云上老兵 · 家宽").setContentText("VPN 连接中")
            .setSmallIcon(android.R.drawable.stat_sys_warning).build();
    }
}
