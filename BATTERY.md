# Battery display and drone profiles

## On the connect screen

Pick your drone and press **CONNECT**. Its IP address, pack size, battery type and number of cells (`auto` counts
them) are saved with it, behind **EDIT**. Type a new name to add a drone; it asks for those once.

Each drone needs its own IP address on the VPN if two are ever switched on together.

Profiles are kept in `.quadrofleet/drones.properties` in your user folder. They stay on that PC and are never part
of the repository.

Leave the pack size empty to see volts per cell only.

## In flight

```
3.93V/cell        the number to trust
~68%  ~6 min      charge left, and minutes until 20% at the way you're flying now
3S 11.8V 2.2A
142 mAh used
```

- **Orange, HEAD BACK:** 3.60 V per cell in flight (Li-ion 3.20), or 20% left.
- **Red, LAND NOW:** 3.50 V per cell in flight (Li-ion 3.00). Volts always win over the percentage.
- `~` means an estimate. The percentage loses it once the drone has learned from the charger *and* the pack started full.
- `volts only` means the drone has no working current sensor, so there are no minutes and the percentage reads low in flight.

The pack doesn't need to be full: the starting charge comes from the resting voltage, good to about 10%. Give it
two or three seconds disarmed after connecting. From there the station counts the flight controller's mAh plus the camera
and modem, which many boards' current sensors don't see.

## Teach it with your charger

After a flight that started on a **full** pack, charge it, then on the connect screen pick that pack under
**AFTER CHARGING** and type the mAh the charger put back. The drone's numbers are corrected from then on. Two or three
charges is plenty. Use at least 10% of the pack first; more is better.

The camera and modem start out as 3 W. To change that, edit `standbyWatts` in the file while the station is closed.
Normally there's no need, the correction takes care of it.

The simulator (`run-loopback-station.bat`) has its own profile and doesn't touch the real ones.
