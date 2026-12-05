#!/usr/bin/env bash
# 生成 BUILDINFO：把「这个 APK 是用什么构建出来的」写成一份纯文本，随 Release 一起发。
#
# 为什么值得单独一个资产：半年后回头看某个版本的 bug 报告，第一个要问的是
# 「哪个 commit、哪套工具链、proot 是哪个 blob」——这些信息在 CI 日志里会过期、
# 在聊天记录里会丢，只有跟着产物走才查得到。对审核方（F-Droid / IzzyOnDroid）
# 也是同一件事：他们要先确认产物与源码的对应关系。
#
# 用法：make-buildinfo.sh <输出文件> <版本名> <versionCode> [tag] [APK 路径]
set -euo pipefail

OUT="${1:?缺少输出文件参数}"
VERSION="${2:?缺少版本名}"
CODE="${3:?缺少 versionCode}"
TAG="${4:-}"
APK="${5:-}"

sha() { sha256sum "$1" | cut -d' ' -f1; }

# 统一用 UTC：CI 与本机的时区不同，混着写会让两份 BUILDINFO 没法按时间排
when="$(date -u '+%Y-%m-%d %H:%M:%S UTC')"
commit="$(git rev-parse HEAD 2>/dev/null || echo unknown)"
short="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
commit_date="$(git log -1 --format=%cI 2>/dev/null || echo unknown)"
describe="$(git describe --tags --always 2>/dev/null || echo unknown)"
if [ -n "$(git status --porcelain 2>/dev/null || true)" ]; then
  dirty="dirty（工作区有未提交改动，产物不可复现）"
else
  dirty="clean"
fi

jdk="$(java -version 2>&1 | head -1 | sed 's/^[^"]*"//; s/".*$//')"
gradle="$(sed -n 's|.*gradle-\(.*\)-bin\.zip.*|\1|p' gradle/wrapper/gradle-wrapper.properties 2>/dev/null | head -1)"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
platform="$(ls "$sdk/platforms" 2>/dev/null | sort -V | tail -1 || true)"
build_tools="$(ls "$sdk/build-tools" 2>/dev/null | sort -V | tail -1 || true)"
ndk="$(ls "$sdk/ndk" 2>/dev/null | sort -V | tail -1 || true)"
ndk_decl="$(sed -n "s/.*ndkVersion[[:space:]]*['\"]\([^'\"]*\)['\"].*/\1/p" app/build.gradle 2>/dev/null | head -1)"
# CI 自己装的这份 NDK 不一定等于 build.gradle 声明的版本，两个都记
ndk="${ndk:-$ndk_decl}"

{
  echo "DualTerm $VERSION 构建信息"
  echo "================================================================"
  echo
  echo "[版本]"
  echo "version             $VERSION"
  echo "versionCode         $CODE"
  echo "tag                 ${TAG:-（未指定）}"
  echo "commit              $commit"
  echo "commit(short)       $short"
  echo "commitDate          $commit_date"
  echo "describe            $describe"
  echo "worktree            $dirty"
  echo "buildTime           $when"
  echo "builder             ${RUNNER_OS:-local} ${CI:+（CI）}"
  echo
  echo "[工具链]"
  echo "jdk                 ${jdk:-unknown}"
  echo "gradle              ${gradle:-unknown}"
  echo "androidPlatform     ${platform:-unknown}"
  echo "buildTools          ${build_tools:-unknown}"
  echo "ndk                 ${ndk:-unknown}"
  [ -n "$ndk_decl" ] && echo "ndk(声明)            $ndk_decl"
  echo
  echo "[产物]"
  if [ -n "$APK" ] && [ -f "$APK" ]; then
    echo "apk                 $(basename "$APK")"
    echo "apkSize             $(stat -c %s "$APK" 2>/dev/null || stat -f %z "$APK")"
    echo "apkSha256           $(sha "$APK")"
  else
    echo "apk                 （未提供）"
  fi
  echo
  echo "[容器运行时]（proot 与 loader 来自 Termux 包，来源与许可见 THIRD_PARTY_NOTICES.md）"
  for abi in arm64-v8a armeabi-v7a x86_64; do
    for f in "app/src/main/jniLibs/$abi/libproot.so" "app/src/main/jniLibs/$abi/libproot_loader.so"; do
      if [ -f "$f" ]; then
        printf '%-50s %10s bytes  %s\n' "$f" \
          "$(stat -c %s "$f" 2>/dev/null || stat -f %z "$f")" "$(sha "$f")"
      fi
    done
  done
  echo
  echo "说明"
  echo "  本文件由 tools/make-buildinfo.sh 生成，与同目录的 APK、SHA256SUMS 一一对应。"
  echo "  worktree 为 dirty 时，同一 commit 也无法复现出相同产物。"
} > "$OUT"

echo "已生成 $OUT"
