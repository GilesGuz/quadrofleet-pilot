package com.quadrofleet.service;

import com.quadrofleet.ConfigLoader;
import com.quadrofleet.helper.HealthMonitor;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class OIPCReceiverService {

    private final Logger logger = Logger.getLogger(OIPCReceiverService.class.getName());

    private Thread thread;
    private DatagramSocket socket;
    private volatile boolean running = false;

    private final int udpLocalPort;
    private final int interval;

    public OIPCReceiverService() {
        ConfigLoader cfg = ConfigLoader.getInstance();
        udpLocalPort = cfg.getIntClamped("oipc.stream.receiver.port", 12000, 1, 65535);
        interval = cfg.getIntClamped("oipc.stream.receiver.interval", 500, 50, 5000);
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::telemetryReceivingProcessing, "quadrofleet-oipc-rx");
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

    private void telemetryReceivingProcessing() {
        try {
            socket = new DatagramSocket(udpLocalPort, InetAddress.getByName("0.0.0.0"));
            try {
                socket.setReceiveBufferSize(1 << 20);
            } catch (Exception ignored) {
            }
            // Use SO_TIMEOUT so we can re-check `running` periodically.
            socket.setSoTimeout(Math.max(100, interval));
            
            String targetIp = ConfigLoader.getInstance().getProperty("controller.stream.target.ip");
            
            logger.info("OpenIPC UDP receiver started on port " + udpLocalPort + ". Filtering for IP: " + targetIp);

            byte[] buffer = new byte[256];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

            while (running) {
                try {
                    socket.receive(packet);

                    String senderIp = packet.getAddress().getHostAddress();
                    if (targetIp != null && !targetIp.equals(senderIp)) {
                        continue;
                    }

                    HealthMonitor.markOipcPacket();

                    processTelemetry(Arrays.copyOf(packet.getData(), packet.getLength()));
                } catch (SocketTimeoutException timeout) {
                    // Normal: allows the loop to re-check `running` periodically.
                } catch (Exception e) {
                    if (!running) break;
                    logger.severe("Error OIPC loop: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            logger.severe("Could not bind OIPC socket: " + e.getMessage());
        } finally {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        }
    }

    private void processTelemetry(byte[] bytes) {
        String telemetry = new String(bytes);

        if (telemetry.contains("RSSI")) {
            // Be tolerant of optional whitespace/newlines or extra text.
            Pattern pattern = Pattern.compile("Temp:\\s*(\\d+)\\s*C,\\s*R:\\s*(\\d+)\\s*KB/s,\\s*T:\\s*(\\d+)\\s*KB/s,\\s*RSSI:\\s*(\\d+),\\s*SNR:\\s*(\\d+)");
            Matcher matcher = pattern.matcher(telemetry);

            if (matcher.find()) {
                int temperature = Integer.parseInt(matcher.group(1));
                int rxSpeed = Integer.parseInt(matcher.group(2));
                int txSpeed = Integer.parseInt(matcher.group(3));
                int rssi = Integer.parseInt(matcher.group(4));
                int snr = Integer.parseInt(matcher.group(5));

                FlightConfigService.getInstance().getFlightStatus().setBoardTemperature(temperature);
                FlightConfigService.getInstance().getFlightStatus().setRxSpeed(rxSpeed);
                FlightConfigService.getInstance().getFlightStatus().setTxSpeed(txSpeed);
                FlightConfigService.getInstance().getFlightStatus().setRssi(rssi);
                FlightConfigService.getInstance().getFlightStatus().setSnr(snr);
            }
        } else {
            FlightConfigService.getInstance().getFlightStatus().setGsmStatus(telemetry);
            com.quadrofleet.helper.LinkQuality.modemLine(telemetry);
        }
    }
}