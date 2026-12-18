#!/bin/bash
# usage: loop.sh <camera binary> <tag>   Kills only the processes it started.
cd /home/claude
CP=build/classes:build/jcrsf:build/stub:ext/jna/dist/jna-platform.jar:ext/jna/dist/jna.jar
(cd work/inavsim && exec /home/claude/ext/inav/inav-full/build_SITL/bin/SITL.elf > sitl-$2.log 2>&1) & P1=$!
python3 bridge/relay.py > /tmp/relay-$2.out 2>&1 & P2=$!
sleep 0.5
ip netns exec cam qemu-arm -L bridge/harness/qroot "$1" > /tmp/cam-$2.out 2>&1 & P3=$!
TARGET=10.99.0.2 TPORT=2223 python3 work/tools/crsfstation.py bridge/flight-loss.txt > /dev/null 2>&1 & P4=$!
python3 - <<'PY' | java -Dsim.physicsLog=work/inavsim/phys-$2.csv -cp $CP com.quadrofleet.sim.AircraftSimulator --inav --inav-diff work/inavsim/my-inav-diff.txt --no-video --lines --rc external > work/inavsim/sim-$2.out 2>&1
import time
t0=time.time()
for t in (48, 51, 53, 56, 60, 66, 75, 85): time.sleep(max(0, t-(time.time()-t0))); print("i", flush=True)
time.sleep(max(0, 90-(time.time()-t0))); print("q", flush=True)
PY
kill $P1 $P2 $P3 $P4 2>/dev/null; pkill -P $P1 2>/dev/null; pkill -P $P3 2>/dev/null; wait 2>/dev/null
