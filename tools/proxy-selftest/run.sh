#!/usr/bin/env bash
# ProxyConfig、SrsRuleSet、ProxyRulesStore 与节点持久化的离线桌面 JVM 自测入口。
#
# 不需要真机与 libbox 原生库：ProxyProfileManager 针对 ProxyState 桩类编译，
# ProxyRulesStore 在测试内以纯静态路径校验或内存中 Android 桩运行。
set -euo pipefail

# 阻止 MSYS2 把以分号分隔的 Windows Java classpath 自动改写为 Unix 路径。
export MSYS2_ARG_CONV_EXCL='*'
export MSYS2_ENV_CONV_EXCL='*'

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -W 2>/dev/null || pwd)"
JDK="${JAVA_HOME:-F:/mlbuild/tools/jdk-17.0.20.1+1}"
ANDROID_JAR="${ANDROID_JAR:-F:/mlbuild/sdk/platforms/android-36/android.jar}"
JAVAC="$JDK/bin/javac.exe"
JAVA="$JDK/bin/java.exe"
# 所有编译产物只放入 .scratch，不污染仓库源码与 build/ 目录。
OUT="$ROOT/.scratch/proxy-repair/selftest-classes"

SNAKEYAML="$ROOT/app/libs/snakeyaml-2.0.jar"
JSON="$ROOT/.scratch/proxy-repair/org.json.jar"
PROXY_SRC="$ROOT/app/src/main/java/cn/xianhua/pocketkit/proxy"
TEST_SRC="$ROOT/tools/proxy-selftest/src/cn/xianhua/pocketkit/proxy"
STUB="$ROOT/tools/proxy-selftest/stub"

[ -x "$JAVAC" ] || { echo "未找到 javac: $JAVAC (请设置 JAVA_HOME)" >&2; exit 1; }
[ -f "$SNAKEYAML" ] || { echo "缺少 app/libs/snakeyaml-2.0.jar" >&2; exit 1; }
[ -f "$ANDROID_JAR" ] || { echo "未找到 android.jar: $ANDROID_JAR (请设置 ANDROID_JAR)" >&2; exit 1; }
mkdir -p "$ROOT/.scratch/proxy-repair"
if [ ! -f "$JSON" ]; then
  gradle_home="${GRADLE_USER_HOME:-$HOME/.gradle}"
  if command -v cygpath >/dev/null 2>&1; then
    gradle_home="$(cygpath -u "$gradle_home" 2>/dev/null || echo "$gradle_home")"
  fi
  found="$(find "$gradle_home/caches/modules-2/files-2.1/org.json/json" "$HOME/.gradle/caches/modules-2/files-2.1/org.json/json" -name 'json-*.jar' 2>/dev/null | sort | tail -1 || true)"
  [ -n "$found" ] || { echo "Gradle 缓存中未找到 org.json jar（仅测试框架需要）" >&2; exit 1; }
  cp "$found" "$JSON"
fi

run_java() { "$JAVA" -Djava.io.tmpdir="$OUT/tmp" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 "$@"; }

mkdir -p "$OUT/tmp"

# --- 1. 配置解析、兼容回退与运行时配置生成（纯 Java，无 Android 类）
"$JAVAC" -encoding UTF-8 -nowarn -cp "$SNAKEYAML;$JSON" -d "$OUT" \
  "$PROXY_SRC/SrsRuleSet.java" \
  "$PROXY_SRC/ProxyConfig.java" \
  "$PROXY_SRC/ProxyRules.java" \
  "$TEST_SRC/ProxyConfigSelfTest.java"
run_java -cp "$OUT;$SNAKEYAML;$JSON" cn.xianhua.pocketkit.proxy.ProxyConfigSelfTest "$ROOT"

# --- 2. 节点持久化与跨订阅隔离（依赖 ProxyState 桩与 android.jar）
"$JAVAC" -encoding UTF-8 -nowarn -cp "$SNAKEYAML;$JSON;$ANDROID_JAR" -d "$OUT" \
  "$STUB/cn/xianhua/pocketkit/proxy/ProxyState.java" \
  "$PROXY_SRC/SrsRuleSet.java" \
  "$PROXY_SRC/ProxyConfig.java" \
  "$PROXY_SRC/ProxyRules.java" \
  "$PROXY_SRC/ProxyProfileManager.java" \
  "$TEST_SRC/NodePersistenceSelfTest.java"
run_java -cp "$OUT;$SNAKEYAML;$JSON;$ANDROID_JAR" cn.xianhua.pocketkit.proxy.NodePersistenceSelfTest

# --- 3. 订阅与本地导入端到端自测（含本地 HTTP 与内存级 Android 桩）
python -B "$ROOT/tools/proxy-selftest/subscription-selftest.py"

# --- 4. .srs 二进制规则集解析、随包五核心包与模拟分流测试
"$JAVAC" -encoding UTF-8 -nowarn -cp "$SNAKEYAML;$JSON;$ANDROID_JAR" -d "$OUT" \
  "$PROXY_SRC/SrsRuleSet.java" \
  "$PROXY_SRC/ProxyConfig.java" \
  "$PROXY_SRC/ProxyRules.java" \
  "$PROXY_SRC/ProxyRulesStore.java" \
  "$TEST_SRC/ProxyRulesSelfTest.java"
run_java -cp "$OUT;$SNAKEYAML;$JSON;$ANDROID_JAR" cn.xianhua.pocketkit.proxy.ProxyRulesSelfTest "$ROOT"

# --- 5. 云端 V1/V2 (.srs) 传输与同源校验自测
python -B "$ROOT/tools/proxy-selftest/transport-selftest.py"

# --- 5b. 有界并发 .srs 拉取、单次解析验证、防篡改与基准自测
PARALLEL_OUT="$ROOT/.scratch/proxy-repair/parallel-srs-selftest-classes"
STUB_ANDROID="$ROOT/tools/proxy-selftest/stub-android"
mkdir -p "$PARALLEL_OUT"
"$JAVAC" -encoding UTF-8 -nowarn -cp "$JSON" -d "$PARALLEL_OUT" \
  "$STUB_ANDROID/android/content/SharedPreferences.java" \
  "$STUB_ANDROID/android/content/res/AssetManager.java" \
  "$STUB_ANDROID/android/content/Context.java" \
  "$STUB_ANDROID/android/net/Network.java" \
  "$STUB_ANDROID/android/net/NetworkCapabilities.java" \
  "$STUB_ANDROID/android/net/ConnectivityManager.java" \
  "$PROXY_SRC/SrsRuleSet.java" \
  "$PROXY_SRC/ProxyRules.java" \
  "$PROXY_SRC/ProxyRulesStore.java" \
  "$TEST_SRC/ParallelSrsSyncSelfTest.java"
run_java -cp "$PARALLEL_OUT;$JSON" cn.xianhua.pocketkit.proxy.ParallelSrsSyncSelfTest "$ROOT"

# --- 6. 导出真实运行配置并通过 sing-box schema（及可选原生 sing-box check）验证
"$JAVAC" -encoding UTF-8 -nowarn -cp "$SNAKEYAML;$JSON" -d "$OUT" \
  "$PROXY_SRC/SrsRuleSet.java" \
  "$PROXY_SRC/ProxyConfig.java" \
  "$PROXY_SRC/ProxyRules.java" \
  "$TEST_SRC/RuntimeConfigExport.java"
CONFIGS="$ROOT/.scratch/proxy-repair/runtime-configs"
rm -rf "$CONFIGS"
run_java -cp "$OUT;$SNAKEYAML;$JSON" cn.xianhua.pocketkit.proxy.RuntimeConfigExport "$CONFIGS" "$ROOT"
python -B "$ROOT/tools/proxy-selftest/schema-check.py" "$CONFIGS"/*.json

SINGBOX_BIN="${SINGBOX_BIN:-$ROOT/.scratch/proxy-repair/sing-box.exe}"
if [ -x "$SINGBOX_BIN" ]; then
  for cfg in "$CONFIGS"/*.json; do
    "$SINGBOX_BIN" check -c "$cfg"
  done
  echo "sing-box native check passed ($(ls -1 "$CONFIGS"/*.json | wc -l) configs)"
fi
