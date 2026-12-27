#!/usr/bin/env bash
# Builds delaycam.apk with the plain SDK/NDK tools (no Gradle). Run from anywhere.
set -euo pipefail
cd "$(dirname "$0")"

SDK=${ANDROID_SDK_ROOT:-/var/home/blopa/Android/Sdk}
BT=$SDK/build-tools/37.0.0
NDK=$SDK/ndk/27.1.12297006/toolchains/llvm/prebuilt/linux-x86_64/bin
JAR=$SDK/platforms/android-36/android.jar
OUT=build

rm -rf $OUT/classes $OUT/dex $OUT/apk && mkdir -p $OUT/classes $OUT/dex $OUT/apk $OUT/lib/armeabi-v7a

# 1. C core (clang). NDK 27's lowest target is API 21; the symbol check in
#    check-symbols.sh proves it still loads on Android 4.4.
$NDK/armv7a-linux-androideabi21-clang -shared -fPIC -O3 -mfpu=neon -Wall -Wextra \
    -fvisibility=hidden -o $OUT/lib/armeabi-v7a/libdelaycam.so jni/delaycam.c \
    -llog -ljnigraphics -Wl,--no-undefined -Wl,-z,max-page-size=4096 -Wl,--hash-style=both
$NDK/llvm-strip --strip-unneeded $OUT/lib/armeabi-v7a/libdelaycam.so

# 2. Java -> classes -> dex for Android 4.4 (API 19)
javac --release 8 -Xlint:-options -classpath "$JAR" -d $OUT/classes src/com/jubinganga/timeshiftmirror/*.java
$BT/d8 --min-api 19 --lib "$JAR" --output $OUT/dex $(find $OUT/classes -name '*.class')

# 3. Manifest -> base apk, then add classes.dex and the native library
$BT/aapt2 link -o $OUT/apk/base.apk -I "$JAR" --manifest AndroidManifest.xml \
    --min-sdk-version 19 --target-sdk-version 19 --version-code 1 --version-name 1.0
cp $OUT/dex/classes.dex $OUT/apk/classes.dex
mkdir -p $OUT/apk/lib/armeabi-v7a && cp $OUT/lib/armeabi-v7a/libdelaycam.so $OUT/apk/lib/armeabi-v7a/
( cd $OUT/apk && zip -q -X base.apk classes.dex lib/armeabi-v7a/libdelaycam.so )

# 4. Align + sign (v1 JAR signature is required for Android 4.4)
$BT/zipalign -f -p 4 $OUT/apk/base.apk $OUT/apk/aligned.apk
[ -f delaycam.keystore ] || keytool -genkeypair -keystore delaycam.keystore -alias delaycam \
    -storepass delaycam -keypass delaycam -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Delay Cam local build" >/dev/null 2>&1
$BT/apksigner sign --ks delaycam.keystore --ks-pass pass:delaycam --key-pass pass:delaycam \
    --ks-key-alias delaycam --min-sdk-version 19 --v1-signing-enabled true --v2-signing-enabled true \
    --out $OUT/delaycam.apk $OUT/apk/aligned.apk
$BT/apksigner verify --verbose $OUT/delaycam.apk | grep -E 'Verifies|v1|v2'
ls -l $OUT/delaycam.apk
