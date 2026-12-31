#!/usr/bin/env bash
set -euo pipefail
source "$(cd "$(dirname "$0")/.." && pwd)/selftest-env.sh"

OUT="$PROJ/.scratch/manager-permission-selftest/classes"
GRADLE="${GRADLE:-$PROJ/gradlew}"
mkdir -p "$OUT"
rm -rf "$OUT"/*
"$JAVAC" -encoding UTF-8 -source 17 -target 17 -d "$(win_path "$OUT")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/ManagerAlgorithms.java")" \
  "$(win_path "$PROJ/tools/manager-permission-selftest/ManagerPermissionSelfTest.java")"
"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$OUT")" cn.xianhua.pocketkit.ManagerPermissionSelfTest "$(win_path "$PROJ")"

if [[ ${1:-} != --android ]]; then
  echo 'Android instrumentation not run; pass --android with one adb device connected.'
  exit 0
fi
command -v adb >/dev/null || { echo 'adb is required for --android' >&2; exit 2; }
[[ $(adb devices | awk 'NR>1 && $2=="device"{n++} END{print n+0}') == 1 ]] || { echo 'exactly one authorized adb device is required' >&2; exit 2; }
"$GRADLE" -p "$PROJ" -I "$PROJ/tools/manager-permission-selftest/instrumentation.init.gradle" :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r "$PROJ/app/build/outputs/apk/debug/app-debug.apk" >/dev/null
adb install -r "$PROJ/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk" >/dev/null
adb shell am instrument -w cn.xianhua.pocketkit.test/cn.xianhua.pocketkit.ManagerPermissionInstrumentation
