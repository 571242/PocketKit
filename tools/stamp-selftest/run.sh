#!/usr/bin/env bash
# Portable runner for StampCutout and StampPdfMath self-test.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"

cd "$PROJ"
SRC="$PROJ/app/src/main/java/cn/xianhua/pocketkit/stamp"
OUT="$PROJ/.scratch/stamp-selftest/classes"
rm -rf "$OUT"
mkdir -p "$OUT"

"$JAVAC" -encoding UTF-8 -d "$(win_path "$OUT")" \
  "$SRC/StampCutout.java" \
  "$SRC/StampPdfMath.java" \
  "$SRC/PdfSecurityCore.java" \
  "$SCRIPT_DIR/StampSelfTest.java"

"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$OUT")" StampSelfTest
