#!/usr/bin/env bash
# Pure-JVM geometry self-check for the overlay edge ball. Not a device, WindowManager or touch verification.
set -euo pipefail
source "$(cd "$(dirname "$0")/.." && pwd)/selftest-env.sh"
resolve_android_jar || exit 2

OUT="$PROJ/.scratch/overlay-selftest"
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/classes"

# android.jar is a stub: needed to resolve signatures on both compile and runtime classpath, never executed here.
"$JAVAC" -encoding UTF-8 -d "$(win_path "$OUT/classes")" -cp "$(win_path "$ANDROID_JAR")" \
  "$(win_path "$PROJ/tools/overlay-selftest/stubs/cn/xianhua/pocketkit/automation/AutomationRuntime.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/automation/AutomationWindows.java")" \
  "$(win_path "$PROJ/tools/overlay-selftest/cn/xianhua/pocketkit/automation/OverlayGeometrySelfTest.java")"
"$JAVA" -Dfile.encoding=UTF-8 -cp "$(join_cp "$OUT/classes" "$ANDROID_JAR")" \
  cn.xianhua.pocketkit.automation.OverlayGeometrySelfTest
