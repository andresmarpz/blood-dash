#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUILD="$ROOT/build"
ANDROID_DIR="$ROOT/android"
ASSETS_DIR="$ROOT/assets"

# Parse optional flags:
#   --fast            Fast dev build: arm64-v8a only (lifan320 emulator) with -Os
#   --abi <abi>       Build only one ABI (arm64-v8a or armeabi-v7a)
#   --opt <flag>      Override optimization flag (-O3, -Os, -O2)
TARGET_ABIS=("arm64-v8a" "armeabi-v7a")
OPT_FLAG="-O3"
while [ "$#" -gt 0 ]; do
    case "$1" in
        --fast)
            TARGET_ABIS=("arm64-v8a")
            OPT_FLAG="-Os"
            shift
            ;;
        --abi)
            [ -n "${2:-}" ] || { echo "missing value for --abi" >&2; exit 1; }
            TARGET_ABIS=("$2")
            shift 2
            ;;
        --opt)
            case "${2:-}" in
                -O3|-Os|-O2) OPT_FLAG="$2" ;;
                *) echo "expected --opt -O3, -Os or -O2" >&2; exit 1 ;;
            esac
            shift 2
            ;;
        *)
            echo "unknown arg: $1" >&2
            exit 1
            ;;
    esac
done

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
# Prefer the tested NDK series, then fall back to the newest installed version.
latest_sdk_dir() {
    for dir in "$@"; do
        if [ -d "$dir" ]; then printf '%s\n' "$dir"; fi
    done | sort -V | tail -1
}

NDK="${ANDROID_NDK_HOME:-$(latest_sdk_dir "$SDK"/ndk/27.*)}"
if [ -z "$NDK" ]; then
    NDK="$(latest_sdk_dir "$SDK"/ndk/*)"
fi
BUILD_TOOLS="${ANDROID_BUILD_TOOLS:-$(latest_sdk_dir "$SDK"/build-tools/*)}"
if [ -z "$NDK" ] || [ -z "$BUILD_TOOLS" ]; then
    echo "Android NDK and Build Tools required under $SDK. See docs/build.md." >&2
    exit 1
fi
PLATFORM_JAR="${ANDROID_PLATFORM:-$SDK/platforms/android-25/android.jar}"

BLOOD="${BLOOD:-$(command -v blood || echo "$HOME/.blood/bin/blood")}"
WASM2C="${WASM2C:-$(command -v wasm2c || echo wasm2c)}"
WABT_PREFIX="$(dirname "$(dirname "$WASM2C")")"
WASM2C_DIR="${WASM2C_DIR:-$WABT_PREFIX/share/wabt/wasm2c}"
WASM_RT_INCLUDE="${WASM_RT_INCLUDE:-$WABT_PREFIX/include}"

if [ -z "${JAVA_HOME:-}" ] && command -v brew >/dev/null; then
    jdk="$(brew --prefix openjdk 2>/dev/null || true)"
    if [ -x "$jdk/bin/javac" ]; then
        export JAVA_HOME="$jdk"
    fi
fi
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
    JAVAC="$JAVA_HOME/bin/javac"
    KEYTOOL="$JAVA_HOME/bin/keytool"
    export PATH="$JAVA_HOME/bin:$PATH"
else
    JAVAC="$(command -v javac || true)"
    KEYTOOL="$(command -v keytool || true)"
fi

TOOLCHAIN="$(latest_sdk_dir "$NDK"/toolchains/llvm/prebuilt/*/bin)"
CC_ARM64="$TOOLCHAIN/aarch64-linux-android25-clang"
CC_ARMV7="$TOOLCHAIN/armv7a-linux-androideabi25-clang"
STRIP="$TOOLCHAIN/llvm-strip"

AAPT2="$BUILD_TOOLS/aapt2"
D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"

for tool in "$BLOOD" "$WASM2C" "$CC_ARM64" "$CC_ARMV7" "$STRIP" "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER" "$JAVAC" "$KEYTOOL"; do
    if [ ! -x "$tool" ]; then
        echo "missing tool: $tool" >&2
        exit 1
    fi
done
if [ ! -f "$PLATFORM_JAR" ]; then
    echo "missing android platform jar: $PLATFORM_JAR" >&2
    exit 1
fi

mkdir -p "$BUILD"

# 1. Compile Blood core to wasm32 and convert to C with wasm2c.
CORE_WASM="$BUILD/core.wasm"
NEW_WASM="$BUILD/core.wasm.new"
( cd "$ROOT" && "$BLOOD" build core.main --target wasm32-unknown-unknown --emit cdylib -o "$NEW_WASM" >/dev/null )
if [ ! -f "$CORE_WASM" ] || ! cmp -s "$NEW_WASM" "$CORE_WASM"; then
    mv "$NEW_WASM" "$CORE_WASM"
else
    rm -f "$NEW_WASM"
fi

if [ ! -f "$BUILD/core_wasm.c" ] || [ ! -f "$BUILD/core_wasm.h" ] || [ "$CORE_WASM" -nt "$BUILD/core_wasm.c" ]; then
    "$WASM2C" "$CORE_WASM" -n blood_dash -o "$BUILD/core_wasm.c"
fi

# 2. Compile the JNI native library for requested ABIs.
COMMON_FLAGS=(
    "$OPT_FLAG" -fPIC -DNDEBUG
    -DWASM_RT_USE_MMAP=0
    "-I$BUILD"
    "-I$ANDROID_DIR/jni"
    "-I$WASM_RT_INCLUDE"
    "-I$WASM2C_DIR"
)

build_abi() {
    abi="$1"
    cc="$2"
    objdir="$BUILD/obj/$abi/$OPT_FLAG"
    libdir="$BUILD/lib/$abi/$OPT_FLAG"
    mkdir -p "$objdir" "$libdir"

    for src in wasm-rt-impl wasm-rt-mem-impl; do
        obj="$objdir/$src.o"
        if [ ! -f "$obj" ] || [ "$WASM2C_DIR/$src.c" -nt "$obj" ] || [ "$WASM2C_DIR/wasm-rt-impl.h" -nt "$obj" ] || [ "$WASM2C_DIR/wasm-rt-mem-impl-helper.inc" -nt "$obj" ]; then
            "$cc" "${COMMON_FLAGS[@]}" -c "$WASM2C_DIR/$src.c" -o "$obj"
        fi
    done

    host_obj="$objdir/host.o"
    if [ ! -f "$host_obj" ] || [ "$ANDROID_DIR/jni/host.c" -nt "$host_obj" ] || [ "$BUILD/core_wasm.h" -nt "$host_obj" ]; then
        "$cc" "${COMMON_FLAGS[@]}" -c "$ANDROID_DIR/jni/host.c" -o "$host_obj"
    fi

    core_obj="$objdir/core_wasm.o"
    if [ ! -f "$core_obj" ] || [ "$BUILD/core_wasm.c" -nt "$core_obj" ] || [ "$BUILD/core_wasm.h" -nt "$core_obj" ]; then
        "$cc" "${COMMON_FLAGS[@]}" -c "$BUILD/core_wasm.c" -o "$core_obj"
    fi

    lib="$libdir/libblood_dash.so"
    if [ ! -f "$lib" ] || [ "$host_obj" -nt "$lib" ] || [ "$core_obj" -nt "$lib" ] || [ "$objdir/wasm-rt-impl.o" -nt "$lib" ] || [ "$objdir/wasm-rt-mem-impl.o" -nt "$lib" ]; then
        "$cc" -shared -o "$lib.unstripped" "$host_obj" "$core_obj" "$objdir/wasm-rt-impl.o" "$objdir/wasm-rt-mem-impl.o" -lGLESv2 -llog -lm
        "$STRIP" --strip-unneeded "$lib.unstripped" -o "$lib"
        rm -f "$lib.unstripped"
    fi
}

for abi in "${TARGET_ABIS[@]}"; do
    case "$abi" in
        arm64-v8a)   build_abi arm64-v8a "$CC_ARM64" ;;
        armeabi-v7a) build_abi armeabi-v7a "$CC_ARMV7" ;;
        *) echo "unsupported abi: $abi" >&2; exit 1 ;;
    esac
done

# 3. Compile and dex the Java activity.
CLASSES="$BUILD/classes"
DEX_DIR="$BUILD/dex"
JAVA_STAMP="$BUILD/.java-built"
JAVA_SRCS=()
while IFS= read -r src; do
    if [ -n "$src" ]; then
        JAVA_SRCS+=("$src")
    fi
done < <(find "$ANDROID_DIR/java" -name '*.java' | sort)
if [ "${#JAVA_SRCS[@]}" -eq 0 ]; then
    echo "no Java sources under $ANDROID_DIR/java" >&2
    exit 1
fi
NEED_JAVA=0
if [ ! -f "$JAVA_STAMP" ]; then
    NEED_JAVA=1
else
    for src in "${JAVA_SRCS[@]}"; do
        if [ "$src" -nt "$JAVA_STAMP" ]; then
            NEED_JAVA=1
            break
        fi
    done
fi
mkdir -p "$DEX_DIR"
if [ "$NEED_JAVA" = "1" ]; then
    rm -rf "$CLASSES"
    mkdir -p "$CLASSES"
    "$JAVAC" -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
        -bootclasspath "$PLATFORM_JAR" -classpath "$PLATFORM_JAR" \
        -d "$CLASSES" "${JAVA_SRCS[@]}"
    touch "$JAVA_STAMP"
fi
if [ ! -f "$DEX_DIR/classes.dex" ] || [ "$JAVA_STAMP" -nt "$DEX_DIR/classes.dex" ]; then
    rm -f "$DEX_DIR/classes.dex"
    "$D8" --lib "$PLATFORM_JAR" --min-api 25 --output "$DEX_DIR" \
        "$CLASSES"/org/blooddash/car/*.class
fi

# 4. Package, align and sign the APK.
KEYSTORE="$BUILD/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
    "$KEYTOOL" -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Vuelta Debug,O=Vuelta,C=US" >/dev/null 2>&1
fi

FINAL_APK="$BUILD/vuelta.apk"
BASE_APK="$BUILD/base.apk"
"$AAPT2" compile --dir "$ANDROID_DIR/res" -o "$BUILD/resources.zip"
"$AAPT2" link -o "$BASE_APK" "$BUILD/resources.zip" \
    --manifest "$ANDROID_DIR/AndroidManifest.xml" \
    -I "$PLATFORM_JAR" \
    --min-sdk-version 25 --target-sdk-version 25

STAGE="$BUILD/apk-stage"
rm -rf "$STAGE"
mkdir -p "$STAGE"
cp "$DEX_DIR/classes.dex" "$STAGE/classes.dex"
for abi in "${TARGET_ABIS[@]}"; do
    mkdir -p "$STAGE/lib/$abi"
    cp "$BUILD/lib/$abi/$OPT_FLAG/libblood_dash.so" "$STAGE/lib/$abi/"
done
if [ -d "$ASSETS_DIR" ]; then
    cp -R "$ASSETS_DIR" "$STAGE/assets"
fi

UNSIGNED="$BUILD/vuelta-unsigned.apk"
ALIGNED="$BUILD/vuelta-aligned.apk"
cp "$BASE_APK" "$UNSIGNED"
( cd "$STAGE" && zip -q -r -X "$UNSIGNED" . )
"$ZIPALIGN" -f -p 4 "$UNSIGNED" "$ALIGNED"
"$APKSIGNER" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey \
    --v1-signing-enabled true --v2-signing-enabled true \
    --out "$FINAL_APK" "$ALIGNED"

ls -lh "$FINAL_APK"
echo "APK: $FINAL_APK"
