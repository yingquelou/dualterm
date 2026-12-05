#!/usr/bin/env bash
# 八套桌面回归，CI 与本地共用一份命令。
#
# 以前这段只写在 release.yml 里，等于「只有打 tag 才验」；push 触发的 CI
# 要跑同一套，复制一份必然漂移（漏一个测试类就是一次「CI 绿、发版红」）。
#
# 用法（仓库根目录或任意位置）：
#   tools/run-desktop-tests.sh
#   ANDROID_SDK_ROOT=/path/to/sdk tools/run-desktop-tests.sh
#
# 依赖：JDK 17（javac/java 在 PATH）+ Android SDK 的 platform 36。
# 不需要 Gradle、NDK、设备。

set -euo pipefail
cd "$(dirname "$0")/.."

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$PWD/.toolchain/sdk}}"
AJ="$SDK/platforms/android-36/android.jar"
if [ ! -f "$AJ" ]; then
  echo "找不到 android.jar：$AJ" >&2
  echo "设置 ANDROID_SDK_ROOT，或把 SDK 放到 .toolchain/sdk" >&2
  exit 2
fi

# Windows/MSYS 上 java.exe 用 ';' 分分隔 classpath，且只认 Windows 路径：
# 复合 classpath 里的 '/e/...' 不会被 MSYS 自动转换，android.jar 会整个丢
# （ImportTest 因此报 NoClassDefFoundError: org/json/JSONException）。
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP" 2>/dev/null || true' EXIT
TMP_ARG="$TMP"
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*)
    SEP=';'
    if command -v cygpath >/dev/null 2>&1; then
      AJ="$(cygpath -w "$AJ")"
      # 只把交给 javac 的路径转成 Windows 形式；trap 里的 rm 仍用 MSYS
      # 路径——带盘符前缀的路径会被 MSYS 的安全删除检查拒绝，退出码变 1。
      TMP_ARG="$(cygpath -w "$TMP")"
    fi ;;
  *) SEP=':' ;;
esac

# EmuTest 是纯 Java，其余七套需要 android.jar 只为类加载（桩方法不被调用）
for t in EmuTest SecTest TarTest ImportTest PortsTest RegistryTest KbdTest CfgTest; do
  d="$TMP_ARG/$t"
  mkdir -p "$d"
  echo "== $t =="
  javac -encoding UTF-8 -cp "$AJ" -sourcepath app/src/main/java \
        -d "$d" "tools/$t.java"
  java -Dfile.encoding=UTF-8 -cp "$d$SEP$AJ" "$t"
done

echo "桌面回归：八套全部通过"
