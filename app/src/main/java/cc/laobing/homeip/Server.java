package cc.laobing.homeip;

import android.util.Base64;
import org.json.JSONObject;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * v0.4.0 服务器配对: 解析家宽版订阅(base64五协议链接 / Clash YAML / 单条链接),
 * 生成 Mihomo 配置。内核复用已内嵌的 libmihomo.so(与WARP前置同一内核):
 * 测速用无TUN实例+external-controller delay API实测协议延迟;
 * 连接用TUN实例, VpnService的TUN fd经config tun.file-descriptor传给子进程。
 * 桌面已验(自有服务器订阅): 解析5节点, VLESS出口为KR住宅IP,
 * Hy2直连出口为服务器IP(设计如此)。
 */
class Server {
    static class SubNode {
        String name, proto, server; int port;
        String yamlBlock; // mihomo proxies 下一条的完整YAML(不含首行"- ")
        long latency = -1; String delayErr = "";
        String latencyKind = "到服务器"; // v0.4.7 口径: TCP协议=TCP连接实测(到服务器), UDP协议=delay API整圈, 标注不许假数
        // v0.4.9 一键连接: 握手整圈(delay API)落字段, TCP/UDP同口径可比;
        // tested=本轮测速已出结果, 握手不通标灰「当前网络不通」仍可手动点
        long handshakeMs = -1; String handshakeErr = ""; boolean tested = false;
        boolean isUdp() { String p = proto == null ? "" : proto.toLowerCase(Locale.US);
            return p.contains("hysteria") || p.contains("hy2") || p.contains("tuic"); }
        boolean unreachable() { return tested && handshakeMs < 0; }
        String label() {
            String lat = latency >= 0 ? latency + "ms" : (delayErr.isEmpty() ? "未测" : "不通(" + delayErr + ")");
            String hs = !tested ? "" : handshakeMs < 0 ? " · 握手不通"
                : isUdp() ? "" : " · 握手整圈 " + handshakeMs + "ms"; // UDP延迟本身就是整圈, 不重复标
            return name + "\n" + proto + " · " + server + ":" + port + " · 延迟(" + latencyKind + ") " + lat + hs;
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
        if (t.contains("proxies:")) { out.addAll(parseClash(t)); if (!out.isEmpty()) return out; }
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
        return out;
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
                        n.proto = "VLESS Reality";
                        if (name.isEmpty()) name = "VLESS";
                        y.append("name: ").append(q(name)).append("\ntype: vless\nserver: ").append(q(n.server))
                         .append("\nport: ").append(n.port).append("\nuuid: ").append(q(dec(userinfo)))
                         .append("\nudp: true");
                        if (!p.getOrDefault("flow", "").isEmpty()) y.append("\nflow: ").append(q(p.get("flow")));
                        String type = p.getOrDefault("type", "tcp");
                        if (type.equals("tcp")) y.append("\nnetwork: tcp"); // v0.4.7 与面板Clash YAML一致显式写, 不靠mihomo默认
                        if (type.equals("ws")) {
                            y.append("\nnetwork: ws\nws-opts:\n  path: ").append(q(p.getOrDefault("path", "/")));
                            if (!p.getOrDefault("host", "").isEmpty())
                                y.append("\n  headers:\n    Host: ").append(q(p.get("host")));
                        }
                        String sec = p.getOrDefault("security", "");
                        if (sec.equals("reality") || sec.equals("tls")) {
                            y.append("\ntls: true");
                            if (!sni.isEmpty()) y.append("\nservername: ").append(q(sni));
                            if (sec.equals("reality"))
                                y.append("\nreality-opts:\n  public-key: ").append(q(p.getOrDefault("pbk", "")))
                                 .append("\n  short-id: ").append(q(p.getOrDefault("sid", "")));
                            y.append("\nclient-fingerprint: ").append(q(p.getOrDefault("fp", "chrome")));
                            if (insecure) y.append("\nskip-cert-verify: true");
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

    /** 连接实例配置: TUN fd占位%FD%, 单节点。serverIp已解析时替换server防DNS回环。 */
    static String connectConfig(SubNode n, String serverIp) {
        String block = n.yamlBlock;
        if (serverIp != null && !serverIp.equals(n.server))
            block = block.replaceFirst("(?m)^server:.*$", "server: " + q(serverIp));
        return "mixed-port: 17893\nallow-lan: false\nmode: rule\nlog-level: info\nipv6: false\n"
            + "external-controller: '127.0.0.1:19091'\n"
            // v0.4.5 不写tun段: mihomo TUN需root读packages.xml, 非root必死; TUN改hev接管fd转SOCKS5
            + "dns:\n  enable: true\n  enhanced-mode: fake-ip\n  fake-ip-range: '198.18.0.1/16'\n"
            + "  respect-rules: true\n  nameserver:\n    - 'https://1.1.1.1/dns-query'\n"
            + "  proxy-server-nameserver:\n    - '8.8.8.8'\n"
            + "proxies:\n  - " + indent(block, "    ").trim() + "\n"
            + "proxy-groups:\n  - name: PROXY\n    type: select\n    proxies: [" + q(n.name) + "]\n"
            + "rules:\n  - MATCH,PROXY\n";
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
