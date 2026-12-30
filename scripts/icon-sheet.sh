#!/usr/bin/env bash
set -euo pipefail

# Render or verify the full vector icon sprite sheet (63 Graphite + Core icons).
# Usage:
#   ./scripts/icon-sheet.sh [out.png]       # Render sprite sheet PNG (default build/icon-sheet.png)
#   ./scripts/icon-sheet.sh --update-golden # Update tests/golden/icon-sheet.png
#   ./scripts/icon-sheet.sh --verify        # Render and diff pixels against tests/golden/icon-sheet.png

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BLOOD="${BLOOD:-$(command -v blood || echo "$HOME/.blood/bin/blood")}"
BIN="$ROOT/build/icon-sheet"
GOLDEN="$ROOT/tests/golden/icon-sheet.png"
mkdir -p "$ROOT/build" "$ROOT/tests/golden"

MODE="render"
OUT="$ROOT/build/icon-sheet.png"
case "${1:-}" in
    --update-golden)
        MODE="update"
        OUT="$GOLDEN"
        ;;
    --verify)
        MODE="verify"
        OUT="$ROOT/build/icon-sheet-verify.png"
        ;;
    "")
        ;;
    *)
        OUT="$1"
        ;;
esac

( cd "$ROOT" && "$BLOOD" build icon_sheet.main -o "$BIN" )
"$BIN" --headless-render "$OUT" --frames 2

if [ "$MODE" = "update" ]; then
    echo "Updated golden sprite sheet: $GOLDEN"
elif [ "$MODE" = "verify" ]; then
    if [ ! -f "$GOLDEN" ]; then
        echo "Missing golden file: $GOLDEN (run ./scripts/icon-sheet.sh --update-golden)" >&2
        exit 1
    fi
    if cmp -s "$GOLDEN" "$OUT"; then
        echo "PASS: icon sprite sheet matches golden byte-for-byte ($GOLDEN)"
    else
        echo "FAIL: icon sprite sheet differs from golden ($GOLDEN vs $OUT)" >&2
        exit 1
    fi
else
    echo "Icon sprite sheet: $OUT"
fi
