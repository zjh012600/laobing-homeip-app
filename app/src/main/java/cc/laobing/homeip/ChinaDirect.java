package cc.laobing.homeip;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.VpnService;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * v0.6.5 国内直连分流（默认开，与 Windows 版同口径）:
 * - 服务器配对模式: mihomo 在数据面(TUN->hev->SOCKS->mihomo), 规则
 *   GEOSITE,cn,DIRECT + GEOIP,CN,DIRECT,no-resolve + MATCH,PROXY, 规则库随包
 *   (assets/geoip.metadb + geosite.dat, 与 Windows kernels 同一份文件),
 *   首次连接落盘到 filesDir/server/, mihomo geo-auto-update 每168小时自更新。
 * - 免费连接模式: OpenVPN 直占 TUN, mihomo/usque 只是 OpenVPN 连接本身的
 *   前置转发, 不在用户流量数据面, 域名级 GEOSITE 分流做不到(不假装);
 *   改 IP 层路由排除: CN 网段(assets/cn_routes.txt, 由 geoip.metadb 提取
 *   4612 段)不进 TUN, 直走本地网络。DNS 仍经隧道(8.8.8.8/1.1.1.1 非 CN),
 *   CN 域名解析出的 CN IP 直连, 解析到境外 CDN IP 的走隧道。
 *   Android 13+(API33) 用 Builder.excludeRoute 排除; 更低版本用补集路由
 *   (约 9427 条), establish 失败由调用方降级全隧道并明说。
 * - 关开关: 两模式都恢复全代理(服务器 MATCH,PROXY / 免费全隧道)。
 */
class ChinaDirect {
    static final String PREF = "laobing";
    static final String KEY = "china_direct";

    static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY, true);
    }
    static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply();
    }

    // ---- 服务器模式: 规则库落盘 ----
    /** 把随包 geoip.metadb/geosite.dat 落盘到 mihomo 工作目录。
     *  以 App 版本号作标记: 同版本已落盘不重拷(保留 geo-auto-update 更新的库),
     *  升级 App 后用新随包库覆盖。返回 null=就绪, 否则失败原因(调用方须降级明说)。 */
    static String ensureGeoFiles(Context ctx, File dir) {
        try {
            dir.mkdirs();
            String ver = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
            File marker = new File(dir, "geo.version");
            File metadb = new File(dir, "geoip.metadb");
            File geosite = new File(dir, "geosite.dat");
            if (metadb.length() > 100000 && geosite.length() > 100000 && marker.exists()) {
                String cur = new String(java.nio.file.Files.readAllBytes(marker.toPath()),
                        StandardCharsets.UTF_8).trim();
                if (cur.equals(ver)) return null; // 已落盘(可能是自动更新后的新版), 不覆盖
            }
            copyAsset(ctx, "geoip.metadb", metadb);
            copyAsset(ctx, "geosite.dat", geosite);
            try (FileOutputStream fos = new FileOutputStream(marker)) {
                fos.write(String.valueOf(ver).getBytes(StandardCharsets.UTF_8));
            }
            if (metadb.length() < 100000 || geosite.length() < 100000)
                return "规则库落盘后大小异常 metadb=" + metadb.length() + " geosite=" + geosite.length();
            return null;
        } catch (Throwable t) {
            return "规则库落盘失败: " + t;
        }
    }
    static void copyAsset(Context ctx, String name, File dst) throws Exception {
        File tmp = new File(dst.getParentFile(), name + ".tmp");
        try (InputStream in = ctx.getAssets().open(name);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536]; int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
        }
        if (!tmp.renameTo(dst)) { // 跨文件系统等极端情况兜底
            java.nio.file.Files.copy(tmp.toPath(), dst.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            tmp.delete();
        }
    }
    /** 规则库不可用时剥掉 GEOSITE/GEOIP 规则行降级全代理, 不让内核因缺库起不来。 */
    static String stripGeoRules(String config) {
        StringBuilder sb = new StringBuilder();
        boolean inPolicy = false; // nameserver-policy的geosite:cn同样依赖规则库, 一并剥
        for (String l : config.split("\n")) {
            String t = l.trim();
            if (t.startsWith("- GEOSITE,") || t.startsWith("- GEOIP,")) continue;
            if (t.equals("nameserver-policy:")) { inPolicy = true; continue; }
            if (inPolicy) {
                if (t.startsWith("'geosite:") || t.startsWith("- '223.")) continue;
                inPolicy = false;
            }
            sb.append(l).append("\n");
        }
        return sb.toString();
    }

    // ---- 免费模式: CN 网段路由排除 ----
    static volatile List<long[]> cnCache; // 每条 {network, prefix}
    static List<long[]> cnRoutes(Context ctx) {
        if (cnCache != null) return cnCache;
        List<long[]> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                ctx.getAssets().open("cn_routes.txt"), StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) {
                l = l.trim();
                if (l.isEmpty() || l.startsWith("#")) continue;
                long[] c = parseCidr(l);
                if (c != null) out.add(c);
            }
        } catch (Throwable ignored) {}
        cnCache = out;
        return out;
    }
    static long[] parseCidr(String s) {
        try {
            int slash = s.indexOf('/');
            long ip = OvpnService.ipToLong(slash > 0 ? s.substring(0, slash) : s);
            int prefix = slash > 0 ? Integer.parseInt(s.substring(slash + 1)) : 32;
            if (prefix < 0 || prefix > 32) return null;
            long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
            return new long[]{ip & mask, prefix};
        } catch (Exception e) { return null; }
    }
    static boolean inCn(List<long[]> cn, long ip) {
        for (long[] c : cn) {
            long size = 1L << (32 - (int) c[1]);
            if (ip >= c[0] && ip < c[0] + size) return true;
        }
        return false;
    }
    /** 路由段 [ip,prefix] 是否与任一CN段重叠(推送宽路由防拽回国内流量)。 */
    static boolean overlapsCn(List<long[]> cn, long ip, int prefix) {
        long size = 1L << (32 - prefix);
        long end = ip + size - 1;
        for (long[] c : cn) {
            long cEnd = c[0] + (1L << (32 - (int) c[1])) - 1;
            if (ip <= cEnd && c[0] <= end) return true;
        }
        return false;
    }

    /** 补集路由: 0.0.0.0/0 挖掉 excludedRanges(CIDR 列表)后剩下的 CIDR 集合。
     *  区间扫描 + 间隙汇总成最少 CIDR, 纯函数桌面可验。 */
    static List<long[]> complementCidrs(List<long[]> excludedRanges) {
        List<long[]> intervals = new ArrayList<>();
        for (long[] c : excludedRanges) {
            long size = 1L << (32 - (int) c[1]);
            intervals.add(new long[]{c[0], c[0] + size - 1});
        }
        intervals.sort(Comparator.comparingLong(a -> a[0]));
        List<long[]> out = new ArrayList<>();
        long cur = 0;
        for (long[] iv : intervals) {
            if (iv[0] > cur) summarizeRange(cur, iv[0] - 1, out);
            if (iv[1] + 1 > cur) cur = iv[1] + 1;
        }
        if (cur < (1L << 32)) summarizeRange(cur, (1L << 32) - 1, out);
        return out;
    }
    static void summarizeRange(long start, long end, List<long[]> out) {
        long a = start;
        while (a <= end) {
            int maxPrefix = a == 0 ? 0 : 32 - Long.numberOfTrailingZeros(a);
            long remaining = end - a + 1;
            int prefix = maxPrefix;
            while ((1L << (32 - prefix)) > remaining) prefix++;
            out.add(new long[]{a, prefix});
            a += 1L << (32 - prefix);
        }
    }

    /** 给 TUN Builder 加默认路由: CN 段 + endpointIps(/32) 不进 TUN, 其余全进。
     *  返回人话说明(日志用)。API33+ 走 excludeRoute, 低版本走补集路由。 */
    static String addRoutesChinaDirect(VpnService.Builder b, Context ctx, List<Long> endpointIps) {
        List<long[]> cn = cnRoutes(ctx);
        if (cn.isEmpty()) throw new IllegalStateException("cn_routes.txt 为空/读不到");
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            b.addRoute("0.0.0.0", 0);
            for (long[] c : cn) excludeRoute33(b, c[0], (int) c[1]);
            for (long ip : endpointIps) excludeRoute33(b, ip, 32);
            return "国内直连[IP层路由排除]: TUN默认路由排除 CN " + cn.size()
                    + " 段 + WARP端点 " + endpointIps.size() + " 个/32 (Android13+ excludeRoute)";
        }
        List<long[]> excluded = new ArrayList<>(cn);
        for (long ip : endpointIps) excluded.add(new long[]{ip, 32});
        List<long[]> routes = complementCidrs(excluded);
        for (long[] r : routes) b.addRoute(OvpnService.longToIp(r[0]), (int) r[1]);
        return "国内直连[IP层路由排除]: 补集路由 " + routes.size() + " 条"
                + " (排除 CN " + cn.size() + " 段 + WARP端点 " + endpointIps.size() + " 个/32, 低版本无excludeRoute)";
    }
    // 独立方法隔离 API33 类引用, 低版本不加载
    static void excludeRoute33(VpnService.Builder b, long ip, int prefix) {
        try {
            b.excludeRoute(new android.net.IpPrefix(
                    java.net.InetAddress.getByName(OvpnService.longToIp(ip)), prefix));
        } catch (Exception e) { throw new IllegalStateException("excludeRoute失败 " + OvpnService.longToIp(ip) + "/" + prefix, e); }
    }
}
