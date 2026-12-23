package cc.laobing.homeip;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v0.6.1 反馈问题：精简日志摘要的脱敏与截行。纯 Java 无 Android 依赖，可桌面单测。
 * 脱敏口径：订阅链接整条不复制；token/密码/uuid 等敏感值、面板地址随机路径一律换 ***；
 * 只保留 scheme+host（面板域名）供定位，路径/查询串全遮。
 */
class Feedback {
    private static final Pattern PROXY_LINK = Pattern.compile(
            "(?i)\\b(vmess|vless|trojan|ssr|ss|hysteria2|hysteria|hy2|tuic|anytls|socks5)://[^\\s\"'<>]+");
    private static final Pattern HTTP_URL = Pattern.compile(
            "(?i)\\b(https?)://([^\\s\"'<>/?#@]+@)?([^\\s\"'<>/?#]+)([/?#][^\\s\"'<>]*)?");
    private static final Pattern BARE_PANEL_PATH = Pattern.compile(
            "(?i)(/(?:s|app)/)[A-Za-z0-9_-]{8,}");
    private static final Pattern BARE_HOST_PATH = Pattern.compile(
            "\\b([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+(?::\\d+)?)/[A-Za-z0-9_-]{12,}[^\\s\"'<>]*");
    private static final Pattern BEARER = Pattern.compile(
            "(?i)\\bBearer\\s+[^\\s\"'<>]+");
    private static final Pattern KEY_VALUE = Pattern.compile(
            "(?i)\\b(access_token|refresh_token|token|password|passwd|pwd|uuid|secret|authorization|auth"
            + "|api[-_]?key|private[-_]?key|public[-_]?key|short[-_]?id|obfs[-_]?password|fingerprint|credential)"
            + "\"?(\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;，；）)\\]]+)");
    private static final Pattern CN_KEY_VALUE = Pattern.compile(
            "(密码|令牌|密钥)(\\s*[:：=]\\s*)[^\\s,;，；）)\\]]+");
    private static final Pattern UUID = Pattern.compile(
            "\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");
    private static final Pattern LONG_TOKEN = Pattern.compile(
            "[A-Za-z0-9+_-]{24,}={0,2}");
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-]{12,}");
    private static final Pattern YAML_SECRET = Pattern.compile(
            "(?im)^\\s*(?:uuid|password|public-key|short-id|obfs-password|fingerprint)\\s*:\\s*'?([^'\\s]+)'?\\s*$");

    /** 从 mihomo YAML 块里收敏感字段值，喂给 mask 做精确替换。 */
    static void addYamlSecrets(String yaml, Collection<String> out) {
        if (yaml == null) return;
        Matcher m = YAML_SECRET.matcher(yaml);
        while (m.find()) if (m.group(1) != null && m.group(1).length() >= 4) out.add(m.group(1));
    }

    /**
     * 脱敏。knownSecrets = App 已知确切敏感串（各台订阅链接、输入框内容、面板 token、
     * 节点 YAML 里的 uuid/密码等），先精确替换，再跑通用规则兜底未知形态。
     */
    static String mask(String s, Collection<String> knownSecrets) {
        if (s == null) return "";
        String out = s;
        // 1) 已知敏感串精确替换（长串优先）；并从中拆出随机片段（如 /s/ 后 token）一并遮，
        //    防日志里只出现片段时漏网。纯字母短片段（域名词）不拆，避免误伤正常日志。
        List<String> secrets = new ArrayList<>();
        if (knownSecrets != null) {
            for (String k : knownSecrets) {
                if (k == null || k.trim().length() < 4) continue;
                secrets.add(k.trim());
                Matcher seg = SEGMENT.matcher(k);
                while (seg.find()) {
                    String g = seg.group();
                    boolean hasDigit = g.matches(".*\\d.*");
                    if (hasDigit || g.length() >= 20) secrets.add(g);
                }
            }
        }
        secrets.sort((a, b) -> Integer.compare(b.length(), a.length()));
        for (String k : secrets) out = out.replace(k, "***");

        // 2) 代理协议链接整条遮（里面含 uuid/密码），只留 scheme 供判断协议。
        out = PROXY_LINK.matcher(out).replaceAll("$1://***");
        // 3) http(s) 链接只留 scheme+host，userinfo 与随机路径/查询串全遮（订阅短链、面板地址）。
        Matcher hu = HTTP_URL.matcher(out);
        StringBuffer sb = new StringBuffer();
        while (hu.find()) {
            String tail = hu.group(4);
            String maskedTail = (tail == null || tail.equals("/")) ? (tail == null ? "" : "/") : "/***";
            hu.appendReplacement(sb, Matcher.quoteReplacement(
                    hu.group(1) + "://" + (hu.group(2) != null ? "***@" : "") + hu.group(3) + maskedTail));
        }
        hu.appendTail(sb);
        out = sb.toString();
        // 4) 无 scheme 的面板路径 /s/<token>、/app/<token> 与裸域名随机长路径。
        out = BARE_PANEL_PATH.matcher(out).replaceAll("$1***");
        out = BARE_HOST_PATH.matcher(out).replaceAll("$1/***");
        // 5) key=value / key: value / Bearer / 中文键名，值换 ***，键名保留供定位。
        out = BEARER.matcher(out).replaceAll("Bearer ***");
        out = KEY_VALUE.matcher(out).replaceAll("$1$2***");
        out = CN_KEY_VALUE.matcher(out).replaceAll("$1$2***");
        // 6) 裸 UUID 与长随机串（token/hash/base64 形态）兜底；正常英文标识/域名词不误伤。
        out = UUID.matcher(out).replaceAll("***");
        Matcher lt = LONG_TOKEN.matcher(out);
        sb = new StringBuffer();
        while (lt.find()) {
            String g = lt.group();
            boolean digit = g.matches(".*\\d.*"), letter = g.matches(".*[A-Za-z].*");
            boolean upper = g.matches(".*[A-Z].*"), lower = g.matches(".*[a-z].*");
            boolean maskIt = (g.length() >= 28 && digit && letter)
                    || (g.length() >= 36 && upper && lower)
                    || (g.contains("+") && g.length() >= 24);
            lt.appendReplacement(sb, Matcher.quoteReplacement(maskIt ? "***" : g));
        }
        lt.appendTail(sb);
        return sb.toString();
    }

    /** 最后 n 行（去掉末尾空行）；日志为空返回空串。 */
    static String lastLines(String log, int n) {
        if (log == null || log.trim().isEmpty()) return "";
        String[] lines = log.split("\n", -1);
        int end = lines.length;
        while (end > 0 && lines[end - 1].trim().isEmpty()) end--;
        int start = Math.max(0, end - n);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < end; i++) {
            if (i > start) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    static List<String> noSecrets() { return Collections.emptyList(); }
}
