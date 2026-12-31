package com.quadrofleet.battery;

import java.util.Locale;

/**
 * Turns the pack voltage from telemetry into volts per cell, so 2S, 3S and 6S packs all read the same way.
 * Telemetry doesn't say how many cells there are, so unless they were picked on the connect screen they are counted the way INAV
 * does it (4.25 V per cell), and the count is kept while the voltage sags. Smoothed over about a second.
 * If INAV already sends cell voltage (report_cell_voltage = ON) the value passes through as one cell.
 */
public final class CellVoltage {

    private static final double DETECT = 4.25;    // INAV vbat_cell_detect_voltage
    private static final double IMPOSSIBLE = 2.4; // under this the count must be from an earlier, bigger pack
    private static final double SMOOTH_S = 1.0;

    private final Chemistry chemistry;
    private final int fixedCells;
    private int cells;
    private double smooth;
    private long lastNs;

    /** @param fixedCells the number of cells, or 0 to count them */
    public CellVoltage(Chemistry chemistry, int fixedCells) {
        this.chemistry = chemistry;
        this.fixedCells = fixedCells;
    }

    /** @param packVolts the latest pack voltage, 0 when there is none */
    public void update(double packVolts, long nowNs) {
        if (!(packVolts >= 2.0)) {                // nothing connected (also NaN)
            cells = 0;
            smooth = 0;
            return;
        }
        int before = cells;
        if (fixedCells > 0) {
            cells = packVolts < 5 && fixedCells > 1 ? 1 : fixedCells;   // under 5 V: INAV is sending cell voltage
        } else {
            int counted = (int) (packVolts / DETECT) + 1;
            cells = Math.max(cells, counted);
            if (packVolts / cells < IMPOSSIBLE) cells = counted;
        }
        double cell = packVolts / cells;
        double dt = Math.max(0, (nowNs - lastNs) / 1e9);
        lastNs = nowNs;
        smooth = before != cells ? cell : smooth + (cell - smooth) * (1 - Math.exp(-dt / SMOOTH_S));
    }

    /** Forget the count and the smoothing: a different pack may be plugged in. */
    public void reset() {
        cells = 0;
        smooth = 0;
    }

    public int cells() {
        return cells;
    }

    /** Smoothed volts per cell, 0 when unknown. */
    public double volts() {
        return cells == 0 ? 0 : smooth;
    }

    private double shown() {
        return Math.round(smooth * 100) / 100.0;  // decisions go by the number on the screen
    }

    public boolean low() {
        return cells > 0 && shown() <= chemistry.low;
    }

    public boolean empty() {
        return cells > 0 && shown() <= chemistry.empty;
    }

    public String text() {
        return cells == 0 ? "-.--V/cell" : String.format(Locale.US, "%.2fV/cell", smooth);
    }

    public String colour() {
        return cells == 0 ? "#B0B0B0" : empty() ? "#FF4040" : low() ? "#FFA000" : "white";
    }
}
