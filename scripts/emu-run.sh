#!/usr/bin/env bash
set -euo pipefail

# Fast Android 1024x600 car-screen emulator build + install + launch + optional screenshot.
# Usage:
#   ./scripts/emu-run.sh                   # Build & launch on running emulator (or boot visible window)
#   ./scripts/emu-run.sh --headless        # Boot headless (-no-window) if none running
#   ./scripts/emu-run.sh --snap [out.png]  # Also capture screenshot (implies --headless if booting)

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
ADB="${ADB:-$(command -v adb || echo "$SDK/platform-tools/adb")}"
EMULATOR="$SDK/emulator/emulator"
AVD="${BLOOD_AVD:-lifan320}"

HEADLESS=0
SNAP_OUT=""
while [ "$#" -gt 0 ]; do
    case "$1" in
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

"$ROOT/scripts/build-apk.sh" --fast

SERIAL="$("$ADB" devices | awk '/^emulator-[0-9]+[[:space:]]+device$/ { print $1; exit }')"
if [ -z "$SERIAL" ]; then
    if [ "$HEADLESS" = "1" ]; then
        echo "Starting headless emulator AVD '$AVD' (1024x600 android-25)..."
        "$EMULATOR" -avd "$AVD" -no-window -no-audio -gpu swiftshader_indirect -no-boot-anim >/tmp/blood-dash-emu.log 2>&1 &
    else
        echo "Starting visible emulator AVD '$AVD' (1024x600 android-25)..."
        "$EMULATOR" -avd "$AVD" -no-audio -no-boot-anim >/tmp/blood-dash-emu.log 2>&1 &
    fi
    "$ADB" wait-for-device
    SERIAL="$("$ADB" devices | awk '/^emulator-[0-9]+[[:space:]]+device$/ { print $1; exit }')"
    for _ in $(seq 1 60); do
        if [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
            break
        fi
        sleep 1
    done
fi

echo "Installing on $SERIAL..."
"$ADB" -s "$SERIAL" install -r -t "$ROOT/build/blood-dash.apk"
"$ADB" -s "$SERIAL" shell am force-stop org.blooddash.car
"$ADB" -s "$SERIAL" shell am start -n org.blooddash.car/.DashActivity

if [ -n "$SNAP_OUT" ]; then
    sleep 2
    "$ADB" -s "$SERIAL" exec-out screencap -p > "$SNAP_OUT"
    echo "Emulator snapshot: $SNAP_OUT"
fi
