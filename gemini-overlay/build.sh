#!/bin/bash
set -e
TC="$HOME/workspace/android-toolchain"
APP="$HOME/workspace/gemini-overlay"
BT="$TC/sdk/build-tools/35.0.0"
ANDROID_JAR="$TC/sdk/platforms/android-34/android.jar"
export JAVA_HOME="$TC/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
B="$APP/build"
rm -rf "$B" && mkdir -p "$B/flat" "$B/gen" "$B/classes" "$B/dex"

"$BT/aapt2" compile --dir "$APP/app/src/main/res" -o "$B/flat/app.zip"

python3 - "$APP/app/src/main/AndroidManifest.xml" "$B/AndroidManifest.xml" <<'PYEOF'
import re, sys
src = open(sys.argv[1], encoding='utf-8').read()
if 'package=' not in src.split('>',1)[0]:
    src = src.replace('<manifest ', '<manifest package="com.veyn99mc.geminioverlay" ', 1)
if '<uses-sdk' not in src:
    src = re.sub(r'(<manifest[^>]*>)', r'\1\n    <uses-sdk android:minSdkVersion="29" android:targetSdkVersion="34" />', src, count=1)
open(sys.argv[2], 'w', encoding='utf-8').write(src)
PYEOF

"$BT/aapt2" link -o "$B/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest "$B/AndroidManifest.xml" --java "$B/gen" \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 1 --version-name 1.0 "$B/flat/app.zip"

find "$B/gen" -name '*.java' > "$B/r-sources.txt"
javac -source 17 -target 17 -cp "$ANDROID_JAR" -d "$B/classes" @"$B/r-sources.txt"

STDLIB="$TC/deps/org.jetbrains.kotlin__kotlin-stdlib__2.0.20.jar"
"$TC/kotlinc/bin/kotlinc" -classpath "$ANDROID_JAR:$STDLIB:$B/classes" -jvm-target 17 \
  -d "$B/classes" "$APP"/app/src/main/java/com/veyn99mc/geminioverlay/*.kt

(cd "$B/classes" && jar cf "$B/app-classes.jar" .)
"$BT/d8" --min-api 29 --lib "$ANDROID_JAR" --output "$B/dex" "$B/app-classes.jar" "$STDLIB"

cp "$B/unsigned.apk" "$B/with-dex.apk"
(cd "$B/dex" && zip -q "$B/with-dex.apk" classes*.dex)
"$BT/zipalign" -f -p 4 "$B/with-dex.apk" "$B/aligned.apk"
mkdir -p "$HOME/workspace/your_files"
"$BT/apksigner" sign --ks "$TC/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$HOME/workspace/your_files/gemini-overlay.apk" "$B/aligned.apk"
"$BT/apksigner" verify --print-certs "$HOME/workspace/your_files/gemini-overlay.apk" | head -3
"$BT/aapt2" dump badging "$HOME/workspace/your_files/gemini-overlay.apk" | head -5
ls -lh "$HOME/workspace/your_files/gemini-overlay.apk"
echo "BUILD OK"
