package com.quadrofleet.sim;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.locks.LockSupport;

/**
 * Rigid-body quadcopter driven by Betaflight SITL's motor outputs, run in real time at 1 kHz. Each step
 * sends Betaflight a sensor packet (gyro, accelerometer, attitude, GPS position and velocity) on UDP
 * 9003; Betaflight answers with four motor commands on UDP 9002, the same exchange it uses with Gazebo.
 *
 * <p>The airframe is a generic 3-inch class quad (350 g, thrust-to-weight 8, hover near 30% throttle), close enough for
 * Betaflight's default tune to fly it. Frames: body FRD (x forward, y right, z down), world NED. Motor
 * order and spin directions are Betaflight's QUADX defaults (1 rear right, 2 front right, 3 rear left,
 * 4 front left, props in).
 */
final class QuadPhysics implements AutoCloseable {

    static final int STATE_PORT = 9003;   // to Betaflight
    static final int MOTOR_PORT = 9002;   // from Betaflight

    private static final double G = 9.80665;
    private static final double INFLOW_LOSS = 0.04;     // thrust lost per m/s of climb along the thrust axis
    private static final double DT = 0.001;
    private static final double CRASH_SPEED = 6.0;     // m/s into the ground
    private static final double GROUND_ELEVATION = 0.0;     // GPS altitude relative to takeoff; see BETAFLIGHT.md
    private static final double METRES_PER_DEG_LAT = 111_320.0;

    // the airframe (see Airframe); QUADX motor positions (x, y) in FRD and yaw torque sign per motor
    private final Airframe af;
    private final double MASS, MAX_THRUST, IXX, IYY, IZZ, YAW_TORQUE_PER_N, MOTOR_TAU, DRAG_LINEAR, DRAG_QUADRATIC,
            ROT_DAMPING, YAW_DAMPING, ROTOR_DRAG, CG_HEIGHT, VREF;
    private final double[] MX, MY;
    private volatile double windN, windE, gust;          // m/s; gust = random extra up to this much
    private static final double[] YAW_SIGN = {-1, 1, 1, -1};
    private volatile double yawTorqueSign = 1;          // -1 for props-out (reversed motor direction)

    private final double lat0, lon0;
    private final int cells, capacityMah;
    private final DatagramSocket stateSocket;          // null when driven through setMotorCommands (INAV)
    private final DatagramSocket motorSocket;
    private final InetSocketAddress stateDest;
    private final Thread stepThread, motorThread;
    private volatile boolean running = true;

    // motor commands from Betaflight, 0..1
    private final float[] command = new float[4];
    private volatile long lastMotorPacketNs;
    private volatile long motorPackets;

    // state, guarded by this
    private final double[] q = {1, 0, 0, 0};            // body FRD -> world NED
    private double pN, pE, pD, vN, vE, vD;
    private double wx, wy, wz;                          // body rates, rad/s
    private final double[] rpm = new double[4];         // 0..1
    private double simTime;
    private double gustN, gustE;                         // current gust, m/s (random walk)
    private final java.util.Random rnd = new java.util.Random(7);
    private double usedMah, amps, volts;
    private String event = "";
    private double[] lastAcc = {0, 0, -G};               // specific force from the last step, FRD
    private java.io.PrintWriter log;     // -Dsim.physicsLog=file.csv, for tuning
    private long eventNs;

    /** Linked to Betaflight SITL over its Gazebo UDP interface. */
    QuadPhysics(String bfHost, double lat, double lon, int cells, int capacityMah, Airframe af) throws SocketException {
        this(lat, lon, cells, capacityMah, true, bfHost, af);
    }

    /** No network link: motor commands come from {@link #setMotorCommands}, sensors from {@link #sensors()}. */
    QuadPhysics(double lat, double lon, int cells, int capacityMah, Airframe af) throws SocketException {
        this(lat, lon, cells, capacityMah, false, null, af);
    }

    private QuadPhysics(double lat, double lon, int cells, int capacityMah, boolean udp, String bfHost, Airframe af)
            throws SocketException {
        this.af = af;
        MASS = af.mass();
        MAX_THRUST = af.maxThrustPerMotor();
        IXX = af.ixx();
        IYY = af.iyy();
        IZZ = af.izz();
        YAW_TORQUE_PER_N = af.yawTorquePerN();
        MOTOR_TAU = af.motorTau();
        DRAG_LINEAR = af.dragLinear();
        DRAG_QUADRATIC = af.dragQuadratic();
        ROT_DAMPING = af.rotDamping();
        YAW_DAMPING = af.yawDamping();
        ROTOR_DRAG = af.rotorDrag();
        CG_HEIGHT = af.cgAboveProps();
        VREF = af.vrefPerCell() * Math.max(1, cells);
        MX = new double[]{-af.arm(), af.arm(), -af.arm(), af.arm()};
        MY = new double[]{af.arm(), af.arm(), -af.arm(), -af.arm()};
        this.lat0 = lat;
        this.lon0 = lon;
        this.cells = Math.max(1, cells);
        this.capacityMah = Math.max(50, capacityMah);
        this.volts = 4.2 * this.cells;
        if (udp) {
            this.stateSocket = new DatagramSocket();
            this.stateDest = new InetSocketAddress(bfHost, STATE_PORT);
            this.motorSocket = new DatagramSocket(null);
            motorSocket.setReuseAddress(true);
            motorSocket.bind(new InetSocketAddress(MOTOR_PORT));
            motorSocket.setSoTimeout(200);
        } else {
            this.stateSocket = null;
            this.stateDest = null;
            this.motorSocket = null;
        }
        String logPath = System.getProperty("sim.physicsLog");
        if (logPath != null) {
            try {
                log = new java.io.PrintWriter(new java.io.FileWriter(logPath), true);
                log.println("t,roll,pitch,yaw,alt,p,q,r,m1,m2,m3,m4,north,east");
            } catch (java.io.IOException e) {
                System.err.println("[physics] cannot write " + logPath + ": " + e.getMessage());
            }
        }
        stepThread = new Thread(this::stepLoop, "sim-physics");
        motorThread = new Thread(this::motorLoop, "sim-motors");
        stepThread.setDaemon(true);
        stepThread.setPriority(Thread.MAX_PRIORITY);
        motorThread.setDaemon(true);
    }

    /** --pace sleep: the physics thread at normal priority, as before the Windows timing change. */
    void normalPriority() {
        stepThread.setPriority(Thread.NORM_PRIORITY);   // Betaflight mode only now; INAV has no physics thread
    }

    void start() {
        if (motorSocket != null) motorThread.start();
        // INAV: no physics thread. The INAV link loop runs the due 1 ms steps itself just before each sensor
        // read (catchUp), so there is no second thread waking every millisecond or contending for the lock.
        // While INAV is disconnected (e.g. restarting after a config load) the quad simply pauses.
        if (stateSocket != null || (!inlineStepping && lockstepSteps == 0)) stepThread.start();
    }

    /** Motor commands 0..1 in Betaflight/INAV QUADX order, from a flight controller that is not on UDP. */
    void setMotorCommands(float[] c) {
        synchronized (this) {
            for (int i = 0; i < 4 && i < c.length; i++) command[i] = c[i];
        }
        lastMotorPacketNs = System.nanoTime();
        motorPackets++;
    }

    /** Props-out (reversed motor direction) reverses the frame's reaction torque. */
    void setPropsOut(boolean propsOut) {
        yawTorqueSign = propsOut ? -1 : 1;
    }

    /** What an IMU, baro and GPS on the quad would read now. Frames: body FRD, world NED. */
    record Sensors(double gyroP, double gyroQ, double gyroR, double accX, double accY, double accZ,
                   double rollDeg, double pitchDeg, double headingDeg, double lat, double lon, double altM,
                   double vN, double vE, double vD, double pressurePa, double volts) {
    }

    /**
     * INAV only. false (default): the physics runs on its own 1 ms thread, as on Friday Dec 11 morning; robust
     * on a busy PC (the quad keeps moving smoothly even when INAV stalls). true (--dynamics): the INAV loop
     * steps the physics just before each sensor read, so INAV always sees current data; more faithful, but
     * on a starved PC every INAV stall becomes a jump.
     */
    volatile boolean inlineStepping;
    /**
     * INAV, lockstep (> 0): the world advances exactly this many 1 ms steps per exchange with INAV, and not
     * at all between them. A stalled INAV sees a frozen world, so stalls can't flip the quad; on a PC that
     * can't keep up the sim simply runs slower than real time.
     */
    volatile int lockstepSteps;

    synchronized void stepFixed(int n) {
        for (int i = 0; i < n; i++) step();
    }

    synchronized Sensors sensors() {
        if (stateSocket == null && inlineStepping) catchUp();
        double w = q[0], x = q[1], y = q[2], z = q[3];
        double roll = Math.toDegrees(Math.atan2(2 * (w * x + y * z), 1 - 2 * (x * x + y * y)));
        double pitch = Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, 2 * (w * y - z * x)))));
        double yaw = Math.toDegrees(Math.atan2(2 * (w * z + x * y), 1 - 2 * (y * y + z * z)));
        double lat = lat0 + pN / METRES_PER_DEG_LAT;
        double lon = lon0 + pE / (METRES_PER_DEG_LAT * Math.max(0.01, Math.cos(Math.toRadians(lat0))));
        double alt = GROUND_ELEVATION - pD;
        return new Sensors(Math.toDegrees(wx), Math.toDegrees(wy), Math.toDegrees(wz), lastAcc[0], lastAcc[1], lastAcc[2],
                roll, pitch, (yaw + 360) % 360, lat, lon, -pD, vN, vE, vD,
                101325.0 * Math.pow(1.0 - 2.25577e-5 * alt, 5.25588), volts);
    }

    /** Puts the quad back on the pad, level, motors stopped. */
    Airframe airframe() {
        return af;
    }

    /** Steady wind blowing FROM fromDeg (0 = from the north) plus random gusts of up to about gust m/s. */
    void setWind(double speed, double fromDeg, double gust) {
        windN = -speed * Math.cos(Math.toRadians(fromDeg));
        windE = -speed * Math.sin(Math.toRadians(fromDeg));
        this.gust = Math.max(0, gust);
    }

    String windText() {
        double s = Math.hypot(windN, windE);
        if (s < 0.05 && gust == 0) return "calm";
        double from = (Math.toDegrees(Math.atan2(-windE, -windN)) + 360) % 360;
        return String.format(java.util.Locale.ROOT, "%.1f m/s from %03.0f deg%s", s, from,
                gust > 0 ? String.format(java.util.Locale.ROOT, ", gusts +%.1f", gust) : "");
    }

    synchronized void reset() {
        q[0] = 1;
        q[1] = q[2] = q[3] = 0;
        pN = pE = pD = vN = vE = vD = wx = wy = wz = 0;
        java.util.Arrays.fill(rpm, 0);
        event = "";
    }

    /** True if Betaflight has answered within the last second. */
    boolean betaflightAlive() {
        return motorPackets > 0 && System.nanoTime() - lastMotorPacketNs < 1_000_000_000L;
    }

    long motorPackets() {
        return motorPackets;
    }

    synchronized float[] motorCommands() {
        return command.clone();
    }

    private void motorLoop() {
        byte[] buf = new byte[64];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        while (running) {
            try {
                p.setLength(buf.length);
                motorSocket.receive(p);
            } catch (SocketTimeoutException e) {
                continue;
            } catch (Exception e) {
                if (running) System.err.println("\n[physics] motor receive: " + e.getMessage());
                continue;
            }
            if (p.getLength() < 16) continue;
            synchronized (this) {
                for (int i = 0; i < 4; i++) command[i] = bb.getFloat(i * 4);
            }
            lastMotorPacketNs = System.nanoTime();
            motorPackets++;
        }
    }

    private long nextStepNs;                             // INAV mode: real time the physics has reached

    /**
     * Runs the 1 ms steps that are due by now (INAV mode). Called before every sensor read, so the data INAV
     * gets is current even if this machine's scheduler wakes the physics thread late (Windows).
     */
    private synchronized void catchUp() {
        long now = System.nanoTime();
        if (nextStepNs == 0 || now - nextStepNs > 100_000_000L) nextStepNs = now;   // start, or far behind
        long stepNs = (long) (DT * 1e9);
        int steps = 0;
        while (now - nextStepNs >= 0 && steps < 200) {
            step();
            nextStepNs += stepNs;
            steps++;
        }
    }

    private void stepLoop() {
        if (stateSocket == null && inlineStepping) {     // (not started in this mode; kept for clarity)
            while (running) {
                catchUp();
                LockSupport.parkNanos(1_000_000L);
            }
            return;
        }
        long next = System.nanoTime();
        long stepNs = (long) (DT * 1e9);
        byte[] out = new byte[18 * 8];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        DatagramPacket packet = stateDest == null ? null : new DatagramPacket(out, out.length, stateDest);
        while (running) {
            long now = System.nanoTime();
            if (now - next > 100_000_000L) next = now;    // fell far behind (debugger, sleep): don't catch up
            int steps = 0;
            while (now - next >= 0 && steps < 20) {
                double[] sensors = step();
                if (stateSocket != null) {
                    fillState(bb, sensors);
                    try {
                        stateSocket.send(packet);
                    } catch (Exception e) {
                        if (running) System.err.println("\n[physics] state send: " + e.getMessage());
                    }
                }
                next += stepNs;
                steps++;
            }
            LockSupport.parkNanos(Math.max(50_000, next - System.nanoTime()));
        }
    }

    /** One 1 ms step. Returns the accelerometer reading (specific force, FRD). */
    /** INAV: the MSP link is up (set by InavAircraft). A silent FC on a live link is stalled, not gone. */
    volatile boolean fcLinkUp;

    private synchronized double[] step() {
        if (stateSocket == null && lockstepSteps == 0 && fcLinkUp && motorPackets > 0 && !betaflightAlive()) {
            return lastAcc.clone();                      // INAV stalled mid-flight: freeze, don't teleport
        }
        boolean lockstepLive = stateSocket == null && lockstepSteps > 0 && fcLinkUp && motorPackets > 0;
        if (!betaflightAlive() && !lockstepLive) {
            // No Betaflight: wait on the pad. SITL takes its GPS origin from the first packet it gets after
            // starting, so this must be the takeoff point.
            if (pN != 0 || pE != 0 || pD != 0 || vN != 0 || vE != 0 || vD != 0) reset();
            java.util.Arrays.fill(command, 0f);
        }
        double totalThrust = 0, tx = 0, ty = 0, tz = 0;
        double k = 1 - Math.exp(-DT / MOTOR_TAU);
        double[][] r0 = rotation();
        // climbing along the thrust axis lowers the props' angle of attack: thrust falls (and rises in descent)
        double axialClimb = -(r0[0][2] * vN + r0[1][2] * vE + r0[2][2] * vD);
        double inflow = Math.max(0.5, Math.min(1.3, 1 - INFLOW_LOSS * axialClimb));
        double vScale = af.voltageScaling() ? Math.pow(Math.max(0, volts) / VREF, 2) : 1;
        double rpmExp = af.thrustExp() / 2;               // rpm^2 = cmd^thrustExp
        for (int i = 0; i < 4; i++) {
            double c = Math.max(0, Math.min(1, command[i]));
            rpm[i] += (Math.pow(c, rpmExp) - rpm[i]) * k;
            double t = MAX_THRUST * rpm[i] * rpm[i] * inflow * vScale;
            totalThrust += t;
            tx += -MY[i] * t;          // r x F with F = (0, 0, -t)
            ty += MX[i] * t;
            tz += yawTorqueSign * YAW_SIGN[i] * YAW_TORQUE_PER_N * t;
        }

        // Props moving sideways through the air make drag at the prop plane. Below a high centre of gravity
        // (top heavy) that also tips the quad: forward flight pushes the nose down, braking pitches it up.
        double airN = vN - windN - gustN, airE = vE - windE - gustE, airD = vD;
        double rotorFx = 0, rotorFy = 0;
        if (ROTOR_DRAG > 0) {
            double bx = r0[0][0] * airN + r0[1][0] * airE + r0[2][0] * airD;   // body-frame airflow
            double by = r0[0][1] * airN + r0[1][1] * airE + r0[2][1] * airD;
            rotorFx = -ROTOR_DRAG * bx;
            rotorFy = -ROTOR_DRAG * by;
            tx += -CG_HEIGHT * rotorFy;                  // r = (0, 0, +h) (props below the CG, FRD), r x F
            ty += CG_HEIGHT * rotorFx;
        }

        // rotational dynamics (Euler's equations, diagonal inertia)
        double ax = (tx - (IZZ - IYY) * wy * wz - ROT_DAMPING * wx) / IXX;
        double ay = (ty - (IXX - IZZ) * wz * wx - ROT_DAMPING * wy) / IYY;
        double az = (tz - (IYY - IXX) * wx * wy - YAW_DAMPING * wz) / IZZ;
        wx += ax * DT;
        wy += ay * DT;
        wz += az * DT;
        integrateAttitude();

        // translational dynamics in NED
        double[][] r = rotation();
        double fN = -r[0][2] * totalThrust, fE = -r[1][2] * totalThrust, fD = -r[2][2] * totalThrust + MASS * G;
        double speed = Math.sqrt(airN * airN + airE * airE + airD * airD);
        double drag = DRAG_LINEAR + DRAG_QUADRATIC * speed;
        fN -= drag * airN;
        fE -= drag * airE;
        fD -= drag * airD;
        fN += r[0][0] * rotorFx + r[0][1] * rotorFy;     // prop drag, body -> NED
        fE += r[1][0] * rotorFx + r[1][1] * rotorFy;
        fD += r[2][0] * rotorFx + r[2][1] * rotorFy;
        double oldN = vN, oldE = vE, oldD = vD;
        vN += fN / MASS * DT;
        vE += fE / MASS * DT;
        vD += fD / MASS * DT;
        pN += vN * DT;
        pE += vE * DT;
        pD += vD * DT;

        if (pD >= 0) {                                   // on or into the ground
            if (vD > CRASH_SPEED) {
                event = String.format(java.util.Locale.ROOT, "CRASH at %.1f m/s", vD);
                eventNs = System.nanoTime();
            }
            pD = 0;
            if (vD > 0) vD = 0;
            if (totalThrust < 0.9 * MASS * G) {
                // resting: sits level on its feet and slides to a stop
                double f = Math.exp(-DT * 8);
                vN *= f;
                vE *= f;
                levelKeepYaw();
                wx = wy = 0;
                wz *= Math.exp(-DT * 20);
            }
        }

        simTime += DT;
        if (gust > 0) {                                  // gusts: a slow random walk, up to about 'gust' m/s
            double s = gust * Math.sqrt(DT) * 0.8;
            gustN += -gustN * DT * 0.5 + rnd.nextGaussian() * s;
            gustE += -gustE * DT * 0.5 + rnd.nextGaussian() * s;
        } else {
            gustN = gustE = 0;
        }
        if (log != null && Math.round(simTime * 1000) % 10 == 0) {
            double w = q[0], x = q[1], y = q[2], z = q[3];
            log.printf(java.util.Locale.ROOT, "%.3f,%.2f,%.2f,%.1f,%.2f,%.1f,%.1f,%.1f,%.3f,%.3f,%.3f,%.3f,%.2f,%.2f%n", simTime,
                    Math.toDegrees(Math.atan2(2 * (w * x + y * z), 1 - 2 * (x * x + y * y))),
                    Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, 2 * (w * y - z * x))))),
                    Math.toDegrees(Math.atan2(2 * (w * z + x * y), 1 - 2 * (y * y + z * z))), -pD,
                    Math.toDegrees(wx), Math.toDegrees(wy), Math.toDegrees(wz), command[0], command[1], command[2], command[3], pN, pE);
        }
        double hoverTf = Math.pow(af.hoverCmd(), af.thrustExp()), load = 0;
        for (double v : rpm) load += Math.pow(v * v / hoverTf, af.currentExp()) / 4;   // thrust relative to hover
        amps = af.idleAmps() + af.hoverMotorAmps() * load;
        usedMah += amps * DT / 3.6;
        double fraction = Math.min(1.2, usedMah / capacityMah);
        // resting voltage: 4.2 V full, about 3.7 V at 80% used, falls off quickly after that
        double rest = fraction < 0.85 ? 4.2 - 0.6 * fraction : 3.69 - 3.0 * (fraction - 0.85);
        volts = Math.max(0, cells * Math.max(2.5, rest) - amps * af.ohmsPerCell() * cells);

        // accelerometer: specific force = R^T (a - g), from the velocity change actually applied
        double aN = (vN - oldN) / DT, aE = (vE - oldE) / DT, aD = (vD - oldD) / DT - G;
        return lastAcc = new double[]{
                r[0][0] * aN + r[1][0] * aE + r[2][0] * aD,
                r[0][1] * aN + r[1][1] * aE + r[2][1] * aD,
                r[0][2] * aN + r[1][2] * aE + r[2][2] * aD};
    }

    private void integrateAttitude() {
        double w = q[0], x = q[1], y = q[2], z = q[3];
        double h = 0.5 * DT;
        q[0] = w + h * (-x * wx - y * wy - z * wz);
        q[1] = x + h * (w * wx + y * wz - z * wy);
        q[2] = y + h * (w * wy - x * wz + z * wx);
        q[3] = z + h * (w * wz + x * wy - y * wx);
        normalize();
    }

    private void levelKeepYaw() {
        double yaw = Math.atan2(2 * (q[0] * q[3] + q[1] * q[2]), 1 - 2 * (q[2] * q[2] + q[3] * q[3]));
        q[0] = Math.cos(yaw / 2);
        q[1] = 0;
        q[2] = 0;
        q[3] = Math.sin(yaw / 2);
    }

    private void normalize() {
        double n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        for (int i = 0; i < 4; i++) q[i] /= n;
    }

    /** Body (FRD) to world (NED) rotation matrix. */
    private double[][] rotation() {
        return rotation(q[0], q[1], q[2], q[3]);
    }

    private static double[][] rotation(double w, double x, double y, double z) {
        return new double[][]{
                {1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y)},
                {2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x)},
                {2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y)}};
    }

    /**
     * Betaflight's fdm_packet in its Gazebo layout (ENABLE_GAZEBO_BRIDGE): gyro and accelerometer in an
     * FRD sensor frame; attitude as the FLU-body to ENU-world quaternion conjugated by Rx(pi); position as
     * longitude, latitude, altitude, mirrored about the first packet (Betaflight mirrors it back); ENU velocity.
     */
    private synchronized void fillState(ByteBuffer bb, double[] acc) {
        bb.clear();
        bb.putDouble(simTime);
        bb.putDouble(wx).putDouble(wy).putDouble(wz);
        bb.putDouble(acc[0]).putDouble(acc[1]).putDouble(acc[2]);

        // M = A * R * B with A: NED -> ENU and B: FLU -> FRD
        double[][] r = rotation();
        double[][] m = new double[3][3];
        double[][] a = {{0, 1, 0}, {1, 0, 0}, {0, 0, -1}};
        double[] b = {1, -1, -1};
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                double s = 0;
                for (int k = 0; k < 3; k++) s += a[i][k] * r[k][j];
                m[i][j] = s * b[j];
            }
        }
        double[] mq = quaternion(m);
        bb.putDouble(mq[0]).putDouble(mq[1]).putDouble(-mq[2]).putDouble(-mq[3]);

        bb.putDouble(vE).putDouble(vN).putDouble(-vD);
        double dLat = pN / METRES_PER_DEG_LAT;
        double dLon = pE / (METRES_PER_DEG_LAT * Math.max(0.01, Math.cos(Math.toRadians(lat0))));
        bb.putDouble(lon0 - dLon).putDouble(lat0 - dLat).putDouble(GROUND_ELEVATION - pD);
        bb.putDouble(101325.0 * Math.pow(1.0 - 2.25577e-5 * (GROUND_ELEVATION - pD), 5.25588));
    }

    private static double[] quaternion(double[][] m) {
        double tr = m[0][0] + m[1][1] + m[2][2];
        double w, x, y, z;
        if (tr > 0) {
            double s = Math.sqrt(tr + 1.0) * 2;
            w = 0.25 * s;
            x = (m[2][1] - m[1][2]) / s;
            y = (m[0][2] - m[2][0]) / s;
            z = (m[1][0] - m[0][1]) / s;
        } else if (m[0][0] > m[1][1] && m[0][0] > m[2][2]) {
            double s = Math.sqrt(1.0 + m[0][0] - m[1][1] - m[2][2]) * 2;
            w = (m[2][1] - m[1][2]) / s;
            x = 0.25 * s;
            y = (m[0][1] + m[1][0]) / s;
            z = (m[0][2] + m[2][0]) / s;
        } else if (m[1][1] > m[2][2]) {
            double s = Math.sqrt(1.0 + m[1][1] - m[0][0] - m[2][2]) * 2;
            w = (m[0][2] - m[2][0]) / s;
            x = (m[0][1] + m[1][0]) / s;
            y = 0.25 * s;
            z = (m[1][2] + m[2][1]) / s;
        } else {
            double s = Math.sqrt(1.0 + m[2][2] - m[0][0] - m[1][1]) * 2;
            w = (m[1][0] - m[0][1]) / s;
            x = (m[0][2] + m[2][0]) / s;
            y = (m[1][2] + m[2][1]) / s;
            z = 0.25 * s;
        }
        return new double[]{w, x, y, z};
    }

    /** Truth for the video and telemetry. */
    synchronized FlightModel.Snapshot snapshot(boolean armed, String mode, String armBlock, long controlGapMs) {
        double w = q[0], x = q[1], y = q[2], z = q[3];
        double roll = Math.toDegrees(Math.atan2(2 * (w * x + y * z), 1 - 2 * (x * x + y * y)));
        double pitch = Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, 2 * (w * y - z * x)))));
        double yaw = Math.toDegrees(Math.atan2(2 * (w * z + x * y), 1 - 2 * (y * y + z * z)));
        double lat = lat0 + pN / METRES_PER_DEG_LAT;
        double lon = lon0 + pE / (METRES_PER_DEG_LAT * Math.max(0.01, Math.cos(Math.toRadians(lat0))));
        int remaining = (int) Math.round(100 * (1 - Math.min(1, usedMah / capacityMah)));
        return new FlightModel.Snapshot(armed, mode, armBlock, roll, pitch, yaw, (yaw + 360) % 360, -pD,
                Math.sqrt(vN * vN + vE * vE), lat, lon, pE, pN, volts, amps, (int) usedMah, remaining, controlGapMs);
    }

    /** The last crash message, for up to 5 s after it happened. */
    synchronized String recentEvent() {
        return !event.isEmpty() && System.nanoTime() - eventNs < 5_000_000_000L ? event : "";
    }

    @Override
    public void close() {
        running = false;
        if (log != null) log.close();
        if (stateSocket != null) stateSocket.close();
        if (motorSocket != null) motorSocket.close();
    }
}
