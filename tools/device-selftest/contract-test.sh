#!/usr/bin/env bash
# 目录合同测试：反射根 Activity 的 supports(String)/limitation(String)。
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"
resolve_android_jar || exit 1

SRC="$PROJ/app/src/main/java/cn/xianhua/pocketkit"
GRADLE_CLASSES="$PROJ/app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
OUT="$PROJ/.scratch/device/contract"
TMP="$PROJ/.scratch/device/tmp"
mkdir -p "$TMP"
JAVA_OPTS_COMMON="-Dfile.encoding=UTF-8 -Djava.io.tmpdir=$(win_path "$TMP")"
export TMPDIR_LOCAL=1

CLASSES=""
USE_GRADLE=0
if [ -d "$GRADLE_CLASSES" ] && [ -f "$GRADLE_CLASSES/cn/xianhua/pocketkit/DeviceToolsActivity.class" ]; then
  if [ "$SRC/DeviceToolsActivity.java" -nt "$GRADLE_CLASSES/cn/xianhua/pocketkit/DeviceToolsActivity.class" ]; then
    echo "Gradle 产物早于当前源码，改用现场编译（避免对旧 class 下结论）"
  else
    USE_GRADLE=1
    CLASSES="$GRADLE_CLASSES"
    echo "使用 Gradle 编译产物：$CLASSES"
  fi
fi

if [ "$USE_GRADLE" = "0" ]; then
  echo "现场编译 device 范围 + core 依赖"
  ICU="$(find_gradle_artifact "com.ibm.icu/icu4j" "icu4j-*.jar")"
  JSONJAR="$(find_org_json_jar)"
  CP="$(join_cp "$ANDROID_JAR" "$ICU" "$JSONJAR")"
  rm -rf "$OUT/app"; mkdir -p "$OUT/app"
  FILES=("$SRC/ToolUi.java" "$SRC/BaseToolActivity.java" "$SRC/UiLifecycle.java" "$SRC/DeviceToolsActivity.java" "$SRC/core/SizeFmt.java"
         "$SRC/core/ToolException.java" "$SRC/core/PinyinTool.java" "$SRC/core/MiniJson.java")
  while IFS= read -r f; do FILES+=("$f"); done < <(find "$SRC/device" -name '*.java' | sort)
  "$JAVAC" -nowarn -J-Duser.language=en -encoding UTF-8 -cp "$CP" -d "$(win_path "$OUT/app")" "${FILES[@]}" \
    2>&1 | grep -v '^Note:' | sed 's/^/  /'
  if [ ! -f "$OUT/app/cn/xianhua/pocketkit/DeviceToolsActivity.class" ]; then
    echo "编译失败，无法运行目录合同测试。"; exit 1
  fi
  CLASSES="$OUT/app"
fi

rm -rf "$OUT/test"; mkdir -p "$OUT/test"
"$JAVAC" -nowarn -encoding UTF-8 -cp "$(join_cp "$ANDROID_JAR" "$CLASSES")" -d "$(win_path "$OUT/test")" \
  "$PROJ/tools/device-selftest/RegistryContractTest.java" 2>&1 | sed 's/^/  /'
if [ ! -f "$OUT/test/cn/xianhua/pocketkit/RegistryContractTest.class" ]; then
  echo "测试类编译失败。"; exit 1
fi

CP_RUN="$(join_cp "$OUT/test" "$CLASSES" "$ANDROID_JAR")"
echo "=== 运行目录合同测试（反射 DeviceToolsActivity）==="
"$JAVA" $JAVA_OPTS_COMMON -cp "$CP_RUN" cn.xianhua.pocketkit.RegistryContractTest
exit $?
