#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUILD="$ROOT/build"

SERIAL="${ANDROID_SERIAL:-}"
MODE=""

usage() {
    cat <<EOF
Usage: $(basename "$0") [--smarttube | --youtube | --newpipe] [-s SERIAL]

Sets up a video app on a connected head unit.

Options:
  --smarttube   Download and install the latest stable SmartTube APK.
  --youtube     Re-enable stock YouTube and minimal GMS; disable Play Store.
  --newpipe     Download and install the latest NewPipe release APK.
  -s SERIAL     Target a specific adb device (default: $ANDROID_SERIAL or the only device).
  -h, --help    Show this help.
EOF
}

die() {
    echo "error: $*" >&2
    exit 1
}

set_mode() {
    local next="$1"
    if [ -n "$MODE" ] && [ "$MODE" != "$next" ]; then
        die "choose only one of --smarttube, --youtube or --newpipe"
    fi
    MODE="$next"
}

while [ $# -gt 0 ]; do
    case "$1" in
        --smarttube)
            set_mode smarttube
            shift
            ;;
        --youtube)
            set_mode youtube
            shift
            ;;
        --newpipe)
            set_mode newpipe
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

[ -n "$MODE" ] || {
    usage >&2
    die "choose one of --smarttube, --youtube or --newpipe"
}

command -v adb >/dev/null 2>&1 || die "adb not found on PATH"

ADB=(adb)
if [ -n "$SERIAL" ]; then
    ADB+=(-s "$SERIAL")
fi

if ! "${ADB[@]}" get-state 2>/dev/null | tr -d '\r' | grep -qx device; then
    die "no adb device in 'device' state${SERIAL:+ for serial $SERIAL}"
fi

package_installed() {
    local pkg="$1"
    "${ADB[@]}" shell pm list packages 2>/dev/null | tr -d '\r' | grep -Fxq "package:$pkg"
}

package_disabled() {
    local pkg="$1"
    "${ADB[@]}" shell pm list packages -d 2>/dev/null | tr -d '\r' | grep -Fxq "package:$pkg"
}

enable_package() {
    local pkg="$1"
    if ! package_installed "$pkg"; then
        echo "skip (not installed): $pkg"
        return 0
    fi
    "${ADB[@]}" shell pm enable "$pkg" >/dev/null
    echo "enabled: $pkg"
}

disable_package() {
    local pkg="$1"
    if ! package_installed "$pkg"; then
        echo "skip (not installed): $pkg"
        return 0
    fi
    if package_disabled "$pkg"; then
        echo "already disabled: $pkg"
        return 0
    fi
    "${ADB[@]}" shell pm disable-user --user 0 "$pkg" >/dev/null
    echo "disabled: $pkg"
}

setup_youtube() {
    local pkg
    for pkg in \
        com.google.android.youtube \
        com.google.android.gms \
        com.google.android.gsf \
        com.google.android.gsf.login
    do
        enable_package "$pkg"
    done
    disable_package com.android.vending
    echo "YouTube configured; Play Store kept disabled"
}

fetch_apk_url() {
    local repo="$1"
    local kind="$2"
    local api="https://api.github.com/repos/$repo/releases/latest"
    local json urls stable abi_list abi chosen match

    command -v curl >/dev/null 2>&1 || die "curl not found on PATH"

    local headers=(-H "Accept: application/vnd.github+json" -H "X-GitHub-Api-Version: 2022-11-28")
    if [ -n "${GITHUB_TOKEN:-}" ]; then
        headers+=(-H "Authorization: Bearer $GITHUB_TOKEN")
    fi

    json=$(curl -fsSL --retry 3 --retry-delay 2 --connect-timeout 15 "${headers[@]}" "$api") \
        || die "failed to fetch release metadata for $repo"

    urls=$(printf '%s\n' "$json" \
        | grep -oE '"browser_download_url"[[:space:]]*:[[:space:]]*"[^"]+\.apk"' \
        | sed -E 's/.*"([^"]+)"/\1/')
    [ -n "$urls" ] || die "no APK asset found in latest release of $repo"

    chosen=""
    if [ "$kind" = smarttube ]; then
        stable=$(printf '%s\n' "$urls" | grep -i 'stable' || true)
        if [ -n "$stable" ]; then
            urls="$stable"
        fi
        abi_list=$("${ADB[@]}" shell getprop ro.product.cpu.abilist 2>/dev/null | tr -d '\r' || true)
        if [ -z "$abi_list" ]; then
            abi_list=$("${ADB[@]}" shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r' || true)
        fi
        for abi in arm64-v8a armeabi-v7a x86_64 x86; do
            case ",$abi_list," in
                *",$abi,"*) ;;
                *) continue ;;
            esac
            match=$(printf '%s\n' "$urls" | grep -i "/[^/]*_${abi}\.apk\$" | head -n 1 || true)
            if [ -n "$match" ]; then
                chosen="$match"
                break
            fi
        done
        if [ -z "$chosen" ]; then
            chosen=$(printf '%s\n' "$urls" | grep -i 'universal' | head -n 1 || true)
        fi
        if [ -z "$chosen" ]; then
            chosen=$(printf '%s\n' "$urls" | head -n 1)
        fi
    else
        chosen=$(printf '%s\n' "$urls" | grep -vi 'apksigner' | head -n 1 || true)
        if [ -z "$chosen" ]; then
            chosen=$(printf '%s\n' "$urls" | head -n 1)
        fi
    fi

    [ -n "$chosen" ] || die "could not select APK asset for $repo"
    printf '%s\n' "$chosen"
}

download_apk() {
    local url="$1"
    local dest="$2"
    local tmp="$dest.part"
    local magic

    mkdir -p "$BUILD"
    rm -f "$tmp"
    echo "Downloading: $url"
    if ! curl -fsSL --retry 3 --retry-delay 2 --connect-timeout 15 -o "$tmp" "$url"; then
        rm -f "$tmp"
        die "download failed: $url"
    fi
    if [ ! -s "$tmp" ]; then
        rm -f "$tmp"
        die "downloaded file is empty: $url"
    fi
    magic=$(head -c 2 "$tmp" || true)
    if [ "$magic" != "PK" ]; then
        rm -f "$tmp"
        die "downloaded file is not a ZIP/APK: $url"
    fi
    mv "$tmp" "$dest"
    echo "Saved: $dest"
}

install_apk() {
    local apk="$1"
    "${ADB[@]}" install -r "$apk"
    echo "Installed: $apk"
}

install_smarttube() {
    local url
    url=$(fetch_apk_url "yuliskov/SmartTube" smarttube)
    download_apk "$url" "$BUILD/smarttube.apk"
    install_apk "$BUILD/smarttube.apk"
}

install_newpipe() {
    local url
    url=$(fetch_apk_url "TeamNewPipe/NewPipe" newpipe)
    download_apk "$url" "$BUILD/newpipe.apk"
    install_apk "$BUILD/newpipe.apk"
}

case "$MODE" in
    youtube)
        setup_youtube
        ;;
    smarttube)
        install_smarttube
        ;;
    newpipe)
        install_newpipe
        ;;
esac
