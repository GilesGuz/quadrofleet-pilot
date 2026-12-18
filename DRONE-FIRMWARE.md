# Drone-side firmware: what the camera does, and what to fix

Source: a 16 MB flash dump of the SSC30KQ camera (`ssc30kq_1.bin`, OpenIPC 2.5.04.24 "fpv",
built 2025-04-24). The dump itself is not in this repository. The writable overlay partition is empty, so
everything below comes from the read-only image as built.

## The camera actually on the 2.5" (flash dump, December 18, 2026)

Pulled over SSH (`cat /dev/mtdblockN` for all five partitions, 16 MB in total, MD5-checked against the
camera; kept by the owner, not in this repository). Partitions: boot 256 KB, env 64 KB, kernel 3 MB,
rootfs 10 MB, rootfs_data 2.7 MB.

- **boot, env, kernel and rootfs are byte-for-byte identical to the stock image above.** So `masinaclient`
  is the same binary that was decompiled and run under qemu (MD5 `8b34445c751f1544c526d239ab09a20a`), and
  everything in the sections below applies, with the settings in this list.
- All of the owner's changes are in `rootfs_data` (the overlay, 20 files):

| File | Stock | On the 2.5" |
|---|---|---|
| `/root/config.txt` (masinaclient) | `FAILSAFE_TIMEOUT=5000`, `host=10.10.0.8`, `HOVER_VALUE=1200` | **`FAILSAFE_TIMEOUT=10000`**, `host=operator`, no `HOVER_VALUE`, plus `CONTROL_PORT=2223`, `CAM_INFO_PORT=2224` (the defaults). `STABILIZE_TIMEOUT=250`, `LOCAL_TIMEOUT=300000`, `ELRS_SWITCH_PIN=0` unchanged. Copies: `camera/config.txt`, `camera/config-stock.txt` |
| `/etc/hosts` | | `operator` = `10.253.0.3` (the station) |
| `/etc/majestic.yaml` (video) | H.264, 20 fps, 4096 kbps, RTSP on, outgoing off | **H.265, 960x720, 60 fps, 1024 kbps VBR, main profile; RTSP off; outgoing UDP to `10.253.0.3:10900`** (NALU size 1200) |
| WireGuard (`/etc/wireguard.conf`, `interfaces.d/wg0`) | placeholders | drone `10.253.0.2/24`, server `10.253.0.1`, endpoint port 51820, `AllowedIPs = 0.0.0.0/0`. Keys stay out of this repository |
| `/etc/rc.local` | | waits up to 60 s for the modem (`usb0`), DHCP on it (up to 30 tries), `ifup wg0`, re-applies the WireGuard config every second until `10.253.0.1` answers (up to 120 s), then `killall -1 majestic` so video uses the tunnel |
| `/etc/ntp.conf` | | unchanged, so the clock still steps at boot (finding 4) |

**What this means for the 2.5":** the 250 ms frame (throttle 1500, AUX1 + AUX2 high) is unchanged. The
AUX4-high frame comes at **10 s**, not 5 s. On the 2.5", AUX4 is the indoor **arming override**, not RTH,
so a dropout on the ground while disarmed can still arm it with throttle 1500, now at 10 s. Changing the
timeouts cannot make the camera go silent: before `STABILIZE_TIMEOUT` it repeats the pilot's **last**
frame, so huge timeouts would hold the last sticks forever. "Go silent" needs a new or changed bridge.

The simulator's `bridge masina` uses these settings by default; `--camera-config camera/config-stock.txt`
for the stock 5 s.

**Replacement:** `camera/qfbridge/` (Dec 18): same interface, but silent when the station's frames stop
(after a 300 ms hold), nothing before the first frame, monotonic clock. Tested under qemu against INAV SITL;
see its INSTALL.md. Running the real masinaclient under qemu also showed it writes its ARM-on /
throttle-1500 frame from 0.3 s after start with no station at all.

## What runs on the camera

| Piece | Where | What it does |
|---|---|---|
| `masinaclient` ("QuadroFleet Masina") | `/usr/bin`, started by `S97masinaclient` | The bridge. Station control in on UDP 2223, FC UART `/dev/ttyS2` at 420000 baud (CRSF), FC telemetry back to the station on 2223, status to 2224 |
| `/root/config.txt` | | `host=10.10.0.8`, `LOCAL_TIMEOUT=300000`, `FAILSAFE_TIMEOUT=5000`, `STABILIZE_TIMEOUT=250`, `ELRS_SWITCH_PIN=0`, `HOVER_VALUE=1200` |
| `at_command` | `/usr/bin` | Sends `AT+QENG="servingcell"` to the modem on `/dev/ttyUSB2` (Quectel) and prints the answer |
| WireGuard `wg0` | `/etc/wireguard.conf`, `rc.local` | Drone `10.10.0.7`, station `10.10.0.8`. Keys and endpoint in this image are placeholders |
| Modem | `rc.local` (`udhcpc -i usb0`), `setup_wwan.sh` (QMI, APN `o2internet`) | Cellular link |
| `majestic` | `/etc/majestic.yaml` | Video: H.264, 20 fps, 4096 kbps, `outgoing: enabled: false`; `update_host.sh` points outgoing at `udp://<host>:2222` |

How this was worked out: the filesystem was unpacked, `masinaclient` was decompiled, and the real binary
was run under `qemu-arm` with a fake serial port and a scripted station. The simulator's
`bridge masina` mode reproduces it. Against the real binary on the same script, every switch between
the pilot's frame and the built-in frames happened within about 10 ms of the real one, and frames went
to the FC about every 24 ms (25 ms for the real one).

## What masinaclient does on the FC side

- It writes the newest 26-byte station frame to the FC whenever 21 ms have passed since the last write,
  so about every 24 ms. It doesn't check the frame (no CRC, sequence or age check).
- Before the station's first frame it writes 26 zero bytes.
- **250 ms** after the last station frame it switches to a built-in frame. At `FAILSAFE_TIMEOUT` (stock
  **5 s**; **10 s** on the 2.5") to a second one:

| Built-in frame | Roll | Pitch | Throttle | Yaw | AUX1 | AUX2 | AUX3 | AUX4 |
|---|---|---|---|---|---|---|---|---|
| after 250 ms ("stabilize") | 1500 | 1500 | **1500** | 1500 | **2001** | 2001 | 991 | 991 |
| after 5 s / 10 s ("failsafe") | 1500 | 1500 | **1500** | 1500 | **2001** | 2001 | 991 | **2001** |

- It **never stops writing**, so Betaflight never sees signal loss.
- **300 s** after the last station frame it runs `gpio clear <ELRS_SWITCH_PIN>` through a shell on every
  loop pass and keeps writing frames. Nothing ever sets the pin back.
- All its timeouts use the wall clock, not a monotonic clock.

## Findings, most serious first

### 1. Link loss never reaches Betaflight, so its failsafe never runs
Because the bridge always sends something, Betaflight's own RX-loss failsafe (and a GPS Rescue failsafe
procedure) can never trigger from a cellular dropout. Whether the quad comes home depends entirely on
AUX4 being mapped to GPS Rescue (or the FAILSAFE mode) on each FC. If AUX4 does nothing, the quad holds
centred sticks and throttle 1500 until the battery runs out.

*Sim:* `--betaflight`, fly, then `h 30`. With the default modes it climbs without stopping. Add
`aux 2 46 3 1700 2100 0 0` (GPS Rescue on AUX4) to `betaflight/my-extra-settings.txt` and it climbs for
5 s, then returns home.

*Fix:* after a short hold (about 0.5 to 1 s), stop writing frames, so Betaflight's failsafe and the FC's
configured procedure take over, the way a real receiver behaves. If the AUX4 approach is kept, check that
every FC maps it, and treat "AUX4 not mapped" as a pre-flight failure.

### 2. Throttle jumps to 1500 after 250 ms without control
A gap of a quarter second, which a tower handoff or a fringe-signal stall can easily cause, swaps the
pilot's throttle for 1500. On a quad that hovers near 30 to 40% throttle that is a hard climb: about
8 m/s in the simulator, about 35 m before the AUX4 frame at 5 s (about 75 m before it at the 2.5"'s 10 s). `HOVER_VALUE=1200` is read from the
config and then thrown away, so it looks like it was meant for this.

*Sim:* `sig bad` (handoff freezes of 150 to 400 ms) and watch the altitude jump. Or `ho 400`.

*Fix:* in the 250 ms stage, keep the pilot's last throttle and switches and only centre roll, pitch and
yaw, or use `HOVER_VALUE` as intended.

### 3. Both built-in frames force the arm switch on
AUX1 is 2001 in both frames. At power-up, before the station connects, the FC therefore receives "arm
switch on, throttle 1500". Betaflight refuses that (`ARM_SWITCH`, `NOT_DISARMED`, `THROTTLE`). The pilot
then has to move arm off and on again after connecting. After a dropout while disarmed, the same thing
happens again. This is a likely cause of "arm/disarm doesn't work".

*Sim:* start the simulator before the station. The status line shows `ARM BLOCKED: (... ARM_SWITCH)`
until AUX1 goes low.

*Fix:* the built-in frames should carry AUX1 from the pilot's last frame, and before any station frame
arrives the bridge should send nothing (not zeros, not arm-on).

### 4. Timeouts use the wall clock, which NTP steps at boot
At boot `S30customizer` sets the clock to the firmware build time (April 2025). `ntpd` corrects it once
the modem is up, which is after `masinaclient` has started. To the bridge that looks like more than a year
without control, so it goes straight to the 300 s stage and runs `gpio clear 0` until the station's first
frame arrives. A backward step mid-flight would do the opposite: no built-in frames at all, and the
pilot's last frame held, until the clock catches up.

*Sim:* `bridge reset`, then `clock +400` before connecting the station.

*Fix:* use `std::chrono::steady_clock` (CLOCK_MONOTONIC) for all timeouts.

*On the 2.5" (checked Dec 18):* the camera's clock reads the build time (Apr 24 2025) on the bench network;
NTP hadn't corrected it after several minutes, so the ~600-day step happens later, over LTE. In the sim's
copy of masinaclient a forward step while station frames are flowing has no effect; before the first frame
or during a dropout it goes straight to the 300 s stage. **GPIO 0 is not connected on the 2.5"** (the board
has only power, USB to the modem and the 2-wire FC UART), so `gpio clear 0` does nothing physical; the cost
is a shell per loop pass on the camera until the station's frames arrive.

### 5. The 300 s stage launches a shell on every loop pass
`system("gpio clear N")` runs on every pass of a loop that sleeps only a few milliseconds. Under emulation
that was about 100 shells a second, on the same CPU that encodes the video. It never stops until control
returns.

*Fix:* set the pin once (write `/sys/class/gpio/gpioN/value` directly), and set it back when control
returns, if that is the intent.

### 6. RSSI and SNR on the station are always 0
The status line `Temp: .. C, R: .. KB/s, T: .. KB/s, RSSI: 0, SNR: 0` has both numbers hard-coded to 0.
The real modem figures go in a second datagram as the raw `+QENG: "servingcell",...` line. The station
ignores that line, because it only parses text containing `RSSI`. Separately, the station's pattern only
accepts positive numbers (`\d+`), so a real RSSI in dBm (for example -75) would not match either.

*Fix:* parse RSRP/RSRQ/SINR out of the QENG line (on the camera or the station), and allow negative
numbers in `OIPCReceiverService`.

### 7. Video settings in this image don't match the station
`majestic.yaml` here encodes **H.264**, has `outgoing` **disabled**, and `update_host.sh` points it at
`udp://<host>:2222`. The station expects **H.265** RTP on **10900** (`rtph265depay`, `VideoRelayService`).
Either the flying drones are configured differently from this image (for example through the web UI),
or video from this image would not reach the station. **Check** on a flying drone:
`cat /etc/majestic.yaml`.

### 8. Smaller items
- **Control packets aren't checked.** Any 26-byte UDP packet to port 2223 from any address is passed to
  the FC: no source check, no CRC, no sequence number to drop stale or repeated frames. WireGuard limits
  who can reach it.
- **The status thread blocks on the modem.** It runs `at_command` (opening `/dev/ttyUSB2`) twice a
  second. If the modem's AT port hangs, status reports stop.
- **The APN is fixed in the image.** `setup_wwan.sh` sets APN `o2internet` (a UK/European carrier); a
  Canadian SIM needs its own APN.
- **The WireGuard config is a placeholder.** `wireguard.conf` and the DDNS hostname are placeholders in
  this image. Once real keys are on a drone, a flash dump contains them, so treat dumps as private.

## Simulator support

`bridge masina` is now the simulator's default drone bridge, for both the built-in model and
Betaflight. `bridge stop` (FC sees the loss) and `bridge hold` (repeat the last frame) are there to
compare. The status line shows the bridge's state (`bridge STAB-FRAME`, `bridge FS-FRAME`,
`bridge ELRS`). `clock +N` / `clock -N` step the drone's clock. The simulator also sends what
masinaclient sends to the station: `INIT` at start, and every 0.5 s the status line (RSSI/SNR 0) plus a
`+QENG` line whose figures follow the `sig` level.
