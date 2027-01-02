#!/usr/bin/env bash
# 联网查询清洗与可选真实请求自检。
# 默认只跑确定性离线校验；传入 --live-network 或设置 RUN_LIVE_NETWORK=1 时额外执行公网请求。
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"
resolve_android_jar || exit 1

SRC="$PROJ/app/src/main/java/cn/xianhua/pocketkit"
OUT="$PROJ/.scratch/device/net"
TMP="$PROJ/.scratch/device/tmp"
mkdir -p "$TMP"
JAVA_OPTS_COMMON="-Dfile.encoding=UTF-8 -Djava.io.tmpdir=$(win_path "$TMP")"
export TMPDIR_LOCAL=1

JSONJAR="$(find_org_json_jar)"
if [ -z "$JSONJAR" ]; then
  echo "未找到 org.json jar（请先运行 Gradle 或提供 .scratch/proxy-repair/org.json.jar）" >&2
  exit 1
fi

rm -rf "$OUT"; mkdir -p "$OUT"

ICU="$(find_gradle_artifact "com.ibm.icu/icu4j" "icu4j-*.jar")"
GRADLE_CLASSES="$PROJ/app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
if [ -d "$GRADLE_CLASSES" ] && [ -f "$GRADLE_CLASSES/cn/xianhua/pocketkit/device/WebQueryTools.class" ]; then
  CPC="$(join_cp "$JSONJAR" "$GRADLE_CLASSES" "$ANDROID_JAR" "$ICU")"
  "$JAVAC" -nowarn -J-Duser.language=en -encoding UTF-8 \
    -cp "$CPC" -d "$(win_path "$OUT")" \
    "$PROJ/tools/device-selftest/NetworkQueryTest.java" 2>&1 | grep -v '^Note:' | sed 's/^/  /'
  RUN_CP="$(join_cp "$OUT" "$JSONJAR" "$GRADLE_CLASSES")"
else
  CPC="$(join_cp "$ANDROID_JAR" "$JSONJAR" "$ICU")"
  FILES=("$SRC/ToolUi.java" "$SRC/BaseToolActivity.java" "$SRC/UiLifecycle.java" "$SRC/DeviceToolsActivity.java"
         "$SRC/core/SizeFmt.java" "$SRC/core/ToolException.java" "$SRC/core/PinyinTool.java" "$SRC/core/MiniJson.java")
  while IFS= read -r f; do FILES+=("$f"); done < <(find "$SRC/device" -name '*.java' | sort)
  "$JAVAC" -nowarn -J-Duser.language=en -encoding UTF-8 \
    -cp "$CPC" -d "$(win_path "$OUT")" "${FILES[@]}" \
    "$PROJ/tools/device-selftest/NetworkQueryTest.java" 2>&1 | grep -v '^Note:' | sed 's/^/  /'
  RUN_CP="$(join_cp "$OUT" "$JSONJAR")"
fi
if [ ! -f "$OUT/cn/xianhua/pocketkit/device/NetworkQueryTest.class" ]; then
  echo "  编译失败，未运行联网自检。"
  exit 1
fi

echo "=== 运行（真实 org.json 在前，不带 android.jar）==="
"$JAVA" $JAVA_OPTS_COMMON -cp "$RUN_CP" \
  cn.xianhua.pocketkit.device.NetworkQueryTest "$@"
exit $?
