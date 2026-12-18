# QuadroFleet: handoff (simulator branch, December 11, 2026)

Read this first in a new chat. It says what exists, what was decided and why, and what is still open.

## Branches and rules

- `simulator` = the sandbox. Sim code, sim-only settings and station changes all land here first.
- `development` = what flies. Only verified station commits get cherry-picked there, by the owner.
- `master`, `baseline` = untouched.
- Station changes are always **separate commits that touch only station files**, so they can be cherry-picked.
- **Owner's rule for configs:** before suggesting a change to INAV/Betaflight settings, find out (or ask) why
  the baseline is that way. Unusual settings are often deliberate in QuadroFleet; don't jump to generic
  "that's not safe". Suggestions are welcome. In this branch it is fine to change sim settings freely: the
  real quads and their configs are not touched.

## The aircraft

- **2.5" (INAV 8.0.0, JHEMCU JHEF405PRO = GHF405AIO-HD, FC + 40A ESC, no VTX):** 1404 4600KV, Gemfan 3016
  3" tri-blades, CNHL 3S 650 mAh 70C on top of a tall printed tower (top heavy), SSC30KQ + LTE modem under the
  battery, camera + FlyFishRC M10 Mini GPS on the nose (GPS only, **no compass**). Weight 250-300 g (not
  weighed yet). Hovers at **1310** (measured by the owner; also its `nav_mc_hover_thr`). Its `diff all` is
  `inav/my-inav-diff.txt`.
  - Wiring (owner, Dec 18): XT30 3S into the AIO; UART (2 wires) camera <-> FC; GPS 4 wires; the camera
    board is powered from the AIO's **10V BEC pad** (10V/2A; shared ground with the FC). Planned: a Pololu
    U3V40F12 12V step-up between the 10V pad and the camera, so camera + modem stay at 12 V when the 3S
    sags below ~10.5 V (input 10 V is within its 1.3-12 V range; no reverse-polarity protection). The
    camera board's GPIO 0 is not connected.
  - AUX1 = ARM. AUX2 middle = ALT HOLD (ANGLE always on). **AUX4 high = arming override** (logic conditions
    0/1): added for indoor tests without GPS lock. Nothing else on AUX3/AUX4 on the real quad yet.
  - EZ Tune is ON, so rates/PIDs/filters in the diff are EZ Tune's output.
  - No compass: INAV only gets a heading after flying >= 3 m/s since arming, so RTH/POS HOLD do nothing
    before that (verified in INAV source and in the sim). The owner flies locally with coverage and is fine
    with this.
- **10" (Betaflight):** GPS + compass combo (Flywoo GOKU). Its `diff all` has not been shared yet.

## The camera (SSC30KQ, `masinaclient`)

The firmware on the 2.5" was pulled on Dec 18: the same `masinaclient` binary as the stock image, with the
owner's `/root/config.txt` (see DRONE-FIRMWARE.md, `camera/config.txt`). It forwards station frames to the
FC, and when they stop it writes its own frames forever: after 250 ms sticks centred, throttle 1500,
AUX1+AUX2 high; after **10 s** (stock: 5 s) the same plus AUX4 high; after 5 min it runs `gpio clear`. So **INAV never sees a receiver loss**. With the
2.5" layout the 10 s frame arms a disarmed quad (AUX1 + AUX4 override) and climbs. See DRONE-FIRMWARE.md.

**Decision (sim comparison, Dec 11):** the better design is for the camera to **go silent** and let INAV's own
failsafe run (`failsafe_procedure = RTH`, `failsafe_delay = 15`). It rode through handoffs, came home (or
landed in place without a heading), never armed a quad on the ground, and stays in failsafe after the link
returns until the sticks move. Needs a new or changed bridge on the camera (settings alone can't do it).

## What was built on `simulator`

**Simulator** (Java, `app/src/main/java/com/quadrofleet/sim/`; docs SIMULATOR.md, BETAFLIGHT.md, INAV.md):
- Betaflight SITL (WSL) and **INAV SITL (Windows, from the INAV Configurator's SITL tab, no simulator,
  serial receiver OFF)** in the loop. `run-sim-inav.bat` loads `inav/my-inav-diff.txt` (sensor chips and
  serial ports adapted only) plus `inav/my-extra-settings.txt` every start. INAV link: MSP_SIMULATOR on
  tcp 5761 at 250 Hz (500 overloaded the owner's 4-core PC on Dec 14), CRSF on tcp 5762 (UART3), Configurator on 5760.
- INAV default = "interop" mode (generic quad, own physics thread, 250 Hz, SITL raised to High on Windows,
  link rides through SITL stalls up to 2.5 s); `--dynamics` = 2.5" model, physics in the INAV loop.
  The owner's 4-core PC can't run the Windows SITL (2+ cores by itself) smoothly in --dynamics; WSL SITL later.
- 2.5" airframe model (`--airframe micro25`, used by --dynamics; `--mass <g>`, `--hover <us>`): hovers at 1310
  at mid charge, thrust follows pack voltage, ~5 A hover, top heavy. `wind <m/s> [from] [gusts]`.
- SSC30KQ emulation: `bridge masina|stop|hold`, `--bridge stop` at start, `frame` to try other link-loss
  frames. Link: `sig good|ok|meh|bad|dead`, `tour`, `ho`, `ho fail`, `h <s>`, `l`, `d`, `j`.
- Stock INAV SITL has no CRSF telemetry, so the sim builds it from MSP using INAV's own mode-text rules.

**Sim-only settings** (`inav/my-extra-settings.txt`, on top of the real diff; move to the real quad later):
POS HOLD on AUX2 high (`aux 3 11 1 1700 2100`), `nav_mc_althold_throttle = MID_STICK`, RTH on AUX3 high
(`aux 4 10 2 1700 2100`), `nav_mc_manual_climb_rate = 300`, `failsafe_procedure = RTH`, `failsafe_delay = 15`.

**Station commits to cherry-pick to `development`, in this order** (all station-only):

| Commit | What |
|---|---|
| 30fd9ac, 33108f1, 0dfc3c6, 3fcad07, 73381e1 | Review F6: real armed state, telemetry age, stale video greyed, status cleared on connect, failsafe = arm state unknown |
| ce6fe48 | GPS speed: CRSF sends km/h x 10, the station showed it 2.8x too low as m/s |
| 776f00b | Big flight-mode banner (RTH / POS HOLD / ALT HOLD / FAILSAFE), INAV mode names |
| 13816f4 | Cellular signal gauge (modem RSRP/SINR from the camera's AT+QENG line + real link gaps) and "switch to POS HOLD" prompt |
| c63c4cd | **Controller loss no longer disarms** (review F1): RTH request while armed; RTH / HOLD / TAKE CONTROL buttons, F9/F10/F12; polled controller (L1); no frames until arm state known after CONNECT (L4) |
| b235f18 | Rescue falls back to ALT HOLD when the aircraft refuses RTH / POS HOLD (no GPS heading yet) |
| f823e85 | Rescue buttons moved to the left middle (they covered the battery/link text) |
| 4370907 | Rescue: an attached controller is live without being moved; a rescue ends by itself once the aircraft is disarmed 2 s with a controller connected |
| fe399ad | Audit H1: unknown mode text = arm state unknown (was ARMED) |
| 764de0e | Audit H2: mode banner only while armed |
| 06f84ff | Pitch decoded from CRSF bytes 3-4 (jcrsf mixed in roll). Generic, fine on its own |
| 631e68e | **Audit C1/C2/C3/H3 (rescue): ARM can only rise on a real pilot flip** (auto/manual hand-back, connecting with the switch up); rescue state reset per session; nothing sent until the arm state is known; a report older than the last ARM switch change is ignored; ALT HOLD fallback needs a post-request report |
| a883993 | Audit H4: controller removal matched by SDL instance ID; live = read within 250 ms and has an ARM axis |
| 090fd5e | Gauge: LINK LOST only while lost, then LINK BACK (was lost); video alone shows SIGNAL ? |
| 46fbd12 | **GPT review #1 (rescue): re-plugging the Pocket with ARM off no longer disarms a flying quad**; only switch moves during continuous live input count as deliberate |
| 41db4cf | Rescue banner: ALT HOLD fallback says "refused; usually no GPS heading yet" (inferred, not measured) |
| ba63160 | Confirm DISCONNECT / tray Quit / window close while ARMED (F11); roll back a failed Connect, no orphan sender (F5); trim the drone IP. Needs 30fd9ac; may need a manual merge onto development |
| 5254e18 | OSD home: home = where the aircraft armed (first fix with >= `osd.home.minSats`, default 6, satellites), else a map "H" point; "H" on the compass tape only once the heading is trusted (flown >= `osd.heading.trustSpeed` m/s since arming, default 3; set 0 for a quad with a compass), hidden within 5 m, pinned to the edge (`<H` / `H>`) when behind; the line under the tape is the distance only ("HOME: 152 m", "(no heading yet)"). Station-only |

Rescue commits (c63c4cd, b235f18, f823e85, 4370907, 631e68e, 46fbd12, 41db4cf) go together or not at all; a883993 needs
4370907. The rest stand alone. Replay test for the audit cases: `tools/AuditReplay.java` (runs the real
station classes with a fake controller and fake mode reports; all 19 checks pass, incl. GPT's re-plug cases). On INAV SITL: switch held
up + HOLD clicked + auto hand-back stayed disarmed; armed only after the switch went off and on.

Before c63c4cd goes to a real quad: map `rescue.*` in application.properties to that quad's switches
(defaults: ARM CH5, HOLD CH6 = 2000, RTH CH7 = 2000, throttle 1500), and give the quad RTH/POS HOLD on those
channels. Test the buttons and an unplug on the bench with props off.

## Verified in the sim (Dec 11)

- With the 2.5" config, ALT HOLD full stick = `nav_mc_manual_climb_rate`; `thr_expo 85` makes the middle of
  the stick very flat.
- Controller unplug before c63c4cd: disarmed at 27 m, hit the ground at 15.6 m/s. After: RTH home, no disarm.
- Camera frames with POS HOLD on AUX2 high: link loss -> POS HOLD (after 3 m/s), else ANGLE + climb.
- INAV failsafe RTH (camera silent): see the decision above.
- After an automatic landing INAV stayed armed at idle in the sim (`nav_disarm_on_landing` is ON by default):
  probably the sim's touchdown not matching INAV's landing detector; unverified.

## Open items

1. ~~Pull the SSC30KQ firmware actually on the quad~~ done Dec 18 (same binary, FAILSAFE_TIMEOUT 10 s).
   Done Dec 18: `camera/qfbridge` (silent bridge), tested under qemu with INAV SITL; NOT installed yet.
   Before installing: decide the real FC's failsafe_procedure / failsafe_delay (defaults: LAND, 0.5 s).
2. Weigh the 2.5" (`run-sim-inav.bat --mass <grams>`).
3. A real `+QENG: "servingcell"` line from the camera, to confirm the field layout and SINR scale.
4. Move the sim-only settings to the real quad once happy (CLI, then a fresh `diff all`).
5. Mode 2: INAV HITL with the real FC over USB (props off), same MSP_SIMULATOR code.
6. The 10" Betaflight `diff all`, its switch layout and the camera behaviour with it.
7. Review items still open: F2-F5 (controller identity, input sync, orphan sender), **F11 (DISCONNECT is one
   unconfirmed click; it stops the sender, so the camera's built-in frames take over in flight)**, F12.
8. Windows check of the new station UI: the RTH / HOLD / TAKE CONTROL buttons and F9/F10/F12 were tested
   through the code path, not clicked on Windows yet.
9. "Try to break it" round in the sim: findings are appended below.
10. Owner, Monday: stopwatch glass-to-glass latency test (good vs bad signal) before any video changes.
11. Still waiting: the sim's `i` line (rate / worst gap) on Windows after the timing fix a888b96.

**Start order on the PC:** INAV SITL first; then station and simulator in either order, one build at a time
after a `git pull` (see INAV.md).

## Break-test findings (sim, Dec 11)

| # | Test | Result | Status |
|---|---|---|---|
| B1 | Controller unplugged while hovering **before** flying 3 m/s | RTH and POS HOLD refused (no heading), INAV stayed in ANGLE, rescue throttle centre climbed 30 m -> 144 m | **Fixed** b235f18: falls back to ALT HOLD after 0.7 s; holds ~31 m |
| B2 | Full unplug scenario re-run after B1 fix | RTH home, re-plug refusals, HOLD button, station restart: all unchanged | OK |
| B3 | RTH into 8 m/s wind + 3 m/s gusts, 184 m out | Made it home at ~4 m/s ground speed, leaning 30-35 deg (at `nav_mc_bank_angle`), then hovered ~10 m downwind of home while descending | Marginal: a stronger wind would stall it. Consider `nav_mc_bank_angle` / `nav_auto_speed` / RTH distance limits for windy days (sim drag is estimated) |
| B4 | Camera clock jumps back 1 h **before** a dropout | Stages fire normally | OK |
| B5 | Camera clock jumps back 1 h **during** a dropout | Camera stays in its 250 ms stage for the rest of the dropout; the 5 s stage never comes | Harmless today; would block an RTH-on-5 s-frame design. Another reason for "camera goes silent" |
| B6 | Camera's stock frames, dropout before 3 m/s with POS HOLD on AUX2 high | ANGLE + throttle 1500: climbs (15 -> 60 m in 8 s) | Open: the camera firmware change (go silent) fixes it |
| B7 | INAV failsafe landing in the sim | Stayed armed at idle after touchdown | Unverified: probably the sim's touchdown vs INAV's landing detector |
