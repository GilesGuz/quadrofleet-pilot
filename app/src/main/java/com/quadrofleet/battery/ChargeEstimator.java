package com.quadrofleet.battery;

/**
 * Works out the charge left while flying, from volts, amps and mAh alone. An extended Kalman filter with four unknowns:
 * <ol>
 * <li>the charge, 0 to 1;</li>
 * <li>the resistance of one cell, seen in how far the volts drop when the amps rise;</li>
 * <li>the slow part of that drop, which takes half a minute to build up and to recover;</li>
 * <li>how much really leaves the pack for each counted mAh, against the rated size. A sensor that reads low, a camera
 * it doesn't see and a tired pack all look the same here, and one number covers them.</li>
 * </ol>
 * Counting carries it from second to second. The volts, with the drop added back, pull it straight along the curve.
 */
final class ChargeEstimator {

    private static final double SLOW_S = 25;           // slow drop: time constant
    private static final double SLOW_SHARE = 0.5;      // slow drop: size next to the immediate one
    private static final double CURVE_V = 0.025;       // how far one pack's curve is from the book
    private static final double CURVE_S = 60;          // a wrong curve stays wrong: this much time counts as one look
    private static final double DRAIN = 1.08;          // on average packs hold less than the label and sensors miss a little
    private static final double DRAIN_SD = 0.17;

    private final Chemistry chemistry;
    private final double capacity;
    private final double[] x = new double[4];
    private double[][] p = new double[4][4];

    /**
     * @param cellVolts a resting reading, or one in the air when the station connects late
     * @param inTheAir  the volts are pulled down by an unknown amount: start much less sure
     */
    ChargeEstimator(Chemistry chemistry, double capacityMah, double cellVolts, double amps, boolean inTheAir) {
        this.chemistry = chemistry;
        this.capacity = capacityMah;
        double ohms = chemistry.ohmMah / capacityMah;
        x[0] = chemistry.charge(cellVolts + amps * ohms * (inTheAir ? 1 + SLOW_SHARE : 1));
        x[1] = ohms;
        x[2] = inTheAir ? amps * ohms * SLOW_SHARE : 0;
        x[3] = DRAIN;
        double sd = CURVE_V / Math.max(chemistry.slope(x[0]), 0.15) + (inTheAir ? 0.15 : 0);
        p[0][0] = sd * sd;
        p[1][1] = sq(ohms * 0.6);
        p[2][2] = sq(inTheAir ? 0.03 : 0.005);
        p[3][3] = sq(DRAIN_SD);
    }

    /** @param mah counted since the last step */
    void step(double cellVolts, double amps, double mah, double seconds) {
        if (seconds <= 0) return;
        double fade = Math.exp(-seconds / SLOW_S), grow = (1 - fade) * SLOW_SHARE, d = mah / capacity;
        x[0] = clamp(x[0] - x[3] * d, 0, 1);
        x[2] = fade * x[2] + grow * amps * x[1];
        double[][] f = {{1, 0, 0, -d}, {0, 1, 0, 0}, {0, grow * amps, fade, 0}, {0, 0, 0, 1}};
        p = times(times(f, p), turned(f));
        p[0][0] += 5e-9 * seconds;
        p[1][1] += sq(chemistry.ohmMah / capacity * 1e-3) * seconds;
        p[2][2] += sq(5e-4) * seconds;
        p[3][3] += sq(1e-4) * seconds;

        double[] h = {chemistry.slope(x[0]), -amps, -1, 0};
        double error = cellVolts - (chemistry.volts(x[0]) - amps * x[1] - x[2]);
        double[] ph = new double[4];
        double s = sq(CURVE_V) * CURVE_S / Math.min(seconds, 1) + 1e-4;
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) ph[i] += p[i][j] * h[j];
        for (int i = 0; i < 4; i++) s += h[i] * ph[i];
        for (int i = 0; i < 4; i++) x[i] += ph[i] / s * error;
        for (int i = 0; i < 4; i++) for (int j = i; j < 4; j++) p[i][j] = p[j][i] = (p[i][j] + p[j][i]) / 2 - ph[i] * ph[j] / s;
        x[0] = clamp(x[0], 0, 1);
        x[1] = clamp(x[1], chemistry.ohmMah / capacity * 0.1, chemistry.ohmMah / capacity * 8);
        x[3] = clamp(x[3], 0.5, 2.5);
    }

    double charge() {
        return x[0];
    }

    /** Real drain for each counted mAh, against the rated size. */
    double drain() {
        return x[3];
    }

    double cellOhms() {
        return x[1];
    }

    private static double[][] times(double[][] a, double[][] b) {
        double[][] c = new double[4][4];
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) for (int k = 0; k < 4; k++) c[i][j] += a[i][k] * b[k][j];
        return c;
    }

    private static double[][] turned(double[][] a) {
        double[][] c = new double[4][4];
        for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) c[i][j] = a[j][i];
        return c;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double sq(double v) {
        return v * v;
    }
}
