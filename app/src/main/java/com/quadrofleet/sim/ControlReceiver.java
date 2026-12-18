package com.quadrofleet.sim;

import systems.beep.crossfire.frame.ChannelsFrame;
import systems.beep.helper.TelemetryHelper;
import systems.beep.processor.FrameProcessor;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Receives CRSF RC_CHANNELS_PACKED frames from the station and decodes them with jcrsf, the same
 * library FrameSenderService encodes with. Tracks arrival rate, inter-packet jitter and stalls as the
 * simulated aircraft sees them, i.e. after the simulated link delay.
 */
final class ControlReceiver implements AutoCloseable {

    static final long STALL_MS = 100;
    private static final int EXPECTED_LENGTH = 26;   // sync + len + type + 22 payload + crc
    private static final int INTERVAL_WINDOW = 100;

    private final DatagramSocket socket;
    private final java.util.function.Consumer<int[]> sink;   // the drone bridge
    private final LinkImpairment impairment;
    private final FrameProcessor processor = new FrameProcessor();
    private final Thread thread;
    // Decoding runs on one in-order delay line, so the link delay holds packets back without reordering them.
    private final DelayLine decoder = new DelayLine("sim-control-delay");
    private volatile boolean running = true;

    // stats (guarded by this)
    private final ArrayDeque<Long> arrivalsNs = new ArrayDeque<>();
    private final double[] intervalsMs = new double[INTERVAL_WINDOW];
    private int intervalCount;
    private int intervalPos;
    private long lastArrivalNs;     // last frame received from the station (socket)
    private long lastDeliveredNs;   // last frame handed to the drone side (after the emulated link delay)
    private long stallCount;
    private long longestGapMs;
    private int[] lastMicros;
    private int[] lastRaw;
    private String lastSource = "-";

    private final AtomicLong frames = new AtomicLong();
    private final AtomicLong malformed = new AtomicLong();
    private final AtomicLong bytes = new AtomicLong();

    ControlReceiver(int port, java.util.function.Consumer<int[]> sink, LinkImpairment impairment) throws SocketException {
        this.socket = new DatagramSocket(null);
        this.socket.bind(new InetSocketAddress("0.0.0.0", port));
        this.socket.setSoTimeout(100);
        this.sink = sink;
        this.impairment = impairment;
        this.thread = new Thread(this::loop, "sim-control-rx");
        this.thread.setDaemon(true);
    }

    void start() {
        thread.start();
    }

    private void loop() {
        byte[] buf = new byte[512];
        DatagramPacket packet = new DatagramPacket(buf, buf.length);
        while (running) {
            try {
                packet.setLength(buf.length);
                socket.receive(packet);
            } catch (SocketTimeoutException e) {
                continue;
            } catch (Exception e) {
                if (running) System.err.println("\n[control] receive error: " + e.getMessage());
                continue;
            }
            bytes.addAndGet(packet.getLength());
            if (impairment.isBlackedOut(LinkImpairment.Channel.CONTROL)) {
                impairment.countDrop(LinkImpairment.Channel.CONTROL);
                continue;
            }
            // Arrival time for the RX rate / stall stats: taken here, when the packet reaches the sim, so the
            // stats show the station's sending and the link, not hiccups in the sim's own delay/decode thread.
            long arrivalNs = System.nanoTime();
            recordArrival(arrivalNs);
            byte[] data = Arrays.copyOf(packet.getData(), packet.getLength());
            String source = packet.getAddress().getHostAddress() + ":" + packet.getPort();
            decoder.submit(impairment.delayMs() * 1_000_000L, () -> decode(data, source, arrivalNs), impairment.freezeUntilNs());
        }
    }

    private void decode(byte[] data, String source, long arrivalNs) {
        processor.processData(data, frame -> {
            if (frame instanceof ChannelsFrame cf) {
                onChannels(cf, source, arrivalNs);
            } else {
                malformed.incrementAndGet();
            }
        });
    }

    private void onChannels(ChannelsFrame cf, String source, long arrivalNs) {
        byte[] raw = cf.getRawData();
        if (raw.length != EXPECTED_LENGTH || raw[0] != (byte) 0xC8) {
            malformed.incrementAndGet();   // FrameSenderService always uses address 0xC8 and 26 bytes
        }
        int[] micros;
        int[] ticks = new int[16];
        try {
            TelemetryHelper.unpackChannels(Arrays.copyOfRange(raw, 3, raw.length - 1), ticks);
            micros = cf.getChannels();
        } catch (RuntimeException e) {
            malformed.incrementAndGet();
            return;
        }
        frames.incrementAndGet();
        sink.accept(micros);
        synchronized (this) {
            lastDeliveredNs = System.nanoTime();
            lastMicros = micros;
            lastRaw = ticks;
            lastSource = source;
        }
    }

    /**
     * Rate, interval and stall statistics, counted when a frame reaches the sim (GPT review #4): a fixed link
     * delay no longer looks like a stall, and frames still in the delay queue count. Frames dropped by an
     * emulated blackout never get here, so a blackout still shows as a stall.
     */
    private synchronized void recordArrival(long now) {
        if (lastArrivalNs != 0) {
            double gapMs = (now - lastArrivalNs) / 1e6;
            intervalsMs[intervalPos] = gapMs;
            intervalPos = (intervalPos + 1) % INTERVAL_WINDOW;
            intervalCount = Math.min(intervalCount + 1, INTERVAL_WINDOW);
            if (gapMs > STALL_MS) stallCount++;
            longestGapMs = Math.max(longestGapMs, Math.round(gapMs));
        }
        lastArrivalNs = now;
        arrivalsNs.addLast(now);
    }

    synchronized Stats stats() {
        long now = System.nanoTime();
        while (!arrivalsNs.isEmpty() && now - arrivalsNs.peekFirst() > 1_000_000_000L) {
            arrivalsNs.pollFirst();
        }
        double mean = 0, sd = 0;
        if (intervalCount > 1) {
            for (int i = 0; i < intervalCount; i++) mean += intervalsMs[i];
            mean /= intervalCount;
            for (int i = 0; i < intervalCount; i++) sd += Math.pow(intervalsMs[i] - mean, 2);
            sd = Math.sqrt(sd / intervalCount);
        }
        long gapMs = lastArrivalNs == 0 ? -1 : (now - lastArrivalNs) / 1_000_000L;
        long heldMs = lastDeliveredNs == 0 ? -1 : (now - lastDeliveredNs) / 1_000_000L;
        return new Stats(arrivalsNs.size(), mean, sd, gapMs, heldMs, stallCount, longestGapMs,
                lastMicros, lastRaw, frames.get(), malformed.get(), processor.getErrorFrameCount(), lastSource);
    }

    /** Clears stall and jitter statistics (the "r" command). */
    synchronized void resetStats() {
        stallCount = 0;
        longestGapMs = 0;
        intervalCount = 0;
        intervalPos = 0;
    }

    long bytesReceived() {
        return bytes.get();
    }

    @Override
    public void close() {
        running = false;
        decoder.close();
        socket.close();
    }

    /** gapMs: since the last frame reached the sim; heldMs: since the last one was passed on to the drone. */
    record Stats(int hz, double meanIntervalMs, double jitterMs, long gapMs, long heldMs, long stalls, long longestGapMs,
                 int[] micros, int[] raw, long frames, long malformed, int crcErrors, String source) {
    }
}
