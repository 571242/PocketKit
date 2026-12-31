#!/usr/bin/env bash
# Portable runner for PocketKit pure-Java core self-test (SelfTest.java).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"

cd "$PROJ"
SRC="$PROJ/app/src/main/java/cn/xianhua/pocketkit/core"
OUT="$PROJ/.scratch/core-selftest/classes"
rm -rf "$OUT"
mkdir -p "$OUT"

"$JAVAC" -encoding UTF-8 -d "$(win_path "$OUT")" \
  "$SRC/ArticleSummary.java" \
  "$SRC/Base64Tool.java" \
  "$SRC/ChineseNumber.java" \
  "$SRC/ColorTool.java" \
  "$SRC/CsvSafe.java" \
  "$SRC/DateDiff.java" \
  "$SRC/DigestTool.java" \
  "$SRC/FocusTimer.java" \
  "$SRC/FxRates.java" \
  "$SRC/LedgerBook.java" \
  "$SRC/MathEval.java" \
  "$SRC/MiniJson.java" \
  "$SRC/MiniStyle.java" \
  "$SRC/MoneyTool.java" \
  "$SRC/MorseTool.java" \
  "$SRC/PaletteData.java" \
  "$SRC/PaletteTool.java" \
  "$SRC/RadixTool.java" \
  "$SRC/RandomTool.java" \
  "$SRC/RelativeTitle.java" \
  "$SRC/SizeFmt.java" \
  "$SRC/TextCleaner.java" \
  "$SRC/TextScript.java" \
  "$SRC/ToolException.java" \
  "$SRC/UnitTool.java" \
  "$SRC/UrlCodec.java" \
  "$SCRIPT_DIR/SelfTest.java"

"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$OUT")" SelfTest
