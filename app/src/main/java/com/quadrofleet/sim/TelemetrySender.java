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
 * Advances the flight model every 50 ms and sends one CRSF frame per datagram to the station
 * (attitude 20 Hz, flight mode and GPS 5 Hz, battery 2 Hz). Also sends what the camera's masinaclient
 * sends: "INIT" once at start (to the telemetry port), and every 0.5 s a status line to the OpenIPC port
 * with RSSI and SNR always 0 (masinaclient hard-codes them), followed by a second datagram holding the
 * modem's raw AT+QENG="servingcell" answer, which carries the real signal figures.
 */
final class TelemetrySender implements AutoCloseable {

    private static final long TICK_MS = 50;

    private final Aircraft model;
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
    private long lastControlBytes, lastVideoBytes, lastOipcNs;
    private double cameraTempC = 45;
    private final java.util.function.Supplier<String> signalLevel;

    TelemetrySender(SimConfig cfg, Aircraft model, LinkImpairment impairment,
                    LongSupplier controlBytesIn, LongSupplier videoBytesOut,
                    java.util.function.Supplier<String> signalLevel) throws SocketException {
        this.signalLevel = signalLevel;
        this.model = model;
        this.impairment = impairment;
        this.socket = new DatagramSocket();
        this.crsfDest = new InetSocketAddress(cfg.stationHost, cfg.telemetryPort);
        this.oipcDest = new InetSocketAddress(cfg.stationHost, cfg.oipcPort);
        this.controlBytesIn = controlBytesIn;
        this.videoBytesOut = videoBytesOut;
    }

    void start() {
        lastOipcNs = System.nanoTime();
        byte[] init = {'I', 'N', 'I', 'T', 0};
        impairment.send(LinkImpairment.Channel.TELEMETRY, socket, init, init.length, crsfDest);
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
        model.advance(now);
        FlightModel.Snapshot s = model.snapshot(now);

        if (model instanceof TelemetrySource fc) {
            // The flight controller's own CRSF telemetry, as the SSC30KQ forwards it.
            for (byte[] f : fc.drainTelemetry()) sendCrsf(f);
            if (now - lastOipcNs >= 500_000_000L) {
                sendOipc(s, (now - lastOipcNs) / 1e9);
                lastOipcNs = now;
            }
            tick++;
            return;
        }

        sendCrsf(CrsfTelemetry.attitude(Math.toRadians(s.pitchDeg()), Math.toRadians(s.rollDeg()),
                Math.toRadians(s.yawDeg())));
        if (tick % 4 == 0) {
            sendCrsf(CrsfTelemetry.flightMode(s.mode()));
            sendCrsf(CrsfTelemetry.gps(s.lat(), s.lon(), s.speedMs() * 3.6, s.headingDeg(), s.altM(), 12));
        }
        if (tick % 10 == 0) {
            sendCrsf(CrsfTelemetry.battery(s.volts(), s.amps(), s.usedMah(), s.remainingPct()));
        }
        if (now - lastOipcNs >= 500_000_000L) {
            sendOipc(s, (now - lastOipcNs) / 1e9);
            lastOipcNs = now;
        }
        tick++;
    }

    private void sendCrsf(byte[] frame) {
        impairment.send(LinkImpairment.Channel.TELEMETRY, socket, frame, frame.length, crsfDest);
    }

    /** The two datagrams masinaclient's status thread sends every 0.5 s. */
    private void sendOipc(FlightModel.Snapshot s, double seconds) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        cameraTempC += ((s.armed() ? 58 : 48) - cameraTempC) * 0.05 + rnd.nextDouble(-0.3, 0.3);
        long ctl = controlBytesIn.getAsLong();
        long vid = videoBytesOut.getAsLong();
        int rxKBs = (int) Math.round((ctl - lastControlBytes) / 1024.0 / seconds);
        int txKBs = (int) Math.round((vid - lastVideoBytes) / 1024.0 / seconds);
        lastControlBytes = ctl;
        lastVideoBytes = vid;
        String line = String.format(Locale.ROOT, "Temp: %d C, R: %d KB/s, T: %d KB/s, RSSI: 0, SNR: 0%n",
                Math.round(cameraTempC), rxKBs, txKBs).replace("\r", "");
        byte[] data = line.getBytes(StandardCharsets.US_ASCII);
        impairment.send(LinkImpairment.Channel.TELEMETRY, socket, data, data.length, oipcDest);
        byte[] qeng = qeng(signalLevel.get(), rnd).getBytes(StandardCharsets.US_ASCII);
        impairment.send(LinkImpairment.Channel.TELEMETRY, socket, qeng, qeng.length, oipcDest);
    }

    /**
     * A Quectel-style serving-cell line for the simulated signal level (RSRP, RSRQ, RSSI, SINR). The field
     * layout follows Quectel's LTE format; the cell identity fields are made up.
     */
    static String qeng(String level, ThreadLocalRandom rnd) {
        int[] v = switch (level == null ? "clean" : level) {
            case "good" -> new int[]{-85, -8, -58, 18};
            case "ok" -> new int[]{-95, -10, -68, 10};
            case "meh" -> new int[]{-105, -13, -78, 3};
            case "bad" -> new int[]{-113, -16, -85, -2};
            case "dead" -> null;
            default -> new int[]{-80, -7, -55, 22};
        };
        if (v == null) return "+QENG: \"servingcell\",\"SEARCH\"\r\n";
        return String.format(Locale.ROOT, "+QENG: \"servingcell\",\"NOCONN\",\"LTE\",\"FDD\",302,220,1A2B3C4,123,5145,12,3,3,4D2,%d,%d,%d,%d,%d\r\n",
                v[0] + rnd.nextInt(-2, 3), v[1] + rnd.nextInt(-1, 2), v[2] + rnd.nextInt(-2, 3), v[3] + rnd.nextInt(-2, 3),
                Math.max(0, v[0] + 140 + rnd.nextInt(-2, 3)));
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        socket.close();
    }
}
