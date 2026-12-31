#!/usr/bin/env bash
# ProxyConfig、SrsRuleSet、ProxyRulesStore 与节点持久化的离线桌面 JVM 自测入口。
#
# 不需要真机与 libbox 原生库：ProxyProfileManager 针对 ProxyState 桩类编译，
# ProxyRulesStore 在测试内以纯静态路径校验或内存中 Android 桩运行。
set -euo pipefail
source "$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/selftest-env.sh"
resolve_android_jar || exit 1

ROOT="$PROJ"
# 所有编译产物只放入 .scratch，不污染仓库源码与 build/ 目录。
OUT="$ROOT/.scratch/proxy-repair/selftest-classes"

SNAKEYAML="$ROOT/app/libs/snakeyaml-2.0.jar"
JSON="$ROOT/.scratch/proxy-repair/org.json.jar"
PROXY_SRC="$ROOT/app/src/main/java/cn/xianhua/pocketkit/proxy"
TEST_SRC="$ROOT/tools/proxy-selftest/src/cn/xianhua/pocketkit/proxy"
STUB="$ROOT/tools/proxy-selftest/stub"

[ -f "$SNAKEYAML" ] || { echo "缺少 app/libs/snakeyaml-2.0.jar" >&2; exit 1; }
mkdir -p "$ROOT/.scratch/proxy-repair"
if [ ! -f "$JSON" ]; then
  found="$(find_gradle_artifact "org.json/json" "json-*.jar")"
  [ -n "$found" ] || { echo "Gradle 缓存中未找到 org.json jar（仅测试框架需要）" >&2; exit 1; }
  cp "$found" "$JSON"
fi

run_java() { "$JAVA" -Djava.io.tmpdir="$(win_path "$OUT/tmp")" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 "$@"; }

mkdir -p "$OUT/tmp"

# --- 1. 配置解析、兼容回退与运行时配置生成（纯 Java，无 Android 类）
"$JAVAC" -encoding UTF-8 -nowarn -cp "$(join_cp "$SNAKEYAML" "$JSON")" -d "$(win_path "$OUT")" \
  "$(win_path "$PROXY_SRC/SrsRuleSet.java")" \
  "$(win_path "$PROXY_SRC/ProxyConfig.java")" \
  "$(win_path "$PROXY_SRC/ProxyRules.java")" \
  "$(win_path "$TEST_SRC/ProxyConfigSelfTest.java")"
run_java -cp "$(join_cp "$OUT" "$SNAKEYAML" "$JSON")" cn.xianhua.pocketkit.proxy.ProxyConfigSelfTest "$(win_path "$ROOT")"

# --- 2. 节点持久化与跨订阅隔离（依赖 ProxyState 桩与 android.jar）
"$JAVAC" -encoding UTF-8 -nowarn -cp "$(join_cp "$SNAKEYAML" "$JSON" "$ANDROID_JAR")" -d "$(win_path "$OUT")" \
  "$(win_path "$STUB/cn/xianhua/pocketkit/proxy/ProxyState.java")" \
  "$(win_path "$PROXY_SRC/SrsRuleSet.java")" \
  "$(win_path "$PROXY_SRC/ProxyConfig.java")" \
  "$(win_path "$PROXY_SRC/ProxyRules.java")" \
  "$(win_path "$PROXY_SRC/ProxyProfileManager.java")" \
  "$(win_path "$TEST_SRC/NodePersistenceSelfTest.java")"
run_java -cp "$(join_cp "$OUT" "$SNAKEYAML" "$JSON" "$ANDROID_JAR")" cn.xianhua.pocketkit.proxy.NodePersistenceSelfTest

# --- 3. 订阅与本地导入端到端自测（含本地 HTTP 与内存级 Android 桩）
"$PYTHON" -B "$ROOT/tools/proxy-selftest/subscription-selftest.py"

# --- 4. .srs 二进制规则集解析、随包五核心包与模拟分流测试
"$JAVAC" -encoding UTF-8 -nowarn -cp "$(join_cp "$SNAKEYAML" "$JSON" "$ANDROID_JAR")" -d "$(win_path "$OUT")" \
  "$(win_path "$PROXY_SRC/SrsRuleSet.java")" \
  "$(win_path "$PROXY_SRC/ProxyConfig.java")" \
  "$(win_path "$PROXY_SRC/ProxyRules.java")" \
  "$(win_path "$PROXY_SRC/ProxyRulesStore.java")" \
  "$(win_path "$TEST_SRC/ProxyRulesSelfTest.java")"
run_java -cp "$(join_cp "$OUT" "$SNAKEYAML" "$JSON" "$ANDROID_JAR")" cn.xianhua.pocketkit.proxy.ProxyRulesSelfTest "$(win_path "$ROOT")"

# --- 5. 云端 V1/V2 (.srs) 传输与同源校验自测
"$PYTHON" -B "$ROOT/tools/proxy-selftest/transport-selftest.py"

# --- 5b. 有界并发 .srs 拉取、单次解析验证、防篡改与基准自测
PARALLEL_OUT="$ROOT/.scratch/proxy-repair/parallel-srs-selftest-classes"
STUB_ANDROID="$ROOT/tools/proxy-selftest/stub-android"
mkdir -p "$PARALLEL_OUT"
"$JAVAC" -encoding UTF-8 -nowarn -cp "$(win_path "$JSON")" -d "$(win_path "$PARALLEL_OUT")" \
  "$(win_path "$STUB_ANDROID/android/content/SharedPreferences.java")" \
  "$(win_path "$STUB_ANDROID/android/content/res/AssetManager.java")" \
  "$(win_path "$STUB_ANDROID/android/content/Context.java")" \
  "$(win_path "$STUB_ANDROID/android/net/Network.java")" \
  "$(win_path "$STUB_ANDROID/android/net/NetworkCapabilities.java")" \
  "$(win_path "$STUB_ANDROID/android/net/ConnectivityManager.java")" \
  "$(win_path "$PROXY_SRC/SrsRuleSet.java")" \
  "$(win_path "$PROXY_SRC/ProxyRules.java")" \
  "$(win_path "$PROXY_SRC/ProxyRulesStore.java")" \
  "$(win_path "$TEST_SRC/ParallelSrsSyncSelfTest.java")"
run_java -cp "$(join_cp "$PARALLEL_OUT" "$JSON")" cn.xianhua.pocketkit.proxy.ParallelSrsSyncSelfTest "$(win_path "$ROOT")"

# --- 6. 导出真实运行配置并通过 sing-box schema（及可选原生 sing-box check）验证
"$JAVAC" -encoding UTF-8 -nowarn -cp "$(join_cp "$SNAKEYAML" "$JSON")" -d "$(win_path "$OUT")" \
  "$(win_path "$PROXY_SRC/SrsRuleSet.java")" \
  "$(win_path "$PROXY_SRC/ProxyConfig.java")" \
  "$(win_path "$PROXY_SRC/ProxyRules.java")" \
  "$(win_path "$TEST_SRC/RuntimeConfigExport.java")"
CONFIGS="$ROOT/.scratch/proxy-repair/runtime-configs"
rm -rf "$CONFIGS"
run_java -cp "$(join_cp "$OUT" "$SNAKEYAML" "$JSON")" cn.xianhua.pocketkit.proxy.RuntimeConfigExport "$(win_path "$CONFIGS")" "$(win_path "$ROOT")"
"$PYTHON" -B "$ROOT/tools/proxy-selftest/schema-check.py" "$CONFIGS"/*.json

# --- 7. NetworkHandoffCoordinator 纯 Java 弱网切网与 TUN 重绑定自测（零 Android / libbox 依赖）
"$JAVAC" -encoding UTF-8 -nowarn -d "$(win_path "$OUT")" \
  "$(win_path "$PROXY_SRC/NetworkHandoffCoordinator.java")" \
  "$(win_path "$TEST_SRC/NetworkHandoffSelfTest.java")"
run_java -cp "$(win_path "$OUT")" cn.xianhua.pocketkit.proxy.NetworkHandoffSelfTest

SINGBOX_DEFAULT="$ROOT/.scratch/proxy-repair/sing-box"
[ "$IS_WINDOWS" = "1" ] && SINGBOX_DEFAULT="$ROOT/.scratch/proxy-repair/sing-box.exe"
SINGBOX_BIN="${SINGBOX_BIN:-$SINGBOX_DEFAULT}"
if [ -x "$SINGBOX_BIN" ]; then
  for cfg in "$CONFIGS"/*.json; do
    "$SINGBOX_BIN" check -c "$cfg"
  done
  echo "sing-box native check passed ($(ls -1 "$CONFIGS"/*.json | wc -l) configs)"
fi
