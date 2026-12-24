#!/usr/bin/env bash
# Alternative build with the SDK and Kotlin compiler bundled with Gradle 8.9.
# No Gradle plugin resolution needed. Generates a locally debug-signed APK.
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
: "${GRADLE_HOME:?Set GRADLE_HOME to the unpacked Gradle 8.9 distribution}"
SDK="${ANDROID_HOME}/platforms/android-35/android.jar"
BT="${ANDROID_HOME}/build-tools/35.0.0"
LIB="${GRADLE_HOME}/lib"
KOTLIN_STD="${LIB}/kotlin-stdlib-1.9.23.jar"
OUT="$PWD/build/standalone"
mkdir -p "$OUT/classes" "$OUT/dex"
rm -rf "$OUT/classes" "$OUT/dex"
rm -f "$OUT/classes.jar" "$OUT/unsigned.apk" "$OUT/aligned.apk"
mkdir -p "$OUT/classes" "$OUT/dex"
mapfile -t SOURCES < <(find app/src/main/java -name '*.kt' | sort)
java -cp "$LIB/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -classpath "$SDK:$KOTLIN_STD" \
  -d "$OUT/classes" "${SOURCES[@]}"
(cd "$OUT/classes"; zip -q -r "$OUT/classes.jar" .)
"$BT/d8" --min-api 33 --lib "$SDK" --output "$OUT/dex" "$OUT/classes.jar" "$KOTLIN_STD"
sed 's/<manifest /<manifest package="jp.oquno.localtranscriber" /' \
  app/src/main/AndroidManifest.xml > "$OUT/AndroidManifest.xml"
"$BT/aapt2" link -I "$SDK" --manifest "$OUT/AndroidManifest.xml" \
  --min-sdk-version 33 --target-sdk-version 34 --version-code 1 --version-name 0.1.0 \
  -o "$OUT/unsigned.apk"
(cd "$OUT/dex"; zip -q -j "$OUT/unsigned.apk" classes*.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
KEY="${DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}"
if [[ ! -f "$KEY" ]]; then
  mkdir -p "$(dirname "$KEY")"
  keytool -genkeypair -keystore "$KEY" -storepass android -keypass android \
    -alias androiddebugkey -dname 'CN=Android Debug,O=Android,C=US' \
    -keyalg RSA -keysize 2048 -validity 10000
fi
"$BT/apksigner" sign --ks "$KEY" --ks-key-alias androiddebugkey \
  --ks-pass pass:android --key-pass pass:android --out "$OUT/LocalTranscriber-debug.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$OUT/LocalTranscriber-debug.apk"
"$BT/aapt" dump badging "$OUT/LocalTranscriber-debug.apk"
