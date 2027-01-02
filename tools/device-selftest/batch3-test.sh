#!/usr/bin/env bash
# 第 3 批纯逻辑自检（RSS 解析、平仄规则、词条检索、许可判定、新闻来源）。
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"
resolve_android_jar || exit 1

SRC="$PROJ/app/src/main/java/cn/xianhua/pocketkit"
OUT="$PROJ/.scratch/device/b3"
TMP="$PROJ/.scratch/device/tmp"
mkdir -p "$TMP"
JAVA_OPTS_COMMON="-Dfile.encoding=UTF-8 -Djava.io.tmpdir=$(win_path "$TMP")"
export TMPDIR_LOCAL=1

rm -rf "$OUT"; mkdir -p "$OUT"

JSONJAR="$(find_org_json_jar)"
ICU="$(find_gradle_artifact "com.ibm.icu/icu4j" "icu4j-*.jar")"
GRADLE_CLASSES="$PROJ/app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"

if [ -d "$GRADLE_CLASSES" ] && [ -f "$GRADLE_CLASSES/cn/xianhua/pocketkit/device/DuilianGenerator.class" ]; then
  CP="$(join_cp "$GRADLE_CLASSES" "$ANDROID_JAR" "$JSONJAR" "$ICU")"
  "$JAVAC" -nowarn -J-Duser.language=en -encoding UTF-8 -cp "$CP" -d "$(win_path "$OUT")" \
    "$PROJ/tools/device-selftest/Batch3LogicTest.java" \
    "$PROJ/tools/device-selftest/DuilianGenTest.java" \
    2>&1 | grep -v '^Note:' | sed 's/^/  /'
  CP_RUN="$(join_cp "$OUT" "$GRADLE_CLASSES" "$ANDROID_JAR" "$JSONJAR" "$ICU")"
else
  CP="$(join_cp "$ANDROID_JAR" "$JSONJAR" "$ICU")"
  FILES=("$SRC/ToolUi.java" "$SRC/BaseToolActivity.java" "$SRC/UiLifecycle.java" "$SRC/DeviceToolsActivity.java"
         "$SRC/core/SizeFmt.java" "$SRC/core/ToolException.java" "$SRC/core/PinyinTool.java" "$SRC/core/MiniJson.java")
  while IFS= read -r f; do FILES+=("$f"); done < <(find "$SRC/device" -name '*.java' | sort)
  "$JAVAC" -nowarn -J-Duser.language=en -encoding UTF-8 -cp "$CP" -d "$(win_path "$OUT")" \
    "${FILES[@]}" "$PROJ/tools/device-selftest/Batch3LogicTest.java" \
    "$PROJ/tools/device-selftest/DuilianGenTest.java" \
    2>&1 | grep -v '^Note:' | sed 's/^/  /'
  CP_RUN="$(join_cp "$OUT" "$ANDROID_JAR" "$JSONJAR" "$ICU")"
fi
if [ ! -f "$OUT/Batch3LogicTest.class" ]; then
  echo "  编译失败，未运行本组自检。"
  exit 1
fi
rc=0
"$JAVA" $JAVA_OPTS_COMMON -cp "$CP_RUN" Batch3LogicTest || rc=1
echo
echo "  --- 对联生成器（096 生成路径）---"
if [ -f "$OUT/DuilianGenTest.class" ]; then
  "$JAVA" $JAVA_OPTS_COMMON -cp "$CP_RUN" DuilianGenTest || rc=1
else
  echo "  对联生成器自检编译失败"
  rc=1
fi
exit $rc
