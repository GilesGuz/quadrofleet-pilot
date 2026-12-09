package com.quadrofleet.sim;

import com.quadrofleet.helper.Utils;
import com.sun.jna.Platform;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Runs gst-launch-1.0 to encode H.265 RTP video, receives it on a local port and forwards each datagram
 * to the station through {@link LinkImpairment}. The picture is the simple 3D view from
 * {@link SceneRenderer} (fed over local TCP), or with --pattern a test pattern with time overlays.
 *
 * <p>gst-launch is located with the station's own detection ({@link Utils#findWindowsLocation()},
 * i.e. the GSTREAMER_1_0_ROOT_* variables), falling back to PATH.
 */
final class VideoSource implements AutoCloseable {

    /** Candidate encoders in order. Each needs an input format and low-latency, short-GOP settings. */
    private record Encoder(String element, String inputFormat, String propsTemplate) {
        List<String> tokens(int kbps, int gop) {
            List<String> t = new ArrayList<>();
            t.add(element);
            t.addAll(Arrays.asList(String.format(propsTemplate, kbps, gop).split(" ")));
            return t;
        }
    }

    private static final List<Encoder> ENCODERS = List.of(
            new Encoder("x265enc", "I420", "tune=zerolatency speed-preset=ultrafast bitrate=%d key-int-max=%d"),
            new Encoder("mfh265enc", "NV12", "bitrate=%d gop-size=%d low-latency=true"),
            new Encoder("nvh265enc", "NV12", "bitrate=%d gop-size=%d zerolatency=true"));

    private final SimConfig cfg;
    private final LinkImpairment impairment;
    private final FlightModel model;
    private final AtomicLong bytesForwarded = new AtomicLong();
    private final AtomicLong framesRendered = new AtomicLong();
    private final Deque<String> gstOutput = new ArrayDeque<>();
    private volatile Process process;
    private volatile boolean running = true;
    private DatagramSocket inSocket;
    private DatagramSocket outSocket;
    private ServerSocket sceneServer;
    private volatile String status = "off";

    VideoSource(SimConfig cfg, LinkImpairment impairment, FlightModel model) {
        this.cfg = cfg;
        this.impairment = impairment;
        this.model = model;
    }

    long bytesForwarded() {
        return bytesForwarded.get();
    }

    long framesRendered() {
        return framesRendered.get();
    }

    String status() {
        return status;
    }

    /** Starts the forwarder and gst-launch. Prints a clear message and returns false if video is unavailable. */
    boolean start() {
        try {
            inSocket = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), cfg.videoInPort));
            inSocket.setReceiveBufferSize(4 * 1024 * 1024);
            inSocket.setSoTimeout(250);
            outSocket = new DatagramSocket();
        } catch (Exception e) {
            System.out.println("[video] cannot bind 127.0.0.1:" + cfg.videoInPort + " (" + e.getMessage()
                    + "). Use --video-in-port to pick another port.");
            status = "port busy";
            return false;
        }
        Thread fwd = new Thread(this::forwardLoop, "sim-video-fwd");
        fwd.setDaemon(true);
        fwd.start();

        String binDir = gstBinDir();
        String launch = exe(binDir, "gst-launch-1.0");
        String inspect = exe(binDir, "gst-inspect-1.0");

        boolean scene = cfg.scene;
        if (scene && !(elementExists(inspect, binDir, "tcpclientsrc") && elementExists(inspect, binDir, "rawvideoparse"))) {
            System.out.println("[video] tcpclientsrc/rawvideoparse not found; showing the test pattern instead of the 3D view.");
            scene = false;
        }
        if (scene) {
            try {
                sceneServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                sceneServer.setSoTimeout(1000);
            } catch (Exception e) {
                System.out.println("[video] cannot open a local port for frames (" + e.getMessage()
                        + "); showing the test pattern instead.");
                scene = false;
            }
        }
        boolean overlays = false;
        if (scene) {
            Thread render = new Thread(this::renderLoop, "sim-render");
            render.setDaemon(true);
            render.start();
        } else {
            overlays = elementExists(inspect, binDir, "timeoverlay") && elementExists(inspect, binDir, "clockoverlay");
            if (!overlays) {
                System.out.println("[video] timeoverlay/clockoverlay not found (GStreamer 'pango' plugin); "
                        + "streaming without the burned-in clock.");
            }
        }

        List<List<String>> attempts = new ArrayList<>();
        if (cfg.encoder != null) {
            attempts.add(Arrays.asList(cfg.encoder.trim().split("\\s+")));
        } else {
            for (Encoder e : ENCODERS) {
                if (elementExists(inspect, binDir, e.element())) {
                    attempts.add(e.tokens(cfg.bitrateKbps, cfg.fps)); // GOP = 1 second
                }
            }
        }
        if (attempts.isEmpty()) {
            System.out.println("""
                    [video] No H.265 encoder found (tried x265enc, mfh265enc, nvh265enc) or gst-inspect-1.0 is missing.
                            Install the GStreamer 1.0 MSVC runtime with the "Complete" option (x265enc is in the
                            GPL codecs), check GSTREAMER_1_0_ROOT_MSVC_X86_64, or pass --encoder "<element ...>".
                            Continuing without video; use --no-video to hide this message.""");
            status = "no encoder";
            return false;
        }

        for (List<String> encoderTokens : attempts) {
            String format = cfg.encoder != null ? null : formatFor(encoderTokens.get(0));
            List<String> cmd = buildCommand(launch, encoderTokens, format, overlays, scene);
            if (launch(cmd, binDir)) {
                status = encoderTokens.get(0);
                System.out.println("[video] streaming " + (scene ? "3D view " : "test pattern ") + cfg.width + "x"
                        + cfg.height + "@" + cfg.fps + " H.265 via " + encoderTokens.get(0) + " -> 127.0.0.1:"
                        + cfg.videoInPort + " -> " + cfg.stationHost + ":" + cfg.videoPort);
                return true;
            }
            System.out.println("[video] " + encoderTokens.get(0) + " failed to start:");
            synchronized (gstOutput) {
                gstOutput.forEach(l -> System.out.println("        " + l));
            }
        }
        status = "gst failed";
        System.out.println("[video] gst-launch could not start any encoder. Continuing without video.");
        return false;
    }

    private List<String> buildCommand(String launch, List<String> encoder, String format, boolean overlays,
                                      boolean scene) {
        List<String> c = new ArrayList<>();
        c.add(launch);
        if (scene) {
            // Raw BGR frames from renderLoop over local TCP (binary-safe on Windows, unlike a stdin pipe).
            // When the simulator exits the socket closes and gst-launch ends with it.
            c.addAll(List.of("tcpclientsrc", "host=127.0.0.1", "port=" + sceneServer.getLocalPort(), "!",
                    "rawvideoparse", "width=" + cfg.width, "height=" + cfg.height, "format=bgr",
                    "framerate=" + cfg.fps + "/1", "!"));
        } else {
            c.addAll(List.of("videotestsrc", "is-live=true", "pattern=ball", "!",
                    "video/x-raw,width=" + cfg.width + ",height=" + cfg.height + ",framerate=" + cfg.fps + "/1", "!"));
        }
        if (overlays) {
            // Running time with milliseconds (top left) and wall clock (top right): a frozen image stops both.
            c.addAll(List.of("timeoverlay", "halignment=left", "valignment=top", "text=SIM", "font-desc=Sans 14", "!",
                    "clockoverlay", "halignment=right", "valignment=top", "time-format=%H:%M:%S",
                    "font-desc=Sans 14", "!"));
        }
        c.addAll(List.of("videoconvert", "!"));
        if (format != null) {
            c.addAll(List.of("video/x-raw,format=" + format, "!"));
        }
        c.addAll(encoder);
        // config-interval=-1 repeats VPS/SPS/PPS with every keyframe so a late joiner can decode.
        c.addAll(List.of("!", "h265parse", "!", "rtph265pay", "pt=96", "config-interval=-1", "!",
                "udpsink", "host=127.0.0.1", "port=" + cfg.videoInPort, "sync=false", "async=false"));
        return c;
    }

    private boolean launch(List<String> cmd, String binDir) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            if (!binDir.isEmpty()) {
                String path = System.getenv("PATH");
                pb.environment().put("PATH", binDir + File.pathSeparator + (path == null ? "" : path));
            }
            synchronized (gstOutput) {
                gstOutput.clear();
            }
            Process p = pb.start();
            WindowsJob.killWithThisProcess(p);
            Thread reader = new Thread(() -> drain(p), "sim-gst-output");
            reader.setDaemon(true);
            reader.start();
            if (p.waitFor(2500, TimeUnit.MILLISECONDS)) {
                return false;          // exited during startup: bad element/property or missing plugin
            }
            process = p;
            Thread watch = new Thread(() -> watch(p), "sim-gst-watch");
            watch.setDaemon(true);
            watch.start();
            return true;
        } catch (Exception e) {
            synchronized (gstOutput) {
                gstOutput.add("could not run " + cmd.get(0) + ": " + e.getMessage());
            }
            return false;
        }
    }

    private void watch(Process p) {
        try {
            int code = p.waitFor();
            if (running) {
                status = "gst exited";
                System.out.println("\n[video] gst-launch exited with code " + code + ". Last output:");
                synchronized (gstOutput) {
                    gstOutput.forEach(l -> System.out.println("        " + l));
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void drain(Process p) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                synchronized (gstOutput) {
                    gstOutput.addLast(line);
                    while (gstOutput.size() > 15) gstOutput.removeFirst();
                }
            }
        } catch (Exception ignored) {
            // process ended
        }
    }

    /**
     * Serves raw frames to gst-launch's tcpclientsrc at the configured frame rate. If gst-launch goes away
     * (or a different encoder is tried), the loop waits for the next connection.
     */
    private void renderLoop() {
        SceneRenderer renderer = new SceneRenderer(cfg.width, cfg.height);
        DateTimeFormatter clock = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
        long frameNs = 1_000_000_000L / cfg.fps;
        while (running) {
            try (Socket s = sceneServer.accept()) {
                s.setTcpNoDelay(true);
                OutputStream out = s.getOutputStream();
                long next = System.nanoTime();
                while (running) {
                    long now = System.nanoTime();
                    model.advance(now);
                    long n = framesRendered.incrementAndGet();
                    out.write(renderer.render(model.snapshot(now),
                            "SIM " + LocalTime.now().format(clock) + " #" + n));
                    out.flush();
                    next += frameNs;
                    long sleepNs = next - System.nanoTime();
                    if (sleepNs > 0) {
                        Thread.sleep(sleepNs / 1_000_000L, (int) (sleepNs % 1_000_000L));
                    } else if (sleepNs < -3 * frameNs) {
                        next = System.nanoTime();   // fell behind (encoder slower than real time): don't burst
                    }
                }
            } catch (SocketTimeoutException ignored) {
                // no gst-launch connected yet
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (running) status = "renderer reconnecting";
            }
        }
    }

    private void forwardLoop() {
        byte[] buf = new byte[65535];
        DatagramPacket packet = new DatagramPacket(buf, buf.length);
        InetSocketAddress dest = new InetSocketAddress(cfg.stationHost, cfg.videoPort);
        while (running) {
            try {
                packet.setLength(buf.length);
                inSocket.receive(packet);
                bytesForwarded.addAndGet(packet.getLength());
                impairment.send(LinkImpairment.Channel.VIDEO, outSocket, packet.getData(), packet.getLength(), dest);
            } catch (SocketTimeoutException ignored) {
                // keep looping
            } catch (Exception e) {
                if (running) System.err.println("\n[video] forward error: " + e.getMessage());
            }
        }
    }

    private static String formatFor(String element) {
        return ENCODERS.stream().filter(e -> e.element().equals(element)).map(Encoder::inputFormat)
                .findFirst().orElse("I420");
    }

    private static String gstBinDir() {
        if (!Platform.isWindows()) return "";
        String dir = System.getProperty("gstreamer.path", Utils.findWindowsLocation());
        return dir == null ? "" : dir;
    }

    private static String exe(String binDir, String name) {
        if (binDir.isEmpty()) return name;
        File f = new File(binDir, name + ".exe");
        return f.isFile() ? f.getAbsolutePath() : name;
    }

    private static boolean elementExists(String inspect, String binDir, String element) {
        try {
            ProcessBuilder pb = new ProcessBuilder(inspect, "--exists", element).redirectErrorStream(true);
            if (!binDir.isEmpty()) {
                String path = System.getenv("PATH");
                pb.environment().put("PATH", binDir + File.pathSeparator + (path == null ? "" : path));
            }
            Process p = pb.start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void close() {
        running = false;
        Process p = process;
        if (p != null) {
            p.destroy();
            try {
                if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) p.destroyForcibly();
            } catch (InterruptedException ignored) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        if (inSocket != null) inSocket.close();
        if (outSocket != null) outSocket.close();
        if (sceneServer != null) {
            try {
                sceneServer.close();
            } catch (Exception ignored) {
                // closing anyway
            }
        }
    }
}
