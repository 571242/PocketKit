#!/usr/bin/env bash
set -euo pipefail
out=.scratch/adskip-selftest
jdk="${JDK:-/f/mlbuild/tools/jdk-17.0.20.1+1}"
if [ -x "$jdk/bin/javac" ]; then
  JAVAC="$jdk/bin/javac"
  JAVA="$jdk/bin/java"
else
  JAVAC="javac"
  JAVA="java"
fi
rm -rf "$out"
mkdir -p "$out/rules" "$out/controller"
"$JAVAC" -encoding UTF-8 -d "$out/rules" \
  app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipRules.java \
  app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipSession.java \
  tools/adskip-selftest/AdSkipRulesSelfTest.java
"$JAVA" -cp "$out/rules" AdSkipRulesSelfTest
"$JAVAC" -encoding UTF-8 -d "$out/controller" \
  $(find tools/adskip-selftest/stubs -name '*.java') \
  app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipRules.java \
  app/src/main/java/cn/xianhua/pocketkit/core/automation/AdSkipSession.java \
  app/src/main/java/cn/xianhua/pocketkit/automation/AdSkipController.java \
  tools/adskip-selftest/AdSkipControllerSelfTest.java
"$JAVA" -cp "$out/controller" AdSkipControllerSelfTest

