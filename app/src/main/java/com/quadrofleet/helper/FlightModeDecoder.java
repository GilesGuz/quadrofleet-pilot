package com.quadrofleet.helper;

import com.quadrofleet.model.FlightStatus.ArmState;

import java.util.Locale;

/**
 * Turns the CRSF flight-mode text into a display name and the aircraft's armed state.
 *
 * <p>Betaflight (telemetry/crsf.c) sends the mode, then one character when it is not armed and not in
 * failsafe: {@code *} ready to arm, {@code !} arming blocked, {@code ?} ready but GPS Rescue not
 * available. No suffix means armed. {@code !FS!} carries no suffix whether armed or not, so it gives no
 * state (null): the station shows the armed state as unknown, with the last known one. INAV sends
 * {@code OK} or {@code WAIT} when disarmed and {@code !ERR} when arming is blocked.
 *
 * <p>jcrsf 0.0.2's {@code FlightModeFrame.getMode()} also returns the frame-type byte (0x21, '!') in front
 * of the text, so "ANGL*" arrives as "!ANGL*". That byte is removed here.
 */
public final class FlightModeDecoder {

    /** @param state null when the text does not say (failsafe): keep the previous state */
    public record Decoded(String raw, String display, ArmState state) {
    }

    private FlightModeDecoder() {
    }

    public static Decoded decode(String text) {
        if (text == null) return new Decoded("", "", null);
        String s = text.replace("\0", "").trim();
        if (s.startsWith("!") && s.length() > 1) {
            String rest = s.substring(1);
            // keep "!FS!" and "!ERR" if a fixed jcrsf ever stops adding the type byte
            if (!rest.equals("FS!") && !rest.equals("ERR")) s = rest;
        }
        if (s.isEmpty()) return new Decoded("", "", null);

        String upper = s.toUpperCase(Locale.ROOT);
        switch (upper) {
            case "!FS!":
                return new Decoded(s, "FAILSAFE", null);
            case "OK":
                return new Decoded(s, "READY", ArmState.DISARMED);
            case "WAIT":
                return new Decoded(s, "WAIT GPS", ArmState.DISARMED);
            case "!ERR":
                return new Decoded(s, "ARM BLOCKED", ArmState.ARMING_BLOCKED);
            default:
                break;
        }

        ArmState state = ArmState.ARMED;
        String mode = upper;
        char last = upper.charAt(upper.length() - 1);
        if (last == '*' || last == '!' || last == '?') {
            state = last == '!' ? ArmState.ARMING_BLOCKED : ArmState.DISARMED;
            mode = upper.substring(0, upper.length() - 1);
        }
        // Only mode names Betaflight/INAV actually send say anything about arming; anything else ("NOFC",
        // garbage, a firmware we don't know) is shown as text with the armed state unknown (audit H1).
        if (!KNOWN_MODES.contains(mode)) return new Decoded(s, s, null);
        return new Decoded(s, displayName(mode), state);
    }

    private static final java.util.Set<String> KNOWN_MODES = java.util.Set.of(
            "ANGL", "ANGLE", "STAB", "HOR", "ACRO", "AIR", "RTH", "WRTH", "POSH", "PHFL", "ALTH", "PASS", "MANU", "LAND",
            "AH", "HOLD", "WP", "CRUZ", "CRSH", "HRST", "ANGH");

    private static String displayName(String mode) {
        return switch (mode) {
            case "ANGL", "ANGLE", "STAB" -> "ANGLE";
            case "HOR" -> "HORIZON";
            case "ACRO", "AIR" -> "ACRO";
            case "RTH", "WRTH" -> "RTH";
            case "POSH" -> "POS HOLD";
            case "PHFL" -> "POS HOLD FAIL";
            case "ALTH" -> "ALT HOLD";
            case "PASS" -> "PASSTHRU";
            case "MANU" -> "MANUAL";
            case "LAND" -> "LANDING";
            // INAV (telemetry/crsf.c)
            case "AH" -> "ALT HOLD";
            case "HOLD" -> "POS HOLD";
            case "WP" -> "WAYPOINT";
            case "CRUZ" -> "CRUISE";
            case "CRSH" -> "COURSE HOLD";
            case "HRST" -> "HOME RESET";
            case "ANGH" -> "ANGLE HOLD";
            default -> mode;
        };
    }
}
