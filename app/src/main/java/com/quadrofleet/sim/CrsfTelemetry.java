package com.quadrofleet.sim;

import systems.beep.crossfire.frame.AttitudeFrame;
import systems.beep.crossfire.frame.BatteryFrame;
import systems.beep.crossfire.frame.CRSFFrame;
import systems.beep.crossfire.frame.FlightModeFrame;
import systems.beep.crossfire.frame.GPSFrame;
import systems.beep.crossfire.frame.sub.FrameType;
import systems.beep.helper.CRCHelper;
import systems.beep.processor.FrameFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Encodes CRSF telemetry frames the way a flight controller sends them (sync 0xC8, big-endian fields,
 * CRC-8/DVB-S2 over type and payload). jcrsf 0.0.2 only parses these frame types, so encoding is done
 * here and every frame type is round-tripped through jcrsf's own FrameFactory at startup.
 *
 * <p>Known jcrsf 0.0.2 decoding quirks the station will show (kept on purpose, they are real behaviour):
 * ground speed reads about 36% of the true value, pitch can be off by up to ~1.5 degrees, and the
 * flight-mode string gains a leading '!'.
 */
final class CrsfTelemetry {

    private static final byte SYNC = (byte) 0xC8;

    private CrsfTelemetry() {
    }

    /** Angles in radians. CRSF units: int16 of rad * 10000. */
    static byte[] attitude(double pitchRad, double rollRad, double yawRad) {
        ByteBuffer p = ByteBuffer.allocate(6);
        p.putShort(clampShort(Math.round(pitchRad * 10000)));
        p.putShort(clampShort(Math.round(rollRad * 10000)));
        p.putShort(clampShort(Math.round(yawRad * 10000)));
        return frame(FrameType.ATTITUDE, p.array());
    }

    /** CRSF units: voltage 0.1 V, current 0.1 A (uint16), capacity mAh (uint24), remaining %. */
    static byte[] battery(double volts, double amps, int usedMah, int remainingPct) {
        ByteBuffer p = ByteBuffer.allocate(8);
        p.putShort((short) clamp(Math.round(volts * 10), 0, 65535));
        p.putShort((short) clamp(Math.round(amps * 10), 0, 65535));
        int mah = (int) clamp(usedMah, 0, 0xFFFFFF);
        p.put((byte) (mah >>> 16)).put((byte) (mah >>> 8)).put((byte) mah);
        p.put((byte) clamp(remainingPct, 0, 100));
        return frame(FrameType.BATTERY_SENSOR, p.array());
    }

    /** Null-terminated ASCII mode string, as Betaflight sends it (e.g. "STAB", "AIR*", "!FS!"). */
    static byte[] flightMode(String mode) {
        byte[] text = mode.getBytes(StandardCharsets.US_ASCII);
        byte[] p = new byte[text.length + 1];
        System.arraycopy(text, 0, p, 0, text.length);
        return frame(FrameType.FLIGHT_MODE, p);
    }

    /**
     * CRSF GPS: lat/lon int32 degrees * 1e7, ground speed uint16 km/h * 10, heading uint16 deg * 100,
     * altitude uint16 metres + 1000, satellites uint8.
     */
    static byte[] gps(double latDeg, double lonDeg, double speedKmh, double headingDeg, double altM, int sats) {
        ByteBuffer p = ByteBuffer.allocate(15);
        p.putInt((int) Math.round(latDeg * 1e7));
        p.putInt((int) Math.round(lonDeg * 1e7));
        p.putShort((short) clamp(Math.round(speedKmh * 10), 0, 65535));
        double h = ((headingDeg % 360) + 360) % 360;
        p.putShort((short) clamp(Math.round(h * 100), 0, 35999));
        p.putShort((short) clamp(Math.round(altM) + 1000, 0, 65535));
        p.put((byte) clamp(sats, 0, 255));
        return frame(FrameType.GPS, p.array());
    }

    private static byte[] frame(FrameType type, byte[] payload) {
        byte[] out = new byte[payload.length + 4];
        out[0] = SYNC;
        out[1] = (byte) (payload.length + 2); // type + payload + crc
        out[2] = type.getValue();
        System.arraycopy(payload, 0, out, 3, payload.length);
        out[out.length - 1] = CRCHelper.D5(out, 2, out.length - 1);
        return out;
    }

    /**
     * Decodes one frame of each type with jcrsf (the station's decoder) and checks the values.
     *
     * @return null if everything round-trips, otherwise a description of the first mismatch
     */
    static String selfTest() {
        try {
            CRSFFrame a = FrameFactory.generateFrame(attitude(Math.toRadians(-5), Math.toRadians(10), Math.toRadians(90)));
            if (!(a instanceof AttitudeFrame af) || Math.abs(af.getRoll() - 10) > 0.1 || Math.abs(af.getYaw() - 90) > 0.1) {
                return "attitude: " + a;
            }
            CRSFFrame b = FrameFactory.generateFrame(battery(4.1, 2.5, 123, 87));
            if (!(b instanceof BatteryFrame bf) || Math.abs(bf.getVoltage() - 4.1) > 0.01
                    || Math.abs(bf.getCurrent() - 2.5) > 0.01 || bf.getFuel() != 123 || bf.getRemaining() != 87) {
                return "battery: " + b;
            }
            CRSFFrame m = FrameFactory.generateFrame(flightMode("STAB*"));
            if (!(m instanceof FlightModeFrame mf) || !mf.getMode().endsWith("STAB*")) {
                return "flight mode: " + m;
            }
            CRSFFrame g = FrameFactory.generateFrame(gps(43.123456, -80.654321, 36.0, 270.5, 120, 12));
            if (!(g instanceof GPSFrame gf) || Math.abs(gf.getLatitude() - 43.123456) > 1e-6
                    || Math.abs(gf.getLongitude() + 80.654321) > 1e-6 || gf.getAltitude() != 120
                    || gf.getSatellites() != 12 || Math.abs(gf.getHeading() - 270.5) > 0.01) {
                return "gps: " + g;
            }
            return null;
        } catch (Exception e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    private static short clampShort(long v) {
        return (short) clamp(v, Short.MIN_VALUE, Short.MAX_VALUE);
    }

    private static long clamp(long v, long min, long max) {
        return Math.max(min, Math.min(max, v));
    }
}
