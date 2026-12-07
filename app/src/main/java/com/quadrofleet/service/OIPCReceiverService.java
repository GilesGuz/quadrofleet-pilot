package com.quadrofleet.service;

import com.quadrofleet.ConfigLoader;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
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
        udpLocalPort = ConfigLoader.getInstance().getPropertyAsInteger("oipc.stream.receiver.port");
        interval = ConfigLoader.getInstance().getPropertyAsInteger("oipc.stream.receiver.interval");
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::telemetryReceivingProcessing);
        thread.start();
    }

    public void stop() {
        running = false;
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void telemetryReceivingProcessing() {
        try {
            socket = new DatagramSocket(udpLocalPort, InetAddress.getByName("0.0.0.0"));
            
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

                    processTelemetry(Arrays.copyOf(packet.getData(), packet.getLength()));

                    Thread.sleep(interval);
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
            Pattern pattern = Pattern.compile("Temp: (\\d+) C, R: (\\d+) KB/s, T: (\\d+) KB/s, RSSI: (\\d+), SNR: (\\d+)\\n");
            Matcher matcher = pattern.matcher(telemetry);

            if (matcher.matches()) {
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
        }
    }
}