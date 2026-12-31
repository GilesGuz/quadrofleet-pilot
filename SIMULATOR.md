# Aircraft-in-the-loop simulator

A stand-in for the SSC30KQ camera and Betaflight flight controller, so the station can be tested on one Windows PC with the RadioMaster Pocket before any hardware is connected. The simulator is new code in `app/src/main/java/com/quadrofleet/sim`. No existing station source file or `application.properties` is changed.

## Run it

Use two console windows in the repository folder:

1. `run-loopback-station.bat` (or `gradlew.bat :app:runLoopback`). Plug in the Pocket, press **CONNECT** with drone IP `127.0.0.1`.
2. `run-sim.bat` (or `gradlew.bat :app:sim`).

To fly the real Betaflight firmware (arming checks, failsafe, GPS Rescue, your quad's own settings) instead of the built-in model, see [BETAFLIGHT.md](BETAFLIGHT.md).
For INAV (the 2.5" quad), see [INAV.md](INAV.md).

**Trying other link-loss frames:** `frame` shows the SSC30KQ's built-in frames (what it sends the FC after
250 ms and after 10 s without the station; 10 s is the 2.5" camera's setting, `--camera-config camera/config-stock.txt` for the stock 5 s). `frame stab aux2=1500` or `frame fs aux2=1500 aux4=2001` changes
them for this session only (channels: roll pitch thr yaw aux1..aux12), `frame default` puts the real
firmware's back. Use it to try what the camera *should* send before changing its firmware.

`run-sim.bat` gives a live status line that redraws five times a second. `gradlew.bat :app:sim` works too, but Gradle prints the status as one new line per second.

## Why the station needs `runLoopback`

The station listens on UDP 2223 for telemetry and also sends control to port 2223. On one PC only one program can own 2223, so the simulator cannot receive control there. `runLoopback` starts the unmodified station through `LoopbackStation`, which changes two values in memory before the station starts:

- the control target port becomes 2225;
- the default drone IP becomes 127.0.0.1.

No file changes. With a plain `gradlew.bat run`, the station sends control to itself and the simulator reports "No control frames yet". `-PsimControlPort=N` moves both sides to another port.

## Ports on 127.0.0.1

| Traffic | From → to |
|---|---|
| CRSF channels (50 Hz) | station → simulator UDP 2225 |
| CRSF telemetry | simulator → station UDP 2223 |
| OpenIPC status (1 Hz) | simulator → station UDP 2224 |
| H.265 RTP video | simulator renders frames → gst-launch (local TCP) → simulator 10950 → (impairments) → station 10900 |
| Health | simulator → `http://localhost:8090/health` |

Windows Firewall does not filter loopback traffic.

## Commands

Type a command, then press Enter. The status line may overwrite what you type; the command still works.

| Command | Effect |
|---|---|
| `sig good` / `ok` / `meh` / `bad` / `dead` | signal quality preset (see below): sets delay, jitter and loss, and fires random tower handoffs |
| `sig off` | back to a clean link: no delay, jitter, loss or handoffs |
| `tour [s]` | cycle good > ok > meh > bad > meh > ok, repeating, s seconds each (default 30). `tour off` stays on the current level |
| `ho [ms]` | tower handoff now: the link freezes in both directions, nothing is lost, then everything arrives in a burst |
| `ho fail [ms]` | failed handoff: the link is lost for about 0.5-1.4 s (or ms) and packets are dropped |
| `h [s]` | link lost: blackout video, telemetry and control for s seconds (default 3) |
| `d <ms>` | fixed link delay each way, e.g. `d 60` (round trip about 120 ms plus encoding and display) |
| `hv [s]` / `ht [s]` | blackout video only / telemetry only |
| `l 0` / `l 0.3` / `l 10` | random loss % on outbound video and telemetry (decimals allowed) |
| `j <ms>` | random extra 0..ms delay on outbound video and telemetry; packets stay in order, like a real cellular link |
| `jr <ms>` | same, but packets may arrive out of order: a worst case. The station has no jitter buffer, so the picture breaks up |
| `bridge masina` / `stop` / `hold` | what the drone's bridge does when control stops. `masina` (default) copies the real camera firmware: after 250 ms centred sticks with throttle 1500 and the arm switch on, after 10 s (the 2.5" camera; stock 5 s) AUX4 on as well, never stops. See DRONE-FIRMWARE.md |
| `bridge reset` / `clock +N` | restart the drone bridge as the camera would on reboot / step the drone's clock N seconds, as NTP does |
| `s` | poll the station's `/health` and print how old each timestamp is |
| `r` | reset stall and jitter counters |
| `u` | toggle microseconds / raw CRSF ticks (raw matches Wireshark captures) |
| `i` | details: counters, encoder, model state |
| `q` | quit (also stops gst-launch) |

Typing `d`, `l`, `j` or `jr` turns the signal preset off and keeps your values.

### Signal presets

Rough estimates for LTE in the countryside, not measurements. Delay and jitter ramp to the new level
over 3 seconds, the way signal fades rather than switches.

| Level | Delay each way | Jitter | Loss | Handoff every | Clean handoff freeze | Failed handoffs |
|---|---|---|---|---|---|---|
| `good` (near a tower or town) | 30 ms | 0-10 ms | 0 | 60-120 s | 40-80 ms | none |
| `ok` (2-3 bars) | 45 ms | 0-20 ms | 0 | 40-90 s | 50-120 ms | none |
| `meh` (1-2 bars, between towns) | 70 ms | 0-40 ms | 0 | 25-60 s | 80-200 ms | 10%, link lost 0.5-1.0 s |
| `bad` (tree line, valley, far from towers) | 110 ms | 0-70 ms | 0.1% | 12-35 s | 150-400 ms | 30%, link lost 0.6-1.4 s |
| `dead` (no service) | - | - | all | - | - | - |

Why handoffs look like this: when the phone moves to a new tower, LTE normally holds data and forwards it
to the new cell, so you see a short freeze followed by a burst, not lost packets. In weak signal the handoff
can fail; the phone then has to find a cell again, and whatever was sent meanwhile is lost. Real loss is
mostly these bursts, which is why the presets keep random loss near zero. Even 0.1% random loss shows
grey smears in the video until the next keyframe, which is how the real stream would behave too.

Failed handoffs are kept under 1.5 s so they trip the stage 1 failsafe (`!FS!`) but not the drop.
`sig dead` or `h 5` is the one that tests the drop.

## What the simulated aircraft does

**The video is a simple 3D view from the aircraft's camera:** sky, ground with a 10 m grid, a landing pad at the start point, trees, houses, masts, and a row of orange marker poles leading north. The camera is tilted up 15°. A small clock and frame counter (left edge) stop when the picture freezes. `--pattern` switches back to the GStreamer test pattern.

**Flying (Angle mode only, for relaxed cruising):**
- **Sticks:** they set the tilt angle (up to 45°), and the aircraft self-levels when you let go.
- **Throttle:** mid throttle (1500 µs) hovers; above it climbs, below it sinks.
- **Speed:** top speed is about 20 m/s at full tilt.

**Arming and failsafe (Betaflight-like):**
- **Arming:** AUX1 above 1500 µs arms only on a low-to-high edge with throttle below 1050 µs. It never arms if AUX1 is already high in the first frame received (Betaflight's ARMSWITCH rule).
- **Mode string:** always `STAB`, ending with `*` while disarmed.
- **Failsafe:** with no control for 300 ms the mode shows `!FS!`. After 1.5 s the aircraft disarms and falls (Betaflight "Drop") and needs an AUX1 toggle to re-arm.
- **Battery:** drains slowly (`--cells`, `--capacity`). The station shows volts per cell: orange at 3.60, red at 3.50.

**Packet loss is harsh on purpose:** plain UDP video has no error correction. At 10% loss almost every keyframe loses a packet, so the picture turns to grey smears and stays that way until the loss stops. That is how the real link would behave too.

## What you should expect the station to show

These are real station or library behaviours that the simulator exposes on purpose:

- **Armed indicator:** the OSD always shows DISARMED, because the station never decodes the armed state.
- **Mode rewrite:** the station rewrites `STAB` and `STAB*` both to `ANGLE`, so the disarmed marker disappears.
- **Ground speed:** reads about 36% of the true value (jcrsf 0.0.2 scaling).
- **Pitch:** can be off by up to about 1.5° (jcrsf 0.0.2 byte offset).
- **Frozen video:** during a video blackout the last frame stays on screen with no warning. The burned-in clock and frame counter stop, which is how you tell a frozen picture from a still scene.

## Video encoder

The simulator finds `gst-launch-1.0` the same way the station finds GStreamer, through the `GSTREAMER_1_0_ROOT_*` variables, falling back to PATH. It tries these encoders in order, each with a 1-second GOP and low-latency settings:

1. `x265enc` (GPL codecs in the "Complete" install)
2. `mfh265enc` (Windows Media Foundation)
3. `nvh265enc` (NVIDIA)

If none starts, it prints why and keeps running without video. Override the encoder with `--encoder "<element and properties>"`.

## Options

Run `run-sim.bat --help`. Common ones: `--pattern`, `--no-video`, `--size 960x540`, `--fps 30`, `--bitrate 1500`, `--lat 45.0 --lon -75.0`, `--cells 1 --capacity 450`. Defaults are 640x360 at 30 fps and 1000 kbps.
