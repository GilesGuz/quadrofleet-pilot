# Laggy sticks: practise the LTE delay in Liftoff and other games

`run-laggy-sticks.bat` reads your radio, holds its signals back the way the LTE link would, and passes them to
the game as a virtual joystick. The game's own picture has no delay, so the delay for video **and** sticks is
added on the sticks. What you feel is the same: the time from moving a stick to seeing the result.

What it can't show is the video freezing or going grey. The QuadroFleet simulator does that (`run-sim-inav.bat`,
then type `sig good` or `d 60`).

The delays are estimates, not measurements of the real link.

## Setup, once

1. Install **vJoy 2.2.2.0** from https://github.com/BrunnerInnovation/vJoy/releases and restart Windows.
2. Open **Configure vJoy**. On tab 1, tick all 8 axes, set 32 buttons, tick **Enable vJoy** and press Apply.

## Every time

1. Plug in the radio (USB joystick mode) and run `run-laggy-sticks.bat`. It should say `Using:` and your radio's name.
2. Start the game. In its controller settings pick **vJoy Device**, not the radio, and calibrate it there.
   Type `0` in the tool first, so calibrating isn't laggy.
3. Type a number in the tool and press Enter:

| Type | What it's like | Extra delay |
|---|---|---|
| `0` | off | 0 |
| `1` | watching the drone itself (sticks only) | 75 ms |
| `2` | flying by video, good signal | 175 ms |
| `3` | flying by video, ok signal | 250 ms |
| `4` | flying by video, rough signal | 350 ms |
| `120` | any number of ms you like, perfectly steady | that |

`1` to `4` also add jitter and now and then a hiccup, where nothing happens for a moment and then it catches up.
`q` quits.

If moves happen twice or without delay, the game is still reading the radio directly. Unassign it in the game.

**Close this tool before you fly the real drone.** The station ignores vJoy and reads the radio directly.
Older versions of the station don't: they can pick vJoy instead of your radio, so update the station
on any PC that has vJoy installed.
