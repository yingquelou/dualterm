#!/usr/bin/env bash
# 九套桌面回归，CI 与本地共用一份命令。
#
# 以前这段只写在 release.yml 里，等于「只有打 tag 才验」；push 触发的 CI
# 要跑同一套，复制一份必然漂移（漏一个测试类就是一次「CI 绿、发版红」）。
#
# 用法（仓库根目录或任意位置）：
#   tools/run-desktop-tests.sh
#   ANDROID_SDK_ROOT=/path/to/sdk tools/run-desktop-tests.sh
#
# 依赖：JDK 17 + Android SDK 的 platform 36。不需要 Gradle、NDK、设备。
#
# JDK 与 tools/build.sh 同一条规矩：默认取仓库内钉住的 17.0.2（DT_JAVA_HOME 可覆盖），
# 环境里的 JAVA_HOME 只在本机没有 .toolchain 时才用——此前它优先生效，这台开发机上
# 全局 JAVA_HOME 是 JDK 25，九套回归实际是 25 编的，与包里的 17 不是一回事。

set -euo pipefail
cd "$(dirname "$0")/.."

JDK_HOME="$PWD/.toolchain/jdk/jdk-17.0.2"
if [ -n "${DT_JAVA_HOME:-}" ]; then
  JAVA_HOME="$DT_JAVA_HOME"
elif [ -x "$JDK_HOME/bin/javac" ]; then
  JAVA_HOME="$JDK_HOME"
fi
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  export JAVA_HOME
  PATH="$JAVA_HOME/bin:$PATH"
  export PATH
fi
command -v javac >/dev/null 2>&1 || {
  echo "找不到 javac：设 JAVA_HOME，或把 JDK 17 放到 .toolchain/jdk/jdk-17.0.2" >&2
  exit 2
}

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

# 存储层会用字符串资源（错误消息要进 res/values 才过 i18n 门禁），而 R 是 AAPT
# 生成的、源码里不存在——桌面回归因此需要一份桩。只生成键名，值不重要：
# 这些类在这九套里只被编译、不被执行（真调 getString 需要 Context，测试不提供）。
mkdir -p "$TMP_ARG/stub/dev/dualterm"
{
  echo 'package dev.dualterm;'
  echo 'public final class R {'
  echo '    public static final class string {'
  grep -o 'name="[^"]*"' app/src/main/res/values/strings.xml \
    | sed 's/name="//; s/"//' \
    | awk '{ printf "        public static final int %s = %d;\n", $1, NR }'
  echo '    }'
  for c in layout id color drawable dimen style array bool integer plurals xml raw mipmap; do
    echo "    public static final class $c {}"
  done
  echo '}'
} > "$TMP_ARG/stub/dev/dualterm/R.java"

# EmuTest 是纯 Java，其余七套需要 android.jar 只为类加载（桩方法不被调用）
for t in EmuTest SecTest TarTest ImportTest PortsTest RegistryTest KbdTest CfgTest PathTest; do
  d="$TMP_ARG/$t"
  mkdir -p "$d"
  echo "== $t =="
  javac -encoding UTF-8 -cp "$AJ" \
        -sourcepath "app/src/main/java$SEP$TMP_ARG/stub" \
        -d "$d" "tools/$t.java"
  java -Dfile.encoding=UTF-8 -cp "$d$SEP$AJ" "$t"
done

echo "桌面回归：九套全部通过"
