#!/usr/bin/env bash
#
# 本地构建的唯一入口。用法：
#
#   bash tools/build.sh debug      # assembleDebug（旁路包，含 x86_64，给模拟器）
#   bash tools/build.sh release    # assembleRelease（正式包，arm64 + armv7）
#   bash tools/build.sh clean      # 清 app/build，不动 .toolchain 缓存
#   bash tools/build.sh <任意 gradle 任务…>
#
# 为什么要有这个脚本：构建需要的三个环境变量（JAVA_HOME / GRADLE_USER_HOME /
# ANDROID_HOME）只要漏一个，wrapper 就会去网上下 130MB 的分发包，网络受限时
# 「十几分钟没有一个字」，看起来像编译慢、其实是根本没开始编译。2026-12-06
# 已经在这上面白等过 15 分钟（只下到 14MB 的 .part）。入口统一了，就不会漏。
#
# 默认离线（--offline）：本仓库零第三方依赖，依赖全是固定版本，联网只在
# 首次拉分发/插件时有用。要联网加 DT_BUILD_ONLINE=1。

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)

die() { echo "build: $*" >&2; exit 1; }

# ---------- 1. JDK ----------
JDK_DEFAULT="$ROOT/.toolchain/jdk/jdk-17.0.2"
if [ -z "${JAVA_HOME:-}" ] && [ -x "$JDK_DEFAULT/bin/java" ]; then
    JAVA_HOME=$JDK_DEFAULT
fi
[ -n "${JAVA_HOME:-}" ] || die "找不到 JDK 17：设 JAVA_HOME，或把 JDK 放到 $JDK_DEFAULT"
[ -x "$JAVA_HOME/bin/java" ] || die "JAVA_HOME=$JAVA_HOME 里没有 bin/java"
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

GRADLE_ARGS=(--console=plain)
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
