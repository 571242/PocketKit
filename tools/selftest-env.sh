#!/usr/bin/env bash
# Shared portable environment helpers for PocketKit host selftest runners.
# Works on Linux, macOS, and Windows (Git Bash / MSYS2 / Cygwin).

export LC_ALL=C.UTF-8

_SELFTEST_ENV_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJ="$(cd "$_SELFTEST_ENV_DIR/.." && pwd)"

IS_WINDOWS=0
case "${OSTYPE:-}" in
  msys*|cygwin*|win32*) IS_WINDOWS=1 ;;
esac

# Do NOT export MSYS2_ARG_CONV_EXCL='*' globally: several host runners pass
# POSIX paths directly to javac.exe/java.exe/python.exe, which rely on MSYS2
# automatic conversion (while join_cp/win_path outputs stay untouched).

win_path() {
  if [ "$IS_WINDOWS" = "1" ] && command -v cygpath >/dev/null 2>&1; then
    cygpath -w "$1" 2>/dev/null || echo "$1"
  else
    echo "$1"
  fi
}

posix_path() {
  if [ "$IS_WINDOWS" = "1" ] && command -v cygpath >/dev/null 2>&1; then
    cygpath -u "$1" 2>/dev/null || echo "$1"
  else
    echo "$1"
  fi
}

join_cp() {
  local sep=":"
  [ "$IS_WINDOWS" = "1" ] && sep=";"
  local out="" item
  for item in "$@"; do
    [ -n "$item" ] || continue
    item="$(win_path "$item")"
    if [ -z "$out" ]; then
      out="$item"
    else
      out="${out}${sep}${item}"
    fi
  done
  printf '%s' "$out"
}

resolve_jdk() {
  local jdk_home="${JDK:-${JAVA_HOME:-}}"
  if [ -n "$jdk_home" ]; then
    jdk_home="$(posix_path "$jdk_home")"
    if [ "$IS_WINDOWS" = "1" ] && [ -x "$jdk_home/bin/javac.exe" ]; then
      JAVAC="$jdk_home/bin/javac.exe"
      JAVA="$jdk_home/bin/java.exe"
      return 0
    elif [ -x "$jdk_home/bin/javac" ]; then
      JAVAC="$jdk_home/bin/javac"
      JAVA="$jdk_home/bin/java"
      return 0
    fi
  fi
  JAVAC="$(command -v javac 2>/dev/null || true)"
  JAVA="$(command -v java 2>/dev/null || true)"
  if [ -z "$JAVAC" ] || [ -z "$JAVA" ]; then
    echo "javac/java not found; set JAVA_HOME or put JDK 17+ on PATH" >&2
    return 1
  fi
}

resolve_android_jar() {
  if [ -n "${ANDROID_JAR:-}" ]; then
    ANDROID_JAR="$(posix_path "$ANDROID_JAR")"
  else
    local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    if [ -n "$sdk" ]; then
      sdk="$(posix_path "$sdk")"
      ANDROID_JAR="$sdk/platforms/android-36/android.jar"
    else
      ANDROID_JAR=""
    fi
  fi
  if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
    echo "android.jar not found (expected \${ANDROID_HOME}/platforms/android-36/android.jar); set ANDROID_HOME or ANDROID_JAR" >&2
    return 1
  fi
}

resolve_gradle_home() {
  GRADLE_HOME_DIR="$(posix_path "${GRADLE_USER_HOME:-$HOME/.gradle}")"
}

find_gradle_artifact() {
  local group_path="$1"
  local name_pattern="$2"
  resolve_gradle_home
  local root="$GRADLE_HOME_DIR/caches/modules-2/files-2.1/$group_path"
  if [ -d "$root" ]; then
    find "$root" -name "$name_pattern" 2>/dev/null | sort | tail -1 || true
  fi
}

find_org_json_jar() {
  if [ -f "$PROJ/.scratch/proxy-repair/org.json.jar" ]; then
    echo "$PROJ/.scratch/proxy-repair/org.json.jar"
    return 0
  fi
  find_gradle_artifact "org.json/json" "json-*.jar"
}

resolve_python() {
  if command -v python3 >/dev/null 2>&1; then
    PYTHON="python3"
  elif command -v python >/dev/null 2>&1; then
    PYTHON="python"
  else
    echo "python3/python not found on PATH" >&2
    return 1
  fi
}

resolve_jdk
resolve_python
