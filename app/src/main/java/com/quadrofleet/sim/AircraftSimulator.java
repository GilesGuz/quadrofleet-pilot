package com.quadrofleet.sim;

import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.Wincon;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.BindException;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Aircraft-in-the-loop simulator for QuadroFleet Pilot. Stands in for the camera and flight
 * controller on 127.0.0.1: receives CRSF channels, returns CRSF telemetry, OpenIPC status and an
 * H.265 RTP test stream, and injects cellular faults from typed console commands.
 *
 * <p>Run the station with {@code gradlew.bat :app:runLoopback} and this with {@code run-sim.bat}
 * (best console) or {@code gradlew.bat :app:sim}.
 */
public final class AircraftSimulator {

    private static final Object CONSOLE = new Object();
    private static final String HELP = """
            Commands (type, then Enter):
              sig <level>  signal quality: good, ok, meh (mediocre), bad, dead, or off (clean link)
                           sets delay/jitter/loss and fires random tower handoffs; see SIMULATOR.md
              tour [s]     cycle good > ok > meh > bad > meh > ok, s seconds each (default 30); tour off
              ho [ms]      tower handoff now: link freezes, nothing lost, then a burst
              ho fail [ms] failed handoff: link lost ~0.5-1.4 s, packets dropped
              h [s]    link lost: blackout video + telemetry + control for s seconds (default 3)
              hv [s]   blackout video only          ht [s]   blackout telemetry only (CRSF + OpenIPC)
              d <ms>   fixed link delay each way (round trip = 2x), e.g. d 0, d 60
              l <pct>  packet loss on outbound video + telemetry, e.g. l 0, l 0.3, l 10
              j <ms>   random extra delay 0..ms on outbound video + telemetry, in order, e.g. j 0, j 40
              jr <ms>  like j, but packets may arrive out of order (worst case; the station has no jitter buffer)
              bridge masina|stop|hold   what the drone's bridge does when control stops: masina = the real
                       camera firmware (built-in frames, never stops), stop = FC sees the loss, hold = repeat last
              bridge reset  camera reboot                  clock +/-<s>  step the drone's clock (as NTP does)
              wind <m/s> [from deg] [gusts]   Betaflight/INAV: wind (e.g. wind 6 270 3), wind off
              frame    show the camera's built-in link-loss frames; frame stab|fs|both <ch>=<us> ... to try
                       other values (e.g. frame stab aux2=1500), frame default to go back
              reset    Betaflight/INAV: put the quad back on the pad
              s        poll the station's /health        r   reset stall/jitter counters
              u        toggle microseconds / raw CRSF    i   details (video, counters)
              ?        this help                         q   quit""";

    private final SimConfig cfg;
    private final LinkImpairment impairment = new LinkImpairment();
    private Aircraft model;
    private SitlAircraft sitl;
    private DroneBridge bridge;
    private ControlReceiver control;
    private TelemetrySender telemetry;
    private VideoSource video;
    private final HealthProbe health;
    private final SignalConditions signal;
    private final ScheduledExecutorService ui = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sim-status");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean rawUnits;
    private int lastLineLength;
    private final long startNs = System.nanoTime();
    private boolean hintShown;

    private AircraftSimulator(SimConfig cfg) {
        this.cfg = cfg;
        this.health = new HealthProbe(cfg.healthUrl);
        this.signal = new SignalConditions(impairment, this::message);
    }

    public static void main(String[] args) throws Exception {
        SimConfig cfg;
        try {
            cfg = SimConfig.parse(args);
        } catch (IllegalArgumentException e) {
            System.out.println(e.getMessage());
            SimConfig.printUsage();
            System.exit(2);
            return;
        }
        new AircraftSimulator(cfg).run();
    }

    private void run() throws Exception {
        System.out.println("QuadroFleet aircraft-in-the-loop simulator");
        String selfTest = CrsfTelemetry.selfTest();
        if (selfTest != null) {
            System.out.println("CRSF self-test FAILED (jcrsf could not decode our telemetry): " + selfTest);
            System.exit(1);
        }
        System.out.println("CRSF self-test OK: attitude, battery, flight mode and GPS decode with jcrsf 0.0.2");

        if (cfg.inav) {
            InavAircraft inav = new InavAircraft(cfg, this::message);
            if (cfg.inavDiff != null) {
                try {
                    inav.applyConfig(InavConfig.fromDiff(java.nio.file.Path.of(cfg.inavDiff), this::message));
                } catch (java.io.IOException e) {
                    System.out.println("Cannot read " + cfg.inavDiff + ": " + e.getMessage());
                    System.exit(1);
                    return;
                }
            }
            inav.start();
            sitl = inav;
            model = inav;
            System.out.printf(Locale.ROOT, "INAV SITL at %s: sensors/motors <- MSP simulator tcp %d, CRSF RC and "
                    + "telemetry <-> tcp %d (INAV UART3); INAV Configurator can use tcp 5760%n", cfg.inavHost,
                    InavAircraft.MSP_PORT, InavAircraft.RX_PORT);
            System.out.println("Airframe: " + inav.physics().airframe().summary());
        } else if (cfg.betaflight) {
            BetaflightAircraft betaflight;
            try {
                betaflight = new BetaflightAircraft(cfg);
            } catch (BindException e) {
                System.out.println("Cannot listen on UDP " + QuadPhysics.MOTOR_PORT + " for Betaflight's motor outputs: "
                        + "already in use (another simulator running?).");
                System.exit(1);
                return;
            }
            betaflight.start();
            sitl = betaflight;
            model = betaflight;
            System.out.printf(Locale.ROOT, "Betaflight SITL at %s: sensors -> udp %d, RC -> udp %d, motors <- udp %d, "
                            + "status <- MSP tcp %d%n", cfg.bfHost, QuadPhysics.STATE_PORT, BetaflightAircraft.RC_PORT,
                    QuadPhysics.MOTOR_PORT, cfg.bfMspPort);
        } else {
            model = new FlightModel(cfg.lat, cfg.lon, cfg.cells, cfg.capacityMah);
        }
        Aircraft aircraft = model;
        bridge = new DroneBridge(us -> aircraft.onChannels(us, System.nanoTime()), this::message);
        switch (cfg.bridgeMode) {
            case "stop" -> {
                bridge.setMode(DroneBridge.Mode.STOP);
                System.out.println("Drone bridge: stop (the SSC30KQ goes silent when the station does, so the FC's own "
                        + "failsafe runs). \"bridge masina\" for today's camera firmware.");
            }
            case "hold" -> {
                bridge.setMode(DroneBridge.Mode.HOLD);
                System.out.println("Drone bridge: hold (repeats the last station frame). \"bridge masina\" for today's "
                        + "camera firmware.");
            }
            default -> System.out.println("Drone bridge: masina (as the camera firmware's masinaclient: "
                    + DroneBridge.stabilizeMs + " ms -> centred sticks, throttle 1500; " + DroneBridge.secs(DroneBridge.failsafeMs)
                    + " -> AUX4 high; never stops). \"bridge stop\" or \"bridge hold\" "
                    + "to compare.");
        }

        try {
            control = new ControlReceiver(cfg.controlPort, bridge::fromStation, impairment);
        } catch (BindException e) {
            System.out.println("Cannot listen on UDP " + cfg.controlPort + ": already in use.");
            if (cfg.controlPort == 2223) {
                System.out.println("On one PC the station owns UDP 2223 (telemetry). Start the station with");
                System.out.println("  gradlew.bat :app:runLoopback   (sends control to 127.0.0.1:2225)");
                System.out.println("and keep this simulator on its default --control-port 2225.");
            } else {
                System.out.println("Another program (perhaps a second simulator) is using it. Close it or pick");
                System.out.println("another port with --control-port N and -Dquadrofleet.sim.controlPort=N for the station.");
            }
            System.exit(1);
            return;
        }
        control.start();

        if (cfg.video) {
            video = new VideoSource(cfg, impairment, model);
            video.start();
        } else {
            System.out.println("[video] disabled (--no-video)");
        }

        telemetry = new TelemetrySender(cfg, model, impairment, control::bytesReceived,
                () -> video == null ? 0 : video.bytesForwarded(), signal::levelName);
        telemetry.start();

        System.out.printf(Locale.ROOT, "Listening for control on 0.0.0.0:%d; telemetry -> %s:%d, OpenIPC -> %s:%d, "
                        + "video -> %s:%d%n", cfg.controlPort, cfg.stationHost, cfg.telemetryPort,
                cfg.stationHost, cfg.oipcPort, cfg.stationHost, cfg.videoPort);
        System.out.println("Station: gradlew.bat :app:runLoopback, then CONNECT with drone IP 127.0.0.1");
        System.out.println(HELP);
        System.out.println();

        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown, "sim-shutdown"));
        long period = cfg.lineMode ? 1000 : 200;
        ui.scheduleAtFixedRate(this::printStatus, period, period, TimeUnit.MILLISECONDS);
        commandLoop();
        shutdown();
        System.exit(0);
    }

    private void commandLoop() throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = in.readLine()) != null) {
            String cmd = line.trim().toLowerCase(Locale.ROOT);
            if (cmd.isEmpty()) continue;
            if (cmd.equals("q") || cmd.equals("quit") || cmd.equals("exit")) return;
            message(handle(cmd));
        }
        // stdin closed (e.g. Gradle without input): keep running until the process is stopped
        Thread.currentThread().join();
    }

    private String handle(String cmd) {
        String[] parts = cmd.replaceAll("^([a-z?]+)(\\d)", "$1 $2").split("\\s+");
        String op = parts[0];
        String arg = parts.length > 1 ? parts[1] : null;
        try {
            switch (op) {
                case "h", "hv", "ht" -> {
                    long ms = Math.round((arg == null ? 3 : Double.parseDouble(arg)) * 1000);
                    LinkImpairment.Channel[] channels = switch (op) {
                        case "hv" -> new LinkImpairment.Channel[]{LinkImpairment.Channel.VIDEO};
                        case "ht" -> new LinkImpairment.Channel[]{LinkImpairment.Channel.TELEMETRY};
                        default -> LinkImpairment.Channel.values();
                    };
                    impairment.blackout(ms, channels);
                    return String.format(Locale.ROOT, "handoff blackout %.1f s: %s", ms / 1000.0,
                            op.equals("h") ? "video + telemetry + control" : op.equals("hv") ? "video" : "telemetry");
                }
                case "sig", "signal" -> {
                    String name = require(arg, "sig good|ok|meh|bad|dead|off");
                    if (name.equals("off") || name.equals("clean")) return signal.off();
                    SignalConditions.Level level = SignalConditions.find(name);
                    if (level == null) return "unknown level '" + name + "': good, ok, meh, bad, dead or off";
                    return signal.set(level);
                }
                case "tour" -> {
                    if ("off".equals(arg) || "stop".equals(arg)) return signal.stopTour();
                    return signal.tour(arg == null ? 30 : Double.parseDouble(arg));
                }
                case "ho" -> {
                    boolean fail = "fail".equals(arg) || "f".equals(arg);
                    String msArg = fail ? (parts.length > 2 ? parts[2] : null) : arg;
                    long ms = msArg == null ? -1 : Math.max(0, Long.parseLong(msArg));
                    return signal.handoff(fail, ms);
                }
                case "d" -> {
                    int ms = Integer.parseInt(require(arg, "d <ms>"));
                    String note = signal.manual();
                    impairment.setDelayMs(ms);
                    return "link delay " + impairment.delayMs() + " ms each way (round trip about "
                            + 2 * impairment.delayMs() + " ms plus encoding and display)" + note;
                }
                case "l" -> {
                    double pct = Double.parseDouble(require(arg, "l <percent>"));
                    String note = signal.manual();
                    impairment.setLossPercent(pct);
                    return "packet loss " + SignalConditions.fmtLoss(impairment.lossPercent())
                            + "% on outbound video + telemetry" + note;
                }
                case "j", "jr" -> {
                    int ms = Integer.parseInt(require(arg, op + " <ms>"));
                    String note = signal.manual();
                    impairment.setJitterMs(ms);
                    impairment.setReorder(op.equals("jr"));
                    return "jitter 0.." + impairment.jitterMs() + " ms extra on outbound video + telemetry, "
                            + (impairment.reorder() ? "packets may arrive OUT OF ORDER" : "packets stay in order") + note;
                }
                case "bridge" -> {
                    if (arg == null) return bridge.details().trim();
                    return switch (arg) {
                        case "masina" -> {
                            bridge.setMode(DroneBridge.Mode.MASINA);
                            yield "bridge masina: like the real camera. Link loss: " + DroneBridge.stabilizeMs
                                    + " ms -> centred sticks, throttle 1500, AUX1/AUX2 high; " + DroneBridge.secs(DroneBridge.failsafeMs)
                                    + " -> AUX4 high; the FC never sees signal loss";
                        }
                        case "stop" -> {
                            bridge.setMode(DroneBridge.Mode.STOP);
                            yield "bridge stop: frames pass straight through; when they stop the FC sees RX loss and runs its failsafe";
                        }
                        case "hold" -> {
                            bridge.setMode(DroneBridge.Mode.HOLD);
                            yield "bridge hold: when control stops, the last frame keeps going to the FC; it never failsafes";
                        }
                        case "reset" -> bridge.reset();
                        default -> throw new IllegalArgumentException("usage: bridge masina | stop | hold | reset");
                    };
                }
                case "frame" -> {
                    return bridge.frameCommand(cmd.trim().length() > 5 ? cmd.trim().substring(5) : null);
                }
                case "clock" -> {
                    String v = require(arg, "clock +<seconds> | clock -<seconds>");
                    return bridge.stepClock(Long.parseLong(v.startsWith("+") ? v.substring(1) : v));
                }
                case "wind" -> {
                    if (sitl == null) return "wind only applies with --betaflight or --inav";
                    // wind <m/s> [from-deg] [gust m/s]   |   wind off
                    String[] w = cmd.trim().split("\\s+");
                    if (w.length < 2) return "wind: " + sitl.physics().windText()
                            + "   (wind <m/s> [from deg, 0 = north] [gusts m/s], wind off)";
                    if (w[1].equals("off") || w[1].equals("0")) {
                        sitl.physics().setWind(0, 0, 0);
                    } else {
                        sitl.physics().setWind(Double.parseDouble(w[1]), w.length > 2 ? Double.parseDouble(w[2]) : 270,
                                w.length > 3 ? Double.parseDouble(w[3]) : 0);
                    }
                    return "wind: " + sitl.physics().windText();
                }
                case "reset" -> {
                    if (sitl == null) return "reset only applies with --betaflight or --inav";
                    sitl.reset();
                    return "quad back on the pad (disarm first if it is still armed)";
                }
                case "s" -> {
                    return health.poll();
                }
                case "r" -> {
                    control.resetStats();
                    return "stall and jitter counters reset";
                }
                case "u" -> {
                    rawUnits = !rawUnits;
                    return "channel display: " + (rawUnits ? "raw CRSF ticks (172-1811, 992 = centre)" : "microseconds");
                }
                case "i" -> {
                    return details();
                }
                case "?", "help" -> {
                    return HELP;
                }
                default -> {
                    return "unknown command '" + cmd + "' (type ? for help)";
                }
            }
        } catch (NumberFormatException e) {
            return "not a number: " + arg;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    private static String require(String arg, String usage) {
        if (arg == null) throw new IllegalArgumentException("usage: " + usage);
        return arg;
    }

    private String details() {
        ControlReceiver.Stats s = control.stats();
        FlightModel.Snapshot m = model.snapshot(System.nanoTime());
        return String.format(Locale.ROOT, """
                        control   frames %d from %s, malformed %d, CRC errors %d, dropped by blackout %d
                        telemetry sent %d, dropped %d     video %s: sent %d, dropped %d, frames drawn %d
                        model     %s%s  roll %.1f pitch %.1f hdg %.0f  alt %.1f m  speed %.1f m/s  %.2f V %.1f A %d mAh %d%%
                        impair    delay %d ms each way, loss %s%%, jitter 0..%d ms%s%s%s""",
                s.frames(), s.source(), s.malformed(), s.crcErrors(), impairment.dropped(LinkImpairment.Channel.CONTROL),
                impairment.sent(LinkImpairment.Channel.TELEMETRY), impairment.dropped(LinkImpairment.Channel.TELEMETRY),
                video == null ? "off" : video.status(), impairment.sent(LinkImpairment.Channel.VIDEO),
                impairment.dropped(LinkImpairment.Channel.VIDEO), video == null ? 0 : video.framesRendered(),
                m.mode(), m.armBlockReason().isEmpty() ? "" : " (blocked: " + m.armBlockReason() + ")",
                m.rollDeg(), m.pitchDeg(), m.headingDeg(), m.altM(), m.speedMs(), m.volts(), m.amps(), m.usedMah(),
                m.remainingPct(), impairment.delayMs(), SignalConditions.fmtLoss(impairment.lossPercent()),
                impairment.jitterMs(), impairment.reorder() ? " (reordering)" : " (in order)",
                signal.status() == null ? "" : ", " + signal.status(),
                "\n" + bridge.details() + (sitl == null ? "" : "\n" + sitl.details()
                        + "\nairframe  " + sitl.physics().airframe().summary() + "\nwind      " + sitl.physics().windText()));
    }

    private void printStatus() {
        try {
            String line = statusLine();
            synchronized (CONSOLE) {
                if (cfg.lineMode) {
                    System.out.println(line);
                } else {
                    // Never reach the window edge: a wrapped line makes every redraw scroll the console.
                    int max = consoleWidth() - 1;
                    if (line.length() > max) line = line.substring(0, max);
                    int pad = Math.max(0, Math.min(lastLineLength, max) - line.length());
                    System.out.print("\r" + line + " ".repeat(pad));
                    System.out.flush();
                    lastLineLength = line.length();
                }
            }
            maybeShowHint();
        } catch (Throwable t) {
            System.err.println("\n[status] " + t);
        }
    }

    private String statusLine() {
        ControlReceiver.Stats s = control.stats();
        FlightModel.Snapshot m = model.snapshot(System.nanoTime());
        StringBuilder b = new StringBuilder(140);
        if (s.gapMs() < 0) {
            b.append("RX waiting on :").append(cfg.controlPort);
        } else if (s.gapMs() > ControlReceiver.STALL_MS) {
            b.append(String.format(Locale.ROOT, "RX STALL %.1fs", s.gapMs() / 1000.0));
        } else if (s.heldMs() > ControlReceiver.STALL_MS) {
            // frames arriving, but the emulated link is holding them back (a tower handoff freeze)
            b.append(String.format(Locale.ROOT, "RX HELD %.1fs", s.heldMs() / 1000.0));
        } else {
            b.append(String.format(Locale.ROOT, "RX %2dHz %4.1f+-%.1fms", s.hz(), s.meanIntervalMs(), s.jitterMs()));
        }
        // Blackout goes near the front so a narrow window never cuts it off.
        long v = impairment.blackoutRemainingMs(LinkImpairment.Channel.VIDEO);
        long t = impairment.blackoutRemainingMs(LinkImpairment.Channel.TELEMETRY);
        long c = impairment.blackoutRemainingMs(LinkImpairment.Channel.CONTROL);
        if (v > 0 || t > 0 || c > 0) {
            b.append(" | BLACKOUT");
            if (v > 0) b.append(String.format(Locale.ROOT, " v%.1f", v / 1000.0));
            if (t > 0) b.append(String.format(Locale.ROOT, " t%.1f", t / 1000.0));
            if (c > 0) b.append(String.format(Locale.ROOT, " c%.1f", c / 1000.0));
        }
        long f = impairment.freezeRemainingMs();
        if (f > 0) b.append(" | HANDOFF ").append(f).append("ms");
        String sig = signal.status();
        if (sig != null) b.append(" | ").append(sig);
        String br = bridge.status();
        if (br != null) b.append(" | ").append(br);
        int[] ch = rawUnits ? s.raw() : s.micros();
        if (ch != null) {
            b.append(String.format(Locale.ROOT, " | R%4d P%4d Y%4d T%4d | A1 %4d A2 %4d A3 %4d A4 %4d",
                    ch[0], ch[1], ch[3], ch[2], ch[4], ch[5], ch[6], ch[7]));
        }
        b.append(" | ").append(m.mode());
        if (!m.armed() && !m.armBlockReason().isEmpty()) {
            b.append(sitl == null ? "(" : " ARM BLOCKED: (").append(m.armBlockReason()).append(')');
        }
        if (sitl != null) {
            String ev = sitl.recentEvent();
            if (!ev.isEmpty()) b.append(" | ").append(ev);
        }
        b.append(String.format(Locale.ROOT, " | stalls %d max %dms", s.stalls(), s.longestGapMs()));
        b.append(String.format(Locale.ROOT, " | D%d L%s%% J%d%s | ? help", impairment.delayMs(),
                SignalConditions.fmtLoss(impairment.lossPercent()), impairment.jitterMs(), impairment.reorder() ? "r" : ""));
        return b.toString();
    }

    /** Visible console width in columns (Windows console API, then COLUMNS, then 120). */
    private static int consoleWidth() {
        if (Platform.isWindows()) {
            try {
                Kernel32 k = Kernel32.INSTANCE;
                WinNT.HANDLE out = k.GetStdHandle(Wincon.STD_OUTPUT_HANDLE);
                Wincon.CONSOLE_SCREEN_BUFFER_INFO info = new Wincon.CONSOLE_SCREEN_BUFFER_INFO();
                if (k.GetConsoleScreenBufferInfo(out, info)) {
                    int w = info.srWindow.Right - info.srWindow.Left + 1;
                    if (w >= 20) return w;
                }
            } catch (Throwable ignored) {
                // fall through
            }
        }
        try {
            int cols = Integer.parseInt(System.getenv().getOrDefault("COLUMNS", ""));
            if (cols >= 20) return cols;
        } catch (NumberFormatException ignored) {
            // fall through
        }
        return 120;
    }

    private void maybeShowHint() {
        if (hintShown || (System.nanoTime() - startNs) < 8_000_000_000L) return;
        hintShown = true;
        if (control.stats().frames() == 0) {
            message("No control frames yet on UDP " + cfg.controlPort + ". Start the station with "
                    + "gradlew.bat :app:runLoopback (plain :app:run sends control to 2223, not here)\n"
                    + "and press CONNECT with drone IP 127.0.0.1.");
        }
    }

    private void message(String text) {
        synchronized (CONSOLE) {
            if (!cfg.lineMode) {
                System.out.print("\r" + " ".repeat(Math.min(lastLineLength, consoleWidth() - 1)) + "\r");
                lastLineLength = 0;
            }
            System.out.println(text);
            System.out.flush();
        }
    }

    private volatile boolean closed;

    private void shutdown() {
        if (closed) return;
        closed = true;
        ui.shutdownNow();
        signal.close();
        if (bridge != null) bridge.close();
        if (telemetry != null) telemetry.close();
        if (video != null) video.close();
        if (control != null) control.close();
        impairment.close();
        if (model != null) model.close();
    }
}
