package com.quadrofleet.sim;

/**
 * Deliberately simple aircraft model driven by received channels. It exists to make telemetry move
 * in response to the sticks, not to fly realistically.
 *
 * <p>Betaflight-like rules: AUX1 (CH5) above 1500 us arms only on a low-to-high edge while throttle is
 * below 1050 us, and never if it was already high in the first frame received. AUX1 low disarms.
 * The mode string ends with '*' while disarmed. With no control for 300 ms the mode shows "!FS!", and
 * after 1.5 s the model disarms (Betaflight "Drop") and needs an AUX1 low-to-high toggle to re-arm.
 */
final class FlightModel {

    static final long FAILSAFE_DISPLAY_MS = 300;
    static final long FAILSAFE_DROP_MS = 1500;

    private final int modeAuxIndex;     // 0..3 for AUX1..AUX4
    private final int cells;
    private final int capacityMah;

    // inputs (microseconds)
    private int roll = 1500, pitch = 1500, throttle = 1000, yaw = 1500;
    private final int[] aux = {1000, 1000, 1000, 1000};
    private long lastInputNs;
    private boolean everReceived;

    // state
    private boolean armed;
    private boolean armSwitchWasHigh;
    private String armBlockReason = "";
    private double rollDeg, pitchDeg, yawDeg, altM, speedMs;
    private double lat, lon;
    private double usedMah;
    private double amps;
    private double volts;

    FlightModel(double lat, double lon, int cells, int capacityMah, int modeAux) {
        this.lat = lat;
        this.lon = lon;
        this.cells = Math.max(1, cells);
        this.capacityMah = Math.max(50, capacityMah);
        this.modeAuxIndex = modeAux - 1;
        this.volts = 4.2 * this.cells;
    }

    /** Called for every decoded control frame. {@code us} holds CH1..CH16 in microseconds (AETR order). */
    synchronized void onChannels(int[] us, long nowNs) {
        roll = us[0];
        pitch = us[1];
        throttle = us[2];
        yaw = us[3];
        System.arraycopy(us, 4, aux, 0, 4);
        lastInputNs = nowNs;

        boolean armHigh = aux[0] > 1500;
        if (!everReceived) {
            everReceived = true;
            if (armHigh) {
                // Betaflight refuses to arm if the switch is already on when the link appears.
                armBlockReason = "ARMSWITCH";
                armSwitchWasHigh = true;
                return;
            }
        }
        if (!armHigh) {
            armed = false;
            armBlockReason = "";
        } else if (!armSwitchWasHigh) {
            // rising edge of the arm switch
            if (throttle >= 1050) {
                armBlockReason = "THROTTLE";
            } else {
                armed = true;
                armBlockReason = "";
            }
        }
        armSwitchWasHigh = armHigh;
    }

    /** Milliseconds since the last control frame, or -1 if none has arrived yet. */
    synchronized long controlGapMs(long nowNs) {
        return everReceived ? (nowNs - lastInputNs) / 1_000_000L : -1;
    }

    synchronized void step(double dt, long nowNs) {
        long gap = controlGapMs(nowNs);
        if (armed && gap >= FAILSAFE_DROP_MS) {
            armed = false;              // Betaflight-style "Drop"; re-arming needs an AUX1 low-to-high toggle
            armBlockReason = "RXLOSS";
        }

        boolean stab = aux[modeAuxIndex] > 1500;
        double maxAngle = stab ? 55 : 75;
        double t = clamp((throttle - 1000) / 1000.0, 0, 1);

        if (armed) {
            approachAttitude(norm(roll) * maxAngle, -norm(pitch) * maxAngle, dt, 0.15);
            yawDeg = wrap180(yawDeg + norm(yaw) * 180 * dt);
            double climb = (t - 0.45) * 8.0;           // ~45% throttle hovers
            altM = Math.max(0, altM + climb * dt);
            boolean airborne = altM > 0.05;
            double targetSpeed = airborne ? Math.max(0, -pitchDeg / 55.0) * 15.0 : 0;
            speedMs += (targetSpeed - speedMs) * Math.min(1, dt / 0.8);
            amps = 0.6 + t * 12.0;
        } else {
            approachAttitude(0, 0, dt, 0.5);
            altM = Math.max(0, altM - 3.0 * dt);
            speedMs += (0 - speedMs) * Math.min(1, dt / 0.3);
            amps = 0.15;
        }

        if (speedMs > 0.01) {
            double dist = speedMs * dt;
            double h = Math.toRadians(heading());
            lat += dist * Math.cos(h) / 111_320.0;
            lon += dist * Math.sin(h) / (111_320.0 * Math.max(0.01, Math.cos(Math.toRadians(lat))));
        }

        usedMah += amps * dt / 3.6;
        double fraction = clamp(usedMah / capacityMah, 0, 1);
        double restPerCell = 4.2 - 0.9 * fraction;
        volts = cells * restPerCell - amps * 0.012 * cells;
    }

    synchronized Snapshot snapshot(long nowNs) {
        long gap = controlGapMs(nowNs);
        boolean failsafe = gap >= FAILSAFE_DISPLAY_MS;
        String base = aux[modeAuxIndex] > 1500 ? "STAB" : "AIR";
        String mode = failsafe ? "!FS!" : (armed ? base : base + "*");
        int remaining = (int) Math.round(100 * (1 - clamp(usedMah / capacityMah, 0, 1)));
        return new Snapshot(armed, mode, armBlockReason, rollDeg, pitchDeg, yawDeg, heading(), altM,
                speedMs, lat, lon, volts, amps, (int) usedMah, remaining, gap);
    }

    private void approachAttitude(double targetRoll, double targetPitch, double dt, double tau) {
        double k = Math.min(1, dt / tau);
        rollDeg += (targetRoll - rollDeg) * k;
        pitchDeg += (targetPitch - pitchDeg) * k;
    }

    private double heading() {
        return (yawDeg + 360) % 360;
    }

    private static double norm(int us) {
        return clamp((us - 1500) / 500.0, -1, 1);
    }

    private static double wrap180(double deg) {
        double d = ((deg + 180) % 360 + 360) % 360 - 180;
        return d == -180 ? 180 : d;
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    record Snapshot(boolean armed, String mode, String armBlockReason, double rollDeg, double pitchDeg,
                    double yawDeg, double headingDeg, double altM, double speedMs, double lat, double lon,
                    double volts, double amps, int usedMah, int remainingPct, long controlGapMs) {
    }
}
