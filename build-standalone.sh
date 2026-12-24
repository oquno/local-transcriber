#!/usr/bin/env bash
# Alternative build with the SDK and Kotlin compiler bundled with Gradle 8.9.
# No Gradle plugin resolution needed. Generates a locally debug-signed APK.
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
: "${GRADLE_HOME:?Set GRADLE_HOME to the unpacked Gradle 8.9 distribution}"
SDK="${ANDROID_HOME}/platforms/android-35/android.jar"
FW_AIDL="${ANDROID_HOME}/platforms/android-35/framework.aidl"
BT="${ANDROID_HOME}/build-tools/35.0.0"
LIB="${GRADLE_HOME}/lib"
KOTLIN_STD="${LIB}/kotlin-stdlib-1.9.23.jar"
OUT="$PWD/build/standalone"
rm -rf "$OUT/classes" "$OUT/dex" "$OUT/gen"
rm -f "$OUT/classes.jar" "$OUT/res.zip" "$OUT/unsigned.apk" "$OUT/aligned.apk"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"

# 1. Prepare manifest and compile resources + R.java
sed 's/<manifest /<manifest package="jp.oquno.localtranscriber" /' \
  app/src/main/AndroidManifest.xml > "$OUT/AndroidManifest.xml"
RES_ARGS=()
if [[ -d app/src/main/res ]]; then
  "$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
  RES_ARGS=(-R "$OUT/res.zip" --auto-add-overlay)
fi
"$BT/aapt2" link -I "$SDK" --manifest "$OUT/AndroidManifest.xml" \
  "${RES_ARGS[@]}" \
  --java "$OUT/gen" \
  --min-sdk-version 33 --target-sdk-version 34 --version-code 1 --version-name 0.1.0 \
  -o "$OUT/unsigned.apk"

# 2. Generate Java sources from AIDL definitions
if [[ -d app/src/main/aidl ]]; then
  while IFS= read -r aidl_file; do
    if grep -qE '^\s*(oneway\s+)?interface\s+' "$aidl_file"; then
      "$BT/aidl" -Iapp/src/main/aidl -p"$FW_AIDL" -o"$OUT/gen" "$aidl_file"
    fi
  done < <(find app/src/main/aidl -name '*.aidl' | sort)
fi

# 3. Compile Kotlin (passing generated Java dirs for symbol resolution) then generated Java
mapfile -t KT_SOURCES < <(find app/src/main/java -name '*.kt' | sort)
mapfile -t JAVA_GEN < <(find "$OUT/gen" -name '*.java' | sort)
java -cp "$LIB/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -classpath "$SDK:$KOTLIN_STD" \
  -d "$OUT/classes" "${KT_SOURCES[@]}" "${JAVA_GEN[@]}"
if [[ ${#JAVA_GEN[@]} -gt 0 ]]; then
  javac --release 17 -classpath "$SDK:$KOTLIN_STD:$OUT/classes" -d "$OUT/classes" "${JAVA_GEN[@]}"
fi

(cd "$OUT/classes"; zip -q -r "$OUT/classes.jar" .)
"$BT/d8" --min-api 33 --lib "$SDK" --output "$OUT/dex" "$OUT/classes.jar" "$KOTLIN_STD"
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
