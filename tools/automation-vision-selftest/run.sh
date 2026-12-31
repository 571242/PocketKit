#!/usr/bin/env bash
# B 视觉纯 JVM 自检：算法/边界/全屏规模 + VisionRegex 限时保护；不代表 Android 真机或 ML Kit 推理已验证。
set -euo pipefail
source "$(cd "$(dirname "$0")/.." && pwd)/selftest-env.sh"

OUT="$PROJ/.scratch/automation-vision-selftest"
trap 'rm -rf "$OUT"' EXIT
rm -rf "$OUT"
mkdir -p "$OUT/classes"

"$JAVAC" -encoding UTF-8 -d "$(win_path "$OUT/classes")" \
  "$(win_path "$PROJ/tools/automation-vision-selftest/android/graphics/Bitmap.java")" \
  "$(win_path "$PROJ/tools/automation-vision-selftest/android/graphics/Rect.java")" \
  "$(win_path "$PROJ/tools/automation-vision-selftest/cn/xianhua/pocketkit/core/automation/Match.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/TemplateMatcher.java")" \
  "$(win_path "$PROJ/tools/automation-vision-selftest/TemplateMatcherSelfTest.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/automation/VisionRegex.java")" \
  "$(win_path "$PROJ/tools/automation-vision-selftest/VisionRegexSelfTest.java")"

"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$OUT/classes")" TemplateMatcherSelfTest
"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$OUT/classes")" VisionRegexSelfTest
