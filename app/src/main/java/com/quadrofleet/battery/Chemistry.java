package com.quadrofleet.battery;

/** Battery types: resting volts per cell against charge, and when to come home. Generic curves, good to about 10%. */
public enum Chemistry {
    LIPO("LiPo", 3.60, 3.50, 4.13, 20, new double[][]{
            {4.20, 100}, {4.15, 95}, {4.11, 90}, {4.08, 85}, {4.02, 80}, {3.98, 75}, {3.95, 70}, {3.91, 65}, {3.87, 60},
            {3.85, 55}, {3.84, 50}, {3.82, 45}, {3.80, 40}, {3.79, 35}, {3.77, 30}, {3.75, 25}, {3.73, 20}, {3.71, 15},
            {3.69, 10}, {3.61, 5}, {3.27, 0}}),
    LIION("Li-ion", 3.20, 3.00, 4.10, 80, new double[][]{
            {4.20, 100}, {4.08, 90}, {3.98, 80}, {3.88, 70}, {3.79, 60}, {3.70, 50}, {3.63, 40}, {3.57, 30}, {3.47, 20},
            {3.32, 10}, {2.80, 0}});

    public final String label;
    /** Volts per cell in flight: head back, and land now. */
    public final double low, empty;
    /** At or above this at rest the pack counts as freshly charged. */
    public final double full;
    /** Resistance of a cell in ohms, times its mAh: bigger packs have less. A starting point only. */
    final double ohmMah;
    private final double[][] curve;

    Chemistry(String label, double low, double empty, double full, double ohmMah, double[][] curve) {
        this.label = label;
        this.low = low;
        this.empty = empty;
        this.full = full;
        this.ohmMah = ohmMah;
        this.curve = curve;
    }

    /** Charge left, 0 to 1, from the resting volts per cell. */
    public double charge(double cellVolts) {
        if (cellVolts >= curve[0][0]) return 1;
        for (int i = 1; i < curve.length; i++) {
            if (cellVolts >= curve[i][0]) {
                double f = (cellVolts - curve[i][0]) / (curve[i - 1][0] - curve[i][0]);
                return (curve[i][1] + f * (curve[i - 1][1] - curve[i][1])) / 100;
            }
        }
        return 0;
    }

    /** The other way round: resting volts per cell at this charge, 0 to 1. */
    double volts(double charge) {
        double c = Math.max(0, Math.min(1, charge)) * 100;
        for (int i = 1; i < curve.length; i++) {
            if (c >= curve[i][1]) {
                double f = (c - curve[i][1]) / (curve[i - 1][1] - curve[i][1]);
                return curve[i][0] + f * (curve[i - 1][0] - curve[i][0]);
            }
        }
        return curve[curve.length - 1][0];
    }

    /** Volts per unit of charge around here. */
    double slope(double charge) {
        double lo = Math.max(0, charge - 0.03), hi = Math.min(1, charge + 0.03);
        return (volts(hi) - volts(lo)) / (hi - lo);
    }

    public static Chemistry of(String name) {
        for (Chemistry c : values()) if (c.name().equalsIgnoreCase(name) || c.label.equalsIgnoreCase(name)) return c;
        return LIPO;
    }

    @Override
    public String toString() {
        return label;
    }
}
