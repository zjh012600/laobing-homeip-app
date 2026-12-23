# 云上老兵 · 家宽 App

没服务器，装上就能用；有自己的服务器，粘贴一条订阅链接就能切成自己的住宅出口。

这是一个安卓 App，帮你把手机的网络出口换到别的地方。两种用法：

## 两种模式

### 1. 免费连接（没服务器也能用）

打开 App，它会自动拉一份公开的志愿者节点清单（来自 VPNGate），测速后连最快的一台，或者你自己点一台连。连上后手机的出口 IP 就变成那台志愿者机器的 IP，很多是真人家里宽带的地址。

- 还可以开「WARP 前置」：先经过 Cloudflare 的 WARP 再到志愿者节点，本地网络不好连时多一条路。
- 志愿者节点是别人免费分享的，速度和稳定性没保证，随时可能连不上，换一台再试就行。

### 2. 服务器配对（有自己的家宽版服务器）

如果你自己有一台装了「云上老兵·家宽版」的服务器：

1. 打开服务器面板 → 节点订阅 → 复制订阅链接；
2. 回到 App「服务器配对」，把链接粘贴进去保存；
3. 点一键连接，App 会自动测五种协议（VMess / VLESS / Hysteria2 / TUIC / AnyTLS），选通的最快的连；
4. 还能在 App 里直接换出口国家/节点，不用再开面板。

可以添加多台服务器，顶部标签来回切。

## 下载

到本仓库的 **Releases** 页面下载最新 APK，装到手机上即可（安卓 8.0 / API 26 以上，目前只提供 arm64 版，绝大多数近几年的手机都是这个架构）。

安装时系统可能提示「未知来源」，按提示允许安装即可。首次连接会弹系统 VPN 授权，点允许。

## 反馈问题

连不上、闪退、想提建议，去反馈帖留言（不用注册账号）：

**https://laobing.loveyaogu.com/posts/homeip-app-feedback.html**

App 里点「反馈问题」会先生成一份脱敏过的日志摘要（订阅链接、密码、令牌都会被遮掉），复制后粘贴到反馈帖，方便定位问题。发之前你可以自己先看一眼内容。

## 隐私说明（说人话版）

- **不收集你的数据。** 没有账号系统，没有统计埋点，不往我们的服务器上报你的使用记录。
- **订阅链接只存在你手机本机**（App 私有存储里），不会上传。链接里含的节点密码、UUID 等也一样只在本机用。
- WARP 前置用的账号是 App 在你手机上免邮箱自动注册的，私钥只存本机。
- 免费连接的节点清单、出口 IP 查询、测速，会访问 VPNGate、Cloudflare、ip-api 等公开服务——这是查「我现在的出口 IP 是哪」这类功能本身需要的，对方能看到你的 IP，这是所有查 IP 服务的常态。
- 反馈日志只有你主动点「反馈问题」并粘贴发送时才会离开手机，且发送前已脱敏。

### 志愿者节点的风险（重要）

免费连接走的是**陌生人分享的志愿者机器**。你的流量会经过人家的电脑：

- 对方理论上可能看到你访问了哪些网站（加密的 https 内容看不到，但域名可能看得到），也可能留记录；
- **不要在免费连接下登录银行、支付等重要账号**，不要输重要密码；
- 速度、稳定性、能用多久都不保证，节点说没就没。

想要稳定和放心，就用第二种模式：自己的服务器，出口是自己的住宅 IP，流量只经过你自己的机器。家宽版服务器程序也是开源的，见同账号下的 `laobing-homeip` 仓库。

## 自己编译

需要 JDK 17 和 Android SDK（platform android-34、任意 build-tools）。

```bash
# 1. 拉第三方依赖（AAR/JAR）到 libs-full/
python3 fetch-deps.py

# 2. 放两个原生内核到 app/src/main/jniLibs/arm64-v8a/
#    libmihomo.so  —— Mihomo 安卓 arm64 版改名（来源见 THIRD_PARTY.md）
#    libusque.so   —— 用本仓库 usque-fork/ 源码编译（见 THIRD_PARTY.md）

# 3. 生成你自己的签名 keystore（仓库里不带签名文件）
keytool -genkeypair -keystore debug.keystore -alias androiddebugkey \
  -keyalg RSA -keysize 2048 -validity 10000
# 按提示设置密码；自己记住，别把 keystore 和密码提交到任何仓库

# 4. 构建
export ANDROID_HOME=/你的/Android/Sdk
export JAVA_HOME=/你的/jdk-17
export KEYSTORE_PASS=你刚设置的密码
bash build-manual2.sh
```

产物是根目录下的 `laobing-homeip-v<版本号>.apk`。

注意：自己签名的 APK 和官方 Release 的签名不同，装之前要先卸载官方版（数据会清掉，订阅链接记得先留一份）。

也可以用 Gradle 打开工程构建（`app/build.gradle` 已声明依赖），但原生内核 `.so` 仍需按上面第 2 步自己放。

## 许可证

本仓库代码以 **GPL-3.0** 开源，见 [LICENSE](LICENSE)。
用到的第三方组件及其许可证见 [THIRD_PARTY.md](THIRD_PARTY.md)。
