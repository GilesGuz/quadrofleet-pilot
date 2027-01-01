# Battery display

## On the connect screen

Type the battery's **rated mAh**, pick **LiPo or Li-ion**, and connect. `CELLS` can stay on `auto` for LiPo; Li-ion needs
it picked, because a low 6S pack has the same voltage as a full 5S. The last values are filled in next time. Nothing
else is remembered, so any computer gives the same result. Without the mAh you see volts per cell only.

After a flight it shows what the last battery did: `Last battery: 6 min flown, 369 mAh used, 4.18 to 3.80 V/cell`. That is
everything since the battery was plugged in, over as many hops as you like; the minutes are armed time.

## In flight

```
3.93V/cell        the number to trust
~68%  ~6 min      charge left, and minutes until 20% at the way you're flying now
3S 11.8V 2.2A
142 mAh used      the flight controller's own count
```

- **Orange, HEAD BACK:** 3.60 V per cell in flight (Li-ion 3.20), or 20% left.
- **Red, LAND NOW:** 3.50 V per cell in flight (Li-ion 3.00). Volts always win over the percentage.
- `volts only`: no working current sensor, so no minutes, and the percentage reads low in flight.

Leave the drone disarmed for two or three seconds after connecting: the resting volts give the starting charge.

## How it works

The resting volts give the start, and the flight controller's mAh count it down. Meanwhile it watches how far the volts
drop when the amps rise, adds that drop back, and compares the result with the LiPo or Li-ion curve. If the two drift
apart it corrects itself, including how fast it counts, so a tired pack or a sensor that reads low is noticed in flight.

In simulated flights with wrong sensors, packs at 80 to 100% of their rating and imperfect curves, 9 out of 10
readings at 20% true charge were within:

| | 3" 3S LiPo | 10" 6S Li-ion |
|---|---|---|
| Sensor as it comes | 7 to 10 points | 4 to 5 points |
| Sensor set once (below) | 5 to 7 points | 3 to 5 points |

LiPo is harder because its voltage hardly changes between 40% and 10%. Cold and wind weren't part of the test.

## Setting a drone's current sensor, once

The result is stored in the flight controller, so it goes with the drone.

1. Charge a pack **full** and fly at least half of it.
2. Note the mAh the drone counted: "mAh used" on the display before unplugging, or "Last battery" on the connect screen.
3. Charge it full again and note the mAh the charger put back.
4. New scale = old scale x counted / charger. Example: 250 x 400 / 440 = 227.

| | Read it | Set it |
|---|---|---|
| INAV | `get current_meter_scale` | `set current_meter_scale = 227`, then `save` |
| Betaflight | `get ibata_scale` | `set ibata_scale = 227`, then `save` |

A lower scale makes it read higher. This also covers a camera and modem the sensor doesn't see, near enough: they are
then spread over the flight instead of counted while sitting still. Leave the offset alone unless the drone spends a long
time powered up on the ground.

INAV 8.0.0 with an IST8310 compass: unplug the battery and plug it back in after `save`, or the compass can stay frozen.
