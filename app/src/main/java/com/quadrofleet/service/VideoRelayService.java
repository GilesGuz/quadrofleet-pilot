package com.quadrofleet.service;

import com.quadrofleet.ConfigLoader;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;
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
        thread = new Thread(this::relayLoop);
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
        }
    }

    private void relayLoop() {
        try {
            receiverSocket = new DatagramSocket(externalPort, InetAddress.getByName("0.0.0.0"));
            senderSocket = new DatagramSocket();

            String targetIp = ConfigLoader.getInstance().getProperty("controller.stream.target.ip");
            InetAddress localHost = InetAddress.getByName("127.0.0.1");

            logger.info("Video Relay started. Listening on " + externalPort + ", forwarding allowed IP (" + targetIp + ") to local " + INTERNAL_PORT);

            byte[] buffer = new byte[65535];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

            while (running) {
                try {
                    receiverSocket.receive(packet);
                    String senderIp = packet.getAddress().getHostAddress();
                    if (targetIp != null && !targetIp.equals(senderIp)) {
                        continue;
                    }
                    DatagramPacket relayPacket = new DatagramPacket(
                            packet.getData(),
                            packet.getLength(),
                            localHost,
                            INTERNAL_PORT
                    );
                    senderSocket.send(relayPacket);

                } catch (Exception e) {
                    if (!running) break;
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