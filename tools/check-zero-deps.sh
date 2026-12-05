#!/usr/bin/env bash
# 边界门禁：dependencies 块必须为空。
#
# 只查依赖声明行（implementation / api / compileOnly / runtimeOnly /
# annotationProcessor / kapt），注释与字符串不算。规则出处见
# docs/dev/scope.md 第三节第 1 条：第三方库必须「被深度使用」，
# 2026-11-28 那次局部取用让 APK 从 526KB 涨到 1.9MB。

set -euo pipefail
cd "$(dirname "$0")/.."

if grep -nE '^[[:space:]]*(implementation|api|compileOnly|runtimeOnly|annotationProcessor|kapt)[[:space:]]' \
     app/build.gradle; then
  echo "app/build.gradle 出现第三方依赖；边界见 docs/dev/scope.md 第三节" >&2
  exit 1
fi

echo "OK  dependencies 块为空（零第三方依赖）"
