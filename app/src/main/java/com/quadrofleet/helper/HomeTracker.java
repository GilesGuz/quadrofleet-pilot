package com.quadrofleet.helper;

import com.quadrofleet.ConfigLoader;
import com.quadrofleet.model.FlightStatus;
import com.quadrofleet.service.FlightConfigService;

/**
 * Home for the OSD: where the aircraft armed, like INAV's own home (where RTH goes), and whether its heading
 * can be trusted yet.
 *
 * <ul>
 * <li>Home is taken at the first good GPS fix (lat/lon set, at least {@code osd.home.minSats} satellites, default
 * 6) after a seen disarmed -> armed change. Joining an aircraft that is already flying doesn't move it (we
 * don't know where it armed), and a new arming replaces it. Reconnecting the station keeps it.</li>
 * <li>Without a compass INAV's heading is only meaningful once the quad has flown at least 3 m/s since arming
 * (GPS course). Until the station has seen that ground speed, {@link #headingTrusted()} is false and the OSD
 * hides the marks on the compass tape. {@code osd.heading.trustSpeed} (m/s, default 3.0; 0 for a quad with
 * a compass, e.g. the 10") changes the threshold.</li>
 * </ul>
 */
public final class HomeTracker {

    private static FlightStatus.ArmState lastState = FlightStatus.ArmState.UNKNOWN;
    private static boolean sawDisarmed;
    private static boolean waitingForFix;
    private static boolean hasHome;
    private static double homeLat, homeLon;
    private static double maxSpeedSinceArm;

    private HomeTracker() {
    }

    /** Called from the OSD refresh; cheap. */
    public static synchronized void update() {
        FlightStatus s = FlightConfigService.getInstance().getFlightStatus();
        FlightStatus.ArmState st = s.getArmState();
        if (st == FlightStatus.ArmState.DISARMED || st == FlightStatus.ArmState.ARMING_BLOCKED) {
            sawDisarmed = true;
            maxSpeedSinceArm = 0;
        }
        if (st == FlightStatus.ArmState.ARMED && lastState != FlightStatus.ArmState.ARMED && sawDisarmed) {
            // a real arming we watched happen: a new flight, a new home
            waitingForFix = true;
            maxSpeedSinceArm = 0;
            sawDisarmed = false;
        }
        if (st != FlightStatus.ArmState.UNKNOWN) lastState = st;

        if (st == FlightStatus.ArmState.ARMED) {
            maxSpeedSinceArm = Math.max(maxSpeedSinceArm, s.getGroundSpeed());
            if (waitingForFix && goodFix(s)) {
                homeLat = s.getLatitude();
                homeLon = s.getLongitude();
                hasHome = true;
                waitingForFix = false;
            }
        }
    }

    private static boolean goodFix(FlightStatus s) {
        return (s.getLatitude() != 0 || s.getLongitude() != 0)
                && s.getSatellites() >= ConfigLoader.getInstance().getInt("osd.home.minSats", 6);
    }

    /** Home from arming, if set this session. */
    public static synchronized boolean hasHome() {
        return hasHome;
    }

    public static synchronized double homeLat() {
        return homeLat;
    }

    public static synchronized double homeLon() {
        return homeLon;
    }

    /** True once the compass-tape marks can be trusted (see class comment). */
    public static synchronized boolean headingTrusted() {
        double need = trustSpeed();
        return need <= 0 || maxSpeedSinceArm >= need;
    }

    private static double trustSpeed() {
        String v = ConfigLoader.getInstance().getProperty("osd.heading.trustSpeed");
        try {
            return v == null || v.isBlank() ? 3.0 : Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            return 3.0;
        }
    }
}
