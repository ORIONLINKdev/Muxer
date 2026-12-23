#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
JAVA_HOME="${JAVA_HOME:?set JAVA_HOME JDK17}"; SDK="${ANDROID_SDK_ROOT:?set ANDROID_SDK_ROOT}"
BT="$SDK/build-tools/34.0.0"; AJ="$SDK/platforms/android-34/android.jar"
export PATH="$JAVA_HOME/bin:$PATH"
rm -rf build && mkdir -p build/compiled build/gen build/classes build/dex build/libbox
# libbox.aar（sing-box 官方源码自编译，GPL-3.0）+ kotlin-stdlib
cd build/libbox && unzip -oq ../../libs/libbox.aar && cd ../..
"$BT/aapt2" compile --dir res -o build/compiled/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$AJ" --manifest AndroidManifest.xml --java build/gen -A assets build/compiled/res.zip
find src build/gen -name "*.java" > build/sources.txt
javac -encoding UTF-8 -source 17 -target 17 -cp "$AJ:build/libbox/classes.jar:libs/kotlin-stdlib.jar" -d build/classes @build/sources.txt
"$BT/d8" 2>/dev/null --lib "$AJ" --min-api 26 --output build/dex $(find build/classes -name "*.class") build/libbox/classes.jar libs/kotlin-stdlib.jar
cd build/dex && zip -q ../unsigned.apk classes*.dex && cd ../..
# native 内核（arm64-v8a）
mkdir -p build/native/lib/arm64-v8a
cp build/libbox/jni/arm64-v8a/libbox.so build/native/lib/arm64-v8a/
cd build/native && zip -q -9 ../unsigned.apk lib/arm64-v8a/libbox.so && cd ../..
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk
: "${KEYSTORE:?set KEYSTORE to your signing keystore (never commit it)}"
: "${KEYSTORE_PASS:?set KEYSTORE_PASS}"
: "${KEY_ALIAS:=muxer}"; : "${KEY_PASS:=$KEYSTORE_PASS}"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEY_PASS" --ks-key-alias "$KEY_ALIAS" --out muxer.apk build/aligned.apk
"$BT/apksigner" verify --verbose muxer.apk | head -5
ls -lh muxer.apk
