#!/usr/bin/env bash
# Portable runner for VoiceTools / EdgeDock / catalog voice routing tests.
# All voice self-tests have been migrated to Gradle JUnit 4 under app/src/test/java.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJ="$(cd "$SCRIPT_DIR/../.." && pwd)"

cd "$PROJ"
./gradlew "$@" --console=plain :app:testDebugUnitTest \
  --tests "cn.xianhua.pocketkit.voice.*" \
  --tests "cn.xianhua.pocketkit.voiceoverlay.*" \
  --tests "cn.xianhua.pocketkit.ToolCatalogTest"
