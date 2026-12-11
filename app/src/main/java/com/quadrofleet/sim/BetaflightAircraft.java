package com.quadrofleet.sim;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * Betaflight SITL in the loop. What the drone bridge ({@link DroneBridge}) writes to the FC UART goes to
 * Betaflight's UDP RC input (9004). Betaflight runs its own arming checks, modes, failsafe and GPS Rescue,
 * and flies {@link QuadPhysics}. Its state comes back over MSP.
 */
final class BetaflightAircraft implements SitlAircraft {

    static final int RC_PORT = 9004;

    private final QuadPhysics physics;
    private final MspClient msp;
    private final DatagramSocket rcSocket;
    private final InetSocketAddress rcDest;
    private final long startNs = System.nanoTime();
    private volatile int[] lastChannels;
    private volatile long lastChannelsNs;
    private volatile long rcSent;

    BetaflightAircraft(SimConfig cfg) throws SocketException {
        physics = new QuadPhysics(cfg.bfHost, cfg.lat, cfg.lon, cfg.cells, cfg.capacityMah, cfg.airframe(Airframe.GENERIC));
        msp = new MspClient(cfg.bfHost, cfg.bfMspPort);
        rcSocket = new DatagramSocket();
        rcDest = new InetSocketAddress(cfg.bfHost, RC_PORT);
    }

    void start() {
        physics.start();
        msp.start();
    }

    @Override
    public void onChannels(int[] us, long nowNs) {
        lastChannels = us.clone();
        lastChannelsNs = nowNs;
        sendRc(us);
    }

    private void sendRc(int[] us) {
        ByteBuffer b = ByteBuffer.allocate(8 + 32).order(ByteOrder.LITTLE_ENDIAN);
        b.putDouble((System.nanoTime() - startNs) / 1e9);
        for (int i = 0; i < 16; i++) {
            int v = i < us.length ? us[i] : 1500;
            b.putShort((short) Math.max(800, Math.min(2200, v)));
        }
        try {
            rcSocket.send(new DatagramPacket(b.array(), b.capacity(), rcDest));
            rcSent++;
        } catch (Exception e) {
            // SITL not running yet: nothing to do
        }
    }

    @Override
    public void reset() {
        physics.reset();
    }

    @Override
    public void advance(long nowNs) {
        // the physics runs on its own 1 kHz clock
    }

    private long controlGapMs(long nowNs) {
        return lastChannels == null ? -1 : (nowNs - lastChannelsNs) / 1_000_000L;
    }

    @Override
    public FlightModel.Snapshot snapshot(long nowNs) {
        MspClient.Status s = msp.status();
        String block = "";
        if (!s.connected()) {
            block = physics.betaflightAlive() ? "no MSP" : "no SITL";
        } else if (!physics.betaflightAlive()) {
            block = "SITL up but its motor packets are not arriving: see BETAFLIGHT.md, firewall";
        } else if (!s.armed()) {
            block = String.join(" ", s.armingFlagNames());
        }
        return physics.snapshot(s.armed(), modeString(s, lastChannels), block, controlGapMs(nowNs));
    }

    /** The flight mode text Betaflight's CRSF telemetry would send (telemetry/crsf.c). */
    static String modeString(MspClient.Status s, int[] channels) {
        if (!s.connected()) return "NOFC";
        String mode = "ACRO";
        if (s.box(MspClient.BOX_FAILSAFE) || s.switchOn(MspClient.BOX_FAILSAFE, channels)) mode = "!FS!";
        else if (s.box(MspClient.BOX_GPSRESCUE) || s.switchOn(MspClient.BOX_GPSRESCUE, channels)) mode = "RTH";
        else if (s.box(MspClient.BOX_PASSTHRU)) mode = "PASS";
        else if (s.box(MspClient.BOX_POSHOLD)) mode = "POSH";
        else if (s.box(MspClient.BOX_ALTHOLD)) mode = "ALTH";
        else if (s.box(MspClient.BOX_ANGLE)) mode = "ANGL";
        else if (s.box(MspClient.BOX_HORIZON)) mode = "HOR";
        else if (s.box(MspClient.BOX_AIRMODE)) mode = "AIR";
        if (!s.armed() && !s.box(MspClient.BOX_FAILSAFE)) {
            mode += s.armingDisableFlags() != 0 ? "!" : "*";
        }
        return mode;
    }

    /** One line for the "i" command. */
    @Override
    public String details() {
        MspClient.Status s = msp.status();
        float[] m = physics.motorCommands();
        List<String> flags = s.armingFlagNames();
        return String.format(java.util.Locale.ROOT,
                "betaflight %s, MSP %s %s, motor packets %d (%s), rc sent %d%n"
                        + "          motors %.2f %.2f %.2f %.2f, arming blocked by: %s%s",
                s.connected() ? "v" + s.version() : "not connected", msp.endpoint(),
                s.connected() ? "ok" : msp.lastError(), physics.motorPackets(),
                physics.betaflightAlive() ? "live" : "none in the last second", rcSent,
                m[0], m[1], m[2], m[3], flags.isEmpty() ? "nothing" : String.join(" ", flags),
                physics.recentEvent().isEmpty() ? "" : "\n          " + physics.recentEvent());
    }

    @Override
    public String recentEvent() {
        return physics.recentEvent();
    }

    @Override
    public void close() {
        msp.close();
        physics.close();
        rcSocket.close();
    }

    @Override
    public QuadPhysics physics() {
        return physics;
    }
}
