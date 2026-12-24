package cc.laobing.homeip;

/**
 * v0.6.4 连接状态单一事实源（服务侧静态状态）。
 * 教训：连接状态原先只存在 MainActivity 实例字段里，Activity 被系统重建
 * （折叠屏展开/收起、内存回收）后新实例默认未连接，隧道还活着却误报已断开，
 * 还自动跑免费测速拉起 WARP 与服务器 TUN 打架。
 * 现在由两个 VpnService 在状态变化时写这里，Activity onCreate/onResume
 * 从这里恢复真实状态。进程被杀时服务与本状态同亡，不会假报已连接。
 */
final class ConnState {
    static final int MODE_NONE = 0, MODE_FREE = 1, MODE_SERVER = 2;
    static final int PHASE_NONE = 0, PHASE_CONNECTING = 1, PHASE_CONNECTED = 2, PHASE_HELD = 3; // HELD=已断开但TUN保持防回落

    static volatile int mode = MODE_NONE;
    static volatile int phase = PHASE_NONE;
    static volatile int gen = 0;
    static volatile int connMode = 0; // 免费连接: 0直连 1WARP链式; 服务器配对=2
    static volatile String label = "";      // 节点名（服务器）或国家+IP（免费）
    static volatile String proto = "";
    static volatile String serverName = ""; // 服务器配对: 哪台服务器
    static volatile String freeIp = "", freeCountry = "", freeCountryCode = "", purity = "";
    static volatile String exitIp = null;
    static volatile long sinceMs = 0;

    private ConnState() {}

    static synchronized void beginFree(int g, int cm, String ip, String country, String cc, String pur) {
        mode = MODE_FREE; phase = PHASE_CONNECTING; gen = g; connMode = cm;
        freeIp = ip == null ? "" : ip; freeCountry = country == null ? "" : country;
        freeCountryCode = cc == null ? "" : cc; purity = pur == null ? "" : pur;
        label = freeCountry + " " + freeIp; proto = ""; serverName = "";
        exitIp = null; sinceMs = System.currentTimeMillis();
    }

    static synchronized void beginServer(int g, String nodeName, String pr, String srvName) {
        mode = MODE_SERVER; phase = PHASE_CONNECTING; gen = g; connMode = 2;
        label = nodeName == null ? "" : nodeName; proto = pr == null ? "" : pr;
        serverName = srvName == null ? "" : srvName;
        freeIp = ""; freeCountry = ""; freeCountryCode = ""; purity = "";
        exitIp = null; sinceMs = System.currentTimeMillis();
    }

    /** 只认当前 mode+gen 的状态推进，旧连接回调不许覆盖新连接。 */
    static synchronized void setPhase(int m, int g, int p) {
        if (mode == m && gen == g && phase != PHASE_NONE) phase = p;
    }

    static synchronized void setExit(String ip) {
        if (mode != MODE_NONE && ip != null && !ip.isEmpty()) exitIp = ip;
    }

    static synchronized void clear(int m) {
        if (mode == m) clearAllLocked();
    }

    static synchronized void clearAll() { clearAllLocked(); }

    private static void clearAllLocked() {
        mode = MODE_NONE; phase = PHASE_NONE; gen = 0; connMode = 0;
        label = ""; proto = ""; serverName = "";
        freeIp = ""; freeCountry = ""; freeCountryCode = ""; purity = "";
        exitIp = null; sinceMs = 0;
    }

    static boolean active() { return mode != MODE_NONE && phase != PHASE_NONE; }
}
