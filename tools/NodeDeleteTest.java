package cc.laobing.homeip;

import java.util.*;

/** v0.6.11-beta 纯函数 harness: 删除节点(克隆真删/订阅行墓碑/恢复/拦截)。
 *  真代码路径: Server.nodeKey/addHiddenKey/encodeHiddenKeys/decodeHiddenKeys/
 *  visibleNodes/mergeClones/deleteBlockedReason(与 MainActivity.visibleWithClones
 *  同组合)。克隆存档(JSON)与 SharedPreferences 本身不在 harness 内:
 *  「删克隆后存档只剩其余克隆」「重启后 hidden 串原样读回」用等价列表/字符串模拟。
 *  编译运行(不进 APK): 见 ClonePreselectTest 头注释, 主类换 NodeDeleteTest。 */
public class NodeDeleteTest {
    static int passed = 0, failed = 0;

    static Server.SubNode node(String name, String proto, String server, int port, boolean cloned) {
        Server.SubNode n = new Server.SubNode();
        n.name = name; n.proto = proto; n.server = server; n.port = port; n.cloned = cloned;
        return n;
    }
    // 面板订阅(预填优选): VMess 原有 + lb1/lb3 优选行
    static List<Server.SubNode> subscription() {
        return new ArrayList<>(Arrays.asList(
            node("VMess家宽", "VMess", "srv.example.com", 2086, false),
            node("VMess家宽 · 优选 lb1", "VMess", "lb1.nishuonishuo.ccwu.cc", 2086, false),
            node("VMess家宽 · 优选 lb3", "VMess", "lb3.nishuonishuo.ccwu.cc", 2086, false)));
    }
    static boolean has(List<Server.SubNode> list, String name) {
        for (Server.SubNode n : list) if (n.name.equals(name)) return true;
        return false;
    }
    static void check(String label, boolean ok) {
        if (ok) { passed++; System.out.println("PASS " + label); }
        else { failed++; System.out.println("FAIL " + label); }
    }

    public static void main(String[] args) {
        // 1) 删订阅行 -> 墓碑; 更新订阅(全新解析对象)不复活, 其余还在
        List<Server.SubNode> sub = subscription();
        List<String> hidden = Server.addHiddenKey(new ArrayList<>(), sub.get(2)); // 删 lb3 订阅行
        List<Server.SubNode> vis = Server.visibleNodes(sub, hidden);
        check("删订阅lb3后不显示", !has(vis, "VMess家宽 · 优选 lb3") && vis.size() == 2);
        List<Server.SubNode> afterUpdate = Server.visibleNodes(subscription(), hidden);
        check("更新订阅后lb3不复活", !has(afterUpdate, "VMess家宽 · 优选 lb3")
            && has(afterUpdate, "VMess家宽 · 优选 lb1") && afterUpdate.size() == 2);
        // 重复删同一条不叠墓碑
        check("墓碑去重", Server.addHiddenKey(hidden, subscription().get(2)).size() == 1);

        // 2) 重启持久化: hidden 串存读回后仍隐藏
        String stored = Server.encodeHiddenKeys(hidden);
        List<String> restoredKeys = Server.decodeHiddenKeys(stored);
        check("重启读回墓碑仍隐藏",
            !has(Server.visibleNodes(subscription(), restoredKeys), "VMess家宽 · 优选 lb3"));
        check("空墓碑编解码", Server.decodeHiddenKeys("").isEmpty()
            && Server.encodeHiddenKeys(new ArrayList<>()).isEmpty());

        // 3) 恢复: 逐条恢复一条、全部恢复
        List<String> hidden2 = Server.addHiddenKey(hidden, subscription().get(1)); // 再删 lb1
        check("删两条后只剩原有", Server.visibleNodes(subscription(), hidden2).size() == 1);
        List<String> afterRestoreOne = new ArrayList<>(hidden2);
        afterRestoreOne.remove(Server.nodeKey(subscription().get(2))); // 恢复 lb3
        List<Server.SubNode> visR = Server.visibleNodes(subscription(), afterRestoreOne);
        check("逐条恢复lb3回来lb1仍隐藏", has(visR, "VMess家宽 · 优选 lb3")
            && !has(visR, "VMess家宽 · 优选 lb1"));
        check("全部恢复都回来", Server.visibleNodes(subscription(), new ArrayList<>()).size() == 3);

        // 4) 删克隆行真删除: 存档只剩其余克隆, 更新订阅合并后不回来
        Server.SubNode clone1 = node("VMess家宽 · 优选 lb1 (2)", "VMess",
            "lb1.nishuonishuo.ccwu.cc", 2086, true);
        Server.SubNode clone3 = node("VMess家宽 · 优选 lb3 (2)", "VMess",
            "lb3.nishuonishuo.ccwu.cc", 2086, true);
        List<Server.SubNode> storedClones = new ArrayList<>(Arrays.asList(clone1, clone3));
        storedClones.remove(clone3); // persistClones 重写存档的等价结果
        List<Server.SubNode> merged = Server.mergeClones(
            Server.visibleNodes(subscription(), new ArrayList<>()), storedClones);
        check("删克隆lb3更新后不回来", !has(merged, "VMess家宽 · 优选 lb3 (2)")
            && has(merged, "VMess家宽 · 优选 lb1 (2)"));
        // 克隆与订阅重名跳过克隆(原 withClones 行为)
        Server.SubNode dupClone = node("VMess家宽 · 优选 lb1", "VMess",
            "lb1.nishuonishuo.ccwu.cc", 2086, true);
        check("克隆与订阅重名跳过", Server.mergeClones(subscription(),
            Collections.singletonList(dupClone)).size() == 3);

        // 5) 连接中拦截: 同对象/同标识新对象/忙碌都拦, 普通节点可删
        Server.SubNode cur = subscription().get(0);
        check("连接中同对象拦", !Server.deleteBlockedReason(cur, cur, false).isEmpty());
        check("连接中同标识拦", !Server.deleteBlockedReason(subscription().get(0), cur, false).isEmpty());
        check("测速忙碌拦", !Server.deleteBlockedReason(subscription().get(1), null, true).isEmpty());
        check("普通节点可删", Server.deleteBlockedReason(subscription().get(1), cur, false).isEmpty());
        check("无连接可删", Server.deleteBlockedReason(subscription().get(1), null, false).isEmpty());

        // 6) 稳定标识: 大小写/尾点不敏感, 端口/名称不同则不同
        check("标识大小写尾点稳定", Server.nodeKey(node("A", "VMess", "LB3.Example.COM.", 2086, false))
            .equals(Server.nodeKey(node("A", "vmess", "lb3.example.com", 2086, false))));
        check("标识端口敏感", !Server.nodeKey(node("A", "VMess", "lb3.example.com", 2086, false))
            .equals(Server.nodeKey(node("A", "VMess", "lb3.example.com", 2087, false))));
        check("恢复标签", Server.hiddenLabel(Server.nodeKey(subscription().get(2)))
            .equals("VMess家宽 · 优选 lb3 · vmess · lb3.nishuonishuo.ccwu.cc:2086"));

        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
