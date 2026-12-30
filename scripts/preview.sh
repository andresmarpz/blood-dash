#!/usr/bin/env bash
set -euo pipefail

# Fast native macOS 1024x600 preview runner for blood-dash.
# Usage:
#   ./scripts/preview.sh               # Open interactive 1024x600 macOS Metal window
#   ./scripts/preview.sh --snap [out]  # Render offscreen headless PNG (default build/preview.png)

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BLOOD="${BLOOD:-$(command -v blood || echo "$HOME/.blood/bin/blood")}"
BIN="$ROOT/build/preview"
mkdir -p "$ROOT/build"

( cd "$ROOT" && "$BLOOD" build preview.main -o "$BIN" )

if [ "${1:-}" = "--snap" ]; then
    OUT="${2:-$ROOT/build/preview.png}"
    "$BIN" --headless-render "$OUT" --frames 4
    echo "Snapshot: $OUT"
else
    exec "$BIN" "$@"
fi
