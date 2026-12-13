#!/usr/bin/env bash
#
# 本地构建的入口。用法：
#
#   bash tools/build.sh debug      # assembleDebug（旁路包，含 x86_64，给模拟器）
#   bash tools/build.sh release    # assembleRelease（正式包，arm64 + armv7）
#   bash tools/build.sh clean      # 清 app/build，不动 .toolchain 缓存
#   bash tools/build.sh <任意 gradle 任务…>
#
# 职责边界（2026-12-13 起）：编译、打包、运行时准备、校验都由 Gradle 任务驱动，清单在
# gradle/lifecycle.gradle。这个脚本只做 Gradle 自己决定不了的几件事——它们都发生在
# 「构建脚本能执行」之前或之外：
#
#   1. GRADLE_USER_HOME：wrapper 靠它找分发包。漏一个变量，wrapper 就去网上下 130MB
#      的 8.14.8，AGP 也会重新联网解析；网络受限时「十几分钟没有一个字」，看起来像
#      编译慢、其实是根本没开始编译。2026-12-06 白等过 15 分钟（只下到 14MB 的 .part）。
#   2. JAVA_HOME：环境里的值不可信（本机是 JDK 25），这里默认取仓库内钉住的 17.0.2，
#      并用 -Dorg.gradle.java.home 传给 Gradle，让守护进程也落在 17。
#   3. Android SDK（ANDROID_HOME）：Gradle 从 local.properties / 环境变量取，这里统一指好。
#   4. 默认离线（--offline）与心跳：本仓库零第三方依赖，联网只在首次拉分发与插件时有用。
#
# 不动手改这里去加「构建步骤」——那属于 Gradle 的活。

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)

die() { echo "build: $*" >&2; exit 1; }

# ---------- 1. JDK ----------
# 环境里的 JAVA_HOME 不可信：本机全局是 JDK 25，而 Gradle 挑 JVM 的顺序是
# org.gradle.java.home → JAVA_HOME → PATH 上的 java。于是「本地 25 编、CI 17 编」，
# 同一份源码的 dex 差 1,068 字节（压缩后 551），体积账在两边对不上——这就是
# decisions 第 42 节里一直没归因的那 1KB。修法不是加一次检查，而是把「用哪个 JDK」
# 收归到一处：默认取仓库内钉住的 17.0.2，要换别的 JDK 显式设 DT_JAVA_HOME。
JDK_PIN="$ROOT/.toolchain/jdk/jdk-17.0.2"
if [ -n "${DT_JAVA_HOME:-}" ]; then
    JAVA_HOME=$DT_JAVA_HOME
elif [ -x "$JDK_PIN/bin/java" ]; then
    JAVA_HOME=$JDK_PIN
fi
[ -n "${JAVA_HOME:-}" ] || die "找不到 JDK 17：设 DT_JAVA_HOME，或把 JDK 放到 $JDK_PIN"
[ -x "$JAVA_HOME/bin/java" ] || die "JAVA_HOME=$JAVA_HOME 里没有 bin/java"
# Gradle 的 JVM 用属性钉，不用环境变量：属性优先级最高，IDE 或别的 shell 改
# JAVA_HOME 也影响不到。Git Bash 下要给 Gradle 一个 Windows 路径。
JAVA_HOME_ARG=$JAVA_HOME
if command -v cygpath >/dev/null 2>&1; then
    JAVA_HOME_ARG=$(cygpath -w "$JAVA_HOME")
fi
export JAVA_HOME

# ---------- 2. Gradle 用户目录（暖缓存） ----------
GUH_DEFAULT="$ROOT/.toolchain/gradle-home"
if [ -z "${GRADLE_USER_HOME:-}" ] && [ -d "$GUH_DEFAULT/caches" ]; then
    GRADLE_USER_HOME=$GUH_DEFAULT
fi
export GRADLE_USER_HOME=${GRADLE_USER_HOME:-$HOME/.gradle}

# 分发包必须在缓存里，否则 wrapper 会去下 130MB（fetch 阶段没有任何输出）
DIST_URL=$(sed -n 's/^distributionUrl=//p' "$ROOT/gradle/wrapper/gradle-wrapper.properties" | tr -d '\r')
DIST_STEM=${DIST_URL##*/}; DIST_STEM=${DIST_STEM%.zip}
DIST_OK=""
for f in "$GRADLE_USER_HOME/wrapper/dists/$DIST_STEM"/*/"$DIST_STEM.zip.ok"; do
    [ -e "$f" ] && DIST_OK=$f && break
done
if [ -z "$DIST_OK" ] && [ -z "${DT_BUILD_ONLINE:-}" ]; then
    die "$GRADLE_USER_HOME 里没有 $DIST_STEM 的分发包。要么设 GRADLE_USER_HOME 指向暖缓存，
       要么 DT_BUILD_ONLINE=1 联网下载（130MB，网络差时可能十几分钟无输出）。"
fi

# 构建插件（AGP）也得在缓存里：少了它照样联网解析，同样静默很久
AGP=$(sed -n "s/.*id 'com\.android\.application' version '\([^']*\)'.*/\1/p" "$ROOT/build.gradle" | head -1)
if [ -n "$AGP" ] && [ -z "${DT_BUILD_ONLINE:-}" ] \
   && [ ! -d "$GRADLE_USER_HOME/caches/modules-2/files-2.1/com.android.tools.build/gradle/$AGP" ]; then
    die "$GRADLE_USER_HOME 里没有 AGP $AGP（build.gradle 声明）。换暖缓存，或 DT_BUILD_ONLINE=1 联网。"
fi

# ---------- 3. Android SDK ----------
SDK_PROP=$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties" 2>/dev/null | tr -d '\r' | head -1 || true)
for cand in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$SDK_PROP" "$ROOT/.toolchain/sdk"; do
    [ -n "$cand" ] && [ -d "$cand" ] || continue
    export ANDROID_HOME=$cand ANDROID_SDK_ROOT=$cand
    break
done
[ -n "${ANDROID_HOME:-}" ] || die "找不到 Android SDK：设 ANDROID_HOME，或写 local.properties 的 sdk.dir"

# ---------- 4. 任务名 ----------
case "${1:-}" in
    debug)   set -- assembleDebug ;;
    release) set -- assembleRelease ;;
    clean)   set -- :app:clean ;;
esac
[ $# -gt 0 ] || set -- assembleDebug

GRADLE_ARGS=(-Dorg.gradle.java.home="$JAVA_HOME_ARG" --console=plain)
OFFLINE_NOTE="离线"
if [ -n "${DT_BUILD_ONLINE:-}" ]; then
    OFFLINE_NOTE="联网"
else
    GRADLE_ARGS+=(--offline)
fi

echo "[build] JAVA_HOME         = $JAVA_HOME"
echo "[build] GRADLE_USER_HOME  = $GRADLE_USER_HOME"
echo "[build] ANDROID_HOME      = $ANDROID_HOME"
echo "[build] 任务              = $*（$OFFLINE_NOTE）"
echo "[build] 30 秒没有新进展会有一行心跳；若心跳后仍长时间无新增输出，多半在联网解析。"
echo

# ---------- 5. 跑起来，带心跳 ----------
T0=$SECONDS
(
    while sleep 30; do
        printf '[build] 已 %ds，仍在跑…\n' "$((SECONDS - T0))"
    done
) &
HB=$!
trap 'kill "$HB" 2>/dev/null || true' EXIT INT TERM

cd "$ROOT"
set +e
./gradlew "${GRADLE_ARGS[@]}" "$@"
STATUS=$?
set -e
kill "$HB" 2>/dev/null || true
trap - EXIT INT TERM
printf '[build] 用时 %ds，退出码 %d\n' "$((SECONDS - T0))" "$STATUS"
exit "$STATUS"
