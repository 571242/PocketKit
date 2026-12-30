#!/usr/bin/env bash
set -euo pipefail
source "$(cd "$(dirname "$0")/.." && pwd)/selftest-env.sh"

out="$PROJ/.scratch/adskip-selftest"
rm -rf "$out"
mkdir -p "$out/rules" "$out/controller"
"$JAVAC" -encoding UTF-8 -d "$(win_path "$out/rules")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipRules.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipSession.java")" \
  "$(win_path "$PROJ/tools/adskip-selftest/AdSkipRulesSelfTest.java")"
"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$out/rules")" AdSkipRulesSelfTest

stub_files=()
while IFS= read -r f; do
  [ -n "$f" ] && stub_files+=("$(win_path "$f")")
done < <(find "$PROJ/tools/adskip-selftest/stubs" -name '*.java' | sort)

"$JAVAC" -encoding UTF-8 -d "$(win_path "$out/controller")" \
  "${stub_files[@]}" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipRules.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipSession.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/automation/AdSkipController.java")" \
  "$(win_path "$PROJ/tools/adskip-selftest/AdSkipControllerSelfTest.java")"
"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$out/controller")" AdSkipControllerSelfTest
