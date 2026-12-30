#!/usr/bin/env bash
set -euo pipefail
source "$(cd "$(dirname "$0")/.." && pwd)/selftest-env.sh"

out="$PROJ/.scratch/adskip-selftest"
rm -rf "$out"
mkdir -p "$out"
"$JAVAC" -encoding UTF-8 -d "$(win_path "$out")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipRules.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipSession.java")" \
  "$(win_path "$PROJ/tools/adskip-selftest/AdSkipRulesSelfTest.java")"
"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$out")" AdSkipRulesSelfTest
