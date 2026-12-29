package cc.laobing.homeip;

import android.util.Base64;
import org.json.JSONObject;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * v0.4.0 服务器配对: 解析家宽版订阅(base64六协议链接 / Clash YAML / 单条链接),
 * 生成 Mihomo 配置。内核复用已内嵌的 libmihomo.so(与WARP前置同一内核):
 * 测速用无TUN实例+external-controller delay API实测协议延迟;
 * 连接用TUN实例, VpnService的TUN fd经config tun.file-descriptor传给子进程。
 * 桌面已验(春川claude-relay订阅): 解析5节点, VLESS出口175.192.186.64(KR住宅),
 * Hy2直连出口为服务器IP(设计如此)。
 */
class Server {
    static class SubNode {
        String name, proto, server; int port;
        String yamlBlock; // mihomo proxies 下一条的完整YAML(不含首行"- ")
        long latency = -1; String delayErr = "";
        // v0.6.5 口径统一: latency恒为「到服务器」延迟(六协议同口径主显),
        // TCP协议=TCP连接RTT; UDP协议(Hy2/TUIC)=QUIC版本协商探测RTT,
        // 测不到时TCP端口可达兜底(latencyKind标「到服务器·TCP兜底」)。
        // delay API整圈只进handshakeMs另标, 不再冒充主显延迟误导快慢。
        String latencyKind = "到服务器";
        // v0.4.9 一键连接: 握手整圈(delay API)落字段, TCP/UDP同口径可比;
        // tested=本轮测速已出结果, 握手不通标灰「当前网络不通」仍可手动点
        long handshakeMs = -1; String handshakeErr = ""; boolean tested = false;
        boolean cloned = false; // v0.6.9 内测 克隆改优选节点, 更新订阅保留
        boolean isUdp() { String p = proto == null ? "" : proto.toLowerCase(Locale.US);
            return p.contains("hysteria") || p.contains("hy2") || p.contains("tuic"); }
        boolean unreachable() { return tested && handshakeMs < 0; }
        /** v0.6.5 直出判定: 面板节点名 云上老兵-{协议}-{直连极速|家宽}
         *  (Hy2默认直连=出口服务器机房IP, 其余默认家宽, 面板可逐协议切换,
         *  切换后名字跟着变)。名字带「直连」=直出, 带「家宽」=家宽;
         *  无标记(外来订阅)时 Hy2 按面板默认判直出, 其余不判。 */
        boolean directExit() {
            String nm = name == null ? "" : name;
            if (nm.contains("直连")) return true;
            if (nm.contains("家宽")) return false;
            // v0.6.7 导入机场节点无标记不判直出(机场Hy2出口多为落地IP, 标红误导);
            // 只有自家面板命名(云上老兵-*)无标记时才按默认判
            if (!nm.startsWith("云上老兵")) return false;
            String p = proto == null ? "" : proto.toLowerCase(Locale.US);
            return p.contains("hysteria") || p.contains("hy2") || p.contains("httpupgrade");
        }
        String label() {
            String lat = latency >= 0 ? latency + "ms" : (delayErr.isEmpty() ? "未测" : "未测到");
            // v0.6.5 主显到服务器延迟(同口径), 整圈另标; UDP不再只显整圈显得慢
            String hs = !tested ? "" : handshakeMs < 0 ? " · 握手不通"
                : " · 握手整圈 " + handshakeMs + "ms";
            return name + "\n" + proto + " · " + server + ":" + port + " · 延迟(" + latencyKind + ") " + lat + hs
                + (directExit() ? "\n🟡 出口是服务器IP，不是家宽（直连极速，机房IP）" : "");
        }
    }

    /** v0.4.9 一键连接排序: 只留握手整圈通的, 按整圈快慢排(同口径可比);
     *  整圈相同再比显示延迟(TCP到服务器/UDP整圈), 未测延迟排后; 稳定排序保原序。 */
    static List<SubNode> rankCandidates(List<SubNode> nodes) {
        List<SubNode> out = new ArrayList<>();
        for (SubNode n : nodes) if (n.handshakeMs >= 0) out.add(n);
        out.sort((a, b) -> {
            int c = Long.compare(a.handshakeMs, b.handshakeMs);
            if (c != 0) return c;
            long la = a.latency >= 0 ? a.latency : Long.MAX_VALUE;
            long lb = b.latency >= 0 ? b.latency : Long.MAX_VALUE;
            return Long.compare(la, lb);
        });
        return out;
    }
    /** v0.6.7 按延时排序(与Windows同口径): 握手通按到服务器延时升序,
     *  未测中间, 不通沉底; 稳定排序保原序。 */
    static void sortByLatency(List<SubNode> nodes) {
        nodes.sort((a, b) -> {
            int ra = a.handshakeMs >= 0 ? 0 : a.tested ? 2 : 1;
            int rb = b.handshakeMs >= 0 ? 0 : b.tested ? 2 : 1;
            if (ra != rb) return Integer.compare(ra, rb);
            long la = a.latency >= 0 ? a.latency : Long.MAX_VALUE;
            long lb = b.latency >= 0 ? b.latency : Long.MAX_VALUE;
            if (la != lb) return Long.compare(la, lb);
            long ha = a.handshakeMs >= 0 ? a.handshakeMs : Long.MAX_VALUE;
            long hb = b.handshakeMs >= 0 ? b.handshakeMs : Long.MAX_VALUE;
            return Long.compare(ha, hb);
        });
    }
    /** v0.6.12 按名称排序: 自然序(数字段按数值, lb2 在 lb10 前), 稳定排序保原序。 */
    static int naturalCompare(String a, String b) {
        String x = a == null ? "" : a, y = b == null ? "" : b;
        int i = 0, j = 0;
        while (i < x.length() && j < y.length()) {
            char cx = x.charAt(i), cy = y.charAt(j);
            boolean dx = cx >= '0' && cx <= '9', dy = cy >= '0' && cy <= '9';
            if (dx && dy) {
                int si = i, sj = j;
                while (i < x.length() && x.charAt(i) >= '0' && x.charAt(i) <= '9') i++;
                while (j < y.length() && y.charAt(j) >= '0' && y.charAt(j) <= '9') j++;
                String sx = x.substring(si, i).replaceFirst("^0+(?=\\d)", "");
                String sy = y.substring(sj, j).replaceFirst("^0+(?=\\d)", "");
                if (sx.length() != sy.length()) return Integer.compare(sx.length(), sy.length());
                int c = sx.compareTo(sy);
                if (c != 0) return c;
                continue;
            }
            if (cx != cy) return Character.compare(cx, cy);
            i++; j++;
        }
        return Integer.compare(x.length() - i, y.length() - j);
    }
    static void sortByName(List<SubNode> nodes) {
        nodes.sort((a, b) -> naturalCompare(a.name, b.name));
    }
    /** v0.6.5 QUIC版本协商探测包: Initial长包头+不支持的版本(0x12345678)+
     *  填充到1200字节(RFC9000: 客户端Initial须>=1200, 服务器对不支持版本
     *  应回Version Negotiation)。回包RTT=到服务器UDP延迟, 与TCP协议的
     *  TCP连接RTT同口径。裸Initial(支持版本)服务器多静默丢弃, 故用VN探测。
     *  服务器栈不回VN时调用方走TCP端口可达兜底并标注口径, 不假装测到。 */
    static byte[] quicVnProbePacket(java.util.Random rnd) {
        byte[] pkt = new byte[1200];
        pkt[0] = (byte) 0xC0; // 长包头+固定位+Initial类型
        pkt[1] = 0x12; pkt[2] = 0x34; pkt[3] = 0x56; pkt[4] = 0x78; // 不支持的版本
        pkt[5] = 8; // DCID长度
        for (int i = 0; i < 8; i++) pkt[6 + i] = (byte) rnd.nextInt(256);
        pkt[14] = 8; // SCID长度
        for (int i = 0; i < 8; i++) pkt[15 + i] = (byte) rnd.nextInt(256);
        pkt[23] = 0; // Token长度(varint)=0
        int payloadLen = 1200 - 26; // Length字段之后: 包号1字节+填充
        pkt[24] = (byte) (0x40 | (payloadLen >> 8)); // Length varint(2字节编码)
        pkt[25] = (byte) (payloadLen & 0xFF);
        pkt[26] = 0; // 包号
        return pkt; // 其余零填充
    }
    /** 是否QUIC Version Negotiation回包: 长包头+版本字段为0。 */
    static boolean isQuicVersionNegotiation(byte[] buf, int len) {
        return buf != null && len >= 7 && (buf[0] & 0x80) != 0
                && buf[1] == 0 && buf[2] == 0 && buf[3] == 0 && buf[4] == 0;
    }

    /** v0.4.9 测速不通的人话原因(日志/全失败汇总用)。 */
    static String failReason(SubNode n) {
        if (n.handshakeErr != null && !n.handshakeErr.isEmpty()) return n.handshakeErr;
        if (n.delayErr != null && !n.delayErr.isEmpty()) return n.delayErr;
        return "握手不通";
    }

    static String q(String s) { // YAML单引号转义
        return "'" + String.valueOf(s).replace("'", "''") + "'";
    }
    static Map<String, String> query(String qs) {
        Map<String, String> m = new HashMap<>();
        if (qs == null) return m;
        for (String kv : qs.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) try { m.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), "UTF-8")); }
            catch (Exception ignored) {}
        }
        return m;
    }
    static String dec(String s) {
        try { return URLDecoder.decode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return s == null ? "" : s; }
    }

    /** 入口: 订阅原文 -> 节点列表。兼容 base64订阅 / 明文链接 / Clash YAML。 */
    static List<SubNode> parseSubscription(String text) {
        List<SubNode> out = new ArrayList<>();
        if (text == null) return out;
        String t = text.trim();
        if (t.contains("proxies:")) { out.addAll(parseClash(t)); if (!out.isEmpty()) return dedupeNames(out); }
        String body = t;
        if (!t.contains("://")) { // base64订阅
            try { body = new String(Base64.decode(t.replaceAll("\\s", ""), Base64.DEFAULT), StandardCharsets.UTF_8); }
            catch (Exception ignored) {}
        }
        for (String line : body.split("\n")) {
            line = line.trim();
            if (!line.contains("://")) continue;
            SubNode n = parseLink(line);
            if (n != null) out.add(n);
        }
        return dedupeNames(out);
    }
    /** v0.6.7 机场订阅常有重名节点, mihomo重名会让delay API串台: 重名加序号,
     *  yamlBlock里的name行同步改。 */
    static List<SubNode> dedupeNames(List<SubNode> in) {
        java.util.Map<String,Integer> seen = new HashMap<>();
        for (SubNode n : in) {
            String base = n.name == null || n.name.isEmpty() ? n.proto : n.name;
            int c = seen.getOrDefault(base, 0) + 1; seen.put(base, c);
            if (c > 1) { String nn = base + " #" + c;
                if (n.yamlBlock != null) n.yamlBlock = n.yamlBlock.replaceFirst("(?m)^name:.*$", "name: " + q(nn));
                n.name = nn; }
        }
        return in;
    }

    /** v0.6.9 内测 克隆改优选: 只对能套 Cloudflare 的 VMess-WS 与
     *  VLESS HTTPUpgrade 显示。复制节点, 只改入口地址(lb1–lb8/手填)、
     *  Host/SNI(用户自己的橙云域名)、端口(VMess 2086/HTTPUpgrade 2087);
     *  UUID、路径等凭据原样保留。优选只换入口, 出口仍是源站。 */
    static final String[] PREFERRED_HOSTS = {
        "lb1.nishuonishuo.ccwu.cc", "lb2.nishuonishuo.ccwu.cc",
        "lb3.nishuonishuo.ccwu.cc", "lb4.nishuonishuo.ccwu.cc",
        "lb5.nishuonishuo.ccwu.cc", "lb6.nishuonishuo.ccwu.cc",
        "lb7.nishuonishuo.ccwu.cc", "lb8.nishuonishuo.ccwu.cc" };
    /** v0.6.11-beta 克隆弹窗入口预选(Spinner下标, 末位=PREFERRED_HOSTS.length
     *  即「手填…」): 源地址是 lb1–lb8 就预选那一条; 源是手填克隆(非 lb)
     *  预选手填; 普通直连源(非克隆、地址非 lb)默认 lb1。 */
    static int clonePreselectIndex(SubNode src) {
        if (src == null) return 0;
        String addr = normalizeDomain(src.server);
        for (int i = 0; i < PREFERRED_HOSTS.length; i++)
            if (PREFERRED_HOSTS[i].equals(addr)) return i;
        if (src.cloned && validHost(addr)) return PREFERRED_HOSTS.length;
        return 0;
    }
    /** 预选手填时要带出的原入口地址, 其余情况为空。 */
    static String clonePreselectCustom(SubNode src) {
        return clonePreselectIndex(src) == PREFERRED_HOSTS.length
            ? normalizeDomain(src.server) : "";
    }
    /** v0.6.11-beta 删除节点: 订阅自带节点本机隐藏的稳定标识
     *  (名称+协议+地址+端口)。更新订阅后同标识节点不复活;
     *  面板改名/换地址后标识变了, 旧墓碑可在恢复入口清掉。 */
    static String nodeKey(SubNode n) {
        if (n == null) return "";
        String server = n.server == null ? "" : n.server.trim().toLowerCase(Locale.US);
        while (server.endsWith(".")) server = server.substring(0, server.length() - 1);
        return (n.name == null ? "" : n.name.trim()) + "\n"
            + (n.proto == null ? "" : n.proto.trim().toLowerCase(Locale.US)) + "\n"
            + server + "\n" + n.port;
    }
    /** 墓碑列表编码成一个字符串存组里(随 servers_v2 持久化, 重启不丢)。 */
    static String encodeHiddenKeys(List<String> keys) {
        List<String> out = new ArrayList<>();
        if (keys != null) for (String k : keys)
            if (k != null && !k.isEmpty() && !out.contains(k)) out.add(k);
        return String.join("\u0002", out);
    }
    static List<String> decodeHiddenKeys(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || s.isEmpty()) return out;
        for (String k : s.split("\u0002", -1))
            if (!k.isEmpty() && !out.contains(k)) out.add(k);
        return out;
    }
    static List<String> addHiddenKey(List<String> keys, SubNode n) {
        List<String> out = decodeHiddenKeys(encodeHiddenKeys(keys));
        String k = nodeKey(n);
        if (!k.isEmpty() && !out.contains(k)) out.add(k);
        return out;
    }
    /** 订阅节点过滤掉本机已删除(墓碑)的, 其余原序保留。克隆行不走这里。 */
    static List<SubNode> visibleNodes(List<SubNode> nodes, List<String> hiddenKeys) {
        List<SubNode> out = new ArrayList<>();
        if (nodes == null) return out;
        java.util.Set<String> hidden = new HashSet<>(
            hiddenKeys == null ? Collections.emptyList() : hiddenKeys);
        for (SubNode n : nodes) if (!hidden.contains(nodeKey(n))) out.add(n);
        return out;
    }
    /** 显示列表 = 可见订阅节点 + 克隆行(克隆与订阅重名时跳过克隆, 防串台)。 */
    static List<SubNode> mergeClones(List<SubNode> visible, List<SubNode> clones) {
        List<SubNode> out = new ArrayList<>(visible == null ? Collections.emptyList() : visible);
        if (clones == null) return out;
        java.util.Set<String> taken = new HashSet<>();
        for (SubNode n : out) taken.add(n.name);
        for (SubNode c : clones) if (c != null && !taken.contains(c.name)) out.add(c);
        return out;
    }
    /** 恢复列表里一条墓碑的人话标签: 名称 · 协议 · 地址:端口。 */
    static String hiddenLabel(String key) {
        if (key == null) return "";
        String[] p = key.split("\n", -1);
        if (p.length < 4) return key.replace("\n", " · ");
        return p[0] + " · " + p[1] + " · " + p[2] + ":" + p[3];
    }
    /** 删除拦截: 正在连接/已连接的节点不许删(先断开), 测速/一键进行中
     *  不许删(候选队列已取快照, 删了还会测到/连上)。空串=可删。 */
    static String deleteBlockedReason(SubNode n, SubNode current, boolean busy) {
        if (n == null) return "这个节点已经不在列表里了";
        if (current != null && (n == current || nodeKey(n).equals(nodeKey(current))))
            return "这个节点正在连接中，先断开再删除";
        if (busy) return "正在测速/一键连接，等它跑完或先断开再删除";
        return "";
    }
    static boolean canClonePreferred(SubNode n) {
        if (n == null || n.yamlBlock == null) return false;
        String p = n.proto == null ? "" : n.proto.toLowerCase(Locale.US);
        if (p.contains("httpupgrade")) return true;
        return p.contains("vmess") && n.yamlBlock.contains("ws-opts");
    }
    static String yamlHost(SubNode n) { // 现有 Host 预填弹窗
        if (n == null || n.yamlBlock == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(?m)^\\s+Host:\\s*'?([^'\\n]+)'?\\s*$").matcher(n.yamlBlock);
        return m.find() ? m.group(1).trim() : "";
    }
    static boolean validHost(String s) {
        return s != null && s.matches("[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)+");
    }
    /** v0.6.10 橙云域名归一: 容忍粘贴带 https://、路径、端口、末尾点。 */
    static String normalizeDomain(String s) {
        if (s == null) return "";
        String t = s.trim().toLowerCase(Locale.US).replaceFirst("^https?://", "");
        int cut = t.length();
        for (char ch : new char[]{'/', ':', '?', '#', ' ', '\t', '\n'}) {
            int i = t.indexOf(ch); if (i >= 0 && i < cut) cut = i; }
        t = t.substring(0, cut);
        while (t.endsWith(".")) t = t.substring(0, t.length() - 1);
        return t;
    }
    /** v0.6.10 预填优先级: 源节点自带 > 本机记住 > 空(都先归一+校验)。 */
    static String prefillDomain(String nodeDomain, String remembered) {
        String n = normalizeDomain(nodeDomain);
        if (validHost(n)) return n;
        String r = normalizeDomain(remembered);
        return validHost(r) ? r : "";
    }
    /** v0.6.10 日志打码: 只露首字母与后缀, 如 c***.example.com。 */
    static String maskDomain(String s) {
        String t = normalizeDomain(s);
        if (t.isEmpty()) return "(空)";
        int dot = t.indexOf('.');
        if (dot <= 0) return t.charAt(0) + "***";
        return t.charAt(0) + "***" + t.substring(dot);
    }
    /** v0.6.10 记住键: 按组标识(种类+订阅链接, 无链接用节点原文)哈希,
     *  键里不出现订阅链接原文; 改组名/更新订阅不换键, 换组必换键。 */
    static String cfDomainKey(String kind, String url, String raw) {
        String id = (kind == null ? "pair" : kind) + "|"
            + (url != null && !url.trim().isEmpty() ? url.trim() : "raw:" + (raw == null ? "" : raw.trim()));
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                .digest(id.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("cf_domain_");
            for (int i = 0; i < 8; i++) sb.append(String.format(Locale.US, "%02x", h[i]));
            return sb.toString();
        } catch (Exception e) { return "cf_domain_" + Integer.toHexString(id.hashCode()); }
    }
    /** v0.6.10 是否要写回面板: 只有自家配对组; 域名变了或上次没写成都要写。 */
    static boolean shouldWriteBack(String kind, String prevDomain, String newDomain, boolean synced) {
        if ("import".equals(kind)) return false;
        String nd = normalizeDomain(newDomain);
        if (!validHost(nd)) return false;
        return !nd.equals(normalizeDomain(prevDomain)) || !synced;
    }
    static int clonePort(SubNode src) {
        return src != null && src.proto != null
            && src.proto.toLowerCase(Locale.US).contains("httpupgrade") ? 2087 : 2086;
    }
    /** v0.6.10 一键生成去重: 同源节点名+同入口+同端口+同协议+同橙云域名
     *  的克隆已在列表里就算已有(含单条克隆时加的 (2) 后缀)。 */
    static boolean cloneAlreadyExists(List<SubNode> existing, SubNode src, String address, String domain) {
        if (existing == null || src == null) return false;
        String addr = normalizeDomain(address), dom = normalizeDomain(domain);
        String base = src.name + " · 优选 " + addr.split("\\.")[0];
        for (SubNode n : existing) {
            if (n == null || !n.cloned) continue;
            if (!addr.equalsIgnoreCase(n.server == null ? "" : n.server)) continue;
            if (n.port != clonePort(src)) continue;
            if (n.proto == null || src.proto == null || !n.proto.equalsIgnoreCase(src.proto)) continue;
            if (!dom.equals(normalizeDomain(yamlHost(n)))) continue;
            if (n.name != null && (n.name.equals(base) || n.name.startsWith(base + " ("))) return true;
        }
        return false;
    }
    /** v0.6.10 一键生成还缺哪几个入口(lb1–lb8 顺序, 已有跳过)。 */
    static List<String> missingPreferredAddresses(List<SubNode> existing, SubNode src, String domain) {
        List<String> out = new ArrayList<>();
        for (String a : PREFERRED_HOSTS)
            if (!cloneAlreadyExists(existing, src, a, domain)) out.add(a);
        return out;
    }
    /** 克隆; 失败返回 null 并把原因写进 errOut[0]。 */
    static SubNode clonePreferred(SubNode src, String address, String host, String[] errOut) {
        if (!canClonePreferred(src)) { errOut[0] = "这个节点套不了 Cloudflare，只有 VMess 和 VLESS HTTPUpgrade 能克隆改优选"; return null; }
        address = normalizeDomain(address);
        host = normalizeDomain(host);
        if (!validHost(address)) { errOut[0] = "入口地址不对，选 lb1–lb8 或手填一个域名"; return null; }
        if (!validHost(host)) { errOut[0] = "橙云域名不对，填你自己在 Cloudflare 开了橙色云朵的那个域名"; return null; }
        boolean hu = src.proto.toLowerCase(Locale.US).contains("httpupgrade");
        int port = hu ? 2087 : 2086;
        String shortName = address.split("\\.")[0];
        String name = src.name + " · 优选 " + shortName;
        String y = src.yamlBlock;
        y = y.replaceFirst("(?m)^name:.*$", "name: " + q(name));
        y = y.replaceFirst("(?m)^server:.*$", "server: " + q(address));
        y = y.replaceFirst("(?m)^port:.*$", "port: " + port);
        // Host: 有则换, 无则在 ws-opts 下补 headers
        if (java.util.regex.Pattern.compile("(?m)^\\s+Host:.*$").matcher(y).find())
            y = y.replaceFirst("(?m)^(\\s+)Host:.*$", "$1Host: " + q(host));
        else
            y = y.replaceFirst("(?m)^(\\s+path:.*)$", "$1\n  headers:\n    Host: " + q(host));
        // SNI/servername: 有则换成橙云域名
        if (java.util.regex.Pattern.compile("(?m)^servername:.*$").matcher(y).find())
            y = y.replaceFirst("(?m)^servername:.*$", "servername: " + q(host));
        if (java.util.regex.Pattern.compile("(?m)^sni:.*$").matcher(y).find())
            y = y.replaceFirst("(?m)^sni:.*$", "sni: " + q(host));
        SubNode c = new SubNode();
        c.name = name; c.proto = src.proto; c.server = address; c.port = port;
        c.yamlBlock = y; c.cloned = true;
        return c;
    }

    static SubNode parseLink(String link) {
        try {
            int hash = link.indexOf('#');
            String name = hash > 0 ? dec(link.substring(hash + 1)) : "";
            String main = hash > 0 ? link.substring(0, hash) : link;
            int schemeEnd = main.indexOf("://");
            String scheme = main.substring(0, schemeEnd).toLowerCase(Locale.US);
            String rest = main.substring(schemeEnd + 3);
            SubNode n = new SubNode();
            StringBuilder y = new StringBuilder();
            if (scheme.equals("vmess")) {
                JSONObject j = new JSONObject(new String(Base64.decode(rest, Base64.DEFAULT), StandardCharsets.UTF_8));
                n.proto = "VMess"; n.server = j.optString("add"); n.port = Integer.parseInt(j.optString("port", "443"));
                if (name.isEmpty()) name = j.optString("ps", "VMess");
                y.append("name: ").append(q(name)).append("\ntype: vmess\nserver: ").append(q(n.server))
                 .append("\nport: ").append(n.port).append("\nuuid: ").append(q(j.optString("id")))
                 .append("\nalterId: ").append(j.optString("aid", "0")).append("\ncipher: ").append(q(j.optString("scy", "auto")))
                 .append("\nudp: true");
                String net = j.optString("net", "tcp");
                if (net.equals("ws")) {
                    y.append("\nnetwork: ws\nws-opts:\n  path: ").append(q(j.optString("path", "/")));
                    if (!j.optString("host").isEmpty())
                        y.append("\n  headers:\n    Host: ").append(q(j.optString("host")));
                }
                if (j.optString("tls").equals("tls")) {
                    y.append("\ntls: true");
                    if (!j.optString("sni").isEmpty()) y.append("\nservername: ").append(q(j.optString("sni")));
                }
            } else {
                int qm = rest.indexOf('?');
                String authority = qm > 0 ? rest.substring(0, qm) : rest;
                Map<String, String> p = query(qm > 0 ? rest.substring(qm + 1) : "");
                if (scheme.equals("ss") && !authority.contains("@")) { // 旧式 ss://base64(method:pass@host:port)
                    try { String d = new String(Base64.decode(authority, Base64.DEFAULT), StandardCharsets.UTF_8);
                        if (d.contains("@")) authority = d; } catch (Exception ignored) {} }
                int at = authority.lastIndexOf('@');
                String userinfo = at > 0 ? authority.substring(0, at) : "";
                String hostport = at > 0 ? authority.substring(at + 1) : authority;
                int colon = hostport.lastIndexOf(':');
                n.server = colon > 0 ? hostport.substring(0, colon) : hostport;
                n.port = colon > 0 ? Integer.parseInt(hostport.substring(colon + 1)) : 443;
                String sni = p.getOrDefault("sni", "");
                boolean insecure = "1".equals(p.get("insecure")) || "1".equals(p.get("allow_insecure"))
                    || "true".equals(p.get("allowInsecure"));
                switch (scheme) {
                    case "vless": {
                        String type0 = p.getOrDefault("type", "tcp");
                        n.proto = type0.equals("httpupgrade") ? "VLESS HTTPUpgrade"
                            : "reality".equals(p.getOrDefault("security", "")) ? "VLESS Reality" : "VLESS";
                        if (name.isEmpty()) name = n.proto;
                        y.append("name: ").append(q(name)).append("\ntype: vless\nserver: ").append(q(n.server))
                         .append("\nport: ").append(n.port).append("\nuuid: ").append(q(dec(userinfo)))
                         .append("\nudp: true");
                        if (!p.getOrDefault("flow", "").isEmpty()) y.append("\nflow: ").append(q(p.get("flow")));
                        String type = p.getOrDefault("type", "tcp");
                        if (type.equals("tcp")) y.append("\nnetwork: tcp"); // v0.4.7 与面板Clash YAML一致显式写, 不靠mihomo默认
                        if (type.equals("ws") || type.equals("httpupgrade")) {
                            // mihomo 口径: HTTPUpgrade = network: ws + v2ray-http-upgrade: true
                            y.append("\nnetwork: ws\nws-opts:\n  path: ").append(q(p.getOrDefault("path", "/")));
                            if (type.equals("httpupgrade"))
                                y.append("\n  v2ray-http-upgrade: true");
                            if (!p.getOrDefault("host", "").isEmpty())
                                y.append("\n  headers:\n    Host: ").append(q(p.get("host")));
                        }
                        if (type.equals("grpc") && !p.getOrDefault("serviceName", "").isEmpty())
                            y.append("\nnetwork: grpc\ngrpc-opts:\n  grpc-service-name: ").append(q(p.get("serviceName")));
                        String sec = p.getOrDefault("security", "");
                        if (sec.equals("reality") || sec.equals("tls")) {
                            y.append("\ntls: true");
                            if (!sni.isEmpty()) y.append("\nservername: ").append(q(sni));
                            if (sec.equals("reality"))
                                y.append("\nreality-opts:\n  public-key: ").append(q(p.getOrDefault("pbk", "")))
                                 .append("\n  short-id: ").append(q(p.getOrDefault("sid", "")));
                            y.append("\nclient-fingerprint: ").append(q(p.getOrDefault("fp", "chrome")));
                            if (!p.getOrDefault("pinSHA256", "").isEmpty())
                                y.append("\nfingerprint: ").append(q(p.get("pinSHA256")));
                            else if (insecure) y.append("\nskip-cert-verify: true");
                        }
                        break;
                    }
                    case "hysteria2": case "hy2": {
                        n.proto = "Hysteria2";
                        if (name.isEmpty()) name = "Hysteria2";
                        y.append("name: ").append(q(name)).append("\ntype: hysteria2\nserver: ").append(q(n.server))
                         .append("\nport: ").append(n.port).append("\npassword: ").append(q(dec(userinfo)));
                        if (!sni.isEmpty()) y.append("\nsni: ").append(q(sni));
                        if (!p.getOrDefault("pinSHA256", "").isEmpty())
                            y.append("\nfingerprint: ").append(q(p.get("pinSHA256")));
                        else if (insecure) y.append("\nskip-cert-verify: true");
                        if (!p.getOrDefault("obfs", "").isEmpty())
                            y.append("\nobfs: ").append(q(p.get("obfs")))
                             .append("\nobfs-password: ").append(q(p.getOrDefault("obfs-password", "")));
                        break;
                    }
                    case "tuic": {
                        n.proto = "TUIC5";
                        if (name.isEmpty()) name = "TUIC5";
                        String[] up = userinfo.split(":", 2);
                        y.append("name: ").append(q(name)).append("\ntype: tuic\nserver: ").append(q(n.server))
                         .append("\nport: ").append(n.port)
                         .append("\nuuid: ").append(q(dec(up[0])))
                         .append("\npassword: ").append(q(up.length > 1 ? dec(up[1]) : ""))
                         .append("\nudp-relay-mode: ").append(q(p.getOrDefault("udp_relay_mode", "native")))
                         .append("\ncongestion-controller: ").append(q(p.getOrDefault("congestion_control", "bbr")));
                        if (!sni.isEmpty()) y.append("\nsni: ").append(q(sni));
                        if (!p.getOrDefault("alpn", "").isEmpty())
                            y.append("\nalpn: [").append(q(p.get("alpn"))).append("]");
                        if (insecure) y.append("\nskip-cert-verify: true");
                        break;
                    }
                    case "anytls": {
                        n.proto = "AnyTLS";
                        if (name.isEmpty()) name = "AnyTLS";
                        y.append("name: ").append(q(name)).append("\ntype: anytls\nserver: ").append(q(n.server))
                         .append("\nport: ").append(n.port).append("\npassword: ").append(q(dec(userinfo)))
                         .append("\nudp: true");
                        if (!sni.isEmpty()) y.append("\nsni: ").append(q(sni));
                        if (insecure) y.append("\nskip-cert-verify: true");
                        break;
                    }
                    case "trojan": {
                        n.proto = "Trojan"; if (name.isEmpty()) name = "Trojan";
                        y.append("name: ").append(q(name)).append("\ntype: trojan\nserver: ").append(q(n.server))
                         .append("\nport: ").append(n.port).append("\npassword: ").append(q(dec(userinfo)))
                         .append("\nudp: true");
                        String tsni = !sni.isEmpty() ? sni : p.getOrDefault("peer", "");
                        if (!tsni.isEmpty()) y.append("\nsni: ").append(q(tsni));
                        if (insecure) y.append("\nskip-cert-verify: true");
                        String tt = p.getOrDefault("type", "tcp");
                        if (tt.equals("ws")) { y.append("\nnetwork: ws\nws-opts:\n  path: ").append(q(p.getOrDefault("path", "/")));
                            if (!p.getOrDefault("host", "").isEmpty()) y.append("\n  headers:\n    Host: ").append(q(p.get("host"))); }
                        if (tt.equals("grpc") && !p.getOrDefault("serviceName", "").isEmpty())
                            y.append("\nnetwork: grpc\ngrpc-opts:\n  grpc-service-name: ").append(q(p.get("serviceName")));
                        break;
                    }
                    case "ss": {
                        n.proto = "Shadowsocks"; if (name.isEmpty()) name = "Shadowsocks";
                        String ui = dec(userinfo), method = "", pass = "";
                        if (ui.contains(":")) { int ci = ui.indexOf(':'); method = ui.substring(0, ci); pass = ui.substring(ci + 1); }
                        else { try { String d = new String(Base64.decode(ui, Base64.DEFAULT), StandardCharsets.UTF_8);
                            int ci = d.indexOf(':'); if (ci > 0) { method = d.substring(0, ci); pass = d.substring(ci + 1); } } catch (Exception ignored) {} }
                        if (method.isEmpty()) return null;
                        y.append("name: ").append(q(name)).append("\ntype: ss\nserver: ").append(q(n.server))
                         .append("\nport: ").append(n.port).append("\ncipher: ").append(q(method))
                         .append("\npassword: ").append(q(pass)).append("\nudp: true");
                        String plugin = p.getOrDefault("plugin", "");
                        if (plugin.startsWith("obfs")) { y.append("\nplugin: obfs\nplugin-opts:\n  mode: ")
                            .append(q(plugin.contains("mode=tls") ? "tls" : "http"));
                            java.util.regex.Matcher m = java.util.regex.Pattern.compile("obfs-host=([^;]+)").matcher(plugin);
                            if (m.find()) y.append("\n  host: ").append(q(m.group(1))); }
                        break;
                    }
                    case "socks5": case "socks": case "http": case "https": {
                        boolean isHttp = scheme.startsWith("http");
                        n.proto = isHttp ? "HTTP" : "SOCKS5"; if (name.isEmpty()) name = n.proto;
                        y.append("name: ").append(q(name)).append("\ntype: ").append(isHttp ? "http" : "socks5")
                         .append("\nserver: ").append(q(n.server)).append("\nport: ").append(n.port);
                        if (!userinfo.isEmpty()) { String[] up = dec(userinfo).split(":", 2);
                            y.append("\nusername: ").append(q(up[0]));
                            if (up.length > 1) y.append("\npassword: ").append(q(up[1])); }
                        y.append("\nudp: true");
                        if (scheme.equals("https")) { y.append("\ntls: true");
                            if (!sni.isEmpty()) y.append("\nsni: ").append(q(sni));
                            if (insecure) y.append("\nskip-cert-verify: true"); }
                        break;
                    }
                    case "hysteria": {
                        n.proto = "Hysteria"; if (name.isEmpty()) name = "Hysteria";
                        String auth = !userinfo.isEmpty() ? dec(userinfo) : p.getOrDefault("auth", "");
                        y.append("name: ").append(q(name)).append("\ntype: hysteria\nserver: ").append(q(n.server))
                         .append("\nport: ").append(n.port);
                        if (!auth.isEmpty()) y.append("\nauth-str: ").append(q(auth));
                        String hsni = !sni.isEmpty() ? sni : p.getOrDefault("peer", "");
                        if (!hsni.isEmpty()) y.append("\nsni: ").append(q(hsni));
                        if (insecure) y.append("\nskip-cert-verify: true");
                        if (!p.getOrDefault("upmbps", "").isEmpty()) y.append("\nup: ").append(q(p.get("upmbps")));
                        if (!p.getOrDefault("downmbps", "").isEmpty()) y.append("\ndown: ").append(q(p.get("downmbps")));
                        break;
                    }
                    default: return null;
                }
            }
            n.name = name;
            n.yamlBlock = y.toString();
            return n;
        } catch (Exception e) { return null; }
    }

    /** Clash YAML: 按 proxies 列表项切块, 原样保留块内容给 mihomo, 只抽 name/type/server/port 显示。 */
    static List<SubNode> parseClash(String text) {
        List<SubNode> out = new ArrayList<>();
        String[] lines = text.split("\n");
        boolean inProxies = false;
        List<String> cur = null;
        List<List<String>> blocks = new ArrayList<>();
        for (String line : lines) {
            if (line.matches("^proxies:\\s*$")) { inProxies = true; continue; }
            if (inProxies && line.matches("^[A-Za-z][^:]*:.*") && !line.startsWith(" ")) break; // 下一个顶层键
            if (!inProxies) continue;
            if (line.matches("^\\s*-\\s+.*")) { cur = new ArrayList<>(); blocks.add(cur);
                cur.add(line.replaceFirst("^\\s*-\\s+", "")); }
            else if (cur != null && !line.trim().isEmpty()) cur.add(line.replaceFirst("^    ", ""));
        }
        for (List<String> b : blocks) {
            SubNode n = new SubNode();
            n.yamlBlock = String.join("\n", b);
            for (String l : b) {
                String t = l.trim();
                if (t.startsWith("name:")) n.name = unq(t.substring(5).trim());
                else if (t.startsWith("type:")) n.proto = unq(t.substring(5).trim());
                else if (t.startsWith("server:")) n.server = unq(t.substring(7).trim());
                else if (t.startsWith("port:")) try { n.port = Integer.parseInt(unq(t.substring(5).trim())); } catch (Exception ignored) {}
            }
            if (n.name != null && n.server != null) out.add(n);
        }
        return out;
    }
    static String unq(String s) {
        if (s.length() >= 2 && ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\""))))
            return s.substring(1, s.length() - 1).replace("''", "'");
        return s;
    }

    static String indent(String block, String pad) {
        StringBuilder sb = new StringBuilder();
        for (String l : block.split("\n")) sb.append(pad).append(l).append("\n");
        return sb.toString();
    }

    /** 测速实例配置: 无TUN, controller delay API 实测。 */
    static String probeConfig(List<SubNode> nodes) {
        StringBuilder sb = new StringBuilder();
        sb.append("mixed-port: 17892\nallow-lan: false\nmode: rule\nlog-level: warning\nipv6: false\n")
          .append("external-controller: '127.0.0.1:19090'\n")
          .append("dns:\n  enable: true\n  enhanced-mode: fake-ip\n  nameserver:\n    - '8.8.8.8'\nproxies:\n");
        for (SubNode n : nodes) sb.append("  - ").append(indent(n.yamlBlock, "    ").trim()).append("\n");
        sb.append("proxy-groups:\n  - name: PROXY\n    type: select\n    proxies:\n");
        for (SubNode n : nodes) sb.append("      - ").append(q(n.name)).append("\n");
        sb.append("rules:\n  - MATCH,PROXY\n");
        return sb.toString();
    }

    /** 连接实例配置: TUN fd占位%FD%, 单节点。serverIp已解析时替换server防DNS回环。
     *  v0.6.5 chinaDirect(默认开, 与Windows同口径): GEOSITE,cn + GEOIP,CN,no-resolve 直连,
     *  其余 MATCH,PROXY; 规则库随包落盘(ChinaDirect.ensureGeoFiles)+168h自更新。
     *  关=只 MATCH,PROXY 全代理, 且不写geo段内核不加载规则库。 */
    static String connectConfig(SubNode n, String serverIp, boolean chinaDirect) {
        String block = n.yamlBlock;
        if (serverIp != null && !serverIp.equals(n.server))
            block = block.replaceFirst("(?m)^server:.*$", "server: " + q(serverIp));
        return "mixed-port: 17893\nallow-lan: false\nmode: rule\nlog-level: info\nipv6: false\n"
            + "external-controller: '127.0.0.1:19091'\n"
            + (chinaDirect
                ? "geodata-mode: false\ngeo-auto-update: true\ngeo-update-interval: 168\n" : "")
            // v0.4.5 不写tun段: mihomo TUN需root读packages.xml, 非root必死; TUN改hev接管fd转SOCKS5
            + "dns:\n  enable: true\n  enhanced-mode: fake-ip\n  fake-ip-range: '198.18.0.1/16'\n"
            // DNS防污染(v0.6.6, 与Windows v0.5.5同口径): respect-rules下非CN域名
            // 经家宽出口DoH解析; CN域名nameserver-policy走223.5.5.5直连拿国内CDN;
            // GEOIP加no-resolve只判裸IP, 国外域名不再被解析成CN IP误判直连。
            + "  respect-rules: true\n  nameserver:\n    - 'https://1.1.1.1/dns-query'\n"
            + (chinaDirect ? "  nameserver-policy:\n    'geosite:cn':\n      - '223.5.5.5'\n" : "")
            + "  proxy-server-nameserver:\n    - '8.8.8.8'\n    - '223.5.5.5'\n"
            + "proxies:\n  - " + indent(block, "    ").trim() + "\n"
            + "proxy-groups:\n  - name: PROXY\n    type: select\n    proxies: [" + q(n.name) + "]\n"
            + "rules:\n"
            // 拦入站 UDP 443 (QUIC/HTTP3) 逼浏览器回退 TCP/HTTP2 经代理走,
            // Google/YouTube/Gemini 的 QUIC 经 UDP 转发常被掐; 只匹配入站
            // 代理流量, 不影响 Hy2/TUIC 节点自身 UDP 出站与 DNS UDP 53。
            + "  - AND,((NETWORK,UDP),(DST-PORT,443)),REJECT\n"
            + (chinaDirect ? "  - GEOSITE,cn,DIRECT\n  - GEOIP,CN,DIRECT,no-resolve\n" : "")
            + "  - MATCH,PROXY\n";
    }

    /** v0.4.6 配置自检: 写文件前查制表符/奇数缩进/未引号冒号值, 返回错误行(脱敏)或null。 */
    static String validateConfig(String cfg) {
        if (cfg == null || cfg.isEmpty()) return "配置为空";
        String[] lines = cfg.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            if (l.contains("\t")) return "第" + (i + 1) + "行含制表符: " + maskLine(l);
            if (l.trim().isEmpty()) continue;
            int indent = 0; while (indent < l.length() && l.charAt(indent) == ' ') indent++;
            if (indent % 2 != 0) return "第" + (i + 1) + "行缩进奇数(" + indent + "): " + maskLine(l);
            String t = l.trim();
            // 未引号的 plain scalar 值里出现 ": " 或以冒号结尾的流式URL, 严格YAML会报mapping values
            int colon = t.indexOf(": ");
            if (colon > 0) {
                String v = t.substring(colon + 2).trim();
                if (!v.startsWith("'") && !v.startsWith("\"") && v.contains(":"))
                    return "第" + (i + 1) + "行值含未引号冒号: " + maskLine(l);
            }
        }
        if (!cfg.contains("\ndns:\n") || !cfg.contains("proxies:") || !cfg.contains("rules:"))
            return "配置缺dns/proxies/rules段";
        return null;
    }
    static String maskLine(String l) {
        String t = l.trim();
        // 脱敏: uuid/password/public-key等敏感键只留键名
        for (String k : new String[]{"uuid", "password", "public-key", "short-id", "fingerprint", "obfs-password"})
            if (t.startsWith(k + ":")) return k + ": ***";
        return t.length() > 80 ? t.substring(0, 80) + "…" : t;
    }
}
