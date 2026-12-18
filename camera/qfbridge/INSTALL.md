# qfbridge: the silent camera bridge

A drop-in replacement for `masinaclient` on the SSC30KQ camera. Same ports, messages and settings file, so
the station needs no changes. The difference: **when your frames stop, it stops too.** It repeats your last
frame for `HOLD_MS` (default 300 ms, to ride through short gaps) and then sends nothing, so the flight
controller sees a real receiver loss and runs its own failsafe. It never sends frames of its own: nothing
before the station connects, no ARM-on / throttle-1500 frame, no AUX4 frame, no `gpio clear`. All timing uses
the camera's uptime clock, so the date jumping at boot (NTP) can't trigger anything.

Status: built and tested under emulation (December 18, 2026). **Not installed on a camera yet.**

| File | What |
|---|---|
| `qfbridge.c` | the source (one file, C) |
| `qfbridge` | the program for the camera (static ARM binary, no libraries needed), sha256 in `qfbridge.sha256` |
| `build.sh` | rebuilds it (`pip install ziglang`, then `./build.sh`) |
| `S97qfbridge` | the camera's startup script for it |
| `test/` | the test harness (runs the real camera programs under `qemu-arm` against INAV SITL) |

## What was tested

- **Same interface as masinaclient,** checked by running both under `qemu-arm` with the camera's own
  filesystem: `INIT` at start, the status line every 0.5 s (`Temp: N C, R: N KB/s, T: N KB/s, RSSI: 0,
  SNR: 0`) followed by the `at_command` modem line, FC telemetry forwarded to the station (complete CRSF
  frames, also when a frame arrives in two pieces), 26-byte control frames only.
- **Differences:** writes nothing until the station's first frame (masinaclient: zeros, then its ARM-on frame
  from 0.3 s after boot); after the station stops, repeats the last frame for about 0.3 s, then silent;
  rejects control frames with a bad checksum; forwards each frame as soon as it arrives.
- **In the loop with INAV SITL** (your diff + the sim settings, failsafe RTH after 1.5 s): fly out, the station
  stops sending at 50 s. qfbridge: failsafe, RTH, landed at home. masinaclient, same flight: POS HOLD 29 m
  from home at 16.5 m until the battery runs out (and without the sim settings, ANGLE + throttle 1500: a climb).

## Before installing: decide the FC's failsafe

With qfbridge, **INAV's own failsafe settings decide what a link loss does.** Your 2.5"'s diff doesn't set
them, so it has INAV 8's defaults: `failsafe_procedure = LAND` after `failsafe_delay = 5` (0.5 s). With
qfbridge's 0.3 s hold, a tower handoff longer than about 1 s would then start a landing. The sim uses
`failsafe_procedure = RTH` and `failsafe_delay = 15` (1.5 s), which rode through handoffs on Dec 11. Pick
yours first; RTH needs a GPS fix, a home point and a heading (no compass: flown >= 3 m/s since arming),
otherwise INAV lands in place. After the link returns INAV stays in failsafe until you move the sticks.

## Install (from Windows, `cmd`, in this folder)

Your flash dump (`ssc30kq-dump`) is the full backup. Then:

```
scp -O qfbridge S97qfbridge root@192.168.2.45:/tmp/
ssh root@192.168.2.45
```

On the camera:

```
cp /tmp/qfbridge /usr/bin/qfbridge && chmod +x /usr/bin/qfbridge
cp /tmp/S97qfbridge /etc/init.d/S97qfbridge && chmod +x /etc/init.d/S97qfbridge
sha256sum /usr/bin/qfbridge
/etc/init.d/S97masinaclient stop
mv /etc/init.d/S97masinaclient /root/S97masinaclient.off
grep -q HOLD_MS /root/config.txt || echo HOLD_MS=300 >> /root/config.txt
/etc/init.d/S97qfbridge start
sleep 2; cat /tmp/qfbridge.status
```

`sha256sum` must print the value in `qfbridge.sha256`. `-O` is needed because the camera's SSH server only
speaks the old scp protocol. The status file should say `WAITING (no station frame yet, sending nothing)`;
after CONNECT on the station, `PILOT`; after DISCONNECT, `SILENT`.

## Undo

```
/etc/init.d/S97qfbridge stop
rm /etc/init.d/S97qfbridge
mv /root/S97masinaclient.off /etc/init.d/S97masinaclient
/etc/init.d/S97masinaclient start
```

Everything in `/root/config.txt` that masinaclient reads is unchanged (`HOLD_MS` is ignored by it).

## Settings (`/root/config.txt`)

| Key | qfbridge |
|---|---|
| `host` | where telemetry and status go (a name from `/etc/hosts` such as `operator`, or an address) |
| `CONTROL_PORT` | default 2223: station frames in, FC telemetry out |
| `CAM_INFO_PORT` | default 2224: status line + modem line |
| `HOLD_MS` | default 300, max 2000: how long to repeat the last frame before going silent |
| `STABILIZE_TIMEOUT`, `FAILSAFE_TIMEOUT`, `LOCAL_TIMEOUT`, `ELRS_SWITCH_PIN`, `HOVER_VALUE` | not used |
