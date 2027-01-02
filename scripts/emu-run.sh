#!/usr/bin/env bash
set -euo pipefail

# Fast Android car-screen emulator build + install + launch + optional screenshot.
# Defaults to 2x HiDPI (2048x1200 @ 320 dpi, exact 2x Retina of 1024x600) so the macOS
# emulator window renders razor-sharp 1:1 on Retina displays; pass --1x for native
# 1024x600 @ 160 dpi car hardware pixels.
#
# Usage:
#   ./scripts/emu-run.sh                   # Build & launch 2x Retina (2048x1200) emulator
#   ./scripts/emu-run.sh --1x              # Launch exact 1x car hardware pixels (1024x600)
#   ./scripts/emu-run.sh --headless        # Boot headless (-no-window) if none running
#   ./scripts/emu-run.sh --snap [out.png]  # Also capture screenshot (implies --headless if booting)

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
ADB="${ADB:-$(command -v adb || echo "$SDK/platform-tools/adb")}"
EMULATOR="$SDK/emulator/emulator"
AVD="${BLOOD_AVD:-lifan320_hidpi}"

HEADLESS=0
SNAP_OUT=""
USE_1X=0
while [ "$#" -gt 0 ]; do
    case "$1" in
        --1x)
            USE_1X=1
            AVD="lifan320"
            shift
            ;;
        --hidpi)
            USE_1X=0
            AVD="lifan320_hidpi"
            shift
            ;;
        --headless)
            HEADLESS=1
            shift
            ;;
        --snap)
            HEADLESS=1
            if [ "$#" -ge 2 ] && [[ "$2" != --* ]]; then
                SNAP_OUT="$2"
                shift 2
            else
                SNAP_OUT="$ROOT/build/emu.png"
                shift
            fi
            ;;
        *)
            echo "unknown arg: $1" >&2
            exit 1
            ;;
    esac
done

ensure_hidpi_avd() {
    local avd_dir="$HOME/.android/avd/${AVD}.avd"
    local avd_ini="$HOME/.android/avd/${AVD}.ini"
    if [ -d "$avd_dir" ] && [ -f "$avd_ini" ]; then
        return 0
    fi
    if [ ! -d "$HOME/.android/avd/lifan320.avd" ]; then
        echo "Base AVD 'lifan320' not found. Create it first." >&2
        exit 1
    fi
    echo "Creating 2x HiDPI AVD '$AVD' (2048x1200 @ 320 dpi, exact 2x Retina of 1024x600)..."
    mkdir -p "$avd_dir"
    cp "$HOME/.android/avd/lifan320.avd/config.ini" "$avd_dir/config.ini"
    cat > "$avd_ini" <<EOF
avd.ini.encoding=UTF-8
path=$avd_dir
path.rel=avd/${AVD}.avd
target=android-25
EOF
    sed -i.bak \
        -e 's/^hw\.lcd\.width = .*/hw.lcd.width = 2048/' \
        -e 's/^hw\.lcd\.height = .*/hw.lcd.height = 1200/' \
        -e 's/^hw\.lcd\.density = .*/hw.lcd.density = 320/' \
        -e 's/^skin\.name = .*/skin.name = 2048x1200/' \
        -e 's/^vm\.heapSize = .*/vm.heapSize = 128M/' \
        -e 's/^fastboot\.forceFastBoot = .*/fastboot.forceFastBoot = no/' \
        "$avd_dir/config.ini"
    rm -f "$avd_dir/config.ini.bak"
}

if [ "$USE_1X" = "0" ] && [ "$AVD" = "lifan320_hidpi" ]; then
    ensure_hidpi_avd
fi

"$ROOT/scripts/build-apk.sh" --fast

# Only deploy to the requested virtual device, even if other emulators or a
# physical head unit are connected.
find_avd_serial() {
    local serial name
    while read -r serial; do
        name="$("$ADB" -s "$serial" emu avd name 2>/dev/null | tr -d '\r' | head -1)" || continue
        if [ "$name" = "$AVD" ]; then
            echo "$serial"
            return
        fi
    done < <("$ADB" devices | awk '/^emulator-[0-9]+[[:space:]]+device$/ {print $1}')
}

SERIAL="$(find_avd_serial)"
if [ -z "$SERIAL" ]; then
    echo "Starting emulator '$AVD'..."
    args=(-avd "$AVD" -no-audio -gpu swiftshader_indirect -no-boot-anim -no-snapshot-load)
    if [ "$HEADLESS" = "1" ]; then args+=(-no-window); fi
    "$EMULATOR" "${args[@]}" >"$ROOT/build/emulator.log" 2>&1 &
fi
for _ in $(seq 1 120); do
    if [ -z "$SERIAL" ]; then SERIAL="$(find_avd_serial)"; fi
    if [ -n "$SERIAL" ] && [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
        break
    fi
    sleep 1
done
if [ -z "$SERIAL" ] || [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" != "1" ]; then
    echo "AVD '$AVD' did not finish booting. Check build/emulator.log." >&2
    exit 1
fi

echo "Installing on $SERIAL..."
"$ADB" -s "$SERIAL" install -r -t "$ROOT/build/vuelta.apk"
"$ADB" -s "$SERIAL" shell am force-stop org.blooddash.car
"$ADB" -s "$SERIAL" shell am start -n org.blooddash.car/.DashActivity

if [ -n "$SNAP_OUT" ]; then
    sleep 2
    "$ADB" -s "$SERIAL" exec-out screencap -p > "$SNAP_OUT"
    echo "Emulator snapshot: $SNAP_OUT"
fi
