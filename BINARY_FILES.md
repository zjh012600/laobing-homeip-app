# 二进制文件清单（推送时注意）

本暂存目录里有两类二进制，处理方式不同：

## 1. 图标 PNG：已在暂存目录内，应进仓库

文本推送工具（push_files）传不了二进制，这 12 个文件需要用 git 直接提交，或走能传二进制的通道：

| 文件 | 大小（字节） |
|---|---|
| app/src/main/res/drawable/ic_launcher_background.png | 1579 |
| app/src/main/res/drawable/ic_launcher_foreground.png | 14288 |
| app/src/main/res/mipmap-mdpi/ic_launcher.png | 2141 |
| app/src/main/res/mipmap-mdpi/ic_launcher_round.png | 2141 |
| app/src/main/res/mipmap-hdpi/ic_launcher.png | 3282 |
| app/src/main/res/mipmap-hdpi/ic_launcher_round.png | 3282 |
| app/src/main/res/mipmap-xhdpi/ic_launcher.png | 4476 |
| app/src/main/res/mipmap-xhdpi/ic_launcher_round.png | 4476 |
| app/src/main/res/mipmap-xxhdpi/ic_launcher.png | 6760 |
| app/src/main/res/mipmap-xxhdpi/ic_launcher_round.png | 6760 |
| app/src/main/res/mipmap-xxxhdpi/ic_launcher.png | 9311 |
| app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png | 9311 |

## 2. 原生内核 .so：不在暂存目录内，也不进仓库

| 文件 | 大小 | 来源 |
|---|---|---|
| app/src/main/jniLibs/arm64-v8a/libmihomo.so | 约 62 MB | Mihomo 上游安卓 arm64 发行版改名，见 THIRD_PARTY.md |
| app/src/main/jniLibs/arm64-v8a/libusque.so | 约 14 MB | 用本仓库 usque-fork/ 源码交叉编译，见 THIRD_PARTY.md |

`.gitignore` 已忽略 `app/src/main/jniLibs/`，构建前按 README「自己编译」第 2 步放入。

## 3. 明确不进仓库的

- `debug.keystore`（签名文件，自己生成，见 README）
- `local.properties`（本机 SDK 路径）
- `libs/`、`libs-full/`（构建时由 fetch-deps.py 拉取）
- 历史 APK、构建目录

## 4. v0.6.5 起新增：国内直连规则库（不进仓库）

| 文件 | 大小 | 来源 |
|---|---|---|
| app/src/main/assets/geoip.metadb | 约 8.2 MB | MetaCubeX/meta-rules-dat geoip.metadb |
| app/src/main/assets/geosite.dat | 约 4.2 MB | MetaCubeX/meta-rules-dat geosite.dat |

`app/src/main/assets/cn_routes.txt`（CN 网段文本）进仓库。两个二进制规则库
构建前从上游下载放入 assets/，或从 Release APK 解包取出；App 内也会
168 小时自动更新。
