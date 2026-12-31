package com.quadrofleet.helper;

import java.util.Locale;

/**
 * Turns the pack voltage from telemetry into volts per cell, so 2S, 3S and 6S packs all read the same way.
 * Telemetry doesn't say how many cells there are, so they are counted the way INAV does it (4.25 V per cell),
 * and the count is kept while the voltage sags. The display is smoothed over about a second.
 * If INAV already sends cell voltage (report_cell_voltage = ON) the value passes through as one cell.
 */
public final class CellVoltage {

    public static final double LOW = 3.60;       // land soon
    public static final double EMPTY = 3.50;     // land now; also INAV's default warning voltage

    private static final double DETECT = 4.25;   // INAV vbat_cell_detect_voltage
    private static final double IMPOSSIBLE = 2.7; // under this the count must be from an earlier, bigger pack
    private static final double SMOOTH_S = 1.0;

    private int cells;
    private double smooth;
    private long lastNs;

    /** @param packVolts the latest pack voltage, 0 when there is none */
    public void update(double packVolts, long nowNs) {
        if (!(packVolts >= 2.0)) {               // nothing connected (also NaN)
            cells = 0;
            smooth = 0;
            return;
        }
        int counted = (int) (packVolts / DETECT) + 1;
        int before = cells;
        cells = Math.max(cells, counted);
        if (packVolts / cells < IMPOSSIBLE) cells = counted;
        double cell = packVolts / cells;
        double dt = Math.max(0, (nowNs - lastNs) / 1e9);
        lastNs = nowNs;
        smooth = before != cells ? cell : smooth + (cell - smooth) * (1 - Math.exp(-dt / SMOOTH_S));
    }

    public int cells() {
        return cells;
    }

    /** Smoothed volts per cell, 0 when unknown. */
    public double volts() {
        return cells == 0 ? 0 : smooth;
    }

    public String text() {
        return cells == 0 ? "-.--V/cell" : String.format(Locale.US, "%.2fV/cell", smooth);
    }

    public String colour() {
        if (cells == 0) return "#B0B0B0";
        double shown = Math.round(smooth * 100) / 100.0;   // the colour goes by the number on the screen
        return shown <= EMPTY ? "#FF4040" : shown <= LOW ? "#FFA000" : "white";
    }
}
