package cc.laobing.homeip;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.VpnService;
import android.os.Bundle;
import android.util.Base64;
import android.view.View;
import android.widget.*;

import com.tim.basevpn.configuration.VpnConfiguration;
import com.tim.openvpn.configuration.OpenVPNConfig;
import com.tim.openvpn.connection.OpenVPNConnection;
import com.tim.openvpn.service.OpenVPNService;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import kotlin.Unit;

/** 云上老兵·家宽 App v0.1 双模式 MVP：免费直连 VPNGate / 我的服务器（配对占位）。Clean-room 自研。 */
public class MainActivity extends Activity {
    static final String APP_VERSION = "v0.6.12"; // 标题/反馈摘要共用, 与 manifest versionName 同步改
    // v0.6.1 反馈帖占位链接：博客帖子尚未发布，发布后必须核对实际 URL 再改此常量（改完发新版）。
    static final String FEEDBACK_URL = "https://laobing.loveyaogu.com/posts/homeip-app-feedback.html";
    // v0.6.2 版本更新检查: 查 GitHub 仓库最新 Release 的 tag_name 与当前 versionName 比较
    static final String UPDATE_API_URL = "https://api.github.com/repos/zjh012600/laobing-homeip-app/releases/latest";
    static final String UPDATE_PAGE_URL = "https://github.com/zjh012600/laobing-homeip-app/releases/latest"; // html_url 缺失/异常时兜底
    volatile boolean updateChecking = false; // v0.6.2 自动/手动检查去重, 防连点重复请求
    static volatile boolean speedTestedFlag = false; // v0.2.7 Node.quality()需知是否已测速
    static class Node {
        String host, ip, country, countryCode, configB64, operator;
        long score, speed, uptime; int ping, sessions; double throughput=-1; long latency = -1; String purity = ""; boolean failed = false; boolean probeOk = false; long cooldownUntil = 0;
        int probeState = 0; String failKind = ""; // v0.2.5: 0未测 1TCP可达 2UDP探活通过 3UDP未探活 4探活失败降级(不判死)
        long probeOkAt = 0; boolean authRejected = false; // v0.2.8 探活通过时间戳(10分钟有效)/AUTH_FAILED会话满标注
        int probeMode = -1; // v0.3.1 探活路径: 0直连 1WARP链式, 直连探活通过不代表链式能通, 队列按模式认
        boolean probeFreshOk() { return probeOk && (probeState == 1 || probeState == 2)
            && probeOkAt > 0 && System.currentTimeMillis() - probeOkAt < 600000; } // v0.2.8 上一轮探活通过10分钟内有效,不许被新一轮清零
        boolean probeFreshOkFor(int mode) { return probeFreshOk() && probeMode == mode; }
        String cachedProto = null; int cachedPort = -1;
        String proto() { if (cachedProto != null) return cachedProto;
            for (String l : configText().split("\n")) if (l.startsWith("proto ")) { cachedProto = l.trim().split("\\s+")[1]; return cachedProto; }
            return cachedProto = "udp"; }
        // v0.2.6 端口权重: 真机证据随机高端口(1348/1652/1858等)大面积No route/超时, 443集群能TLS握手
        double portBonus() { int p = remotePort();
            if (p == 443) return 25; if (p == 995) return 18; if (p == 1194) return 15;
            if (p == 5555) return 12; if (p == 80) return 8; if (p < 1024) return 5;
            return -12; } // 随机高端口降权
        String configText() { return new String(Base64.decode(configB64, Base64.DEFAULT), StandardCharsets.UTF_8); }
        String subnet24() { String[] p = ip == null ? new String[0] : ip.split("\\.");
            return p.length == 4 ? p[0] + "." + p[1] + "." + p[2] + ".0/24" : String.valueOf(ip); }
        String countryKey() { return countryCode != null && !countryCode.isEmpty() ? countryCode : String.valueOf(country); }
        double quality() { // v0.2.1 优选分: 延迟/会话负载/人均宣告带宽/在线时长/官方分
            long eff = (latency >= 0 && latency < 9999) ? latency : (ping > 0 ? ping : 180); // 未探活/降级用清单ping估算
            double q = 100 - Math.min(45, eff / 6.0);                  // 延迟 0~270ms -> -0~-45
            q -= Math.min(30, sessions * 0.35);                        // 会话越多越挤: 86会话扣满30
            double perUser = speed / 1e6 / Math.max(1, sessions);      // 人均宣告 Mbps
            q += Math.min(15, perUser * 3);                            // 人均>=5Mbps +15
            q += Math.min(8, uptime / 86400000.0);                     // 在线天数, 8天封顶
            q += Math.min(7, Math.log10(Math.max(10, score)));         // VPNGate 官方分
            if (throughput >= 0) q += Math.min(10, throughput * 2);    // 实测吞吐加分
            if (probeFreshOk()) q += 60;                               // v0.2.8 探活通过(10分钟内)大幅加分
            if (probeState == 0 && speedTestedFlag) q -= 30;           // v0.2.7 测速后未测节点降权,不许挤掉探活通过
            if (probeState == 4) q -= 18;                              // v0.2.5 探活失败只降级不判死(拥挤节点探活超时仍可能连上)
            if (probeState == 3) q -= 6;                               // UDP未探活小降级
            q += portBonus();                                          // v0.2.6 标准端口大幅加分/高端口降权
            return Math.max(0, q);
        }
        int remotePort() { if (cachedPort > 0) return cachedPort;
            for (String l : configText().split("\n")) if (l.startsWith("remote ")) {
                String[] p = l.trim().split("\\s+"); if (p.length >= 3) try { return cachedPort = Integer.parseInt(p[2]); } catch (Exception ignored) {}
            } return cachedPort = 1194;
        }
    }
    final List<Node> nodes = new ArrayList<>();
    final List<Node> displayNodes = new ArrayList<>(); // null = 不可达折叠行
    boolean showUnreachable = false, speedTested = false;
    final ExecutorService pool = Executors.newFixedThreadPool(8);
    TextView status, exitView, bigFlag, bigState; android.os.PowerManager.WakeLock wakeLock; boolean autoTested=false; ListView list; ArrayAdapter<String> adapter;
    LinearLayout freePane, serverPane, directInfo, warpInfo, pairPane; android.widget.ScrollView serverScroll; EditText serverInput; TextView pairedBar; // v0.4.5 配对后收起订阅框
    // v0.4.0 服务器配对
    final List<Server.SubNode> subNodes = Collections.synchronizedList(new ArrayList<>());
    LinearLayout serverList; // v0.6.12 整页滚动: 行视图铺开, 不再嵌套ListView截走滑动
    volatile Server.SubNode serverCurrent; volatile int serverGen = 0; volatile boolean serverConnected = false;
    Process probeProc; TextView rootLogLabel;
    // v0.4.2 出口节点（配对后显示，点节点/按国家切换服务器家宽出口）
    LinearLayout exitPane; TextView exitHeader, exitListHeader; LinearLayout exitCountries;
    org.json.JSONArray exitCountriesData; JSONObject exitCurrent; String selectedExitCountry = "", exitSwitchLabel = "";
    final List<JSONObject> allExitNodes = new ArrayList<>(); // v0.5.9 国家网格筛选只影响显示, 不动切换接口
    // v0.4.8 多服务器配对: 列表+横排标签条, 每台保存订阅链接/节点原文/出口缓存
    static class Srv { String name="", url="", raw="", exitCache=""; String kind="pair"; String clones=""; String hidden=""; } // v0.6.9 内测 clones=克隆节点JSON // v0.6.7 kind: pair=自家服务器配对 import=导入订阅/节点 // v0.6.11-beta hidden=本机已删除订阅节点墓碑(编码串)
    EditText importInput;
    final List<Srv> servers = new ArrayList<>();
    volatile int activeSrv = -1; volatile String connectedSrvName = null; boolean addingServer = false;
    LinearLayout serverBar;
    // v0.4.9 一键连接(自动选最快): autoBusy覆盖测速+逐个尝试全程, autoGen取消令牌
    Button autoBtn; volatile boolean autoBusy = false, pendingAuto = false;
    Button homeAutoBtn; Button discBtn, srvDiscBtn; // v0.6.8 没连接不显示断开
    Button restoreBtn; // v0.6.12 恢复已删除节点(任一组有墓碑就显示, 放在按钮行下不被列表埋住)
    volatile boolean autoHomeOnly = false; // v0.6.8 一键连最快（家宽）(只服务器页)
    Button freeAutoBtn; volatile boolean pendingFreeAuto = false; // v0.6.3 免费一键: 测速完自动连最快
    volatile int autoGen = 0; List<Server.SubNode> autoQueue = new ArrayList<>();
    int autoIdx = 0; volatile Server.SubNode autoCandidate = null;
    final List<String> autoTriedFails = new ArrayList<>();
    LinearLayout exitList; // v0.6.12 同上: 出口节点行铺开在整页滚动里
    final List<JSONObject> exitNodes = new ArrayList<>();
    volatile boolean exitSwitching = false;
// v0.5.8 两Tab: 0免费连接(WARP优先自动回退直连) 1服务器配对; connMode=实际连接模式 0直连 1WARP链式 2服务器配对(切换Tab不断开, 状态卡全局)
int tabMode = 0; volatile int connMode = 0; Warp warp; TextView warpState;
Forwarder forwarder; volatile boolean viaWarpCurrent = false; volatile boolean dataPlaneOk = false; volatile boolean dataPlaneUnknown = false; volatile boolean probeEperm = false; // v0.5.5 绑VPN网络EPERM=无法判定不判死 // v0.5.3 数据面自检通过才算真连接,控制面CONNECTED不假报 // v0.3.6 当前连接是否经WARP(数据面自检/健康重连用)
    // v0.3.1 WARP链式本地TCP转发器(ovpn3不支持socks-proxy), 随连接生灭
Button[] tabBtns = new Button[2];
    OpenVPNConnection conn; Node current; boolean connected = false;
    volatile boolean manualStop = false, everConnected = false; int reconnects = 0;
    TextView logView; android.widget.ScrollView logScroll;
    final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    final java.util.ArrayDeque<Node> attemptQueue = new java.util.ArrayDeque<>();
    int attemptToken = 0; static final int CONNECT_TIMEOUT_MS = 8000, MAX_ATTEMPTS = 12; // v0.2.5 进度式超时: 8秒无进展换台
    static final int PROGRESS_TIMEOUT_MS = 20000, PUSH_TIMEOUT_MS = 12000; // 有进展延长至20秒; PUSH无响应单独12秒
    volatile int connGen = 0; volatile int probeGen = 0, transportGen = -1; // v0.2.6 探活可取消/传输错误去重
    // v0.5.6 链式连续EOF判WARP前置死: 探活通过的节点连着EOF不是节点坏是前置死,
    // 连失3台自动停内核换通道重启WARP再连, 这几台不冷却; 每轮连接最多自动换2次防循环
    int chainEofStreak = 0, warpChannelRestarts = 0; boolean directFallbackDone = false; volatile String lastExitIp = null, panelExitIp = null; volatile boolean exitReadFailed = false; // 回读重试耗尽才置位, 文案不再永远待回读 // v0.5.8 链式全败回退直连只做一次; 服务器出口回读/面板出口缓存
    volatile boolean warpRestarting = false; // v0.5.6 换通道重启期间旧回调/超时不许抢跑换台
    final java.util.List<Node> chainEofNodes = new ArrayList<>();
    final java.util.Set<java.io.Closeable> activeProbeSockets = ConcurrentHashMap.newKeySet(); boolean svcActive = false; Node pendingLaunch = null; int pendingGen = 0, keepaliveGen = -1; int attemptsLeft = 0;
    volatile long launchAtMs = 0, connDeadlineMs = 0, pushStartMs = 0; volatile int timeoutFiredGen = -1;
    void log(String m) { String line = new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + m;
        runOnUiThread(() -> { if (logView != null) { logView.append(line + "\n");
            if (logScroll != null) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN)); } }); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        installCrashLog();
        buildUi(); registerStateReceiver(); registerServerReceiver(); loadSavedServer(); // v0.1.3: 先出界面, 内核懒初始化(首次连接时), 启动期不碰 native/datastore
        restoreConnState(true); // v0.6.4 Activity重建后从服务侧ConnState恢复, 隧道活着不误报未连接
        showLastCrash();
        SharedPreferences sp = getPreferences(MODE_PRIVATE);
        if (!sp.getBoolean("risk_ok", false)) {
            new AlertDialog.Builder(this).setTitle("先说清风险")
                .setMessage("免费连接走 VPNGate 全球志愿者节点（自动WARP前置，失败回退直连）：志愿者可能保存连接记录，不要登录银行和重要账号；速度和稳定性不保证。\n\n有自己的服务器后，在「我的服务器」配对家宽版，出口是你自己的住宅 IP，断线宁可断网绝不回落。")
                .setPositiveButton("知道了", (d, w) -> sp.edit().putBoolean("risk_ok", true).apply()).show();
        }
        refreshList();
        // v0.6.2 启动后延迟5秒自动查更新(不抢启动/首屏), 失败静默, 同一版本只提示一次; 手动入口标题行「检查更新」
        handler.postDelayed(() -> checkUpdate(false), 5000);
        try{ android.net.ConnectivityManager cm=(android.net.ConnectivityManager)getSystemService(CONNECTIVITY_SERVICE);
            cm.registerDefaultNetworkCallback(new android.net.ConnectivityManager.NetworkCallback(){
                @Override public void onAvailable(android.net.Network nw){ log("网络切换/恢复"); if(connected) checkExit(); }
                @Override public void onLost(android.net.Network nw){ log("网络断开，等待恢复自动重连"); } }); }catch(Throwable ignored){}
    }



    @Override protected void onResume() { super.onResume(); restoreConnState(false); } // v0.6.4 回前台核对真实状态
    boolean restoredHeartbeat = false;
    // v0.6.4 从服务侧单一事实源恢复连接状态: 本实例字段为空/过期时以ConnState为准
    void restoreConnState(boolean fromCreate) {
        if (!ConnState.active()) { if (fromCreate) updateCard(); return; }
        if (ConnState.mode == ConnState.MODE_SERVER) {
            if (serverCurrent != null && serverGen == ConnState.gen && connMode == 2) { updateCard(); return; }
            connMode = 2; serverGen = ConnState.gen;
            serverConnected = ConnState.phase == ConnState.PHASE_CONNECTED;
            connected = serverConnected; manualStop = false;
            connectedSrvName = ConnState.serverName.isEmpty() ? connectedSrvName : ConnState.serverName;
            Server.SubNode found = null;
            synchronized (subNodes) { for (Server.SubNode n : subNodes) if (n.name.equals(ConnState.label)) { found = n; break; } }
            if (found == null) { found = new Server.SubNode(); found.name = ConnState.label; found.proto = ConnState.proto; found.server = ""; }
            serverCurrent = found; current = null;
            if (ConnState.exitIp != null) lastExitIp = ConnState.exitIp;
            if (fromCreate) selectTab(1);
            status.setText(ConnState.phase == ConnState.PHASE_CONNECTED
                ? "状态：[服务器配对] 已连接 " + ConnState.label
                : ConnState.phase == ConnState.PHASE_HELD
                ? "状态：[服务器配对] 已断开（隧道保持防回落，点断开恢复直连或换节点重连）"
                : "状态：[服务器配对] 状态核对中，连接中 " + ConnState.label + " …");
            log("[状态恢复] 隧道仍在[服务器配对] " + ConnState.label + "，已恢复显示（不误报未连接）");
            renderServer(); renderServerBar(); updateCard(); updateAutoBtn();
            if (serverConnected && !restoredHeartbeat) { restoredHeartbeat = true; checkExit(); startHeartbeat(); }
        } else if (ConnState.mode == ConnState.MODE_FREE) {
            if (current != null && connGen == ConnState.gen && connMode == ConnState.connMode) { updateCard(); return; }
            connMode = ConnState.connMode; connGen = ConnState.gen;
            Node n = new Node(); n.ip = ConnState.freeIp; n.country = ConnState.freeCountry;
            n.countryCode = ConnState.freeCountryCode; n.purity = ConnState.purity; n.configB64 = "";
            current = n; serverCurrent = null; serverConnected = false;
            connected = ConnState.phase == ConnState.PHASE_CONNECTED;
            svcActive = true; manualStop = false; everConnected = connected;
            dataPlaneUnknown = connected; // 自检口径未知, 出口请浏览器核对, 不假报验证中
            if (ConnState.exitIp != null) lastExitIp = ConnState.exitIp;
            if (fromCreate) selectTab(0);
            status.setText(ConnState.phase == ConnState.PHASE_CONNECTED
                ? "状态：已连接 " + ConnState.label
                : ConnState.phase == ConnState.PHASE_HELD
                ? "状态：已断开（隧道保持防回落，点断开恢复直连或重新连接）"
                : "状态：状态核对中，连接中 " + ConnState.label + " …");
            log("[状态恢复] 隧道仍在[免费连接] " + ConnState.label + "，已恢复显示（不误报未连接）");
            updateCard();
            if (connected && !restoredHeartbeat) { restoredHeartbeat = true; checkExit(); startHeartbeat(); }
        }
    }
    void stopOvpn() { stopOvpn(false); }
    void stopOvpn(boolean finalStop) {
        try { Intent svc = new Intent(this, OvpnService.class); svc.setAction(OvpnService.ACTION_STOP);
            svc.putExtra("final", finalStop); startService(svc); }
        catch (Throwable ignored) {}
    }
    android.content.BroadcastReceiver stateReceiver;
    void cooldown(Node n) { cooldown(n, 600000); }
    void cooldown(Node n, long ms) { if (n != null) { n.failed = true; n.cooldownUntil = System.currentTimeMillis() + ms; } }
    // v0.2.5 进度式连接超时: 8秒无任何进展才换台; 到达CONNECTING/TLS/GET_CONFIG延长, PUSH单独计时
    void armConnectTimeout(final Node n, final int gen) {
        long delay = Math.max(0, connDeadlineMs - System.currentTimeMillis());
        handler.postDelayed(() -> {
            if (gen != connGen || connected || manualStop || timeoutFiredGen == gen || warpRestarting) return; // v0.5.6 换通道中不判超时
            if (System.currentTimeMillis() < connDeadlineMs - 100) { armConnectTimeout(n, gen); return; } // 已延长, 按新截止重排
            timeoutFiredGen = gen; cooldown(n);
            log("进度式超时未连上 " + n.ip + "（无进展8秒/有进展上限20秒/PUSH等12秒），冷却10分钟，自动换下一台");
            startAttempt(nextCandidate());
        }, delay);
    }
    void noteProgress(String what) {
        if (connected || manualStop || launchAtMs == 0) return;
        long now = System.currentTimeMillis();
        if (what.equals("PUSH")) {
            if (pushStartMs != 0) return; // PUSH_REQUEST连发只计首次
            pushStartMs = now;
            long nd = Math.min(launchAtMs + PROGRESS_TIMEOUT_MS, now + PUSH_TIMEOUT_MS);
            if (nd != connDeadlineMs) { connDeadlineMs = nd;
                log("已到PUSH阶段，PUSH无响应单独等12秒（总上限20秒）");
                if (current != null) armConnectTimeout(current, connGen); }
        } else {
            long nd = launchAtMs + PROGRESS_TIMEOUT_MS;
            if (nd > connDeadlineMs) { connDeadlineMs = nd;
                log("连接有进展（" + what + "），超时延长至20秒等响应");
                if (current != null) armConnectTimeout(current, connGen); }
        }
    }
    void registerStateReceiver() {
        stateReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, Intent i) {
                String st = i.getStringExtra("state"), lg = i.getStringExtra("log");
                int gen = i.getIntExtra("gen", 0);
                if (gen != 0 && gen < connGen) { // v0.2.3 旧实例回调丢弃; 其DISCONNECTED只作停旧放行信号
                    if (st != null && (st.equals("DISCONNECTED") || st.startsWith("ERROR:"))) {
                        svcActive = false;
                        if (pendingLaunch != null && pendingGen == connGen) { Node n = pendingLaunch; pendingLaunch = null;
                            log("旧连接已断开，放行新连接 " + n.ip); launch(n, connGen); }
                    }
                    return;
                }
                if (gen > connGen) return;
                if (lg != null) { log("内核 " + lg);
                    // v0.2.6 No route to host/连接重置/TRANSPORT_ERROR 立即换台, 不等8秒也不让内核内部重连空转
                    if (!manualStop && current != null && transportGen != connGen
                        && (lg.contains("No route to host") || lg.contains("Connection reset by peer")
                            || lg.contains("TRANSPORT_ERROR") || lg.contains("Transport Error"))) {
                        transportGen = connGen; Node bad = current; boolean was = connected;
                        connected = false; heartbeatGen++;
                        // v0.5.6 链式未连上就EOF: 先记账不急冷却; 连失3台=WARP前置已死
                        // (真机v0.5.5 WG假就绪后12台探活通过节点全EOF陪葬+全冷却)
                        if (!was && viaWarpCurrent && connMode == 1 && warp != null) {
                            chainEofStreak++; chainEofNodes.add(bad);
                            if (chainEofStreak >= 3 && warpChannelRestarts < 2) {
                                warpChannelRestarts++;
                                for (Node x : chainEofNodes) { x.failed = false; x.cooldownUntil = 0; }
                                java.util.List<Node> retry = new ArrayList<>(chainEofNodes);
                                chainEofNodes.clear(); chainEofStreak = 0;
                                log("链式连续" + retry.size() + "台EOF，判定WARP前置["
                                    + warp.channel + "]已死（节点探活是通过的，不冷却这"
                                    + retry.size() + "台），自动停内核换通道重启WARP再连（第"
                                    + warpChannelRestarts + "/2次）");
                                java.util.List<Node> rest = new ArrayList<>(attemptQueue);
                                attemptQueue.clear(); attemptQueue.addAll(retry); attemptQueue.addAll(rest);
                                attemptsLeft = MAX_ATTEMPTS;
                                stopOvpn(); closeForwarder(); warpRestarting = true;
                                warp.restartOtherChannel();
                                status.setText("状态：WARP前置已死，换通道重启中…");
                                ensureWarpThen(() -> { warpRestarting = false; startAttempt(nextCandidate()); },
                                    () -> { warpRestarting = false; connMode = 0; if (warp != null) warp.stop();
                                        directFallbackDone = true; log("WARP换通道重启仍失败，停内核自动回退直连同节点队列，本次走直连");
                                        startAttempt(nextCandidate()); });
                                return;
                            }
                            if (chainEofStreak >= 3) { // v0.5.8 换通道次数用完仍EOF: 回退直连同队列, 不再陪葬冷却
                                for (Node x : chainEofNodes) { x.failed = false; x.cooldownUntil = 0; }
                                java.util.List<Node> retry2 = new ArrayList<>(chainEofNodes);
                                chainEofNodes.clear(); chainEofStreak = 0;
                                java.util.List<Node> rest2 = new ArrayList<>(attemptQueue);
                                attemptQueue.clear(); attemptQueue.addAll(retry2); attemptQueue.addAll(rest2);
                                attemptsLeft = MAX_ATTEMPTS; directFallbackDone = true;
                                connMode = 0; stopOvpn(); closeForwarder(); if (warp != null) warp.stop();
                                log("WARP链式换通道后仍连续EOF，自动回退直连同节点队列（节点不冷却），本次走直连");
                                status.setText("状态：WARP链式失败，已回退直连…");
                                startAttempt(nextCandidate());
                                return;
                            }
                            log("链式EOF第" + chainEofStreak + "/3台：" + bad.ip
                                + "（暂不冷却，连失3台判WARP前置死自动换通道）");
                            cooldown(bad);
                            startAttempt(nextCandidate());
                            return;
                        }
                        cooldown(bad);
                        log("传输错误立即换台并冷却10分钟：" + bad.ip + "（掐掉内核内部重连）");
                        if (!was || ++reconnects <= 10) startAttempt(nextCandidate());
                        else log("自动换台已达10次仍不稳, 停下等手动");
                        return;
                    }
                    if (lg.contains("PUSH_REQUEST")) noteProgress("PUSH");
                    else if (lg.contains("SSL Handshake") || lg.contains("Session is ACTIVE")) noteProgress("TLS握手");
                    if (lg.contains("KEEPALIVE_TIMEOUT") && current != null && !manualStop && keepaliveGen != connGen) {
                        keepaliveGen = connGen; Node bad = current; cooldown(bad); connected = false; heartbeatGen++;
                        log("KEEPALIVE_TIMEOUT 立即换台并冷却10分钟：" + bad.ip);
                        if (++reconnects <= 10) startAttempt(nextCandidate()); else log("自动换台已达10次仍不稳, 停下等手动");
                        return;
                    }
                }
                if (st == null) return;
                log("内核状态回调：" + st);
                if (st.equals("CONNECTING:GET_CONFIG")) noteProgress("PUSH");
                else if (st.equals("CONNECTING:CONNECTING") || st.equals("CONNECTING:ASSIGN_IP")) noteProgress(st);
                if (st.equals("CONNECTED")) { connected = true; dataPlaneOk = false; dataPlaneUnknown = false;
                    log("控制面已连接，数据面验证中（自检+出口回读通过前不算真连接）"); everConnected = true; reconnects = 0; svcActive = true; chainEofStreak = 0; chainEofNodes.clear(); // v0.5.6 连上清EOF连失账
                    attemptsLeft = MAX_ATTEMPTS; // 保留候选队列, 连上后断线自动换台
                    checkExit(); startHeartbeat(); throughputProbe(); dataPlaneCheck(connGen, current); updateCard(); render();
                    if(current!=null) getPreferences(MODE_PRIVATE).edit().putString("last_good",current.ip).apply();
                    try{ if(wakeLock==null){ android.os.PowerManager pm=(android.os.PowerManager)getSystemService(POWER_SERVICE); wakeLock=pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"laobing:vpn"); wakeLock.setReferenceCounted(false);} if(!wakeLock.isHeld()) wakeLock.acquire(4*3600*1000L); }catch(Throwable ignored){} }
                else if (st.startsWith("ERROR:AUTH_FAILED") && current != null && !manualStop) { heartbeatGen++;
                    Node bad = current; bad.authRejected = true; cooldown(bad, 1800000); // v0.2.8 TLS通但认证拒多为会话满, 冷却30分钟
                    log("AUTH_FAILED 立即换台并冷却30分钟（会话满/认证拒）：" + bad.ip);
                    startAttempt(nextCandidate());
                }
                else if ((st.equals("DISCONNECTED") || st.startsWith("ERROR:")) && warpRestarting) {
                    svcActive = false; // v0.5.6 换通道重启中, 旧连接断开只记账不换台不冷却
                }
                else if ((st.equals("DISCONNECTED") || st.startsWith("ERROR:")) && !manualStop && current != null) {
                    // v0.2.3 连上后断线或连接中内核死亡: 冷却当前节点, 单飞换下一台
                    boolean wasConnected = everConnected;
                    connected = false; heartbeatGen++; cooldown(current);
                    log((wasConnected ? "断线" : "连接失败") + "自动换台: " + current.ip + " 已冷却10分钟");
                    if (++reconnects <= 10 || !wasConnected) { status.setText("状态：断线，正在无缝换台…"); startAttempt(nextCandidate()); }
                    else log("自动换台已达10次仍不稳, 停下等手动(刷新清单/测速)");
                    return;
                }
                else if (!st.startsWith("CONNECTING")) connected = false;
                status.setText("状态：" + st + (current != null ? " · " + countryCn(current) + " " + current.ip : "")); updateCard();
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(OvpnService.ACTION_STATE);
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(stateReceiver, f, RECEIVER_NOT_EXPORTED);
        else registerReceiver(stateReceiver, f);
    }
    boolean ensureConn() {
        if (conn != null) return true;
        try { conn = new OpenVPNConnection(this, state -> {
            log("内核状态回调：" + state.name());
            runOnUiThread(() -> {
                connected = state.name().equals("CONNECTED");
                if (connected) { handler.removeCallbacksAndMessages(null); attemptsLeft = 0; attemptQueue.clear(); }
                status.setText("状态：" + state.name() + (current != null ? " · " + countryCn(current) + " " + current.ip : ""));
                if (connected) checkExit();
            });
            return Unit.INSTANCE;
        }); return true; } catch (Throwable t) {
            conn = null; log("内核初始化失败：" + t); toast("连接内核初始化失败：" + t); return false;
        }
    }
    void installCrashLog() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((th, e) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                getPreferences(MODE_PRIVATE).edit().putString("last_crash", sw.toString()).commit();
            } catch (Throwable ignored) {}
            if (prev != null) prev.uncaughtException(th, e);
        });
    }
    void showLastCrash() {
        SharedPreferences sp = getPreferences(MODE_PRIVATE);
        String c = sp.getString("last_crash", "");
        if (!c.isEmpty()) {
            sp.edit().remove("last_crash").apply();
            new AlertDialog.Builder(this).setTitle("上次崩溃日志（截图发老兵）")
                .setMessage(c.length() > 1500 ? c.substring(0, 1500) : c)
                .setPositiveButton("知道了", null).show();
        }
    }
    static String flag(String cc){ if(cc==null||cc.length()!=2) return "🌐"; cc=cc.toUpperCase(Locale.US);
        return new String(Character.toChars(0x1F1E6+cc.charAt(0)-'A'))+new String(Character.toChars(0x1F1E6+cc.charAt(1)-'A')); }
    /** 服务器配对出口文案: 实际回读优先; 直连节点绝不拿面板家宽出口顶替
     *  (2026-12-28 真机: 直连出口应为服务器IP, 顶上却显面板家宽出口误导);
     *  家宽节点没回读到才用面板值并明说。判定与黄色警告同源 directExit()。 */
    static String serverExitText(Server.SubNode n, String lastExit, String panelExit) {
        return serverExitText(n, lastExit, panelExit, false);
    }
    static String serverExitText(Server.SubNode n, String lastExit, String panelExit, boolean readFailed) {
        if (lastExit != null && !lastExit.isEmpty()) return "出口 IP：" + lastExit;
        if (readFailed) return "出口 IP：回读不到（浏览器打开 ip 查询站确认）";
        if (n != null && n.directExit()) return "出口 IP：待回读（直连应为服务器 IP）";
        if (panelExit != null && !panelExit.isEmpty()) return "家宽出口 IP：" + panelExit + "（面板）";
        return "出口 IP：待回读";
    }
    void updateCard(){ runOnUiThread(()->{ if(bigFlag==null) return;
        if(connMode==2 && serverCurrent!=null){ bigFlag.setText("🏠"); bigState.setText((serverConnected?"● 已连接 ":"○ 连接中 ")+"[服务器配对] "+serverCurrent.name);
            if (exitView!=null) { exitView.setVisibility(View.VISIBLE);
                exitView.setText(serverExitText(serverCurrent, lastExitIp, panelExitIp, exitReadFailed)); } }
        else if(current!=null){ bigFlag.setText(flag(current.countryCode));
            // v0.5.7 真机链式已真通(浏览器出口KT家宽): 自检EPERM无法自动确认时不再像没通,
            // 状态改已连接+出口请浏览器核对; 出口位显示节点IP并标注NAT出口可能不同
            if (connected && dataPlaneUnknown) {
                bigState.setText("● 已连接"+(connMode==1?"（WARP链式）":"（直连）")+"·出口请浏览器核对 "+countryCn(current)+" "+current.ip);
                if (exitView!=null) { exitView.setVisibility(View.VISIBLE);
                    exitView.setText("节点IP："+current.ip+"（出口NAT可能不同）"); }
            } else { bigState.setText((connected?(dataPlaneOk?"● 已连接 ":"◐ 控制面通·数据面验证中 "):"○ 连接中 ")+(connMode==1?"[WARP链式] ":"[直连] ")+countryCn(current)+" "+current.ip+(current.purity.isEmpty()?"":" · "+current.purity));
                if (exitView!=null) { exitView.setVisibility(View.VISIBLE);
                    exitView.setText(lastExitIp!=null ? "出口 IP："+lastExitIp : "节点IP："+current.ip+"（出口NAT可能不同）"+(exitReadFailed?" · 出口回读不到，浏览器确认":"")); } } }
        else if (ConnState.active()) { // v0.6.4 本地字段未恢复完也不许误报未连接
            bigFlag.setText(ConnState.mode == ConnState.MODE_SERVER ? "🏠" : "🌐");
            bigState.setText((ConnState.phase == ConnState.PHASE_CONNECTED ? "● 已连接 "
                : ConnState.phase == ConnState.PHASE_HELD ? "○ 已断开（隧道保持防回落）"
                : "◐ 状态核对中 ") + ConnState.label);
            if (exitView != null) { exitView.setVisibility(View.VISIBLE);
                exitView.setText(ConnState.exitIp != null ? "出口 IP：" + ConnState.exitIp : exitReadFailed ? "出口 IP：回读不到（浏览器打开 ip 查询站确认）" : "出口 IP：待回读"); } }
        else { bigFlag.setText("🌐"); bigState.setText("未连接 · 点下面大按钮开始");
            if (exitView!=null) {
                if (tabMode==1 && panelExitIp!=null && !panelExitIp.isEmpty()) {
                    exitView.setVisibility(View.VISIBLE);
                    exitView.setText("当前面板出口："+panelExitIp);
                } else exitView.setVisibility(View.GONE);
            } }
        if (freeAutoBtn != null && !pendingFreeAuto) freeAutoBtn.setText(connected ? "⏹ 断开连接" : "🚀 一键连接（自动选最快）");
        if (discBtn != null) discBtn.setVisibility(connected ? View.VISIBLE : View.GONE);
        if (srvDiscBtn != null) srvDiscBtn.setVisibility(serverConnected ? View.VISIBLE : View.GONE);
        }); }
    java.util.Set<String> favs(){ return new java.util.HashSet<>(getPreferences(MODE_PRIVATE).getStringSet("favs",new java.util.HashSet<>())); }
    boolean isFav(Node n){ return favs().contains(n.ip+":"+n.remotePort()); }
    void toggleFav(Node n){ java.util.Set<String> f=favs(); String k=n.ip+":"+n.remotePort();
        if(f.contains(k)){f.remove(k); toast("已取消收藏 "+flag(n.countryCode)+" "+countryCn(n));} else {f.add(k); toast("★ 已收藏置顶 "+flag(n.countryCode)+" "+countryCn(n)+" "+n.ip);}
        getPreferences(MODE_PRIVATE).edit().putStringSet("favs",f).apply(); render(); }
    void selectTab(int m) { // v0.5.8 两Tab: 0免费连接 1服务器配对; 切换不断开连接, 状态卡全局可见
tabMode = m;
try { getPreferences(MODE_PRIVATE).edit().putInt("last_tab", m).apply(); } catch (Throwable ignored) {} // v0.6.4 记住上次Tab
for (int i = 0; i < 2; i++) if (tabBtns[i]!= null) {
tabBtns[i].setBackgroundColor(i == m? Color.rgb(21,101,192): Color.rgb(227,242,253));
tabBtns[i].setTextColor(i == m? Color.WHITE: Color.rgb(13,71,161));}
if (directInfo!= null) directInfo.setVisibility(m == 0? View.VISIBLE: View.GONE);
if (warpInfo!= null) warpInfo.setVisibility(m == 0? View.VISIBLE: View.GONE);
if (serverScroll!= null) serverScroll.setVisibility(m == 1? View.VISIBLE: View.GONE); else if (serverPane!= null) serverPane.setVisibility(m == 1? View.VISIBLE: View.GONE);
if (freePane!= null) freePane.setVisibility(m == 1? View.GONE: View.VISIBLE);
if (m == 0) log("切到 免费连接 Tab（点连接才启动WARP前置，失败自动回退直连）");
if (m == 1) { log("切到 服务器配对 Tab（自己的家宽版服务器，六协议）");
    // v0.6.4 用户拍板: 有服务器的人不用免费预热, 切过来立即停WARP内核+健康探活,
    // 不耗资源/流量/电量, 不与服务器TUN探活打架; 免费连接正经WARP承载时保留(停了就是静默断活连接)
    if (connMode == 1 && current != null && ConnState.mode == ConnState.MODE_FREE)
        log("免费连接正经WARP承载中，暂不停WARP（断开免费连接或发起服务器连接时停）");
    else stopWarp("切到服务器配对"); }
updateCard(); // v0.5.9 未连接时服务器Tab显示面板出口, 免费Tab不显示无关出口位
}
Warp warp() { if (warp == null) { warp = new Warp(this, this::log);
        // v0.3.6 MASQUE隧道死后自动重启成功 -> 家宽节点重连(同节点优先, 不冷却)
        warp.onRestarted = () -> runOnUiThread(() -> {
            if (!manualStop && connMode == 1 && current != null && (connected || svcActive)) {
                log("MASQUE已重启，家宽重连 " + current.ip);
                connected = false; heartbeatGen++; startAttempt(current);
            } }); } return warp;}
// v0.3.2 ensure去重: 真机20:24/20:25两次点连接排了两个ensure, 第一个失败回退直连后
// 第二个还在后台重启WARP轮试干扰。并发请求只保留最新回调, 不重复排任务。
boolean warpEnsuring = false; Runnable warpOkCb, warpFailCb; volatile boolean probeDirectFallback = false;
volatile int warpCbGen = 0; // v0.6.4 停WARP时作废在途ensure回调, 不许切走后还回退直连抢跑
void stopWarp(String why) {
    boolean wasActive;
    synchronized (this) { warpCbGen++; warpOkCb = warpFailCb = null; wasActive = warpEnsuring; }
    if (warp != null) { wasActive = wasActive || warp.ready; warp.stop(); } // epoch作废ensure+停健康探活+杀内核
    if (wasActive) log("已停WARP内核+健康探活（" + why + "，不后台耗资源；回免费区点连接再启动）");
    if (warpState != null) runOnUiThread(() -> warpState.setText("WARP 未启动（免费区点连接时自动准备）"));
}
void ensureWarpThen(Runnable ok, Runnable fail) {
// v0.6.4 WARP只在免费区用户操作时启动; 服务器Tab不预热(免费连接重连路径除外)
if (tabMode == 1 && !(connMode == 1 && current != null)) {
    log("当前在服务器配对Tab，不启动WARP预热"); return; }
final int cbGen;
synchronized (this) {
    warpOkCb = ok; warpFailCb = fail; cbGen = warpCbGen;
    if (warpEnsuring) { log("WARP 前置启动中，合并重复请求（不重复轮试）"); return; }
    warpEnsuring = true;
}
pool.execute(() -> { boolean good = warp().ensure();
Runnable okCb, failCb;
synchronized (this) { warpEnsuring = false;
    if (cbGen != warpCbGen) { okCb = failCb = null; } // 已切走停WARP, 回调作废
    else { okCb = warpOkCb; failCb = warpFailCb; warpOkCb = warpFailCb = null; } }
runOnUiThread(() -> { if (warpState!= null) warpState.setText(good
? "WARP 状态：已就绪[" + warp.channel + "]，CF 出口 " + warp.warpExit + "，端点 " + warp.endpointIp
: "WARP 状态：启动失败，已回退直连");
if (good) { if (okCb != null) okCb.run(); } else if (failCb != null) failCb.run();});});
}
void buildUi() {
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(12, 10, 12, 8); // v0.4.5 头部压缩, 列表优先
        android.graphics.drawable.GradientDrawable sky=new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,new int[]{Color.rgb(187,222,251),Color.rgb(240,247,255),Color.WHITE});
        root.setBackground(sky);
        // v0.6.2 标题行: 标题占满剩余宽 + 右侧「检查更新」小按钮(手动入口, 不挤日志栏四按钮)
        LinearLayout titleRow = new LinearLayout(this); titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView title = tv("☁ 云上老兵 · 家宽 " + APP_VERSION, 17, Color.rgb(13, 71, 161)); title.setTypeface(null,android.graphics.Typeface.BOLD); title.setSingleLine(true); // v0.4.5 单行小标题, 副标题删
        titleRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button updateBtn = btn("检查更新"); updateBtn.setSingleLine(true); updateBtn.setTextSize(12);
        updateBtn.setMinWidth(0); updateBtn.setMinimumWidth(0);
        updateBtn.setOnClickListener(v -> checkUpdate(true));
        titleRow.addView(updateBtn, new LinearLayout.LayoutParams(-2, -2));
        root.addView(titleRow);
        LinearLayout card=new LinearLayout(this); card.setOrientation(LinearLayout.HORIZONTAL); card.setPadding(14,8,14,8); card.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.graphics.drawable.GradientDrawable cardBg=new android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,new int[]{Color.rgb(21,101,192),Color.rgb(2,136,209)});
        cardBg.setCornerRadius(24); card.setBackground(cardBg);
        bigFlag=tv("🌐",26,Color.WHITE); card.addView(bigFlag);
        LinearLayout cardCol=new LinearLayout(this); cardCol.setOrientation(LinearLayout.VERTICAL); cardCol.setPadding(12,0,0,0);
        bigState=tv("未连接 · 点下面大按钮开始",15,Color.WHITE); bigState.setTypeface(null,android.graphics.Typeface.BOLD);
        bigState.setMaxLines(2); cardCol.addView(bigState); // v0.5.9 不截断, 窄屏自动换行
        status = tv("状态：未连接", 12, Color.rgb(227,242,253)); status.setMaxLines(2); cardCol.addView(status);
        exitView = tv("", 12, Color.rgb(200,230,201)); exitView.setMaxLines(2); exitView.setVisibility(View.GONE);
        cardCol.addView(exitView); // v0.5.9 状态与出口分行, 不再互相挤截断
        card.addView(cardCol, new LinearLayout.LayoutParams(0,-2,1)); root.addView(card);
 // v0.5.8 两Tab等宽(weight=1)窄屏不溢出; 切换Tab不断开当前连接
LinearLayout tabs = new LinearLayout(this);
String[] tabNames = {"免费连接\n没服务器选这里", "服务器配对\n有自己的VPS选这里"}; // v0.6.3 Tab一句话讲清区别
for (int i = 0; i < 2; i++) { final int m = i; tabBtns[i] = btn(tabNames[i]);
tabBtns[i].setSingleLine(false); tabBtns[i].setTextSize(14); tabBtns[i].setMinHeight(dp(52));
tabBtns[i].setOnClickListener(v -> selectTab(m));
tabs.addView(tabBtns[i], new LinearLayout.LayoutParams(0, -2, 1));}
root.addView(tabs);
// v0.6.5 国内直连开关(默认开, 两模式都生效, 与Windows同口径): 改完断开重连生效
LinearLayout chinaRow = new LinearLayout(this); chinaRow.setOrientation(LinearLayout.HORIZONTAL);
chinaRow.setGravity(android.view.Gravity.CENTER_VERTICAL); chinaRow.setPadding(4, dp(2), 4, dp(2));
LinearLayout chinaCol = new LinearLayout(this); chinaCol.setOrientation(LinearLayout.VERTICAL);
TextView chinaTitle = tv("国内直连（默认开）", 14, Color.rgb(13,71,161));
chinaTitle.setTypeface(null, android.graphics.Typeface.BOLD); chinaCol.addView(chinaTitle);
chinaCol.addView(tv("国内网站/应用不绕国外，直接走本地网络，快很多；关掉=全部走家宽出口。改完断开重连才生效。", 12, Color.rgb(84,110,122)));
chinaRow.addView(chinaCol, new LinearLayout.LayoutParams(0, -2, 1));
Switch chinaSwitch = new Switch(this);
chinaSwitch.setChecked(ChinaDirect.enabled(this));
chinaSwitch.setOnCheckedChangeListener((v, on) -> {
    ChinaDirect.setEnabled(this, on);
    log("[国内直连] 开关" + (on ? "开: 国内直走本地网络, 国外走家宽" : "关: 全部走家宽出口")
            + ((connected || serverCurrent != null || current != null) ? "（当前连接不变，断开重连后生效）" : ""));
    if (connected || serverCurrent != null || current != null) toast("已保存，断开重连后生效");
});
chinaRow.addView(chinaSwitch, new LinearLayout.LayoutParams(-2, -2));
root.addView(chinaRow);
directInfo = new LinearLayout(this); directInfo.setOrientation(LinearLayout.VERTICAL);
directInfo.addView(tv("👉 第一次用：点下面蓝色大按钮就行，自动测速、自动连最快的家宽出口，不用注册。高峰时可能要多试一两次。", 13, Color.rgb(13,71,161)));
root.addView(directInfo);
warpInfo = new LinearLayout(this); warpInfo.setOrientation(LinearLayout.VERTICAL);
warpState = tv("不用管下面这行，连接时自动准备。", 12, Color.rgb(120,130,135));
warpInfo.addView(warpState);
root.addView(warpInfo);


        freePane = new LinearLayout(this); freePane.setOrientation(LinearLayout.VERTICAL);
        // v0.6.3 免费连接主按钮与服务器页对齐: 一个大按钮走完测速+连最快, 新手不用懂顺序
        freeAutoBtn = btn("🚀 一键连接（自动选最快）");
        freeAutoBtn.setSingleLine(true); freeAutoBtn.setTextSize(18);
        freeAutoBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        freeAutoBtn.setBackgroundColor(Color.rgb(21,101,192)); freeAutoBtn.setTextColor(Color.WHITE);
        freeAutoBtn.setOnClickListener(v -> {
            if (connected || current != null) { pendingFreeAuto = false; disconnectAll("手动断开"); freeAutoBtn.setText("🚀 一键连接（自动选最快）"); return; }
            if (nodes.isEmpty()) { toast("节点清单还没出来，等几秒再点，或点下面「刷新节点」"); return; }
            pendingFreeAuto = true; freeAutoBtn.setText("⏳ 正在测速，马上自动连最快…");
            status.setText("状态：正在帮你挑最快的节点，稍等…"); speedTest(); });
        LinearLayout.LayoutParams freeAutoLp = new LinearLayout.LayoutParams(-1, dp(56));
        freeAutoLp.setMargins(0, dp(4), 0, dp(4));
        freePane.addView(freeAutoBtn, freeAutoLp);
        freePane.addView(tv("下面是手动操作，不用管：", 12, Color.GRAY));
        LinearLayout row = new LinearLayout(this);
        Button refresh = btn("刷新节点"), test = btn("只测速"), fastest = btn("手动连最快"), disc = btn("断开"); discBtn = disc; disc.setVisibility(View.GONE);
        refresh.setOnClickListener(v -> refreshList());
        test.setOnClickListener(v -> speedTest());
        fastest.setOnClickListener(v -> { Node n = best(); if (n != null) connect(n); else toast(speedTested ? "没有可达节点，刷新清单再测速" : "先点测速，活节点出来再连最快"); });
        disc.setOnClickListener(v -> disconnectAll("手动断开"));
        for (Button b: new Button[]{refresh, test, fastest, disc}) { b.setSingleLine(true);
row.addView(b, new LinearLayout.LayoutParams(0, -2, 1));} // v0.3.0 等宽四等分窄屏不溢出
        freePane.addView(row);
        freePane.addView(tv("也可以直接点下面任意一个节点连接。免费节点是志愿者分享的，不要登录银行和重要账号。", 12, Color.GRAY));
        list = new ListView(this);
        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, new ArrayList<>()) {
            @Override public View getView(int pos, View cv, android.view.ViewGroup parent) {
                TextView t=(TextView)super.getView(pos,cv,parent); t.setTextSize(14); t.setPadding(16,10,16,10);
                Node n=pos<displayNodes.size()?displayNodes.get(pos):null;
                if(n==null){ t.setBackgroundColor(Color.rgb(236,239,241)); t.setTextColor(Color.GRAY); }
                else if(current!=null && n==current && connected){ t.setBackgroundColor(Color.rgb(200,230,201)); t.setTextColor(Color.rgb(27,94,32)); }
                else if(n.latency>=0&&n.latency<9999){ t.setBackgroundColor(Color.WHITE); t.setTextColor(Color.rgb(38,50,56)); }
                else { t.setBackgroundColor(Color.rgb(250,250,250)); t.setTextColor(Color.rgb(120,130,135)); }
                return t; } };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> { Node n = displayNodes.get(i); if (n == null) { showUnreachable = !showUnreachable; render(); } else connect(n); });
        list.setOnItemLongClickListener((p, v, i, id) -> { Node n = displayNodes.get(i); if (n != null) { toggleFav(n); purity(n); } return true; });
        freePane.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(freePane, new LinearLayout.LayoutParams(-1, 0, 1));

        serverPane = new LinearLayout(this); serverPane.setOrientation(LinearLayout.VERTICAL);
        serverPane.setPadding(0, 0, 0, dp(72)); // v0.6.0 底部留白>=日志栏高, 国家网格/节点不被挡
        android.widget.HorizontalScrollView srvHsv = new android.widget.HorizontalScrollView(this);
        srvHsv.setHorizontalScrollBarEnabled(false);
        serverBar = new LinearLayout(this); serverBar.setOrientation(LinearLayout.HORIZONTAL);
        srvHsv.addView(serverBar); serverPane.addView(srvHsv); // v0.4.8 服务器条横排滚动, 窄屏不溢出
        pairedBar = tv("", 14, Color.rgb(13,71,161)); pairedBar.setSingleLine(true); pairedBar.setEllipsize(android.text.TextUtils.TruncateAt.END);
        pairedBar.setVisibility(View.GONE); pairedBar.setOnClickListener(v -> expandPairing()); // v0.4.5 配对后收起, 点展开修改
        serverPane.addView(pairedBar);
        pairPane = new LinearLayout(this); pairPane.setOrientation(LinearLayout.VERTICAL); serverPane.addView(pairPane);
        pairPane.addView(tv("先配对（只做一次）：\n第1步 打开你的服务器面板，点「节点订阅」\n第2步 复制订阅链接，粘贴到下面框里\n第3步 点下面「拉取节点」", 13, Color.DKGRAY));
        serverInput = new EditText(this); serverInput.setHint("第2步：把复制的链接粘贴到这里");
        serverInput.setSingleLine(true); serverInput.setTextSize(14);
        serverInput.setText(getPreferences(MODE_PRIVATE).getString("server", ""));
        pairPane.addView(serverInput);
        pairPane.addView(tv("就是你平时导入 v2rayN 的那个订阅地址，整条粘贴进来就行，不要只粘一半。", 12, Color.GRAY));
        Button collapseBtn = btn("收起"); collapseBtn.setSingleLine(true); collapseBtn.setTextSize(13);
        collapseBtn.setOnClickListener(v -> { if (subNodes.isEmpty()) toast("先粘贴订阅链接，点「拉取节点」"); else collapsePairing(); });
        pairPane.addView(collapseBtn); // v0.4.7 展开状态可收起, 与已配对一行来回切换, 默认收起
        // v0.6.7 导入其它订阅(与Windows对齐): 机场订阅链接/单节点链接, 与服务器配对并存分组
        pairPane.addView(tv("导入链接（机场订阅、别人分享的节点链接都能粘）：", 13, Color.DKGRAY));
        importInput = new EditText(this);
        importInput.setHint("粘贴订阅链接，或 vless/vmess/ss/trojan 等节点链接，一次可粘多条");
        importInput.setTextSize(13); importInput.setMinLines(2); importInput.setMaxLines(4);
        pairPane.addView(importInput);
        Button importBtn = btn("导入链接"); importBtn.setSingleLine(true); importBtn.setTextSize(13);
        importBtn.setOnClickListener(v -> importLinks());
        pairPane.addView(importBtn);
        LinearLayout srvRow = new LinearLayout(this);
        Button fetchBtn = btn("第3步 拉取节点"), srvTest = btn("测速"), srvDisc = btn("断开"), scan = btn("扫码(未上线)"); srvDiscBtn = srvDisc; srvDisc.setVisibility(View.GONE); scan.setEnabled(false); scan.setTextColor(Color.GRAY);
        fetchBtn.setOnClickListener(v -> fetchSubscription());
        srvTest.setOnClickListener(v -> serverSpeedTest());
        srvDisc.setOnClickListener(v -> disconnectAll("手动断开[服务器配对]"));
        scan.setOnClickListener(v -> toast("扫码下一版上线，这一版先粘贴订阅链接"));
        for (Button b: new Button[]{fetchBtn, srvTest, srvDisc, scan}) { b.setSingleLine(true); b.setTextSize(13);
            srvRow.addView(b, new LinearLayout.LayoutParams(0, -2, 1)); }
        serverPane.addView(srvRow); // v0.4.7 按钮行移出收起区: 收起后测速/断开仍可点, 不必展开露出订阅链接+令牌
        LinearLayout srvRow2 = new LinearLayout(this); // v0.6.7 更新订阅/排序(与Windows对齐)
        Button updBtn = btn("🔄 更新订阅"), sortBtn = btn("↕ 按延时排序"),
            sortNameBtn = btn("🔤 按名称排序"), updAllBtn = btn("🔄 更新全部");
        updBtn.setOnClickListener(v -> updateSubscription(activeSrv, true));
        sortBtn.setOnClickListener(v -> { getPreferences(MODE_PRIVATE).edit().putBoolean("sort_name", false).apply();
            synchronized (subNodes) { Server.sortByLatency(subNodes); }
            renderServer(); toast("已按延时排序（通的在前，不通沉底）"); });
        sortNameBtn.setOnClickListener(v -> { getPreferences(MODE_PRIVATE).edit().putBoolean("sort_name", true).apply();
            synchronized (subNodes) { Server.sortByName(subNodes); }
            renderServer(); toast("已按名称排序（lb1→lb8 自然序），测速完保持名称序"); });
        updAllBtn.setOnClickListener(v -> updateAllSubscriptions());
        for (Button b: new Button[]{updBtn, sortBtn, sortNameBtn, updAllBtn}) { b.setSingleLine(true); b.setTextSize(12);
            srvRow2.addView(b, new LinearLayout.LayoutParams(0, -2, 1)); }
        serverPane.addView(srvRow2);
        // v0.6.12 恢复已删除节点入口: 紧贴按钮行下方(列表上方易被滑走看不见),
        // 任一组有本机删除记录就显示总条数, 无记录不显示
        restoreBtn = btn("↩ 恢复已删除节点");
        restoreBtn.setSingleLine(true); restoreBtn.setTextSize(14);
        restoreBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        restoreBtn.setBackgroundColor(Color.rgb(255,243,224)); restoreBtn.setTextColor(Color.rgb(230,81,0));
        restoreBtn.setVisibility(View.GONE);
        restoreBtn.setOnClickListener(v -> restoreHiddenDialog());
        serverPane.addView(restoreBtn, new LinearLayout.LayoutParams(-1, dp(44)));
        TextView sec1 = tv("① 连服务器", 15, Color.rgb(13,71,161));
        sec1.setTypeface(null, android.graphics.Typeface.BOLD); sec1.setPadding(0, dp(6), 0, 0); serverPane.addView(sec1);
        TextView sec1Desc = tv("配对好以后，点蓝色大按钮就行，自动选最快。也可以手动点下面任意一行。", 12, Color.rgb(84,110,122));
        sec1Desc.setMaxLines(2); serverPane.addView(sec1Desc);
        // v0.4.9 一键连接大按钮: 自动测六协议选握手通且整圈最快, 失败自动换下一个; 连接中变断开
        autoBtn = btn("🚀 一键连最快（直出）");
        autoBtn.setSingleLine(true); autoBtn.setTextSize(18);
        autoBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        autoBtn.setBackgroundColor(Color.rgb(21,101,192)); autoBtn.setTextColor(Color.WHITE);
        autoBtn.setGravity(android.view.Gravity.CENTER); autoBtn.setPadding(0, 0, 0, 0);
        autoBtn.setMinHeight(dp(56)); autoBtn.setMinimumHeight(dp(56));
        autoBtn.setOnClickListener(v -> onAutoBtn());
        LinearLayout.LayoutParams autoLp = new LinearLayout.LayoutParams(-1, dp(56));
        autoLp.setMargins(0, dp(4), 0, dp(4));
        serverPane.addView(autoBtn, autoLp);
        // v0.6.8 一键连最快（家宽）: 只在家宽出口节点里选, 直连不参与; 只出现在服务器页
        homeAutoBtn = btn("🏠 一键连最快（家宽）");
        homeAutoBtn.setSingleLine(true); homeAutoBtn.setTextSize(16);
        homeAutoBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        homeAutoBtn.setBackgroundColor(Color.rgb(46,125,50)); homeAutoBtn.setTextColor(Color.WHITE);
        homeAutoBtn.setGravity(android.view.Gravity.CENTER); homeAutoBtn.setPadding(0, 0, 0, 0);
        homeAutoBtn.setMinHeight(dp(48)); homeAutoBtn.setMinimumHeight(dp(48));
        homeAutoBtn.setOnClickListener(v -> onHomeAutoBtn());
        LinearLayout.LayoutParams homeLp = new LinearLayout.LayoutParams(-1, dp(48));
        homeLp.setMargins(0, dp(6), 0, dp(4));
        serverPane.addView(homeAutoBtn, homeLp);
        serverList = new LinearLayout(this); serverList.setOrientation(LinearLayout.VERTICAL);
        serverPane.addView(serverList, new LinearLayout.LayoutParams(-1, -2)); // v0.6.12 行铺开, 整页一滑到底
        // v0.4.2 出口节点区：配对成功后显示，未配对隐藏
        exitPane = new LinearLayout(this); exitPane.setOrientation(LinearLayout.VERTICAL);
        exitPane.setVisibility(View.GONE);
        TextView sec2 = tv("② 换出口国家", 15, Color.rgb(13,71,161));
        sec2.setTypeface(null, android.graphics.Typeface.BOLD); sec2.setPadding(0, dp(8), 0, 0); exitPane.addView(sec2);
        TextView sec2Desc = tv("连上服务器后，点国家就换到那个国家的家宽出口，不用断开重连。", 12, Color.rgb(84,110,122));
        sec2Desc.setMaxLines(2); exitPane.addView(sec2Desc);
        exitHeader = tv("当前出口：拉取中…", 13, Color.DKGRAY); exitHeader.setMaxLines(2);
        exitHeader.setTypeface(null, android.graphics.Typeface.BOLD);
        exitPane.addView(exitHeader);
        exitCountries = new LinearLayout(this); exitCountries.setOrientation(LinearLayout.VERTICAL);
        exitPane.addView(exitCountries, new LinearLayout.LayoutParams(-1, -2)); // v0.6.12 国家网格铺开, 不嵌套滚动
        exitListHeader = tv("", 12, Color.rgb(84,110,122)); exitListHeader.setMaxLines(2);
        exitPane.addView(exitListHeader);
        exitList = new LinearLayout(this); exitList.setOrientation(LinearLayout.VERTICAL);
        exitPane.addView(exitList, new LinearLayout.LayoutParams(-1, -2)); // v0.6.12 出口节点行铺开, 整页一滑到底
        serverPane.addView(exitPane);
        // v0.6.0 服务器配对页整体可滚动: 外屏高度不够时下滑看国家网格, 日志栏固定在滚动区外不遮挡
        serverScroll = new android.widget.ScrollView(this);
        serverScroll.setFillViewport(true);
        serverScroll.addView(serverPane, new android.widget.FrameLayout.LayoutParams(-1, -2));
        serverScroll.setVisibility(View.GONE);
        root.addView(serverScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        // 日志区两Tab共用, 放root底部
 rootLogLabel = tv("连接日志（卡住点复制发老兵）：", 12, Color.GRAY); rootLogLabel.setVisibility(View.GONE); // v0.4.5 日志入口只留按钮行
LinearLayout logRow = new LinearLayout(this); // v0.6.1 四按钮等宽weight=1, 窄屏全可见不对齐/折行
        Button copyLog = btn("复制日志"), clearLog = btn("清空"), feedbackBtn = btn("反馈问题");
        copyLog.setOnClickListener(v -> {
            String txt = logView.getText().toString();
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("laobing-log", txt));
            toast("日志已复制（" + txt.split("\n").length + " 行），粘贴发老兵"); });
        clearLog.setOnClickListener(v -> logView.setText(""));
        // v0.6.1 反馈问题: 复制脱敏精简摘要+打开博客反馈帖, 用户粘贴到评论里
        feedbackBtn.setBackgroundColor(Color.rgb(21,101,192)); feedbackBtn.setTextColor(Color.WHITE);
        feedbackBtn.setOnClickListener(v -> onFeedback());
        Button toggleLog=btn("日志▸");
for (Button b: new Button[]{toggleLog, copyLog, feedbackBtn, clearLog}) { b.setSingleLine(true); b.setTextSize(13);
logRow.addView(b, new LinearLayout.LayoutParams(0, -2, 1));}

        logView = tv("", 12, Color.rgb(55,71,79));
        logView.setTextIsSelectable(true);
        logScroll = new android.widget.ScrollView(this); logScroll.addView(logView);
        logScroll.setVisibility(View.GONE);
        toggleLog.setOnClickListener(v->{ boolean show=logScroll.getVisibility()!=View.VISIBLE; logScroll.setVisibility(show?View.VISIBLE:View.GONE); toggleLog.setText(show?"日志▾":"日志▸"); });
        
        root.addView(rootLogLabel); root.addView(logRow);
        root.addView(logScroll, new LinearLayout.LayoutParams(-1, dp(180)));
 setContentView(root);
 selectTab(ConnState.active() ? (ConnState.mode == ConnState.MODE_SERVER ? 1 : 0)
     : getPreferences(MODE_PRIVATE).getInt("last_tab", 0)); // v0.6.4 不再每次打开都回免费Tab
}
    TextView tv(String s, int sp, int c) { TextView t = new TextView(this); t.setText(s); t.setTextSize(sp); t.setTextColor(c); t.setPadding(0, 3, 0, 3); return t; } // v0.4.5 全局收紧间距
    Button btn(String s) { Button b = new Button(this); b.setText(s); b.setTextSize(14); b.setPadding(4, 6, 4, 6); b.setMinHeight(0); b.setMinimumHeight(0); return b; } // v0.4.5 按钮高度压缩窄屏不溢出
    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    // v0.4.5 订阅拉取成功后收起成一行, 点展开改链接/测速/扫码
    void collapsePairing() { runOnUiThread(() -> { if (pairPane == null) return;
        Srv a = activeServer();
        // 组头只显示组名，不露订阅域名（录屏防露出）；没改名就叫服务器
        pairedBar.setText((a != null && "import".equals(a.kind) ? "✅ 已导入 " : "✅ 已配对 ") + (a != null && !a.name.isEmpty() ? a.name : "服务器") + "（点展开修改/导入）");
        pairPane.setVisibility(View.GONE); pairedBar.setVisibility(View.VISIBLE); }); }
    void expandPairing() { if (pairPane != null) pairPane.setVisibility(View.VISIBLE); if (pairedBar != null) pairedBar.setVisibility(View.GONE); }
    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    // v0.6.1 反馈问题: 精简摘要(版本/机型/模式/节点出口/最后30行日志)脱敏后复制, 再打开反馈帖粘贴评论
    void onFeedback() {
        String summary = buildFeedbackSummary();
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(android.content.ClipData.newPlainText("laobing-feedback", summary));
        toast("日志摘要已复制，打开反馈帖粘贴到评论里");
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(FEEDBACK_URL)));
        } catch (Exception e) { // 无浏览器等: 摘要已在剪贴板, 不丢
            log("[反馈] 打开反馈帖失败: " + e.getClass().getSimpleName());
            toast("日志摘要已复制，但打不开浏览器，请手动打开反馈帖粘贴");
        }
    }
    String buildFeedbackSummary() {
        String version = APP_VERSION;
        try { String vn = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            if (vn != null && !vn.isEmpty()) version = "v" + vn; } catch (Exception ignored) {}
        String maker = android.os.Build.MANUFACTURER == null ? "" : android.os.Build.MANUFACTURER;
        String model = android.os.Build.MODEL == null ? "" : android.os.Build.MODEL;
        String device = model.toLowerCase(Locale.US).startsWith(maker.toLowerCase(Locale.US))
                ? model : (maker + " " + model).trim();
        String mode, nodeExit;
        if (connMode == 2 && serverCurrent != null) {
            mode = "服务器配对（" + serverCurrent.proto + "）" + (serverConnected ? "·已连接" : "·连接中");
            // 与状态卡同口径: 直连不拿面板家宽出口顶替实际出口
            String exitText = serverExitText(serverCurrent, lastExitIp, panelExitIp, exitReadFailed);
            nodeExit = serverCurrent.name + " · " + serverCurrent.proto + "/" + serverCurrent.port
                    + "，" + exitText
                    + (!serverCurrent.directExit() && exitCurrent != null && !exitCurrent.optString("country_code").isEmpty()
                        ? "（" + countryCnCode(exitCurrent.optString("country_code"), exitCurrent.optString("country")) + "）" : "");
        } else if (current != null) {
            mode = "免费连接·" + (connMode == 1 ? "WARP链式" : "直连") + (connected ? "·已连接" : "·连接中");
            nodeExit = countryCn(current) + " " + current.ip + " · " + current.proto() + "/" + current.remotePort()
                    + "，出口 " + (lastExitIp != null ? lastExitIp : "未回读（节点IP " + current.ip + "，NAT出口可能不同）")
                    + (connMode == 1 && warp != null && warp.channel != null && !warp.channel.isEmpty()
                        ? "，WARP通道 " + warp.channel : "");
        } else {
            mode = "未连接（当前页签：" + (tabMode == 1 ? "服务器配对" : "免费连接") + "）";
            nodeExit = panelExitIp != null && !panelExitIp.isEmpty()
                    ? "无当前节点，面板出口 " + panelExitIp : "无当前节点/出口";
        }
        String last30 = Feedback.lastLines(logView != null ? logView.getText().toString() : "", 30);
        String raw = "【云上老兵·家宽反馈】\n"
                + "App版本：" + version + "\n"
                + "手机型号：" + device + "\n"
                + "Android版本：" + android.os.Build.VERSION.RELEASE + "（API " + android.os.Build.VERSION.SDK_INT + "）\n"
                + "当前模式：" + mode + "\n"
                + "当前节点/出口：" + nodeExit + "\n"
                + (status != null && status.getText().length() > 0 ? "状态：" + status.getText() + "\n" : "")
                + "--- 最后30行日志 ---\n"
                + (last30.isEmpty() ? "（暂无日志）" : last30);
        // 脱敏: 已知敏感串(各台订阅链接/输入框/面板token/节点yaml敏感值)精确替换+通用规则兜底
        List<String> secrets = new ArrayList<>();
        for (Srv v : servers) if (v.url != null && !v.url.isEmpty()) secrets.add(v.url);
        if (serverInput != null) secrets.add(serverInput.getText().toString());
        if (importInput != null) secrets.add(importInput.getText().toString());
        secrets.add(getPreferences(MODE_PRIVATE).getString("server", ""));
        String[] bt = panelBaseToken(); if (bt != null) secrets.add(bt[1]);
        synchronized (subNodes) { for (Server.SubNode n : subNodes) Feedback.addYamlSecrets(n.yamlBlock, secrets); }
        return Feedback.mask(raw, secrets);
    }

    // v0.6.2 版本更新检查: 自动查失败/无网静默(只进日志), 手动查必反馈结果; 同一版本自动只提示一次
    void checkUpdate(boolean manual) {
        if (updateChecking) { if (manual) toast("正在检查更新…"); return; }
        updateChecking = true;
        if (manual) toast("正在检查更新…");
        pool.execute(() -> {
            try {
                JSONObject o = new JSONObject(httpGet(UPDATE_API_URL, 8000));
                String tag = o.optString("tag_name", "").trim();
                int[] latest = parseVersion(tag);
                if (latest == null) throw new Exception("tag_name无法解析: " + tag);
                String page = o.optString("html_url", "").trim();
                if (!page.startsWith("https://github.com/")) page = UPDATE_PAGE_URL;
                String notes = o.optString("body", "").trim();
                final String fTag = tag, fPage = page, fNotes = notes;
                runOnUiThread(() -> onUpdateResult(manual, fTag, latest, fPage, fNotes));
            } catch (Exception e) { // 无网/仓库未建(404)/限流/解析失败都走这里
                runOnUiThread(() -> { updateChecking = false;
                    log("[更新] 检查失败: " + e.getClass().getSimpleName()
                            + (e.getMessage() != null ? " " + e.getMessage() : ""));
                    if (manual && !isFinishing() && !isDestroyed())
                        toast("检查更新失败，网络不通或稍后再试"); });
            }
        });
    }
    void onUpdateResult(boolean manual, String tag, int[] latest, String page, String notes) {
        updateChecking = false;
        if (isFinishing() || isDestroyed()) return; // 页面已关不弹窗, 防 BadToken
        String curName = currentVersionName();
        int[] cur = parseVersion(curName);
        if (cur != null && compareVersions(latest, cur) > 0) {
            String shown = displayVersion(tag);
            // 同一版本只提示一次: 已提示过的版本自动查不再弹窗(手动查不受限, 照常反馈)
            String key = tag.toLowerCase(Locale.US).replaceFirst("^v", "");
            SharedPreferences sp = getPreferences(MODE_PRIVATE);
            if (!manual && key.equals(sp.getString("update_prompted_version", ""))) {
                log("[更新] 有新版 " + shown + "，此前已提示过，不再弹窗（点标题行「检查更新」可再看）");
                return;
            }
            sp.edit().putString("update_prompted_version", key).apply();
            log("[更新] 有新版 " + shown + "（当前 v" + curName + "）");
            String msg = "当前 v" + curName + "，新版 " + shown + " 已发布。\n点「去下载」到发布页下载新版，覆盖安装即可，数据保留。";
            if (!notes.isEmpty())
                msg += "\n\n" + (notes.length() > 300 ? notes.substring(0, 300) + "…" : notes);
            new AlertDialog.Builder(this).setTitle("有新版 " + shown)
                .setMessage(msg)
                .setPositiveButton("去下载", (d, w) -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(page))); }
                    catch (Exception e) {
                        log("[更新] 打开发布页失败: " + e.getClass().getSimpleName());
                        toast("打不开浏览器，请手动打开 GitHub 发布页下载");
                    } })
                .setNegativeButton("稍后", null).show();
        } else {
            log("[更新] 已是最新版 v" + curName + "（发布页最新 " + displayVersion(tag) + "）");
            if (manual) toast("已是最新版 v" + curName);
        }
    }
    String currentVersionName() {
        try { String vn = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            if (vn != null && !vn.isEmpty()) return vn; } catch (Exception ignored) {}
        return APP_VERSION.replaceFirst("^v", "");
    }
    // 版本号解析: 去 v 前缀与 -后缀/+构建号, 按数字段比较(0.6.10 > 0.6.9); 解析不了返回 null
    static int[] parseVersion(String s) {
        if (s == null) return null;
        s = s.trim().replaceFirst("^[vV]", "");
        int cut = s.length();
        for (char ch : new char[]{'-', '+'}) { int i = s.indexOf(ch); if (i >= 0 && i < cut) cut = i; }
        s = s.substring(0, cut);
        if (s.isEmpty()) return null;
        String[] parts = s.split("\\.", -1);
        int[] v = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty()) return null;
            for (char ch : parts[i].toCharArray()) if (!Character.isDigit(ch)) return null;
            try { v[i] = Integer.parseInt(parts[i]); } catch (NumberFormatException e) { return null; }
        }
        return v;
    }
    static int compareVersions(int[] a, int[] b) { // a>b 返回正数, 缺段按 0(0.7 == 0.7.0)
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? a[i] : 0, y = i < b.length ? b[i] : 0;
            if (x != y) return Integer.compare(x, y);
        }
        return 0;
    }
    static String displayVersion(String tag) {
        tag = tag.trim();
        return (tag.startsWith("v") || tag.startsWith("V")) ? "v" + tag.substring(1) : "v" + tag;
    }

    String httpGet(String url) throws Exception { return httpGet(url, 15000); }
    String httpGet(String url, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeoutMs); c.setReadTimeout(timeoutMs + 10000); c.setRequestProperty("User-Agent", "LaobingHomeIP/0.1");
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            String l; while ((l = r.readLine()) != null) sb.append(l).append('\n');
        } return sb.toString();
    }
    static final long SEED_EPOCH = 1797724800L;
    static final String[] MIRRORS = {
        "https://www.vpngate.net/api/iphone/",
        "https://zjh012600.github.io/laobing-homeip/vpngate.csv",
        "https://cdn.jsdelivr.net/gh/zjh012600/laobing-homeip@main/mirror/vpngate.csv",
        "https://ghfast.top/https://raw.githubusercontent.com/zjh012600/laobing-homeip/main/mirror/vpngate.csv",
        "https://raw.githubusercontent.com/zjh012600/laobing-homeip/main/mirror/vpngate.csv",
        "http://www.vpngate.net/api/iphone/",
    };
    List<Node> parseCsv(String csv) {
        List<Node> got = new ArrayList<>();
        for (String line : csv.split("\n")) {
            if (line.startsWith("*") || line.startsWith("#") || line.trim().isEmpty()) continue;
            String[] f = line.split(",", -1); if (f.length < 15) continue;
            Node n = new Node(); n.host = f[0]; n.ip = f[1];
            n.score = parseLong(f[2]); n.ping = (int) parseLong(f[3]); n.speed = parseLong(f[4]);
            n.country = f[5]; n.countryCode = f[6]; n.sessions = (int) parseLong(f[7]);
            n.uptime = parseLong(f[8]); n.operator = f[12]; n.configB64 = f[14].trim(); got.add(n);
        }
        got.sort((a, b2) -> Long.compare(b2.score, a.score));
        return got;
    }
    void showNodes(List<Node> got, String note) {
        runOnUiThread(() -> { nodes.clear();
            // v0.2.5 显示池先做多样性(同/24最多4台), 不再按官方分截前60全是同一日本集群
            List<Node> picked = diverseSelect(got, Math.min(60, got.size()), 4, false);
            if (picked.size() < Math.min(60, got.size()))
                for (Node n : got) { if (picked.size() >= Math.min(60, got.size())) break; if (!picked.contains(n)) picked.add(n); }
            nodes.addAll(picked); render();
            status.setText("状态：" + note + "，共 " + got.size() + " 台显示前 " + nodes.size() + "，点测速挑最快");
            // v0.6.4 打开App不自动测速、不自动拉起WARP: 用户点一键连接/只测速才启动
            // (旧版自动测速在服务器连接活着时误报未连接+WARP与TUN探活打架)
            });
    }
    String readAll(java.io.InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String l; while ((l = r.readLine()) != null) sb.append(l).append('\n');
        } return sb.toString();
    }
    void loadSeedOrCache() {
        pool.execute(() -> {
            try {
                java.io.File cache = new java.io.File(getFilesDir(), "nodes.csv");
                SharedPreferences sp = getPreferences(MODE_PRIVATE);
                if (sp.getInt("cache_ver", 0) < 4) { cache.delete(); sp.edit().putInt("cache_ver", 4).apply(); }
                if (cache.exists() && cache.length() > 10000) {
                    List<Node> got = parseCsv(readAll(new java.io.FileInputStream(cache)));
                    if (got.size() >= 10) { long age=(System.currentTimeMillis()-sp.getLong("cache_time",0))/3600000; showNodes(got, "缓存清单"+(age>0?"（"+age+"小时前，后台保鲜中）":"")); return; }
                }
                List<Node> got = parseCsv(readAll(getAssets().open("seed.csv")));
                if (got.size() >= 10) showNodes(got, "内置清单快照 2026-12-20");
            } catch (Exception ignored) {}
        });
    }
    void refreshList() {
        loadSeedOrCache();
        pool.execute(() -> {
            for (String url : MIRRORS) {
                try {
                    if (url.contains("vpngate.csv")) {
                        JSONObject meta = new JSONObject(httpGet(url.replace("vpngate.csv", "vpngate.meta.json"), 8000));
                        if (meta.optDouble("generated_at", 0) <= SEED_EPOCH) continue;
                    }
                    String csv = httpGet(url, 8000);
                    List<Node> got = parseCsv(csv);
                    if (got.size() < 10) continue;
                    try { java.io.FileWriter w = new java.io.FileWriter(new java.io.File(getFilesDir(), "nodes.csv"));
                        w.write(csv); w.close(); getPreferences(MODE_PRIVATE).edit().putLong("cache_time",System.currentTimeMillis()).apply(); } catch (Exception ignored) {}
                    showNodes(got, "清单已更新");
                    return;
                } catch (Exception ignored) {}
            }
            runOnUiThread(() -> status.setText("状态：在线清单没拉到（国内常见），已用内置/缓存清单，照样测速连接"));
        });
    }
    long parseLong(String s) { try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; } }
    String countryCn(Node n) {
        try { String cn = new Locale("", n.countryCode).getDisplayCountry(Locale.CHINESE);
            if (cn != null && !cn.isEmpty() && !cn.equalsIgnoreCase(n.countryCode)) return cn; } catch (Exception ignored) {}
        return n.country;
    }
    // v0.2.5 节点多样性: 贪心选台, 同一/24硬上限 + 国家软惩罚, 防候选全是同一集群车轮战
    List<Node> diverseSelect(List<Node> poolNodes, int limit, int maxPerSubnet, boolean byQuality) {
        List<Node> rest = new ArrayList<>(poolNodes), out = new ArrayList<>();
        Map<String, Integer> subnetCnt = new HashMap<>(), countryCnt = new HashMap<>();
        while (out.size() < limit && !rest.isEmpty()) {
            Node bestN = null; double bestScore = -1e18;
            for (Node n : rest) {
                int sc = subnetCnt.getOrDefault(n.subnet24(), 0);
                if (sc >= maxPerSubnet) continue;
                double base = byQuality ? n.quality() : Math.log10(Math.max(10, n.score)) * 10 + n.portBonus() * 0.6; // v0.2.6 显示池也偏标准端口
                double s = base - sc * 14 - countryCnt.getOrDefault(n.countryKey(), 0) * 3.5
                    + (isFav(n) ? 1000 : 0);
                if (s > bestScore) { bestScore = s; bestN = n; }
            }
            if (bestN == null) break; // 剩余全被/24上限挡住
            out.add(bestN); rest.remove(bestN);
            subnetCnt.merge(bestN.subnet24(), 1, Integer::sum);
            countryCnt.merge(bestN.countryKey(), 1, Integer::sum);
        }
        return out;
    }
    List<Node> diverseSort(List<Node> poolNodes) { // 列表排序也做网段/国家惩罚(不丢节点)
        List<Node> out = diverseSelect(poolNodes, poolNodes.size(), Integer.MAX_VALUE, true);
        if (out.size() < poolNodes.size()) for (Node n : poolNodes) if (!out.contains(n)) out.add(n);
        return out;
    }
    void render() {
        adapter.clear(); displayNodes.clear();
        // v0.2.5 探活失败只降级不判死: 全部节点进列表, 按优选分+网段/国家惩罚多样性排序
        List<Node> dead = new ArrayList<>();
        List<Node> head = diverseSort(new ArrayList<>(nodes));
        for (Node n : head) { displayNodes.add(n); adapter.add(nodeLine(n)); }
        if (!dead.isEmpty()) {
            displayNodes.add(null);
            adapter.add((showUnreachable ? "▾ " : "▸ ") + "不可达 " + dead.size() + " 台（延迟 9999，点开/收起）");
            if (showUnreachable) for (Node n : dead) { displayNodes.add(n); adapter.add(nodeLine(n)); }
        }
        adapter.notifyDataSetChanged();
    }
    String nodeLine(Node n) {
// v0.3.0 延迟只显示探活实测值, 官方ping字段不再冒充延迟(真机截图1-4ms假延迟), 未测显示未测
String lat = (n.latency >= 0 && n.latency < 9999 && (n.probeState == 1 || n.probeState == 2))
? "实测延迟 " + n.latency + "ms"
: n.probeState == 4? "探活失败" + (n.failKind.isEmpty()? "": "(" + n.failKind + ")") + " · 未测"
: n.probeState == 3? "未探活 · 未测": "未测";
return (isFav(n)?"★ ":"") + flag(n.countryCode) + " " + countryCn(n) + " " + n.ip + " · " + n.proto().toUpperCase() + "/" + n.remotePort()
+ "\n宣告 " + (n.speed / 1000000) + " Mbps · 会话 " + n.sessions + " · " + lat + " · 优选分" + ((n.probeState==1||n.probeState==2)? "": "~") + Math.round(n.quality())
+ (n.probeFreshOk()? (n.probeState == 1? " · ✓可达": " · ✓探活"): "") + (n.authRejected && n.cooldownUntil > System.currentTimeMillis()? " · 会话满/认证拒·冷却30分钟": n.cooldownUntil > System.currentTimeMillis()? " · 冷却中": "")
+ (n.purity.isEmpty()? "": " · ")
+ (n.ip.equals(getPreferences(MODE_PRIVATE).getString("last_good",""))? " · ★上次可用": "");
}
 // v0.2.5 探活: TCP 恢复 connect 探活(已验证路径, 不再用硬重置包判TCP死活);
    // UDP 发 P_CONTROL_HARD_RESET_CLIENT_V2, 无回包不判死(标未探活混入候选, 连接失败快速换台兜底)
    // 包格式核对: [opcode7<<3|keyid0][session_id 8B][ack数组长度1B=0][packet_id 4B大端=0], 共14B
    // (ack长度>0 时才跟 ack ids + remote session_id; 首包 ack=0 故无此段)。桌面出口UDP被拦无法实测回包。
    static byte[] hardReset() { byte[] p = new byte[14]; p[0] = (byte) (7 << 3);
        new java.security.SecureRandom().nextBytes(p); p[0] = (byte) (7 << 3);
        p[9] = 0; p[10] = p[11] = p[12] = p[13] = 0; return p; }
    final java.util.concurrent.atomic.AtomicInteger failTimeout = new java.util.concurrent.atomic.AtomicInteger(),
        failRefused = new java.util.concurrent.atomic.AtomicInteger(), failNoReply = new java.util.concurrent.atomic.AtomicInteger(),
        failOther = new java.util.concurrent.atomic.AtomicInteger(), failSampled = new java.util.concurrent.atomic.AtomicInteger();
    void probeFail(Node n, String kind, int gen) { if (gen != probeGen) return; // 已取消的探活不计数
        n.failKind = kind;
        if (kind.equals("超时")) failTimeout.incrementAndGet();
        else if (kind.equals("拒绝")) failRefused.incrementAndGet();
        else if (kind.equals("无回包")) failNoReply.incrementAndGet();
        else failOther.incrementAndGet();
        if (failSampled.incrementAndGet() <= 5) log("探活失败采样 " + n.ip + " " + n.proto() + "/" + n.remotePort() + " " + kind);
    }
    // v0.2.5 同一/24探活串行+间隔, 防并发打同一集群被限速(真机47超时全灭教训)
    final ConcurrentHashMap<String, Object> subnetLocks = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Long> subnetLastProbeEnd = new ConcurrentHashMap<>();
    // v0.3.1 TCP 硬重置握手探活: 发 [2B长度][P_CONTROL_HARD_RESET_CLIENT_V2 opcode7],
    // 收到服务器 opcode8 回包才算真通, 返回全程实测延迟ms; 无回包/回包不对返回-1。
    // 桌面实测: 8台JP节点全回 len=26 opcode=8。本地TUN/代理假accept给不出这个回包。
    long hardResetTcp(Socket s, long t0, int budgetMs) throws Exception {
        long remain = budgetMs - (System.currentTimeMillis() - t0);
        if (remain < 300) return -1;
        s.setSoTimeout((int) remain);
        byte[] pkt = hardReset();
        java.io.OutputStream os = s.getOutputStream();
        os.write(new byte[]{(byte) (pkt.length >> 8), (byte) pkt.length});
        os.write(pkt); os.flush();
        java.io.InputStream in = s.getInputStream();
        byte[] hdr = new byte[2]; Forwarder.readFully(in, hdr, 0, 2);
        int len = ((hdr[0] & 255) << 8) | (hdr[1] & 255);
        if (len <= 0 || len > 2048) return -1;
        byte[] body = new byte[len]; Forwarder.readFully(in, body, 0, len);
        if ((body[0] >> 3) != 8) return -1; // P_CONTROL_HARD_RESET_SERVER_V2
        return System.currentTimeMillis() - t0;
    }
    // v0.3.1 探活 socket 绑物理网络(非VPN), 防连上自家/别家 TUN 回环假秒通
    android.net.Network physicalNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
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
    void bindPhysical(Socket s) {
        try { android.net.Network nw = physicalNetwork(); if (nw != null) nw.bindSocket(s); }
        catch (Throwable ignored) {}
    }
    void bindPhysical(java.net.DatagramSocket s) {
        try { android.net.Network nw = physicalNetwork(); if (nw != null) nw.bindSocket(s); }
        catch (Throwable ignored) {}
    }
    void probeNode(Node n, int gen) {
        Object lock = subnetLocks.computeIfAbsent(n.subnet24(), k -> new Object());
        synchronized (lock) {
            long wait = subnetLastProbeEnd.getOrDefault(n.subnet24(), 0L) + 350 - System.currentTimeMillis();
            if (wait > 0) try { Thread.sleep(wait); } catch (InterruptedException e) { return; }
            try { if (gen == probeGen) probeNodeInner(n, gen); }
            finally { subnetLastProbeEnd.put(n.subnet24(), System.currentTimeMillis()); }
        }
    }
    void probeNodeInner(Node n, int gen) {
        long t0 = System.currentTimeMillis();
        // v0.2.8 保存上一轮结果: 本轮被取消(连接开始)时恢复, 不许把上一轮探活通过清零
        boolean prevOk = n.probeOk; int prevState = n.probeState, prevMode = n.probeMode; long prevLatency = n.latency, prevOkAt = n.probeOkAt; String prevFail = n.failKind;
        n.failKind = "";
 if (!probeDirectFallback && (warp == null || !warp.ready)) { // v0.5.8 免费连接探活走WARP链式, 未就绪不探
    // v0.3.2 WARP未就绪探活直接跳过, 不标失败不浪费(恢复上一轮结果在函数尾统一处理需gen失效才触发, 这里手动恢复)
    n.probeOk = prevOk; n.probeState = prevState; n.probeMode = prevMode; n.latency = prevLatency; n.probeOkAt = prevOkAt; n.failKind = prevFail;
    return;
 } else if (!probeDirectFallback && warp != null && warp.ready && n.proto().startsWith("tcp")) {
// v0.3.1 WARP链式探活必须完成 OpenVPN 硬重置握手才算通过: Mihomo 的 SOCKS 回复是
// 乐观的(先回成功再拨号), v0.3.0真机探活0-1ms全通过但实际拨号全超时, 全是假阳性。
Socket s = warp.socksConnect(n.ip, n.remotePort(), 5000);
if (s == null) { n.latency = -1; n.probeOk = false; n.probeState = 4; probeFail(n, "链式SOCKS失败", gen); }
else { activeProbeSockets.add(s);
  try { long lat = hardResetTcp(s, t0, 6000);
    if (lat >= 5) { n.latency = lat; n.probeOk = true; n.probeState = 1; n.probeMode = 1; n.probeOkAt = System.currentTimeMillis(); }
    else if (lat >= 0) { n.latency = -1; n.probeOk = false; n.probeState = 4; probeFail(n, "延迟异常" + lat + "ms疑本地拦截", gen); }
    else { n.latency = -1; n.probeOk = false; n.probeState = 4; probeFail(n, "链式握手无响应", gen); }
  } catch (Exception e) { n.latency = -1; n.probeOk = false; n.probeState = 4; probeFail(n, "链式握手无响应", gen); }
  finally { try { s.close(); } catch (Exception ignored) {} } }
} else if (n.proto().startsWith("tcp")) {
// v0.3.1 直连探活同样要硬重置握手回包: 只 connect 成功会被本地 TUN/代理拦截
// 假装秒通(v0.3.0真机13:03直连探活22台0-4ms), 且 socket 绑物理网络绕开 TUN 回环。
Socket sock = new Socket(); activeProbeSockets.add(sock);
            try (Socket s = sock) {
                bindPhysical(s);
                s.connect(new InetSocketAddress(n.ip, n.remotePort()), 3500);
                long lat = hardResetTcp(s, t0, 5000);
                if (lat >= 5) { n.latency = lat; n.probeOk = true; n.probeState = 1; n.probeMode = 0; n.probeOkAt = System.currentTimeMillis(); }
                else if (lat >= 0) { n.latency = -1; n.probeOk = false; n.probeState = 4; probeFail(n, "延迟异常" + lat + "ms疑本地拦截", gen); }
                else { n.latency = -1; n.probeOk = false; n.probeState = 4; probeFail(n, "握手无响应", gen); }
            } catch (java.net.SocketTimeoutException e) { n.latency = -1; n.probeOk = false; n.probeState = 4; probeFail(n, "超时", gen); }
              catch (java.net.ConnectException e) { n.latency = -1; n.probeOk = false; n.probeState = 4; probeFail(n, "拒绝", gen); }
              catch (Exception e) { n.latency = -1; n.probeOk = false; n.probeState = 4; probeFail(n, "其他:" + e.getClass().getSimpleName(), gen); }
        } else {
            try (java.net.DatagramSocket s = new java.net.DatagramSocket()) { activeProbeSockets.add(s);
                bindPhysical(s);
                s.setSoTimeout(3500); byte[] pkt = hardReset();
                s.send(new java.net.DatagramPacket(pkt, pkt.length, new InetSocketAddress(n.ip, n.remotePort())));
                byte[] buf = new byte[2048]; java.net.DatagramPacket r = new java.net.DatagramPacket(buf, buf.length);
                s.receive(r);
                long ulat = System.currentTimeMillis() - t0;
                if (r.getLength() > 0 && (buf[0] >> 3) == 8 && ulat >= 5) { n.probeOk = true; n.probeState = 2; n.probeMode = 0; n.latency = ulat; n.probeOkAt = System.currentTimeMillis(); }
                else if (r.getLength() > 0 && (buf[0] >> 3) == 8) { n.probeState = 4; n.probeOk = false; n.latency = -1; probeFail(n, "延迟异常" + ulat + "ms疑本地拦截", gen); }
                else { n.probeState = 3; n.probeOk = false; n.latency = -1; probeFail(n, "无回包", gen); } // 回包非opcode8也不判死
            } catch (java.net.SocketTimeoutException e) { n.probeState = 3; n.probeOk = false; n.latency = -1; probeFail(n, "无回包", gen); }
              catch (Exception e) { n.probeState = 3; n.probeOk = false; n.latency = -1; probeFail(n, "其他:" + e.getClass().getSimpleName(), gen); }
        }
        activeProbeSockets.removeIf(c -> { try { return c instanceof Socket ? ((Socket) c).isClosed() : ((java.net.DatagramSocket) c).isClosed(); } catch (Exception e) { return true; } });
        if (gen != probeGen) { n.probeOk = prevOk; n.probeState = prevState; n.probeMode = prevMode; n.latency = prevLatency; n.probeOkAt = prevOkAt; n.failKind = prevFail; return; } // v0.2.8 已取消: 恢复上一轮结果, 不清零
        if (n.probeOk && n.cooldownUntil <= System.currentTimeMillis()) n.failed = false;
    }
    void cancelProbes(String why) { // v0.2.6 开始连接立即取消探活, 不抢网络
        probeGen++;
        for (java.io.Closeable c : activeProbeSockets) try { c.close(); } catch (Exception ignored) {}
        activeProbeSockets.clear();
        log("已取消探活任务（" + why + "）");
    }
    static final int PROBE_CONCURRENCY = 6, PROBE_LIMIT = 24; // v0.2.6 只测精选前24台/并发6/3.5秒超时, 总时长<20秒(真机88台探活近50秒教训)
 void speedTest() {
if (ConnState.active() || connected || current != null || serverConnected || serverCurrent != null) {
    log("已有连接/隧道保持中，跳过免费测速（不覆盖连接状态，断开后再测）"); toast("已连接中，先断开再测速"); return; } // v0.6.4
if (nodes.isEmpty()) { toast("清单还没出来"); return;}
if (warp == null || !warp.ready) { // v0.5.8 免费连接先起WARP前置, 探活走链式; 全通道失败回退直连探活
status.setText("状态：WARP 前置注册/启动中…");
ensureWarpThen(this::speedTest, () -> { if (warp != null) warp.stop(); log("WARP 全通道失败，停内核，探活自动回退直连（本次走直连）"); speedTestDirect(true);});
return;}
speedTestDirect(false);
}
void speedTestDirect() { speedTestDirect(false); }
void speedTestDirect(boolean directFallback) {
        // v0.3.2 WARP未就绪不跑探活(真机20:24切Tab后探活全超时浪费): 先就绪再链式探活
        if (!directFallback && (warp == null || !warp.ready)) {
            status.setText("状态：WARP 前置注册/启动中，就绪后再探活…");
            ensureWarpThen(this::speedTest, () -> { if (warp != null) warp.stop();
                log("WARP 全通道失败，停内核，探活自动回退直连（本次走直连）"); speedTestDirect(true); });
            return;
        }
        final int gen = ++probeGen; // 新一轮探活自动作废旧一轮
        for (java.io.Closeable c : activeProbeSockets) try { c.close(); } catch (Exception ignored) {}
        activeProbeSockets.clear();
        // v0.2.8 新一轮探活完成前保留上一轮探活通过(10分钟内)供连接队列使用, 只清过期/未通过的
        probeDirectFallback = directFallback;
        final int probeModeNow = !directFallback ? 1 : 0; // v0.5.8 链式探活记mode1, 回退直连记mode0
        long retained = nodes.stream().filter(x -> x.probeFreshOkFor(probeModeNow)).count();
        for (Node n : nodes) if (!n.probeFreshOkFor(probeModeNow)) { n.probeOk = false; n.probeState = 0; n.latency = -1; }
        if (retained > 0) log("保留上一轮探活通过 " + retained + " 台（10分钟内有效），新一轮完成前连接队列照用");
        // v0.2.6 只探活精选前24台(优选分含端口权重+多样性), 其余不测不判死
        // v0.3.1 链式只用TCP节点(转发器是TCP, UDP节点不入链式探活/队列); 回退直连含UDP
        List<Node> src = new ArrayList<>(nodes);
        if (!directFallback) src.removeIf(x -> !x.proto().startsWith("tcp"));
        final List<Node> targets = diverseSelect(src, Math.min(PROBE_LIMIT, src.size()), 3, true);
        status.setText("状态：测速中（精选" + targets.size() + "台探活，标准端口优先）…");
        showUnreachable = false;
        failTimeout.set(0); failRefused.set(0); failNoReply.set(0); failOther.set(0); failSampled.set(0);
        final java.util.concurrent.Semaphore sem = new java.util.concurrent.Semaphore(PROBE_CONCURRENCY);
        final java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger(targets.size());
        final long t0 = System.currentTimeMillis();
        for (Node n : targets) { pool.execute(() -> { // v0.2.8 不预清目标节点, 取消时由probeNodeInner恢复上一轮结果
            if (gen != probeGen) return;
            try { sem.acquire(); } catch (InterruptedException e) { return; }
            try { if (gen == probeGen) probeNode(n, gen); } finally { sem.release(); }
            if (gen != probeGen) return;
            if (left.decrementAndGet() == 0) runOnUiThread(() -> {
                if (gen != probeGen) return;
                speedTested = true; speedTestedFlag = true;
                long tcpOk = targets.stream().filter(x -> x.probeState == 1).count();
                long udpOk = targets.stream().filter(x -> x.probeState == 2).count();
                long unprobed = targets.stream().filter(x -> x.probeState == 3).count();
                long dead = targets.stream().filter(x -> x.probeState == 4).count();
                render();
                log("探活汇总(精选" + targets.size() + "台, 耗时" + (System.currentTimeMillis() - t0) / 1000 + "秒) TCP可达" + tcpOk
                    + " UDP探活" + udpOk + " 未探活" + unprobed + " 失败降级" + dead
                    + "；探活通过节点: " + targets.stream().filter(x -> x.probeOk).map(x -> x.ip + "(" + x.latency + "ms)").reduce((a, b2) -> a + ", " + b2).orElse("无")
                    + "；失败原因 超时" + failTimeout.get() + " 拒绝" + failRefused.get() + " 无回包" + failNoReply.get() + " 其他" + failOther.get());
                if (tcpOk + udpOk == 0) { // v0.2.6 探活全灭明示, 不误导成节点全死
                    status.setText("状态：当前网络探活全灭，按端口与官方分尝试连接（443/995等标准端口优先）");
                    log("当前网络探活全灭，按端口与官方分尝试连接");
                } else if (!ConnState.active() && !connected && current == null) status.setText("状态：测速完成，TCP可达 " + tcpOk + " 台，UDP探活 " + udpOk + " 台，未探活 " + unprobed + " 台，探活失败降级 " + dead + " 台（仍可连）"); // v0.6.4 测速文案不覆盖连接状态
                if (pendingFreeAuto) { pendingFreeAuto = false; Node bn = best();
                    if (bn != null) { status.setText("状态：已挑好最快节点，正在连接…"); connect(bn); }
                    else { toast("这次没挑到能连的节点，再点一次大按钮试试"); if (freeAutoBtn != null) freeAutoBtn.setText("🚀 一键连接（自动选最快）"); } }
            }); else runOnUiThread(this::render);
        }); }
    }
    // v0.2.7 候选队列强制分层: 探活通过(state1/2)全部排最前(延迟升序/优选分降序),
    // 其余按多样性精选补满; 443保证只在补位段插入, 不许顶掉探活通过
    // (真机v0.2.6: 探活汇总TCP可达3台, 队列却显示探活通过0台且首台是探活失败节点)
    List<Node> aliveSorted(boolean warpQueue) { // v0.5.8 链式队列只入TCP, 直连队列含UDP
        long now = System.currentTimeMillis();
        List<Node> poolNodes = new ArrayList<>();
        for (Node n : nodes) if (n.cooldownUntil <= now && (!warpQueue || n.proto().startsWith("tcp"))) poolNodes.add(n);
        if (poolNodes.isEmpty()) for (Node n : nodes) if (!warpQueue || n.proto().startsWith("tcp")) poolNodes.add(n); // 全冷却也不许空队列
        if (poolNodes.isEmpty()) poolNodes.addAll(nodes);
        List<Node> probedOk = new ArrayList<>(), rest = new ArrayList<>();
        for (Node n : poolNodes) (n.probeFreshOkFor(warpQueue ? 1 : 0) ? probedOk : rest).add(n);
        probedOk.sort((a, b2) -> {
            long la = a.latency >= 0 ? a.latency : Long.MAX_VALUE, lb = b2.latency >= 0 ? b2.latency : Long.MAX_VALUE;
            int c = Long.compare(la, lb);
            return c != 0 ? c : Double.compare(b2.quality(), a.quality());
        });
        List<Node> out = new ArrayList<>();
        for (Node n : probedOk) { if (out.size() >= MAX_ATTEMPTS) break; out.add(n); }
        if (out.size() < MAX_ATTEMPTS) {
            int need = MAX_ATTEMPTS - out.size();
            List<Node> fill = diverseSelect(rest, need, 2, true);
            if (fill.size() < Math.min(need, rest.size())) { // 网段太单一时逐级放宽上限补满
                for (int cap = 3; cap <= 6 && fill.size() < need; cap++) {
                    List<Node> more = diverseSelect(rest, need, cap, true);
                    if (more.size() > fill.size()) fill = more;
                }
            }
            out.addAll(fill);
            // v0.2.6 队列保证含2台443节点, 只在补位段操作(探活通过段不动)
            long c443 = out.stream().filter(x -> x.remotePort() == 443).count();
            if (c443 < 2) {
                List<Node> cand = new ArrayList<>();
                for (Node n : rest) if (n.remotePort() == 443 && !out.contains(n)) cand.add(n);
                cand.sort((a, b2) -> Double.compare(b2.quality(), a.quality()));
                for (Node n : cand) {
                    if (c443 >= 2) break;
                    if (out.size() >= MAX_ATTEMPTS) { // 顶掉补位段队尾非443非收藏
                        boolean removed = false;
                        for (int i = out.size() - 1; i >= probedOk.size() && i >= 0; i--)
                            if (out.get(i).remotePort() != 443 && !isFav(out.get(i))) { out.remove(i); removed = true; break; }
                        if (!removed) break;
                    }
                    out.add(Math.min(out.size(), (int) Math.min(probedOk.size(), MAX_ATTEMPTS) + (c443 == 0 ? 1 : 3)), n); c443++;
                }
            }
        }
        return out;
    }
    Node best() { List<Node> a = aliveSorted(true); return a.isEmpty() ? null : a.get(0); } // 连最快走WARP链式优先, 只挑TCP
    void purity(Node n) {
        pool.execute(() -> {
            try {
                JSONObject j = new JSONObject(httpGet("http://ip-api.com/json/" + n.ip + "?fields=status,country,city,isp,as,proxy,hosting,mobile"));
                String type = j.optBoolean("hosting") ? "机房" : j.optBoolean("mobile") ? "移动网络" : "疑似住宅";
                n.purity = type + (j.optBoolean("proxy") ? "·代理标记" : "") + " " + j.optString("as");
                runOnUiThread(() -> { render(); toast(n.ip + " " + n.purity + "\n" + j.optString("isp")); });
            } catch (Exception e) { runOnUiThread(() -> toast("纯净度查询失败")); }
        });
    }
 void connect(Node n) {
if (autoBusy) cancelAuto("切到免费连接手动连接, 取消一键连接");
stopServer("切换到免费连接, 停服务器配对");
// v0.5.8 免费连接自动WARP优先: TCP节点先链式, WARP全败/链式全败自动回退直连同队列;
// 手动点的UDP节点链式转发不了, 直接直连该节点并明示(不擅自换节点)
connMode = n.proto().startsWith("tcp") ? 1 : 0;
directFallbackDone = connMode == 0;
if (connMode == 0) log("手动选的 " + n.ip + " 是UDP节点，WARP链式转发只走TCP，本次走直连");
cancelProbes("开始连接"); // v0.2.6 连接中不再跑探活抢网络
        manualStop = false; everConnected = false; reconnects = 0; chainEofStreak = 0; chainEofNodes.clear(); warpChannelRestarts = 0; // v0.5.6 新一轮连接重置换通道账
        attemptQueue.clear(); attemptQueue.add(n);
        for (Node x : aliveSorted(connMode == 1)) { if (attemptQueue.size() >= MAX_ATTEMPTS) break;
            if (x != n) attemptQueue.add(x); } // v0.2.5 队列上限12台精选, 不要60台同集群车轮战
        attemptsLeft = MAX_ATTEMPTS;
        long probed = attemptQueue.stream().filter(x -> x.probeOk).count();
        long unprobed = attemptQueue.stream().filter(x -> x.probeState == 3).count();
        long degraded = attemptQueue.stream().filter(x -> x.probeState == 4).count();
        long subnets = attemptQueue.stream().map(Node::subnet24).distinct().count();
        long countries = attemptQueue.stream().map(Node::countryKey).distinct().count();
        long probedTotal = nodes.stream().filter(x -> x.probeFreshOkFor(connMode)).count(); // v0.3.1 按连接模式认探活
        StringBuilder probedIps = new StringBuilder();
        for (Node x : attemptQueue) if (x.probeFreshOkFor(connMode))
            probedIps.append(probedIps.length() == 0 ? "" : ", ").append(x.ip).append("(").append(x.latency).append("ms)");
        lastExitIp = null; if (exitView != null) { exitView.setVisibility(View.VISIBLE); exitView.setText("节点IP：" + n.ip + "（出口NAT可能不同）"); }
        log("准备连接[" + (connMode == 1 ? "WARP链式优先，失败自动回退直连" : "直连") + "] " + countryCn(n) + " " + n.ip + " " + n.proto() + "/" + n.remotePort()
            + "，候选队列精选 " + attemptQueue.size() + " 台（探活通过 " + probed + "/" + probedTotal + "台入队排最前，未探活UDP " + unprobed
            + "，失败降级 " + degraded + "，覆盖 " + subnets + " 个网段/" + countries + " 个国家）"
            + (probed > 0 ? "；探活通过节点: " + probedIps : "；无探活通过节点入队"));
 Intent prep = VpnService.prepare(this);
if (prep!= null) { pending = n; log("需要系统 VPN 授权，弹授权框"); startActivityForResult(prep, 7); return;}
log("VPN 授权已就绪");
if (connMode == 1 && (warp == null ||!warp.ready)) {
status.setText("状态：WARP 前置注册/启动中…");
ensureWarpThen(() -> startAttempt(attemptQueue.poll()),
() -> { connMode = 0; if (warp != null) warp.stop(); directFallbackDone = true; log("WARP 全通道失败，停内核自动回退直连同节点队列（后台不再轮试），本次走直连"); startAttempt(attemptQueue.poll());});
return;}
startAttempt(attemptQueue.poll());
    }
    Node pending;
    @Override protected void onActivityResult(int req, int res, Intent d) {
        super.onActivityResult(req, res, d);
if (req == 7 && res == RESULT_OK && pending!= null) { log("VPN 授权通过"); pending = null;
if (connMode == 1 && (warp == null ||!warp.ready)) ensureWarpThen(() -> startAttempt(attemptQueue.poll()),
() -> { connMode = 0; if (warp != null) warp.stop(); directFallbackDone = true; log("WARP 全通道失败，停内核自动回退直连同节点队列（后台不再轮试），本次走直连"); startAttempt(attemptQueue.poll());});
else startAttempt(attemptQueue.poll());}
        else if (req == 7) { log("VPN 授权被拒 result=" + res); toast("需要 VPN 权限才能连接"); }
        else if (req == 8 && res == RESULT_OK && pendingAuto) { log("[一键连接] VPN授权通过, 开始测速选最快"); pendingAuto = false; beginAutoConnect(); }
        else if (req == 8 && res == RESULT_OK && pendingServer != null) { log("[服务器配对] VPN授权通过"); Server.SubNode sn = pendingServer; pendingServer = null; launchServer(sn); }
        else if (req == 8) { log("[服务器配对] VPN授权被拒 result=" + res + "（没点允许，或已有其他VPN占用），连接取消"); pendingServer = null; pendingAuto = false; toast("需要 VPN 权限才能连接"); }
    }
    String block(String cfg, String tag) {
        int a = cfg.indexOf("<" + tag + ">"), b = cfg.indexOf("</" + tag + ">");
        return (a >= 0 && b > a) ? cfg.substring(a, b + tag.length() + 3) : null;
    }
    Node nextCandidate() { long now = System.currentTimeMillis(); Node n;
        while ((n = attemptQueue.poll()) != null) if (n.cooldownUntil <= now) return n;
        for (Node x : aliveSorted(connMode == 1)) if (x != current && x.cooldownUntil <= now) return x; return null; }
    // v0.2.3 单飞状态机: 新连接先停旧服务, 等旧实例 DISCONNECTED(或2秒超时)才放行, generation 丢弃旧回调
    void startAttempt(Node n) {
        if (manualStop) return;
        if (n == null || attemptsLeft-- <= 0) { pendingLaunch = null; svcActive = false; closeForwarder();
            // v0.5.8 链式整轮没连上: 自动回退直连重走队列(含UDP), 只回退一次防循环
            if (connMode == 1 && !everConnected && !directFallbackDone && !manualStop) {
                directFallbackDone = true; connMode = 0;
                if (warp != null) warp.stop();
                for (Node x : nodes) { x.failed = false; x.cooldownUntil = 0; }
                attemptQueue.clear(); attemptQueue.addAll(aliveSorted(false));
                attemptsLeft = MAX_ATTEMPTS;
                log("WARP链式候选试完仍未连上，自动回退直连重走节点队列（清冷却含UDP），本次走直连");
                status.setText("状态：WARP链式失败，已回退直连…");
                startAttempt(attemptQueue.poll());
                return;
            }
            log("候选节点试完仍未连上，刷新清单/换网络再试"); status.setText("状态：连接失败，候选节点已试完"); return; }
        final int gen = ++connGen;
        current = n; connected = false;
        if (svcActive) {
            pendingLaunch = n; pendingGen = gen;
            log("停旧连接等断开后再连 " + n.ip + "（gen=" + gen + "）");
            stopOvpn();
            handler.postDelayed(() -> { if (pendingLaunch == n && pendingGen == gen && gen == connGen && !manualStop) {
                pendingLaunch = null; log("等旧连接断开超时2秒，强制放行 " + n.ip); launch(n, gen); } }, 2000);
        } else launch(n, gen);
    }
    void closeForwarder() { if (forwarder != null) { forwarder.close(); forwarder = null; } }
    void launch(Node n, final int gen) {
        svcActive = true;
        status.setText("状态：连接中 " + countryCn(n) + " " + n.ip + " …");
        String raw = n.configText(), proto = n.proto();
        String ca = block(raw, "ca"), cert = block(raw, "cert"), key = block(raw, "key");
boolean viaWarp = connMode == 1 && warp!= null && warp.ready && proto.startsWith("tcp");
        String remoteHost = n.ip; int remotePort = n.remotePort();
        closeForwarder(); // 换台重建转发器, 旧转发目标作废
        if (viaWarp) {
            // v0.3.1 ovpn3不支持socks-proxy选项(真机option_error), 改本地TCP转发器:
            // ovpn连127.0.0.1转发端口, 转发器经SOCKS(WARP前置)拨号到家宽节点
            forwarder = new Forwarder(this::log, n.ip, n.remotePort(), warp.socksPort);
            int fp = forwarder.start();
            if (fp > 0) { remoteHost = "127.0.0.1"; remotePort = fp; }
            else { viaWarp = false; closeForwarder(); log("本地转发启动失败，本台回退直连"); }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("client\ndev tun\nproto ").append(proto.startsWith("tcp") ? "tcp" : "udp").append("\n");
        sb.append("remote ").append(remoteHost).append(" ").append(remotePort).append("\n");
        sb.append("cipher AES-128-CBC\ndata-ciphers AES-128-CBC\nauth SHA1\nauth-user-pass\n");
        viaWarpCurrent = viaWarp;
        // v0.3.6 WARP链式tun-mtu降1200/mssfix1160(桌面1400数据面通, 手机H2 connect-ip净荷面更窄, 先降一档排除大包黑洞; 直连保持1400)
        if (viaWarp) sb.append("tun-mtu 1200\nmssfix 1160\n");
        else sb.append("tun-mtu 1400\nmssfix 1360\n");
        sb.append("ping 3\npull-filter ignore \"ping-restart\"\nping-restart 45\n");
        if (ca != null) sb.append(ca).append("\n");
        if (cert != null) sb.append(cert).append("\n");
        if (key != null) sb.append(key).append("\n");
        log("发起连接" + (viaWarp? "（WARP链式）": "（直连）") + " " + n.ip + " proto=" + proto + " port=" + n.remotePort()
            + " cipher=AES-128-CBC auth=SHA1 user=vpn ca=" + (ca == null ? "缺!" : ca.length())
            + " cert=" + (cert == null ? "缺!" : cert.length()) + " key=" + (key == null ? "缺!" : key.length())
            + "，进度式超时: 8秒无进展换台/有进展延长至20秒（gen=" + gen + "）");
        startLogcat();
        Intent svc = new Intent(this, OvpnService.class);
        svc.setAction(OvpnService.ACTION_START);
        svc.putExtra("config", sb.toString()); svc.putExtra("gen", gen);
        svc.putExtra("connMode", connMode); svc.putExtra("ip", n.ip);
        svc.putExtra("country", countryCn(n)); svc.putExtra("cc", n.countryCode); svc.putExtra("purity", n.purity); // v0.6.4 服务侧记状态
 svc.putExtra("excludeIps", String.join(",", Warp.allEndpointIps())); // v0.3.2 全部候选端点/32绕开TUN防回环(直连也带, TUN已起时WARP的WG UDP不被吞)
        svc.putExtra("chinaDirect", ChinaDirect.enabled(this)); // v0.6.5 国内直连开关
        log("[国内直连] " + (ChinaDirect.enabled(this)
                ? "开（免费模式按IP分流: 国内IP不进隧道直走本地网络）" : "关（全部走家宽）"));
        try { if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
              log("已启动自研 OvpnService（ovpn3 直调，legacy 算法开）"); }
        catch (Throwable t) { log("启动 OvpnService 异常：" + t); }
        launchAtMs = System.currentTimeMillis(); pushStartMs = 0;
        connDeadlineMs = launchAtMs + CONNECT_TIMEOUT_MS;
        armConnectTimeout(n, gen); // v0.2.5 进度式超时(见 noteProgress)
    }
    volatile boolean logcatOn = false; final java.util.HashSet<String> seenLog = new java.util.HashSet<>();
    void startLogcat() {
        if (logcatOn) return; logcatOn = true;
        new Thread(() -> {
            try {
                // v0.2.7 只抓本次连接开始后的新日志: -T 时间戳截断, 不重放上一进程gen1-25旧缓冲污染判断
                String since = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
                Process pr = Runtime.getRuntime().exec(new String[]{"logcat","-T",since,"-v","brief","-s","LaobingOvpn:D","VpnStatusLog:D","OpenVPN:D","OpenVPNService:D","*:S"});
                try (BufferedReader r = new BufferedReader(new InputStreamReader(pr.getInputStream()))) {
                    String l; while ((l = r.readLine()) != null) {
                        if (l.contains("beginning of")) continue;
                        String key = l.trim(); if (key.isEmpty() || !seenLog.add(key)) continue;
                        if (seenLog.size() > 4000) seenLog.clear();
                        log("内核 " + key);
                    }
                }
            } catch (Throwable t) { log("logcat 读取失败：" + t); }
            logcatOn = false;
        }).start();
        log("已开启内核详细日志抓取（logcat -T 本次连接起，不重放旧日志）");
    }
    volatile int heartbeatGen = 0;
    static final String[] PROBE_URLS = {"https://api.ipify.org", "https://icanhazip.com", "https://ifconfig.me/ip"};
    // v0.5.4 本App已排除出TUN(子进程防捕获), 自检/回读/保活/吞吐必须显式绑VPN网络才测的是隧道;
    // 绑不到VPN网络时回退默认路由并在日志明示(此时测的是直连, 结果只作参考不判死)。
    android.net.Network vpnNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            for (android.net.Network nw : cm.getAllNetworks()) {
                android.net.NetworkCapabilities cap = cm.getNetworkCapabilities(nw);
                if (cap != null && cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) return nw;
            }
        } catch (Exception ignored) {}
        return null;
    }
    String httpGetTun(String url, int timeoutMs) throws Exception {
        android.net.Network vpn = vpnNetwork();
        if (vpn == null) throw new java.io.IOException("未找到VPN网络, 不走物理路径冒充隧道出口");
        HttpURLConnection c = (HttpURLConnection) vpn.openConnection(new URL(url));
        c.setConnectTimeout(timeoutMs); c.setReadTimeout(timeoutMs + 10000); c.setRequestProperty("User-Agent", "LaobingHomeIP/0.1");
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            String l; while ((l = r.readLine()) != null) sb.append(l).append('\n');
        } return sb.toString();
    }
    static boolean isEperm(Throwable e) { String m = String.valueOf(e); return m.contains("EPERM") || m.contains("Operation not permitted"); }
    String probeExit() { for (String u : PROBE_URLS) { try { String ip = httpGetTun(u, 4000).trim();
        if (ip.matches("[0-9.]+")) return ip; } catch (Exception e) { if (isEperm(e)) probeEperm = true; } } return null; }
    // 服务器模式真回读: 本App被排除出TUN, 绑VPN网络必EPERM; 改经自家mihomo混合口
    // 127.0.0.1:17893(HTTP代理)请求IP查询源, 出站走当前节点, 拿到的就是实际出口
    // (直连=服务器IP, 家宽=家宽出口)。localhost不进TUN, 不触发EPERM。
    String probeExitViaProxy() {
        java.net.Proxy proxy = new java.net.Proxy(java.net.Proxy.Type.HTTP,
            new java.net.InetSocketAddress("127.0.0.1", 17893));
        for (String u : PROBE_URLS) { try {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection(proxy);
            c.setConnectTimeout(4000); c.setReadTimeout(6000);
            c.setRequestProperty("User-Agent", "LaobingHomeIP/0.1");
            String ip;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                ip = r.readLine();
            }
            if (ip != null && ip.trim().matches("[0-9.]+")) return ip.trim();
        } catch (Exception ignored) {} }
        return null;
    }
    String probeExitRouted() {
        if (connMode == 2) { String ip = probeExitViaProxy(); if (ip != null) return ip; }
        return probeExit(); // 免费模式无本地代理代表最终出口, 只能绑VPN网络(EPERM则无法判定)
    }
    String probeExitPhysical() { for (String u : PROBE_URLS) { try { // v0.5.5 不绑定的物理路径, 只作参考标注
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(4000); c.setReadTimeout(6000);
        String ip; try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) { ip = r.readLine(); }
        if (ip != null && ip.trim().matches("[0-9.]+")) return ip.trim(); } catch (Exception ignored) {} } return null; }
    void startHeartbeat() {
        final int gen = ++heartbeatGen;
        new Thread(() -> {
            int fails = 0; boolean epermLogged = false; // v0.5.7 EPERM只打一次, 不每10秒刷屏
            while (connected && gen == heartbeatGen) {
                try { Thread.sleep(10000); } catch (InterruptedException e) { return; }
                if (!connected || gen != heartbeatGen) return;
                probeEperm = false; String ip = probeExitRouted(); // 服务器走本地混合口真回读, 免费绑VPN网络, 防单站被墙/限流误判
                if (ip == null && probeEperm) { exitReadFailed = true; runOnUiThread(this::updateCard);
                    if (!epermLogged) { epermLogged = true; log("保活探活无法判定（绑VPN网络EPERM，本App已排除出TUN），不判死不换台；出口请浏览器核对（后续同类不再刷屏）"); } fails = 0; continue; }
                if (ip != null) { if (fails > 0) log("保活探活恢复, 出口 " + ip); fails = 0; lastExitIp = ip; exitReadFailed = false; ConnState.setExit(ip);
                    runOnUiThread(() -> { exitView.setVisibility(View.VISIBLE); exitView.setText("出口 IP：" + ip); }); }
                else { log("保活探活失败 x" + (++fails) + "/3（三源全不通才计数）");
                    if (fails >= 3 && connected && gen == heartbeatGen && !manualStop) {
                        if (connMode == 2) { log("[服务器配对] 保活探活连续3次失败, 通道可能已死, 建议换一个协议节点重连(或断开再测速)");
                            runOnUiThread(() -> { status.setText("状态：[服务器配对] 通道无响应，建议换协议重连"); toast("服务器通道无响应，换一个协议节点试试"); });
                            fails = 0; continue; }
                        log("探活连续3次失败, 判定数据通道已死, 主动断开换台");
                        connected = false; cooldown(current); runOnUiThread(() -> startAttempt(nextCandidate()));
                        return; } }
            }
        }, "laobing-heartbeat").start();
        log("保活探活已启动（每10秒三源探活, 连失3次自动换台）");
    }
    // v0.3.6 CONNECTED后数据面自检: 真机v0.3.5控制面通数据面全死(DNS/1.1.1.1全超时)等45秒保活才换台。
    // 经TUN测 DNS-UDP 8.8.8.8:53 / TCP 1.1.1.1:443 / TCP 8.8.8.8:53, 1s/4s/8s三轮, 全灭判定数据面死立即换台。
    void dataPlaneCheck(final int gen, final Node n) {
        if (n == null) return;
        new Thread(() -> {
            for (int round = 0; round < 3; round++) {
                try { Thread.sleep(round == 0 ? 1000 : 3500); } catch (InterruptedException e) { return; }
                if (gen != connGen || !connected || manualStop) return;
                StringBuilder res = new StringBuilder();
                if (round == 0) log("数据面自检路径: " + (vpnNetwork() != null
                    ? "绑VPN网络测隧道(本App已排除出TUN, 子进程绕行物理网)"
                    : "⚠未找到VPN网络, 自检走默认路由(直连参考, 不判隧道死活)"));
                int dnsI = dnsUdpProbe(), tcp1I = tcpProbe("1.1.1.1", 443), tcp2I = tcpProbe("8.8.8.8", 53);
                boolean dns = dnsI > 0, tcp1 = tcp1I > 0, tcp2 = tcp2I > 0;
                res.append("DNS-UDP=").append(dns ? "通" : "死")
                   .append(" TCP1.1.1.1:443=").append(tcp1 ? "通" : "死")
                   .append(" TCP8.8.8.8:53=").append(tcp2 ? "通" : "死");
                if (dnsI < 0 || tcp1I < 0 || tcp2I < 0) { dataPlaneUnknown = true; // v0.5.5 EPERM无法判定
                    log("数据面自检无法判定（绑VPN网络EPERM：本App已排除出TUN，系统不许被排除的App绑VPN网络），不换台不冷却节点；已连接"+(viaWarpCurrent?"（WARP链式）":"（直连）")+"，出口请用浏览器打开 ip 查询站核对（节点 "+n.ip+"，VPNGate NAT出口可能与节点IP不同属正常，以浏览器为准）");
                    checkExit(); runOnUiThread(this::updateCard); return; }
                if (dns || tcp1 || tcp2) { dataPlaneOk = true; dataPlaneUnknown = false;
                    log("数据面自检通过（第" + (round + 1) + "轮）: " + res + "，出口应为家宽节点 " + n.ip + "（" + countryCn(n) + "），回读核对中");
                    checkExit(); runOnUiThread(this::updateCard); return; }
                log("数据面自检第" + (round + 1) + "/3轮全灭: " + res + (round < 2 ? "，再探" : ""));
            }
            if (gen != connGen || !connected || manualStop) return;
            dataPlaneOk = false;
            log("数据面判定已死（控制面通/数据面死，出口未套上家宽IP，不算已连接）: " + n.ip
                + (viaWarpCurrent ? "，WARP链式——MASQUE健康监控将重启隧道，先换台" : "，直连换台"));
            cooldown(n); connected = false; heartbeatGen++;
            runOnUiThread(() -> { if (!manualStop && gen == connGen) startAttempt(nextCandidate()); });
        }, "laobing-dataplane").start();
    }
    int dnsUdpProbe() { // 1通 0死 -1 EPERM无法判定
        try (java.net.DatagramSocket s = new java.net.DatagramSocket()) {
            android.net.Network vpn = vpnNetwork(); if (vpn != null) vpn.bindSocket(s); // v0.5.4 绑隧道测
            s.setSoTimeout(3000);
            byte[] q = new byte[]{0x12,0x34,1,0,0,1,0,0,0,0,0,0,7,'e','x','a','m','p','l','e',3,'c','o','m',0,0,1,0,1};
            s.send(new java.net.DatagramPacket(q, q.length, java.net.InetAddress.getByName("8.8.8.8"), 53));
            byte[] buf = new byte[512];
            java.net.DatagramPacket r = new java.net.DatagramPacket(buf, buf.length);
            s.receive(r); return r.getLength() > 12 ? 1 : 0;
        } catch (Exception e) { return isEperm(e) ? -1 : 0; }
    }
    int tcpProbe(String ip, int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            android.net.Network vpn = vpnNetwork(); if (vpn != null) vpn.bindSocket(s); // v0.5.4 绑隧道测
            s.connect(new java.net.InetSocketAddress(ip, port), 3000); return 1;
        } catch (Exception e) { return isEperm(e) ? -1 : 0; }
    }
    void throughputProbe() { // v0.2.1 连上后实测吞吐, 太慢主动换台(不等断线)
        final Node n = current; if (n == null && connMode != 2) return;
        pool.execute(() -> {
            try { Thread.sleep(6000); } catch (InterruptedException e) { return; }
            if (!connected || (connMode != 2 && current != n) || manualStop) return;
            try {
                long t0 = System.currentTimeMillis(); int total = 0; byte[] buf = new byte[16384];
                android.net.Network vpnNw = vpnNetwork(); // v0.5.4 绑VPN网络测隧道吞吐(本App已排除出TUN)
                HttpURLConnection c = (HttpURLConnection) (vpnNw != null
                    ? vpnNw.openConnection(new URL("https://speed.cloudflare.com/__down?bytes=524288"))
                    : new URL("https://speed.cloudflare.com/__down?bytes=524288").openConnection());
                c.setConnectTimeout(5000); c.setReadTimeout(8000);
                try (java.io.InputStream in = c.getInputStream()) { int r; while ((r = in.read(buf)) > 0) total += r; }
                double sec = Math.max(0.1, (System.currentTimeMillis() - t0) / 1000.0);
                double mbps = total * 8.0 / sec / 1e6;
                if (n != null) n.throughput = mbps;
                log("吞吐探活 " + (connMode == 2 && serverCurrent != null ? "[服务器配对] " + serverCurrent.name : n.ip) + " 实测 " + String.format(Locale.US, "%.2f", mbps) + " Mbps");
                runOnUiThread(this::render);
                if (n != null && n.throughput < 0.4 && connected && current == n && !manualStop && connMode != 2) {
                    log("吞吐太低(<0.4Mbps), 主动无缝换台"); cooldown(n); connected = false; runOnUiThread(() -> startAttempt(nextCandidate()));
                }
            } catch (Exception e) { // v0.3.5 DNS解析失败时IP直连兜底探活(只判通道活, 不测速换台)
                try { android.net.Network vpnNw2 = vpnNetwork();
                    HttpURLConnection c2 = (HttpURLConnection) (vpnNw2 != null
                        ? vpnNw2.openConnection(new URL("https://1.1.1.1/cdn-cgi/trace"))
                        : new URL("https://1.1.1.1/cdn-cgi/trace").openConnection());
                    c2.setConnectTimeout(5000); c2.setReadTimeout(8000);
                    int code = c2.getResponseCode(); log("吞吐探活DNS失败(" + e.getMessage() + "), IP直连兜底探活 HTTP " + code + " 通道活");
                } catch (Exception e2) { log("吞吐探活失败(不判定断线): " + e.getMessage() + " / IP兜底也失败: " + e2.getMessage()); } }
        });
    }
    void checkExit() {
        final int gen0 = connGen, sgen0 = serverGen, mode0 = connMode;
        pool.execute(() -> {
            try {
                String ip = null;
                for (int attempt = 0; attempt < 3 && ip == null; attempt++) {
                    if (attempt > 0) Thread.sleep(attempt == 1 ? 3000 : 6000); // 连接后延迟重试
                    if (!connected || connMode != mode0 || connGen != gen0 || serverGen != sgen0) return;
                    probeEperm = false; ip = probeExitRouted();
                }
                if (!connected || connMode != mode0) return;
                if (ip == null) {
                    exitReadFailed = true;
                    String phys = probeExitPhysical();
                    log("出口 IP 回读无法判定（" + (connMode == 2 ? "本地混合口三源全不通" : probeEperm ? "绑VPN网络EPERM" : "绑VPN网络三源全不通") + "，已重试3次）"
                        + (phys != null ? "；物理路径参考出口 " + phys + "（本App已排除出TUN，这是直连出口、不是隧道出口，仅作参考）" : "")
                        + "；出口请浏览器核对（节点 "+(current!=null?current.ip:"—")+"，NAT出口可能与节点IP不同，以浏览器为准）");
                    runOnUiThread(this::updateCard);
                    return;
                }
                Node cur = current;
                if (cur != null && connMode != 2 && !ip.equals(cur.ip))
                    log("出口 IP 回读：" + ip + "，节点 " + cur.ip + "（" + countryCn(cur) + "）"
                        + (dataPlaneOk ? " ⚠ 数据面通但出口非节点IP，疑未套上家宽/回读走直连"
                           : "（VPNGate NAT出口与节点IP不同属正常，以浏览器查到的出口为准）"));
                else log("出口 IP 回读：" + ip + (cur != null && connMode != 2 ? " ✓ 与家宽节点一致" : ""));
                lastExitIp = ip; exitReadFailed = false; ConnState.setExit(ip);
                final String ipF = ip;
                runOnUiThread(() -> { exitView.setVisibility(View.VISIBLE); exitView.setText("出口 IP：" + ipF); });
            } catch (Exception ignored) {}
        });
    }

    // ===== v0.6.9 内测 克隆改优选 / v0.6.10 记住橙云域名+一键8条+写回面板 =====
    String rememberedCfDomain(Srv v) { // 按组记住, 更新订阅/重启都在
        if (v == null) return "";
        return getPreferences(MODE_PRIVATE)
            .getString(Server.cfDomainKey(v.kind, v.url, v.raw), "");
    }
    String[] panelBaseTokenOf(Srv v) { // 与换出口同一套提取, 按指定组取(防异步期间切组串台)
        if (v == null || v.url == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("^(https?://[^/]+)/s/([A-Za-z0-9_-]{16,64})").matcher(v.url.trim());
        return m.find() ? new String[]{m.group(1), m.group(2)} : null;
    }
    /** 克隆成功后调用: 先记本机(按组), 自家配对组再异步写回面板。
     *  写回失败不挡克隆, 明说; 导入组只记本机。域名进日志一律打码。 */
    void rememberCfDomainAndWriteBack(Srv v, String domain) {
        String dom = Server.normalizeDomain(domain);
        if (v == null || !Server.validHost(dom)) return;
        String key = Server.cfDomainKey(v.kind, v.url, v.raw);
        SharedPreferences sp = getPreferences(MODE_PRIVATE);
        String prev = sp.getString(key, "");
        boolean synced = sp.getBoolean(key + "_synced", false);
        boolean changed = !dom.equals(Server.normalizeDomain(prev));
        if (changed) sp.edit().putString(key, dom).putBoolean(key + "_synced", false).apply();
        log("[克隆改优选] 橙云域名" + (changed ? "已记住本机" : "本机已记住")
            + "（" + Server.maskDomain(dom) + "）");
        if ("import".equals(v.kind)) {
            if (changed) log("[克隆改优选] 这一组是导入的，橙云域名只记在这台手机里");
            return;
        }
        if (!Server.shouldWriteBack(v.kind, prev, dom, synced)) return; // 没改且已写回过
        String[] bt = panelBaseTokenOf(v);
        if (bt == null) {
            log("[克隆改优选] 已记住本机，写回面板失败（" + Server.maskDomain(dom)
                + "，这一组不是面板订阅链接）克隆不受影响");
            runOnUiThread(() -> toast("已记住本机，写回面板失败，克隆不受影响"));
            return;
        }
        pool.execute(() -> {
            try {
                JSONObject r = new JSONObject(httpPanel("POST",
                    bt[0] + "/app/" + bt[1] + "/cf-domain",
                    new JSONObject().put("domain", dom).toString()));
                if (!r.optBoolean("ok")) throw new Exception("面板没确认");
                SharedPreferences sp2 = getPreferences(MODE_PRIVATE);
                if (dom.equals(Server.normalizeDomain(sp2.getString(key, ""))))
                    sp2.edit().putBoolean(key + "_synced", true).apply();
                log("[克隆改优选] 橙云域名已写回面板（" + Server.maskDomain(dom) + "）");
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                java.util.regex.Matcher hm = java.util.regex.Pattern
                    .compile("HTTP (\\d+)").matcher(msg);
                String why = hm.find() ? "HTTP " + hm.group(1) : e.getClass().getSimpleName();
                log("[克隆改优选] 已记住本机，写回面板失败（" + Server.maskDomain(dom)
                    + "，" + why + "）克隆不受影响，下次克隆会再试");
                runOnUiThread(() -> toast("已记住本机，写回面板失败，克隆不受影响"));
            }
        });
    }
    int addClones(List<Server.SubNode> clones) { // 同名加序号防串台, 返回实际加入数
        synchronized (subNodes) {
            java.util.Set<String> taken = new java.util.HashSet<>();
            for (Server.SubNode n : subNodes) taken.add(n.name);
            for (Server.SubNode c : clones) {
                String base = c.name; int k = 2;
                while (taken.contains(c.name)) {
                    c.name = base + " (" + k++ + ")";
                    c.yamlBlock = c.yamlBlock.replaceFirst("(?m)^name:.*$",
                        "name: " + Server.q(c.name)); }
                taken.add(c.name); subNodes.add(c);
            }
        }
        return clones.size();
    }
    void cloneDialog(Server.SubNode src) {
        if (!Server.canClonePreferred(src)) {
            toast("这个节点套不了 Cloudflare，只有 VMess 和 VLESS HTTPUpgrade 能克隆改优选"); return; }
        final Srv v = activeServer();
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), 0);
        box.addView(tv("复制「" + src.name + "」，只换入口，出口还是你的服务器。端口自动带好（VMess 2086 / HTTPUpgrade 2087），原来的账号信息不变。", 13, Color.DKGRAY));
        box.addView(tv("入口地址（老兵优选 lb1–lb8，或手填）", 13, Color.DKGRAY));
        Spinner sp = new Spinner(this);
        String[] opts = new String[Server.PREFERRED_HOSTS.length + 1];
        System.arraycopy(Server.PREFERRED_HOSTS, 0, opts, 0, Server.PREFERRED_HOSTS.length);
        opts[opts.length - 1] = "手填…";
        sp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, opts));
        box.addView(sp);
        EditText custom = new EditText(this); custom.setSingleLine(true);
        custom.setHint("手填入口域名（选了手填才用）"); custom.setVisibility(View.GONE);
        box.addView(custom);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View vw, int i, long id) {
                custom.setVisibility(i == opts.length - 1 ? View.VISIBLE : View.GONE); }
            public void onNothingSelected(AdapterView<?> p) {} });
        // v0.6.11-beta 入口预选跟随源节点: lb 源选回原 lb、手填克隆选回手填
        // 并带原地址、普通直连源默认 lb1(此前不设选中值恒显 lb1)
        int preselect = Server.clonePreselectIndex(src);
        custom.setText(Server.clonePreselectCustom(src));
        custom.setVisibility(preselect == opts.length - 1 ? View.VISIBLE : View.GONE);
        sp.setSelection(preselect);
        box.addView(tv("你的橙云域名（只填一次，之后自动记住）", 14, Color.DKGRAY));
        EditText hostEt = new EditText(this); hostEt.setSingleLine(true);
        hostEt.setHint("例如 cf.你的域名");
        // 预填优先级: 源节点自带 > 本机按组记住 > 空
        hostEt.setText(Server.prefillDomain(Server.yamlHost(src), rememberedCfDomain(v)));
        box.addView(hostEt);
        box.addView(tv("就是你在 Cloudflare 里开了橙色云朵的那个域名。填一次就行，这一组下次克隆会自动带出来，改了也会记住新的。"
            + (v != null && "import".equals(v.kind)
                ? "这一组是导入的，只记在这台手机里。"
                : "自家服务器还会同步回面板。"), 12, Color.GRAY));
        Button batchBtn = btn("一键生成优选 lb1–lb8（8条）");
        box.addView(batchBtn);
        box.addView(tv("已有的自动跳过，不会重复。生成后点列表上方「测速」，测完快的自动排前面。", 12, Color.GRAY));
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(box); // 小屏/横屏弹窗内容可滚, 一键按钮不被裁
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle("克隆改优选").setView(scroll)
            .setPositiveButton("存成新节点", null).setNegativeButton("取消", null).create();
        dlg.show();
        // 校验不过不关弹窗, 改完接着点
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(x -> {
            String dom = Server.normalizeDomain(hostEt.getText().toString());
            if (dom.isEmpty()) { toast("先填你的橙云域名（只填一次，之后自动记住）"); return; }
            String addr = sp.getSelectedItemPosition() == opts.length - 1
                ? custom.getText().toString() : opts[sp.getSelectedItemPosition()];
            String[] err = {""};
            Server.SubNode c = Server.clonePreferred(src, addr, dom, err);
            if (c == null) { toast(err[0]); return; }
            addClones(java.util.Collections.singletonList(c));
            persistClones(); renderServer();
            toast("✅ 已克隆「" + c.name + "」，在列表里测速连接");
            log("[克隆改优选] 已存新节点 " + c.name + " 入口 " + c.server + ":" + c.port
                + " 橙云域名 " + Server.maskDomain(dom));
            rememberCfDomainAndWriteBack(v, dom);
            dlg.dismiss();
        });
        batchBtn.setOnClickListener(x -> {
            String dom = Server.normalizeDomain(hostEt.getText().toString());
            if (dom.isEmpty()) { toast("先填你的橙云域名，填好才能一键生成8条"); return; }
            if (!Server.validHost(dom)) {
                toast("橙云域名不对，填你自己在 Cloudflare 开了橙色云朵的那个域名"); return; }
            List<Server.SubNode> snap;
            synchronized (subNodes) { snap = new ArrayList<>(subNodes); }
            List<String> missing = Server.missingPreferredAddresses(snap, src, dom);
            if (missing.isEmpty()) {
                toast("lb1–lb8 都已经有了，不重复生成");
                rememberCfDomainAndWriteBack(v, dom);
                dlg.dismiss(); return;
            }
            List<Server.SubNode> made = new ArrayList<>();
            for (String addr : missing) {
                String[] err = {""};
                Server.SubNode c = Server.clonePreferred(src, addr, dom, err);
                if (c != null) made.add(c);
            }
            if (made.isEmpty()) { toast("生成失败，检查橙云域名再试"); return; }
            addClones(made); persistClones(); renderServer();
            int skipped = Server.PREFERRED_HOSTS.length - made.size();
            toast("✅ 已生成 " + made.size() + " 条优选"
                + (skipped > 0 ? "（跳过已有的 " + skipped + " 条）" : "")
                + "，点「测速」快的排前面");
            log("[克隆改优选] 一键生成 " + made.size() + " 条，跳过已有 " + skipped
                + " 条，橙云域名 " + Server.maskDomain(dom));
            rememberCfDomainAndWriteBack(v, dom);
            dlg.dismiss();
        });
    }
    void persistClones() { // 克隆节点单独存, 更新订阅/切台不丢
        Srv v = activeServer(); if (v == null) return;
        try { org.json.JSONArray arr = new org.json.JSONArray();
            synchronized (subNodes) { for (Server.SubNode n : subNodes) if (n.cloned)
                arr.put(new JSONObject().put("name", n.name).put("proto", n.proto)
                    .put("server", n.server).put("port", n.port).put("yaml", n.yamlBlock)); }
            v.clones = arr.toString(); saveServers();
        } catch (Exception ignored) {}
    }
    List<Server.SubNode> withClones(Srv v, List<Server.SubNode> got) {
        List<Server.SubNode> clones = new ArrayList<>();
        if (v != null && v.clones != null && !v.clones.isEmpty()) {
            try { org.json.JSONArray arr = new org.json.JSONArray(v.clones);
                for (int i = 0; i < arr.length(); i++) { JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    Server.SubNode c = new Server.SubNode();
                    c.name = o.optString("name"); c.proto = o.optString("proto");
                    c.server = o.optString("server"); c.port = o.optInt("port");
                    c.yamlBlock = o.optString("yaml"); c.cloned = true; clones.add(c); }
            } catch (Exception ignored) {}
        }
        return Server.mergeClones(got, clones);
    }

    // ===== v0.6.11-beta 删除节点(克隆真删 / 订阅行本机隐藏+恢复) =====
    List<String> hiddenKeys(Srv v) { return Server.decodeHiddenKeys(v == null ? "" : v.hidden); }
    /** 订阅节点先过滤本机已删除(墓碑), 再拼克隆行。所有填充列表的路径都走这里,
     *  更新订阅/切组/重启都不会把删掉的订阅行带回来; 测速/一键只看显示列表, 自动跳过。 */
    List<Server.SubNode> visibleWithClones(Srv v, List<Server.SubNode> got) {
        return withClones(v, Server.visibleNodes(got, hiddenKeys(v)));
    }
    void nodeMenu(Server.SubNode n) { // 长按菜单
        boolean canClone = Server.canClonePreferred(n);
        String[] items = canClone
            ? new String[]{"克隆改优选", "删除这个节点"}
            : new String[]{"删除这个节点"};
        new AlertDialog.Builder(this).setTitle(n.name).setItems(items, (d, w) -> {
            if (canClone && w == 0) cloneDialog(n); else confirmDeleteNode(n);
        }).show();
    }
    void confirmDeleteNode(Server.SubNode n) {
        String blocked = Server.deleteBlockedReason(n, serverCurrent, autoBusy || serverTesting);
        if (!blocked.isEmpty()) { toast(blocked); log("[删除节点] 拦下删除 " + n.name + "：" + blocked); return; }
        new AlertDialog.Builder(this).setTitle("删除「" + n.name + "」？")
            .setMessage(n.cloned
                ? "这是你克隆出来的本地节点，删掉就真没了，更新订阅也不会回来。想再要可以重新克隆。"
                : "只在这台手机上删掉，面板/订阅里还在，更新订阅也不会回来。删错了可以点列表上方「恢复已删除节点」找回。")
            .setPositiveButton("删除", (d, w) -> deleteNode(n))
            .setNegativeButton("取消", null).show();
    }
    void deleteNode(Server.SubNode n) {
        Srv v = activeServer(); if (v == null) return;
        String blocked = Server.deleteBlockedReason(n, serverCurrent, autoBusy || serverTesting);
        if (!blocked.isEmpty()) { toast(blocked); return; } // 确认期间状态变了再拦一次
        synchronized (subNodes) { subNodes.remove(n); }
        if (n.cloned) { // 克隆行真删除: 重写克隆存档, 更新订阅不回来
            persistClones();
            log("[删除节点] 已真删除克隆节点 " + n.name + "（" + n.proto + " " + n.server + ":" + n.port + "）");
            toast("已删除「" + n.name + "」");
        } else { // 订阅行本机隐藏: 墓碑持久化, 更新订阅不复活
            v.hidden = Server.encodeHiddenKeys(Server.addHiddenKey(hiddenKeys(v), n));
            saveServers();
            log("[删除节点] 已在本机删除 " + n.name + "（" + n.proto + " " + n.server + ":" + n.port
                + "），面板/订阅里还在，更新订阅不回来；本组已删除 " + hiddenKeys(v).size() + " 条");
            toast("已删除「" + n.name + "」（只在本机，面板/订阅里还在）");
        }
        renderServer(); renderServerBar();
    }
    void restoreHiddenDialog() { // v0.6.12 跨组逐条恢复 + 全部恢复
        List<Srv> owners = new ArrayList<>(); List<String> allKeys = new ArrayList<>(); List<String> labels = new ArrayList<>();
        for (Srv v : servers) for (String k : hiddenKeys(v)) {
            owners.add(v); allKeys.add(k);
            labels.add((v.name.isEmpty() ? "服务器" : v.name) + " · " + Server.hiddenLabel(k));
        }
        if (allKeys.isEmpty()) { toast("没有已删除的节点"); updateRestoreBtn(); return; }
        new AlertDialog.Builder(this).setTitle("恢复已删除节点（" + allKeys.size() + "条）")
            .setMessage("点一条恢复一条，或点下面「全部恢复」。恢复后回到对应组列表，点测速重新排序。")
            .setItems(labels.toArray(new String[0]), (d, w) -> restoreHidden(owners.get(w),
                java.util.Collections.singletonList(allKeys.get(w))))
            .setPositiveButton("全部恢复", (d, w) -> {
                for (Srv v : servers) { List<String> ks = hiddenKeys(v);
                    if (!ks.isEmpty()) restoreHidden(v, ks); } })
            .setNegativeButton("取消", null).show();
    }
    void restoreHidden(Srv v, List<String> keysToRestore) {
        List<String> keys = hiddenKeys(v);
        keys.removeAll(keysToRestore);
        v.hidden = Server.encodeHiddenKeys(keys);
        saveServers();
        int restored = 0;
        if (v == activeServer()) { // 当前组行立刻回来; 非当前组只清墓碑, 切过去即显示
            java.util.Set<String> present = new java.util.HashSet<>();
            synchronized (subNodes) { for (Server.SubNode n : subNodes) present.add(Server.nodeKey(n)); }
            synchronized (subNodes) {
                for (Server.SubNode n : Server.parseSubscription(v.raw))
                    if (keysToRestore.contains(Server.nodeKey(n)) && !present.contains(Server.nodeKey(n))) {
                        subNodes.add(n); restored++; }
            }
            renderServer(); renderServerBar();
        } else { restored = keysToRestore.size(); updateRestoreBtn(); renderServerBar(); }
        if (restored > 0) {
            log("[删除节点] 已恢复 " + restored + " 条到「" + v.name + "」列表，本组还剩已删除 " + keys.size() + " 条");
            toast("已恢复 " + restored + " 条" + (v == activeServer() ? "，在列表里，点测速重新排序" : "到「" + v.name + "」组"));
        } else {
            log("[删除节点] 要恢复的节点订阅里已经没有了，只清掉删除记录，本组还剩 " + keys.size() + " 条");
            toast("订阅里已经没有这条了，只清掉了删除记录");
        }
        updateRestoreBtn();
    }

    // ===== v0.4.0 服务器配对 =====
    void updateRestoreBtn() { // v0.6.12 任一组有删除记录就显示总条数, 无记录不显示
        if (restoreBtn == null) return;
        int total = 0;
        for (Srv v : servers) total += hiddenKeys(v).size();
        final int n = total;
        runOnUiThread(() -> {
            restoreBtn.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
            if (n > 0) restoreBtn.setText("↩ 恢复已删除节点（" + n + "条）");
        });
    }
    void renderServer() { if (getPreferences(MODE_PRIVATE).getBoolean("sort_name", false))
            synchronized (subNodes) { Server.sortByName(subNodes); } // v0.6.12 记住名称排序, 加载/更新后保持
        final List<Server.SubNode> snap = new ArrayList<>(subNodes);
        runOnUiThread(() -> { if (serverList == null) return;
        // v0.6.12 行视图复用: 测速逐条刷新不重建几百行; 行铺开在整页ScrollView里一滑到底
        while (serverList.getChildCount() > snap.size()) serverList.removeViewAt(serverList.getChildCount() - 1);
        for (int i = 0; i < snap.size(); i++) {
            Server.SubNode n = snap.get(i);
            TextView t;
            if (i < serverList.getChildCount()) t = (TextView) serverList.getChildAt(i);
            else { t = new TextView(this); t.setTextSize(13); t.setPadding(dp(6), dp(6), dp(6), dp(6));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.setMargins(0, 0, 0, dp(1)); serverList.addView(t, lp); }
            t.setText((Server.canClonePreferred(n) ? "（长按克隆/删除）" : "（长按删除）")
                + (n == serverCurrent && serverConnected ? "● 已连接（点我断开） "
                : n.unreachable() ? "⚪ 当前网络不通（仍可手动点） " : "👉 点我连接 ") + n.label());
            boolean direct = n.directExit(); // v0.6.8 直连整行标黄(红色只表不通)
            if (n == serverCurrent && serverConnected) { t.setBackgroundColor(Color.rgb(200,230,201));
                t.setTextColor(direct ? Color.rgb(230,81,0) : Color.rgb(27,94,32)); }
            else if (n.unreachable()) { t.setBackgroundColor(Color.rgb(238,238,238)); t.setTextColor(Color.rgb(198,40,40)); }
            else if (direct) { t.setBackgroundColor(Color.rgb(255,248,225)); t.setTextColor(Color.rgb(230,81,0)); }
            else { t.setBackgroundColor(Color.WHITE); t.setTextColor(Color.rgb(38,50,56)); }
            if (t.getTag() != n) { t.setTag(n); final Server.SubNode fn = n;
                t.setOnClickListener(v -> { if (autoBusy) cancelAuto("手动点协议, 取消一键连接");
                    connectServer(fn); });
                t.setOnLongClickListener(v -> { nodeMenu(fn); return true; }); }
        }
        });
        updateRestoreBtn();
        updateAutoBtn(); } // v0.4.9 大按钮状态随连接状态同步
    // ===== v0.4.8 多服务器配对 =====
    Srv activeServer() { return activeSrv >= 0 && activeSrv < servers.size() ? servers.get(activeSrv) : null; }
    static String hostOf(String url) {
        if (url == null) return "";
        String h = url.trim().replaceFirst("^https?://", "");
        int cut = h.length();
        for (char ch : new char[]{'/', ':', '?', '#', ' ', (char)10}) { int i = h.indexOf(ch); if (i >= 0 && i < cut) cut = i; }
        return h.substring(0, cut).toLowerCase(Locale.US);
    }
    static String defaultName(String url, List<Server.SubNode> got) {
        String h = hostOf(url);
        if (h.isEmpty() && got != null && !got.isEmpty()) h = got.get(0).server;
        String first = h.split("[.]")[0];
        return first.isEmpty() ? "服务器" : first;
    }
    void saveServers() {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (Srv v : servers) arr.put(new JSONObject()
                .put("name", v.name).put("url", v.url).put("raw", v.raw).put("exit", v.exitCache).put("kind", v.kind).put("clones", v.clones).put("hidden", v.hidden));
            getPreferences(MODE_PRIVATE).edit()
                .putString("servers_v2", arr.toString()).putInt("servers_active", activeSrv).apply();
        } catch (Exception ignored) {}
    }
    void renderServerBar() { runOnUiThread(() -> { if (serverBar == null) return;
        serverBar.removeAllViews();
        for (int i = 0; i < servers.size(); i++) {
            Srv v = servers.get(i); final int idx = i;
            boolean isConn = serverConnected && v.name.equals(connectedSrvName);
            Button b = btn((isConn ? "🟢 " : "import".equals(v.kind) ? "📥 " : "🏠 ") + v.name + " "
                + visibleWithClones(v, Server.parseSubscription(v.raw)).size()); // v0.6.11-beta 计数=实际显示(扣已删除, 含克隆)
            b.setSingleLine(true); b.setTextSize(14);
            if (i == activeSrv) { b.setBackgroundColor(Color.rgb(21,101,192)); b.setTextColor(Color.WHITE); }
            b.setOnClickListener(x -> switchServer(idx));
            b.setOnLongClickListener(x -> { serverMenu(idx); return true; });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 2, dp(6), 2); serverBar.addView(b, lp);
        }
        Button add = btn("＋添加"); add.setSingleLine(true); add.setTextSize(14);
        add.setOnClickListener(x -> { addingServer = true; expandPairing(); serverInput.setText("");
            serverInput.setHint("粘贴新服务器的订阅链接，点「拉取节点」");
            toast("粘贴新服务器订阅链接，拉取成功自动入列"); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(0, 2, 0, 2); serverBar.addView(add, lp);
    }); }
    void serverMenu(int idx) {
        if (idx < 0 || idx >= servers.size()) return;
        Srv v = servers.get(idx);
        new AlertDialog.Builder(this).setTitle(v.name)
            .setItems(new String[]{"改名", "更新订阅", "删除这台"}, (d, w) -> {
                if (w == 1) { updateSubscription(idx, true); return; }
                if (w == 0) {
                    EditText et = new EditText(this); et.setText(v.name); et.setSingleLine(true);
                    new AlertDialog.Builder(this).setTitle("改名").setView(et)
                        .setPositiveButton("保存", (d2, w2) -> {
                            String nm = et.getText().toString().trim();
                            if (!nm.isEmpty()) { if (v.name.equals(connectedSrvName)) connectedSrvName = nm;
                                v.name = nm; saveServers(); renderServerBar(); collapsePairing();
                                log("[服务器配对] 已改名为 " + nm); } })
                        .setNegativeButton("取消", null).show();
                } else {
                    new AlertDialog.Builder(this).setTitle("删除 " + v.name + "？")
                        .setMessage("import".equals(v.kind) ? "只删手机里的导入记录。" : "只删手机里的配对记录，不动服务器。")
                        .setPositiveButton("删除", (d2, w2) -> deleteServer(idx))
                        .setNegativeButton("取消", null).show();
                } }).show();
    }
    void deleteServer(int idx) {
        if (autoBusy) cancelAuto("删除服务器, 取消一键连接");
        if (idx < 0 || idx >= servers.size()) return;
        Srv v = servers.get(idx);
        if (serverConnected && v.name.equals(connectedSrvName))
            disconnectAll("删除当前连接的服务器 " + v.name + "，先断开");
        servers.remove(idx);
        log("[服务器配对] 已删除服务器 " + v.name + "，剩 " + servers.size() + " 台");
        if (servers.isEmpty()) { activeSrv = -1; saveServers(); renderServerBar();
            synchronized (subNodes) { subNodes.clear(); } renderServer();
            serverInput.setText(""); expandPairing();
            runOnUiThread(() -> exitPane.setVisibility(View.GONE)); return; }
        if (idx == activeSrv) { activeSrv = -1; saveServers(); switchServer(0); }
        else { if (idx < activeSrv) activeSrv--; saveServers(); renderServerBar(); }
    }
    void switchServer(int idx) {
        if (idx < 0 || idx >= servers.size() || idx == activeSrv) { renderServerBar(); return; }
        if (autoBusy) cancelAuto("切换服务器, 取消一键连接");
        if (serverConnected || serverCurrent != null)
            disconnectAll("切换服务器到 " + servers.get(idx).name + "，断开旧连接");
        activeSrv = idx; addingServer = false; saveServers();
        Srv v = servers.get(idx);
        log("[服务器配对] 切到服务器 " + v.name + "（共 " + servers.size() + " 台）");
        applyServer(v);
    }
    void applyServer(Srv v) { // 把某台的节点/出口装进界面
        runOnUiThread(() -> serverInput.setText(v.url));
        List<Server.SubNode> got = Server.parseSubscription(v.raw);
        synchronized (subNodes) { subNodes.clear(); subNodes.addAll(visibleWithClones(v, got)); }
        renderServer(); renderServerBar();
        if (!got.isEmpty() && "import".equals(v.kind)) { collapsePairing();
            runOnUiThread(() -> exitPane.setVisibility(View.GONE)); } // 导入组无换出口
        else if (!got.isEmpty()) { collapsePairing(); selectedExitCountry = "";
            if (!v.exitCache.isEmpty()) { try { renderExit(new JSONObject(v.exitCache));
                runOnUiThread(() -> exitPane.setVisibility(View.VISIBLE)); } catch (Exception ignored) {} }
            else { exitNodes.clear(); allExitNodes.clear(); exitCurrent = null; exitCountriesData = null;
                selectedExitCountry = ""; panelExitIp = null;
                runOnUiThread(() -> { if (exitList != null) exitList.removeAllViews(); exitCountries.removeAllViews();
                    if (exitListHeader != null) exitListHeader.setText("");
                    exitHeader.setText("当前出口：拉取中…"); updateCard(); }); }
            refreshExitPane();
        } else expandPairing();
    }
    void loadSavedServer() {
        SharedPreferences sp = getPreferences(MODE_PRIVATE);
        String v2 = sp.getString("servers_v2", "");
        if (!v2.isEmpty()) {
            try { org.json.JSONArray arr = new org.json.JSONArray(v2);
                for (int i = 0; i < arr.length(); i++) { JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue; Srv v = new Srv();
                    v.name = o.optString("name"); v.url = o.optString("url");
                    v.raw = o.optString("raw"); v.exitCache = o.optString("exit"); v.kind = o.optString("kind", "pair"); v.clones = o.optString("clones"); v.hidden = o.optString("hidden");
                    if (!v.raw.isEmpty() || !v.url.isEmpty()) servers.add(v); }
            } catch (Exception ignored) {}
        }
        if (servers.isEmpty()) { // v0.4.8 旧单台数据迁移成列表第一台，不丢失
            String url = sp.getString("server", ""), raw = sp.getString("server_sub_raw", "");
            if (!raw.isEmpty() || !url.isEmpty()) {
                Srv v = new Srv(); v.url = url; v.raw = raw;
                v.name = defaultName(url, Server.parseSubscription(raw));
                servers.add(v); activeSrv = 0; saveServers();
                log("[服务器配对] 已有配对迁移为服务器列表第一台：" + v.name);
            }
        }
        renderServerBar();
        if (!servers.isEmpty()) {
            int idx = sp.getInt("servers_active", 0);
            activeSrv = idx >= 0 && idx < servers.size() ? idx : 0;
            Srv v = servers.get(activeSrv);
            log("[服务器配对] 已加载 " + servers.size() + " 台服务器，当前 " + v.name
                + "（点测速实测延迟，点节点连接，＋添加加新台）");
            applyServer(v);
        }
    }

    // ===== v0.6.7 导入其它订阅(机场订阅+单节点链接, 与Windows对齐) =====
    void importLinks() {
        String text = importInput == null ? "" : importInput.getText().toString().trim();
        if (text.isEmpty()) { toast("先粘贴订阅链接或节点链接"); return; }
        boolean singleUrl = text.startsWith("http") && !text.contains("\n")
            && !text.contains("vless://") && !text.contains("vmess://") && !text.contains("ss://")
            && !text.contains("trojan://") && !text.contains("hysteria") && !text.contains("tuic://")
            && !text.contains("anytls://") && !text.contains("socks");
        if (!singleUrl) { // 节点链接(可多条)/Clash YAML/base64: 直接解析成导入组, 无订阅可更新
            List<Server.SubNode> got = Server.parseSubscription(text);
            if (got.isEmpty()) { toast("没认出链接：粘贴订阅链接，或 vless/vmess/ss/trojan 等节点链接");
                log("[导入] 粘贴内容没解析出节点"); return; }
            onImportOk("", text, got, "导入节点");
            return;
        }
        for (int i = 0; i < servers.size(); i++)
            if (text.equals(servers.get(i).url)) { toast("这个订阅已经导入过了：" + servers.get(i).name);
                switchServer(i); return; }
        status.setText("状态：[导入] 拉取订阅中…");
        pool.execute(() -> {
            try {
                String[] bodyTitle = httpGetWithTitle(text);
                List<Server.SubNode> got = Server.parseSubscription(bodyTitle[0]);
                if (got.isEmpty()) { runOnUiThread(() -> toast("订阅拉到了但没解析出节点，不入列"));
                    log("[导入] 订阅内容没解析出节点(长度" + bodyTitle[0].length() + ")"); return; }
                String nm = bodyTitle[1].isEmpty() ? defaultName(text, got) : bodyTitle[1];
                runOnUiThread(() -> onImportOk(text, bodyTitle[0], got, nm));
            } catch (Exception e) {
                log("[导入] 订阅拉取失败: " + e);
                runOnUiThread(() -> { toast("订阅拉取失败，看日志"); status.setText("状态：[导入] 订阅拉取失败"); });
            }
        });
    }
    void onImportOk(String url, String raw, List<Server.SubNode> got, String name) {
        Srv v = new Srv(); v.kind = "import"; v.name = name; v.url = url; v.raw = raw;
        servers.add(v); activeSrv = servers.size() - 1; addingServer = false;
        saveServers();
        synchronized (subNodes) { subNodes.clear(); subNodes.addAll(visibleWithClones(v, got)); }
        renderServer(); renderServerBar(); collapsePairing();
        runOnUiThread(() -> exitPane.setVisibility(View.GONE));
        if (importInput != null) importInput.setText("");
        log("[导入] 新导入组：" + name + "（共 " + servers.size() + " 组），解析 " + got.size() + " 个节点");
        status.setText("状态：[导入] " + name + " 已导入 " + got.size() + " 个节点，点测速或一键连接");
        toast("已导入 " + got.size() + " 个节点");
    }
    /** 拉订阅并取 profile-title 组名(机场订阅头, base64: 前缀解码)。 */
    String[] httpGetWithTitle(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "LaobingHomeIP/" + APP_VERSION);
        int code = c.getResponseCode();
        if (code >= 400) throw new Exception("HTTP " + code);
        String title = c.getHeaderField("profile-title");
        if (title == null) title = "";
        title = title.trim();
        if (title.startsWith("base64:")) try {
            title = new String(android.util.Base64.decode(title.substring(7), android.util.Base64.DEFAULT),
                StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) { title = ""; }
        return new String[]{readAll(c.getInputStream()), title};
    }
    /** v0.6.7 更新订阅(单组): 严格按存的链接重拉, 失败保留旧节点明说;
     *  单节点导入组无订阅链接明说。保留组名/分组, 测速结果同名节点保留。 */
    void updateSubscription(int idx, boolean announce) {
        if (idx < 0 || idx >= servers.size()) { if (announce) toast("先配对或导入一组"); return; }
        Srv v = servers.get(idx);
        if (v.url == null || !v.url.startsWith("http")) {
            if (announce) toast("这组是单节点链接导入的，没有订阅可更新");
            log("[更新订阅] " + v.name + " 无订阅链接(单节点导入), 跳过"); return; }
        if (serverConnected && v.name.equals(connectedSrvName)) {
            if (announce) toast("正连着这组，先断开再更新"); return; }
        pool.execute(() -> {
            try {
                String body;
                try { body = httpGetWithTitle(v.url)[0]; }
                catch (Exception e) {
                    if (!"import".equals(v.kind)) body = httpGetInsecure(v.url); // 自家面板自签兜底
                    else throw e;
                }
                List<Server.SubNode> got = Server.parseSubscription(body);
                if (got.isEmpty()) throw new Exception("订阅内容没解析出节点");
                int oldN = visibleWithClones(v, Server.parseSubscription(v.raw)).size(); // v0.6.11-beta 计数=实际显示
                // 同名节点保留测速结果
                java.util.Map<String, Server.SubNode> old = new java.util.HashMap<>();
                synchronized (subNodes) { for (Server.SubNode n : subNodes) old.put(n.name, n); }
                for (Server.SubNode n : got) { Server.SubNode o = old.get(n.name);
                    if (o != null && idx == activeSrv) { n.latency = o.latency; n.latencyKind = o.latencyKind;
                        n.handshakeMs = o.handshakeMs; n.tested = o.tested; n.delayErr = o.delayErr; n.handshakeErr = o.handshakeErr; } }
                v.raw = body; saveServers();
                int newN = visibleWithClones(v, got).size();
                log("[更新订阅] " + v.name + " 更新成功: 显示 " + oldN + " → " + newN + " 个节点"
                    + (hiddenKeys(v).isEmpty() ? "" : "（本机已删除 " + hiddenKeys(v).size() + " 条不回来）"));
                runOnUiThread(() -> {
                    if (idx == activeSrv) { synchronized (subNodes) { subNodes.clear(); subNodes.addAll(visibleWithClones(v, got)); }
                        renderServer(); }
                    renderServerBar();
                    if (announce) toast(v.name + " 已更新：" + oldN + " → " + newN + " 个节点");
                });
            } catch (Exception e) {
                log("[更新订阅] " + v.name + " 更新失败，旧节点保留没动: " + e);
                if (announce) runOnUiThread(() -> toast("更新失败，旧节点保留没动，看日志"));
            }
        });
    }
    void updateAllSubscriptions() {
        int n = 0;
        for (int i = 0; i < servers.size(); i++)
            if (servers.get(i).url != null && servers.get(i).url.startsWith("http")) { updateSubscription(i, false); n++; }
        toast(n == 0 ? "没有可更新的订阅" : "正在更新 " + n + " 组订阅…");
        log("[更新订阅] 更新全部: " + n + " 组可更新");
    }
    void fetchSubscription() {
        if (autoBusy) cancelAuto("重新拉取节点, 取消一键连接");
        String url = serverInput.getText().toString().trim();
        if (url.isEmpty()) { toast("先粘贴面板订阅链接"); return; }
        final boolean isAdd = addingServer || servers.isEmpty();
        String host = hostOf(url);
        for (int i = 0; i < servers.size(); i++) { // 同域名重复添加提示已存在
            if (!isAdd && i == activeSrv) continue;
            if (!host.isEmpty() && host.equals(hostOf(servers.get(i).url))) {
                toast("这台已经配对过了：" + servers.get(i).name);
                log("[服务器配对] " + host + " 已存在（" + servers.get(i).name + "），不重复添加，点上方标签切换");
                return;
            }
        }
        if (!url.startsWith("http")) { // 直接粘贴的链接文本/配对码
            List<Server.SubNode> got = Server.parseSubscription(url);
            if (got.isEmpty()) { toast("没解析出节点，粘贴订阅链接或六协议链接"); log("[服务器配对] 粘贴内容没解析出节点"); return; }
            onSubscriptionOk(url, url, got, isAdd); return;
        }
        status.setText("状态：[服务器配对] 拉取订阅中…");
        pool.execute(() -> {
            try {
                String body;
                try { body = httpGet(url, 15000); }
                catch (Exception e) { // 自签证书面板兜底(用户自己的服务器)
                    log("[服务器配对] 订阅拉取失败(" + e.getClass().getSimpleName() + "), 试自签证书兜底");
                    body = httpGetInsecure(url); }
                List<Server.SubNode> got = Server.parseSubscription(body);
                if (got.isEmpty()) { runOnUiThread(() -> toast("订阅拉到了但没解析出节点，不入列"));
                    log("[服务器配对] 订阅内容没解析出节点(长度" + body.length() + ")，不入列"); return; }
                final String fbody = body;
                runOnUiThread(() -> onSubscriptionOk(url, fbody, got, isAdd));
            } catch (Exception e) {
                log("[服务器配对] 订阅拉取失败: " + e + (isAdd ? "（添加失败，不入列）" : ""));
                runOnUiThread(() -> { toast("订阅拉取失败" + (isAdd ? "，没加进列表" : "") + "，看日志");
                    status.setText("状态：[服务器配对] 订阅拉取失败"); });
            }
        });
    }
    void onSubscriptionOk(String url, String raw, List<Server.SubNode> got, boolean isAdd) {
        Srv v;
        if (isAdd) { v = new Srv(); v.name = defaultName(url, got); v.url = url; v.raw = raw;
            servers.add(v); activeSrv = servers.size() - 1; addingServer = false;
            log("[服务器配对] 新服务器入列：" + v.name + "（共 " + servers.size() + " 台），解析 "
                + got.size() + " 个节点: " + protoSummary(got));
        } else { v = activeServer(); if (v == null) { v = new Srv(); servers.add(v); activeSrv = 0; }
            v.url = url; v.raw = raw;
            log("[服务器配对] " + v.name + " 订阅拉取成功, 解析 " + got.size() + " 个节点: " + protoSummary(got));
        }
        saveServers();
        // 兼容旧键(其它路径兜底)
        getPreferences(MODE_PRIVATE).edit().putString("server", url).putString("server_sub_raw", raw).apply();
        synchronized (subNodes) { subNodes.clear(); subNodes.addAll(visibleWithClones(v, got)); }
        renderServer(); renderServerBar();
        status.setText("状态：[服务器配对] " + v.name + " 已配对 " + visibleWithClones(v, got).size() + " 个节点，测速中…");
        collapsePairing(); refreshExitPane(); serverSpeedTest();
    }
    String protoSummary(List<Server.SubNode> got) {
        StringBuilder sb = new StringBuilder();
        for (Server.SubNode n : got) sb.append(sb.length() == 0 ? "" : "/").append(n.proto);
        return sb.toString();
    }
    String httpGetInsecure(String url) throws Exception {
        javax.net.ssl.TrustManager[] tm = { new javax.net.ssl.X509TrustManager() {
            public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) {}
            public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) {}
            public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; } } };
        javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
        sc.init(null, tm, new java.security.SecureRandom());
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (c instanceof javax.net.ssl.HttpsURLConnection) {
            ((javax.net.ssl.HttpsURLConnection) c).setSSLSocketFactory(sc.getSocketFactory());
            ((javax.net.ssl.HttpsURLConnection) c).setHostnameVerifier((h, s) -> true);
        }
        c.setConnectTimeout(15000); c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "LaobingHomeIP/0.4");
        return readAll(c.getInputStream());
    }
    // v0.4.7 测速口径与v2rayN的TCPing一致: TCP协议(VLESS/VMess/AnyTLS)测TCP连接
    // 到服务器端口的RTT, 显示「延迟(到服务器)」。
    // v0.6.5 UDP协议(Hy2直连/TUIC)同口径补到服务器延迟: 先QUIC版本协商探测
    // (不支持版本Initial->服务器回VN, RTT即到服务器UDP延迟), 测不到再TCP端口
    // 可达兜底(连上或被拒绝RST都算RTT, 标注「TCP兜底」), 再测不到才显未测到;
    // delay API整圈只作「握手整圈」另标+一键排序门槛, 不再主显误导快慢
    // (旧版Hy2只显整圈395ms vs TCP协议到服务器65ms, 看着像Hy2慢几倍)。
    java.net.InetAddress resolveServerAddr(Server.SubNode n) {
        try {
            android.net.Network phys = physicalNetwork();
            java.net.InetAddress[] addrs = phys != null ? phys.getAllByName(n.server)
                : java.net.InetAddress.getAllByName(n.server);
            for (java.net.InetAddress a : addrs) if (a instanceof java.net.Inet4Address) return a;
            return addrs.length > 0 ? addrs[0] : null;
        } catch (Exception e) { return null; }
    }
    long tcpLatency(Server.SubNode n) {
        java.net.InetAddress addr = resolveServerAddr(n);
        if (addr == null) return -1;
        android.net.Network phys = physicalNetwork();
        long best = -1;
        for (int i = 0; i < 3; i++) {
            long t0 = System.nanoTime();
            try (java.net.Socket s = new java.net.Socket()) {
                if (phys != null) phys.bindSocket(s);
                s.connect(new java.net.InetSocketAddress(addr, n.port), 3000);
                long ms = (System.nanoTime() - t0) / 1000000;
                if (best < 0 || ms < best) best = ms;
            } catch (Exception ignored) {}
        }
        return best;
    }
    /** v0.6.5 UDP协议到服务器延迟: QUIC VN探测优先, TCP可达兜底, ICMP拒绝垫底。
     *  kindOut[0]写口径标注(到服务器/到服务器·TCP兜底/到服务器·UDP拒绝)。 */
    long udpServerLatency(Server.SubNode n, boolean auto, String[] kindOut) {
        java.net.InetAddress addr = resolveServerAddr(n);
        if (addr == null) { kindOut[0] = "到服务器"; return -1; }
        android.net.Network phys = physicalNetwork();
        long icmpRtt = -1;
        // 1) QUIC版本协商探测(2次取最小, 首通后再探一次取小防抖动虚高)
        long best = -1;
        for (int i = 0; i < 2; i++) {
            long t0 = System.nanoTime();
            try (java.net.DatagramSocket s = new java.net.DatagramSocket()) {
                if (phys != null) phys.bindSocket(s); // 绑物理网络, 不进旧TUN测假数
                s.connect(addr, n.port);
                s.setSoTimeout(auto ? 900 : 1200);
                byte[] pkt = Server.quicVnProbePacket(new java.util.Random());
                t0 = System.nanoTime();
                s.send(new java.net.DatagramPacket(pkt, pkt.length));
                byte[] buf = new byte[2048];
                java.net.DatagramPacket resp = new java.net.DatagramPacket(buf, buf.length);
                s.receive(resp);
                long ms = (System.nanoTime() - t0) / 1000000;
                if (Server.isQuicVersionNegotiation(buf, resp.getLength())) {
                    if (best < 0 || ms < best) best = ms;
                } else log("[服务器配对] " + n.name + " QUIC探测收到非VN回包("
                        + resp.getLength() + "字节), 不计到服务器延迟");
            } catch (java.net.PortUnreachableException e) {
                // ICMP端口不可达: 主机可达但UDP端口拒绝, RTT垫底备用并标注
                long ms = (System.nanoTime() - t0) / 1000000;
                if (icmpRtt < 0 || ms < icmpRtt) icmpRtt = ms;
            } catch (Exception ignored) {}
        }
        if (best >= 0) { kindOut[0] = "到服务器"; return best; }
        // 2) TCP端口可达兜底: 同主机同端口号, 连上或RST拒绝都是到服务器RTT
        long tcpBest = -1;
        for (int i = 0; i < 2; i++) {
            long t0 = System.nanoTime();
            try (java.net.Socket s = new java.net.Socket()) {
                if (phys != null) phys.bindSocket(s);
                s.connect(new java.net.InetSocketAddress(addr, n.port), auto ? 1000 : 1500);
                long ms = (System.nanoTime() - t0) / 1000000;
                if (tcpBest < 0 || ms < tcpBest) tcpBest = ms;
            } catch (java.net.ConnectException e) { // RST拒绝=主机可达, RTT有效
                long ms = (System.nanoTime() - t0) / 1000000;
                if (tcpBest < 0 || ms < tcpBest) tcpBest = ms;
            } catch (Exception ignored) {} // 超时/不可达不计
        }
        if (tcpBest >= 0) { kindOut[0] = "到服务器·TCP兜底"; return tcpBest; }
        if (icmpRtt >= 0) { kindOut[0] = "到服务器·UDP拒绝"; return icmpRtt; }
        kindOut[0] = "到服务器";
        return -1;
    }
    // delay API: 成功返回ms, 失败返回-1并把错误体写进errOut(旧版错误体被吞, VLESS超时无从定位)
    long delayApi(Server.SubNode n, int timeoutMs, String[] errOut) {
        try {
            String u = "http://127.0.0.1:19090/proxies/"
                + java.net.URLEncoder.encode(n.name, "UTF-8").replace("+", "%20")
                + "/delay?timeout=" + timeoutMs + "&url="
                + java.net.URLEncoder.encode("https://www.gstatic.com/generate_204", "UTF-8");
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(3000); c.setReadTimeout(timeoutMs + 3000);
            int code = c.getResponseCode();
            java.io.InputStream in = code == 200 ? c.getInputStream() : c.getErrorStream();
            String body = in == null ? "" : readAll(in);
            if (code == 200) return new JSONObject(body).optLong("delay", -1);
            if (errOut != null) errOut[0] = "HTTP " + code + " " + body.trim();
            return -1;
        } catch (Exception e) { if (errOut != null) errOut[0] = String.valueOf(e); return -1; }
    }
    volatile boolean serverTesting = false;
    void serverSpeedTest() {
        if (autoBusy) { log("[一键连接] 自动测速/连接进行中, 不重复测速"); toast("一键连接进行中，稍等"); return; }
        if (serverTesting) { log("[服务器配对] 测速已在进行，跳过重复测速"); return; }
        if (subNodes.isEmpty()) { toast("先粘贴订阅链接，点「拉取节点」"); return; }
        if (serverConnected || serverCurrent != null) { log("[服务器配对] 已连接/连接中, 跳过测速(断开后再测)"); toast("已连接中，先断开再测速"); return; }
        serverTesting = true;
        status.setText("状态：[服务器配对] 测速中（延迟=到服务器，握手整圈另标）…");
        final List<Server.SubNode> snap = new ArrayList<>(subNodes);
        pool.execute(() -> {
            try { if (runServerProbe(snap, false, 0)) {
                boolean byName = getPreferences(MODE_PRIVATE).getBoolean("sort_name", false);
                synchronized (subNodes) { if (byName) Server.sortByName(subNodes);
                    else Server.sortByLatency(subNodes); } // v0.6.12 选了名称排序测速完不静默改序
                renderServer();
                runOnUiThread(() -> status.setText(byName
                    ? "状态：测速完成，已保持名称排序（点按延时排序可切换）"
                    : "状态：测速完成已按延时排序，点一键连接或点节点连接")); } }
            finally { serverTesting = false; }
        });
    }
    // v0.4.9 测速核心抽出复用: 手动测速与一键连接同一套(六协议到服务器延迟+握手整圈, v0.6.5 UDP补到服务器)。
    // auto=true时超时收紧(UDP整圈6秒重试一次/TCP握手5秒, 晚高峰UDP被限不空等20秒/台),
    // 且可被cancelAuto打断(gen对不上即停, 当前台不落判死结果)。返回测速内核是否跑完。
    boolean probeOne(Server.SubNode n, boolean auto, int gen, int udpTimeout, int hsTimeout) {
            if (n.isUdp()) { // UDP协议(Hy2直连/TUIC): 到服务器延迟主显同口径, 整圈另标
                // v0.6.5 先测到服务器(QUIC VN探测/TCP兜底), 再delay API整圈作握手门槛
                String[] kind = {"到服务器"};
                long toSrv = udpServerLatency(n, auto, kind);
                if (auto && (gen != autoGen || !autoBusy)) return false;
                n.latency = toSrv; n.latencyKind = kind[0];
                n.delayErr = toSrv >= 0 ? "" : "到服务器未测到(QUIC/TCP探测均无响应)";
                log("[服务器配对] " + n.name + " 延迟(" + kind[0] + ") "
                    + (toSrv >= 0 ? toSrv + "ms" : "未测到"));
                renderServer();
                String[] err = {""};
                long hs = delayApi(n, udpTimeout, err);
                if (hs < 0 && !(auto && (gen != autoGen || !autoBusy))) {
                    log("[服务器配对] " + n.name + " 整圈测速首次失败(" + err[0] + "), 重试一次");
                    hs = delayApi(n, udpTimeout, err); }
                if (auto && (gen != autoGen || !autoBusy)) return false; // 取消不落判死
                n.handshakeMs = hs; n.tested = true;
                n.handshakeErr = hs >= 0 ? "" : "整圈不通(已重试): " + err[0]
                    + (toSrv >= 0 ? "；到服务器通但协议握手不通(疑UDP被限)" : "；到服务器也未测到");
                log("[服务器配对] " + n.name + " 握手整圈(经出口到谷歌) "
                    + (hs >= 0 ? hs + "ms" : "不通 " + err[0]));
            } else { // TCP协议: TCP连接RTT到服务器, 与v2rayN的TCPing同口径
                n.latencyKind = "到服务器";
                long lat = tcpLatency(n);
                if (auto && (gen != autoGen || !autoBusy)) return false;
                n.latency = lat; n.delayErr = lat >= 0 ? "" : "TCP连不上服务器端口";
                log("[服务器配对] " + n.name + " 延迟(到服务器, TCP连接实测) "
                    + (lat >= 0 ? lat + "ms" : n.delayErr));
                // v0.4.9 协议握手整圈落字段: 一键连接的通断门槛+排序键(旧版只进日志)
                String[] err = {""};
                long hs = delayApi(n, hsTimeout, err);
                if (auto && (gen != autoGen || !autoBusy)) return false;
                n.handshakeMs = hs; n.tested = true;
                n.handshakeErr = hs >= 0 ? "" : "握手整圈失败: " + err[0]
                    + (lat < 0 ? "；TCP也连不上服务器端口" : "；TCP到服务器通但协议握手不通");
                log("[服务器配对] " + n.name + " 协议握手整圈"
                    + (auto ? "" : "诊断") + ": " + (hs >= 0 ? hs + "ms" : "失败 " + err[0]));
            }
            renderServer();
        return true;
    }
    boolean runServerProbe(List<Server.SubNode> snap, boolean auto, int gen) {
        for (Server.SubNode n : snap) { n.tested = false; n.handshakeMs = -1; n.handshakeErr = "";
            n.latency = -1; n.delayErr = ""; } // 重测先清旧判死, 不许拿上轮结果标灰
        renderServer();
        Process p = null;
        try {
            if (probeProc != null) { log("[服务器配对] 杀旧测速内核等端口释放"); probeProc.destroy();
                try { probeProc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception ignored) {}
                probeProc.destroyForcibly(); probeProc = null; Thread.sleep(600); }
            java.io.File dir = new java.io.File(getFilesDir(), "server"); dir.mkdirs();
            java.io.File cfg = new java.io.File(dir, "probe.yaml");
            String probeCfg = Server.probeConfig(snap);
            String probeErr = Server.validateConfig(probeCfg);
            if (probeErr != null) log("[服务器配对] 测速配置自检警告: " + probeErr);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(cfg)) {
                fos.write(probeCfg.getBytes(StandardCharsets.UTF_8)); }
            String bin = getApplicationInfo().nativeLibraryDir + "/libmihomo.so";
            p = new ProcessBuilder(bin, "-d", dir.getAbsolutePath(), "-f", cfg.getAbsolutePath())
                .redirectErrorStream(true).start();
            probeProc = p;
            final Process fp = p;
            new Thread(() -> { try (BufferedReader r = new BufferedReader(new InputStreamReader(fp.getInputStream()))) {
                String l; while ((l = r.readLine()) != null) {
                    String t = l.trim();
                    if (t.contains("match Match") && t.contains("level=info")) continue; // v0.4.7 match刷屏过滤
                    if (Warp.kernelNoise(t)) continue; // v0.5.7 broken pipe/Martian等噪音过滤
                    if (t.contains("level=warning") || t.contains("level=error") || t.contains("level=fatal")
                        || t.contains("Error")) log("[服务器配对] 测速内核 " + t);
                }
            } catch (Exception ignored) {} }).start();
            long deadline = System.currentTimeMillis() + 10000; boolean up = false;
            while (System.currentTimeMillis() < deadline) {
                if (auto && (gen != autoGen || !autoBusy)) return false;
                try { if (httpGet("http://127.0.0.1:19090/version", 1500).contains("version")) { up = true; break; } }
                catch (Exception ignored) {}
                Thread.sleep(400);
            }
            if (!up) { log("[服务器配对] 测速内核没起来"); runOnUiThread(() -> status.setText("状态：[服务器配对] 测速内核没起来")); return false; }
            int udpTimeout = auto ? 6000 : 10000, hsTimeout = auto ? 5000 : 6000;
            // v0.6.7 并发测速(限8, 与Windows同口径): 导入几百节点逐个测太慢,
            // 通一个回填一个(renderServer), 进度计数实时走
            java.util.concurrent.ExecutorService probePool =
                java.util.concurrent.Executors.newFixedThreadPool(8);
            java.util.concurrent.atomic.AtomicInteger doneCnt = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.List<java.util.concurrent.Future<?>> futs = new ArrayList<>();
            for (Server.SubNode n : snap) {
                futs.add(probePool.submit(() -> {
                    if (auto && (gen != autoGen || !autoBusy)) { cancelled.set(true); return; }
                    if (!probeOne(n, auto, gen, udpTimeout, hsTimeout)) { cancelled.set(true); return; }
                    int d = doneCnt.incrementAndGet();
                    renderServer();
                    runOnUiThread(() -> status.setText("状态：测速中 " + d + "/" + snap.size()
                        + "（延迟=到服务器，握手整圈另标）…"));
                }));
            }
            probePool.shutdown();
            for (java.util.concurrent.Future<?> f : futs) f.get();
            if (cancelled.get()) { log("[一键连接] 测速已取消"); return false; }
            return true;
        } catch (Exception e) { log("[服务器配对] 测速异常: " + e); return false; }
        finally {
            if (p != null) { p.destroy();
                try { p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception ignored) {}
                p.destroyForcibly(); }
            if (probeProc == p) probeProc = null; }
    }
    // ===== v0.4.9 一键连接（自动选最快） =====
    void updateAutoBtn() { runOnUiThread(() -> { if (autoBtn == null) return;
        if (autoBusy) { autoBtn.setText("⏳ 自动选最快中…（点我断开）");
            autoBtn.setBackgroundColor(Color.rgb(230,126,34)); }
        else if (serverConnected) { autoBtn.setText("断开");
            autoBtn.setBackgroundColor(Color.rgb(198,40,40)); }
        else { autoBtn.setText("🚀 一键连最快（直出）");
            autoBtn.setBackgroundColor(Color.rgb(21,101,192)); }
        autoBtn.setTextColor(Color.WHITE);
        if (homeAutoBtn != null) {
            boolean hasHome = false;
            for (Server.SubNode n : subNodes) if (!n.directExit()) { hasHome = true; break; }
            homeAutoBtn.setEnabled(hasHome || autoBusy || serverConnected || serverCurrent != null);
            homeAutoBtn.setAlpha(homeAutoBtn.isEnabled() ? 1f : 0.45f);
            homeAutoBtn.setText(autoBusy && autoHomeOnly ? "⏳ 选最快家宽中…（点我断开）"
                : serverConnected ? "断开" : "🏠 一键连最快（家宽）");
            // 已连接时两按钮同为断开, 只留红色一个: 真机截图双按钮上下压叠文字被切
            homeAutoBtn.setVisibility(serverConnected && !autoBusy ? View.GONE : View.VISIBLE);
        } }); }
    void onAutoBtn() {
        if (autoBusy || serverConnected || serverCurrent != null) {
            disconnectAll(autoBusy ? "[一键连接] 手动取消/断开" : "手动断开[服务器配对]"); return; }
        startAutoConnect();
    }
    void onHomeAutoBtn() {
        if (autoBusy || serverConnected || serverCurrent != null) {
            disconnectAll(autoBusy ? "[一键连最快（家宽）] 手动取消/断开" : "手动断开[服务器配对]"); return; }
        boolean hasHome = false;
        for (Server.SubNode n : subNodes) if (!n.directExit()) { hasHome = true; break; }
        if (!hasHome) { toast("当前没有家宽节点（都是直连），先配对自己的服务器");
            log("[一键连最快（家宽）] 没有家宽节点, 直连不参与"); return; }
        startAutoConnect(true);
    }
    void cancelAuto(String why) {
        if (!autoBusy) return;
        autoBusy = false; autoGen++; autoCandidate = null; autoQueue.clear(); pendingAuto = false;
        if (probeProc != null) probeProc.destroy(); // 打断正在跑的delay测速, 测速线程见gen对不上即停
        log("[一键连接] 已取消: " + why);
        updateAutoBtn();
    }
    void startAutoConnect() { startAutoConnect(false); }
    void startAutoConnect(boolean homeOnly) {
        autoHomeOnly = homeOnly;
        if (subNodes.isEmpty()) { toast("先粘贴订阅链接，点「拉取节点」配对服务器");
            log("[一键连接] 还没配对服务器, 先粘贴订阅链接拉取节点"); expandPairing(); return; }
        if (serverTesting) { toast("测速进行中，稍等再点一键连接");
            log("[一键连接] 手动测速进行中, 等它跑完再点"); return; }
        Intent prep = VpnService.prepare(this);
        if (prep != null) { pendingAuto = true;
            log("[一键连接] 需要系统VPN授权（若已有其他VPN在跑，系统会要求切换/确认），先授权再测速");
            startActivityForResult(prep, 8); return; }
        beginAutoConnect();
    }
    void beginAutoConnect() {
        stopWarp("发起服务器一键连接"); // v0.6.4 无条件停, 预热的WARP也不留
        final int gen = ++autoGen;
        autoBusy = true; autoQueue = new ArrayList<>(); autoIdx = 0;
        autoCandidate = null; autoTriedFails.clear();
        if (connMode != 2 && (connected || svcActive || current != null)) {
            // 测速要测当前物理网络, 先停免费连接免得握手流量绕进旧隧道测出假结果
            log("[一键连接] 先断开当前免费连接, 在物理网络上测速选协议");
            manualStop = true; everConnected = false; heartbeatGen++; attemptToken++; connGen++;
            pendingLaunch = null; svcActive = false; attemptsLeft = 0; attemptQueue.clear();
            handler.removeCallbacksAndMessages(null); stopOvpn(true); closeForwarder();
            if (warp != null) warp.stop();
            connected = false; current = null; connMode = 2; updateCard();
        }
        Srv a = activeServer();
        log("[一键连接] 开始: 服务器 " + (a != null ? a.name : "")
            + ", 自动测 " + subNodes.size() + " 个协议（六协议都测到服务器延迟+握手整圈）"
            + ", 选握手通且整圈最快的连, 连不上自动换下一个");
        status.setText("状态：[一键连接] 测速选最快中…");
        updateAutoBtn();
        final List<Server.SubNode> snap = new ArrayList<>();
        for (Server.SubNode n : subNodes) if (!autoHomeOnly || !n.directExit()) snap.add(n);
        if (autoHomeOnly) log("[一键连最快（家宽）] 只在 " + snap.size() + " 个家宽节点里选, 直连不参与");
        serverTesting = true;
        pool.execute(() -> {
            boolean ok;
            try { ok = runServerProbe(snap, true, gen); }
            finally { serverTesting = false; }
            if (gen != autoGen || !autoBusy) return; // 已被取消, 取消方已明示
            if (!ok) { runOnUiThread(() -> { if (gen != autoGen || !autoBusy) return;
                autoBusy = false; updateAutoBtn();
                status.setText("状态：[一键连接] 测速内核没起来，点测速重试或手动点协议");
                toast("测速内核没起来，看日志");
                log("[一键连接] ❌ 测速内核没起来, 没法自动选协议（点测速重试, 或手动点协议连接）"); });
                return; }
            // 每协议结果汇总一行, 选择过程日志可查
            StringBuilder res = new StringBuilder();
            for (Server.SubNode n : snap) {
                if (res.length() > 0) res.append("；");
                res.append(n.name).append("(").append(n.proto).append(") ");
                res.append(n.latencyKind).append(" ").append(n.latency >= 0 ? n.latency + "ms" : "未测到")
                    .append(", 握手整圈 ").append(n.handshakeMs >= 0 ? n.handshakeMs + "ms ✓"
                    : "不通 ✗ " + Server.failReason(n));
            }
            log("[一键连接] 测速结果: " + res);
            List<Server.SubNode> ranked = Server.rankCandidates(snap);
            if (ranked.isEmpty()) { runOnUiThread(() -> finishAutoAllFail(gen, snap)); return; }
            StringBuilder order = new StringBuilder();
            for (int i = 0; i < ranked.size(); i++) { Server.SubNode n = ranked.get(i);
                order.append(i == 0 ? "" : " → ").append(i + 1).append(".").append(n.name)
                     .append(" ").append(n.handshakeMs).append("ms"); }
            StringBuilder dead = new StringBuilder();
            for (Server.SubNode n : snap) if (n.handshakeMs < 0)
                dead.append(dead.length() == 0 ? "" : "、").append(n.name);
            log("[一键连接] 握手通 " + ranked.size() + "/" + snap.size()
                + " 个, 按整圈快慢尝试顺序: " + order
                + (dead.length() > 0 ? "；当前网络不通(已标灰, 仍可手动点): " + dead : ""));
            autoQueue = ranked; autoIdx = 0;
            runOnUiThread(() -> tryNextAuto(gen));
        });
    }
    void tryNextAuto(final int gen) { // UI线程: 逐个真连接, 失败由接收器/看门狗推进
        if (gen != autoGen || !autoBusy) return;
        if (autoIdx >= autoQueue.size()) { finishAutoAllFail(gen, null); return; }
        final Server.SubNode n = autoQueue.get(autoIdx);
        autoCandidate = n;
        log("[一键连接] " + (autoIdx == 0 ? "选最快的先连" : "上一个失败, 换下一个")
            + ": 第 " + (autoIdx + 1) + "/" + autoQueue.size() + " 个 " + n.name + "（" + n.proto
            + ", 握手整圈 " + n.handshakeMs + "ms"
            + ", " + n.latencyKind + " " + (n.latency >= 0 ? n.latency + "ms" : "未测到") + "）");
        status.setText("状态：[一键连接] 连接中 " + n.name + "（第 " + (autoIdx + 1)
            + "/" + autoQueue.size() + " 个）…");
        launchServer(n);
        updateAutoBtn();
        // 看门狗: 服务自身20秒就绪判定应先报ERROR, 25秒无结果兜底换下一个
        handler.postDelayed(() -> {
            if (gen != autoGen || !autoBusy || serverConnected || autoCandidate != n) return;
            log("[一键连接] ❌ " + n.name + " 连接超时25秒无结果, 自动换下一个");
            autoTriedFails.add(n.name + ": 连接超时25秒");
            autoIdx++;
            stopServer("[一键连接] 停掉超时尝试 " + n.name);
            tryNextAuto(gen);
        }, 25000);
    }
    void finishAutoAllFail(int gen, List<Server.SubNode> snap) { // UI线程
        if (gen != autoGen) return;
        autoBusy = false; autoCandidate = null;
        StringBuilder why = new StringBuilder();
        for (String f : autoTriedFails) why.append(why.length() == 0 ? "" : "；").append(f);
        List<Server.SubNode> src = snap != null ? snap : new ArrayList<>(subNodes);
        for (Server.SubNode n : src) if (n.handshakeMs < 0)
            why.append(why.length() == 0 ? "" : "；").append(n.name).append(": ")
               .append(Server.failReason(n));
        log("[一键连接] ❌ 全部失败: " + why
            + "。当前网络可能拦了这些协议或服务器不通, 换网络/稍后再试, 也可手动点协议重试");
        if (serverCurrent != null) stopServer("[一键连接] 全部协议失败, 停连接服务恢复直连");
        status.setText("状态：[一键连接] 全部协议不通，看日志原因");
        toast("一键连接失败：全部协议不通，看日志");
        updateAutoBtn(); renderServer();
    }
    Server.SubNode pendingServer;
    void connectServer(Server.SubNode n) {
        log("[服务器配对] 点击连接 " + n.name + "（" + n.proto + "）");
        toast("连接中 " + n.name + "，看状态卡和日志");
        if (n == serverCurrent && serverConnected) { log("[服务器配对] 已是当前连接，点断开"); disconnectAll("手动断开[服务器配对]"); return; }
        if (serverTesting) log("[服务器配对] 测速进行中，先停测速内核再连接");
        Intent prep = VpnService.prepare(this);
        if (prep != null) { pendingServer = n;
            log("[服务器配对] 需要系统VPN授权（若已有其他VPN在跑，系统会要求切换/确认），弹授权框");
            startActivityForResult(prep, 8); return; }
        log("[服务器配对] VPN授权已就绪");
        launchServer(n);
    }
    void launchServer(Server.SubNode n) {
        // 单飞互斥: 停免费连接
        manualStop = true; everConnected = false; heartbeatGen++; attemptToken++; connGen++;
        pendingLaunch = null; svcActive = false; attemptsLeft = 0; attemptQueue.clear();
        handler.removeCallbacksAndMessages(null); stopOvpn(true); closeForwarder();
        stopWarp("发起服务器连接"); // v0.6.4
        if (probeProc != null) { probeProc.destroy(); probeProc = null; }
        manualStop = false; connMode = 2; serverCurrent = n; serverConnected = false; connected = false; current = null; lastExitIp = null; exitReadFailed = false; // v0.5.8 清免费连接残留, 出口等回读/面板值
        Srv asv = activeServer(); connectedSrvName = asv != null ? asv.name : null; renderServerBar();
        final int gen = ++serverGen;
        Srv bsv = activeServer();
        ConnState.beginServer(gen, n.name, n.proto, bsv != null ? bsv.name : ""); // v0.6.4 先记连接中, 服务确认后推进
        status.setText("状态：[服务器配对] 连接中 " + n.name + " …"); updateCard(); renderServer();
        pool.execute(() -> {
            String serverIp = null;
            try { // 服务器域名先经物理网络解析成IP, 配置里用IP+路由排除防回环(SNI不变)
                android.net.Network phys = physicalNetwork();
                java.net.InetAddress[] addrs = phys != null
                    ? phys.getAllByName(n.server) : java.net.InetAddress.getAllByName(n.server);
                for (java.net.InetAddress a : addrs)
                    if (a instanceof java.net.Inet4Address) { serverIp = a.getHostAddress(); break; }
            } catch (Exception e) { log("[服务器配对] 服务器域名解析失败(" + n.server + "): " + e.getClass().getSimpleName()); }
            String exclude = "8.8.8.8,1.1.1.1" + (serverIp != null ? "," + serverIp : "");
            log("[服务器配对] 发起连接 " + n.name + " (" + n.proto + " " + n.server + ":" + n.port
                + (serverIp != null && !serverIp.equals(n.server) ? " -> " + serverIp : "") + ") gen=" + gen);
            boolean chinaDirect = ChinaDirect.enabled(this); // v0.6.5 国内直连开关
            log("[国内直连] " + (chinaDirect
                    ? "开（GEOSITE,cn + GEOIP,CN 直连, 其余走家宽）" : "关（全部走家宽）"));
            if (n.directExit()) { // v0.6.5 直出协议连接前明说, 不让用户误以为家宽出口
                log("[服务器配对] 🟡 " + n.name + " 是直连协议: 出口是服务器IP（机房IP），不是家宽住宅IP");
                runOnUiThread(() -> toast("🟡 出口是服务器IP，不是家宽"));
            }
            Intent svc = new Intent(this, ServerVpnService.class);
            svc.setAction(ServerVpnService.ACTION_START);
            svc.putExtra("config", Server.connectConfig(n, serverIp, chinaDirect));
            svc.putExtra("excludeIps", exclude);
            svc.putExtra("name", n.name); svc.putExtra("gen", gen);
            svc.putExtra("proto", n.proto);
            Srv csv = activeServer(); svc.putExtra("srvName", csv != null ? csv.name : ""); // v0.6.4
            runOnUiThread(() -> { try {
                log("[服务器配对] 启动连接服务，等TUN建立…");
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
            } catch (Throwable t) { log("[服务器配对] 启动服务异常: " + t); toast("启动失败，看日志"); } });
        });
    }
    void stopServer(String why) {
        ConnState.clear(ConnState.MODE_SERVER); // v0.6.4 真断开才清, 之后才显示未连接
        if (serverCurrent == null && !serverConnected) return;
        serverGen++; serverConnected = false;
        try { Intent svc = new Intent(this, ServerVpnService.class);
            svc.setAction(ServerVpnService.ACTION_STOP); svc.putExtra("final", true); startService(svc); }
        catch (Throwable ignored) {}
        if (connMode == 2) connMode = 0;
        serverCurrent = null; connectedSrvName = null; log(why); renderServer(); renderServerBar(); updateCard();
    }
    void disconnectAll(String why) {
        if (autoBusy) cancelAuto(why);
        pendingAuto = false;
        manualStop = true; everConnected = false; heartbeatGen++; attemptToken++; connGen++;
        pendingLaunch = null; svcActive = false; attemptsLeft = 0; attemptQueue.clear();
        handler.removeCallbacksAndMessages(null); stopOvpn(true); connected = false; closeForwarder();
        stopWarp("手动断开"); // v0.6.4
        stopServer(why);
        log(why);
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        current = null; connMode = 0; lastExitIp = null; exitReadFailed = false; ConnState.clearAll(); status.setText("状态：已断开"); updateCard();
        updateAutoBtn(); // v0.5.9 断开后按当前Tab显示面板出口或隐藏出口位, 不再显示—
    }
    // ===== v0.4.2 出口节点：订阅链接 /s/<令牌> 同源派生面板接口 =====
    String[] panelBaseToken() { // {base, token}，非订阅短链返回 null
        Srv a = activeServer();
        String url = (a != null ? a.url : getPreferences(MODE_PRIVATE).getString("server", "")).trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("^(https?://[^/]+)/s/([A-Za-z0-9_-]{16,64})").matcher(url);
        return m.find() ? new String[]{m.group(1), m.group(2)} : null;
    }
    static String flagOf(String code) {
        if (code == null || code.length() != 2) return "🌐";
        return new String(Character.toChars(0x1F1E6 + code.charAt(0) - 'A'))
             + new String(Character.toChars(0x1F1E6 + code.charAt(1) - 'A'));
    }
    static String countryCnCode(String code, String fallback) {
        if (code != null && code.length() == 2) {
            try { String cn = new Locale("", code.toUpperCase(Locale.US)).getDisplayCountry(Locale.CHINESE);
                if (cn != null && !cn.isEmpty() && !cn.equalsIgnoreCase(code)) return cn; } catch (Exception ignored) {}
        }
        return fallback == null || fallback.isEmpty() ? String.valueOf(code) : fallback;
    }
    void renderExitSelection() { // v0.5.9 国家网格 + 只列所选国家节点; 当前出口置顶, 出口IP以面板exit_ip为准
        if (exitCountries == null || exitList == null) return;
        String currentCode = exitCurrent != null ? exitCurrent.optString("country_code").toUpperCase(Locale.US) : "";
        if (selectedExitCountry == null || selectedExitCountry.isEmpty()) selectedExitCountry = currentCode;
        // 国家清单: 优先面板countries, 缺失时从节点聚合
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<>();
        LinkedHashMap<String, String> names = new LinkedHashMap<>();
        if (exitCountriesData != null) for (int i = 0; i < exitCountriesData.length(); i++) {
            JSONObject c = exitCountriesData.optJSONObject(i); if (c == null) continue;
            String code = c.optString("code").toUpperCase(Locale.US); if (code.isEmpty()) continue;
            counts.put(code, c.optInt("available")); names.put(code, c.optString("name"));
        }
        for (JSONObject n : allExitNodes) {
            String code = n.optString("country_code").toUpperCase(Locale.US); if (code.isEmpty()) continue;
            if (!counts.containsKey(code)) { counts.put(code, 0); names.put(code, n.optString("country")); }
            if (exitCountriesData == null) counts.put(code, counts.get(code) + 1);
        }
        if (selectedExitCountry.isEmpty() && !counts.isEmpty())
            selectedExitCountry = counts.keySet().iterator().next();
        exitCountries.removeAllViews();
        List<String> codes = new ArrayList<>(counts.keySet());
        for (int r = 0; r < codes.size(); r += 3) {
            LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = r; i < Math.min(r + 3, codes.size()); i++) {
                final String code = codes.get(i);
                final String name = countryCnCode(code, names.get(code));
                boolean isCurrent = code.equals(currentCode), isSelected = code.equals(selectedExitCountry);
                Button b = btn(flagOf(code) + " " + name + " " + counts.get(code) + "台"
                    + (isCurrent ? "\n● 当前" : isSelected ? "\n正在看" : ""));
                b.setTextSize(13); b.setMaxLines(2); b.setPadding(2, dp(5), 2, dp(5));
                if (isCurrent) { b.setBackgroundColor(Color.rgb(46,125,50)); b.setTextColor(Color.WHITE); }
                else if (isSelected) { b.setBackgroundColor(Color.rgb(21,101,192)); b.setTextColor(Color.WHITE); }
                else { b.setBackgroundColor(Color.rgb(227,242,253)); b.setTextColor(Color.rgb(13,71,161)); }
                b.setOnClickListener(v -> {
                    selectedExitCountry = code;
                    renderExitSelection();
                    if (exitSwitching) { toast("正在切换中，稍等"); return; }
                    if (code.equals(currentCode)) {
                        toast("● 已经是" + name + "出口，可点下方节点换一台");
                    } else {
                        toast("正在切换出口到 " + flagOf(code) + " " + name + "…");
                        switchExit(new JSONObject(), "country", code, flagOf(code) + " " + name);
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
                lp.setMargins(i == r ? 0 : dp(4), dp(2), 0, dp(2));
                row.addView(b, lp);
            }
            for (int i = Math.min(r + 3, codes.size()); i < r + 3; i++)
                row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
            exitCountries.addView(row);
        }
        // 所选国家节点, 当前出口置顶
        List<JSONObject> shown = new ArrayList<>();
        for (JSONObject n : allExitNodes)
            if (selectedExitCountry.equalsIgnoreCase(n.optString("country_code"))) shown.add(n);
        shown.sort((a, b) -> Boolean.compare(b.optBoolean("active"), a.optBoolean("active")));
        boolean hasActive = false;
        for (JSONObject n : shown) if (n.optBoolean("active")) hasActive = true;
        if (!hasActive && exitCurrent != null && selectedExitCountry.equals(currentCode)) {
            try { JSONObject synth = new JSONObject(exitCurrent.toString());
                synth.put("active", true); synth.put("ip", exitCurrent.optString("exit_ip"));
                synth.put("id", ""); shown.add(0, synth); } catch (Exception ignored) {}
        }
        String selName = countryCnCode(selectedExitCountry, names.get(selectedExitCountry));
        if (exitListHeader != null) exitListHeader.setText(shown.isEmpty()
            ? selName + "暂时没有可选节点，换个国家试试。"
            : "下面是" + selName + "的 " + shown.size() + " 台节点，点一台就换到这台"
              + (selectedExitCountry.equals(currentCode) ? "；● 当前出口在最上面。" : "。"));
        exitNodes.clear();
        List<String> rowTexts = new ArrayList<>(); List<Boolean> rowActive = new ArrayList<>();
        for (JSONObject n : shown) {
            exitNodes.add(n);
            JSONObject p = n.optJSONObject("purity");
            String purity = p != null && !p.isNull("score")
                ? "纯净度 " + p.optInt("score") + " " + p.optString("level") : "纯净度未测";
            long lat = n.optLong("latency_ms", -1);
            String detail = purity + " · " + (lat >= 0 ? lat + "ms" : "延迟未测")
                + (n.optString("isp").isEmpty() ? "" : " · " + n.optString("isp"));
            rowActive.add(n.optBoolean("active"));
            if (n.optBoolean("active")) {
                String exitIp = exitCurrent != null && !exitCurrent.optString("exit_ip").isEmpty()
                    ? exitCurrent.optString("exit_ip") : n.optString("ip");
                String nodeIp = n.optString("ip");
                rowTexts.add("● 当前出口 " + flagOf(n.optString("country_code")) + " "
                    + countryCnCode(n.optString("country_code"), n.optString("country")) + " " + exitIp
                    + "\n" + detail
                    + (!nodeIp.isEmpty() && !nodeIp.equals(exitIp)
                        ? " · 节点IP " + nodeIp + "（与出口不同属正常）" : ""));
            } else {
                rowTexts.add(flagOf(n.optString("country_code")) + " "
                    + countryCnCode(n.optString("country_code"), n.optString("country"))
                    + " 节点 " + n.optString("ip") + "\n" + detail + " · 点我切换");
            }
        }
        // v0.6.12 出口节点行铺开在整页滚动里(复用行视图), 不再嵌套ListView截走滑动
        final List<JSONObject> snapExit = new ArrayList<>(exitNodes);
        runOnUiThread(() -> {
            while (exitList.getChildCount() > rowTexts.size()) exitList.removeViewAt(exitList.getChildCount() - 1);
            for (int i = 0; i < rowTexts.size(); i++) {
                TextView t;
                if (i < exitList.getChildCount()) t = (TextView) exitList.getChildAt(i);
                else { t = new TextView(this); t.setTextSize(13); t.setPadding(dp(6), dp(7), dp(6), dp(7));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                    lp.setMargins(0, 0, 0, dp(1)); exitList.addView(t, lp); }
                t.setText(rowTexts.get(i));
                if (rowActive.get(i)) { t.setBackgroundColor(Color.rgb(200,230,201)); t.setTextColor(Color.rgb(27,94,32)); }
                else { t.setBackgroundColor(Color.WHITE); t.setTextColor(Color.rgb(38,50,56)); }
                JSONObject n = snapExit.get(i);
                if (t.getTag() != n) { t.setTag(n); final JSONObject fn = n;
                    t.setOnClickListener(v -> {
                        if (fn.optBoolean("active")) { toast("● 这台已经是当前出口"); return; }
                        String label = flagOf(fn.optString("country_code")) + " "
                            + countryCnCode(fn.optString("country_code"), fn.optString("country")) + "节点 " + fn.optString("ip");
                        toast("正在切换出口到 " + label + "…");
                        switchExit(new JSONObject(), "node_id", fn.optString("id"), label); }); }
            }
        });
    }
    String httpPanel(String method, String url, String json) throws Exception {
        try { return httpPanelOnce(method, url, json, false); }
        catch (Exception e) { // 自签证书面板兜底(用户自己的服务器)
            return httpPanelOnce(method, url, json, true); }
    }
    String httpPanelOnce(String method, String url, String json, boolean insecure) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (insecure && c instanceof javax.net.ssl.HttpsURLConnection) {
            javax.net.ssl.TrustManager[] tm = { new javax.net.ssl.X509TrustManager() {
                public void checkClientTrusted(java.security.cert.X509Certificate[] ch, String a) {}
                public void checkServerTrusted(java.security.cert.X509Certificate[] ch, String a) {}
                public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; } } };
            javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
            sc.init(null, tm, new java.security.SecureRandom());
            ((javax.net.ssl.HttpsURLConnection) c).setSSLSocketFactory(sc.getSocketFactory());
            ((javax.net.ssl.HttpsURLConnection) c).setHostnameVerifier((h, s) -> true);
        }
        c.setConnectTimeout(12000); c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "LaobingHomeIP/0.4");
        c.setRequestMethod(method);
        if (json != null) { c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (java.io.OutputStream os = c.getOutputStream()) { os.write(json.getBytes(StandardCharsets.UTF_8)); } }
        int code = c.getResponseCode();
        java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = in != null ? readAll(in) : "";
        if (code >= 400) throw new Exception("HTTP " + code + " " + body);
        return body;
    }
    void refreshExitPane() { // 配对成功后调用：显示出口区并拉取
        Srv av = activeServer();
        if (av != null && "import".equals(av.kind)) {
            runOnUiThread(() -> { if (exitPane != null) exitPane.setVisibility(View.GONE); }); return; }
        String[] bt = panelBaseToken();
        if (bt == null || subNodes.isEmpty()) {
            runOnUiThread(() -> { if (exitPane != null) exitPane.setVisibility(View.GONE); });
            if (!subNodes.isEmpty())
                log("[出口节点] 订阅链接不是面板短链，无法在App里换出口（粘贴面板「节点订阅」的订阅链接即可）");
            return;
        }
        runOnUiThread(() -> exitPane.setVisibility(View.VISIBLE));
        fetchExitNodes(bt);
    }
    void fetchExitNodes(String[] bt) {
        pool.execute(() -> {
            try {
                JSONObject d = new JSONObject(httpPanel("GET",
                    bt[0] + "/app/" + bt[1] + "/exit-nodes", null));
                renderExit(d);
            } catch (Exception e) {
                log("[出口节点] 拉取失败: " + e.getMessage()
                    + "（面板需更新到含出口节点接口的版本）");
                runOnUiThread(() -> exitHeader.setText("当前出口：拉取失败，面板可能还没更新到新版"));
            }
        });
    }
    void renderExit(JSONObject d) {
        Srv a = activeServer(); if (a != null) { a.exitCache = d.toString(); saveServers(); } // v0.4.8 出口缓存随台保存
        JSONObject cur = d.optJSONObject("current");
        if (cur != null && !cur.optString("exit_ip").isEmpty()) { // v0.5.8 面板当前出口供状态卡兜底显示; 出口变了清旧回读防显示旧IP
            // 直连实际出口与面板家宽出口无关, 面板变化不许清掉直连回读真值
            if (!cur.optString("exit_ip").equals(panelExitIp)
                    && !(serverCurrent != null && serverCurrent.directExit())) lastExitIp = null;
            panelExitIp = cur.optString("exit_ip"); }
        org.json.JSONArray countries = d.optJSONArray("countries");
        org.json.JSONArray nodes = d.optJSONArray("nodes");
        String header = cur == null ? "当前出口：服务器还没连上家宽节点"
            : "当前出口：" + flagOf(cur.optString("country_code")) + " "
              + countryCnCode(cur.optString("country_code"), cur.optString("country"))
              + " " + cur.optString("exit_ip")
              + (cur.optBoolean("exit_verified") ? "（已验证）" : "（验证中）");
        log("[出口节点] " + header + "，可选 " + (nodes != null ? nodes.length() : 0) + " 台");
        runOnUiThread(() -> {
            exitCurrent = cur; exitCountriesData = countries;
            allExitNodes.clear();
            if (nodes != null) for (int i = 0; i < nodes.length(); i++) {
                JSONObject n = nodes.optJSONObject(i); if (n != null) allExitNodes.add(n);
            }
            if (!exitSwitching) exitSwitchLabel = "";
            exitHeader.setText(exitSwitching && !exitSwitchLabel.isEmpty()
                ? "正在切换出口到 " + exitSwitchLabel + "…\n" + header : header);
            renderExitSelection();
            updateCard();
        });
    }
    void switchExit(JSONObject payload, String key, String value, String label) {
        String[] bt = panelBaseToken();
        if (bt == null) { toast("先粘贴面板订阅链接配对"); return; }
        if (exitSwitching) { toast("正在切换中，稍等"); return; }
        exitSwitching = true; exitSwitchLabel = label;
        try { payload.put(key, value); } catch (Exception ignored) {}
        log("[出口节点] 请求切换到 " + label + " …");
        runOnUiThread(() -> { exitHeader.setText("正在切换出口到 " + label + "，请稍等…");
            if (exitListHeader != null) exitListHeader.setText("切换中，下方列表稍后自动更新。"); });
        pool.execute(() -> {
            try {
                JSONObject r = new JSONObject(httpPanel("POST",
                    bt[0] + "/app/" + bt[1] + "/switch", payload.toString()));
                log("[出口节点] 服务器已接受切换 " + r.optString("country")
                    + " " + r.optString("ip") + "，等出口确认…");
                // 轮询确认：switch=done 且当前出口已验证
                for (int i = 0; i < 36; i++) {
                    Thread.sleep(4000);
                    JSONObject d = new JSONObject(httpPanel("GET",
                        bt[0] + "/app/" + bt[1] + "/exit-nodes", null));
                    JSONObject sw = d.optJSONObject("switch");
                    String st = sw != null ? sw.optString("status") : "";
                    JSONObject cur = d.optJSONObject("current");
                    if ("failed".equals(st)) {
                        log("[出口节点] 切换失败: " + sw.optString("error")
                            + "（服务器已恢复原出口）");
                        exitSwitching = false; exitSwitchLabel = "";
                        runOnUiThread(() -> toast("切换失败，已恢复原出口"));
                        renderExit(d); break;
                    }
                    if ("done".equals(st) && cur != null
                            && cur.optBoolean("exit_verified")) {
                        String doneLabel = flagOf(cur.optString("country_code")) + " "
                            + countryCnCode(cur.optString("country_code"), cur.optString("country"))
                            + " " + cur.optString("exit_ip");
                        log("[出口节点] 切换成功，当前出口 " + doneLabel);
                        selectedExitCountry = cur.optString("country_code").toUpperCase(Locale.US);
                        exitSwitching = false; exitSwitchLabel = "";
                        runOnUiThread(() -> toast("✅ 出口已切换到 " + doneLabel));
                        renderExit(d);
                        if (serverConnected) checkExit(); // 本机出口回读对照
                        break;
                    }
                    if (i == 35) { log("[出口节点] 切换确认超时，看服务器面板状态");
                        exitSwitching = false; exitSwitchLabel = ""; renderExit(d); }
                }
            } catch (Exception e) {
                log("[出口节点] 切换请求失败: " + e.getMessage());
                runOnUiThread(() -> toast("切换失败，看日志"));
                fetchExitNodes(bt);
            } finally { exitSwitching = false; exitSwitchLabel = ""; }
        });
    }
    void registerServerReceiver() {
        android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, Intent i) {
                int gen = i.getIntExtra("gen", 0);
                if (gen != serverGen) return;
                String lg = i.getStringExtra("log"), st = i.getStringExtra("state");
                if (lg != null) log(lg);
                if (st == null) return;
                if (st.equals("CONNECTED")) {
                    log("[服务器配对] 已连接 " + (serverCurrent != null ? serverCurrent.name : "") + "，VPN标志应已出现，回读出口IP…");
                    serverConnected = true; connected = true; manualStop = false; renderServerBar();
                    status.setText("状态：[服务器配对] 已连接 " + (serverCurrent != null ? serverCurrent.name : ""));
                    updateCard(); renderServer(); checkExit(); startHeartbeat(); throughputProbe();
                    if (autoBusy) { // v0.4.9 一键连接成功收尾, 大按钮随即变断开
                        log("[一键连接] ✅ 已连接 " + (serverCurrent != null ? serverCurrent.name : "")
                            + "（握手整圈 " + (autoCandidate != null ? autoCandidate.handshakeMs : -1)
                            + "ms, 第 " + (autoIdx + 1) + "/" + autoQueue.size() + " 个尝试成功）");
                        autoBusy = false; autoCandidate = null; autoQueue.clear(); updateAutoBtn(); }
                    try { if (wakeLock == null) { android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                        wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "laobing:vpn");
                        wakeLock.setReferenceCounted(false); }
                        if (!wakeLock.isHeld()) wakeLock.acquire(4 * 3600 * 1000L); } catch (Throwable ignored) {}
                } else if (st.equals("DISCONNECTED") || st.startsWith("ERROR:")) {
                    Server.SubNode failed = serverCurrent;
                    if (serverConnected || st.startsWith("ERROR:"))
                        log("[服务器配对] 连接断开/失败: " + st + "（TUN保持防回落, 点断开恢复直连或换节点重连）");
                    serverConnected = false; connected = false; heartbeatGen++; renderServerBar();
                    status.setText("状态：[服务器配对] " + st); updateCard(); renderServer();
                    if (autoBusy && failed != null && failed == autoCandidate) {
                        // v0.4.9 一键连接当前协议真连接失败, 自动换下一个
                        log("[一键连接] ❌ " + failed.name + " 连接失败（" + st + "）"
                            + (autoIdx + 1 < autoQueue.size()
                                ? ", 自动换下一个 " + autoQueue.get(autoIdx + 1).name
                                : ", 这是最后一个候选"));
                        autoTriedFails.add(failed.name + ": 连接失败 " + st);
                        autoIdx++;
                        tryNextAuto(autoGen);
                    }
                    updateAutoBtn();
                }
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(ServerVpnService.ACTION_STATE);
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, RECEIVER_NOT_EXPORTED);
        else registerReceiver(r, f);
    }
}
