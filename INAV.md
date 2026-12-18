# Flying INAV SITL in the simulator (mode 1)

The 2.5" quad runs INAV 8.0.0, so it can be simulated with **INAV's own firmware** (SITL = the flight
controller software running on the PC), with the quad's real settings. No WSL is needed: INAV SITL runs on
Windows and comes with the INAV Configurator.

What is real and what is simulated:

| Real INAV code | Simulated |
|---|---|
| Arming checks, the `logic` conditions, modes (`aux`), ALT HOLD, failsafe, rates, PIDs, mixer, props-out | Physics of a 350 g quad, sensors (gyro, accelerometer, baro, GPS), battery |
| The CRSF receiver on a serial port (UART3), fed byte-for-byte by the drone-bridge emulation (`masinaclient`) | The SSC30KQ's link to the station (delay, loss, handoffs, video) |

INAV is fed through its own simulator interface (`MSP_SIMULATOR`, the one INAV's X-Plane plugin uses). That
same interface works over USB on a real INAV flight controller, which is what "mode 2" (HITL, props off)
would use later.

## Ports

| SITL port | TCP | Used by |
|---|---|---|
| UART1 | 5760 | INAV Configurator (connect to "SITL" to look at the quad live, CLI, etc.) |
| UART2 | 5761 | simulator: sensors in, motor outputs out |
| UART3 | 5762 | simulator: CRSF channel frames in (as the SSC30KQ's UART to the FC) |

## One-time setup

1. Install the **INAV Configurator 8.0.x** (same major version as the quad: 8.0.0). Its SITL is the
   flight-controller firmware; a different version may have different settings.
2. Copy the quad's `diff all` (the one from the Configurator CLI) to **`inav\my-inav-diff.txt`**.

## Every time

> **Start order: SITL first; then the station and the simulator in either order, but one at a time after a
> `git pull`.** Both programs rebuild the same code, and two builds at once fail with "cannot find symbol
> FlightConfigService" and ~100 more errors, so let the first one's window open before starting the
> second. The simulated camera stays silent until it has heard the station, so starting the simulator first
> no longer arms anything. The **real** camera is different: with no station sending it writes its built-in
> frames from boot (after 10 s on the 2.5": AUX1 + AUX4 high, throttle 1500), which arms the 2.5" through
> its AUX4 arming override and climbs. `--camera-boot-frames` makes the simulator do that too.

1. **Start INAV SITL** from the INAV Configurator's **SITL** tab, with **no simulator selected** (not X-Plane,
   not RealFlight) and no serial receiver. Start it, but you don't need to connect the Configurator.
   If you'd rather run it by hand, the Windows program is in the Configurator's folder under
   `resources\sitl\windows\`; start it with no options. Its console should say
   `[SIM] No interface specified. Configurator only.`
2. **Start the station** as usual (`gradlew.bat :app:runLoopback`) and CONNECT with drone IP `127.0.0.1`.
3. **Start the simulator:** double-click `run-sim-inav.bat` (or run it from a console; it accepts the usual
   simulator options such as `--no-video`). With `inav\my-inav-diff.txt` present, the first thing it does is
   load the diff into SITL (about 15 seconds; SITL restarts once):
   ```
   INAV: diff of INAV 8.0.0 (JHEF405PRO)
   INAV: config = the diff as is, except sensor chips/motor protocol (...) and serial ports (...)
   INAV: applying the config (123 lines) over its CLI...
     INAV rejected: set dynamic_gyro_notch_q = 250  (this setting is not in the SITL build; the real quad keeps it)
     ...
   INAV: 122 config lines applied, 4 rejected (see above); INAV saved and restarts
   INAV connected (127.0.0.1:5761, motors props out)
   ```
4. Fly. The status line shows INAV's mode (`WAIT`, `!ERR`, `OK`, `ANGL`, `AH`, ...) and, while disarmed,
   what INAV says is blocking arming, e.g. `ARM BLOCKED: (ARM_SWITCH THROTTLE)`. Press `i` + Enter for details
   (motor outputs, loop rate, where telemetry comes from).
5. **Quit with `q`.** The simulator puts all sticks and switches low and takes INAV out of simulator mode
   (INAV disarms), so SITL is left in a clean state for the next run. If the simulator is killed instead
   (window closed), restart SITL before the next run.

`reset` + Enter puts the quad back on the pad (disarm first). All the link commands (`sig`, `tour`, `ho`,
`h`, `bridge masina|stop|hold`, ...) work as with the other modes, see [SIMULATOR.md](SIMULATOR.md).

## What the diff loading changes, and what it doesn't

Everything that decides how the quad behaves is loaded **exactly as in the diff**: `aux` modes, `logic`
conditions, failsafe, navigation, rates, PIDs, filters, mixer, `motor_direction_inverted`, battery profile.
Only these change, because SITL has no hardware:

- **Sensor chips and motor protocol** (`acc_hardware`, `baro_hardware`, `motor_pwm_protocol`, `gyro_zero_*`):
  left out, SITL uses its simulated sensors. A sensor set to `NONE` in the diff (the compass on the 2.5")
  stays `NONE`.
- **Serial ports:** the quad has CRSF on UART1 and GPS on UART2. In SITL, UART1 and UART2 must stay MSP (table
  above), so CRSF goes on UART3 and GPS on UART4. Receiver type stays serial CRSF with telemetry on. GPS data
  comes through the simulator interface, so the GPS port is unused.
- **Settings the SITL build doesn't have** are rejected by INAV and listed at startup. With the 2.5" diff
  these are four filter settings (`dynamic_gyro_notch_q`, `dynamic_gyro_notch_min_hz`,
  `dynamic_gyro_notch_mode`, `setpoint_kalman_q`): INAV's SITL target is built without the gyro Kalman
  filter. The simulated gyro has no noise, so these would make no difference here.

To try a change in the sim without editing the diff, put CLI lines in `inav\my-extra-settings.txt`; they are
applied after the diff, and the startup message says how many. The diff is reloaded on every start, so
changes made in the Configurator connected to SITL last only until the next simulator start.

## Link loss: camera frames or the FC's failsafe

Today the SSC30KQ (`masinaclient`) keeps writing its own built-in frames to the FC when the station goes quiet,
so INAV never sees a receiver loss and its failsafe never runs. `run-sim-inav.bat --bridge stop` simulates the
alternative: the SSC30KQ goes silent and INAV runs its own failsafe, which `inav\my-extra-settings.txt` sets to
RTH after 1.5 s. In the comparison runs that was better in every case: it rode through handoffs, came home
(or landed in place when it had no heading yet), never armed a quad sitting on the ground, and did not jump when
the link came back: it stays in failsafe until the sticks are moved (INAV's `failsafe_stick_threshold`).

## The airframe

INAV mode flies a model of the 2.5" (`--airframe micro25`): 1404 4600KV, Gemfan 3016 3" tri-blades, 3S 650 mAh
on top of a tall tower (top heavy), about 275 g. Thrust is calibrated so it **hovers at 1310** (measured on the
real quad; it is also its `nav_mc_hover_thr`) at a mid-charge pack; a full pack hovers a little lower, an empty
one higher, as on the real quad. That works out to about 5.8:1 thrust to weight. Hover draws about 5 A, so a
pack lasts roughly 6 minutes of hovering. Props moving through the air make drag at the prop plane, below the
raised centre of gravity, so it noses down a little in forward flight and up when braking.

Once the quad has been weighed: `run-sim-inav.bat --mass 268` (grams). Thrust is re-calibrated so it still
hovers at 1310; `--hover 1330` changes that. `--airframe generic` flies the old generic 350 g quad.

**Wind:** `wind 6 270 3` = 6 m/s from the west with gusts up to about 3 m/s more; `wind off`. Good for POSHOLD
and RTH tests.

## Known differences from the real quad

- **Telemetry to the station is made by the simulator**, from what INAV reports over MSP. Stock INAV SITL is
  built without CRSF telemetry. The flight-mode text follows INAV's own rules (`telemetry/crsf.c`), so the
  station sees the same `WAIT` / `!ERR` / `OK` / `ANGL` / `AH` / `!FS!` strings. If INAV ever does send CRSF
  telemetry (a SITL built with it, or mode 2 with a real FC), the simulator forwards INAV's frames instead.
- **"WAIT"** stands in for INAV's "GPS fix + home set" check using the GPS fix only (home isn't reported over
  MSP; INAV sets home as soon as it has a fix while disarmed).
- **Physics:** the 2.5" model above uses estimated weight, thrust curve, inertia and drag; hover throttle,
  battery and top-heaviness are close, fine handling and tuning are not (no prop wash, vibration or gyro noise).
  Use a blackbox log from the real quad for tuning questions.
- **Steady timing matters.** INAV only gets fresh gyro data when the simulator sends it. If the PC stalls the
  simulator (other busy programs, Windows timers), INAV flies on old data and the quad jitters or wobbles,
  much like a real quad with a far too slow gyro. Type `i` + Enter: the `inav` line shows the rate and the worst
  gap in the last second. Default mode is "interop" (generic quad, lockstep: the sim world advances only in step
  with INAV, so short INAV stalls on a busy PC can't upset it; the sim runs slower than real time when the PC
  can't keep up; `--physics thread` for the old free-running physics). For testing controller / station /
  camera / FC together. Long stalls (100-300 ms, e.g. Windows Update running) still upset INAV itself. `--dynamics` flies the 2.5" model with
  the physics stepped inside the INAV loop: closer to the real quad, but it needs CPU to spare. About 250 Hz (the default) with gaps under ~6 ms is good. If the gaps are tens
  of ms: close what you can, or try `--airframe generic` (heavier, more forgiving). `--inav-hz 500` only if
  `i` shows it keeping up. The emulated camera stays silent until it hears the station
  (`--camera-boot-frames` for the real camera's start-up behaviour), so the start order no longer matters.
  `--rc external` leaves INAV's receiver port to real camera software (qfbridge or masinaclient under
  qemu-arm; see camera/qfbridge/test).
  On Windows the sim raises `inav_SITL.exe` to High priority at every connect (`--no-sitl-priority` to skip):
  SITL never sleeps and uses 2+ cores; at normal priority on a 4-core PC it stalls 20-130 ms at a time.
  On this test machine, saturating the CPU gave 247 Hz with 40 ms gaps and a +-160 deg/s pitch wobble.
- **Sensor rate:** INAV gets sensor data 500 times a second over the simulator link (a real FC reads its gyro
  thousands of times a second). At 250 a second the light 2.5" model wobbled at about 4.6 Hz after hard manoeuvres;
  at 500 it does not.
- **No compass** is simulated (the 2.5" has none, so this doesn't matter for it).
