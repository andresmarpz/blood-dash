#!/usr/bin/env bash
set -euo pipefail

SERIAL="${ANDROID_SERIAL:-}"
MODE="enable"
SIZE_MB=512

usage() {
    cat <<EOF
Usage: $(basename "$0") [--enable | --disable | --status] [--size-mb 512] [-s SERIAL]

Configures compressed ZRAM swap on /dev/block/zram0 over root adb.
Defaults to --enable with a 512 MB device.

Options:
  --enable         Enable ZRAM swap and set vm.swappiness=60.
  --disable        Disable ZRAM swap and reset its disksize to 0.
  --status         Show /dev/block/zram0, swap and swappiness state.
  --size-mb MB     ZRAM size in MB for --enable (default: 512).
  -s SERIAL        Target a specific adb device (default: $ANDROID_SERIAL or the only device).
  -h, --help       Show this help.
EOF
}

die() {
    echo "error: $*" >&2
    exit 1
}

while [ $# -gt 0 ]; do
    case "$1" in
        --enable)
            MODE="enable"
            shift
            ;;
        --disable)
            MODE="disable"
            shift
            ;;
        --status)
            MODE="status"
            shift
            ;;
        --size-mb)
            [ $# -ge 2 ] || die "--size-mb requires a value"
            SIZE_MB="$2"
            shift 2
            ;;
        --size-mb=*)
            SIZE_MB="${1#--size-mb=}"
            shift
            ;;
        -s)
            [ $# -ge 2 ] || die "-s requires a serial"
            SERIAL="$2"
            shift 2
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

case "$SIZE_MB" in
    ''|*[!0-9]*)
        die "--size-mb must be a positive integer"
        ;;
esac
SIZE_MB=$((10#$SIZE_MB))
[ "$SIZE_MB" -gt 0 ] || die "--size-mb must be a positive integer"
DESIRED_BYTES=$((SIZE_MB * 1024 * 1024))

command -v adb >/dev/null 2>&1 || die "adb not found on PATH"

ADB=(adb)
if [ -n "$SERIAL" ]; then
    ADB+=(-s "$SERIAL")
fi

if ! "${ADB[@]}" get-state 2>/dev/null | tr -d '\r' | grep -qx device; then
    die "no adb device in 'device' state${SERIAL:+ for serial $SERIAL}"
fi

device_shell() {
    "${ADB[@]}" shell "$1" | tr -d '\r'
}

ensure_root() {
    local uid
    uid=$("${ADB[@]}" shell id -u 2>/dev/null | tr -d '\r\n' || true)
    if [ "$uid" != 0 ]; then
        echo "Requesting root adb (adb root)..." >&2
        "${ADB[@]}" root >/dev/null 2>&1 || true
        "${ADB[@]}" wait-for-device
        uid=$("${ADB[@]}" shell id -u 2>/dev/null | tr -d '\r\n' || true)
    fi
    [ "$uid" = 0 ] || die "root adb required; run 'adb root' on a rootable build and retry"
}

check_zram_device() {
    local exists
    exists=$(device_shell 'if [ -e /dev/block/zram0 ]; then echo yes; else echo no; fi')
    [ "$exists" = yes ] || die "/dev/block/zram0 not found on device"
}

show_status() {
    local exists disksize swappiness swaps active
    exists=$(device_shell 'if [ -e /dev/block/zram0 ]; then echo yes; else echo no; fi')
    echo "/dev/block/zram0: $exists"

    disksize=$("${ADB[@]}" shell 'cat /sys/block/zram0/disksize 2>/dev/null || echo unknown' | tr -d '\r')
    swappiness=$("${ADB[@]}" shell 'cat /proc/sys/vm/swappiness 2>/dev/null || echo unknown' | tr -d '\r')
    swaps=$("${ADB[@]}" shell 'cat /proc/swaps 2>/dev/null' | tr -d '\r')

    echo "disksize: $disksize bytes"
    echo "vm.swappiness: $swappiness"
    if printf '%s\n' "$swaps" | grep -q '^/dev/block/zram0 '; then
        active=yes
    else
        active=no
    fi
    echo "zram0 swap active: $active"
    printf '%s\n' "$swaps"
}

enable_zram() {
    check_zram_device
    ensure_root

    local script output
    script="set -e
DEV=/dev/block/zram0
SYS=/sys/block/zram0
DESIRED=$DESIRED_BYTES
if [ ! -e \"\$DEV\" ]; then
    echo \"missing \$DEV\" >&2
    exit 1
fi
active=0
if grep -q \"^\$DEV \" /proc/swaps; then
    active=1
fi
cur=\$(cat \"\$SYS/disksize\" 2>/dev/null || echo 0)
if [ \"\$active\" = 1 ] && [ \"\$cur\" = \"\$DESIRED\" ]; then
    echo 60 > /proc/sys/vm/swappiness
    echo \"zram0 swap already enabled: \$DESIRED bytes\"
    exit 0
fi
if [ \"\$active\" = 1 ]; then
    swapoff \"\$DEV\"
fi
if [ \"\$cur\" != \"\$DESIRED\" ]; then
    if [ -e \"\$SYS/reset\" ]; then
        echo 1 > \"\$SYS/reset\" 2>/dev/null || true
    else
        echo 0 > \"\$SYS/disksize\" 2>/dev/null || true
    fi
    cur=\$(cat \"\$SYS/disksize\" 2>/dev/null || echo 0)
    if [ \"\$cur\" != 0 ] && [ \"\$cur\" != \"\$DESIRED\" ]; then
        echo \"cannot reset zram0 (disksize=\$cur); reboot and retry\" >&2
        exit 1
    fi
    if [ \"\$cur\" != \"\$DESIRED\" ]; then
        echo \"\$DESIRED\" > \"\$SYS/disksize\"
    fi
fi
mkswap \"\$DEV\" >/dev/null
swapon \"\$DEV\"
echo 60 > /proc/sys/vm/swappiness
echo \"zram0 swap enabled: \$DESIRED bytes\""

    if ! output=$("${ADB[@]}" shell "$script" 2>&1); then
        printf '%s\n' "$output" >&2
        die "failed to enable zram swap"
    fi
    printf '%s\n' "$output" | tr -d '\r'
}

disable_zram() {
    check_zram_device
    ensure_root

    local script output
    script="set -e
DEV=/dev/block/zram0
SYS=/sys/block/zram0
if [ ! -e \"\$DEV\" ]; then
    echo \"missing \$DEV\" >&2
    exit 1
fi
if grep -q \"^\$DEV \" /proc/swaps; then
    swapoff \"\$DEV\"
fi
if [ -e \"\$SYS/reset\" ]; then
    echo 1 > \"\$SYS/reset\" 2>/dev/null || true
fi
cur=\$(cat \"\$SYS/disksize\" 2>/dev/null || echo 0)
if [ \"\$cur\" != 0 ]; then
    echo 0 > \"\$SYS/disksize\" 2>/dev/null || true
fi
cur=\$(cat \"\$SYS/disksize\" 2>/dev/null || echo 0)
if [ \"\$cur\" != 0 ]; then
    echo \"warning: zram0 disksize is still \$cur\" >&2
    exit 1
fi
echo \"zram0 swap disabled: disksize=0\""

    if ! output=$("${ADB[@]}" shell "$script" 2>&1); then
        printf '%s\n' "$output" >&2
        die "failed to disable zram swap"
    fi
    printf '%s\n' "$output" | tr -d '\r'
}

case "$MODE" in
    status)
        show_status
        ;;
    enable)
        enable_zram
        ;;
    disable)
        disable_zram
        ;;
esac
