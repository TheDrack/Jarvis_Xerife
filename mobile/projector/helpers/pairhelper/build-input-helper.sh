#!/usr/bin/env bash
# Build jarvis-input-helper.jar (dex) for app_process as shell on HY320.
set -euo pipefail
cd "$(dirname "$0")"
TOOLCHAIN="${TOOLCHAIN:-$HOME/workspace/android-toolchain-cache}"
JAVA_HOME="$TOOLCHAIN/jdk"
BT="$TOOLCHAIN/bt/android-14"
ANDROID_JAR="$TOOLCHAIN/platform/android-11/android.jar"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
mkdir -p build/input-classes build/input-dex
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -d build/input-classes JarvisInputHelper.java
rm -rf build/input-dex && mkdir -p build/input-dex
"$BT/d8" --release --min-api 26 --lib "$ANDROID_JAR" \
  --output build/input-dex build/input-classes/JarvisInputHelper*.class
(cd build/input-dex && zip -q -X ../../jarvis-input-helper.jar classes.dex)
ls -l jarvis-input-helper.jar
sha256sum jarvis-input-helper.jar
