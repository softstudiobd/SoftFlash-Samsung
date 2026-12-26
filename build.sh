#!/bin/bash
# SoftFlash manual build: aapt2 + javac + d8 + zipalign + apksigner (no Gradle).
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/Android/jdk-17-temurin}"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="$HOME/Android/Sdk"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
VERSION_NAME="${1:-1.0}"
VERSION_CODE="${2:-1}"
OUT="build/SoftFlash-J7Prime-v${VERSION_NAME}.apk"
rm -rf build/classes build/dex build/res-compiled build/apk-root
mkdir -p build/classes build/dex build/res-compiled build/apk-root/assets/magisk build/apk-root/lib/arm64-v8a

echo "== aapt2 compile/link =="
"$BT/aapt2" compile --dir res -o build/res-compiled/res.zip
"$BT/aapt2" link -o build/apk-root/base.apk \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --java build/gen \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  --min-sdk-version 26 --target-sdk-version 34 \
  build/res-compiled/res.zip

echo "== javac =="
find src build/gen -name "*.java" > build/sources.txt
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 -nowarn \
  -cp "$ANDROID_JAR" -d build/classes @build/sources.txt

echo "== d8 =="
"$BT/d8" --release --min-api 26 --lib "$ANDROID_JAR" \
  --output build/dex $(find build/classes -name "*.class")

echo "== package =="
cp build/apk-root/base.apk build/unsigned.apk
cp assets/twrp-on7xelte.img assets/twrp-info.txt assets/magisk-v26.4.zip assets/patched-boot-G610FDXS1CTE2.img assets/orangefox-on7xelte.img build/apk-root/assets/
cp assets/magisk/boot_patch.sh assets/magisk/util_functions.sh assets/magisk/stub.apk build/apk-root/assets/magisk/
cp jniLibs/arm64-v8a/libbusybox.so jniLibs/arm64-v8a/libmagisk64.so jniLibs/arm64-v8a/libmagiskboot.so jniLibs/arm64-v8a/libmagiskinit.so jniLibs/arm64-v8a/libmagiskpolicy.so build/apk-root/lib/arm64-v8a/
(cd build/apk-root && zip -q -0 ../unsigned.apk assets/twrp-on7xelte.img assets/twrp-info.txt assets/magisk-v26.4.zip assets/patched-boot-G610FDXS1CTE2.img assets/orangefox-on7xelte.img assets/magisk/boot_patch.sh assets/magisk/util_functions.sh assets/magisk/stub.apk lib/arm64-v8a/libbusybox.so lib/arm64-v8a/libmagisk64.so lib/arm64-v8a/libmagiskboot.so lib/arm64-v8a/libmagiskinit.so lib/arm64-v8a/libmagiskpolicy.so)
(cd build/dex && zip -q ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk

echo "== sign =="
if [ ! -f signing/softflash.jks ]; then
  mkdir -p signing
  PASS=$(head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 24)
  printf '%s' "$PASS" > signing/password.txt
  chmod 600 signing/password.txt
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore signing/softflash.jks \
    -alias softflash -keyalg RSA -keysize 2048 -validity 10950 \
    -storepass "$PASS" -keypass "$PASS" \
    -dname "CN=SoftStudio SoftFlash, O=SoftStudio, C=BD"
  chmod 600 signing/softflash.jks
fi
PASS=$(cat signing/password.txt)
"$BT/apksigner" sign --ks signing/softflash.jks --ks-key-alias softflash \
  --ks-pass "pass:$PASS" --key-pass "pass:$PASS" \
  --out "$OUT" build/aligned.apk
"$BT/apksigner" verify --verbose "$OUT" | head -5
ls -l "$OUT"
sha256sum "$OUT"
