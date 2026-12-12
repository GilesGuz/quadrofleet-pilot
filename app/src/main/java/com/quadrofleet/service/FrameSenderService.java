package com.quadrofleet.service;

import com.quadrofleet.model.FlightStatus;

import com.quadrofleet.ConfigLoader;
import com.quadrofleet.model.FlightConfig;
import com.quadrofleet.helper.HealthMonitor;
import systems.beep.crossfire.ChannelBuilder;
import systems.beep.crossfire.frame.ChannelsFrame;
import systems.beep.crossfire.frame.sub.Address;
import systems.beep.helper.TelemetryHelper;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.util.logging.Logger;

public class FrameSenderService {

    private final Logger logger = Logger.getLogger(FrameSenderService.class.getName());

    private Thread thread;

    // Config (validated)
    private final String udpTargetIp;
    private final int udpTargetPort;
    private final int intervalMs;

    private InetAddress targetAddress;
    
    private DatagramSocket socket;
    private volatile boolean running = false;

    public FrameSenderService() {
        ConfigLoader cfg = ConfigLoader.getInstance();
        udpTargetIp = cfg.getProperty("controller.stream.target.ip");

        // Fail closed: defaults that keep the process alive but clearly signal misconfig.
        int port = cfg.getIntClamped("controller.stream.target.port", 0, 1, 65535);
        udpTargetPort = port;

        // Control link should be snappy but stable; clamp to avoid 0ms busy-loops.
        intervalMs = cfg.getIntClamped("controller.stream.target.interval", 50, 10, 1000);
    }

    public void start() {
        if (running) return;

        if (!validateConfig()) {
            logger.severe("FrameSenderService not started due to invalid config.");
            return;
        }

        running = true;
        initSocket();
        thread = new Thread(this::sendChannelsFrame, "quadrofleet-control-tx");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void sendChannelsFrame() {
        long next = System.nanoTime();
        final long periodNanos = intervalMs * 1_000_000L;

        final long startNs = System.nanoTime();
        while (running) {
            try {
                int[] channels = channelsToSend(startNs);
                if (channels != null) {
                    byte[] channelsFrame = ChannelsFrame.builder()
                            .setAddress(Address.FLIGHT_CONTROLLER)
                            .setChannels(channels)
                            .build();
                    sendUdpPacket(channelsFrame);
                }

                next += periodNanos;
                long sleepNanos = next - System.nanoTime();
                if (sleepNanos > 0) {
                    Thread.sleep(sleepNanos / 1_000_000L, (int) (sleepNanos % 1_000_000L));
                } else {
                    // If we fell behind, reset schedule to now (prevents drift spirals).
                    next = System.nanoTime();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (!running) break;
                logger.severe("Error in sender loop: " + e.getMessage());
                // Small backoff so a persistent failure doesn't spin the CPU.
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }
    
    /**
     * The frame to send now: the controller's sticks, or the rescue frame (RescueService) when the controller
     * is gone while the aircraft is armed, or RTH/HOLD was clicked. Null = send nothing this tick: right after
     * CONNECT with no live controller, wait (up to 1.5 s) until the aircraft has said whether it is armed,
     * so a station restart can't send "disarm" to an aircraft in the air (review L4).
     */
    private boolean sessionStarted;

    int[] channelsToSend(long startNs) {
        FlightConfig fc = FlightConfigService.getInstance().getFlightConfig();
        RescueService rescue = RescueService.getInstance();
        boolean live = GamepadService.controllerLive();
        double[] aux = {fc.getChannel5(), fc.getChannel6(), fc.getChannel7(), fc.getChannel8()};
        if (live) rescue.noteLiveFrame(aux);
        FlightStatus status = FlightConfigService.getInstance().getFlightStatus();
        boolean armStateKnown = status.getArmState() != FlightStatus.ArmState.UNKNOWN
                || status.getLastReportedArmState() != FlightStatus.ArmState.UNKNOWN;
        if (!sessionStarted) {
            // Send nothing until the aircraft has said whether it is armed: no guessing in either direction
            // (audit C2). With a live controller give up after 3 s (no telemetry) and let the pilot fly; with no
            // controller keep waiting, there is nothing safe to send for an aircraft in an unknown state.
            if (!armStateKnown && (!live || System.nanoTime() - startNs < 3_000_000_000L)) return null;
            sessionStarted = true;
            rescue.startSession(live, live && aux[rescue.armChannel() - 5] > 0.5);
        }
        if (!live && rescue.enabled() && !rescue.active() && rescue.aircraftArmed()) {
            rescue.controllerLost(GamepadService.everConnected() ? "controller lost" : "no controller");
        }
        double[] sticks = {fc.getRoll(), fc.getPitch(), fc.getYaw(), fc.getThrottle()};
        int[] auxUs = {convertToPwm(aux[0]), convertToPwm(aux[1]), convertToPwm(aux[2]), convertToPwm(aux[3])};
        if (rescue.active()) {
            rescue.observeAircraft();
            if (rescue.active()) {                       // may have just handed back: then use the live values
                sticks = rescue.rescueSticks();
                auxUs = rescue.rescueAux(auxUs);
            }
        }
        int a = rescue.armChannel() - 5;
        auxUs[a] = rescue.gateArm(auxUs[a], live, aux[a]);
        return buildChannels(sticks, auxUs);
    }

    private static int[] buildChannels(double[] sticks, int[] aux) {
        return ChannelBuilder.builder()
                .setRoll(sticks[0])
                .setPitch(sticks[1])
                .setYaw(sticks[2])
                .setThrottle(sticks[3])

                .setChannel5(aux[0])
                .setChannel6(aux[1])
                .setChannel7(aux[2])
                .setChannel8(aux[3])
                
                .setChannel9(TelemetryHelper.FAILSAFE_MICROSECONDS_VALUE)
                .setChannel10(TelemetryHelper.FAILSAFE_MICROSECONDS_VALUE)
                .setChannel11(TelemetryHelper.FAILSAFE_MICROSECONDS_VALUE)
                .setChannel12(TelemetryHelper.FAILSAFE_MICROSECONDS_VALUE)
                .setChannel13(TelemetryHelper.FAILSAFE_MICROSECONDS_VALUE)
                .setChannel14(TelemetryHelper.FAILSAFE_MICROSECONDS_VALUE)
                .setChannel15(TelemetryHelper.FAILSAFE_MICROSECONDS_VALUE)
                .setChannel16(TelemetryHelper.FAILSAFE_MICROSECONDS_VALUE)
                .build();
    }

    private static int convertToPwm(double val) {
        double clamped = Math.max(-1.0, Math.min(1.0, val));
        return (int) (1500 + (clamped * 500));
    }

    private void initSocket() {
        try {
            socket = new DatagramSocket();
            // Best-effort: increase outbound buffer to reduce packet drops under transient load.
            try {
                socket.setSendBufferSize(1 << 20);
            } catch (Exception ignored) {
            }

            // Resolve once; if the address changes at runtime, sendUdpPacket() will re-resolve on failure.
            targetAddress = InetAddress.getByName(udpTargetIp);

            logger.info("UDP sender initialized: " + udpTargetIp + ":" + udpTargetPort + " with interval " + intervalMs + "ms");
        } catch (SocketException e) {
            logger.severe(e.getMessage());
        } catch (Exception e) {
            logger.severe("Failed to resolve target address: " + e.getMessage());
        }
    }

    private boolean isInitialized() {
        return socket != null && !socket.isClosed();
    }

    private void sendUdpPacket(byte[] data) {
        if (!isInitialized()) return;
        try {
            socket.send(new DatagramPacket(
                    data,
                    data.length,
                    targetAddress,
                    udpTargetPort
            ));
            HealthMonitor.markControlSend();
        } catch (Exception e) {
            if (running) {
                logger.severe("UDP send failed: " + e.getMessage());
                // If DNS / routing changes (rare, but possible with some 4G setups), try to re-resolve.
                try {
                    targetAddress = InetAddress.getByName(udpTargetIp);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private boolean validateConfig() {
        if (udpTargetIp == null || udpTargetIp.trim().isEmpty()) {
            logger.severe("Missing controller.stream.target.ip");
            return false;
        }
        if (udpTargetPort <= 0 || udpTargetPort > 65535) {
            logger.severe("Invalid controller.stream.target.port: " + udpTargetPort);
            return false;
        }
        return true;
    }
}