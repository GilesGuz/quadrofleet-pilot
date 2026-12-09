package com.quadrofleet.sim;

/**
 * Small angle-mode quadcopter model driven by received channels: thrust, gravity and drag, with the
 * attitude self-levelling toward the stick angle as Betaflight's Angle mode does. Mid throttle
 * (1500 us) hovers. It is meant to make the video and telemetry respond plausibly, not to be accurate.
 *
 * <p>Betaflight-like arming: AUX1 (CH5) above 1500 us arms only on a low-to-high edge while throttle
 * is below 1050 us, and never if it was already high in the first frame received. AUX1 low disarms.
 * The mode string is "STAB", with '*' while disarmed. With no control for 300 ms the mode shows
 * "!FS!", and after 1.5 s the model disarms and falls (Betaflight "Drop"); re-arming then needs an
 * AUX1 low-to-high toggle.
 *
 * <p>Frames: east/north/up in metres from the start point; yaw is a compass heading (clockwise from
 * north); pitch is positive nose-up; roll is positive right-wing-down.
 */
final class FlightModel implements Aircraft {

    static final long FAILSAFE_DISPLAY_MS = 300;
    static final long FAILSAFE_DROP_MS = 1500;

    private static final double G = 9.81;
    private static final double THRUST_TO_WEIGHT = 2.0;   // hover at 50% throttle
    private static final double MAX_ANGLE_DEG = 45;
    private static final double MAX_YAW_RATE_DEG = 120;
    private static final double ATTITUDE_TAU_S = 0.12;
    private static final double QUADRATIC_DRAG = 0.02;     // ~20 m/s top speed at 40 degrees of tilt
    private static final double LINEAR_DRAG = 0.08;
    private static final double MAX_SUBSTEP_S = 0.005;
    private static final double METRES_PER_DEG_LAT = 111_320.0;

    private final double lat0;
    private final double lon0;
    private final int cells;
    private final int capacityMah;

    // inputs (microseconds)
    private int roll = 1500, pitch = 1500, throttle = 1000, yaw = 1500;
    private int armChannel = 1000;
    private long lastInputNs;
    private boolean everReceived;

    // state
    private boolean armed;
    private boolean armSwitchWasHigh;
    private String armBlockReason = "";
    private double rollDeg, pitchDeg, yawDeg;
    private double east, north, alt;
    private double vEast, vNorth, vUp;
    private double usedMah, amps, volts;
    private long lastStepNs;

    FlightModel(double lat, double lon, int cells, int capacityMah) {
        this.lat0 = lat;
        this.lon0 = lon;
        this.cells = Math.max(1, cells);
        this.capacityMah = Math.max(50, capacityMah);
        this.volts = 4.2 * this.cells;
    }

    /** Called for every decoded control frame. {@code us} holds CH1..CH16 in microseconds (AETR order). */
    @Override
    public synchronized void onChannels(int[] us, long nowNs) {
        roll = us[0];
        pitch = us[1];
        throttle = us[2];
        yaw = us[3];
        armChannel = us[4];
        lastInputNs = nowNs;

        boolean armHigh = armChannel > 1500;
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

    /** Advances the simulation to {@code nowNs}; safe to call from several threads. */
    @Override
    public synchronized void advance(long nowNs) {
        if (lastStepNs == 0) {
            lastStepNs = nowNs;
            return;
        }
        double dt = (nowNs - lastStepNs) / 1e9;
        if (dt <= 0) return;
        lastStepNs = nowNs;
        dt = Math.min(dt, 0.5);

        if (armed && controlGapMs(nowNs) >= FAILSAFE_DROP_MS) {
            armed = false;              // Betaflight-style "Drop"
            armBlockReason = "RXLOSS";
        }
        while (dt > 1e-9) {
            double h = Math.min(dt, MAX_SUBSTEP_S);
            integrate(h);
            dt -= h;
        }
    }

    private void integrate(double h) {
        double t = armed ? clamp((throttle - 1000) / 1000.0, 0, 1) : 0;
        boolean resting = alt <= 0.001 && t < 0.3;

        // Angle mode: attitude follows the stick angle; level and still while resting on the ground.
        double targetRoll = armed && !resting ? norm(roll) * MAX_ANGLE_DEG : 0;
        double targetPitch = armed && !resting ? -norm(pitch) * MAX_ANGLE_DEG : 0;  // stick forward = nose down
        double k = 1 - Math.exp(-h / ATTITUDE_TAU_S);
        rollDeg += (targetRoll - rollDeg) * k;
        pitchDeg += (targetPitch - pitchDeg) * k;
        if (armed && !resting) {
            yawDeg = wrap180(yawDeg + norm(yaw) * MAX_YAW_RATE_DEG * h);
        }

        double[] up = bodyUp();
        double thrust = t * THRUST_TO_WEIGHT * G;
        double speed = Math.sqrt(vEast * vEast + vNorth * vNorth + vUp * vUp);
        double drag = QUADRATIC_DRAG * speed + LINEAR_DRAG;
        vEast += (thrust * up[0] - drag * vEast) * h;
        vNorth += (thrust * up[1] - drag * vNorth) * h;
        vUp += (thrust * up[2] - G - drag * vUp) * h;
        east += vEast * h;
        north += vNorth * h;
        alt += vUp * h;
        if (alt <= 0) {
            alt = 0;
            if (vUp < 0) vUp = 0;
            double friction = Math.exp(-h * 6);
            vEast *= friction;
            vNorth *= friction;
        }

        amps = armed ? 0.5 + t * 14.0 : 0.12;
        usedMah += amps * h / 3.6;
        double fraction = clamp(usedMah / capacityMah, 0, 1);
        volts = cells * (4.2 - 0.9 * fraction) - amps * 0.012 * cells;
    }

    /** Thrust direction (body up) in world east/north/up for the current yaw, pitch and roll. */
    private double[] bodyUp() {
        double y = Math.toRadians(yawDeg), p = Math.toRadians(pitchDeg), r = Math.toRadians(rollDeg);
        double[] right = {Math.cos(y), -Math.sin(y), 0};
        double[] fwd = {Math.sin(y), Math.cos(y), 0};
        // pitch about right: up1 = up*cos(p) - fwd*sin(p); roll about forward: up2 = up1*cos(r) + right*sin(r)
        double cp = Math.cos(p), sp = Math.sin(p), cr = Math.cos(r), sr = Math.sin(r);
        return new double[]{
                (-fwd[0] * sp) * cr + right[0] * sr,
                (-fwd[1] * sp) * cr + right[1] * sr,
                cp * cr};
    }

    @Override
    public synchronized Snapshot snapshot(long nowNs) {
        long gap = controlGapMs(nowNs);
        String mode = gap >= FAILSAFE_DISPLAY_MS ? "!FS!" : (armed ? "STAB" : "STAB*");
        int remaining = (int) Math.round(100 * (1 - clamp(usedMah / capacityMah, 0, 1)));
        double lat = lat0 + north / METRES_PER_DEG_LAT;
        double lon = lon0 + east / (METRES_PER_DEG_LAT * Math.max(0.01, Math.cos(Math.toRadians(lat0))));
        double groundSpeed = Math.sqrt(vEast * vEast + vNorth * vNorth);
        return new Snapshot(armed, mode, armBlockReason, rollDeg, pitchDeg, yawDeg, (yawDeg + 360) % 360, alt,
                groundSpeed, lat, lon, east, north, volts, amps, (int) usedMah, remaining, gap);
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
                    double eastM, double northM, double volts, double amps, int usedMah, int remainingPct,
                    long controlGapMs) {
    }
}
