package com.quadrofleet.sim;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Steps the flight model every 50 ms and sends one CRSF frame per datagram to the station
 * (attitude 20 Hz, flight mode and GPS 5 Hz, battery 2 Hz), plus an OpenIPC status line once a second.
 */
final class TelemetrySender implements AutoCloseable {

    private static final long TICK_MS = 50;

    private final FlightModel model;
    private final LinkImpairment impairment;
    private final DatagramSocket socket;
    private final InetSocketAddress crsfDest;
    private final InetSocketAddress oipcDest;
    private final LongSupplier controlBytesIn;
    private final LongSupplier videoBytesOut;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sim-telemetry");
        t.setDaemon(true);
        return t;
    });

    private long tick;
    private long lastStepNs;
    private long lastControlBytes, lastVideoBytes, lastOipcNs;
    private double cameraTempC = 45;
    private int rssi = 72, snr = 24;

    TelemetrySender(SimConfig cfg, FlightModel model, LinkImpairment impairment,
                    LongSupplier controlBytesIn, LongSupplier videoBytesOut) throws SocketException {
        this.model = model;
        this.impairment = impairment;
        this.socket = new DatagramSocket();
        this.crsfDest = new InetSocketAddress(cfg.stationHost, cfg.telemetryPort);
        this.oipcDest = new InetSocketAddress(cfg.stationHost, cfg.oipcPort);
        this.controlBytesIn = controlBytesIn;
        this.videoBytesOut = videoBytesOut;
    }

    void start() {
        lastStepNs = System.nanoTime();
        lastOipcNs = lastStepNs;
        scheduler.scheduleAtFixedRate(this::safeTick, 0, TICK_MS, TimeUnit.MILLISECONDS);
    }

    private void safeTick() {
        try {
            tickOnce();
        } catch (Throwable t) {
            System.err.println("\n[telemetry] " + t);
        }
    }

    private void tickOnce() {
        long now = System.nanoTime();
        double dt = Math.min(0.5, (now - lastStepNs) / 1e9);
        lastStepNs = now;
        model.step(dt, now);
        FlightModel.Snapshot s = model.snapshot(now);

        sendCrsf(CrsfTelemetry.attitude(Math.toRadians(s.pitchDeg()), Math.toRadians(s.rollDeg()),
                Math.toRadians(s.yawDeg())));
        if (tick % 4 == 0) {
            sendCrsf(CrsfTelemetry.flightMode(s.mode()));
            sendCrsf(CrsfTelemetry.gps(s.lat(), s.lon(), s.speedMs() * 3.6, s.headingDeg(), s.altM(), 12));
        }
        if (tick % 10 == 0) {
            sendCrsf(CrsfTelemetry.battery(s.volts(), s.amps(), s.usedMah(), s.remainingPct()));
        }
        if (now - lastOipcNs >= 1_000_000_000L) {
            sendOipc(s, (now - lastOipcNs) / 1e9);
            lastOipcNs = now;
        }
        tick++;
    }

    private void sendCrsf(byte[] frame) {
        impairment.send(LinkImpairment.Channel.TELEMETRY, socket, frame, frame.length, crsfDest);
    }

    /** Matches OIPCReceiverService's regex. RSSI and SNR stay positive because the regex only accepts \d+. */
    private void sendOipc(FlightModel.Snapshot s, double seconds) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        cameraTempC += ((s.armed() ? 58 : 48) - cameraTempC) * 0.05 + rnd.nextDouble(-0.3, 0.3);
        rssi = Math.max(30, Math.min(95, rssi + rnd.nextInt(-2, 3)));
        snr = Math.max(5, Math.min(35, snr + rnd.nextInt(-1, 2)));
        long ctl = controlBytesIn.getAsLong();
        long vid = videoBytesOut.getAsLong();
        int rxKBs = (int) Math.round((ctl - lastControlBytes) / 1024.0 / seconds);
        int txKBs = (int) Math.round((vid - lastVideoBytes) / 1024.0 / seconds);
        lastControlBytes = ctl;
        lastVideoBytes = vid;
        String line = String.format(Locale.ROOT, "Temp: %d C, R: %d KB/s, T: %d KB/s, RSSI: %d, SNR: %d",
                Math.round(cameraTempC), rxKBs, txKBs, rssi, snr);
        byte[] data = line.getBytes(StandardCharsets.US_ASCII);
        impairment.send(LinkImpairment.Channel.TELEMETRY, socket, data, data.length, oipcDest);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        socket.close();
    }
}
