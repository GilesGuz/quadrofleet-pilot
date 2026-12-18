package com.quadrofleet.service;

import com.quadrofleet.ConfigLoader;
import com.quadrofleet.model.FlightStatus;

import java.util.Locale;

/**
 * Station-side rescue: what the station sends when the pilot's controller is gone, or when RTH / HOLD is
 * clicked. Replaces the old behaviour on controller loss (sticks centred, throttle minimum and every switch
 * low, which disarms an airborne aircraft: review F1).
 *
 * <ul>
 *   <li>Aircraft armed (from its own telemetry): keep ARM on, hold position (hold channel), request RTH (RTH
 *       channel; not for a HOLD request), sticks centred, throttle centre (= hold height with INAV's
 *       nav_mc_althold_throttle = MID_STICK).</li>
 *   <li>Aircraft disarmed: everything low, so it stays on the ground.</li>
 *   <li>Armed state unknown (telemetry lost too): use the last state the aircraft reported; if it never
 *       reported one, keep ARM where the pilot last had it.</li>
 * </ul>
 * A rescue ends only with an explicit "take control", and only with a live controller whose ARM switch agrees
 * with the aircraft, so a re-plugged controller can't snap the sticks back or disarm in the air.
 *
 * <p>Channel mapping (application.properties, defaults = the 2.5" INAV sim setup):
 * rescue.enabled, rescue.arm.channel (5), rescue.hold.channel (6), rescue.hold.us (2000), rescue.althold.us (1500),
 * rescue.rth.channel (7), rescue.rth.us (2000), rescue.throttle.us (1500). Channels 5..8 = AUX1..AUX4.
 */
public final class RescueService {

    public enum Request { NONE, RTH, HOLD }

    private static final RescueService INSTANCE = new RescueService();

    public static RescueService getInstance() {
        return INSTANCE;
    }

    private final boolean enabled;
    private final int armCh, holdCh, holdUs, altHoldUs, rthCh, rthUs, throttleUs;
    private static final java.util.Set<String> HAND_FLOWN =
            java.util.Set.of("ANGLE", "ACRO", "HORIZON", "MANUAL", "ANGLE HOLD", "PASSTHRU");
    private volatile boolean altHoldFallback;
    private volatile long disarmedSinceNs;            // nav modes refused (no heading yet): ALT HOLD instead

    private volatile Request request = Request.NONE;
    private volatile String reason = "";
    private volatile long sinceNs;
    private volatile boolean lastLiveArmHigh;            // pilot's ARM switch, last live value
    private volatile long lastArmChangeNs;               // when the pilot last moved the ARM switch (0 = no recent move)
    private volatile long lastLiveFrameNs;               // last frame from a live controller
    // Station is holding ARM low while the pilot's switch is (or may be) up. Cleared only by seeing the live
    // switch low, so ARM can only rise again on a real flip by the pilot (audit C1).
    private volatile boolean armHeldLow;
    private volatile String lastMessage = "";
    private volatile long lastMessageNs;

    private RescueService() {
        ConfigLoader cfg = ConfigLoader.getInstance();
        enabled = !"false".equalsIgnoreCase(String.valueOf(cfg.getProperty("rescue.enabled")));
        armCh = cfg.getIntClamped("rescue.arm.channel", 5, 5, 8);
        holdCh = cfg.getIntClamped("rescue.hold.channel", 6, 5, 8);
        holdUs = cfg.getIntClamped("rescue.hold.us", 2000, 900, 2100);
        altHoldUs = cfg.getIntClamped("rescue.althold.us", 1500, 900, 2100);
        rthCh = cfg.getIntClamped("rescue.rth.channel", 7, 5, 8);
        rthUs = cfg.getIntClamped("rescue.rth.us", 2000, 900, 2100);
        throttleUs = cfg.getIntClamped("rescue.throttle.us", 1500, 900, 2100);
    }

    public boolean enabled() {
        return enabled;
    }

    public Request request() {
        return request;
    }

    public boolean active() {
        return request != Request.NONE;
    }

    public String reason() {
        return reason;
    }

    /** RTH or HOLD from the screen or keyboard. Works with or without a controller. */
    public synchronized void requestFromStation(Request r, String why) {
        if (!enabled || r == Request.NONE) return;
        if (request != r) {
            sinceNs = System.nanoTime();
            altHoldFallback = false;
        }
        request = r;
        reason = why;
        message(r + " requested (" + why + ")");
    }

    /** The controller went away (unplugged, died, or none at all while the aircraft is armed). */
    public synchronized void controllerLost(String why) {
        if (!enabled || request != Request.NONE) return;   // an active rescue keeps what it is doing
        request = Request.RTH;
        reason = why;
        sinceNs = System.nanoTime();
        altHoldFallback = false;
        message("CONTROLLER LOST: RTH requested");
    }

    /**
     * Gives control back to the pilot's sticks. Refused unless a controller is live, and, if the aircraft is
     * armed, unless the pilot's ARM switch is on (handing back with it off would disarm in the air).
     * Returns the reason when refused, else null.
     */
    public synchronized String takeControl() {
        if (request == Request.NONE) return null;
        if (!GamepadService.controllerLive()) return refuse("no controller connected");
        FlightStatus.ArmState arm = aircraftArmState();
        double armSwitch = liveChannel(armCh);
        if (arm != FlightStatus.ArmState.DISARMED && arm != FlightStatus.ArmState.ARMING_BLOCKED && armSwitch < 0.5) {
            return refuse("your ARM switch is OFF: taking control now would disarm it. Flip ARM on first");
        }
        request = Request.NONE;
        reason = "";
        altHoldFallback = false;
        message("control back to the controller");
        return null;
    }

    private String refuse(String why) {
        message("TAKE CONTROL refused: " + why);
        return why;
    }

    private void message(String m) {
        lastMessage = m;
        lastMessageNs = System.nanoTime();
        System.out.println("[RESCUE] " + m);
    }

    /** Last rescue message, for a few seconds after it happened; else "". */
    public String recentMessage() {
        return System.nanoTime() - lastMessageNs < 6_000_000_000L ? lastMessage : "";
    }

    public long activeForMs() {
        return request == Request.NONE ? 0 : (System.nanoTime() - sinceNs) / 1_000_000L;
    }

    /** Called with every live controller frame, so an unknown armed state can fall back to the pilot's switch. */
    public void noteLiveFrame(double[] aux) {
        long now = System.nanoTime();
        boolean high = aux[armCh - 5] > 0.5;
        boolean continuous = lastLiveFrameNs != 0 && now - lastLiveFrameNs < 150_000_000L;
        if (continuous) {
            // a move the pilot made with the controller in hand: counts as deliberate (audit C3)
            if (high != lastLiveArmHigh) lastArmChangeNs = now;
        } else {
            // first reading after the controller (re)appears: just where the switch happens to be, not a
            // decision. Re-plugging the Pocket with ARM off during a rescue must not read as "disarm"
            // (GPT review #1: that sent ARM low to a flying quad and let TAKE CONTROL through).
            lastArmChangeNs = 0;
        }
        lastLiveArmHigh = high;
        lastLiveFrameNs = now;
    }

    /** Forget everything that belonged to the previous station session (CONNECT / DISCONNECT, audit C2). */
    public synchronized void resetSession() {
        request = Request.NONE;
        reason = "";
        altHoldFallback = false;
        disarmedSinceNs = 0;
        lastLiveArmHigh = false;
        lastArmChangeNs = 0;
        lastLiveFrameNs = 0;
        armHeldLow = false;
    }

    /**
     * First frame of a session, once the aircraft has said whether it is armed (or no telemetry came): if the
     * aircraft is not armed and the pilot's switch is already up, hold ARM low until the switch is flipped, so
     * connecting can't arm it.
     */
    public synchronized void startSession(boolean live, boolean pilotArmHigh) {
        boolean armedNow = FlightConfigService.getInstance().getFlightStatus().getArmState() == FlightStatus.ArmState.ARMED;
        armHeldLow = !armedNow && (!live || pilotArmHigh);
    }

    /**
     * The last gate before ARM leaves the station: ARM may only rise on a real flip by the pilot, or while the
     * aircraft itself reports armed (then a high ARM is no transition for it). Covers the automatic and manual
     * hand-back after a rescue on a disarmed aircraft, a re-plugged controller with its switch up, and
     * connecting with the switch up (audit C1).
     */
    public synchronized int gateArm(int armUs, boolean live, double liveArmSwitch) {
        boolean pilotHigh = live && liveArmSwitch > 0.5;
        if (live && !pilotHigh) armHeldLow = false;           // switch seen low: the next raise is a real flip
        if (armUs > 1500) {
            boolean aircraftArmed = FlightConfigService.getInstance().getFlightStatus().getArmState()
                    == FlightStatus.ArmState.ARMED;
            if (aircraftArmed || !armHeldLow) return armUs;
            if (System.nanoTime() - lastGateMessageNs > 5_000_000_000L) {
                lastGateMessageNs = System.nanoTime();
                message("ARM held OFF: flip the ARM switch off and on to arm");
            }
            return 1000;
        }
        if (!live || pilotHigh) armHeldLow = true;            // station sending low against an up/unknown switch
        return armUs;
    }

    private volatile long lastGateMessageNs;

    public int armChannel() {
        return armCh;
    }

    /** The armed state to act on: telemetry, else the last reported state, else the pilot's last ARM switch. */
    public FlightStatus.ArmState aircraftArmState() {
        FlightStatus s = FlightConfigService.getInstance().getFlightStatus();
        // A report from before the pilot last moved the ARM switch can't confirm what happened after it (the
        // aircraft reports its mode every ~200 ms): until a report at least 300 ms newer arrives, go by the
        // switch (audit C3: armed just before the controller was lost must not read as disarmed). Only moves
        // made during continuous live input count (see noteLiveFrame), never the reading at a re-plug.
        long age = s.getFlightModeAgeMs();
        if (lastArmChangeNs != 0) {
            long reportNs = age < 0 ? Long.MIN_VALUE : System.nanoTime() - age * 1_000_000L;
            if (reportNs == Long.MIN_VALUE || reportNs - lastArmChangeNs < 300_000_000L) {
                return lastLiveArmHigh ? FlightStatus.ArmState.ARMED : FlightStatus.ArmState.DISARMED;
            }
        }
        FlightStatus.ArmState a = s.getArmState();
        if (a != FlightStatus.ArmState.UNKNOWN) return a;
        FlightStatus.ArmState last = s.getLastReportedArmState();
        if (last != null && last != FlightStatus.ArmState.UNKNOWN) return last;
        return lastLiveArmHigh ? FlightStatus.ArmState.ARMED : FlightStatus.ArmState.DISARMED;
    }

    public boolean aircraftArmed() {
        return aircraftArmState() == FlightStatus.ArmState.ARMED;
    }

    private static double liveChannel(int ch) {
        var fc = FlightConfigService.getInstance().getFlightConfig();
        return switch (ch) {
            case 5 -> fc.getChannel5();
            case 6 -> fc.getChannel6();
            case 7 -> fc.getChannel7();
            default -> fc.getChannel8();
        };
    }

    /**
     * The values to send while a rescue is active: {roll, pitch, yaw, throttle} in -1..1 and AUX1..AUX4 in us.
     * liveAux are the controller's AUX values (us), kept for channels the rescue doesn't own.
     */
    public double[] rescueSticks() {
        if (!aircraftArmed()) return new double[]{0, 0, 0, -1};
        return new double[]{0, 0, 0, (throttleUs - 1500) / 500.0};
    }

    public int[] rescueAux(int[] liveAux) {
        int[] aux = liveAux.clone();
        if (!aircraftArmed()) {
            java.util.Arrays.fill(aux, 1000);
            return aux;
        }
        aux[armCh - 5] = 2000;
        aux[holdCh - 5] = altHoldFallback ? altHoldUs : holdUs;
        if (rthCh != holdCh) aux[rthCh - 5] = request == Request.RTH ? rthUs : 1000;
        return aux;
    }

    /**
     * Called every frame. If the aircraft is still in a hand-flown mode 0.7 s into a rescue, it refused RTH and
     * POS HOLD (INAV without a GPS heading: no compass and not flown >= 3 m/s yet). In plain ANGLE the centre
     * throttle climbs fast (sim: 30 m to 144 m), so put the hold channel on ALT HOLD, which needs only the
     * barometer. RTH stays requested.
     */
    public void observeAircraft() {
        if (request == Request.NONE) return;
        FlightStatus s = FlightConfigService.getInstance().getFlightStatus();
        // Nothing left to rescue: the aircraft reports it is disarmed (landed, or never armed) and a controller is
        // there. Hand back, so the pilot isn't stuck behind an all-low rescue frame. INAV won't re-arm until the
        // ARM switch goes off and on again.
        FlightStatus.ArmState now = s.getArmState();
        boolean disarmed = now == FlightStatus.ArmState.DISARMED || now == FlightStatus.ArmState.ARMING_BLOCKED;
        if (disarmed && GamepadService.controllerLive()) {
            if (disarmedSinceNs == 0) disarmedSinceNs = System.nanoTime();
            if (System.nanoTime() - disarmedSinceNs > 2_000_000_000L) {
                request = Request.NONE;
                reason = "";
                altHoldFallback = false;
                disarmedSinceNs = 0;
                message("aircraft disarmed: control back to the controller");
                return;
            }
        } else {
            disarmedSinceNs = 0;
        }
        if (altHoldFallback || activeForMs() < 700 || !aircraftArmed()) return;
        String mode = s.getFlightMode();
        long age = s.getFlightModeAgeMs();
        // Only a report that arrived after the request (plus time for the switch to take effect) can show the
        // aircraft refused it (audit H3).
        long reportNs = age < 0 ? 0 : System.nanoTime() - age * 1_000_000L;
        boolean afterRequest = age >= 0 && reportNs - sinceNs > 300_000_000L;
        if (mode != null && afterRequest && age < FlightStatus.MODE_STALE_MS && HAND_FLOWN.contains(mode)) {
            altHoldFallback = true;
            message(request + " not possible yet (aircraft stayed in " + mode + "): ALT HOLD instead, RTH still requested");
        }
    }

    /** One line for the OSD while a rescue is active, or null. */
    public String banner() {
        if (request == Request.NONE) return null;
        String what = request == Request.RTH ? "STATION RTH" : "STATION HOLD";
        if (!aircraftArmed()) what += " (aircraft disarmed: all switches low)";
        // what we know: the aircraft stayed in a hand-flown mode. A missing GPS heading is the usual reason on
        // the 2.5" (no compass), not a measured one (GPT review #3)
        else if (altHoldFallback) what += " -> ALT HOLD (refused; usually no GPS heading yet)";
        return String.format(Locale.US, "%s - %s - %.0fs  [F12 / TAKE CONTROL]", what, reason, activeForMs() / 1000.0);
    }
}
