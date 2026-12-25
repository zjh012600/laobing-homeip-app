package cc.laobing.homeip;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import org.json.JSONObject;
import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * v0.3.0 WARP 前置: 免邮箱注册 Cloudflare WARP (WireGuard), 内嵌 Mihomo 内核只做
 * WARP 出站 + 本地 SOCKS5(127.0.0.1:17891)。
 * v0.3.1: ovpn3 不支持 socks-proxy 选项(真机 option_error), 改本地 TCP 转发器
 * (Forwarder)经 SOCKS 拨号到家宽节点, ovpn 配置 remote 指向 127.0.0.1 转发端口。
 * 链路: 手机 -> WARP(CF边缘) -> VPNGate家宽 -> 网站, 出口仍是家宽 IP。
 * 桌面已验(春川机 Mihomo v1.19.35): WARP单独 warp=on 出口104.28.207.57;
 * 链式16台JP/KR成功3台出口为节点IP(210.97.103.109等), 直连同批6台(机房网络好, 不代表手机)。
 */
class Warp {
    interface Log { void log(String m); }
    static final int SOCKS_PORT = 17891;
    // v0.3.2 端点池扩大: 4段x.1-.10 x 6端口; 排序=上次成功端点 > .1标准端口 > 其余轮转
    static final String[] EP_PREFIX = {"162.159.192.", "162.159.193.", "188.114.96.", "188.114.97."};
    static final int[] EP_PORTS = {2408, 500, 4500, 1701, 4443, 8443};
    static java.util.List<String> allEndpointIps() {
        java.util.List<String> out = new ArrayList<>();
        for (String pre : EP_PREFIX) for (int i = 1; i <= 10; i++) out.add(pre + i);
        // v0.3.3 MASQUE端点段(consumer-masque解析落162.159.198.x一带)同样排除防TUN回环
        for (String pre : new String[]{"162.159.197.", "162.159.198.", "162.159.199."})
            for (int i = 1; i <= 10; i++) out.add(pre + i);
        return out;
    }
    volatile String channel = ""; // v0.3.3 当前通道: WireGuard / MASQUE-H2(TCP) / MASQUE-H3(QUIC)
    final Context ctx; final Log log;
    Process proc; volatile boolean ready = false; volatile String endpointIp = "162.159.192.1";
    volatile int socksPort = SOCKS_PORT; // v0.3.2 并行验证胜出实例的本地SOCKS端口(转发/探活都走它)
    volatile String warpExit = "";
    volatile String traceIp = ""; // v0.5.3 www.cloudflare.com预解析IP(物理网络,TUN起来前), 探活SOCKS直连IP不让usque做DNS
    final Object ensureLock = new Object(); // v0.3.1 单飞锁
    volatile int epoch = 0; // v0.3.2 stop()/回退直连时递增, 在途/排队的 ensure 见 epoch 变化立即作废, 不许后台重启
    final java.util.List<Process> batchProcs = Collections.synchronizedList(new ArrayList<>());
    // v0.3.6 健康监控: 胜出实例的启动命令/目录留存, 隧道死了同参数重启; 重启后回调界面重连家宽
    volatile java.util.List<String> lastCmd; volatile File lastDir;
    volatile Runnable onRestarted;
    volatile int lastBatchResets = 0; // v0.3.7 上批reset端点数, 决定是否换SNI重试
    static final String ALT_SNI = "engage.cloudflareclient.com"; // v0.3.7 备用SNI: 春川桌面验engage/空SNI/zt-masque均warp=on且钉扎不破; 默认线缆SNI是consumer-masque.cloudflareclient.com(tcpdump实抓), 非cloudflareaccess.com
    volatile Thread healthThread; volatile boolean healthOn = false;
    Warp(Context c, Log l) { ctx = c; log = l; }

    // ---- X25519 (RFC7748 Montgomery ladder, BigInteger 实现, 只在注册时算一次) ----
    static byte[] x25519(byte[] scalar, byte[] u) {
        BigInteger p = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
        byte[] k = scalar.clone();
        k[0] &= (byte) 248; k[31] &= 127; k[31] |= 64;
        BigInteger x1 = le(u).mod(p), x2 = BigInteger.ONE, z2 = BigInteger.ZERO, x3 = x1, z3 = BigInteger.ONE;
        BigInteger a24 = BigInteger.valueOf(121665);
        int swap = 0;
        for (int t = 254; t >= 0; t--) {
            int bit = (k[t >> 3] >> (t & 7)) & 1;
            swap ^= bit;
            if (swap == 1) { BigInteger tmp;
                tmp = x2; x2 = x3; x3 = tmp; tmp = z2; z2 = z3; z3 = tmp; }
            swap = bit;
            BigInteger A = x2.add(z2).mod(p), AA = A.multiply(A).mod(p);
            BigInteger B = x2.subtract(z2).mod(p), BB = B.multiply(B).mod(p);
            BigInteger E = AA.subtract(BB).mod(p);
            BigInteger C = x3.add(z3).mod(p), D = x3.subtract(z3).mod(p);
            BigInteger DA = D.multiply(A).mod(p), CB = C.multiply(B).mod(p);
            x3 = DA.add(CB).mod(p).pow(2).mod(p);
            z3 = x1.multiply(DA.subtract(CB).mod(p).pow(2)).mod(p);
            x2 = AA.multiply(BB).mod(p);
            z2 = E.multiply(AA.add(a24.multiply(E)).mod(p)).mod(p);
        }
        if (swap == 1) { BigInteger tmp; tmp = x2; x2 = x3; x3 = tmp; tmp = z2; z2 = z3; z3 = tmp; }
        BigInteger r = x2.multiply(z2.modPow(p.subtract(BigInteger.valueOf(2)), p)).mod(p);
        byte[] out = new byte[32]; byte[] rb = r.toByteArray();
        for (int i = 0; i < rb.length && i < 32; i++) out[i] = rb[rb.length - 1 - i];
        return out;
    }
    static BigInteger le(byte[] b) {
        byte[] r = new byte[b.length];
        for (int i = 0; i < b.length; i++) r[i] = b[b.length - 1 - i];
        return new BigInteger(1, r);
    }
    static String b64(byte[] b) { return Base64.encodeToString(b, Base64.NO_WRAP); }

    SharedPreferences sp() { return ctx.getSharedPreferences("warp", Context.MODE_PRIVATE); }
    boolean registered() { return sp().contains("priv"); }

    /** 免邮箱注册 WARP 账号, 私钥只存本机 SharedPreferences。 */
    boolean register() {
        try {
            byte[] priv = new byte[32]; new SecureRandom().nextBytes(priv);
            byte[] base = new byte[32]; base[0] = 9;
            String pub = b64(x25519(priv, base));
            String tos = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(new Date());
            JSONObject body = new JSONObject();
            body.put("key", pub); body.put("install_id", ""); body.put("fcm_token", "");
            body.put("tos", tos); body.put("model", "Android"); body.put("serial_number", "");
            body.put("type", "Android"); body.put("locale", "zh_CN");
            URL regUrl = new URL("https://api.cloudflareclient.com/v0a2158/reg");
            android.net.Network phys = physicalNetwork(); // v0.3.2 注册走物理网络, 防已有TUN把请求吞进隧道
            HttpURLConnection c = (HttpURLConnection) (phys != null ? phys.openConnection(regUrl) : regUrl.openConnection());
            c.setRequestMethod("POST"); c.setDoOutput(true);
            c.setConnectTimeout(15000); c.setReadTimeout(20000);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", "okhttp/3.12.1");
            c.setRequestProperty("CF-Client-Version", "a-6.10-2158");
            try (OutputStream os = c.getOutputStream()) { os.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String l; while ((l = r.readLine()) != null) sb.append(l);
            }
            if (code < 200 || code >= 300) { log.log("WARP 注册失败 HTTP " + code + " " + sb.substring(0, Math.min(160, sb.length()))); return false; }
            JSONObject j = new JSONObject(sb.toString());
            JSONObject cfg = j.getJSONObject("config");
            JSONObject addr = cfg.getJSONObject("interface").getJSONObject("addresses");
            JSONObject peer = cfg.getJSONArray("peers").getJSONObject(0);
            String reserved = "[0, 0, 0]";
            try { byte[] cid = Base64.decode(cfg.getString("client_id"), Base64.DEFAULT);
                if (cid.length >= 3) reserved = "[" + (cid[0] & 255) + ", " + (cid[1] & 255) + ", " + (cid[2] & 255) + "]";
            } catch (Exception ignored) {}
            sp().edit().putString("priv", b64(priv))
                .putString("v4", addr.getString("v4")).putString("v6", addr.optString("v6", ""))
                .putString("peer_pub", peer.getString("public_key"))
                .putString("reserved", reserved).commit(); // v0.3.2 同步落盘: apply异步在进程被杀时丢账号, 真机每次重注册
            log.log("WARP 免邮箱注册成功，隧道地址 " + addr.getString("v4"));
            return true;
        } catch (Exception e) { log.log("WARP 注册异常：" + e); return false; }
    }

    // v0.6.5 注: 这里的 MATCH,chain 只管 WARP 前置 SOCKS 本身(OpenVPN 连接经此
    // 转发拨号), 用户流量走 OpenVPN TUN 不经此 mihomo, 国内直连分流不在这里做
    // (免费模式在 OvpnService 做 CN 路由排除, 服务器模式在 Server.connectConfig)。
    String configYaml(String epIp, String epPort) { return configYaml(epIp, epPort, SOCKS_PORT); }
    String configYaml(String epIp, String epPort, int socks) {
        SharedPreferences s = sp();
        return "mixed-port: " + socks + "\nallow-lan: false\nmode: rule\nlog-level: warning\nipv6: false\n"
            + "dns:\n  enable: true\n  enhanced-mode: fake-ip\n  nameserver: [1.1.1.1]\n"
            + "proxies:\n  - name: warp\n    type: wireguard\n"
            + "    private-key: " + s.getString("priv", "") + "\n"
            + "    server: " + epIp + "\n    port: " + epPort + "\n"
            + "    ip: " + s.getString("v4", "172.16.0.2") + "\n"
            + (s.getString("v6", "").isEmpty() ? "" : "    ipv6: " + s.getString("v6", "") + "\n")
            + "    public-key: " + s.getString("peer_pub", "") + "\n"
            + "    allowed-ips: ['0.0.0.0/0', '::/0']\n"
            + "    reserved: " + s.getString("reserved", "[0, 0, 0]") + "\n"
            + "    udp: true\n    mtu: 1280\n"
            + "proxy-groups:\n  - name: chain\n    type: select\n    proxies: [warp]\n"
            + "rules:\n  - MATCH,chain\n";
    }

    /** 启动 Mihomo 前置并经 SOCKS 验证 warp=on; 多端点轮试。阻塞调用, 放后台线程。
     *  v0.3.1 单飞: 真机日志 13:03:41-51 同端点连启3次, 是测速/连接多处并发 ensure
     *  互相 stop/start 抢进程; 现在并发调用排队, 第一轮成功后其余直接 verify 返回。 */
    boolean ensure() {
        synchronized (ensureLock) { return ensureLocked(); }
    }
    boolean ensureLocked() {
        final int myEpoch = epoch;
        preResolveTrace(); // v0.5.3 TUN未起时先解析探活目标IP并缓存
        if (ready && proc != null && proc.isAlive()
                && ("WireGuard".equals(channel) ? verifyStrict(socksPort, 6000) : verify(socksPort))) return true;
        stopProc();
        // v0.5.6 记住上次成功通道优先: MASQUE-H2 engage SNI已多次成功, 不再每轮先白试WG
        // (真机v0.5.5 WG 1秒假就绪随即network unreachable, 12台节点全EOF陪葬)。
        // 老版本无last_channel但有last_masque_ep=上次MASQUE成功, 按MASQUE优先种子。
        String lastCh = sp().getString("last_channel", "");
        if (lastCh.isEmpty() && !sp().getString("last_masque_ep", "").isEmpty())
            lastCh = "MASQUE-H2(TCP443)[SNI=" + ALT_SNI + "]";
        boolean masqueFirst = lastCh.startsWith("MASQUE");
        log.log("WARP通道顺序: " + (masqueFirst
            ? "上次成功=" + lastCh + "，优先MASQUE，WG放后面"
            : (lastCh.isEmpty() ? "无成功记录，先WG后MASQUE" : "上次成功=" + lastCh + "，优先WG")));
        if (masqueFirst) {
            if (tryMasque(myEpoch)) return true;
            if (epoch != myEpoch) return false;
            log.log("MASQUE优先通道未通，再试WireGuard…");
            return tryWireGuard(myEpoch);
        }
        if (tryWireGuard(myEpoch)) return true;
        if (epoch != myEpoch) return false;
        return tryMasque(myEpoch);
    }

    /** v0.5.6 链式连续EOF判WARP前置已死时换通道: 停当前内核, 把优先通道翻到另一边,
     *  下一次ensure按新优先序重启(节点不冷却由调用方负责)。 */
    void restartOtherChannel() {
        String dead = channel;
        String next = dead.startsWith("MASQUE") ? "WireGuard"
            : "MASQUE-H2(TCP443)[SNI=" + ALT_SNI + "]";
        sp().edit().putString("last_channel", next).commit();
        healthOn = false;
        if (healthThread != null) healthThread.interrupt();
        stopProc();
        log.log("WARP前置判定已死[" + (dead.isEmpty() ? "未知通道" : dead)
            + "]，停内核换通道重启，优先试 " + next);
    }

    boolean tryWireGuard(int myEpoch) {
        if (registered()) log.log("复用已注册 WARP 账号（私钥存本机，不重注册）");
        else if (!register()) return false;
        String bin = ctx.getApplicationInfo().nativeLibraryDir + "/libmihomo.so";
        if (!new File(bin).exists()) { log.log("WARP 内核缺失：" + bin); return false; }
        long roundDeadline = System.currentTimeMillis() + 30000; // v0.3.3 WG整轮缩到30秒, 失败切MASQUE
        List<String[]> candidates = orderedCandidates();
        // 1) 上次成功端点先单独快试(10秒)
        String lastIp = sp().getString("last_ep_ip", ""), lastPort = sp().getString("last_ep_port", "");
        if (!lastIp.isEmpty()) {
            log.log("优先试上次成功端点 " + lastIp + ":" + lastPort);
            if (tryOne(bin, lastIp, lastPort, SOCKS_PORT, 10000, myEpoch)) return true;
            if (epoch != myEpoch) return false;
        }
        // 2) 并行UDP探活筛端点(区分ICMP拒绝/静默), 静默=可能可达排前, 拒绝排后
        udpProbe(candidates);
        // 3) 并行建隧道验证: 每批6个mihomo实例各占本地SOCKS口, 先verify通者胜出留用, 其余杀掉
        int batchSize = 6, idx = 0;
        while (idx < candidates.size() && System.currentTimeMillis() < roundDeadline) {
            if (epoch != myEpoch) { log.log("WARP 前置启动已取消（回退/手动断开），不再后台轮试"); stopProc(); return false; }
            List<String[]> batch = candidates.subList(idx, Math.min(idx + batchSize, candidates.size()));
            idx += batch.size();
            long batchMs = Math.min(8000, roundDeadline - System.currentTimeMillis()); // v0.5.0 每批8秒, 30秒预算轮多批候选
            if (batchMs < 4000) break;
            if (tryBatch(bin, batch, batchMs, myEpoch)) return true;
        }
        ready = false; stopProc();
        log.log("WARP WireGuard通道整轮未通（已试 " + idx + "/" + candidates.size() + " 个候选，30秒）");
        return false;
    }

    /** v0.3.3 MASQUE通道(usque v5.0.0 MIT, 内嵌libusque.so): WG的UDP被网络全灭时
     *  改走MASQUE——先HTTP/2 over TCP+TLS 443(纯TCP), 再HTTP/3 QUIC。
     *  v0.3.4 端点扫描: 真机H2单端点162.159.198.2被reset, H3报[::] operation not permitted。
     *  春川实测30端点: 198.2-10/199.2-10共18个H2通(warp=on), 197段与.1证书钉扎失败。
     *  故扫描序=上次成功>198/199的.2-.10>其余, 并行3个x每端点8秒, 整轮上限90秒。
     *  端点经config.json的endpoint_h2_v4/endpoint_v4指定(usque无endpoint参数);
     *  endpoint_v6/endpoint_h2_v6清空强制IPv4, 防H3走[::]双栈socket被安卓VPN拦。 */
    boolean tryMasque(int myEpoch) {
        String bin = ctx.getApplicationInfo().nativeLibraryDir + "/libusque.so";
        if (!new File(bin).exists()) { log.log("MASQUE内核缺失：" + bin); return false; }
        File dir = new File(ctx.getFilesDir(), "usque"); dir.mkdirs();
        File cfg = new File(dir, "config.json");
        boolean reused = cfg.exists();
        if (!reused) {
            log.log("MASQUE首次使用，注册WARP设备（免邮箱）…");
            if (!registerMasque(bin, dir, cfg)) return false;
        } else log.log("复用已注册MASQUE设备");
        int r = masqueRound(bin, dir, cfg, myEpoch);
        if (r == 1) return true;
        if (epoch != myEpoch) { stopProc(); return false; }
        // v0.5.1 H2全Connected但探活全败: 疑旧设备密钥/证书钉扎过期(DSH手工新注册同法warp=on)
        // 自动注销旧设备重新注册一次再试一轮, 仍败才回退; 只重注册一次不循环
        if (r == 2) {
            log.log("MASQUE已Connected但探活全败，疑旧设备密钥/钉扎过期，注销旧设备重新注册再试一轮…");
            stopProc();
            try {
                java.nio.file.Files.deleteIfExists(cfg.toPath());
                File[] olds = dir.listFiles((d, n) -> n.startsWith("cfg-") && n.endsWith(".json"));
                if (olds != null) for (File f : olds) f.delete();
            } catch (Exception e) { log.log("注销旧MASQUE设备异常：" + e); }
            sp().edit().remove("last_masque_ep").commit();
            if (!registerMasque(bin, dir, cfg)) { log.log("MASQUE重新注册失败，回退直连"); return false; }
            log.log("MASQUE新设备注册成功，再试一轮…");
            if (masqueRound(bin, dir, cfg, myEpoch) == 1) return true;
            if (epoch != myEpoch) { stopProc(); return false; }
            log.log("MASQUE重新注册后仍未通，回退直连");
            return false;
        }
        log.log("WARP MASQUE整轮未通，回退直连");
        return false;
    }

    boolean registerMasque(String bin, File dir, File cfg) {
        try {
            Process p = new ProcessBuilder(bin, "register", "-n", "laobing-homeip")
                .directory(dir).redirectErrorStream(true).start();
            try (OutputStream os = p.getOutputStream()) { os.write("y\n".getBytes(StandardCharsets.UTF_8)); }
            StringBuilder sb = new StringBuilder();
            Thread reader = new Thread(() -> { try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()))) {
                String l; while ((l = r.readLine()) != null) sb.append(l).append("\n");
            } catch (Exception ignored) {} });
            reader.start();
            boolean done = p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) p.destroyForcibly();
            reader.join(3000);
            if (!cfg.exists()) {
                log.log("MASQUE注册失败：" + sb.substring(Math.max(0, sb.length() - 200)));
                return false;
            }
            log.log("MASQUE注册成功（设备密钥存本机）");
            return true;
        } catch (Exception e) { log.log("MASQUE注册异常：" + e); return false; }
    }

    // 一轮MASQUE: H3(只注册端点198.2/199.2) -> H2 engage SNI -> l4兜底
    // 返回同tryMasqueBatch: 1通 / 2 Connected探活全败 / 0其他
    int masqueRound(String bin, File dir, File cfg, int myEpoch) {
        long roundDeadline = System.currentTimeMillis() + 90000;
        boolean connectedProbeFail = false;
        // v0.5.6 上次成功是H2(engage SNI)就先试H2, 不再每轮先白等H3的19秒判死
        boolean h2First = sp().getString("last_channel", "").contains("H2")
            || !sp().getString("last_masque_ep", "").isEmpty();
        if (h2First) {
            int r = masqueH2(bin, dir, cfg, myEpoch, roundDeadline);
            if (r == 1) return 1;
            if (r == 2) connectedProbeFail = true;
            if (epoch != myEpoch) return 0;
            log.log("MASQUE-H2未通，再试H3/l4…");
        }
        // v0.5.1 H3只试注册端点198.2/199.2: 非注册端点证书不符, 并行试只浪费窗口
        List<String> h3 = Arrays.asList("162.159.198.2", "162.159.199.2");
        log.log("MASQUE试H3(QUIC/UDP443)注册端点 " + h3 + "（25秒）…");
        int r = tryMasqueBatch(bin, dir, cfg, h3, "h3", 25000, myEpoch, null);
        if (r == 1) return 1;
        if (r == 2) connectedProbeFail = true;
        if (epoch != myEpoch) return 0;
        if (!h2First) {
            r = masqueH2(bin, dir, cfg, myEpoch, roundDeadline);
            if (r == 1) return 1;
            if (r == 2) connectedProbeFail = true;
            if (epoch != myEpoch) return 0;
        }
        if (System.currentTimeMillis() < roundDeadline - 5000) {
            log.log("MASQUE再试l4-socks[H3 CONNECT流]端点 162.159.198.2, 162.159.199.2（10秒）…");
            r = tryMasqueBatch(bin, dir, cfg, Arrays.asList("162.159.198.2", "162.159.199.2"), "l4", 10000, myEpoch, null);
            if (r == 1) return 1;
            if (r == 2) connectedProbeFail = true;
        }
        return connectedProbeFail ? 2 : 0;
    }

    // v0.5.2 H2只试198.2/199.2两个注册端点串行快速判, 第一个通就用(engage SNI)
    int masqueH2(String bin, File dir, File cfg, int myEpoch, long roundDeadline) {
        boolean connectedProbeFail = false;
        for (String ep : Arrays.asList("162.159.198.2", "162.159.199.2")) {
            if (epoch != myEpoch) return 0;
            if (System.currentTimeMillis() > roundDeadline - 8000) break;
            log.log("MASQUE试H2(TCP443 engage SNI)注册端点 " + ep + "（串行，通就用）…");
            int r = tryMasqueBatch(bin, dir, cfg, Arrays.asList(ep), "h2", 15000, myEpoch, ALT_SNI);
            if (r == 1) return 1;
            if (r == 2) connectedProbeFail = true;
        }
        return connectedProbeFail ? 2 : 0;
    }

    List<String> masqueEndpoints() {
        // v0.5.1 H2优先注册端点198.2/199.2, 其次上次成功, 再扫其余
        List<String> out = new ArrayList<>(Arrays.asList("162.159.198.2", "162.159.199.2"));
        String last = sp().getString("last_masque_ep", "");
        if (!last.isEmpty() && !out.contains(last)) out.add(last);
        for (String seg : new String[]{"198", "199"})
            for (int i = 3; i <= 10; i++) { String e = "162.159." + seg + "." + i; if (!out.contains(e)) out.add(e); }
        for (String e : new String[]{"162.159.198.1", "162.159.199.1"}) if (!out.contains(e)) out.add(e);
        for (int i = 2; i <= 10; i++) out.add("162.159.197." + i);
        out.add("162.159.197.1");
        return out;
    }

    /** 并行试一批MASQUE端点, 先verify通者胜出。失败原因从内核日志分类(reset/timeout/refused/证书)。
     *  v0.3.7 修漏判: 旧版主线程串行verify(单个最长堵12秒), 8秒批预算被死端点吃光,
     *  真机162.159.198.8已"Connected to MASQUE server"仍被整批杀掉、每批实际拖20秒。
     *  现每候选独立探活线程并行verify(单次2秒), 日志见Connected即候选就绪优先确认(5秒),
     *  reset/证书错误记死因, 无响应8秒判死, 全批判死立即结束不等满。 */
    // 返回: 1=通, 2=有候选Connected但探活全败(疑设备密钥/钉扎过期, 上层重注册再试), 0=其他失败
    int tryMasqueBatch(String bin, File dir, File baseCfg, List<String> batch,
                           String mode, long budgetMs, int myEpoch, String sni) {
        String ch = "l4".equals(mode) ? "MASQUE-l4(H3 CONNECT流)"
            : "h2".equals(mode) ? "MASQUE-H2(TCP443)" : "MASQUE-H3(QUIC/UDP443)";
        if (sni != null) ch += "[SNI=" + sni + "]";
        final String chF = ch;
        List<Process> procs = new ArrayList<>();
        List<StringBuilder> logs = new ArrayList<>();
        List<StringBuilder> recent = new ArrayList<>(); // v0.5.0 每候选最近输出(分类只看当前候选近期行, 不读累积日志)
        List<List<String>> cmds = new ArrayList<>();
        int n = batch.size();
        final boolean[] connected = new boolean[n];   // 日志见Connected to MASQUE server
        final boolean[] dead = new boolean[n];        // 判死(证书/reset后无Connected/无响应8秒/进程退出)
        final String[] deadWhy = new String[n];
        final java.util.concurrent.atomic.AtomicInteger winner = new java.util.concurrent.atomic.AtomicInteger(-1);
        final long startMs = System.currentTimeMillis();
        final long deadline = startMs + budgetMs;
        lastBatchResets = 0;
        try {
            JSONObject base = new JSONObject(new String(java.nio.file.Files.readAllBytes(baseCfg.toPath()), StandardCharsets.UTF_8));
            for (int i = 0; i < n; i++) {
                int socks = SOCKS_PORT + 10 + i;
                JSONObject c = new JSONObject(base.toString());
                c.put("endpoint_h2_v4", batch.get(i)); c.put("endpoint_v4", batch.get(i));
                c.put("endpoint_v6", ""); c.put("endpoint_h2_v6", ""); // 强制IPv4
                File cf = new File(dir, "cfg-" + socks + ".json");
                try (FileOutputStream fos = new FileOutputStream(cf)) {
                    fos.write(c.toString().getBytes(StandardCharsets.UTF_8)); }
                List<String> cmd;
                if ("l4".equals(mode)) cmd = new ArrayList<>(Arrays.asList(bin, "-c", cf.getName(), "l4-socks",
                    "-b", "127.0.0.1", "-p", String.valueOf(socks), "-k", "10s"));
                else {
                    // v0.5.3 usque默认-d含IPv6 DNS(2620:fe::9/fe)而隧道--no-tunnel-ipv6,
                    // TUN起来后域名探活lookup恒network unreachable->健康监控误杀重启循环。
                    // DNS只给IPv4(经MASQUE隧道内解析,不走本地/TUN);探活改IP目标见verifyDetail
                    cmd = new ArrayList<>(Arrays.asList(bin, "-c", cf.getName(), "socks",
                        "-b", "127.0.0.1", "-p", String.valueOf(socks), "--no-tunnel-ipv6",
                        "--always-reconnect", "-k", "10s",
                        "-d", "9.9.9.9", "-d", "149.112.112.112"));
                    if ("h2".equals(mode)) cmd.add("--http2");
                }
                if (sni != null) { cmd.add("--sni-address"); cmd.add(sni); } // v0.3.7 换SNI避运营商重置
                cmds.add(cmd);
                Process p = new ProcessBuilder(cmd).directory(dir).redirectErrorStream(true).start();
                StringBuilder sb = new StringBuilder(); logs.add(sb); StringBuilder rc = new StringBuilder(); recent.add(rc); procs.add(p);
                final String ep = batch.get(i); final int fi = i;
                final java.util.Set<String> seenKernel = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
                new Thread(() -> { try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getInputStream()))) {
                    String l; while ((l = r.readLine()) != null) {
                        synchronized (sb) { sb.append(l).append("\n"); }
                        synchronized (rc) { rc.append(l).append("\n");
                            if (rc.length() > 3000) rc.delete(0, rc.length() - 3000); }
                        if (l.contains("Connected to MASQUE server") && !connected[fi]) {
                            connected[fi] = true; dead[fi] = false; // reset后重连成功不算死
                            log.log("MASQUE候选就绪[" + ep + "] 内核已Connected，立即SOCKS探活确认（5秒）…");
                        }
                        // v0.5.1 内核重复行去重(always-reconnect每秒刷Establishing/Failed)
                        String norm = l.replaceAll("^\\S+ \\S+ UTC ", "");
                        boolean repeatable = norm.startsWith("Establishing MASQUE") || norm.startsWith("Failed to connect tunnel");
                        if (!kernelNoise(l) && !(repeatable && !seenKernel.add(norm)))
                            log.log("MASQUE内核[" + ep + "] " + l);
                    }
                } catch (Exception ignored) {} }).start();
            }
            batchProcs.addAll(procs);
            log.log("MASQUE[" + ch + "]并行试端点(" + n + "个/" + (budgetMs / 1000) + "秒): " + String.join(", ", batch));
            // v0.5.0 每候选独立探活线程并行verify(单次8秒: 实测首次3.1秒, 旧2秒误杀已Connected);
            // 已Connected候选探活失败重试至多3次; 判死只看本候选近期输出
            final long noRespMs = Math.max(9000, budgetMs * 7 / 10);
            List<Thread> probes = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                final int fi = i; final int socks = SOCKS_PORT + 10 + i;
                Thread t = new Thread(() -> {
                    int connectedTries = 0;
                    while (winner.get() < 0 && epoch == myEpoch
                            && (System.currentTimeMillis() < deadline
                                || (connected[fi] && connectedTries < 3
                                    && System.currentTimeMillis() < deadline + 16000))) {
                        if (!procs.get(fi).isAlive()) { dead[fi] = true; deadWhy[fi] = "内核退出"; return; }
                        long elapsed = System.currentTimeMillis() - startMs;
                        String l; synchronized (recent.get(fi)) { l = recent.get(fi).toString(); }
                        if (!connected[fi]) {
                            if (l.contains("different public key") || l.contains("unknown certificate")) {
                                if (elapsed > 4000) { dead[fi] = true; deadWhy[fi] = "证书钉扎不符"; return; }
                            } else if (l.contains("connection reset") && elapsed > 5000) {
                                dead[fi] = true; deadWhy[fi] = "reset(疑SNI/端点被限)"; return;
                            } else if (elapsed > noRespMs && !l.contains("Connected")) {
                                dead[fi] = true; deadWhy[fi] = classifyMasqueFail(l, false); return;
                            }
                        }
                        boolean wasConnected = connected[fi];
                        String probeWhy = verifyDetail(socks, 8000); // v0.5.1 探活死因进日志
                        if (probeWhy == null) {
                            if (winner.compareAndSet(-1, fi))
                                log.log("MASQUE探活确认通过[" + batch.get(fi) + "]，锁定胜出");
                            return;
                        }
                        if (wasConnected) {
                            connectedTries++;
                            log.log("MASQUE候选[" + batch.get(fi) + "]已Connected探活第" + connectedTries
                                + "/3次未通: " + probeWhy + "，" + (connectedTries < 3 ? "继续重试…" : "放弃本候选"));
                            if (connectedTries >= 3) {
                                dead[fi] = true; deadWhy[fi] = "已Connected探活3次未通(" + probeWhy + ")"; return;
                            }
                        }
                        try { Thread.sleep(connected[fi] ? 300 : 700); } catch (InterruptedException e) { return; }
                    }
                }, "laobing-masque-probe-" + i);
                t.setDaemon(true); probes.add(t); t.start();
            }
            while (winner.get() < 0 && (System.currentTimeMillis() < deadline
                    || (anyConnected(connected) && System.currentTimeMillis() < deadline + 16000))) {
                if (epoch != myEpoch) { killAll(procs); return 0; }
                boolean allDead = true;
                for (int i = 0; i < n; i++) if (!dead[i] && procs.get(i).isAlive()) { allDead = false; break; }
                if (allDead) { log.log("MASQUE[" + ch + "]全批已判死，提前结束本批不等满"); break; }
                Thread.sleep(250);
            }
            int w = winner.get();
            if (w >= 0 && epoch == myEpoch) {
                proc = procs.get(w);
                for (int j = 0; j < procs.size(); j++) if (j != w) procs.get(j).destroy();
                batchProcs.removeAll(procs);
                channel = chF; ready = true; socksPort = SOCKS_PORT + 10 + w;
                endpointIp = batch.get(w);
                lastCmd = cmds.get(w); lastDir = dir; startHealth();
                sp().edit().putString("last_masque_ep", batch.get(w)).putString("last_channel", chF).commit(); // v0.5.6 记住成功通道下次优先
                log.log("WARP前置就绪[" + chF + "]，CF出口 " + warpExit + "，端点 " + batch.get(w)
                    + "（已记住，下次优先试；家宽连接将经此链式发起）");
                return 1;
            }
            StringBuilder why = new StringBuilder();
            int resets = 0;
            for (int i = 0; i < n; i++) {
                String l; synchronized (recent.get(i)) { l = recent.get(i).toString(); }
                String w2 = deadWhy[i] != null ? deadWhy[i] : classifyMasqueFail(l, connected[i]);
                if (w2.startsWith("reset")) resets++;
                why.append(i == 0 ? "" : ", ").append(batch.get(i)).append("=").append(w2)
                   .append(connected[i] ? "(曾Connected探活未通)" : "");
            }
            lastBatchResets = resets;
            log.log("MASQUE[" + ch + "]本批未通: " + why);
            killAll(procs);
            for (int i = 0; i < n; i++)
                if (connected[i] && deadWhy[i] != null && deadWhy[i].startsWith("已Connected探活3次未通")) return 2;
            return 0;
        } catch (Exception e) { log.log("MASQUE启动异常：" + e); }
        killAll(procs);
        return 0;
    }
    boolean anyConnected(boolean[] c) { for (boolean b : c) if (b) return true; return false; }
    // v0.5.0 只看当前候选近期输出; 已Connected不报证书/reset旧串(DSH Go报告误判根源)
    String classifyMasqueFail(String l, boolean wasConnected) {
        if (wasConnected) return "已Connected探活未通";
        if (l.contains("connection reset")) return "reset(疑SNI/端点被限)";
        if (l.contains("connection refused")) return "refused";
        if (l.contains("operation not permitted")) return "socket不允许(IPv6/TUN)";
        if (l.contains("different public key") || l.contains("unknown certificate")) return "证书钉扎不符";
        if (l.contains("timeout") || l.contains("no recent network activity")) return "timeout";
        return "无响应";
    }

    /** 候选排序: .1的2408/500/4500优先, 其余按段轮转混排(同段不扎堆)。 */
    List<String[]> orderedCandidates() {
        List<String[]> out = new ArrayList<>();
        String lastIp = sp().getString("last_ep_ip", ""), lastPort = sp().getString("last_ep_port", "");
        for (int port : new int[]{2408, 500, 4500})
            for (String pre : EP_PREFIX) addCand(out, pre + "1", port, lastIp, lastPort);
        for (int i = 2; i <= 10; i++)
            for (String pre : EP_PREFIX) addCand(out, pre + i, 2408, lastIp, lastPort);
        for (int port : new int[]{1701, 4443, 8443, 500, 4500})
            for (String pre : EP_PREFIX) addCand(out, pre + "1", port, lastIp, lastPort);
        return out;
    }
    void addCand(List<String[]> out, String ip, int port, String lastIp, String lastPort) {
        if (ip.equals(lastIp) && String.valueOf(port).equals(lastPort)) return; // 上次成功已单独快试
        for (String[] e : out) if (e[0].equals(ip) && e[1].equals(String.valueOf(port))) return;
        out.add(new String[]{ip, String.valueOf(port)});
    }

    android.net.Network physicalNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.Network best = null;
            for (android.net.Network nw : cm.getAllNetworks()) {
                android.net.NetworkCapabilities cap = cm.getNetworkCapabilities(nw);
                if (cap == null || !cap.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    || !cap.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
                if (cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return nw;
                if (best == null) best = nw;
            }
            return best;
        } catch (Throwable t) { return null; }
    }

    /** 并行UDP探活: 向端点发随机包, connected socket收ICMP不可达=拒绝(NAT/过滤),
     *  静默超时=WG服务端对无效包本就不回, 视为可能可达。结果只排序不判死, 日志明示。 */
    void udpProbe(List<String[]> candidates) {
        int n = Math.min(24, candidates.size());
        final java.util.concurrent.ConcurrentHashMap<String, String> res = new java.util.concurrent.ConcurrentHashMap<>();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final String[] ep = candidates.get(i);
            Thread t = new Thread(() -> {
                try (DatagramSocket s = new DatagramSocket()) {
                    android.net.Network phys = physicalNetwork();
                    if (phys != null) phys.bindSocket(s); // 绑物理网络, 不进TUN
                    s.connect(InetAddress.getByName(ep[0]), Integer.parseInt(ep[1]));
                    byte[] pkt = new byte[64]; new SecureRandom().nextBytes(pkt);
                    s.send(new DatagramPacket(pkt, pkt.length));
                    s.setSoTimeout(2500);
                    byte[] buf = new byte[256];
                    s.receive(new DatagramPacket(buf, buf.length));
                    res.put(ep[0] + ":" + ep[1], "有回包");
                } catch (java.net.PortUnreachableException e) {
                    res.put(ep[0] + ":" + ep[1], "拒绝(ICMP不可达)");
                } catch (java.net.SocketTimeoutException e) {
                    res.put(ep[0] + ":" + ep[1], "静默(可能可达)");
                } catch (Exception e) {
                    res.put(ep[0] + ":" + ep[1], "异常:" + e.getClass().getSimpleName());
                }
            });
            t.setDaemon(true); ts.add(t); t.start();
        }
        for (Thread t : ts) try { t.join(4000); } catch (InterruptedException ignored) {}
        long silent = res.values().stream().filter(v -> v.startsWith("静默") || v.startsWith("有回包")).count();
        long refused = res.values().stream().filter(v -> v.startsWith("拒绝")).count();
        log.log("WARP 端点UDP探活(前" + n + "个, 绑物理网络): 静默/有回包 " + silent + "，ICMP拒绝 " + refused
            + (refused == n ? "——全被拒, 疑UDP被网络/TUN吞或NAT拒" : ""));
        // 拒绝的排到队尾(不判死, 后批仍试)
        candidates.sort((a, b) -> {
            int ra = res.getOrDefault(a[0] + ":" + a[1], "").startsWith("拒绝") ? 1 : 0;
            int rb = res.getOrDefault(b[0] + ":" + b[1], "").startsWith("拒绝") ? 1 : 0;
            return Integer.compare(ra, rb);
        });
    }

    // v0.5.7 内核噪音过滤: broken pipe/连接被对端关等单连接收尾噪音不进日志(真机刷屏)
    static boolean kernelNoise(String l) {
        return l.contains("broken pipe") || l.contains("closed during request parsing")
            || l.contains("connection reset by peer") || l.contains("use of closed network connection")
            || l.contains("SOCKS TCP handle") || l.contains("SOCKS UDP handle")
            || l.contains("Martian packet") || l.contains("rate_limited.go");
    }
    Process startKernel(String bin, String epIp, String epPort, int socks) throws Exception {
        File dir = new File(ctx.getFilesDir(), "warp" + socks); dir.mkdirs();
        File cfg = new File(dir, "config.yaml");
        try (FileOutputStream fos = new FileOutputStream(cfg)) {
            fos.write(configYaml(epIp, epPort, socks).getBytes(StandardCharsets.UTF_8)); }
        Process p = new ProcessBuilder(bin, "-d", dir.getAbsolutePath(), "-f", cfg.getAbsolutePath())
            .redirectErrorStream(true).start();
        new Thread(() -> { try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream()))) {
            String l; while ((l = r.readLine()) != null)
                if (!kernelNoise(l) && !l.contains("dial chain") && !l.contains("Start initial") && !l.contains("Geodata")
                    && !l.contains("Geosite") && !l.contains("Initial configuration"))
                    log.log("WARP内核[" + epIp + ":" + epPort + "] " + l);
        } catch (Exception ignored) {} }).start();
        return p;
    }

    boolean tryOne(String bin, String epIp, String epPort, int socks, long budgetMs, int myEpoch) {
        try {
            log.log("启动 WARP 前置（端点 " + epIp + ":" + epPort + "）…");
            proc = startKernel(bin, epIp, epPort, socks);
            long deadline = System.currentTimeMillis() + budgetMs;
            while (System.currentTimeMillis() < deadline) {
                if (epoch != myEpoch) { stopProc(); return false; }
                if (!proc.isAlive()) break;
                // v0.5.6 WG严格探活: trace必须warp=on(非200兜底不算), 且间隔复核一次防1秒假就绪
                if (verifyStrict(socks, 3000)) {
                    Thread.sleep(1500);
                    if (proc.isAlive() && verifyStrict(socks, 6000)) { onReady(epIp, epPort, socks); return true; }
                    log.log("WARP端点 " + epIp + ":" + epPort + " 首次探活通但复核未通，判假就绪不采用");
                    break;
                }
                Thread.sleep(1200);
            }
            log.log("WARP 端点 " + epIp + ":" + epPort + " 未通");
            stopProc();
        } catch (Exception e) { log.log("WARP 前置启动异常：" + e); stopProc(); }
        return false;
    }

    boolean tryBatch(String bin, List<String[]> batch, long budgetMs, int myEpoch) {
        List<Process> procs = new ArrayList<>();
        StringBuilder names = new StringBuilder();
        try {
            for (int i = 0; i < batch.size(); i++) {
                int socks = SOCKS_PORT + 1 + i;
                procs.add(startKernel(bin, batch.get(i)[0], batch.get(i)[1], socks));
                names.append(i == 0 ? "" : ", ").append(batch.get(i)[0]).append(":").append(batch.get(i)[1]);
            }
            batchProcs.addAll(procs);
            log.log("WARP 并行验证 " + batch.size() + " 个端点: " + names);
            // v0.5.0 并发verify(每候选独立线程, 单次3秒): 旧串行6个x6秒吃满30秒预算只试6/60
            final long deadline = System.currentTimeMillis() + budgetMs;
            final java.util.concurrent.atomic.AtomicInteger winner =
                new java.util.concurrent.atomic.AtomicInteger(-1);
            for (int i = 0; i < batch.size(); i++) {
                final int fi = i;
                Thread t = new Thread(() -> {
                    while (System.currentTimeMillis() < deadline && winner.get() < 0 && epoch == myEpoch) {
                        if (!procs.get(fi).isAlive()) return;
                        if (verifyStrict(SOCKS_PORT + 1 + fi, 3000)) { winner.compareAndSet(-1, fi); return; } // v0.5.6 WG严格warp=on
                        try { Thread.sleep(400); } catch (InterruptedException e) { return; }
                    }
                }, "laobing-wg-probe-" + i);
                t.setDaemon(true); t.start();
            }
            while (System.currentTimeMillis() < deadline && winner.get() < 0) {
                if (epoch != myEpoch) { killAll(procs); return false; }
                boolean allDead = true;
                for (Process pr : procs) if (pr.isAlive()) { allDead = false; break; }
                if (allDead) break;
                Thread.sleep(200);
            }
            int w = winner.get();
            if (w >= 0 && epoch == myEpoch) {
                // v0.5.6 胜出后间隔复核: 真机WG曾1秒报就绪(CF出口已出)随即network
                // unreachable全灭; 复核不过=假就绪, 整批作废切MASQUE, 不许带病链式
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
                String recheck = procs.get(w).isAlive()
                    ? verifyDetail(SOCKS_PORT + 1 + w, 6000, true) : "内核已退出";
                if (recheck != null) {
                    log.log("WARP WireGuard假就绪拦截[" + batch.get(w)[0] + ":" + batch.get(w)[1]
                        + "] 首次trace通但复核未通: " + recheck + "，本批作废");
                    killAll(procs);
                    return false;
                }
                log.log("WARP WireGuard复核通过[" + batch.get(w)[0] + ":" + batch.get(w)[1]
                    + "] trace warp=on两次确认");
                proc = procs.get(w);
                for (int j = 0; j < procs.size(); j++) if (j != w) procs.get(j).destroy();
                batchProcs.removeAll(procs);
                onReady(batch.get(w)[0], batch.get(w)[1], SOCKS_PORT + 1 + w);
                return true;
            }
            log.log("WARP 本批端点未通: " + names);
        } catch (Exception e) { log.log("WARP 并行验证异常：" + e); }
        killAll(procs);
        return false;
    }
    void killAll(List<Process> procs) {
        for (Process p : procs) try { p.destroy(); } catch (Exception ignored) {}
        batchProcs.removeAll(procs);
    }
    void onReady(String epIp, String epPort, int socks) {
        ready = true; endpointIp = epIp; socksPort = socks; channel = "WireGuard";
        sp().edit().putString("last_ep_ip", epIp).putString("last_ep_port", epPort).putString("last_channel", "WireGuard").commit(); // v0.5.6 端点+成功通道记忆
        log.log("WARP 前置就绪[WireGuard]，CF 出口 " + warpExit + "，端点 " + epIp + ":" + epPort
            + "（已记住，下次优先试；家宽连接将经此链式发起）");
    }

    /** 经本地 SOCKS 查 CF trace, warp=on 才算通。 */
    boolean verify() { return verify(socksPort); }
    boolean verify(int socks) { return verify(socks, 6000); }
    boolean verify(int socks, int timeoutMs) { return verifyDetail(socks, timeoutMs) == null; }
    // v0.5.6 严格探活(WG就绪专用): trace必须明确warp=on/plus, 非200兜底不算通
    boolean verifyStrict(int socks, int timeoutMs) { return verifyDetail(socks, timeoutMs, true) == null; }
    // v0.5.1 探活带具体死因: 返回null=通, 否则写明卡在哪步(SOCKS/TLS/HTTP/trace内容)+耗时
    // 真机v0.5.0 H2全Connected但探活1-2秒快速失败, 只写"未通"无法定位, 故分段报因
    /** v0.5.3 经物理网络预解析www.cloudflare.com的IPv4并缓存(SharedPreferences)。
     *  TUN起来后健康探活若仍用域名,SOCKS ATYP=3要usque在隧道内做DNS:
     *  默认DNS含IPv6而隧道禁IPv6,真机恒lookup network unreachable,探活连失误杀重启循环。
     *  改SOCKS直连预解析IP(ATYP=1,usque零DNS),TLS SNI/Host仍www.cloudflare.com判warp=on。 */
    void preResolveTrace() {
        if (!traceIp.isEmpty()) return;
        traceIp = sp().getString("trace_ip", "");
        try {
            android.net.Network phys = physicalNetwork();
            InetAddress[] addrs = phys != null ? phys.getAllByName("www.cloudflare.com")
                                               : InetAddress.getAllByName("www.cloudflare.com");
            for (InetAddress a : addrs) if (a instanceof Inet4Address) {
                if (!a.getHostAddress().equals(traceIp)) {
                    traceIp = a.getHostAddress();
                    sp().edit().putString("trace_ip", traceIp).commit();
                    log.log("WARP探活目标预解析 www.cloudflare.com -> " + traceIp + "（物理网络，探活直连IP不经usque DNS）");
                }
                return;
            }
        } catch (Exception e) {
            if (traceIp.isEmpty()) log.log("WARP探活目标预解析失败（" + e.getClass().getSimpleName() + "），探活暂用域名");
        }
    }
    String verifyDetail(int socks, int timeoutMs) { return verifyDetail(socks, timeoutMs, false); }
    String verifyDetail(int socks, int timeoutMs, boolean strict) {
        long t0 = System.currentTimeMillis();
        String[] why = new String[1];
        if (traceIp.isEmpty()) traceIp = sp().getString("trace_ip", "");
        String target = traceIp.isEmpty() ? "www.cloudflare.com" : traceIp; // v0.5.3 IP目标优先,域名仅无缓存兜底
        Socket s = Forwarder.socksConnect(target, 443, socks, timeoutMs, why);
        if (s == null) return (why[0] != null ? why[0] : "SOCKS连接失败") + " (" + (System.currentTimeMillis()-t0) + "ms)";
        String stage = "TLS握手(www.cloudflare.com)";
        try {
            javax.net.ssl.SSLSocket ssl = (javax.net.ssl.SSLSocket) ((javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault())
                .createSocket(s, "www.cloudflare.com", 443, true);
            ssl.setSoTimeout(timeoutMs); ssl.startHandshake();
            stage = "HTTP GET /cdn-cgi/trace";
            OutputStream os = ssl.getOutputStream();
            os.write(("GET /cdn-cgi/trace HTTP/1.1\r\nHost: www.cloudflare.com\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8)); os.flush();
            StringBuilder sb = new StringBuilder(); byte[] buf = new byte[2048]; int r;
            InputStream in = ssl.getInputStream();
            while ((r = in.read(buf)) > 0) sb.append(new String(buf, 0, r, StandardCharsets.UTF_8));
            ssl.close();
            String body = sb.toString();
            if (body.contains("warp=on") || body.contains("warp=plus")) {
                for (String l : body.split("\n")) if (l.startsWith("ip=")) warpExit = l.substring(3).trim();
                return null;
            }
            String status = body.split("\n", 2)[0].trim();
            // v0.5.2 兜底: trace非200但SOCKS+TLS通且有HTTP响应=隧道数据面活, warp状态未知也算可用不误杀
            if (!strict && !status.contains(" 200") && status.startsWith("HTTP/")) { // v0.5.6 严格模式不走此兜底
                warpExit = "未知(trace " + status + ")";
                log.log("WARP探活兜底通过: trace非200[" + status + "]但SOCKS+TLS通且有HTTP响应，隧道可用（warp状态未知）");
                return null;
            }
            StringBuilder sum = new StringBuilder();
            for (String l : body.split("\n")) {
                String t = l.trim();
                if (t.startsWith("warp=") || t.startsWith("ip=") || t.startsWith("loc=") || t.startsWith("colo="))
                    sum.append(sum.length() == 0 ? "" : " ").append(t);
            }
            String detail = sum.length() > 0 ? sum.toString()
                : body.replaceAll("\\s+", " ").substring(0, Math.min(120, body.replaceAll("\\s+", " ").length()));
            return "trace未报warp=on [" + status + "] " + detail + " (" + (System.currentTimeMillis()-t0) + "ms)";
        } catch (Exception e) {
            try { s.close(); } catch (Exception ignored) {}
            String m = e.getMessage();
            return stage + "失败: " + e.getClass().getSimpleName()
                + (m != null ? " " + (m.length() > 100 ? m.substring(0, 100) : m) : "")
                + " (" + (System.currentTimeMillis()-t0) + "ms)";
        }
    }

    /** SOCKS5 CONNECT 到目标 (实现见 Forwarder.socksConnect, 回复按 ATYP 精确解析)。 */
    Socket socksConnect(String host, int port, int timeoutMs) {
        return Forwarder.socksConnect(host, port, socksPort, timeoutMs);
    }

    /** v0.5.4 经本地SOCKS只拨号目标(不做TLS/HTTP), 通=隧道数据面能建新流。 */
    boolean socksDialOk(String host, int port, int timeoutMs) {
        String[] why = new String[1];
        Socket s = Forwarder.socksConnect(host, port, socksPort, timeoutMs, why);
        if (s == null) return false;
        try { s.close(); } catch (Exception ignored) {}
        return true;
    }

    /** v0.3.6 MASQUE健康监控: 每15秒经SOCKS探CF trace(IP直连免DNS), 连失2次判定隧道死,
     *  同参数重启usque(同端点/同通道), 重启后回调界面触发家宽重连。WG通道不走此路(mihomo自愈)。 */
    void startHealth() {
        if (healthOn) return; healthOn = true;
        healthThread = new Thread(() -> {
            int fails = 0;
            while (healthOn) {
                try { Thread.sleep(15000); } catch (InterruptedException e) { return; }
                if (!healthOn || !ready || lastCmd == null) continue;
                boolean procAlive = proc != null && proc.isAlive();
                String healthWhy = !procAlive ? "usque进程不在" : verifyDetail(socksPort, 6000);
                if (healthWhy != null) {
                    // v0.5.4 区分真死 vs 探活路径问题: trace失败再经SOCKS拨第二目标1.1.1.1:443,
                    // 拨得通=隧道数据面活(trace目标/路径问题), 不计数不重启掐链式;
                    // 两目标都拨不通但进程活+本地SOCKS口在听=疑探活路径被TUN捕获或隧道数据面死,
                    // 阈值放宽到连失4次才重启(真机v0.5.3连失2次重启循环掐断链式连接)。
                    if (procAlive && socksDialOk("1.1.1.1", 443, 6000)) {
                        log.log("MASQUE健康探活trace失败但第二目标1.1.1.1:443经SOCKS拨通, 隧道活(探活目标路径问题), 不重启: " + healthWhy);
                        fails = 0; continue;
                    }
                    int limit = procAlive ? 4 : 2;
                    if (++fails < limit) { log.log("MASQUE健康探活失败 x" + fails + "/" + limit + ": " + healthWhy
                        + (procAlive ? "（进程活+本地SOCKS在听, 疑探活路径被TUN捕获/隧道数据面死, 放宽阈值不盲目重启）" : "")
                        + "（15秒后再探）"); continue; }
                    fails = 0;
                    log.log("MASQUE隧道判定已死（连失" + limit + "次, 双目标均不通），同参数重启usque[" + channel + " 端点 " + endpointIp + "]…");
                    restartMasque();
                } else if (fails > 0) { fails = 0; log.log("MASQUE健康探活恢复，CF出口 " + warpExit); }
            }
        }, "laobing-warp-health");
        healthThread.setDaemon(true); healthThread.start();
        log.log("MASQUE健康监控已启动（每15秒探活，双目标区分真死/探活路径问题，连失4次才重启usque）");
    }
    void restartMasque() {
        try {
            if (proc != null) { try { proc.destroy(); } catch (Exception ignored) {} }
            Process p = new ProcessBuilder(lastCmd).directory(lastDir).redirectErrorStream(true).start();
            proc = p;
            final String ep = endpointIp;
            new Thread(() -> { try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()))) {
                String l; while ((l = r.readLine()) != null)
                    if (!kernelNoise(l))
                        log.log("MASQUE内核[" + ep + "] " + l);
            } catch (Exception ignored) {} }).start();
            long deadline = System.currentTimeMillis() + 30000;
            while (System.currentTimeMillis() < deadline) {
                if (!healthOn) return;
                if (p.isAlive() && verify(socksPort)) {
                    ready = true;
                    log.log("MASQUE重启成功[" + channel + "]，CF出口 " + warpExit + "，触发家宽重连");
                    Runnable cb = onRestarted; if (cb != null) cb.run();
                    return;
                }
                Thread.sleep(1000);
            }
            ready = false;
            log.log("MASQUE重启30秒仍未通，健康监控继续探活重试");
        } catch (Exception e) { log.log("MASQUE重启异常：" + e); }
    }
    void stopProc() {
        ready = false;
        if (proc != null) { try { proc.destroy(); } catch (Exception ignored) {} proc = null; }
        synchronized (batchProcs) { for (Process p : batchProcs) try { p.destroy(); } catch (Exception ignored) {} batchProcs.clear(); }
    }
    /** 手动断开/回退直连: epoch递增作废在途与排队的ensure, 停内核, 不许后台重启。 */
    void stop() {
        epoch++;
        healthOn = false;
        if (healthThread != null) healthThread.interrupt();
        stopProc();
    }
}
