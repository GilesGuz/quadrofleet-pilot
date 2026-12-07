package com.quadrofleet.service;

import com.quadrofleet.ConfigLoader;
import com.quadrofleet.model.FlightConfig;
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
    private final String udpTargetIp;
    private final String udpTargetPort;
    private final int interval;
    
    private DatagramSocket socket;
    private volatile boolean running = false;

    public FrameSenderService() {
        udpTargetIp = ConfigLoader.getInstance().getProperty("controller.stream.target.ip");
        udpTargetPort = ConfigLoader.getInstance().getProperty("controller.stream.target.port");
        interval = ConfigLoader.getInstance().getPropertyAsInteger("controller.stream.target.interval");
    }

    public void start() {
        if (running) return;
        running = true;
        initSocket();
        thread = new Thread(this::sendChannelsFrame);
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

    private void sendChannelsFrame() {
        while (running) {
            try {
                if (FlightConfigService.getInstance() == null) {
                   Thread.sleep(100);
                   continue;
                }

                byte[] channelsFrame = ChannelsFrame.builder()
                        .setAddress(Address.FLIGHT_CONTROLLER)
                        .setChannels(generateChannelsByFlightConfig(FlightConfigService.getInstance().getFlightConfig()))
                        .build();

                sendUdpPacket(channelsFrame);

                Thread.sleep(interval);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (!running) break;
                logger.severe("Error in sender loop: " + e.getMessage());
            }
        }
    }
    
    private static int[] generateChannelsByFlightConfig(FlightConfig flightConfig) {
        int ch5 = convertToPwm(flightConfig.getChannel5());
        int ch6 = convertToPwm(flightConfig.getChannel6());
        int ch7 = convertToPwm(flightConfig.getChannel7());
        int ch8 = convertToPwm(flightConfig.getChannel8());

        return ChannelBuilder.builder()
                .setRoll(flightConfig.getRoll())
                .setPitch(flightConfig.getPitch())
                .setYaw(flightConfig.getYaw())
                .setThrottle(flightConfig.getThrottle())
                
                .setChannel5(ch5)
                .setChannel6(ch6)
                .setChannel7(ch7)
                .setChannel8(ch8)
                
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
            logger.info("UDP sender initialized: " + udpTargetIp + ":" + udpTargetPort + " with interval " + interval + "ms");
        } catch (SocketException e) {
            logger.severe(e.getMessage());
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
                    InetAddress.getByName(udpTargetIp),
                    Integer.parseInt(udpTargetPort)
            ));
        } catch (Exception e) {
            if (running) logger.severe(e.getMessage());
        }
    }
}