package cc.laobing.homeip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.util.Log;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 服务器配对连接服务: VpnService建TUN, hev-socks5-tunnel(AAR JNI)接管fd转SOCKS5,
 * libmihomo.so子进程只做五协议出站(混合口17893)到用户自己的家宽版服务器。
 * v0.4.5: 原mihomo tun.file-descriptor路线废弃——mihomo Android版无条件
 * buildAndroidRules读/data/system/packages.xml(需root), 非root Start TUN必死。
 * 防回环: 服务器IP与上游DNS(8.8.8.8/1.1.1.1)以/32排除出TUN路由, 子进程同UID
 * 到服务器的连接走物理网; 本App流量进TUN, 出口回读/保活口径不变。
 * 与OvpnService共用单飞互斥(界面层保证同时只有一个在跑)。
 */
public class ServerVpnService extends VpnService {
    public static final String ACTION_START = "cc.laobing.homeip.SERVER_START";
    public static final String ACTION_STOP = "cc.laobing.homeip.SERVER_STOP";
    public static final String ACTION_STATE = "cc.laobing.homeip.SERVER_STATE";
    static final String TAG = "LaobingServer";
    volatile Process proc; volatile ParcelFileDescriptor tunFd; volatile boolean hevRunning = false; volatile String kernelError = null;
    volatile int activeGen = -1; volatile boolean stopping = false;

    void blog(int gen, String m) {
        Log.i(TAG, "[gen=" + gen + "] " + m);
        if (gen != activeGen) return;
        Intent i = new Intent(ACTION_STATE); i.setPackage(getPackageName());
        i.putExtra("log", m); i.putExtra("gen", gen); sendBroadcast(i);
    }
    void bstate(int gen, String s) {
        Log.i(TAG, "[gen=" + gen + "] state=" + s);
        Intent i = new Intent(ACTION_STATE); i.setPackage(getPackageName());
        i.putExtra("state", s); i.putExtra("gen", gen); sendBroadcast(i);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopping = true; activeGen = -1; ConnState.clear(ConnState.MODE_SERVER); stopProc();
            if (intent.getBooleanExtra("final", false)) stopSelf();
            return START_NOT_STICKY;
        }
        if (intent == null) return START_NOT_STICKY;
        final int gen = intent.getIntExtra("gen", 0);
        final String config = intent.getStringExtra("config");
        final String name = intent.getStringExtra("name");
        List<Long> exclude = new ArrayList<>();
        String ex = intent.getStringExtra("excludeIps");
        if (ex != null) for (String ip : ex.split(",")) if (!ip.trim().isEmpty())
            try { exclude.add(OvpnService.ipToLong(ip.trim())); } catch (Exception ignored) {}
        stopping = false; activeGen = gen;
        ConnState.beginServer(gen, name, intent.getStringExtra("proto"), intent.getStringExtra("srvName")); // v0.6.4 服务侧记真实状态
        startForeground(2, notification());
        new Thread(() -> runKernel(gen, config, name, exclude), "laobing-server").start();
        return START_NOT_STICKY;
    }

    void runKernel(int gen, String config, String name, List<Long> exclude) {
        try {
            stopProc(); // 换节点: 先杀旧内核关旧TUN
            kernelError = null;
            Builder b = new Builder();
            b.setSession("云上老兵·家宽").setMtu(1400).setBlocking(false);
            b.addAddress("172.19.0.1", 30);
            int[] cnt = {0};
            if (!exclude.isEmpty()) OvpnService.addRoutesExcluding(b, 0L, 0, exclude, cnt);
            else { b.addRoute("0.0.0.0", 0); cnt[0] = 1; }
            try { b.addDnsServer("172.19.0.2"); } catch (Exception ignored) {} // hev mapdns
            // v0.5.4 同OvpnService: 本App排除出TUN, mihomo子进程绕行物理网(不再只靠服务器IP/32排除);
            // hev在进程内读TUN fd+连127.0.0.1不受影响; 出口回读/保活绑VPN网络测隧道。
            try { b.addDisallowedApplication(getPackageName());
                  blog(gen, "TUN已排除本App: mihomo子进程绕TUN走物理网, 自检/回读绑VPN网络测隧道");
            } catch (Throwable t) { blog(gen, "addDisallowedApplication失败: " + t); }
            tunFd = b.establish();
            if (tunFd == null) { blog(gen, "TUN建立失败(establish返回null)"); bstate(gen, "ERROR:TUN建立失败"); return; }
            int fd = tunFd.getFd();
            blog(gen, "TUN已建 fd=" + fd + " 拆分路由" + cnt[0] + "条 排除" + exclude.size() + "个/32(服务器+DNS防回环)");
            File dir = new File(getFilesDir(), "server"); dir.mkdirs();
            // v0.6.5 国内直连: 配置带GEOSITE/GEOIP规则时先落盘随包规则库;
            // 落盘失败剥规则降级全代理并明说, 不让内核缺库起不来, 也不假装分流生效
            if (config != null && config.contains("GEOSITE")) {
                String geoErr = ChinaDirect.ensureGeoFiles(this, dir);
                if (geoErr == null) blog(gen, "[国内直连] 开: GEOSITE,cn + GEOIP,CN 直连, 其余走家宽"
                        + "（规则库随包落盘, 168小时自更新）");
                else {
                    config = ChinaDirect.stripGeoRules(config);
                    blog(gen, "[国内直连] ⚠ " + geoErr + ", 本次剥掉分流规则降级全代理");
                }
            } else blog(gen, "[国内直连] 关: 全部走家宽出口（MATCH,PROXY）");
            File cfg = new File(dir, "config.yaml");
            String cfgErr = Server.validateConfig(config);
            blog(gen, "[服务器配对] 配置自检" + (cfgErr == null ? "通过" : "警告: " + cfgErr)
                + ", 共" + (config == null ? 0 : config.split("\n").length) + "行");
            try (FileOutputStream fos = new FileOutputStream(cfg)) {
                fos.write(config.getBytes(StandardCharsets.UTF_8));
            }
            String bin = getApplicationInfo().nativeLibraryDir + "/libmihomo.so";
            ProcessBuilder pb = new ProcessBuilder(bin, "-d", dir.getAbsolutePath(), "-f", cfg.getAbsolutePath());
            pb.redirectErrorStream(true);
            proc = pb.start();
            blog(gen, "[服务器配对] mihomo内核已启动(SOCKS出站), 节点 " + name);
            final Process fp = proc;
            new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(fp.getInputStream(), StandardCharsets.UTF_8))) {
                    String l; while ((l = r.readLine()) != null) {
                        String t = l.trim();
                        if (t.contains("Start TUN listening error")) kernelError = t;
                        // v0.4.7 过滤match刷屏([TCP]/[UDP]每秒多条), 只留warning/error/fatal与启动关键行
                        if (t.isEmpty()) continue;
                        if (t.contains(" match ") && t.contains("level=info")) continue; // v0.6.5 含GEOSITE/GEOIP命中刷屏
                        if (Warp.kernelNoise(t)) continue; // v0.5.7 broken pipe/Martian等噪音过滤
                        blog(gen, "内核 " + (t.length() > 220 ? t.substring(0, 220) : t));
                    }
                } catch (Exception ignored) {}
            }, "laobing-server-log").start();
            // hev tun2socks接管TUN fd -> SOCKS5 127.0.0.1:17893, mapdns 172.19.0.2
            File hevCfg = new File(dir, "hev.yaml");
            try (FileOutputStream fos = new FileOutputStream(hevCfg)) {
                fos.write(("tunnel:\n  mtu: 1400\n  ipv4: 172.19.0.1\n"
                    + "socks5:\n  port: 17893\n  address: 127.0.0.1\n  udp: 'udp'\n"
                    + "mapdns:\n  address: 172.19.0.2\n  port: 53\n  network: 100.64.0.0\n  netmask: 255.192.0.0\n  cache-size: 10000\n"
                    + "misc:\n  log-file: stderr\n  log-level: warn\n").getBytes(StandardCharsets.UTF_8));
            }
            final int tunFdInt = fd;
            new Thread(() -> {
                try {
                    boolean ok = hev.htproxy.TProxyService.TProxyStartService(hevCfg.getAbsolutePath(), tunFdInt);
                    hevRunning = ok;
                    blog(gen, "[服务器配对] hev tun2socks启动" + (ok ? "成功" : "失败"));
                } catch (Throwable t) { hevRunning = false; blog(gen, "[服务器配对] hev tun2socks异常: " + t); }
            }, "laobing-hev").start();
            // 就绪判定(真): controller通 + 经SOCKS5真连8.8.8.8:53通 + hev在跑, 20秒上限;
            // 内核报Start TUN listening error立即判失败停TUN回退, 不许假报已连接(v0.4.4教训)
            long deadline = System.currentTimeMillis() + 20000;
            boolean up = false; String failWhy = "20秒未就绪";
            while (System.currentTimeMillis() < deadline && !stopping && gen == activeGen) {
                if (kernelError != null) { failWhy = "内核TUN报错: " + kernelError; break; }
                if (!proc.isAlive()) { failWhy = "内核进程已退出"; break; }
                if (controllerUp() && socksProbe()) {
                    if (hev.htproxy.TProxyService.TProxyIsRunning()) { up = true; break; }
                    failWhy = "SOCKS通但hev tun2socks未运行";
                }
                Thread.sleep(600);
            }
            if (up) { ConnState.setPhase(ConnState.MODE_SERVER, gen, ConnState.PHASE_CONNECTED);
                blog(gen, "[服务器配对] 内核+hev就绪, SOCKS探活通, TUN全隧道已通"); bstate(gen, "CONNECTED"); }
            else if (!stopping && gen == activeGen) {
                blog(gen, "[服务器配对] 连接失败: " + failWhy + ", 停TUN回退(不假报已连接)");
                bstate(gen, "ERROR:连接失败");
                ConnState.clear(ConnState.MODE_SERVER);
                stopProc();
                return;
            } else return;
            int code = proc.waitFor();
            if (!stopping && gen == activeGen) {
                blog(gen, "[服务器配对] 内核退出 code=" + code);
                ConnState.setPhase(ConnState.MODE_SERVER, gen, ConnState.PHASE_HELD); // TUN保持防回落, 不报未连接
                bstate(gen, "DISCONNECTED");
            }
        } catch (Throwable t) {
            blog(gen, "[服务器配对] 启动异常: " + t);
            if (!stopping && gen == activeGen) { ConnState.setPhase(ConnState.MODE_SERVER, gen, ConnState.PHASE_HELD); bstate(gen, "ERROR:" + t); }
        }
    }

    boolean controllerUp() {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:19091/version").openConnection();
            c.setConnectTimeout(1200); c.setReadTimeout(1200);
            return c.getResponseCode() == 200;
        } catch (Exception e) { return false; }
    }
    /** 经mihomo混合口SOCKS5真连8.8.8.8:53, 通才算出站活。 */
    boolean socksProbe() {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", 17893), 2500);
            s.setSoTimeout(4000);
            OutputStream o = s.getOutputStream(); InputStream in = s.getInputStream();
            o.write(new byte[]{5, 1, 0}); o.flush();
            byte[] r = new byte[2]; if (in.read(r) != 2 || r[0] != 5 || r[1] != 0) return false;
            o.write(new byte[]{5, 1, 0, 1, 8, 8, 8, 8, 0, 53}); o.flush();
            byte[] h = new byte[4]; int n = 0;
            while (n < 4) { int k = in.read(h, n, 4 - n); if (k < 0) return false; n += k; }
            return h[1] == 0;
        } catch (Exception e) { return false; }
    }

    synchronized void stopProc() {
        try { if (hevRunning) hev.htproxy.TProxyService.TProxyStopService(); } catch (Throwable ignored) {}
        hevRunning = false;
        if (proc != null) { try { proc.destroy(); } catch (Exception ignored) {} proc = null; }
        if (tunFd != null) { try { tunFd.close(); } catch (Exception ignored) {} tunFd = null; }
    }
    @Override public void onRevoke() { stopping = true; activeGen = -1; ConnState.clear(ConnState.MODE_SERVER); stopProc(); super.onRevoke(); }
    @Override public void onDestroy() { stopping = true; ConnState.clear(ConnState.MODE_SERVER); stopProc(); super.onDestroy(); }

    Notification notification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (android.os.Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(new NotificationChannel("vpn", "家宽 VPN", NotificationManager.IMPORTANCE_LOW));
        Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, "vpn") : new Notification.Builder(this);
        return b.setContentTitle("云上老兵 · 家宽").setContentText("服务器配对连接中")
            .setSmallIcon(android.R.drawable.stat_sys_warning).build();
    }
}
