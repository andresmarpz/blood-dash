#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="$ROOT/build/blood-dash.apk"
COMPONENT="org.blooddash.car/.DashActivity"

SERIAL="${ANDROID_SERIAL:-}"
SET_HOME=0
BUILD=1

usage() {
    cat <<EOF
Usage: $(basename "$0") [-s SERIAL] [--set-home] [--no-build]

Builds, installs and launches blood-dash on a connected head unit.

Options:
  -s SERIAL     Target a specific adb device (default: $ANDROID_SERIAL or the only device).
  --set-home    Set Blood Dash as the default Home launcher.
  --no-build    Skip scripts/build-apk.sh and install the existing APK.
  -h, --help    Show this help.
EOF
}

die() {
    echo "error: $*" >&2
    exit 1
}

while [ $# -gt 0 ]; do
    case "$1" in
        -s)
            [ $# -ge 2 ] || die "-s requires a serial"
            SERIAL="$2"
            shift 2
            ;;
        --set-home)
            SET_HOME=1
            shift
            ;;
        --no-build)
            BUILD=0
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            usage >&2
            die "unknown option: $1"
            ;;
    esac
done

command -v adb >/dev/null 2>&1 || die "adb not found on PATH"

ADB=(adb)
if [ -n "$SERIAL" ]; then
    ADB+=(-s "$SERIAL")
fi

if ! "${ADB[@]}" get-state 2>/dev/null | tr -d '\r' | grep -qx device; then
    die "no adb device in 'device' state${SERIAL:+ for serial $SERIAL}"
fi

if [ "$BUILD" = 1 ]; then
    "$ROOT/scripts/build-apk.sh"
fi

[ -f "$APK" ] || die "missing $APK (run without --no-build to build it)"

"${ADB[@]}" install -r "$APK"
"${ADB[@]}" shell am start -n "$COMPONENT"
echo "Installed and launched $COMPONENT"

if [ "$SET_HOME" = 1 ]; then
    if output=$("${ADB[@]}" shell cmd package set-home-activity "$COMPONENT" 2>&1); then
        echo "Default Home launcher set to $COMPONENT"
    else
        echo "cmd package set-home-activity failed: $output" >&2
        echo "Trying Android 7.1 fallback: pm set-home-activity" >&2
        if output=$("${ADB[@]}" shell pm set-home-activity "$COMPONENT" 2>&1); then
            echo "Default Home launcher set to $COMPONENT"
        else
            echo "pm set-home-activity failed: $output" >&2
            echo "warning: could not set default Home; choose Blood Dash under Settings > Home" >&2
        fi
    fi
fi
