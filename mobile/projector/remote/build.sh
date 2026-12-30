#!/usr/bin/env bash
# Companion phone APK: Jarvis Laser HID (Bluetooth mouse + native gyro).
# Same lightweight toolchain as the launcher: javac + aapt2 + d8 +
# zipalign + apksigner, same signing key, separate package so the
# phone never gets the launcher/Home/device-admin surface.
set -euo pipefail
cd "$(dirname "$0")"

TOOLCHAIN="${TOOLCHAIN:-$HOME/workspace/android-toolchain-cache}"
SIGNING_DIR="${SIGNING_DIR:-$HOME/workspace/.signing}"
JAVA_HOME="$TOOLCHAIN/jdk"
BT="$TOOLCHAIN/bt/android-14"
ANDROID_JAR="$TOOLCHAIN/platform/android-11/android.jar"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

for f in "$JAVA_HOME/bin/javac" "$BT/aapt2" "$BT/d8" "$BT/apksigner" "$BT/zipalign" "$ANDROID_JAR"; do
  [ -e "$f" ] || { echo "missing toolchain piece: $f" >&2; exit 1; }
done
KEYSTORE="$SIGNING_DIR/jarvis-projector-launcher.jks"
PASS_FILE="$SIGNING_DIR/jarvis-projector-launcher.pass"
[ -f "$KEYSTORE" ] || { echo "missing signing keystore: $KEYSTORE" >&2; exit 1; }

echo "== unit tests (pure JVM) =="
mkdir -p build/test-classes
javac -encoding UTF-8 -d build/test-classes \
  src/com/thedrackjesus/jarvisremotehid/LaserMath.java \
  src/com/thedrackjesus/jarvisremotehid/Diag.java \
  src/com/thedrackjesus/jarvisremotehid/UsageLog.java \
  src/com/thedrackjesus/jarvisremotehid/HybridPad.java \
  src/com/thedrackjesus/jarvisremotehid/HidCommandQueue.java \
  src/com/thedrackjesus/jarvisremotehid/FallbackRouter.java \
  src/com/thedrackjesus/jarvisremotehid/AppShortcuts.java \
  src/com/thedrackjesus/jarvisremotehid/RemoteUpdate.java \
  src/com/thedrackjesus/jarvisremotehid/Tutorial.java \
  src/com/thedrackjesus/jarvisremotehid/ConnectLink.java \
  src/com/thedrackjesus/jarvisremotehid/Discovery.java \
  src/com/thedrackjesus/jarvisremotehid/QrPayload.java \
  src/com/thedrackjesus/jarvisremotehid/ConnectFlow.java \
  src/com/thedrackjesus/jarvisremotehid/VoiceState.java \
  src/com/thedrackjesus/jarvisremotehid/VoiceCommandParser.java \
  src/com/thedrackjesus/jarvisremotehid/VoiceActions.java \
  src/com/thedrackjesus/jarvisremotehid/VoiceSpeech.java \
  src/com/thedrackjesus/jarvisremotehid/VoiceAgent.java \
  src/com/thedrackjesus/jarvisremotehid/VoiceHistory.java \
  src/com/thedrackjesus/jarvisremotehid/RemoteDevicePairing.java \
  tests/LaserMathTest.java tests/DiagTest.java tests/UsageLogTest.java tests/HybridPadTest.java tests/HidCommandQueueTest.java tests/FallbackRouterTest.java tests/AppShortcutsTest.java tests/RemoteUpdateTest.java tests/TutorialTest.java tests/ConnectLinkTest.java tests/DiscoveryTest.java tests/QrPayloadTest.java tests/ConnectFlowTest.java tests/VoiceStateTest.java tests/VoiceCommandParserTest.java tests/VoiceActionsTest.java tests/VoiceSpeechTest.java tests/VoiceAgentTest.java tests/VoiceHistoryTest.java tests/RemoteDevicePairingTest.java
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.LaserMathTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.DiagTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.UsageLogTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.HybridPadTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.HidCommandQueueTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.FallbackRouterTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.AppShortcutsTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.RemoteUpdateTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.TutorialTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.ConnectLinkTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.DiscoveryTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.QrPayloadTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.ConnectFlowTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.VoiceStateTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.VoiceCommandParserTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.VoiceActionsTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.VoiceSpeechTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.VoiceAgentTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.VoiceHistoryTest
java -cp build/test-classes com.thedrackjesus.jarvisremotehid.RemoteDevicePairingTest

echo "== aapt2 compile/link =="
mkdir -p build/classes build/dex build/res
rm -f build/res/*.flat
"$BT/aapt2" compile --dir res -o build/res/
"$BT/aapt2" link -o build/unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --min-sdk-version 28 --target-sdk-version 31 \
  --version-code 61 --version-name 5.11 \
  build/res/*.flat

echo "== javac =="
find src -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -cp libs/zxing-core-3.5.3.jar \
  -d build/classes @build/sources.txt

echo "== d8 =="
rm -rf build/dex && mkdir -p build/dex
"$BT/d8" --release --min-api 28 --lib "$ANDROID_JAR" \
  --output build/dex $(find build/classes -name '*.class') \
  libs/zxing-core-3.5.3.jar

echo "== package/align/sign =="
cp build/unsigned.apk build/with-dex.apk
(cd build/dex && zip -q -X ../with-dex.apk classes.dex)
"$BT/zipalign" -f 4 build/with-dex.apk build/aligned.apk
"$BT/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass "file:$PASS_FILE" --key-pass "file:$PASS_FILE" \
  --ks-key-alias jarvis-launcher \
  --min-sdk-version 21 \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out jarvis-laser-hid.apk build/aligned.apk

echo "== verify =="
"$BT/apksigner" verify --verbose --min-sdk-version 21 --print-certs jarvis-laser-hid.apk
"$BT/aapt2" dump badging jarvis-laser-hid.apk
"$BT/aapt2" dump permissions jarvis-laser-hid.apk
ls -l jarvis-laser-hid.apk
sha256sum jarvis-laser-hid.apk
