#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"

cd "$PROJ"
OUT="$PROJ/.scratch/lexicon-test/classes"
rm -rf "$OUT"
mkdir -p "$OUT"
"$JAVAC" -encoding UTF-8 -d "$(win_path "$OUT")" \
  app/src/main/java/cn/xianhua/pocketkit/core/MiniJson.java \
  app/src/main/java/cn/xianhua/pocketkit/core/ToolException.java \
  app/src/main/java/cn/xianhua/pocketkit/device/Http.java \
  app/src/main/java/cn/xianhua/pocketkit/device/LexiconTool.java \
  app/src/main/java/cn/xianhua/pocketkit/device/MoeLexicon.java \
  tools/device-selftest/MoeLexiconTest.java
"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$OUT")" cn.xianhua.pocketkit.device.MoeLexiconTest "$@"
