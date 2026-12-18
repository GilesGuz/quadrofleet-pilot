package com.quadrofleet.sim;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * INAV SITL in the loop, through INAV's own simulator interface (MSP_SIMULATOR, the one INAV's X-Plane
 * plugin uses), so the same code can later drive a real INAV flight controller over USB.
 *
 * <p>SITL is started without a simulator ("configurator only"). Its UART2 (TCP 5761) carries MSP: every
 * cycle the simulator sends gyro, accelerometer, attitude, baro, GPS and battery, and reads the mixer's
 * motor outputs back. Its UART3 (TCP 5762) is a CRSF receiver port: what the drone bridge writes to the FC
 * UART goes there byte for byte, and INAV's own CRSF telemetry comes back on it and is passed on to the
 * station, as the SSC30KQ does. INAV's UART1 (TCP 5760) stays free for the INAV Configurator.
 */
final class InavAircraft implements SitlAircraft, TelemetrySource {

    static final int MSP_PORT = 5761;   // SITL UART2
    static final int RX_PORT = 5762;    // SITL UART3

    private static final int MSP_SIMULATOR = 0x201F;
    private static final int MSP_MOTOR = 104;
    private static final int MSP2_INAV_STATUS = 0x2000;
    private static final int MSP2_COMMON_SETTING = 0x1003;
    private static final int MSP_SENSOR_STATUS = 151;
    private static final int MSP_BOXIDS = 119;
    private static final int MSP_RAW_GPS = 106;
    private static final int ARMED_BIT = 1 << 2;
    private static final int ARMING_DISABLED_ALL = 0x7FFDFFC0;   // bits 6..30 except 17 (fc/runtime_config.h)
    // permanent box IDs (fc/fc_msp_box.c)
    private static final int BOX_ANGLE = 1, BOX_HORIZON = 2, BOX_NAV_ALTHOLD = 3, BOX_NAV_RTH = 10,
            BOX_NAV_POSHOLD = 11, BOX_MANUAL = 12, BOX_FAILSAFE = 27, BOX_NAV_WP = 28, BOX_AIRMODE = 29,
            BOX_HOME_RESET = 30, BOX_NAV_COURSE_HOLD = 45, BOX_NAV_CRUISE = 53, BOX_ANGLE_HOLD = 64;
    private static final int ARMING_DISABLED_SENSORS_CALIBRATING = 1 << 9;
    private static final String[] SENSOR_NAMES = {"gyro", "acc", "mag", "baro", "gps", "rangefinder", "pitot", "opflow"};
    private static final String[] SENSOR_STATES = {"none", "ok", "unavailable", "unhealthy"};
    private static final int SIMULATOR_MSP_VERSION = 2;
    private static final int HITL_ENABLE = 1, HITL_SIMULATE_BATTERY = 1 << 1, HITL_MUTE_BEEPER = 1 << 2,
            HITL_HAS_NEW_GPS_DATA = 1 << 4, HITL_EXT_BATTERY_VOLTAGE = 1 << 5;
    private static final int GPS_FIX_3D = 2;
    private long lockstepCarryNs;
    private boolean externalRc;
    private final long cycleNs;                          // sensor/motor exchange period (--inav-hz, default 500)
    private volatile double worstGapMs, lastWorstGapMs;
    private static final long GPS_NS = 100_000_000;      // 10 Hz

    /** INAV 8 armingFlags bits that block arming (fc/runtime_config.h). */
    private static final String[] ARMING_FLAGS = new String[32];

    static {
        String[][] f = {{"6", "GEOZONE"}, {"7", "FAILSAFE"}, {"8", "NOT_LEVEL"}, {"9", "CALIBRATING"},
                {"10", "OVERLOAD"}, {"11", "NAV_UNSAFE"}, {"12", "COMPASS_CAL"}, {"13", "ACC_CAL"},
                {"14", "ARM_SWITCH"}, {"15", "HW_FAILURE"}, {"16", "BOXFAILSAFE"}, {"18", "RC_LINK"},
                {"19", "THROTTLE"}, {"20", "CLI"}, {"21", "CMS_MENU"}, {"22", "OSD_MENU"},
                {"23", "ROLLPITCH_NOT_CENTERED"}, {"24", "SERVO_AUTOTRIM"}, {"25", "OOM"},
                {"26", "INVALID_SETTING"}, {"27", "PWM_OUTPUT"}, {"28", "NO_PREARM"}, {"29", "DSHOT_BEEPER"},
                {"30", "LANDING_DETECTED"}};
        for (String[] e : f) ARMING_FLAGS[Integer.parseInt(e[0])] = e[1];
    }

    private final QuadPhysics physics;
    private final String host;
    private final Consumer<String> say;
    private final Thread mspThread, rxThread;
    private volatile boolean running = true;
    private final ConcurrentLinkedQueue<byte[]> telemetryOut = new ConcurrentLinkedQueue<>();

    // RX port, guarded by rxLock
    private final Object rxLock = new Object();
    private OutputStream rxOut;

    private volatile boolean mspConnected;
    private volatile boolean armed;
    private volatile int armingFlags;
    private volatile String flightModeText = "";
    // Freshness, per INAV connection: CRSF telemetry is only made from data INAV actually answered with
    // recently. A frozen or reconnecting INAV sends nothing, like a frozen FC (GPT review #3).
    private volatile long lastExchangeNs;
    private volatile long lastStatusNs;
    private static final long STALE_NS = 300_000_000L;
    private volatile long lastModeNs;
    private volatile long lastChannelsNs;
    private volatile long cycles;
    private volatile double cycleHz;
    private volatile float[] lastMotorUs = new float[4];
    private volatile String lastError = "";
    private volatile String sensorProblems = "";
    private volatile int[] boxIds = new int[0];          // permanent box ID for each bit of the active-mode mask
    private volatile byte[] activeModes = new byte[0];
    private volatile int gpsFixType, gpsSats;
    private volatile boolean extraArmingSafety = true;    // nav_extra_arming_safety != ON (see modeText)
    private volatile boolean gpsFeature = true;
    private volatile long lastRealTelemetryNs;
    private long telemetryTick;
    private volatile List<String> pendingConfig;
    private int configAttempts;
    private volatile boolean configConfirmed;   // the quad's settings were applied and saved this run  // CLI lines applied over the MSP port at the next connect

    InavAircraft(SimConfig cfg, Consumer<String> say) throws SocketException {
        this.physics = new QuadPhysics(cfg.lat, cfg.lon, cfg.cells, cfg.capacityMah,
                cfg.airframe(cfg.dynamics ? Airframe.MICRO25 : Airframe.GENERIC));
        this.physics.inlineStepping = cfg.dynamics;
        this.cycleNs = (long) (1e9 / Math.max(50, Math.min(1000, cfg.inavHz)));
        if (!cfg.dynamics && !"thread".equals(cfg.physicsMode)) {
            this.physics.lockstepSteps = (int) Math.max(1, Math.round(cycleNs / 1e6));   // 4 at 250 Hz
        }
        Pace.init(cfg.paceSpin);
        if (!cfg.paceSpin) physics.normalPriority();
        this.host = cfg.inavHost;
        this.externalRc = cfg.externalRc;
        this.say = say;
        mspThread = new Thread(this::mspLoop, "sim-inav-msp");
        rxThread = new Thread(this::rxLoop, "sim-inav-rx");
        mspThread.setDaemon(true);
        if (cfg.paceSpin) mspThread.setPriority(Thread.MAX_PRIORITY);   // its timing is what INAV's loop sees
        say.accept("INAV mode: " + (cfg.dynamics ? "--dynamics (2.5\" model, physics in the INAV loop)"
                : physics.lockstepSteps > 0 ? "interop (generic quad, lockstep: the world waits for INAV; --dynamics for the 2.5\" model)"
                : "interop (generic quad, own physics thread)")
                + ", " + cfg.inavHz + " Hz, " + (cfg.paceSpin ? "spin" : "sleep") + " timing");
        rxThread.setDaemon(true);
    }

    void start() {
        physics.start();
        mspThread.start();
        if (externalRc) {
            say.accept("INAV receiver port (tcp " + RX_PORT + ") left to external camera software (--rc external)");
        } else {
            rxThread.start();
        }
    }

    /** Applies CLI lines (see InavConfig) over the MSP port at the next connect; INAV saves and restarts. */
    void applyConfig(List<String> lines) {
        pendingConfig = lines;
    }

    @Override
    public void reset() {
        physics.reset();
    }

    // ---- RC in, telemetry out: the FC UART -------------------------------------------------------------

    @Override
    public void onChannels(int[] us, long nowNs) {
        if (!running) return;
        lastChannelsNs = nowNs;
        writeRc(us);
    }

    private void writeRc(int[] us) {
        byte[] frame = crsfChannels(us);
        synchronized (rxLock) {
            if (rxOut == null) return;
            try {
                rxOut.write(frame);
                rxOut.flush();
            } catch (IOException e) {
                rxOut = null;
            }
        }
    }

    /** True while INAV itself sends CRSF telemetry (a real FC, or a SITL built with CRSF telemetry). */
    private boolean realTelemetry() {
        return lastRealTelemetryNs != 0 && System.nanoTime() - lastRealTelemetryNs < 2_000_000_000L;
    }

    /**
     * INAV's own CRSF frames when it sends them. Stock INAV SITL is built without CRSF telemetry
     * (target/SITL/target.h: #undef USE_TELEMETRY_CRSF), so otherwise the frames are made here from what
     * INAV reports over MSP, with the flight-mode text worked out exactly as INAV's telemetry/crsf.c does.
     * Called by the telemetry sender every 50 ms.
     */
    @Override
    public List<byte[]> drainTelemetry() {
        List<byte[]> out = new ArrayList<>();
        byte[] f;
        while ((f = telemetryOut.poll()) != null) out.add(f);
        if (realTelemetry() || !mspConnected) return out;
        long now = System.nanoTime();
        if (lastExchangeNs == 0 || now - lastExchangeNs > STALE_NS) return out;   // INAV stalled: send nothing
        FlightModel.Snapshot snap = physics.snapshot(armed, "", "", 0);   // same conventions as the other modes
        out.add(CrsfTelemetry.attitude(Math.toRadians(snap.pitchDeg()), Math.toRadians(snap.rollDeg()),
                Math.toRadians(snap.yawDeg())));
        if (telemetryTick % 4 == 0) {
            // the mode only from a status INAV gave on this connection, within the last 300 ms
            if (lastStatusNs != 0 && now - lastStatusNs <= STALE_NS) out.add(CrsfTelemetry.flightMode(modeText()));
            if (gpsFeature) {
                out.add(CrsfTelemetry.gps(snap.lat(), snap.lon(), snap.speedMs() * 3.6, snap.headingDeg(),
                        snap.altM(), gpsSats));
            }
        }
        if (telemetryTick % 10 == 0) {
            out.add(CrsfTelemetry.battery(snap.volts(), snap.amps(), snap.usedMah(), snap.remainingPct()));
        }
        telemetryTick++;
        return out;
    }

    private boolean modeActive(int permanentId) {
        int[] ids = boxIds;
        byte[] m = activeModes;
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] == permanentId) return i / 8 < m.length && (m[i / 8] & (1 << (i % 8))) != 0;
        }
        return false;
    }

    /** INAV 8 telemetry/crsf.c crsfFrameFlightMode(), from the state INAV reports over MSP. */
    String modeText() {
        int flags = armingFlags;
        if ((flags & ARMED_BIT) != 0) {
            String m = modeActive(BOX_AIRMODE) ? "AIR" : "ACRO";
            if (modeActive(BOX_FAILSAFE)) m = "!FS!";
            else if (modeActive(BOX_HOME_RESET) && !modeActive(BOX_NAV_RTH) && !modeActive(BOX_NAV_WP)) m = "HRST";
            else if (modeActive(BOX_MANUAL)) m = "MANU";
            else if (modeActive(BOX_NAV_RTH)) m = "RTH";
            else if (modeActive(BOX_NAV_POSHOLD)) m = "HOLD";
            else if (modeActive(BOX_NAV_CRUISE)) m = "CRUZ";
            else if (modeActive(BOX_NAV_COURSE_HOLD)) m = "CRSH";
            else if (modeActive(BOX_NAV_WP)) m = "WP";
            else if (modeActive(BOX_NAV_ALTHOLD)) m = "AH";
            else if (modeActive(BOX_ANGLE)) m = "ANGL";
            else if (modeActive(BOX_HORIZON)) m = "HOR";
            else if (modeActive(BOX_ANGLE_HOLD)) m = "ANGH";
            return m;
        }
        // GPS_FIX_HOME is not reported over MSP; INAV sets home while disarmed as soon as it has a fix,
        // so a 3D fix stands in for it here.
        if (gpsFeature && extraArmingSafety && (gpsFixType < 2 || gpsSats < 6)) return "WAIT";
        if ((flags & ARMING_DISABLED_ALL) != 0) return "!ERR";
        return "OK";
    }

    private void rxLoop() {
        while (running) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, RX_PORT), 1000);
                s.setTcpNoDelay(true);
                s.setSoTimeout(500);
                synchronized (rxLock) {
                    rxOut = s.getOutputStream();
                }
                InputStream in = s.getInputStream();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[512];
                while (running) {
                    int n;
                    try {
                        n = in.read(chunk);
                    } catch (SocketTimeoutException e) {
                        synchronized (rxLock) {
                            if (rxOut == null) break;
                        }
                        continue;
                    }
                    if (n < 0) break;
                    buf.write(chunk, 0, n);
                    byte[] data = buf.toByteArray();
                    int used = parseTelemetry(data);
                    buf.reset();
                    buf.write(data, used, data.length - used);
                }
            } catch (IOException e) {
                // SITL not running (yet), or restarting after a save
            } finally {
                synchronized (rxLock) {
                    rxOut = null;
                }
            }
            sleep(1000);
        }
    }

    /** Splits CRSF frames out of the UART stream; returns how many bytes were used. */
    private int parseTelemetry(byte[] d) {
        int i = 0;
        while (i + 2 <= d.length) {
            int len = d[i + 1] & 0xFF;
            if (len < 2 || len > 62) {
                i++;                                           // not a frame start
                continue;
            }
            if (i + 2 + len > d.length) break;                // incomplete
            byte[] frame = java.util.Arrays.copyOfRange(d, i, i + 2 + len);
            if (crc8(frame, 2, frame.length - 1) == frame[frame.length - 1]) {
                lastRealTelemetryNs = System.nanoTime();
                telemetryOut.add(frame);
                while (telemetryOut.size() > 200) telemetryOut.poll();
                if ((frame[2] & 0xFF) == 0x21) {               // flight mode text
                    int end = 3;
                    while (end < frame.length - 1 && frame[end] != 0) end++;
                    flightModeText = new String(frame, 3, end - 3, StandardCharsets.US_ASCII);
                    lastModeNs = System.nanoTime();
                }
                i += 2 + len;
            } else {
                i++;
            }
        }
        return i;
    }

    static byte[] crsfChannels(int[] us) {
        byte[] f = new byte[26];
        f[0] = (byte) 0xC8;
        f[1] = 24;
        f[2] = 0x16;
        long bits = 0;
        int nbits = 0, pos = 3;
        for (int ch = 0; ch < 16; ch++) {
            int v = ch < us.length ? us[ch] : 1500;
            int ticks = (int) Math.round((v - 1500) * 8 / 5.0 + 992);
            bits |= (long) Math.max(0, Math.min(2047, ticks)) << nbits;
            nbits += 11;
            while (nbits >= 8) {
                f[pos++] = (byte) bits;
                bits >>>= 8;
                nbits -= 8;
            }
        }
        f[25] = crc8(f, 2, 25);
        return f;
    }

    private static byte crc8(byte[] d, int from, int to) {
        int c = 0;
        for (int i = from; i < to; i++) {
            c ^= d[i] & 0xFF;
            for (int k = 0; k < 8; k++) c = (c & 0x80) != 0 ? ((c << 1) ^ 0xD5) & 0xFF : (c << 1) & 0xFF;
        }
        return (byte) c;
    }

    // ---- sensors in, motors out: MSP_SIMULATOR -----------------------------------------------------------

    private void mspLoop() {
        while (running) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, MSP_PORT), 1000);
                s.setTcpNoDelay(true);
                s.setSoTimeout(3000);
                // buffered: a reply is read byte by byte, one socket call per byte without this
                Msp msp = new Msp(new java.io.BufferedInputStream(s.getInputStream(), 4096), s.getOutputStream());
                List<String> cfg = pendingConfig;
                if (cfg != null) {
                    pendingConfig = null;
                    boolean ok = false;
                    try {
                        ok = runCli(s, cfg);
                    } finally {
                        // keep the settings pending until INAV has taken them (GPT review: a timeout used to
                        // leave the run on unverified settings without saying so)
                        if (ok) {
                            configAttempts = 0;
                            configConfirmed = true;
                        } else if (++configAttempts < 3) {
                            pendingConfig = cfg;
                            say.accept("INAV: settings not confirmed, trying again at the next connect");
                        } else {
                            configConfirmed = false;
                            say.accept("INAV: settings could NOT be applied (3 tries). This run uses whatever settings "
                                    + "SITL already had. Restart SITL and the simulator.");
                        }
                    }
                    continue;                                   // INAV restarts after save
                }
                byte[] dir = msp.request(MSP2_COMMON_SETTING, "motor_direction_inverted\0".getBytes(StandardCharsets.US_ASCII));
                boolean propsOut = dir != null && dir.length > 0 && dir[0] != 0;
                physics.setPropsOut(propsOut);
                byte[] ids = msp.request(MSP_BOXIDS, new byte[0]);
                if (ids != null) {
                    int[] b = new int[ids.length];
                    for (int i = 0; i < ids.length; i++) b[i] = ids[i] & 0xFF;
                    boxIds = b;
                }
                byte[] eas = msp.request(MSP2_COMMON_SETTING, "nav_extra_arming_safety\0".getBytes(StandardCharsets.US_ASCII));
                extraArmingSafety = eas == null || eas.length == 0 || eas[0] != 0;
                lastExchangeNs = 0;
                lastStatusNs = 0;
                mspConnected = true;
                physics.fcLinkUp = true;
                lastError = "";
                say.accept("INAV connected (" + host + ":" + MSP_PORT + ", motors " + (propsOut ? "props out" : "props in") + ")");
                String prio = SitlPriority.raise(host);
                if (prio != null) say.accept(prio);
                waitForBootCalibration(msp);
                runCycles(msp);
            } catch (IOException e) {
                lastError = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            } catch (RuntimeException e) {
                // anything unexpected: report it and reconnect, never end the INAV link for the rest of the run
                lastError = "unexpected " + e;
                say.accept("INAV link error, reconnecting: " + e);
            } finally {
                if (mspConnected) say.accept("INAV disconnected" + (lastError.isEmpty() ? "" : " (" + lastError + ")"));
                mspConnected = false;
                physics.fcLinkUp = false;
                armed = false;
            }
            sleep(1000);
        }
    }

    /**
     * In simulator mode INAV stops reading its own gyro driver, so its 2 s boot-time gyro calibration has to
     * finish first (on a real flight controller in HITL it has, long before the simulator connects). Baro
     * and gravity calibration need the simulator's data, so they finish after simulator mode starts.
     */
    private void waitForBootCalibration(Msp msp) throws IOException {
        long end = System.nanoTime() + 4_000_000_000L;
        while (running && System.nanoTime() < end) {
            byte[] st = msp.request(MSP2_INAV_STATUS, new byte[0]);
            if (st != null && st.length >= 13) {
                armingFlags = ByteBuffer.wrap(st, 9, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                if ((armingFlags & ARMING_DISABLED_SENSORS_CALIBRATING) == 0) return;
            }
            sleep(250);
        }
    }

    private void runCycles(Msp msp) throws IOException {
        long next = System.nanoTime();
        long lastCycleNs = 0;
        long lastGps = 0, lastStatus = 0, windowStart = System.nanoTime(), windowCycles = 0;
        while (running && pendingConfig == null) {
            long now = System.nanoTime();
            boolean gps = now - lastGps >= GPS_NS;
            if (gps) lastGps = now;
            if (physics.lockstepSteps > 0) {
                // whole 1 ms steps, carrying the remainder, so sim time = exchanges x period at any rate
                // (300 Hz used to give 0.9 s per second, 400 Hz 1.2 s: GPT review #6)
                lockstepCarryNs += cycleNs;
                int steps = (int) (lockstepCarryNs / 1_000_000L);
                lockstepCarryNs -= steps * 1_000_000L;
                if (steps > 0) physics.stepFixed(steps);
            }
            byte[] reply = msp.request(MSP_SIMULATOR, simulatorPayload(physics.sensors(), gps));
            if (reply != null && reply.length >= 9) armed = (reply[8] & 64) != 0;
            byte[] motors = msp.request(MSP_MOTOR, new byte[0]);
            if (motors != null && motors.length >= 8) {
                ByteBuffer b = ByteBuffer.wrap(motors).order(ByteOrder.LITTLE_ENDIAN);
                float[] us = new float[4];
                float[] cmd = new float[4];
                for (int i = 0; i < 4; i++) {
                    us[i] = b.getShort() & 0xFFFF;
                    cmd[i] = armed ? Math.max(0f, Math.min(1f, (us[i] - 1000f) / 1000f)) : 0f;
                }
                lastMotorUs = us;
                physics.setMotorCommands(cmd);
            }
            lastExchangeNs = System.nanoTime();
            if (now - lastStatus >= 100_000_000L) {
                lastStatus = now;
                byte[] st = msp.request(MSP2_INAV_STATUS, new byte[0]);
                if (st != null && st.length >= 13) {
                    armingFlags = ByteBuffer.wrap(st, 9, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    activeModes = java.util.Arrays.copyOfRange(st, 13, Math.max(13, st.length - 1));
                    lastStatusNs = System.nanoTime();
                }
                byte[] rawGps = msp.request(MSP_RAW_GPS, new byte[0]);
                if (rawGps != null && rawGps.length >= 2) {
                    gpsFixType = rawGps[0] & 0xFF;
                    gpsSats = rawGps[1] & 0xFF;
                }
                byte[] ss = msp.request(MSP_SENSOR_STATUS, new byte[0]);
                if (ss != null && ss.length >= 9) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < SENSOR_NAMES.length; i++) {
                        int v = ss[i + 1] & 0xFF;
                        if (v >= 2) sb.append(sb.length() == 0 ? "" : ", ").append(SENSOR_NAMES[i]).append(' ')
                                .append(v < SENSOR_STATES.length ? SENSOR_STATES[v] : String.valueOf(v));
                    }
                    sensorProblems = sb.toString();
                }
            }
            cycles++;
            windowCycles++;
            if (lastCycleNs != 0) worstGapMs = Math.max(worstGapMs, (now - lastCycleNs) / 1e6);
            lastCycleNs = now;
            if (now - windowStart >= 1_000_000_000L) {
                cycleHz = windowCycles * 1e9 / (now - windowStart);
                lastWorstGapMs = worstGapMs;
                worstGapMs = 0;
                windowStart = now;
                windowCycles = 0;
            }
            next += cycleNs;
            if (next - System.nanoTime() < -100_000_000L) next = System.nanoTime();
            Pace.until(next);
        }
        if (!running) {
            // Sticks down, every switch low, so that INAV's last RC values cannot re-arm it (the bridge's
            // AUX1+AUX4 frame would, through the logic override) once it leaves simulator mode.
            int[] low = new int[16];
            java.util.Arrays.fill(low, 1000);
            low[0] = low[1] = low[3] = 1500;
            for (int i = 0; i < 10; i++) {
                writeRc(low);
                msp.request(MSP_SIMULATOR, simulatorPayload(physics.sensors(), false));
                sleep(20);
            }
            // Leave simulator mode: INAV disarms ("prevent motor output") and goes back to its own sensors,
            // so it is not left armed with frozen sensor data (and the Configurator's CLI works again).
            msp.request(MSP_SIMULATOR, new byte[]{(byte) SIMULATOR_MSP_VERSION, 0});
            say.accept("INAV: simulator mode off (INAV disarms)");
        }
    }

    /**
     * MSP_SIMULATOR version 2 (fc/fc_msp.c). INAV's body axes are X forward, Y left, Z up, with pitch
     * positive nose down; the physics uses FRD, so Y and Z (and pitch) change sign, as in INAV's xplane.c.
     */
    static byte[] simulatorPayload(QuadPhysics.Sensors s, boolean newGps) {
        ByteBuffer b = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        int flags = HITL_ENABLE | HITL_SIMULATE_BATTERY | HITL_EXT_BATTERY_VOLTAGE | HITL_MUTE_BEEPER
                | (newGps ? HITL_HAS_NEW_GPS_DATA : 0);
        b.put((byte) SIMULATOR_MSP_VERSION);
        b.put((byte) flags);
        // GPS (read only when the flag is set, but always present)
        double speed = Math.hypot(s.vN(), s.vE());
        double course = (Math.toDegrees(Math.atan2(s.vE(), s.vN())) + 360) % 360;
        b.put((byte) GPS_FIX_3D);
        b.put((byte) 12);
        b.putInt((int) Math.round(s.lat() * 1e7));
        b.putInt((int) Math.round(s.lon() * 1e7));
        b.putInt((int) Math.round(s.altM() * 100));
        b.putShort(clamp16(speed * 100));
        b.putShort(clamp16(course * 10));
        b.putShort(clamp16(s.vN() * 100));
        b.putShort(clamp16(s.vE() * 100));
        b.putShort(clamp16(s.vD() * 100));
        // attitude, decidegrees
        b.putShort(clamp16(s.rollDeg() * 10));
        b.putShort(clamp16(-s.pitchDeg() * 10));
        b.putShort(clamp16(s.headingDeg() * 10));
        // accelerometer, 1/1000 g, FLU
        double g = 9.80665;
        b.putShort(clamp16(s.accX() / g * 1000));
        b.putShort(clamp16(-s.accY() / g * 1000));
        b.putShort(clamp16(-s.accZ() / g * 1000));
        // gyro, deg/s * 16, FLU
        b.putShort(clamp16(s.gyroP() * 16));
        b.putShort(clamp16(-s.gyroQ() * 16));
        b.putShort(clamp16(-s.gyroR() * 16));
        b.putInt((int) Math.round(s.pressurePa()));
        b.putShort((short) 0).putShort((short) 0).putShort((short) 0);      // magnetometer
        b.put((byte) Math.max(0, Math.min(255, Math.round(s.volts() * 10))));
        byte[] out = new byte[b.position()];
        b.flip();
        b.get(out);
        return out;
    }

    private static short clamp16(double v) {
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(v)));
    }

    /** Applies the settings over INAV's CLI; true once every line was answered and "save" was sent. */
    private boolean runCli(Socket s, List<String> lines) throws IOException {
        OutputStream out = s.getOutputStream();
        InputStream in = s.getInputStream();
        say.accept("INAV: applying the config (" + lines.size() + " lines) over its CLI...");
        out.write('#');
        out.flush();
        if (untilPrompt(in, 3000) == null) {
            say.accept("  INAV's CLI did not open");
            return false;
        }
        int errors = 0, sent = 0;
        for (String line : lines) {
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("#")) continue;
            out.write((l + "\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            if (l.equals("save")) break;                    // INAV saves and restarts; the socket closes
            // one line at a time: "defaults" takes seconds in SITL, and lines sent meanwhile are lost
            String reply = untilPrompt(in, 15000);
            if (reply == null) {
                say.accept("  INAV stopped answering at: " + l + " (config NOT saved)");
                return false;
            }
            sent++;
            if (reply.contains("rror") || reply.contains("nvalid") || reply.contains("Unknown")) {
                errors++;
                say.accept("  INAV rejected: " + l + (reply.contains("Invalid name")
                        ? "  (this setting is not in the SITL build; the real quad keeps it)"
                        : "  (" + reply.replaceAll("\\s+", " ").replace(l, "").trim() + ")"));
            }
        }
        drain(in, 2000);
        say.accept("INAV: " + sent + " config lines applied" + (errors > 0 ? ", " + errors + " rejected (see above)" : "")
                + "; INAV saved and restarts");
        return true;
    }

    /** Reads CLI output up to and including the next "# " prompt; null on timeout. */
    private static String untilPrompt(InputStream in, long ms) throws IOException {
        StringBuilder sb = new StringBuilder();
        long end = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < end) {
            if (in.available() > 0) {
                int c = in.read();
                if (c < 0) return null;
                sb.append((char) c);
                int n = sb.length();
                if (n >= 2 && sb.charAt(n - 1) == ' ' && sb.charAt(n - 2) == '#'
                        && (n == 2 || sb.charAt(n - 3) == '\n' || sb.charAt(n - 3) == '\r')) return sb.toString();
            } else {
                sleep(2);
            }
        }
        return null;
    }

    private static String drain(InputStream in, long ms) throws IOException {
        StringBuilder sb = new StringBuilder();
        long end = System.nanoTime() + ms * 1_000_000L;
        byte[] buf = new byte[4096];
        while (System.nanoTime() < end) {
            try {
                if (in.available() > 0) {
                    int n = in.read(buf);
                    if (n < 0) break;
                    sb.append(new String(buf, 0, n, StandardCharsets.US_ASCII));
                } else {
                    Thread.sleep(5);
                }
            } catch (InterruptedException e) {
                break;
            }
        }
        return sb.toString();
    }

    /** MSP v2 request/response on a stream. */
    private static final class Msp {
        private final InputStream in;
        private final OutputStream out;

        Msp(InputStream in, OutputStream out) {
            this.in = in;
            this.out = out;
        }

        byte[] request(int cmd, byte[] payload) throws IOException {
            ByteBuffer b = ByteBuffer.allocate(9 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
            b.put((byte) '$').put((byte) 'X').put((byte) '<').put((byte) 0).putShort((short) cmd)
                    .putShort((short) payload.length).put(payload);
            byte[] f = b.array();
            f[f.length - 1] = crc8(f, 3, f.length - 1);
            out.write(f);
            out.flush();
            // ride through SITL stalls (a busy Windows PC) instead of dropping the link and re-handshaking
            long deadline = System.nanoTime() + 2_500_000_000L;
            while (System.nanoTime() < deadline) {
                int c = in.read();
                if (c < 0) throw new IOException("closed");
                if (c != '$' || in.read() != 'X') continue;
                int dir = in.read();
                byte[] hdr = in.readNBytes(5);
                if (hdr.length < 5) throw new IOException("closed");
                int rcmd = (hdr[1] & 0xFF) | (hdr[2] & 0xFF) << 8;
                int size = (hdr[3] & 0xFF) | (hdr[4] & 0xFF) << 8;
                byte[] p = in.readNBytes(size);
                int crc = in.read();
                // a reply cut off by INAV closing the socket (e.g. its restart) is a lost link, not a crash
                if (p.length < size || crc < 0) throw new IOException("closed mid-reply");
                byte[] all = new byte[5 + size];
                System.arraycopy(hdr, 0, all, 0, 5);
                System.arraycopy(p, 0, all, 5, size);
                if ((byte) crc != crc8(all, 0, all.length) || rcmd != cmd) continue;
                return dir == '!' ? null : p;
            }
            throw new SocketTimeoutException("no MSP reply to " + cmd);
        }
    }

    // ---- status -----------------------------------------------------------------------------------------

    @Override
    public void advance(long nowNs) {
        // physics runs on its own 1 kHz clock
    }

    @Override
    public FlightModel.Snapshot snapshot(long nowNs) {
        String block = "";
        if (!mspConnected) {
            block = "no INAV";
        } else if (!armed) {
            block = String.join(" ", armingFlagNames(armingFlags));
            if (!sensorProblems.isEmpty() && (armingFlags & (1 << 15)) != 0) block += " [" + sensorProblems + "]";
        }
        String mode = !mspConnected ? "NOFC"
                : realTelemetry() && !flightModeText.isEmpty() ? flightModeText : modeText();
        long gap = lastChannelsNs == 0 ? -1 : (nowNs - lastChannelsNs) / 1_000_000L;
        return physics.snapshot(armed, mode, block, gap);
    }

    static List<String> armingFlagNames(int flags) {
        List<String> n = new ArrayList<>();
        for (int i = 6; i < 32; i++) {
            if ((flags & (1 << i)) != 0 && ARMING_FLAGS[i] != null) n.add(ARMING_FLAGS[i]);
        }
        return n;
    }

    @Override
    public String details() {
        float[] m = lastMotorUs;
        return String.format(Locale.ROOT, "inav      %s, %d cycles (%.0f Hz, worst gap %.1f ms), mode '%s' (%s), motors %.0f %.0f %.0f %.0f us%n"
                        + "          arming blocked by: %s%n"
                        + "          quad settings: %s%s",
                mspConnected ? "connected to " + host + ":" + MSP_PORT : "not connected (" + lastError + ")",
                cycles, cycleHz, lastWorstGapMs, realTelemetry() ? flightModeText : modeText(),
                realTelemetry() ? "INAV's CRSF telemetry" : "CRSF telemetry made by the simulator: SITL has none",
                m[0], m[1], m[2], m[3],
                armed ? "(armed)" : String.join(" ", armingFlagNames(armingFlags)),
                configConfirmed ? "applied and saved" : pendingConfig != null ? "pending (applied at the next connect)"
                        : configAttempts >= 3 ? "NOT APPLIED (SITL's own settings)" : "none loaded (no --inav-diff)",
                physics.recentEvent().isEmpty() ? "" : "\n          " + physics.recentEvent());
    }

    @Override
    public QuadPhysics physics() {
        return physics;
    }

    @Override
    public String recentEvent() {
        return physics.recentEvent();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        running = false;
        try {
            mspThread.join(1500);            // lets it switch INAV out of simulator mode
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        physics.close();
        rxThread.interrupt();
    }
}
