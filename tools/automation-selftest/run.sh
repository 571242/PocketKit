#!/usr/bin/env bash
# Run from any directory with JDK 17+ (via JAVA_HOME or PATH).
# Optional argument: path to an existing org.json jar (auto-discovered from Gradle cache if omitted).
set -euo pipefail
source "$(cd "$(dirname "$0")/.." && pwd)/selftest-env.sh"

json="${1:-}"
if [ -z "$json" ]; then
  json="$(find_org_json_jar)"
fi
if [ -z "$json" ] || [ ! -f "$json" ]; then
  echo 'Usage: bash tools/automation-selftest/run.sh [/path/to/existing/json.jar]' >&2
  echo 'Could not auto-locate org.json jar in .scratch/proxy-repair or GRADLE_USER_HOME.' >&2
  exit 2
fi

out="$PROJ/.scratch/automation-selftest"
rm -rf "$out"
mkdir -p "$out"
classpath="$(join_cp "$out" "$json")"

"$JAVAC" -encoding UTF-8 -cp "$(win_path "$json")" -d "$(win_path "$out")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/Match.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/Step.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/Script.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/Runner.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/core/automation/RecordingSession.java")" \
  "$(win_path "$PROJ/app/src/main/java/cn/xianhua/pocketkit/automation/ScriptCodec.java")" \
  "$(win_path "$PROJ/tools/automation-selftest/AutomationCoreSelfTest.java")" \
  "$(win_path "$PROJ/tools/automation-selftest/RecordingSessionSelfTest.java")" \
  "$(win_path "$PROJ/tools/automation-selftest/ScriptCodecSelfTest.java")"

for name in AutomationCoreSelfTest RecordingSessionSelfTest ScriptCodecSelfTest; do
  "$JAVA" -Dfile.encoding=UTF-8 -cp "$classpath" "tools.automation_selftest.$name"
done
