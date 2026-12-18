# Flying the simulator with real Betaflight (SITL)

Normally the simulator fakes the flight controller. With Betaflight SITL, the real Betaflight firmware
runs as a program on your PC and makes every decision a flight controller makes: arming checks, flight
modes, failsafe, GPS Rescue. The simulator supplies the physics, GPS and video.

```
station --(impaired cell link)--> simulator --RC--> Betaflight SITL
   ^                                  |   <--motors--    (in WSL)
   +------ video + telemetry ---------+   --sensors-->
                                           <--MSP status (arming flags, modes)
Betaflight Configurator (browser) <--websocket--> SITL
```

What you can do with it:
- See exactly why it won't arm: the status line shows `ARM BLOCKED: (...)` with Betaflight's own reasons.
- Load your real quad's settings (modes, failsafe, GPS Rescue, rates) and watch what they do.
- Cut the link (`h 5`, `sig dead`) and see what the real drone bridge makes Betaflight do, or switch to
  `bridge stop` to see Betaflight's own failsafe or GPS Rescue.
- Change settings live in the Betaflight Configurator, as with a real quad on USB.

## One-time setup (about 15 minutes)

1. **Install WSL (Linux inside Windows).** Right-click the Start button, choose **Terminal (Admin)**, run
   `wsl --install -d Ubuntu-24.04`, then restart the PC. After the restart an Ubuntu window opens
   and asks for a new username and password (anything you like; you'll need the password once).
   If you already use WSL, skip this.
2. **Build Betaflight SITL.** Double-click `setup-betaflight.bat` in the quadrofleet-pilot folder. It
   installs the build tools (asks for the Ubuntu password), downloads Betaflight 2026.12.1 and builds it.
   It ends with `Done: ... betaflight_SITL`.

## Every time

Start these three (any order), each in its own window:

1. `run-loopback-station.bat`: the station, as before.
2. `run-betaflight.bat`: Betaflight. Leave its window open.
3. `run-sim-betaflight.bat`: the simulator flying Betaflight (same video window and commands as before).

In the station, CONNECT to `127.0.0.1`. Wait about 10 seconds after starting Betaflight, as you would after
plugging in a battery, then arm. Without your own diff loaded, AUX1 high arms and Angle mode is always on.

The status line shows Betaflight's flight mode as the quad would report it over CRSF
(`ANGL`, `!FS!`, `RTH`...). After the mode, `*` means ready to arm and `!` means arming is blocked.
`ARM BLOCKED: (...)` lists Betaflight's reasons.

| Reason | Meaning |
|---|---|
| `RXLOSS` | Betaflight is not getting RC (station not connected, link down, `bridge stop` with no control) |
| `BOOTGRACE` | the first few seconds after Betaflight starts |
| `THROTTLE` | throttle is not low |
| `ARM_SWITCH` | the arm switch went on while something else was blocking arming; switch it off, then on |
| `NOT_DISARMED` | the RC link came back while the arm switch was on; switch it off, then on |
| `ANGLE` | the quad is tilted too far (`small_angle`) |
| `FAILSAFE` | failsafe is active |
| `GPS` | GPS Rescue is set up but there is no GPS fix yet |
| `NOPREARM` | a PREARM switch is set up and not on |
| `CLI` | the CLI tab is open in the Configurator |

`NOT_DISARMED` matters for QuadroFleet: after a dropped and restored link, a station that still sends
AUX1 high cannot re-arm until the switch goes low and back high.

The full list is in Betaflight's documentation on arming.

## Using your real quad's settings

1. Connect the real quad to the Betaflight Configurator over USB, open the **CLI** tab, type `diff all`,
   press Enter, then **Save to File**.
2. Save it as `my-quad-diff.txt` in the `betaflight` folder of quadrofleet-pilot.
3. Close and restart `run-betaflight.bat`. It notices the new file and applies it.

`make-sitl-config.py` keeps what decides how the quad behaves (modes, failsafe, GPS Rescue, arming
settings, rates, PIDs, channel map, receiver ranges). It drops what belongs to the real board: pins,
timers, receiver and motor protocol, sensor chips, calibration, board alignment, OSD, VTX and LEDs. It then
adds the two serial ports and the UDP receiver the simulator needs. The Betaflight window prints how many
lines it kept and skipped. `run-betaflight.bat --reset` throws away changes made in the Configurator and
reapplies the diff.

**Version:** the simulator is built and tested against Betaflight 2026.12.1. A diff from an older version
(for example 4.5) mostly applies, and settings that no longer exist are reported and skipped, but failsafe
and GPS Rescue behaviour can differ a little between versions.

## Changing settings

- **CLI lines of your own:** put them in `betaflight/my-extra-settings.txt`, one per line, for example
  `set failsafe_procedure = GPS-RESCUE`. They go in after your diff (if any) and before the simulator's
  own lines, then `run-betaflight.bat` applies them the next time it starts. This file survives exporting
  a fresh diff from the real quad.
- **What is remembered:** Betaflight keeps its settings in `eeprom.bin` (in `~/quadrofleet-sitl` inside
  WSL), the same way a real flight controller keeps them between batteries. Changes made in the
  Configurator are kept until `my-quad-diff.txt` or `my-extra-settings.txt` changes, or you run
  `run-betaflight.bat --reset`. Then everything is rebuilt from those files.
- **Change settings disarmed, on the ground.** Betaflight refuses to save while armed. Saving, and leaving
  the CLI, reboot Betaflight, which on a real quad means the motors stop. Here the window restarts it and
  the simulator puts the quad back on the pad.

## Betaflight Configurator

Open <https://app.betaflight.com> in Chrome or Edge. Turn on manual connection, enter port
`ws://127.0.0.1:6761` and connect. You get the usual tabs: Receiver (live channels), Modes, Failsafe,
CLI and so on. Saving reboots Betaflight; `run-betaflight.bat` restarts it by itself.

## Simulator commands for Betaflight

- `bridge masina` (default) / `bridge stop` / `bridge hold`: what the drone-side bridge does when control
  stops arriving. `masina` is what the real camera firmware does (see DRONE-FIRMWARE.md). After 250 ms it
  sends centred sticks with throttle 1500, after 5 s (stock firmware; 10 s on the 2.5" camera, `--camera-config camera/config-stock.txt` for 5 s) it also turns AUX4 on, and it never stops, so
  **Betaflight never sees the loss**. With `stop` it sends nothing, so Betaflight sees RX loss and runs its
  own failsafe. With `hold` it repeats the last frame and Betaflight flies on with your last stick input.
- `reset`: put the quad back on the pad (after a crash, for example). Disarm first.
- `i`: details, including Betaflight's version, motor outputs and arming flags.
- All the link commands (`sig`, `tour`, `h`, `ho`, `d`, `j`, `l`) work as before.

## How it was tested

Betaflight 2026.12.1 SITL, the simulator, and a scripted station, on Linux:
- Arming: `RXLOSS` and `BOOTGRACE` clear, AUX1 arms, Angle mode holds attitude, and roll, pitch and yaw
  steps settle within about a second.
- Link loss with the default failsafe (Drop): `!FS!`, then disarm and fall.
- Link loss with `failsafe_procedure = GPS-RESCUE`, 50 m out at 20 m altitude: it climbed to about 31 m,
  turned and flew home, descended, landed and disarmed by itself.
- `bridge hold`: link lost while pushing forward. Betaflight stayed in `ANGL` and kept flying away.
- `bridge masina` (the real camera's behaviour): link lost in a hover. Betaflight stayed in `ANGL` and
  climbed at about 8 m/s on the built-in throttle 1500. With GPS Rescue on AUX4 it returned home after 5 s.

The aircraft is a generic quad (350 g, about 30% hover throttle, thrust-to-weight 8), not your micro, and
Betaflight's default tune flies it. GPS is perfect (12 satellites), there is no wind, and GPS altitude is
relative to the takeoff point. It starts on farmland in southwestern Ontario (43.05, -80.65), so the
station's map and the Configurator's GPS tab show a real place. `--lat` and `--lon` move it.

## Troubleshooting

- **`ARM BLOCKED: (no SITL)`**: Betaflight isn't running, or isn't reachable. Check its window.
- **`SITL up but its motor packets are not arriving`**: the simulator can reach Betaflight, but Windows
  Firewall is blocking what comes back (UDP 9002 from WSL). In Terminal (Admin), run:
  `New-NetFirewallRule -DisplayName "QuadroFleet sim (Betaflight motors)" -Direction Inbound -Protocol UDP -LocalPort 9002 -Action Allow`
  Alternatively, switch WSL to mirrored networking (Windows 11 22H2 or later): create
  `C:\Users\<you>\.wslconfig` containing the two lines `[wsl2]` and `networkingMode=mirrored`, run
  `wsl --shutdown`, and start again.
- **`Cannot listen on UDP 9002`**: another simulator is still running. Close it.
- **The quad climbs or sinks at mid stick**: hover is near 30% throttle, as on a real quad.
