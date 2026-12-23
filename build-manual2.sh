#!/bin/bash
# 手工构建 v2：含全部传递依赖（v0.1 漏 coroutines/androidx/vpnstate 致启动 NoClassDefFound 崩溃）
# 用法（环境变量）：
#   JAVA_HOME       JDK 17 目录（必填，或 java 已在 PATH）
#   ANDROID_HOME    Android SDK 目录（或 ANDROID_SDK_ROOT；必填）
#   KEYSTORE        签名 keystore 路径（默认 ./debug.keystore，自己生成，见 README）
#   KEYSTORE_PASS   keystore 密码（必填，不要把真实密码写进脚本/仓库）
#   KEY_PASS        key 密码（默认同 KEYSTORE_PASS）
#   VERSION         产物版本号（默认 0.6.2）
# 前置：先跑 python3 fetch-deps.py 拉依赖到 libs-full/；
#       app/src/main/jniLibs/arm64-v8a/ 下放 libmihomo.so、libusque.so（见 THIRD_PARTY.md）。
set -e
cd "$(dirname "$0")"
VERSION="${VERSION:-0.6.2}"
if [ -n "$JAVA_HOME" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi
SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
if [ -z "$SDK" ]; then echo "请设置 ANDROID_HOME（Android SDK 目录）" >&2; exit 1; fi
BT=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)
AJAR="$SDK/platforms/android-34/android.jar"
if [ -z "$BT" ] || [ ! -f "$AJAR" ]; then echo "SDK 里缺 build-tools 或 platforms/android-34" >&2; exit 1; fi
if [ ! -d libs-full ]; then echo "缺 libs-full/，先跑 python3 fetch-deps.py" >&2; exit 1; fi
for so in libmihomo.so libusque.so; do
  if [ ! -f "app/src/main/jniLibs/arm64-v8a/$so" ]; then echo "缺 app/src/main/jniLibs/arm64-v8a/$so，见 THIRD_PARTY.md" >&2; exit 1; fi
done
KEYSTORE="${KEYSTORE:-debug.keystore}"
if [ -z "$KEYSTORE_PASS" ]; then echo "请设置 KEYSTORE_PASS（keystore 密码）" >&2; exit 1; fi
KEY_PASS="${KEY_PASS:-$KEYSTORE_PASS}"
rm -rf build2 && mkdir -p build2/gen build2/classes build2/dex build2/aar build2/reszips

# 选依赖：同 artifact 取最高版，排除 multiplatform 空包/common 重复类
python3 - <<'PY'
import os, re, shutil
files = os.listdir('libs-full')
exclude_exact = {
 'kotlin-stdlib-common-1.8.20.jar','kotlin-stdlib-common-1.9.22.jar',
 'kotlinx-coroutines-core-1.6.4.jar','kotlinx-coroutines-core-1.7.3.jar',
 'kotlinx-serialization-core-1.6.3.jar','kotlinx-serialization-protobuf-1.6.3.jar',
 'okio-3.4.0.jar','atomicfu-0.17.0.jar','datastore-core-okio-1.1.1.jar',
 'datastore-core-jvm-1.1.1.jar','datastore-preferences-core-1.1.1.jar',
 'annotation-1.3.0.jar','annotation-1.8.0.jar','annotations-13.0.jar',
 'lifecycle-common-2.8.2.jar','lifecycle-runtime-2.3.1.aar','lifecycle-runtime-2.8.2.aar',
 'lifecycle-runtime-ktx-2.8.2.aar','datastore-1.1.1.aar','datastore-core-1.1.1.aar',
 'datastore-preferences-1.1.1.aar','kotlin-stdlib-jdk7-1.8.20.jar','kotlin-stdlib-jdk8-1.8.20.jar',
 'lifecycle-livedata-core-2.3.1.aar','lifecycle-viewmodel-2.3.1.aar','savedstate-1.1.0.aar',
 'collection-1.0.0.jar','concurrent-futures-1.0.0.jar',
}
sel = [f for f in files if f not in exclude_exact]
os.makedirs('build2/deps', exist_ok=True)
for f in sel:
    shutil.copy(f'libs-full/{f}', f'build2/deps/{f}')
print(len(sel), 'deps selected')
PY

for a in build2/deps/*.aar; do n=$(basename $a .aar); mkdir -p build2/aar/$n; (cd build2/aar/$n && unzip -q -o ../../../$a); done

# 资源：每个 aar res 单独 compile，link 时合并
RESZIPS=""
for d in build2/aar/*/res; do
  [ -d "$d" ] || continue
  n=$(basename $(dirname $d))
  if [ -n "$(find $d -type f | head -1)" ]; then
    $BT/aapt2 compile --dir $d -o build2/reszips/$n.zip
    RESZIPS="$RESZIPS build2/reszips/$n.zip"
  fi
done

# v0.6.0 App自身资源(图标mipmap/drawable)也要编译
$BT/aapt2 compile --dir app/src/main/res -o build2/reszips/app.zip
RESZIPS="$RESZIPS build2/reszips/app.zip"

# manifest 合并：库的 application 子元素 + 权限并入 app manifest
python3 - <<'PY'
import os, re, glob
app = open('app/src/main/AndroidManifest.xml').read()
perms = set(re.findall(r'<uses-permission[^>]*android:name="([^"]+)"', app))
extra_perms, children, seen = [], [], set()
for mf in sorted(glob.glob('build2/aar/*/AndroidManifest.xml')):
    s = open(mf, encoding='utf-8', errors='ignore').read()
    for p in re.findall(r'<uses-permission[^>]*android:name="([^"]+)"', s):
        if p not in perms:
            perms.add(p); extra_perms.append(f'    <uses-permission android:name="{p}" />')
    m = re.search(r'<application[^>]*>(.*)</application>', s, re.S)
    if not m: continue
    body = m.group(1)
    # top-level elements with android:name
    for el in re.finditer(r'<(activity|service|receiver|provider|meta-data)\b[^>]*(?:/>|>.*?</\1>)', body, re.S):
        frag = el.group(0)
        nm = re.search(r'android:name="([^"]+)"', frag)
        key = (el.group(1), nm.group(1) if nm else frag[:60])
        if key in seen: continue
        # app manifest already declares OpenVPNService
        if 'com.tim.openvpn.service.OpenVPNService' in frag: continue
        # v0.1.2: 纯 Activity 不用 AppCompat/AppStartup, 启动期 provider 是崩溃嫌疑面, 剔除
        if 'androidx.startup.InitializationProvider' in frag: continue
        if 'androidx.profileinstaller' in frag: continue
        seen.add(key)
        frag = re.sub(r'\s*tools:[a-zA-Z]+="[^"]*"', '', frag)
        children.append('        ' + frag.replace('\n', '\n        '))
merged = app.replace('</application>', '\n'.join(children) + '\n    </application>')
merged = merged.replace('<application', '\n'.join(extra_perms) + '\n    <application', 1)
# ensure tools ns not needed; strip any tools: attrs
merged = re.sub(r'\s*tools:[a-zA-Z]+="[^"]*"', '', merged)
open('build2/AndroidManifest.xml', 'w').write(merged)
print('manifest children', len(children), 'extra perms', len(extra_perms))
PY

$BT/aapt2 link -o build2/unsigned.apk -I $AJAR --manifest build2/AndroidManifest.xml \
  --java build2/gen --output-text-symbols build2/symbols.txt \
  --min-sdk-version 26 --target-sdk-version 34 $RESZIPS

# 为每个库包生成 R.java（含 styleable 数组）
python3 - <<'PY'
import re, os, glob
syms, styleables = {}, {}
for line in open('build2/symbols.txt'):
    line = line.strip()
    m = re.match(r'int (\w+) (\w+) (0x[0-9a-fA-F]+)$', line)
    if m: syms.setdefault(m.group(1), []).append((m.group(2), m.group(3))); continue
    m = re.match(r'int\[\] styleable (\w+) \{ ([^}]*) \}$', line)
    if m: styleables[m.group(1)] = m.group(2)
pkgs = set()
for mf in glob.glob('build2/aar/*/AndroidManifest.xml'):
    m = re.search(r'package="([^"]+)"', open(mf, encoding='utf-8', errors='ignore').read())
    if m: pkgs.add(m.group(1))
pkgs.add('cc.laobing.homeip')
for pkg in pkgs:
    path = 'build2/gen/' + pkg.replace('.', '/')
    os.makedirs(path, exist_ok=True)
    parts = []
    for t, items in syms.items():
        parts.append(f'  public static final class {t} {{ ' + ' '.join(f'public static final int {n}={v};' for n, v in items) + ' }')
    if styleables:
        body = ' '.join(f'public static final int[] {n} = {{ {v} }};' for n, v in styleables.items())
        # styleable attr indices are in syms['styleable'] already as ints; merge: replace generated styleable class
        parts = [p for p in parts if 'class styleable' not in p]
        idx = ' '.join(f'public static final int {n}={v};' for n, v in syms.get('styleable', []))
        parts.append(f'  public static final class styleable {{ {idx} {body} }}')
    open(path + '/R.java', 'w').write(f'package {pkg};\npublic final class R {{\n' + '\n'.join(parts) + '\n}\n')
print('R generated for', len(pkgs), 'packages')
PY

CP=$AJAR:$(ls build2/aar/*/classes.jar build2/deps/*.jar | tr '\n' ':')
javac -encoding UTF-8 -source 17 -target 17 -cp "$CP" -d build2/classes $(find app/src/main/java build2/gen -name "*.java")
$BT/d8 --lib $AJAR --min-api 26 --output build2/dex \
  $(find build2/classes -name "*.class") \
  build2/aar/*/classes.jar build2/deps/*.jar
cd build2 && cp dex/classes*.dex . && mkdir -p lib assets
for d in aar/*/jni/*; do [ -d "$d" ] || continue; abi=$(basename $d); mkdir -p lib/$abi; cp $d/*.so lib/$abi/ 2>/dev/null || true; done
for d in aar/*/assets; do [ -d "$d" ] && cp -r $d/* assets/ 2>/dev/null || true; done
# 只留 arm64/armeabi/x86_64
rm -rf lib/x86
cp -r ../app/src/main/assets/* assets/ 2>/dev/null || true
# v0.3.0 WARP前置内核: Mihomo android arm64 以 libmihomo.so 形式进 nativeLibraryDir 可执行
mkdir -p lib/arm64-v8a && cp ../app/src/main/jniLibs/arm64-v8a/libmihomo.so lib/arm64-v8a/
cp ../app/src/main/jniLibs/arm64-v8a/libusque.so lib/arm64-v8a/
zip -q -r unsigned.apk classes*.dex lib assets && cd ..
$BT/zipalign -f 4 build2/unsigned.apk build2/aligned.apk
$BT/apksigner sign --ks "$KEYSTORE" --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEY_PASS" \
  --out "laobing-homeip-v$VERSION.apk" build2/aligned.apk
$BT/apksigner verify laobing-homeip-v$VERSION.apk && echo "SIGN OK"
$BT/aapt2 dump badging laobing-homeip-v$VERSION.apk | head -5
unzip -l laobing-homeip-v$VERSION.apk | head -30
ls -lh laobing-homeip-v$VERSION.apk
