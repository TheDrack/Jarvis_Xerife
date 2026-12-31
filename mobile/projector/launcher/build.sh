#!/usr/bin/env bash
# Manual lightweight Android build: javac + aapt2 + d8 + zipalign + apksigner.
# No Gradle, no AndroidX, no dependencies. Toolchain cache (JDK 17 Temurin,
# build-tools r34, platform android-30) lives outside this project:
#   $TOOLCHAIN (default ~/workspace/android-toolchain-cache)
# Signing key also lives outside the project:
#   $SIGNING_DIR (default ~/workspace/.signing) — keystore + password file (600).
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

mkdir -p "$SIGNING_DIR" build/classes build/dex build/res
chmod 700 "$SIGNING_DIR"
KEYSTORE="$SIGNING_DIR/jarvis-projector-launcher.jks"
PASS_FILE="$SIGNING_DIR/jarvis-projector-launcher.pass"
if [ ! -f "$KEYSTORE" ]; then
  # Two identical lines: apksigner consumes one line per password prompt (store + key).
  python3 -c "import secrets,string;p=''.join(secrets.choice(string.ascii_letters+string.digits) for _ in range(32));print(p);print(p)" > "$PASS_FILE"
  chmod 600 "$PASS_FILE"
  keytool -genkeypair -keystore "$KEYSTORE" -storetype PKCS12 \
    -storepass:file "$PASS_FILE" -keypass:file "$PASS_FILE" \
    -alias jarvis-launcher -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Jarvis Launcher, O=TheDrack, C=BR" >/dev/null
  chmod 600 "$KEYSTORE"
  echo "created signing keystore at $KEYSTORE (password file alongside, mode 600)"
fi

echo "== unit tests (pure JVM) =="
mkdir -p build/test-classes
javac -encoding UTF-8 -d build/test-classes \
  src/com/thedrackjesus/jarvislauncher/QrCode.java \
  src/com/thedrackjesus/jarvislauncher/PendingPairSession.java \
  src/com/thedrackjesus/jarvislauncher/ConnectQrPayload.java \
  src/com/thedrackjesus/jarvislauncher/Tutorial.java \
  src/com/thedrackjesus/jarvislauncher/YoutubeAutoLogic.java \
  src/com/thedrackjesus/jarvislauncher/AdSkipDetect.java \
  src/com/thedrackjesus/jarvislauncher/DigestApproval.java \
  src/com/thedrackjesus/jarvislauncher/ObservationRef.java \
  src/com/thedrackjesus/jarvislauncher/AgentState.java \
  src/com/thedrackjesus/jarvislauncher/VoiceGuard.java \
  src/com/thedrackjesus/jarvislauncher/VoiceCommand.java \
  src/com/thedrackjesus/jarvislauncher/VoiceRoute.java \
  src/com/thedrackjesus/jarvislauncher/DevicePairing.java \
  src/com/thedrackjesus/jarvislauncher/ProductMode.java \
  src/com/thedrackjesus/jarvislauncher/OwnerRouteGuard.java \
  src/com/thedrackjesus/jarvislauncher/HelperHealth.java \
  src/com/thedrackjesus/jarvislauncher/LauncherUpdate.java \
  src/com/thedrackjesus/jarvislauncher/VolumeSet.java \
  src/com/thedrackjesus/jarvislauncher/AccessibilityGuard.java \
  tests/QrCodeTest.java tests/PendingPairSessionTest.java \
  tests/ConnectQrPayloadTest.java tests/YoutubeAutoLogicTest.java \
  tests/AdSkipDetectTest.java tests/DigestApprovalTest.java \
  tests/ObservationRefTest.java tests/AgentStateTest.java \
  tests/VoiceGuardTest.java tests/VoiceCommandTest.java \
  tests/AccessibilityGuardTest.java \
  tests/VoiceRouteTest.java tests/DevicePairingTest.java \
  tests/ProductModeTest.java tests/OwnerRouteGuardTest.java tests/HelperHealthTest.java \
  tests/LauncherUpdateTest.java
java -cp build/test-classes com.thedrackjesus.jarvislauncher.QrCodeTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.PendingPairSessionTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.ConnectQrPayloadTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.YoutubeAutoLogicTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.AdSkipDetectTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.DigestApprovalTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.ObservationRefTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.AgentStateTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.VoiceGuardTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.VoiceCommandTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.VoiceRouteTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.DevicePairingTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.AccessibilityGuardTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.ProductModeTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.OwnerRouteGuardTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.HelperHealthTest
java -cp build/test-classes com.thedrackjesus.jarvislauncher.LauncherUpdateTest

echo "== aapt2 compile/link =="
rm -f build/res/*.flat
"$BT/aapt2" compile --dir res -o build/res/
"$BT/aapt2" link -o build/unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --min-sdk-version 26 --target-sdk-version 30 -A assets \
  --version-code 97 --version-name 4.92 \
  build/res/*.flat

echo "== javac =="
find src -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -d build/classes @build/sources.txt

echo "== d8 =="
rm -rf build/dex && mkdir -p build/dex
"$BT/d8" --release --min-api 26 --lib "$ANDROID_JAR" \
  --output build/dex $(find build/classes -name '*.class')

echo "== package/align/sign =="
cp build/unsigned.apk build/with-dex.apk
(cd build/dex && zip -q -X ../with-dex.apk classes.dex)
"$BT/zipalign" -f 4 build/with-dex.apk build/aligned.apk
"$BT/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass "file:$PASS_FILE" --key-pass "file:$PASS_FILE" \
  --ks-key-alias jarvis-launcher \
  --out jarvis-launcher.apk build/aligned.apk

echo "== verify =="
"$BT/apksigner" verify --verbose --print-certs jarvis-launcher.apk
"$BT/aapt2" dump badging jarvis-launcher.apk
ls -l jarvis-launcher.apk
sha256sum jarvis-launcher.apk
