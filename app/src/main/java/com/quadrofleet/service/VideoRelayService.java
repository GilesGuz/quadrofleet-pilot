package com.quadrofleet.service;

import com.quadrofleet.ConfigLoader;
import com.quadrofleet.helper.HealthMonitor;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.logging.Logger;

public class VideoRelayService {

    private final Logger logger = Logger.getLogger(VideoRelayService.class.getName());

    private Thread thread;
    private DatagramSocket receiverSocket;
    private DatagramSocket senderSocket;
    private volatile boolean running = false;

    private final int externalPort = 10900; 
    public static final int INTERNAL_PORT = 10901; 

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::relayLoop, "quadrofleet-video-relay");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        if (receiverSocket != null && !receiverSocket.isClosed()) {
            receiverSocket.close();
        }
        if (senderSocket != null && !senderSocket.isClosed()) {
            senderSocket.close();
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

    private void relayLoop() {
        try {
            receiverSocket = new DatagramSocket(externalPort, InetAddress.getByName("0.0.0.0"));
            // Reduce packet drops under load (best-effort; OS may clamp).
            try {
                receiverSocket.setReceiveBufferSize(4 << 20);
            } catch (Exception ignored) {
            }
            receiverSocket.setSoTimeout(250);
            senderSocket = new DatagramSocket();
            try {
                senderSocket.setSendBufferSize(4 << 20);
            } catch (Exception ignored) {
            }

            String targetIp = ConfigLoader.getInstance().getProperty("controller.stream.target.ip");
            long lastIpRefresh = System.currentTimeMillis();
            InetAddress localHost = InetAddress.getByName("127.0.0.1");

            logger.info("Video Relay started. Listening on " + externalPort + ", forwarding allowed IP (" + targetIp + ") to local " + INTERNAL_PORT);

            byte[] buffer = new byte[65535];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            RtpReorder reorder = new RtpReorder();
            RtpReorder.Sink toDecoder = (data, length) -> {
                try {
                    senderSocket.send(new DatagramPacket(data, length, localHost, INTERNAL_PORT));
                } catch (java.io.IOException e) {
                    if (running) logger.warning("Video relay send error: " + e.getMessage());
                }
            };

            while (running) {
                try {
                    long now = System.currentTimeMillis();
                    if (now - lastIpRefresh >= 1000) {
                        targetIp = ConfigLoader.getInstance().getProperty("controller.stream.target.ip");
                        lastIpRefresh = now;
                    }
                    int waitMs = reorder.waitMs(System.nanoTime());
                    receiverSocket.setSoTimeout(waitMs > 0 ? waitMs : 250);
                    receiverSocket.receive(packet);
                    String senderIp = packet.getAddress().getHostAddress();
                    if (targetIp != null && !targetIp.equals(senderIp)) {
                        continue;
                    }
                    HealthMonitor.markVideoRtp(packet.getData(), packet.getLength());
                    reorder.accept(packet.getData(), packet.getLength(), System.nanoTime(), toDecoder);
                    HealthMonitor.markVideoRelayPacket();
                } catch (SocketTimeoutException timeout) {
                    // Normal: allows periodic stop() checks, and gives up on a missing packet.
                    reorder.poll(System.nanoTime(), toDecoder);
                } catch (Exception e) {
                    if (!running) break;
                    logger.warning("Video relay loop error: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            logger.severe("Video Relay Error: " + e.getMessage());
        } finally {
            if (receiverSocket != null && !receiverSocket.isClosed()) receiverSocket.close();
            if (senderSocket != null && !senderSocket.isClosed()) senderSocket.close();
        }
    }
}