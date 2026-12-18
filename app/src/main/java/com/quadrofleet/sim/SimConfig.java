package com.quadrofleet.sim;

/**
 * Command-line options for the aircraft-in-the-loop simulator.
 *
 * <p>Port defaults match QuadroFleet's application.properties, except the control port.
 * On one PC the station already owns UDP 2223 for incoming telemetry, so the simulator
 * listens for control on 2225 and {@link LoopbackStation} points the station there.
 */
final class SimConfig {

    String stationHost = "127.0.0.1";
    int controlPort = 2225;       // simulator listens here for CRSF channels from the station
    int telemetryPort = 2223;     // station's telemetry.stream.receiver.port
    int oipcPort = 2224;          // station's oipc.stream.receiver.port
    int videoPort = 10900;        // station's VideoRelayService external port
    int videoInPort = 10950;      // gst-launch sends here; the simulator forwards to videoPort
    String healthUrl = "http://localhost:8090/health";

    boolean video = true;
    boolean scene = true;         // 3D view; --pattern switches to the GStreamer test pattern
    String encoder = null;        // full encoder element string override, e.g. "x265enc bitrate=800"
    int width = 640;
    int height = 360;
    int fps = 30;
    int bitrateKbps = 1000;

    boolean lineMode = false;     // print a new status line each second (for Gradle-hosted runs)
    double lat = 43.0500;         // farmland in southwestern Ontario, so maps show a real place
    double lon = -80.6500;
    int cells = 1;
    int capacityMah = 450;

    boolean betaflight = false;   // fly Betaflight SITL instead of the built-in model
    String bfHost = "127.0.0.1";
    int bfMspPort = 5762;         // SITL UART2, set to MSP by betaflight/sitl-base.txt

    boolean inav = false;         // fly INAV SITL through its MSP simulator interface
    String inavHost = "127.0.0.1";
    String inavDiff = null;
    boolean paceSpin = false;
    boolean dynamics = false;
    boolean externalRc = false;   // --rc external: leave INAV's receiver port (UART3, tcp 5762) to real camera software
    String physicsMode = "lockstep";   // interop only: lockstep (default) | thread (Friday-morning behaviour)     // --dynamics: 2.5" model + physics stepped inside the INAV loop                               // --pace sleep: no busy-wait, normal thread priority
    int inavHz = Integer.getInteger("sim.inavHz", 250);   // --inav-hz: INAV sensor/motor exchange rate
    String bridgeMode = "masina"; // --bridge masina|stop|hold: what the simulated SSC30KQ does on link loss
    String airframeName = null;   // --airframe; default generic (INAV --dynamics: micro25)
    double massKg = 0;            // --mass, overrides the airframe's (hover throttle kept)
    int hoverUs = 0;              // --hover, the throttle (us) the quad hovers at       // the quad's INAV "diff all", applied to SITL at connect (see InavConfig)

    static SimConfig parse(String[] args) {
        SimConfig c = new SimConfig();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--station" -> c.stationHost = next(args, ++i, a);
                case "--control-port" -> c.controlPort = intArg(args, ++i, a);
                case "--telemetry-port" -> c.telemetryPort = intArg(args, ++i, a);
                case "--oipc-port" -> c.oipcPort = intArg(args, ++i, a);
                case "--video-port" -> c.videoPort = intArg(args, ++i, a);
                case "--video-in-port" -> c.videoInPort = intArg(args, ++i, a);
                case "--health" -> c.healthUrl = next(args, ++i, a);
                case "--no-video" -> c.video = false;
                case "--pattern" -> c.scene = false;
                case "--encoder" -> c.encoder = next(args, ++i, a);
                case "--size" -> {
                    String[] wh = next(args, ++i, a).toLowerCase().split("x");
                    c.width = Integer.parseInt(wh[0]);
                    c.height = Integer.parseInt(wh[1]);
                }
                case "--fps" -> c.fps = intArg(args, ++i, a);
                case "--bitrate" -> c.bitrateKbps = intArg(args, ++i, a);
                case "--lines" -> c.lineMode = true;
                case "--lat" -> c.lat = Double.parseDouble(next(args, ++i, a));
                case "--lon" -> c.lon = Double.parseDouble(next(args, ++i, a));
                case "--cells" -> c.cells = intArg(args, ++i, a);
                case "--capacity" -> c.capacityMah = intArg(args, ++i, a);
                case "--betaflight" -> c.betaflight = true;
                case "--bf-host" -> {
                    c.betaflight = true;
                    c.bfHost = next(args, ++i, a);
                }
                case "--bf-msp-port" -> c.bfMspPort = intArg(args, ++i, a);
                case "--inav" -> c.inav = true;
                case "--airframe" -> c.airframeName = next(args, ++i, a);
                case "--inav-hz" -> c.inavHz = intArg(args, ++i, a);
                case "--camera-boot-frames" -> DroneBridge.bootFrames = true;
                case "--camera-config" -> {
                    String f = next(args, ++i, a);
                    try {
                        System.out.println(DroneBridge.loadConfig(java.nio.file.Path.of(f)));
                    } catch (java.io.IOException e) {
                        throw new IllegalArgumentException("--camera-config: cannot read " + f + ": " + e.getMessage());
                    }
                }
                case "--dynamics" -> c.dynamics = true;
                case "--rc" -> {
                    String v = next(args, ++i, a);
                    if (!v.equals("external") && !v.equals("sim")) throw new IllegalArgumentException("--rc sim|external");
                    c.externalRc = v.equals("external");
                }
                case "--physics" -> {
                    c.physicsMode = next(args, ++i, a);
                    if (!c.physicsMode.equals("lockstep") && !c.physicsMode.equals("thread")) {
                        throw new IllegalArgumentException("--physics lockstep|thread, not '" + c.physicsMode + "'");
                    }
                }
                case "--no-sitl-priority" -> SitlPriority.enabled = false;
                case "--pace" -> {
                    String v = i + 1 < args.length ? args[++i] : "";
                    if (!v.equals("spin") && !v.equals("sleep")) throw new IllegalArgumentException("--pace spin|sleep");
                    c.paceSpin = v.equals("spin");
                }
                case "--bridge" -> {
                    c.bridgeMode = next(args, ++i, a).toLowerCase(java.util.Locale.ROOT);
                    if (!c.bridgeMode.matches("masina|stop|hold"))
                        throw new IllegalArgumentException("--bridge masina | stop | hold");
                }
                case "--mass" -> {
                    String v = next(args, ++i, a);
                    double m = Double.parseDouble(v.toLowerCase(java.util.Locale.ROOT).replace("g", "").replace("k", ""));
                    c.massKg = m > 10 ? m / 1000 : m;        // grams or kg
                }
                case "--hover" -> c.hoverUs = intArg(args, ++i, a);
                case "--inav-host" -> {
                    c.inav = true;
                    c.inavHost = next(args, ++i, a);
                }
                case "--inav-diff" -> {
                    c.inav = true;
                    c.inavDiff = next(args, ++i, a);
                }
                case "--help", "-h" -> {
                    printUsage();
                    System.exit(0);
                }
                default -> throw new IllegalArgumentException("Unknown option: " + a + " (try --help)");
            }
        }
        // Raw BGR rows must be a multiple of 4 bytes for rawvideoparse, and encoders want even sizes.
        c.width = Math.max(64, c.width - c.width % 4);
        c.height = Math.max(64, c.height - c.height % 2);
        c.fps = Math.max(5, Math.min(60, c.fps));
        if (c.betaflight && c.inav) throw new IllegalArgumentException("--betaflight and --inav: pick one");
        if (c.inav && c.cells == 1 && !hasOption(args, "--cells")) {
            c.cells = 3;                 // the 2.5" quad flies a 3S 650 mAh pack
            c.capacityMah = hasOption(args, "--capacity") ? c.capacityMah : 650;
        }
        if (c.betaflight && c.cells == 1 && !hasOption(args, "--cells")) {
            c.cells = 4;
            c.capacityMah = hasOption(args, "--capacity") ? c.capacityMah : 1300;
        }
        return c;
    }

    static void printUsage() {
        System.out.println("""
                QuadroFleet aircraft-in-the-loop simulator

                  --station <host>        where to send telemetry/video (default 127.0.0.1)
                  --control-port <p>      listen for CRSF channels (default 2225; use 2223 on a second PC)
                  --telemetry-port <p>    station CRSF telemetry port (default 2223)
                  --oipc-port <p>         station OpenIPC status port (default 2224)
                  --video-port <p>        station video port (default 10900)
                  --video-in-port <p>     local port gst-launch sends to (default 10950)
                  --health <url>          station health URL (default http://localhost:8090/health)
                  --no-video              do not start gst-launch
                  --pattern               GStreamer test pattern instead of the 3D view
                  --encoder "<element>"   H.265 encoder element and properties to use instead of auto-detect
                  --size WxH --fps N --bitrate KBPS   video settings (default 640x360, 30, 1000)
                  --lat D --lon D         start position (default 43.05, -80.65, farmland in SW Ontario)
                  --cells N --capacity MAH          battery (default 1S, 450 mAh)
                  --lines                 print one status line per second instead of redrawing
                  --betaflight            fly Betaflight SITL (see betaflight/README.md) instead of the
                                          built-in model; default battery 4S 1300 mAh
                  --bf-host <host>        where SITL runs (default 127.0.0.1; implies --betaflight)
                  --bf-msp-port <p>       SITL MSP port for status (default 5762 = UART2)
                  --inav                  fly INAV SITL (see INAV.md): sensors and motors over its MSP
                                          simulator interface on tcp 5761, CRSF RC and telemetry on tcp 5762;
                                          default battery 3S 650 mAh
                  --inav-host <host>      where INAV SITL runs (default 127.0.0.1; implies --inav)
                  --bridge <mode>         what the simulated SSC30KQ does when the station goes quiet: masina
                                          (its firmware today: built-in frames), stop (goes silent, so the
                                          FC's own failsafe runs), hold (repeats the last frame)
                  --pace spin             busy-wait timing at high priority (default sleep; spin starved SITL on
                                          a busy Windows PC)
                  --no-sitl-priority      don't raise inav_SITL.exe to High priority on Windows (default: raise it
                                          at every connect; at normal priority it stalls on a busy 4-core PC)
                  --dynamics              INAV: fly the 2.5" model with physics stepped inside the INAV loop
                                          (more like the real quad, needs a PC with CPU to spare). Default:
                                          generic quad, own physics thread: robust, for testing how the
                                          controller, station, camera and FC work together
                  --rc external           INAV: don't connect to INAV's receiver port (tcp 5762); real camera
                                          software (qfbridge, masinaclient under qemu) drives it instead
                  --camera-config <file>  timeouts from a masinaclient config.txt (default: the owner's 2.5"
                                          camera, camera/config.txt: 250 ms / 10 s / 300 s; stock image:
                                          camera/config-stock.txt, 5 s)
                  --camera-boot-frames    the emulated camera sends its link-loss frames from start-up, like the
                                          real one (default: silent until the station has been heard once)
                  --inav-hz <n>           how often INAV gets sensor data (default 250; 500 only if "i" shows
                                          it keeping up: rate near 500, worst gap a few ms)
                  --airframe <name>       physics: micro25 (the 2.5", default with --inav) or generic (350 g,
                                          default with --betaflight)
                  --mass <g>              all-up weight, e.g. --mass 268 (thrust is re-calibrated so the quad
                                          still hovers at its hover throttle)
                  --hover <us>            throttle the real quad hovers at (micro25: 1310)
                  --inav-diff <file>      the quad's INAV "diff all": applied to SITL at connect (sensor chips
                                          and serial ports adapted, everything else as is); INAV restarts
                """);
    }

    private static boolean hasOption(String[] args, String opt) {
        for (String a : args) {
            if (a.equals(opt)) return true;
        }
        return false;
    }

    private static String next(String[] args, int i, String opt) {
        if (i >= args.length) throw new IllegalArgumentException(opt + " needs a value");
        return args[i];
    }

    private static int intArg(String[] args, int i, String opt) {
        return Integer.parseInt(next(args, i, opt));
    }

    /** The airframe to fly: --airframe (or the mode's default), with --mass and --hover applied. */
    Airframe airframe(Airframe modeDefault) {
        Airframe a = airframeName == null ? modeDefault : Airframe.byName(airframeName);
        if (massKg > 0) a = a.withMass(massKg);
        if (hoverUs > 0) a = a.withHoverCmd(Math.max(0.05, Math.min(0.9, (hoverUs - 1000) / 1000.0)));
        return a;
    }
}
