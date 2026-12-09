#!/usr/bin/env bash
# Runs Betaflight SITL for the QuadroFleet simulator. Run inside WSL from the quadrofleet-pilot folder:
#   bash betaflight/run-sitl.sh            start (applies betaflight/my-quad-diff.txt if it is new or changed)
#   bash betaflight/run-sitl.sh --reset    forget Configurator changes and reapply the config from scratch
# Ctrl+C stops it. A reboot from the Configurator restarts it automatically.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST="$HOME/quadrofleet-sitl"
EXE="$DEST/betaflight_SITL"
DIFF="$HERE/my-quad-diff.txt"

if [ ! -x "$EXE" ]; then
    echo "Betaflight SITL is not built yet. Run:  bash betaflight/setup-sitl.sh"
    exit 1
fi
cd "$DEST"

# Where the simulator (on Windows) listens for motor packets
MODE=$(wslinfo --networking-mode 2>/dev/null || echo nat)
if [ -n "${QF_SIM_IP:-}" ]; then
    SIM_IP=$QF_SIM_IP
elif [ "$MODE" = "mirrored" ]; then
    SIM_IP=127.0.0.1
else
    SIM_IP=$(ip route show default 2>/dev/null | awk '{print $3; exit}')
    SIM_IP=${SIM_IP:-127.0.0.1}
fi

# Build the config: your quad's diff (if any) + what the simulator needs
CONFIG="$DEST/sitl-config.txt"
if [ -f "$DIFF" ]; then
    python3 "$HERE/make-sitl-config.py" "$DIFF" > "$CONFIG.new"
else
    python3 "$HERE/make-sitl-config.py" > "$CONFIG.new"
fi
if [ "${1:-}" = "--reset" ] || [ ! -f eeprom.bin ] || ! cmp -s "$CONFIG.new" "$CONFIG"; then
    mv "$CONFIG.new" "$CONFIG"
    rm -f eeprom.bin
    echo "Applying config ($( [ -f "$DIFF" ] && echo "your diff + simulator settings" || echo "defaults: ARM on AUX1, ANGLE always on"))..."
    "$EXE" --config "$CONFIG" | grep -iE "error|invalid|unknown|CONFIG\]" | grep -v "^# "
else
    rm -f "$CONFIG.new"
fi

# Configurator bridge: the online Configurator talks websockets; SITL's UART1 is plain TCP 5761
WS_PID=""
if command -v websockify >/dev/null 2>&1; then
    websockify 127.0.0.1:6761 127.0.0.1:5761 >/dev/null 2>&1 &
    WS_PID=$!
fi
trap '[ -n "$WS_PID" ] && kill $WS_PID 2>/dev/null; exit 0' INT TERM

echo
echo "Betaflight SITL $(cat version.txt 2>/dev/null) - networking: $MODE, motor packets go to $SIM_IP:9002"
echo "Configurator: https://app.betaflight.com, enable manual connection, port ws://127.0.0.1:6761"
echo "Ctrl+C to stop."
while true; do
    # hide the once-a-second position line; keep arming messages
    "$EXE" --ip "$SIM_IP" 2>&1 | grep --line-buffered -v -E "spd=|FLASH_"
    echo "[run-sitl] Betaflight exited (reboot?) - restarting in 1 s. Ctrl+C to stop."
    sleep 1
done
