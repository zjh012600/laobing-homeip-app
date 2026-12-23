# 第三方组件与许可证

本 App 自身代码为 GPL-3.0（见 LICENSE）。下面是它用到的第三方组件：有的以二进制（.so / AAR）形式打进 APK，有的在构建时从 Maven 拉取。各自版权归原作者，许可证以其上游仓库为准。

| 组件 | 用途 | 版本（本仓库所用） | 许可证 | 来源 |
|---|---|---|---|---|
| Mihomo（MetaCubeX） | 五协议出站 + WARP WireGuard 出站内核，以 `libmihomo.so` 内嵌 | v1.19.35（安卓 arm64） | GPL-3.0 | https://github.com/MetaCubeX/mihomo |
| usque（Diniboy1123） | WARP MASQUE 通道，以 `libusque.so` 内嵌；本仓库 `usque-fork/` 是带本项目补丁的源码 | v5.0.0 基线 + 本项目补丁 | MIT | https://github.com/Diniboy1123/usque |
| hev-socks5-tunnel（heiher） | TUN 转 SOCKS5（服务器配对模式），经 AAR 传递依赖引入 | 2.21.0（AAR） | MIT（含 lwIP，BSD-3-Clause） | https://github.com/heiher/hev-socks5-tunnel |
| io.github.tim06 openvpn / basevpnprotocols / vpnprotocolsnotification | OpenVPN 安卓库（免费连接模式） | 1.1.3 / 1.1.0 / 1.1.0 | Apache-2.0（Maven POM 声明） | https://github.com/tim06/VPNProtocols |
| OpenVPN 3 Core Library（ovpn3） | 上面 tim06 库内含的 OpenVPN 3 引擎（`libovpn3.so`） | 随 tim06 AAR | AGPL-3.0 或 MPL-2.0 双授权（上游声明） | https://github.com/OpenVPN/openvpn3 |
| AndroidX / Kotlin / kotlinx-coroutines 等 | tim06 库的传递依赖，构建时由 `fetch-deps.py` 从 Google Maven / Maven Central 拉取 | 见 fetch-deps.py | Apache-2.0 | https://developer.android.com/jetpack/androidx 、https://kotlinlang.org |
| VPNGate | 免费连接的志愿者节点清单数据（运行时拉取，`seed.csv` 为内置兜底快照） | — | 数据来自 VPNGate 公开清单，使用条款见其网站 | https://www.vpngate.net |
| Cloudflare WARP | WARP 前置的出口服务（运行时免邮箱注册） | — | 服务条款见 Cloudflare | https://developers.cloudflare.com/warp-client |

## 说明与待核项

- **Mihomo 二进制不在本仓库里。** 自己编译时去上游 Releases 下安卓 arm64 版，改名为 `libmihomo.so` 放到 `app/src/main/jniLibs/arm64-v8a/`。上游要求：非 MetaCubeX 关联的下游项目名称里不要带 "mihomo" 字样，本项目遵守。
- **usque 补丁源码在本仓库 `usque-fork/`**（MIT，保留上游 LICENSE.md）。补丁包括安卓 DNS 解析、TLS 指纹伪装等，文件里有注释标注。编译 `libusque.so`：在 `usque-fork/` 下用 Go 交叉编译 `GOOS=android GOARCH=arm64`（需要较新 Go 版本，见 go.mod）。
- **ics-openvpn（de.blinkt）**：本 App 没有直接打包它。tim06 的库在血统上与 ics-openvpn/OpenVPN3 有关（其 README/POM 未逐项说明每一部分的来源），本 App 实际调用的是 tim06 AAR 里的 ovpn3 ClientAPI。ics-openvpn 本身为 GPL 授权；如需逐文件核对 tim06 AAR 的组成，请以上游仓库为准——**此项为待核**，本表不替上游做保证。
- **ovpn3 的双授权**：OpenVPN 3 上游声明 AGPL-3.0 / MPL-2.0 双授权。本仓库以 GPL-3.0 发布自有代码；分发含 ovpn3 的 APK 时，请同时遵守 ovpn3 所选授权的条款。
- **seed.csv**：VPNGate 公开清单的一次快照（98 台志愿者节点，含其公开的 OpenVPN 配置，配置里的客户端证书/私钥是 VPNGate 所有配置共用的 dummy 值，非任何人的私人凭据）。节点会过期失效，App 运行时会拉新清单，seed 只是断网兜底。
- 表中版本号为本仓库当前构建所用；上游更新后以其仓库为准。
