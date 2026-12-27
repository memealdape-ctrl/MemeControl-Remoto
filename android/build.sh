#!/usr/bin/env bash
# MemeControl sin Gradle: aapt2 + javac + d8 + zipalign + apksigner (release).
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/android-toolchain/jdk}"
ANDROID_HOME="${ANDROID_HOME:-$HOME/.android-sdk}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_HOME/build-tools/36.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-36/android.jar"
OUT="${1:-$HOME/memecontrol.apk}"
BUILD=build
rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/gen" "$(dirname "$OUT")"

"$BT/aapt2" compile --dir app/src/main/res -o "$BUILD/res.zip"
"$BT/aapt2" link -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java "$BUILD/gen" \
  --min-sdk-version 24 --target-sdk-version 36 \
  --version-code 6 --version-name 1.5 \
  -o "$BUILD/unsigned.apk" "$BUILD/res.zip"

"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 \
  -classpath "$ANDROID_JAR" -d "$BUILD/classes" \
  $(find app/src/main/java "$BUILD/gen" -name '*.java')

"$BT/d8" --min-api 24 --lib "$ANDROID_JAR" --output "$BUILD" \
  $(find "$BUILD/classes" -name '*.class')
(cd "$BUILD" && zip -q unsigned.apk classes*.dex)
"$BT/zipalign" -f 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

# Firma con TU llave: KEYSTORE=/ruta/tu.keystore KEYSTORE_PASS=tu-clave bash build.sh
# (nunca subas tu llave ni tu clave a GitHub)
: "${KEYSTORE:?Falta KEYSTORE=/ruta/a/tu.keystore}"
: "${KEYSTORE_PASS:?Falta KEYSTORE_PASS=tu-clave}"
"$BT/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEYSTORE_PASS" \
  --out "$OUT" "$BUILD/aligned.apk"
"$BT/apksigner" verify --verbose --print-certs "$OUT" | head -8
"$BT/aapt2" dump badging "$OUT" | grep -E '^(package|sdkVersion|targetSdkVersion|application-label:)'
echo "APK listo: $OUT"
ls -la "$OUT"
