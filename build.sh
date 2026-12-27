#!/usr/bin/env bash
# Builds Timeshift Mirror with the plain SDK/NDK tools (no Gradle). Run from anywhere.
#
#   ./build.sh [legacy|modern|all]        (default: all)
#
#   legacy  Android 4.4+ (API 19+), targets API 19, 32-bit ARM only.
#           Exactly the old-device build. Android 14+ refuses to install it
#           unless you pass `adb install --bypass-low-target-sdk-block`.
#   modern  Android 5.0+ (API 21+), targets API 36, arm64-v8a + armeabi-v7a + x86_64,
#           16 KB page-size aligned native libs. Installs normally on current phones.
#
# Output: build/timeshiftmirror-<variant>.apk   (intermediates in build/<variant>/)
set -euo pipefail
cd "$(dirname "$0")"

VARIANT=${1:-all}

SDK=${ANDROID_SDK_ROOT:-/var/home/blopa/Android/Sdk}
BT=$SDK/build-tools/37.0.0
NDK=$SDK/ndk/27.1.12297006/toolchains/llvm/prebuilt/linux-x86_64/bin
JAR=$SDK/platforms/android-36/android.jar

# Settings that differ per variant.
configure() {
    case "$1" in
    legacy)
        MIN_SDK=19; TARGET_SDK=19
        ABIS="armeabi-v7a"
        PAGE_KB=4        # ELF segment alignment / zipalign page size
        ;;
    modern)
        MIN_SDK=21; TARGET_SDK=36
        ABIS="arm64-v8a armeabi-v7a x86_64"
        PAGE_KB=16       # required for apps targeting API 35+ on 16 KB-page devices
        ;;
    *)
        echo "unknown variant '$1' (use legacy, modern or all)" >&2
        exit 1
        ;;
    esac
}

build() {
    local variant=$1
    configure "$variant"
    local OUT=build/$variant
    local APK=build/timeshiftmirror-$variant.apk

    echo "==> $variant: API $MIN_SDK-$TARGET_SDK, ABIs: $ABIS"
    rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/apk"

    # 1. C core (clang), one library per ABI. NDK 27's lowest target is API 21;
    #    the library only uses libc/liblog/libjnigraphics, so it still loads on
    #    Android 4.4. NEON is baseline on arm64/x86_64 and opt-in on 32-bit ARM.
    local abi triple extra
    for abi in $ABIS; do
        case $abi in
            armeabi-v7a) triple=armv7a-linux-androideabi21; extra="-mfpu=neon" ;;
            arm64-v8a)   triple=aarch64-linux-android21;    extra="" ;;
            x86_64)      triple=x86_64-linux-android21;     extra="" ;;
        esac
        mkdir -p "$OUT/lib/$abi"
        "$NDK/$triple-clang" -shared -fPIC -O3 $extra -Wall -Wextra \
            -fvisibility=hidden -o "$OUT/lib/$abi/libtimeshiftmirror.so" jni/timeshiftmirror.c \
            -llog -ljnigraphics -Wl,--no-undefined -Wl,-z,max-page-size=$((PAGE_KB * 1024)) -Wl,--hash-style=both
        "$NDK/llvm-strip" --strip-unneeded "$OUT/lib/$abi/libtimeshiftmirror.so"
    done

    # 2. Java -> classes -> dex (same sources for every variant)
    javac --release 8 -Xlint:-options -classpath "$JAR" -d "$OUT/classes" src/com/jubinganga/timeshiftmirror/*.java
    "$BT/d8" --min-api "$MIN_SDK" --lib "$JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

    # 3. Manifest + launcher icon (res/) + assets (the Rubik display font) -> base apk,
    #    then add classes.dex and the native libraries
    "$BT/aapt2" compile --dir res -o "$OUT/res.zip"
    "$BT/aapt2" link -o "$OUT/apk/base.apk" -I "$JAR" --manifest AndroidManifest.xml -A assets "$OUT/res.zip" \
        --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" --version-code 1 --version-name 1.0
    cp "$OUT/dex/classes.dex" "$OUT/apk/classes.dex"
    mkdir -p "$OUT/apk/lib" && cp -r "$OUT"/lib/* "$OUT/apk/lib/"
    ( cd "$OUT/apk" && zip -q -X -D -r base.apk classes.dex lib )

    # 4. Align + sign (v1 JAR signature is required below API 24, so keep it on)
    "$BT/zipalign" -f -P $PAGE_KB 4 "$OUT/apk/base.apk" "$OUT/apk/aligned.apk"
    [ -f delaycam.keystore ] || keytool -genkeypair -keystore delaycam.keystore -alias delaycam \
        -storepass delaycam -keypass delaycam -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Timeshift Mirror local build" >/dev/null 2>&1
    "$BT/apksigner" sign --ks delaycam.keystore --ks-pass pass:delaycam --key-pass pass:delaycam \
        --ks-key-alias delaycam --min-sdk-version "$MIN_SDK" --v1-signing-enabled true --v2-signing-enabled true \
        --out "$APK" "$OUT/apk/aligned.apk"
    "$BT/apksigner" verify --verbose "$APK" 2>/dev/null | grep -E 'Verifies|v1|v2' || true
    ls -l "$APK"
}

if [ "$VARIANT" = all ]; then
    build legacy
    build modern
else
    build "$VARIANT"
fi
