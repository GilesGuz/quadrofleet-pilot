package com.quadrofleet.model;

import com.quadrofleet.model.map.MapPoint;

import java.util.ArrayList;
import java.util.List;

public class FlightConfig {

    private ThrottleMode throttleMode = ThrottleMode.ACRO;

    private double movementBorders = 1;
    private double activationZone = 0.1; // Мертвая зона 10%

    // Основные оси (-1.0 ... 1.0)
    private double pitch = 0;
    private boolean invertedPitch = false;
    private double roll = 0;
    private double yaw = 0;
    private double throttle = -1.0; // По умолчанию газ внизу (безопасно)

    private int pitchSensibility = 100;
    private int rollSensibility = 100;
    private int yawSensibility = 100;
    private int throttleSensibility = 100;

    // Аналоговые AUX каналы (5-8)
    private double channel5 = -1.0;
    private double channel6 = -1.0;
    private double channel7 = -1.0;
    private double channel8 = -1.0;

    private int channel9 = 0;
    private int channel10 = 0;
    private int channel11 = 0;
    private int channel12 = 0;
    private int channel13 = 0;
    private int channel14 = 0;
    private int channel15 = 0;
    private int channel16 = 0;

    private List<MapPoint> mapPoints = new ArrayList<>();

    public void flush() {
        setPitch(0);
        setRoll(0);
        setYaw(0);
        resetThrottle();
        setArmed(false);
        setMovementBorders(1);
        setThrottleMode(ThrottleMode.ACRO);
        
        this.channel5 = -1.0;
        this.channel6 = -1.0;
        this.channel7 = -1.0;
        this.channel8 = -1.0;
    }

    // Метод безопасности (вызывается при потере пульта)
    public void setFailsafeValues() {
        this.roll = 0.0;
        this.pitch = 0.0;
        this.yaw = 0.0;
        this.throttle = -1.0; // Газ в ноль
        
        this.channel5 = -1.0; // Disarm
        this.channel6 = -1.0;
        this.channel7 = -1.0;
        this.channel8 = -1.0;
    }

    public double getPitch() { return pitch; }
    public FlightConfig setPitch(double pitch) {
        this.pitch = (Math.abs(pitch) >= activationZone)
                ? pitch * (invertedPitch ? 1 : -1) * movementBorders
                : 0;
        this.pitch = processSensibility(this.pitch, this.pitchSensibility);
        return this;
    }

    public double getRoll() { return roll; }
    public FlightConfig setRoll(double roll) {
        this.roll = (Math.abs(roll) >= activationZone) ? roll * movementBorders : 0;
        this.roll = processSensibility(this.roll, this.rollSensibility);
        return this;
    }

    public double getYaw() { return yaw; }
    public FlightConfig setYaw(double yaw) {
        this.yaw = (Math.abs(yaw) >= activationZone) ? yaw * movementBorders : 0;
        this.yaw = processSensibility(this.yaw, this.yawSensibility);
        return this;
    }

    public double getThrottle() { return throttle; }
    
    // --- ИСПРАВЛЕНИЕ ЗДЕСЬ ---
    public FlightConfig setThrottle(double throttle) {
        // Если стик в центре (в мертвой зоне), ставим 0.0 (середина, 1500us), а не -1.0!
        // Иначе дрон падал бы каждый раз, когда стик проходит через центр.
        this.throttle = (Math.abs(throttle) >= activationZone) ? throttle * movementBorders : 0.0;
        
        // Можно добавить обработку чувствительности (обычно линейно)
        // this.throttle = processSensibility(this.throttle, this.throttleSensibility);
        return this;
    }

    public FlightConfig resetThrottle() {
        this.throttle = -1.0; // Принудительный сброс в минимум
        return this;
    }

    private double processSensibility(double value, int sensibility) {
        return value / 100 * sensibility;
    }

    // --- AUX Channels ---
    public double getChannel5() { return channel5; }
    public void setChannel5(double val) { this.channel5 = val; }

    public double getChannel6() { return channel6; }
    public void setChannel6(double val) { this.channel6 = val; }

    public double getChannel7() { return channel7; }
    public void setChannel7(double val) { this.channel7 = val; }

    public double getChannel8() { return channel8; }
    public void setChannel8(double val) { this.channel8 = val; }

    // --- Compatibility ---
    public boolean isArmed() { return channel5 > 0; }
    public FlightConfig setArmed(boolean armed) {
        this.channel5 = armed ? 1.0 : -1.0;
        return this;
    }

    public double getMovementBorders() { return movementBorders; }
    public FlightConfig setMovementBorders(double movementBorders) {
        this.movementBorders = movementBorders;
        return this;
    }

    public ThrottleMode getThrottleMode() { return throttleMode; }
    public FlightConfig setThrottleMode(ThrottleMode throttleMode) {
        this.throttleMode = throttleMode;
        return this;
    }

    public boolean isAngleMode() { return channel6 > 0; }
    public FlightConfig setAngleMode(double angleMode) {
        this.channel6 = angleMode;
        return this;
    }
    public FlightConfig setAngleMode(boolean active) {
        this.channel6 = active ? 1.0 : -1.0;
        return this;
    }

    public boolean isAltHoldMode() { return channel7 > 0; }
    public FlightConfig setAltHoldMode(boolean altHoldMode) {
        this.channel7 = altHoldMode ? 1.0 : -1.0;
        return this;
    }

    public List<MapPoint> getMapPoints() { return mapPoints; }

    public enum ThrottleMode { ACRO, ANGLE }
}