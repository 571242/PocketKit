#!/usr/bin/env bash
# Portable runner for VoiceTools / EdgeDock self-test.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"

cd "$PROJ"
SRC="$PROJ/app/src/main/java/cn/xianhua/pocketkit"
OUT="$PROJ/.scratch/voice-selftest/classes"
rm -rf "$OUT"
mkdir -p "$OUT"

"$JAVAC" -encoding UTF-8 -d "$(win_path "$OUT")" \
  "$SRC/voice/PcmFrameSource.java" \
  "$SRC/voice/WaveformPeaks.java" \
  "$SRC/voice/PcmTrackStore.java" \
  "$SRC/voice/VoiceProcessor.java" \
  "$SRC/voice/DspNode.java" \
  "$SRC/voice/DspNodes.java" \
  "$SRC/voice/StreamingPitchSpeedProcessor.java" \
  "$SRC/voice/DspVoiceProcessor.java" \
  "$SRC/voice/AudioWorkbenchEngine.java" \
  "$SRC/voice/WavFormat.java" \
  "$SRC/voice/VoiceStorage.java" \
  "$SRC/voiceoverlay/EdgeDock.java" \
  "$SCRIPT_DIR/VoiceSelfTest.java"

"$JAVA" -Dfile.encoding=UTF-8 -cp "$(win_path "$OUT")" VoiceSelfTest
