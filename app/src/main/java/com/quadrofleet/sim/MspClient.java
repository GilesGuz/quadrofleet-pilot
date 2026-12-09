package com.quadrofleet.sim;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Polls Betaflight SITL over MSP (v1, TCP) for its arming state, active modes and the reasons it refuses
 * to arm. Runs on its own thread and reconnects when SITL restarts.
 */
final class MspClient implements AutoCloseable {

    private static final int MSP_FC_VERSION = 3;
    private static final int MSP_BOXIDS = 119;
    private static final int MSP_STATUS_EX = 150;

    // permanent box ids (msp_box.c)
    static final int BOX_ARM = 0, BOX_ANGLE = 1, BOX_HORIZON = 2, BOX_ALTHOLD = 3, BOX_POSHOLD = 11,
            BOX_PASSTHRU = 12, BOX_FAILSAFE = 27, BOX_AIRMODE = 28, BOX_GPSRESCUE = 46;

    /** Betaflight 2026.12 arming-disable flag names, bit 0 first (fc/runtime_config.c). */
    private static final String[] ARMING_FLAGS = {
            "NOGYRO", "FAILSAFE", "RXLOSS", "NOT_DISARMED", "BOXFAILSAFE", "RUNAWAY", "CRASH", "THROTTLE",
            "ANGLE", "BOOTGRACE", "NOPREARM", "LOAD", "CALIB", "CLI", "CMS", "BST", "MSP", "PARALYZE", "GPS",
            "RESCUE_SW", "DSHOT_TELEM", "REBOOT_REQD", "DSHOT_BBANG", "NO_ACC_CAL", "MOTOR_PROTO",
            "FLIP_SWITCH", "ALT_HOLD_SW", "POS_HOLD_SW", "AUTOPILOT_SW", "ARM_SWITCH"};

    /** What Betaflight last reported. */
    record Status(boolean connected, String version, boolean armed, List<Integer> activeBoxes,
                  int armingDisableFlags, long ageMs) {

        boolean box(int permanentId) {
            return activeBoxes.contains(permanentId);
        }

        List<String> armingFlagNames() {
            List<String> names = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                if ((armingDisableFlags & (1 << i)) != 0) {
                    names.add(i < ARMING_FLAGS.length ? ARMING_FLAGS[i] : "FLAG" + i);
                }
            }
            return names;
        }
    }

    private final String host;
    private final int port;
    private final Thread thread;
    private volatile boolean running = true;
    private volatile Status status = new Status(false, "", false, List.of(), 0, -1);
    private volatile long statusNs;
    private volatile String lastError = "";

    MspClient(String host, int port) {
        this.host = host;
        this.port = port;
        thread = new Thread(this::loop, "sim-msp");
        thread.setDaemon(true);
    }

    void start() {
        thread.start();
    }

    Status status() {
        Status s = status;
        long age = statusNs == 0 ? -1 : (System.nanoTime() - statusNs) / 1_000_000L;
        boolean fresh = s.connected() && age >= 0 && age < 1500;
        return new Status(fresh, s.version(), s.armed(), s.activeBoxes(), s.armingDisableFlags(), age);
    }

    String lastError() {
        return lastError;
    }

    String endpoint() {
        return host + ":" + port;
    }

    private void loop() {
        while (running) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 1000);
                socket.setSoTimeout(1000);
                socket.setTcpNoDelay(true);
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                byte[] v = request(in, out, MSP_FC_VERSION);
                String version = v.length >= 3 ? (v[0] & 0xFF) + "." + (v[1] & 0xFF) + "." + (v[2] & 0xFF) : "?";
                byte[] ids = request(in, out, MSP_BOXIDS);
                int[] boxIds = new int[ids.length];
                for (int i = 0; i < ids.length; i++) boxIds[i] = ids[i] & 0xFF;
                lastError = "";
                while (running) {
                    status = parseStatus(request(in, out, MSP_STATUS_EX), boxIds, version);
                    statusNs = System.nanoTime();
                    Thread.sleep(100);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                lastError = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
                status = new Status(false, status.version(), false, List.of(), 0, -1);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private static Status parseStatus(byte[] p, int[] boxIds, String version) {
        ByteBuffer b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
        b.position(6);                                   // cycle time, i2c errors, sensors
        long flags = b.getInt() & 0xFFFFFFFFL;
        b.position(b.position() + 1 + 2 + 2);            // pid profile, load, profile count, rate profile
        int extra = b.get() & 0x0F;
        byte[] more = new byte[extra];
        b.get(more);
        b.get();                                         // arming flag count
        int armingFlags = b.getInt();
        List<Integer> active = new ArrayList<>();
        for (int i = 0; i < boxIds.length; i++) {
            boolean on = i < 32 ? (flags & (1L << i)) != 0
                    : (i - 32) / 8 < more.length && (more[(i - 32) / 8] & (1 << ((i - 32) % 8))) != 0;
            if (on) active.add(boxIds[i]);
        }
        return new Status(true, version, active.contains(BOX_ARM), List.copyOf(active), armingFlags, 0);
    }

    private static byte[] request(InputStream in, OutputStream out, int cmd) throws IOException {
        out.write(new byte[]{'$', 'M', '<', 0, (byte) cmd, (byte) cmd});
        out.flush();
        // read until "$M>" (or "$M!" error) for this command
        long deadline = System.nanoTime() + 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (in.read() != '$' || in.read() != 'M') continue;
            int dir = in.read();
            int size = in.read();
            int c = in.read();
            if (size < 0 || c < 0) throw new IOException("closed");
            byte[] payload = in.readNBytes(size);
            int checksum = in.read();
            int x = size ^ c;
            for (byte bt : payload) x ^= bt & 0xFF;
            if (checksum != (x & 0xFF) || c != cmd) continue;
            if (dir == '!') throw new IOException("MSP " + cmd + " not supported");
            return payload;
        }
        throw new SocketTimeoutException("no MSP reply to " + cmd);
    }

    static String describe(Status s) {
        if (!s.connected()) return "no MSP";
        return String.format(Locale.ROOT, "BF %s %s", s.version(), s.armed() ? "ARMED" : "disarmed");
    }

    @Override
    public void close() {
        running = false;
        thread.interrupt();
    }

    static String text(byte[] b) {
        return new String(b, StandardCharsets.US_ASCII);
    }
}
