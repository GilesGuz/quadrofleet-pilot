#!/bin/sh
# Builds qfbridge for the SSC30KQ camera (ARM Cortex-A7, hard float) as one static binary (musl libc),
# so it doesn't depend on the camera's libraries. Needs zig (pip install ziglang).
set -e
cd "$(dirname "$0")"
python3 -m ziglang cc -target arm-linux-musleabihf -mcpu=cortex_a7 -static -Os -Wall -Wextra -o qfbridge qfbridge.c
echo "built: $(pwd)/qfbridge ($(wc -c < qfbridge) bytes)"
