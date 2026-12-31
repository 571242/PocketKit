#!/usr/bin/env bash
# 设备模块自检：编译检查 + 多组纯逻辑与协议自检（跨平台支持 Linux / macOS / Windows）。
#
# 用法：
#   bash tools/device-selftest/run.sh                # 默认运行全部确定性离线检查
#   bash tools/device-selftest/run.sh --live-network # 额外执行真实公网接口请求
#   RUN_LIVE_NETWORK=1 bash tools/device-selftest/run.sh
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"
resolve_android_jar || exit 1

for arg in "$@"; do
  if [ "$arg" = "--live-network" ]; then
    export RUN_LIVE_NETWORK=1
  fi
done

SRC="$PROJ/app/src/main/java/cn/xianhua/pocketkit"
OUT="$PROJ/.scratch/device/verify"
TMP="$PROJ/.scratch/device/tmp"

mkdir -p "$OUT" "$TMP"
TMP_JVM="$(win_path "$TMP")"
JAVA_OPTS_COMMON="-Dfile.encoding=UTF-8 -Djava.io.tmpdir=$TMP_JVM"
export JAVA_OPTS_COMMON TMP

ICU="$(find_gradle_artifact "com.ibm.icu/icu4j" "icu4j-*.jar")"
GRADLE_CLASSES="$PROJ/app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
CP="$(join_cp "$GRADLE_CLASSES" "$ANDROID_JAR" "$ICU")"

fail=0

echo "=== 1/12 编译检查（device 子包 + DeviceToolsActivity + 公共基类 + 依赖 core）==="
FILES=("$SRC/ToolUi.java" "$SRC/BaseToolActivity.java" "$SRC/RemovedToolNotice.java" "$SRC/DeviceToolsActivity.java"
       "$SRC/core/SizeFmt.java" "$SRC/core/ToolException.java" "$SRC/core/PinyinTool.java" "$SRC/core/MiniJson.java")
while IFS= read -r f; do FILES+=("$f"); done < <(find "$SRC/device" -name '*.java' | sort)
rm -rf "$OUT/classes"; mkdir -p "$OUT/classes"
"$JAVAC" -nowarn -J-Duser.language=en -encoding UTF-8 -source 17 -target 17 \
  -classpath "$CP" -d "$(win_path "$OUT/classes")" "${FILES[@]}" 2>&1 | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1
echo "  编译 ${#FILES[@]} 个文件，产出 $(find "$OUT/classes" -name '*.class' 2>/dev/null | wc -l) 个 class"

echo
echo "=== 2/12 传感器与测量算法自检（SensorMath）==="
rm -rf "$OUT/t1"; mkdir -p "$OUT/t1"
"$JAVAC" -nowarn -encoding UTF-8 -d "$(win_path "$OUT/t1")" \
  "$SRC/device/SensorMath.java" "$PROJ/tools/device-selftest/DeviceSelfTest.java" 2>&1 | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1
if [ -f "$OUT/t1/DeviceSelfTest.class" ]; then
  "$JAVA" $JAVA_OPTS_COMMON -cp "$(win_path "$OUT/t1")" DeviceSelfTest | sed 's/^/  /'
  [ "${PIPESTATUS[0]}" != "0" ] && fail=1
else
  echo "  编译失败，未运行本组自检。"; fail=1
fi

echo
echo "=== 3/12 文件规则、局域网地址与 QQ 号码校验自检 ==="
rm -rf "$OUT/t2"; mkdir -p "$OUT/t2"
"$JAVAC" -nowarn -encoding UTF-8 -cp "$(join_cp "$GRADLE_CLASSES" "$ANDROID_JAR")" -d "$(win_path "$OUT/t2")" \
  "$SRC/device/FileRules.java" "$SRC/device/WifiAddress.java" "$SRC/device/QqChatTool.java" \
  "$SRC/device/Ui.java" "$SRC/ToolUi.java" "$SRC/BaseToolActivity.java" "$SRC/core/SizeFmt.java" \
  "$PROJ/tools/device-selftest/DeviceLogicTest.java" 2>&1 | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1
if [ -f "$OUT/t2/DeviceLogicTest.class" ]; then
  "$JAVA" $JAVA_OPTS_COMMON -cp "$(join_cp "$OUT/t2" "$GRADLE_CLASSES" "$ANDROID_JAR")" DeviceLogicTest | sed 's/^/  /'
  [ "${PIPESTATUS[0]}" != "0" ] && fail=1
else
  echo "  编译失败，未运行本组自检。"; fail=1
fi

echo
echo "=== 4/12 FTP 服务端真实协议测试（含路径穿越防护、导入去重）==="
rm -rf "$OUT/t3"; mkdir -p "$OUT/t3"
"$JAVAC" -nowarn -encoding UTF-8 -d "$(win_path "$OUT/t3")" \
  "$SRC/device/FtpServer.java" "$SRC/device/FileRules.java" \
  "$PROJ/tools/device-selftest/FtpServerTest.java" 2>&1 | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1
if [ -f "$OUT/t3/FtpServerTest.class" ]; then
  "$JAVA" $JAVA_OPTS_COMMON -cp "$(win_path "$OUT/t3")" FtpServerTest | sed 's/^/  /'
  [ "${PIPESTATUS[0]}" != "0" ] && fail=1
else
  echo "  编译失败，未运行本组自检。"; fail=1
fi

echo
echo "=== 5/12 联网查询清洗与可选真实请求测试 ==="
echo "（单独脚本：real org.json 与 android.jar 里的 stub 同名，必须隔离运行）"
bash "$PROJ/tools/device-selftest/network-test.sh" "$@" | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1

echo
echo "=== 6/12 目录合同测试（反射 RootActivity 的 supports/limitation）==="
bash "$PROJ/tools/device-selftest/contract-test.sh" | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1

echo
echo "=== 7/12 第3批纯逻辑自检（RSS/平仄/词条检索/许可判定/对联生成）==="
bash "$PROJ/tools/device-selftest/batch3-test.sh" | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1

echo
echo "=== 8/12 裸引号扫描（中文里夹 ASCII 双引号会导致编译失败）==="
bash "$PROJ/tools/device-selftest/check-quotes.sh" | tail -2 | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1

echo
echo "=== 9/12 上海离线垃圾分类真实资产与边界测试 ==="
bash "$PROJ/tools/device-selftest/garbage-test.sh" | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1

echo
echo "=== 10/12 离线词典真实原文显示与同反义字段测试 ==="
bash "$PROJ/tools/device-selftest/offline-lexicon-test.sh" | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1

echo
echo "=== 11/12 GeoNames中国邮编实际原数据测试 ==="
bash "$PROJ/tools/device-selftest/postal-test.sh" | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1

echo
echo "=== 12/12 离线词典真实库安装及失败安全测试 ==="
bash "$PROJ/tools/device-selftest/installer-test.sh" | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1

echo
if [ "$fail" = "0" ]; then
  echo "全部通过。"
else
  echo "存在失败项，见上方输出。"
fi
exit $fail
