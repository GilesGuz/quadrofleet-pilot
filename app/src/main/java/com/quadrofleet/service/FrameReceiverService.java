package com.quadrofleet.service;

import com.quadrofleet.ConfigLoader;
import systems.beep.crossfire.frame.AttitudeFrame;
import systems.beep.crossfire.frame.BatteryFrame;
import systems.beep.crossfire.frame.CRSFFrame;
import systems.beep.crossfire.frame.FlightModeFrame;
import systems.beep.crossfire.frame.GPSFrame;
import systems.beep.processor.FrameProcessor;
import systems.beep.processor.IFrameProcessor;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.logging.Logger;

public class FrameReceiverService {

    private final Logger logger = Logger.getLogger(FrameReceiverService.class.getName());
    private final IFrameProcessor frameProcessor = new FrameProcessor();
    
    private Thread thread;
    private DatagramSocket socket;
    private volatile boolean running = false;

    private final int udpLocalPort;
    private final int interval;

    public FrameReceiverService() {
        udpLocalPort = ConfigLoader.getInstance().getPropertyAsInteger("telemetry.stream.receiver.port");
        interval = ConfigLoader.getInstance().getPropertyAsInteger("telemetry.stream.receiver.interval");
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::frameReceivingProcessing);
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

    private void frameReceivingProcessing() {
        try {
            socket = new DatagramSocket(udpLocalPort, InetAddress.getByName("0.0.0.0"));
            String targetIp = ConfigLoader.getInstance().getProperty("controller.stream.target.ip");
            
            logger.info("Telemetry UDP receiver started on port " + udpLocalPort + ". Filtering for IP: " + targetIp);

            byte[] buffer = new byte[128];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

            while (running) {
                try {
                    socket.receive(packet);

                    String senderIp = packet.getAddress().getHostAddress();
                    if (targetIp != null && !targetIp.equals(senderIp)) {
                        continue;
                    }

                    frameProcessor.processData(Arrays.copyOf(packet.getData(), packet.getLength()), frame -> {
                        processFrame(frame);
                        if (frame.isTelemetry()) {
                            FlightConfigService.getInstance().getFlightStatus().setNowLastPacket();
                        }
                    });

                    Thread.sleep(interval);
                } catch (Exception e) {
                    if (!running) break; 
                    logger.severe("Error in processing loop: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            logger.severe("Could not bind socket: " + e.getMessage());
        } finally {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        }
    }

    private void processFrame(CRSFFrame frame) {
        if (frame instanceof AttitudeFrame) {
            AttitudeFrame attitudeFrame = (AttitudeFrame) frame;
            FlightConfigService.getInstance().getFlightStatus().setPitch(attitudeFrame.getPitch());
            FlightConfigService.getInstance().getFlightStatus().setRoll(attitudeFrame.getRoll());
            FlightConfigService.getInstance().getFlightStatus().setYaw(attitudeFrame.getYaw());
            FlightConfigService.getInstance().getFlightStatus().setHeading(attitudeFrame.getYaw());
        } else if (frame instanceof BatteryFrame) {
            BatteryFrame batteryFrame = (BatteryFrame) frame;
            FlightConfigService.getInstance().getFlightStatus().setVoltage(batteryFrame.getVoltage());
            FlightConfigService.getInstance().getFlightStatus().setCurrent(batteryFrame.getCurrent());
            FlightConfigService.getInstance().getFlightStatus().setFuel(batteryFrame.getFuel());
            FlightConfigService.getInstance().getFlightStatus().setRemaining(batteryFrame.getRemaining());
        } else if (frame instanceof FlightModeFrame) {
            FlightModeFrame flightModeFrame = (FlightModeFrame) frame;
            String rawMode = flightModeFrame.getMode();
            
            if (rawMode != null) {
                String displayMode = rawMode.toUpperCase();

                if (displayMode.contains("AIR") || displayMode.contains("ACRO")) {
                    displayMode = "ACRO";
                } else if (displayMode.contains("STAB") || displayMode.contains("ANGLE")) {
                    displayMode = "ANGLE";
                } else if (displayMode.contains("!FS!") || displayMode.contains("FS")) {
                    displayMode = "FAILSAFE";
                } else if (displayMode.contains("RTH")) {
                    displayMode = "RTH";
                }

                FlightConfigService.getInstance().getFlightStatus().setFlightMode(displayMode);
            }
        } else if (frame instanceof GPSFrame) {
            GPSFrame gpsFrame = (GPSFrame) frame;
            FlightConfigService.getInstance().getFlightStatus().setLatitude(gpsFrame.getLatitude());
            FlightConfigService.getInstance().getFlightStatus().setLongitude(gpsFrame.getLongitude());
            FlightConfigService.getInstance().getFlightStatus().setGroundSpeed(gpsFrame.getGroundSpeed());
            FlightConfigService.getInstance().getFlightStatus().setAltitude(gpsFrame.getAltitude());
            FlightConfigService.getInstance().getFlightStatus().setSatellites(gpsFrame.getSatellites());
        }
    }
}