package com.quadrofleet.sim;

import java.util.Locale;

/**
 * What the physics flies: mass, thrust, size, inertia, drag, where the weight sits, and how much current it
 * draws. Thrust is calibrated from the throttle the real quad hovers at, which is easy to measure (and is what
 * INAV's nav_mc_hover_thr holds), instead of from motor and prop data that is hard to get right.
 *
 * <p>Thrust per motor = maxThrust * cmd^thrustExp * (V / Vref)^2 when {@code voltageScaling}, so as the pack
 * drains the quad needs more throttle to hover, as a real one does.
 */
record Airframe(
        String name,
        String description,
        double mass,            // kg, all up
        double hoverCmd,        // motor output 0..1 that hovers at Vref (INAV: (nav_mc_hover_thr - 1000) / 1000)
        double thrustExp,       // thrust ~ cmd^thrustExp (2 = ideal prop; real ESC+motor+prop more like 1.5)
        boolean voltageScaling, // thrust follows pack voltage
        double vrefPerCell,     // voltage the hover throttle was measured at, per cell
        double arm,             // motor offset from centre on x and y, m
        double ixx, double iyy, double izz,
        double yawTorquePerN,
        double motorTau,        // s
        double dragLinear,      // body drag, N per m/s (at the centre of gravity)
        double dragQuadratic,   // body drag, N per (m/s)^2
        double rotorDrag,       // all four props together, N per m/s of sideways airflow, acting at the props
        double cgAboveProps,    // m: top-heavy quads have their centre of gravity above the prop plane
        double rotDamping,
        double yawDamping,
        double idleAmps,        // everything that is not the motors (FC, SSC30KQ, modem)
        double hoverMotorAmps,  // all four motors in a hover
        double currentExp,      // motor current ~ (thrust / hover thrust)^currentExp
        double ohmsPerCell) {

    /** The simulator's original generic 350 g quad (Betaflight mode, unchanged). */
    static final Airframe GENERIC = new Airframe("generic", "generic 350 g quad, 8:1 thrust to weight",
            0.35, Math.sqrt(1 / 8.0), 2.0, false, 3.8,
            0.057, 0.0012, 0.0012, 0.0018, 0.02, 0.02,
            0.05, 0.012, 0.0, 0.0, 0.0003, 0.004,
            0.5, 8.4, 0.75, 0.012);

    /**
     * The QuadroFleet 2.5": 1404 4600KV, Gemfan 3016 tri-blade 3" props, 3S 650 mAh on top of a tall printed
     * tower with the SSC30KQ and modem under it (top heavy), camera and GPS on the nose. Hovers at 1310 (the
     * pilot's measurement, which is also its nav_mc_hover_thr). Mass is an estimate (250-300 g) until weighed:
     * use --mass; thrust is re-calibrated so it still hovers at 1310.
     */
    static final Airframe MICRO25 = new Airframe("micro25",
            "QuadroFleet 2.5\": 1404 4600KV, 3\" tri props, 3S 650, top heavy",
            0.275, 0.310, 1.5, true, 3.85,
            0.045, 0.0009, 0.0010, 0.0011, 0.015, 0.025,
            0.02, 0.008, 0.03, 0.03, 0.0002, 0.003,
            0.6, 4.6, 1.25, 0.025);

    static Airframe byName(String name) {
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "generic" -> GENERIC;
            case "micro25", "2.5", "25" -> MICRO25;
            default -> throw new IllegalArgumentException("unknown airframe '" + name + "' (generic, micro25)");
        };
    }

    Airframe withMass(double kg) {
        return new Airframe(name, description + String.format(Locale.ROOT, " (mass %.0f g)", kg * 1000), kg,
                hoverCmd, thrustExp, voltageScaling, vrefPerCell, arm, ixx * kg / mass, iyy * kg / mass, izz * kg / mass,
                yawTorquePerN, motorTau, dragLinear, dragQuadratic, rotorDrag, cgAboveProps, rotDamping, yawDamping,
                idleAmps, hoverMotorAmps * Math.pow(kg / mass, 1.5), currentExp, ohmsPerCell);
    }

    Airframe withHoverCmd(double cmd) {
        return new Airframe(name, description + String.format(Locale.ROOT, " (hover %.0f)", 1000 + cmd * 1000), mass,
                cmd, thrustExp, voltageScaling, vrefPerCell, arm, ixx, iyy, izz, yawTorquePerN, motorTau, dragLinear,
                dragQuadratic, rotorDrag, cgAboveProps, rotDamping, yawDamping, idleAmps, hoverMotorAmps, currentExp, ohmsPerCell);
    }

    /** Full-throttle thrust per motor at Vref, N. */
    double maxThrustPerMotor() {
        return mass * 9.80665 / 4 / Math.pow(hoverCmd, thrustExp);
    }

    double thrustToWeight() {
        return 1 / Math.pow(hoverCmd, thrustExp);
    }

    String summary() {
        return String.format(Locale.ROOT, "%s: %.0f g, hovers at %.0f, %.1f:1 thrust to weight (%.0f g per motor)",
                description, mass * 1000, 1000 + hoverCmd * 1000, thrustToWeight(), maxThrustPerMotor() / 9.80665 * 1000);
    }
}
