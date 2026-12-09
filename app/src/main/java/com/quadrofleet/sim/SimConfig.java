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
    double lat = 0.0;
    double lon = 0.0;
    int cells = 1;
    int capacityMah = 450;

    boolean betaflight = false;   // fly Betaflight SITL instead of the built-in model
    String bfHost = "127.0.0.1";
    int bfMspPort = 5762;         // SITL UART2, set to MSP by betaflight/sitl-base.txt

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
        if (c.betaflight && c.lat == 0 && c.lon == 0) {
            // Betaflight's GPS Rescue wants a real-looking position: farmland in southwestern Ontario
            c.lat = 43.0500;
            c.lon = -80.6500;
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
                  --lat D --lon D         simulated start position (default 0, 0)
                  --cells N --capacity MAH          battery (default 1S, 450 mAh)
                  --lines                 print one status line per second instead of redrawing
                  --betaflight            fly Betaflight SITL (see betaflight/README.md) instead of the
                                          built-in model; default 4S 1300 mAh, start in SW Ontario
                  --bf-host <host>        where SITL runs (default 127.0.0.1; implies --betaflight)
                  --bf-msp-port <p>       SITL MSP port for status (default 5762 = UART2)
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
}
