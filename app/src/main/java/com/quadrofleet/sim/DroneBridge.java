package com.quadrofleet.sim;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The drone-side bridge between the cell modem and the flight controller's UART: what the camera's
 * {@code masinaclient} does on the real drone. It sits between the (impaired) link and the aircraft.
 *
 * <p>MASINA reproduces masinaclient from the SSC30KQ firmware (QuadroFleet Masina, built 2025-04-24),
 * checked against the real binary run under qemu:
 * <ul>
 *   <li>The newest 26-byte frame from the station is written to the FC UART whenever 21 ms have passed
 *       since the last write, on a loop of roughly 6 ms, so about every 24 ms. Nothing else is checked.</li>
 *   <li>Before the first frame it writes 26 zero bytes (not valid CRSF).</li>
 *   <li>250 ms after the last station frame (STABILIZE_TIMEOUT) it writes a built-in frame: sticks centred,
 *       throttle 1500, AUX1 and AUX2 high, AUX3 and AUX4 low. At FAILSAFE_TIMEOUT (stock 5 s, the owner's
 *       2.5" camera 10 s; see camera/config.txt) a second built-in
 *       frame, the same but AUX4 high. It never stops writing, so the FC never sees signal loss.</li>
 *   <li>At 300 s (LOCAL_TIMEOUT) it runs {@code gpio clear <ELRS_SWITCH_PIN>} through a shell on every loop
 *       pass (about 100 times a second under qemu) and keeps writing frames. Nothing sets the pin back.
 *       What the pin does depends on the board wiring, so the simulator only counts the calls.</li>
 *   <li>The timeouts use the wall clock (std::chrono::system_clock), so a clock step (NTP) moves them.</li>
 * </ul>
 * STOP forwards frames as they arrive and sends nothing when they stop. HOLD forwards frames and keeps
 * repeating the last one when they stop.
 */
final class DroneBridge implements AutoCloseable {

    enum Mode { MASINA, STOP, HOLD }

    /** The two frames built into masinaclient, as written to the UART (CRSF, address 0xC8). */
    static final byte[] STABILIZE_FRAME = hex("c81816e0031ff8c0277081cb4216e0031ff8c0073ef0810f7cad");
    static final byte[] FAILSAFE_FRAME = hex("c81816e0031ff8c0277081cb42e0e0031ff8c0073ef0810f7c49");
    static final int[] STABILIZE_US = decode(STABILIZE_FRAME);
    static final int[] FAILSAFE_US = decode(FAILSAFE_FRAME);

    // masinaclient's /root/config.txt. Defaults = the owner's 2.5" camera (flash dump of Dec 18, 2026:
    // FAILSAFE_TIMEOUT=10000; stock image 5000). --camera-config <file> loads any config.txt.
    static volatile long stabilizeMs = 250;
    static volatile long failsafeMs = 10_000;
    static volatile long localMs = 300_000;

    /** Reads the three timeouts from a masinaclient config.txt (KEY=VALUE lines); returns a summary line. */
    static String loadConfig(java.nio.file.Path file) throws java.io.IOException {
        for (String line : java.nio.file.Files.readAllLines(file)) {
            String[] kv = line.trim().split("=", 2);
            if (kv.length != 2) continue;
            try {
                long v = Long.parseLong(kv[1].trim());
                switch (kv[0].trim()) {
                    case "STABILIZE_TIMEOUT" -> stabilizeMs = v;
                    case "FAILSAFE_TIMEOUT" -> failsafeMs = v;
                    case "LOCAL_TIMEOUT" -> localMs = v;
                    default -> { }
                }
            } catch (NumberFormatException ignored) {
                // host=..., etc.
            }
        }
        return "camera config " + file + ": " + timings();
    }

    /** "250 ms -> centred sticks...; 10 s -> AUX4 high" style summary of the current timeouts. */
    static String timings() {
        return stabilizeMs + " ms stabilize, " + secs(failsafeMs) + " failsafe (AUX4 high), " + secs(localMs) + " gpio clear";
    }

    static String secs(long ms) {
        return ms % 1000 == 0 ? (ms / 1000) + " s" : String.format(java.util.Locale.ROOT, "%.1f s", ms / 1000.0);
    }
    private static final long UART_INTERVAL_NS = 21_000_000;    // write when more than this has passed
    private static final long LOOP_MS = 6;                       // usleep(1000) + usleep(5000)
    private static final long HOLD_AFTER_NS = 60_000_000;

    enum State { WAITING, PILOT, STABILIZE, FAILSAFE, ELRS }

    private final Consumer<int[]> fc;          // the aircraft's receiver input
    private final Consumer<String> say;
    private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sim-bridge");
        t.setDaemon(true);
        return t;
    });

    // guarded by this
    private Mode mode = Mode.MASINA;
    private int[] latest;                      // newest station frame not yet taken by the loop
    private int[] current;                     // what masinaclient writes; null = zeros
    private long lastRxWallMs;
    private long clockOffsetMs;                // simulated NTP step
    private long lastWriteNs;
    private long lastStationNs;
    private State state = State.WAITING;
    // the built-in frames the camera writes on link loss; start as the real firmware's, "frame" command edits them
    private int[] stabFrame = STABILIZE_US.clone();
    private int[] fsFrame = FAILSAFE_US.clone();
    private boolean elrsSwitched;
    private long gpioCalls;
    // The real camera starts its link-loss frames from boot, before any station exists; in the sim that only
    // makes the start order fragile (ARM + POS HOLD reach INAV before the station does). So the sim's camera
    // stays silent until it has heard the station once, unless --camera-boot-frames asks for the real thing.
    static volatile boolean bootFrames;
    private boolean heardStation;

    DroneBridge(Consumer<int[]> fc, Consumer<String> say) {
        this.fc = fc;
        this.say = say;
        lastRxWallMs = wallMs();
        loop.scheduleAtFixedRate(this::tick, LOOP_MS, LOOP_MS, TimeUnit.MILLISECONDS);
    }

    /** A frame from the station, after the link (delay, loss, blackouts). */
    void fromStation(int[] us) {
        Mode m;
        synchronized (this) {
            latest = us.clone();
            lastStationNs = System.nanoTime();
            m = mode;
        }
        if (m == Mode.STOP || m == Mode.HOLD) fc.accept(us);   // pass straight through
    }

    private void tick() {
        String msg = null;
        int[] write = null;
        try {
            synchronized (this) {
                long now = System.nanoTime();
                switch (mode) {
                    case HOLD -> {
                        if (latest != null && now - lastStationNs > HOLD_AFTER_NS && now - lastWriteNs >= 20_000_000L) {
                            write = latest;
                            lastWriteNs = now;
                        }
                    }
                    case STOP -> {
                        // nothing: frames went straight through
                    }
                    case MASINA -> {
                        State before = state;
                        if (latest != null) {
                            heardStation = true;
                            current = latest;
                            latest = null;
                            lastRxWallMs = wallMs();
                            state = State.PILOT;
                        } else if (heardStation || bootFrames) {
                            long elapsed = wallMs() - lastRxWallMs;
                            if (elapsed >= localMs) {
                                gpioCalls++;                 // system("gpio clear N") every pass
                                elrsSwitched = true;
                            } else if (elapsed >= failsafeMs) {
                                current = fsFrame;
                                state = State.FAILSAFE;
                            } else if (elapsed >= stabilizeMs) {
                                current = stabFrame;
                                state = State.STABILIZE;
                            }
                        }
                        if (elrsSwitched && state != State.ELRS) state = State.ELRS;
                        if (now - lastWriteNs > UART_INTERVAL_NS) {
                            lastWriteNs = now;
                            if (current != null) write = current;
                        }
                        if (state != before) msg = describe(state);
                    }
                }
            }
        } catch (Throwable t) {
            msg = "[bridge] " + t;
        }
        if (write != null) fc.accept(write);
        if (msg != null) say.accept(msg);
    }

    private String describe(State s) {
        return switch (s) {
            case PILOT -> "bridge: station frames reaching the FC again";
            case STABILIZE -> "bridge: no control for 250 ms -> built-in frame: " + frameText(stabFrame);
            case FAILSAFE -> "bridge: no control for " + secs(failsafeMs) + " -> built-in failsafe frame: " + frameText(fsFrame);
            case ELRS -> "bridge: no control for 5 min -> running 'gpio clear' (ELRS switch pin) through a shell on every pass";
            case WAITING -> "bridge: waiting";
        };
    }

    private long wallMs() {
        return System.currentTimeMillis() + clockOffsetMs;
    }

    /** Switching mode is not a reboot: whether the station has been heard is kept (GPT review #5). */
    synchronized void setMode(Mode m) {
        mode = m;
        latest = null;
    }

    synchronized Mode mode() {
        return mode;
    }

    /** Steps the bridge's wall clock, as an NTP correction would. */
    synchronized String stepClock(long seconds) {
        clockOffsetMs += seconds * 1000;
        return String.format(Locale.ROOT, "drone clock stepped %+d s (masinaclient times its failsafe with the wall clock)",
                seconds);
    }

    /** Starts over, as a reboot of the camera would. */
    synchronized String reset() {
        elrsSwitched = false;
        gpioCalls = 0;
        current = null;
        latest = null;
        lastRxWallMs = wallMs();
        state = State.WAITING;
        heardStation = false;   // a reboot starts like a cold start (GPT review #5)
        return bootFrames ? "bridge reset (camera reboot): link-loss frames from boot, as the real camera"
                : "bridge reset (camera reboot): silent until the station sends (--camera-boot-frames for the real behaviour)";
    }

    /** Short text for the status line, or null when nothing notable is happening. */
    synchronized String status() {
        return switch (mode) {
            case STOP -> "bridge STOP";
            case HOLD -> "bridge HOLD";
            case MASINA -> switch (state) {
                case PILOT -> null;
                case WAITING -> "bridge zeros";
                case STABILIZE -> "bridge STAB-FRAME";
                case FAILSAFE -> "bridge FS-FRAME";
                case ELRS -> String.format(Locale.ROOT, "bridge ELRS (gpio x%d)", gpioCalls);
            };
        };
    }

    synchronized String details() {
        return String.format(Locale.ROOT, "bridge    %s, state %s, gpio clear calls %d, clock offset %+d s",
                mode.name().toLowerCase(Locale.ROOT), state.name().toLowerCase(Locale.ROOT), gpioCalls,
                clockOffsetMs / 1000);
    }

    static int[] decode(byte[] frame) {
        int[] us = new int[16];
        for (int i = 0; i < 16; i++) {
            int bit = i * 11;
            int v = 0;
            for (int b = 0; b < 11; b++) {
                int pos = bit + b;
                if ((frame[3 + pos / 8] >> (pos % 8) & 1) != 0) v |= 1 << b;
            }
            us[i] = (int) Math.round((v - 992) * 5 / 8.0 + 1500);
        }
        return us;
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    @Override
    public void close() {
        loop.shutdownNow();
    }

    private static final String[] NAMES = {"roll", "pitch", "thr", "yaw", "aux1", "aux2", "aux3", "aux4",
            "aux5", "aux6", "aux7", "aux8", "aux9", "aux10", "aux11", "aux12"};

    static String frameText(int[] f) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(i == 0 ? "" : " ").append(NAMES[i]).append('=').append(f[i]);
        return sb.toString();
    }

    /**
     * "frame" command: shows or edits the built-in frames, to try what the camera firmware should send.
     * frame | frame stab aux2=1500 thr=1400 | frame fs aux4=2001 | frame default
     */
    synchronized String frameCommand(String args) {
        boolean edited = !Arrays.equals(stabFrame, STABILIZE_US) || !Arrays.equals(fsFrame, FAILSAFE_US);
        if (args == null || args.isBlank()) {
            return "built-in frames" + (edited ? " (EDITED, not the real firmware's)" : " (as the real firmware)")
                    + ":\n  " + stabilizeMs + " ms-" + secs(failsafeMs) + " (stab): " + frameText(stabFrame)
                    + "\n  after " + secs(failsafeMs) + " (fs):   " + frameText(fsFrame);
        }
        String[] w = args.trim().split("\\s+");
        if (w[0].equals("default")) {
            stabFrame = STABILIZE_US.clone();
            fsFrame = FAILSAFE_US.clone();
            if (state == State.STABILIZE) current = stabFrame;
            if (state == State.FAILSAFE) current = fsFrame;
            return "built-in frames back to the real firmware's\n" + frameCommand(null);
        }
        boolean stab = w[0].equals("stab") || w[0].equals("both");
        boolean fs = w[0].equals("fs") || w[0].equals("both");
        if (!stab && !fs || w.length < 2) {
            throw new IllegalArgumentException("usage: frame | frame stab|fs|both <ch>=<us> ... | frame default"
                    + "   (ch: roll pitch thr yaw aux1..aux12, e.g. frame stab aux2=1500)");
        }
        int[] ns = stabFrame.clone(), nf = fsFrame.clone();
        for (int i = 1; i < w.length; i++) {
            String[] kv = w[i].split("=");
            int ch = Arrays.asList(NAMES).indexOf(kv.length == 2 ? kv[0] : "");
            if (ch < 0) throw new IllegalArgumentException("unknown channel '" + w[i] + "' (roll pitch thr yaw aux1..aux12)");
            int v = Integer.parseInt(kv[1]);
            if (v < 900 || v > 2100) throw new IllegalArgumentException(kv[0] + "=" + v + ": use 900..2100 us");
            if (stab) ns[ch] = v;
            if (fs) nf[ch] = v;
        }
        stabFrame = ns;
        fsFrame = nf;
        if (state == State.STABILIZE) current = stabFrame;
        if (state == State.FAILSAFE) current = fsFrame;
        return "built-in frames EDITED (the real camera still sends its own until its firmware changes)\n"
                + frameCommand(null);
    }

    static String describeFrames() {
        return "stabilize " + Arrays.toString(Arrays.copyOf(STABILIZE_US, 8)) + ", failsafe "
                + Arrays.toString(Arrays.copyOf(FAILSAFE_US, 8));
    }
}
