#!/usr/bin/env bash
# Builds Betaflight SITL (the flight controller firmware as a Linux program) for the QuadroFleet simulator.
# Run inside WSL Ubuntu:   bash betaflight/setup-sitl.sh [betaflight-version]
# Installs to ~/quadrofleet-sitl. Default version: 2026.12.1 (the version the simulator was tested with).
set -euo pipefail

VERSION="${1:-2026.12.1}"
DEST="$HOME/quadrofleet-sitl"
SRC="$HOME/betaflight-$VERSION"

echo "== Betaflight SITL $VERSION =="
missing=()
for tool in git make gcc python3; do
    command -v "$tool" >/dev/null 2>&1 || missing+=("$tool")
done
if ! command -v websockify >/dev/null 2>&1; then missing+=("websockify"); fi
if [ ${#missing[@]} -gt 0 ]; then
    echo "Installing: ${missing[*]} (asks for your Linux password)"
    sudo apt-get update
    sudo apt-get install -y build-essential git python3 websockify
fi

if [ ! -d "$SRC/.git" ]; then
    echo "Downloading Betaflight $VERSION source..."
    git clone --depth 1 --branch "$VERSION" https://github.com/betaflight/betaflight.git "$SRC"
fi

echo "Building (takes under a minute)..."
make -C "$SRC" TARGET=SITL -j"$(nproc)" > "$SRC/sitl-build.log" 2>&1 || {
    echo "Build failed. Last lines of $SRC/sitl-build.log:"
    tail -20 "$SRC/sitl-build.log"
    exit 1
}
EXE=$(ls -t "$SRC"/obj/betaflight_*_SITL 2>/dev/null | head -1)
if [ -z "$EXE" ]; then
    echo "Build finished but no betaflight_*_SITL program was found in $SRC/obj"
    exit 1
fi
mkdir -p "$DEST"
cp "$EXE" "$DEST/betaflight_SITL"
echo "$VERSION" > "$DEST/version.txt"
echo
echo "Done: $DEST/betaflight_SITL ($VERSION)"
echo "Next: run-betaflight.bat in the quadrofleet-pilot folder (on Windows), or bash betaflight/run-sitl.sh here."
