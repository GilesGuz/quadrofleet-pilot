# qfbridge: the silent camera bridge

A drop-in replacement for `masinaclient` on the SSC30KQ camera. Same ports, messages and settings file, so
the station needs no changes. The difference: **when your frames stop, it stops too.** It repeats your last
frame for `HOLD_MS` (default 300 ms) and then sends nothing, so the flight
controller sees a real receiver loss and runs its own failsafe. It never sends frames of its own: nothing
before the station connects, no ARM-on / throttle-1500 frame, no AUX4 frame, no `gpio clear`. All timing uses
the camera's uptime clock, so the date jumping at boot (NTP) can't trigger anything.

Status: 1.3, reviewed twice, built and tested under emulation (December 30, 2026). **Not installed on a camera yet.**

**Installed on the 2.5" on December 30, 2026 and bench-tested, props off** (INAV 8.0.0, `failsafe_procedure = DROP`,
`failsafe_delay = 5`, LTE -80 dBm): UART opens at 420000 baud; starts by itself after a power cycle; motors stay
silent with no station; sticks, video and telemetry work; WireGuard switched off while armed: motors stop in about a
second and stay off when it comes back; 0.4 s pause of qfbridge while armed: keeps idling; 2 s pause: motors stop and
stay off with the arm switch still on, and re-arm after the switch is cycled. Not flown yet.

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

- **1.2, after an outside review** (`test/faults.py`, 1.1 against 1.2): a single late frame after a silence is
  written once (was 15 times; 1.3: only after 1 s of silence); frames that arrive together are cut to the newest; frames from any address but
  `host` are refused; a hung temperature read, status file or modem script no longer touches the control frames
  (separate process); a UART that can't be set to raw 420000 8N1 stays closed; a second copy can't start.
- **1.3, after a second review** (`test/faults2.py`): the hold survives gaps up to 1 s. In 1.2 a disarm frame that
  followed a gap over 0.3 s was sent once, and INAV ignores that if the link then stalls (SITL, 0.33 s gap, one
  disarm frame, stall: motors off after 0.77 s in 1.2, 0.22 s in 1.3). The price: one late frame less than 1 s
  after the loss can delay the failsafe by up to 0.3 s more. Also: frames that arrive while the UART is closed are
  never sent later; a frame the UART didn't take is tried again; a baud rate more than 3% off is refused; a second
  copy exits instead of waiting to take over.
- **INAV SITL, `failsafe_procedure = DROP`, `failsafe_delay = 5`:** link gaps of 0.36 s and 0.6 s: keeps flying.
  Full loss: motors off after 1.07 s (0.77 s with `HOLD_MS=0`). One disarm frame, then a stall: motors off after
  0.22 s, but 0.78 s with `HOLD_MS=0` (INAV's `switch_disarm_delay` needs 0.25 s of live signal). So keep the hold.
- **What it can't see:** the 26-byte frame has no time or number in it, so a steady stream that is simply late
  looks the same as a fresh one. That needs a change in the station too.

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
scp -O qfbridge S97qfbridge root@10.253.0.2:/tmp/
ssh root@10.253.0.2
```

On the camera:

```
cp /tmp/qfbridge /usr/bin/qfbridge && chmod +x /usr/bin/qfbridge
tr -d '\r' < /tmp/S97qfbridge > /etc/init.d/S97qfbridge && chmod +x /etc/init.d/S97qfbridge
sha256sum /usr/bin/qfbridge
/etc/init.d/S97masinaclient stop
mv /etc/init.d/S97masinaclient /root/S97masinaclient.off
grep -q HOLD_MS /root/config.txt || echo HOLD_MS=300 >> /root/config.txt
/etc/init.d/S97qfbridge start
sleep 2; /etc/init.d/S97qfbridge status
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
| `ANY_SOURCE` | `1` accepts control frames from any address; default: only from `host` |
| `STABILIZE_TIMEOUT`, `FAILSAFE_TIMEOUT`, `LOCAL_TIMEOUT`, `ELRS_SWITCH_PIN`, `HOVER_VALUE` | not used |
