package com.quadrofleet.model;

import java.time.LocalDateTime;

public class FlightStatus {

    /** The aircraft's armed state as its flight-mode telemetry reports it. */
    public enum ArmState { UNKNOWN, DISARMED, ARMING_BLOCKED, ARMED }

    /** After this long without a flight-mode frame the armed state is shown as unknown. */
    public static final long MODE_STALE_MS = 1500;

    // Telemetry

    private volatile ArmState armState = ArmState.UNKNOWN;

    private volatile long lastModeNanos;      // System.nanoTime() of the last flight-mode frame, 0 = none

    private volatile String rawFlightMode;    // the mode text as the FC sent it (type byte removed)

    private volatile boolean armStateUnreported; // the last mode text (failsafe) did not say whether armed

    private volatile long lastTelemetryNanos; // System.nanoTime() of the last decoded telemetry frame, 0 = none

    /** After this long without any telemetry frame the OSD reports telemetry as lost. */
    public static final long TELEMETRY_STALE_MS = 1500;

    private boolean angleMode;

    private boolean altHoldMode;

    private volatile String flightMode;

    private double pitch;

    private double roll;

    private double yaw;

    private double throttle;

    private LocalDateTime lastPacket;

    // OpenIPC Telemetry

    private int boardTemperature;

    private int rxSpeed;

    private int txSpeed;

    private int rssi;

    private int snr;

    private String gsmStatus;

    // Battery

    private volatile long batteryNanos;   // System.nanoTime() of the last battery frame, 0 = none

    private double voltage;

    private double current;

    private double fuel;

    private double remaining;

    // GPS

    private double latitude;

    private double longitude;

    private double groundSpeed;

    private double heading;

    private int altitude;

    private int satellites;

    /**
     * Resets all the flight status data to their default values.
     * Sets numeric fields to zero and string fields to null.
     */
    public void flush() {
        armState = ArmState.UNKNOWN;
        lastModeNanos = 0;
        rawFlightMode = null;
        armStateUnreported = false;
        lastTelemetryNanos = 0;
        setAngleMode(false);
        setAltHoldMode(false);
        setFlightMode(null);
        setPitch(0);
        setRoll(0);
        setYaw(0);
        setThrottle(0);

        setLastPacket(null);

        setBoardTemperature(0);
        setRxSpeed(0);
        setTxSpeed(0);
        setRssi(0);
        setSnr(0);
        setGsmStatus("");

        batteryNanos = 0;
        setVoltage(0);
        setCurrent(0);
        setFuel(0);
        setRemaining(0);

        setLatitude(0);
        setLongitude(0);
        setGroundSpeed(0);
        setHeading(0);
        setAltitude(0);
        setSatellites(0);
    }

    /**
     * Updates the last packet timestamp to the current date and time.
     */
    public void setNowLastPacket() {
        lastPacket = LocalDateTime.now();
        lastTelemetryNanos = System.nanoTime();
    }

    /** Milliseconds since the last decoded telemetry frame (monotonic clock), or -1 if none since the last flush. */
    public long getTelemetryAgeMs() {
        long t = lastTelemetryNanos;
        return t == 0 ? -1 : (System.nanoTime() - t) / 1_000_000L;
    }

    /**
     * Checks if the last packet timestamp is older than 10 seconds from the current date and time.
     *
     * @return true if the last packet is older than 10 seconds, false otherwise.
     */
    public boolean isLastPacketExpired() {
        return lastPacket != null && LocalDateTime.now().minusSeconds(10).isAfter(lastPacket);
    }

    /**
     * Records a flight-mode frame. {@code state} null means the text does not say (failsafe): the state
     * reads UNKNOWN, and the last reported state is kept for display.
     */
    public void updateFlightMode(String raw, String display, ArmState state) {
        this.rawFlightMode = raw;
        this.flightMode = display;
        if (state != null) this.armState = state;
        this.armStateUnreported = state == null;
        this.lastModeNanos = System.nanoTime();
    }

    /**
     * The armed state, or UNKNOWN when no flight-mode frame arrived in the last {@link #MODE_STALE_MS} or
     * the last one did not say (Betaflight's "!FS!" is sent whether or not it is still armed).
     */
    public ArmState getArmState() {
        long age = getFlightModeAgeMs();
        return age < 0 || age > MODE_STALE_MS || armStateUnreported ? ArmState.UNKNOWN : armState;
    }

    /** The last state the telemetry reported, however old. */
    public ArmState getLastReportedArmState() {
        return armState;
    }

    /** Milliseconds since the last flight-mode frame, or -1 if none since the last flush. */
    public long getFlightModeAgeMs() {
        long t = lastModeNanos;
        return t == 0 ? -1 : (System.nanoTime() - t) / 1_000_000L;
    }

    public String getRawFlightMode() {
        return rawFlightMode;
    }

    public LocalDateTime getLastPacket() {
        return lastPacket;
    }

    public FlightStatus setLastPacket(LocalDateTime lastPacket) {
        this.lastPacket = lastPacket;
        return this;
    }

    public int getBoardTemperature() {
        return boardTemperature;
    }

    public FlightStatus setBoardTemperature(int boardTemperature) {
        this.boardTemperature = boardTemperature;
        return this;
    }

    public int getRxSpeed() {
        return rxSpeed;
    }

    public FlightStatus setRxSpeed(int rxSpeed) {
        this.rxSpeed = rxSpeed;
        return this;
    }

    public int getTxSpeed() {
        return txSpeed;
    }

    public FlightStatus setTxSpeed(int txSpeed) {
        this.txSpeed = txSpeed;
        return this;
    }

    public int getRssi() {
        return rssi;
    }

    public FlightStatus setRssi(int rssi) {
        this.rssi = rssi;
        return this;
    }

    public int getSnr() {
        return snr;
    }

    public FlightStatus setSnr(int snr) {
        this.snr = snr;
        return this;
    }

    public String getGsmStatus() {
        return gsmStatus;
    }

    public FlightStatus setGsmStatus(String gsmStatus) {
        this.gsmStatus = gsmStatus;
        return this;
    }

    public double getPitch() {
        return pitch;
    }

    public FlightStatus setPitch(double pitch) {
        this.pitch = pitch;
        return this;
    }

    public double getRoll() {
        return roll;
    }

    public FlightStatus setRoll(double roll) {
        this.roll = roll;
        return this;
    }

    public double getYaw() {
        return yaw;
    }

    public FlightStatus setYaw(double yaw) {
        this.yaw = yaw;
        return this;
    }

    public double getThrottle() {
        return throttle;
    }

    public FlightStatus setThrottle(double throttle) {
        this.throttle = throttle;
        return this;
    }

    public String getFlightMode() {
        return flightMode;
    }

    public FlightStatus setFlightMode(String flightMode) {
        this.flightMode = flightMode;
        return this;
    }

    /** True only when fresh telemetry says the aircraft is armed. */
    public boolean isArmed() {
        return getArmState() == ArmState.ARMED;
    }

    public FlightStatus setArmed(boolean armed) {
        this.armState = armed ? ArmState.ARMED : ArmState.DISARMED;
        return this;
    }

    public boolean isAngleMode() {
        return angleMode;
    }

    public FlightStatus setAngleMode(boolean angleMode) {
        this.angleMode = angleMode;
        return this;
    }

    public boolean isAltHoldMode() {
        return altHoldMode;
    }

    public FlightStatus setAltHoldMode(boolean altHoldMode) {
        this.altHoldMode = altHoldMode;
        return this;
    }

    /** Call after setting the values of a battery frame. */
    public void markBattery() {
        batteryNanos = System.nanoTime();
    }

    /** System.nanoTime() of the last battery frame, 0 when there was none since the last flush. */
    public long getBatteryNanos() {
        return batteryNanos;
    }

    public double getVoltage() {
        return voltage;
    }

    public FlightStatus setVoltage(double voltage) {
        this.voltage = voltage;
        return this;
    }

    public double getCurrent() {
        return current;
    }

    public FlightStatus setCurrent(double current) {
        this.current = current;
        return this;
    }

    public double getFuel() {
        return fuel;
    }

    public FlightStatus setFuel(double fuel) {
        this.fuel = fuel;
        return this;
    }

    public double getRemaining() {
        return remaining;
    }

    public FlightStatus setRemaining(double remaining) {
        this.remaining = remaining;
        return this;
    }

    public double getLatitude() {
        return latitude;
    }

    public FlightStatus setLatitude(double latitude) {
        this.latitude = latitude;
        return this;
    }

    public double getLongitude() {
        return longitude;
    }

    public FlightStatus setLongitude(double longitude) {
        this.longitude = longitude;
        return this;
    }

    public double getGroundSpeed() {
        return groundSpeed;
    }

    public FlightStatus setGroundSpeed(double groundSpeed) {
        this.groundSpeed = groundSpeed;
        return this;
    }

    public double getHeading() {
        return heading;
    }

    public FlightStatus setHeading(double heading) {
        this.heading = heading;
        return this;
    }

    public int getAltitude() {
        return altitude;
    }

    public FlightStatus setAltitude(int altitude) {
        this.altitude = altitude;
        return this;
    }

    public int getSatellites() {
        return satellites;
    }

    public FlightStatus setSatellites(int satellites) {
        this.satellites = satellites;
        return this;
    }

}
