#!/usr/bin/env bash
# 审计修复自检（docs/critical-audit.md #2 #3 #4 #5）。
#
#   #2 Base64 输入上限   media/ImageConvertTool.decodeBase64
#   #3 LocalStore 静默改写换行（含新旧记录格式兼容） local/LocalStore
#   #4 FTP accept 遇异常即退出（服务假活） device/FtpServer.acceptLoop
#   #5 FTP 认证无限次尝试          device/FtpServer PASS
set -u
source "$(cd "$(dirname "$0")/.." && pwd)/selftest-env.sh"
resolve_android_jar || exit 2

SRC="$PROJ/app/src/main/java/cn/xianhua/pocketkit"
OUT="$PROJ/.scratch/audit-fixes/verify"
LIB="$PROJ/.scratch/audit-fixes/libs"
TMP="$PROJ/.scratch/audit-fixes/tmp"
mkdir -p "$OUT" "$LIB" "$TMP"
JAVA_OPTS="-Dfile.encoding=UTF-8 -Djava.io.tmpdir=$(win_path "$TMP")"
fail=0

# media/ImageIo 依赖 androidx.exifinterface：从 Gradle 缓存里的 aar 取 classes.jar
EXIF_AAR="$(find_gradle_artifact "androidx.exifinterface" "exifinterface-*.aar")"
EXIF_JAR="$LIB/exifinterface.jar"
if [ -n "$EXIF_AAR" ] && [ ! -f "$EXIF_JAR" ]; then
  rm -rf "$LIB/exif"; mkdir -p "$LIB/exif"
  "$PYTHON" -c "import sys, zipfile; z=zipfile.ZipFile(sys.argv[1]); open(sys.argv[2],'wb').write(z.read('classes.jar'))" "$EXIF_AAR" "$EXIF_JAR"
  rm -rf "$LIB/exif"
fi
# core/PinyinTool 用 icu4j
ICU="$(find_gradle_artifact "com.ibm.icu" "icu4j-*.jar")"
# vault/SensitiveClipboardHelper 等依赖 androidx.annotation（如 @RequiresApi）
ANNOTATION_JAR="$(find_gradle_artifact "androidx.annotation/annotation-jvm" "annotation-jvm-*.jar")"
if [ -z "$ANNOTATION_JAR" ]; then
  ANNOTATION_JAR="$(find_gradle_artifact "androidx.annotation/annotation" "annotation-*.jar")"
fi
CP="$(join_cp "$ANDROID_JAR" "$([ -f "$EXIF_JAR" ] && echo "$EXIF_JAR" || true)" "$ICU" "$ANNOTATION_JAR")"

echo "=== 1/3 编译被测源码（真实编译检查，50+ 个 core 文件一并编）==="
FILES=()
for f in media/ImageConvertTool media/ImageCompressTool media/MediaIo media/ImageIo \
         media/ImgSizing media/EditCore media/Cancel media/Host media/Tool local/LocalStore; do
  FILES+=("$(win_path "$SRC/$f.java")")
done
FILES+=("$(win_path "$SRC/BaseToolActivity.java")" "$(win_path "$SRC/UiLifecycle.java")" "$(win_path "$SRC/vault/SensitiveClipboardHelper.java")" "$(win_path "$SRC/ToolUi.java")" "$(win_path "$SRC/WindowInsetsHelper.java")" "$(win_path "$SRC/WorkbenchTabBar.java")" "$(win_path "$SRC/ToolCatalog.java")")
while IFS= read -r f; do FILES+=("$(win_path "$f")"); done < <(find "$SRC/core" -name '*.java' | sort)
rm -rf "$OUT/main"; mkdir -p "$OUT/main"
"$JAVAC" -nowarn -J-Duser.language=en -encoding UTF-8 -source 17 -target 17 \
  -classpath "$CP" -d "$(win_path "$OUT/main")" "${FILES[@]}" 2>&1 | sed 's/^/  /'
if [ "${PIPESTATUS[0]}" != "0" ]; then
  echo "  编译失败，后续自检跳过。"; exit 1
fi
echo "  编译 ${#FILES[@]} 个文件通过"

echo
echo "=== 2/3 #2 Base64 上限 + #3 LocalStore 新旧格式兼容（自检 22 项）==="
rm -rf "$OUT/t"; mkdir -p "$OUT/t"
"$JAVAC" -nowarn -J-Duser.language=en -encoding UTF-8 -d "$(win_path "$OUT/t")" \
  -classpath "$(join_cp "$OUT/main" "$ANDROID_JAR" "$([ -f "$EXIF_JAR" ] && echo "$EXIF_JAR" || true)" "$ICU")" \
  "$(win_path "$PROJ/tools/audit-fixes-selftest/AuditFixesSelfTest.java")" 2>&1 | sed 's/^/  /'
if [ "${PIPESTATUS[0]}" != "0" ]; then
  echo "  自检编译失败。"; exit 1
fi
"$JAVA" $JAVA_OPTS -cp "$(join_cp "$OUT/t" "$OUT/main" "$ANDROID_JAR" "$([ -f "$EXIF_JAR" ] && echo "$EXIF_JAR" || true)" "$ICU")" \
  AuditFixesSelfTest | sed 's/^/  /'
[ "${PIPESTATUS[0]}" != "0" ] && fail=1

echo
echo "=== 3/3 #4 accept 假活 + #5 认证限次（FtpServerTest 真实套接字，65 项）==="
rm -rf "$OUT/ftp"; mkdir -p "$OUT/ftp"
"$JAVAC" -nowarn -J-Duser.language=en -encoding UTF-8 -d "$(win_path "$OUT/ftp")" \
  "$(win_path "$SRC/device/FtpServer.java")" "$(win_path "$SRC/device/FileRules.java")" \
  "$(win_path "$PROJ/tools/device-selftest/FtpServerTest.java")" 2>&1 | sed 's/^/  /'
if [ "${PIPESTATUS[0]}" != "0" ]; then
  echo "  编译失败，未运行本组自检。"; fail=1
else
  timeout 180 "$JAVA" $JAVA_OPTS -cp "$(win_path "$OUT/ftp")" FtpServerTest | sed 's/^/  /'
  [ "${PIPESTATUS[0]}" != "0" ] && fail=1
fi

echo
if [ "$fail" = "0" ]; then
  echo "全部通过：编译检查 + 纯逻辑自检 + 真实套接字协议测试（未在真机运行）。"
else
  echo "存在失败项，见上方输出。"
fi
exit $fail
