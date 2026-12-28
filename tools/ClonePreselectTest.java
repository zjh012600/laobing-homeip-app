package cc.laobing.homeip;

/** v0.6.11-beta 纯函数 harness: 克隆弹窗入口预选。
 *  编译运行(不进 APK):
 *  javac -encoding UTF-8 -cp <android.jar> -d /tmp/clone-test \
 *    app/src/main/java/cc/laobing/homeip/Server.java tools/ClonePreselectTest.java
 *  java -cp /tmp/clone-test:<android.jar> cc.laobing.homeip.ClonePreselectTest */
public class ClonePreselectTest {
    static int passed = 0, failed = 0;

    static Server.SubNode node(String server, boolean cloned) {
        Server.SubNode n = new Server.SubNode();
        n.name = "src"; n.proto = "VMess"; n.server = server; n.port = 2086;
        n.cloned = cloned;
        return n;
    }

    static void check(String label, Server.SubNode src, int wantIndex, String wantCustom) {
        int gotIndex = Server.clonePreselectIndex(src);
        String gotCustom = Server.clonePreselectCustom(src);
        if (gotIndex == wantIndex && wantCustom.equals(gotCustom)) {
            passed++;
            System.out.println("PASS " + label + " -> index=" + gotIndex
                + (gotCustom.isEmpty() ? "" : " custom=" + gotCustom));
        } else {
            failed++;
            System.out.println("FAIL " + label + " -> index=" + gotIndex
                + " custom=" + gotCustom + " (want index=" + wantIndex
                + " custom=" + wantCustom + ")");
        }
    }

    public static void main(String[] args) {
        int customIdx = Server.PREFERRED_HOSTS.length; // 末位「手填…」
        // lb 源预选回原入口
        check("lb3克隆源", node("lb3.nishuonishuo.ccwu.cc", true), 2, "");
        check("lb1克隆源", node("lb1.nishuonishuo.ccwu.cc", true), 0, "");
        check("lb8克隆源", node("lb8.nishuonishuo.ccwu.cc", true), 7, "");
        check("lb3大写带尾点", node("LB3.nishuonishuo.ccwu.cc.", true), 2, "");
        check("lb5非克隆源地址即lb", node("lb5.nishuonishuo.ccwu.cc", false), 4, "");
        // 普通直连源默认 lb1
        check("直连IP源", node("203.0.113.10", false), 0, "");
        check("直连域名源", node("srv.example.com", false), 0, "");
        // 手填克隆源预选手填并带原地址
        check("手填克隆源", node("cdn.example.net", true), customIdx, "cdn.example.net");
        check("手填克隆源大写归一", node("CDN.Example.NET", true), customIdx, "cdn.example.net");
        // 兜底
        check("null源", null, 0, "");
        check("克隆源地址空", node("", true), 0, "");
        check("克隆源地址非法", node("not a host", true), 0, "");
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
