package com.quadrofleet.battery;

import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Charge and minutes left, from the pack voltage, amps and mAh in telemetry and the pack's rated size. It knows
 * nothing about earlier flights: the resting volts give the start, and {@link ChargeEstimator} takes it from there.
 * Volts per cell always has the last word. Not thread-safe: use from one thread. Times are System.nanoTime().
 */
public final class BatteryMonitor {

    /** Charge to land with: minutes left are counted down to this, not to zero. */
    public static final double RESERVE = 0.20;

    private static final double S = 1e9;
    private static final double SEED_S = 2;            // average the resting voltage this long before trusting it
    private static final double WINDOW_S = 45;         // minutes left go by the draw over this long
    private static final double SWAP_V = 0.08;         // per cell, across a gap while disarmed: another pack

    private final BatterySetup setup;
    private final CellVoltage cell;
    private ChargeEstimator estimator;                 // null until the start is known, or without a pack size

    private long firstNs, lastNs;
    private double lastFc, firstFc;
    private double seedVolts, seedAmps;
    private int seedCount;
    private double restingStart;                       // volts per cell, 0 = not known
    private double restAmps, restVolts;                // while disarmed
    private boolean sensorSeen, sensorMissing;
    private boolean armed, flown;
    private long armedNs, disarmedNs;
    private boolean rechecked;
    private final ArrayDeque<double[]> window = new ArrayDeque<>();   // {ns, counted mAh}
    private String lastPack = "";
    private double flownS, packStartVolts;             // for the summary: armed time, and resting volts when plugged in
    private BatteryMonitor earlier;                    // the previous connection, until the first reading

    public BatteryMonitor(BatterySetup setup) {
        this(setup, null);
    }

    /** @param earlier the connection before this one: the same battery may still be plugged in, or null */
    public BatteryMonitor(BatterySetup setup, BatteryMonitor earlier) {
        this.setup = setup;
        this.earlier = earlier;
        this.cell = new CellVoltage(setup.chemistry, setup.cells);
    }

    /**
     * One battery reading.
     *
     * @param fcMah    the flight controller's own mAh counter
     * @param isArmed  null when telemetry doesn't say
     * @param sampleNs when it arrived; repeats of the same reading are ignored
     */
    public void update(double packVolts, double amps, double fcMah, Boolean isArmed, long sampleNs) {
        if (sampleNs == lastNs || !(packVolts >= 2.0)) return;
        boolean first = lastNs == 0, wasArmed = armed;
        double gap = first ? 0 : (sampleNs - lastNs) / S;
        double before = cell.volts();
        if (isArmed != null && isArmed != armed) {
            armed = isArmed;
            window.clear();
            if (armed) armedNs = sampleNs;
            else {
                disarmedNs = sampleNs;
                rechecked = false;
            }
        }
        if (!first) {
            // the FC's counter restarts at zero when it is powered up; two packs that had barely started
            // counting are told apart by the voltage
            boolean restarted = fcMah < lastFc - 0.5;
            boolean swapped = gap > 3 && !armed && !wasArmed && cell.cells() > 0
                    && Math.abs(packVolts / cell.cells() - before) > SWAP_V;
            first = restarted || swapped;
        }
        if (first) {
            lastPack = packSummary();
            startPack(fcMah, sampleNs);
            // the FC's counter carried on from where it was, so it is the same battery
            if (earlier != null && earlier.lastFc >= 1 && fcMah >= earlier.lastFc) {
                flownS = earlier.flownS;
                packStartVolts = earlier.packStartVolts;
                flown = earlier.flown;
            }
            earlier = null;
            gap = 0;
        }
        double counted = Math.max(0, fcMah - lastFc);
        cell.update(packVolts, sampleNs);
        lastFc = fcMah;
        lastNs = sampleNs;
        if (amps > 0.05 || fcMah > firstFc) sensorSeen = true;
        sensorMissing = !sensorSeen && armed && (sampleNs - armedNs) / S > 15 || sensorMissing && !sensorSeen;
        if (armed && wasArmed) flownS += gap;
        if (armed && (sampleNs - armedNs) / S > 10) flown = true;
        if (!armed) {
            restAmps = amps;
            restVolts = cell.volts();
        }

        if (restingStart == 0) seed(packVolts, amps, sampleNs);
        else if (estimator != null) {
            estimator.step(packVolts / cell.cells(), amps, counted, gap);
            if (!armed && !rechecked && disarmedNs != 0 && (sampleNs - disarmedNs) / S > 30) recheck();
        }
        window.addLast(new double[]{sampleNs, fcMah});
        while ((sampleNs - window.peekFirst()[0]) / S > WINDOW_S) window.removeFirst();
    }

    private void startPack(double fcMah, long ns) {
        firstNs = ns;
        firstFc = lastFc = fcMah;
        estimator = null;
        seedVolts = seedAmps = 0;
        seedCount = 0;
        restingStart = packStartVolts = flownS = 0;
        sensorSeen = sensorMissing = flown = false;
        disarmedNs = 0;
        rechecked = false;
        window.clear();
        cell.reset();
        if (armed) armedNs = ns;
    }

    private void seed(double packVolts, double amps, long ns) {
        seedVolts += packVolts;
        seedAmps += amps;
        seedCount++;
        boolean enough = seedCount >= 5 && (ns - firstNs) / S >= SEED_S;
        if (!enough && !armed) return;
        restingStart = seedVolts / seedCount / cell.cells();
        if (packStartVolts == 0) packStartVolts = restingStart;
        if (setup.packMah > 0) {
            estimator = new ChargeEstimator(setup.chemistry, setup.packMah, restingStart, seedAmps / seedCount, armed);
        }
    }

    /** Half a minute after landing the voltage has mostly recovered: if it strongly disagrees, start again from it. */
    private void recheck() {
        rechecked = true;
        if (sensorMissing || Math.abs(setup.chemistry.charge(restVolts) - estimator.charge()) > 0.15) {
            estimator = new ChargeEstimator(setup.chemistry, setup.packMah, restVolts, restAmps, false);
        }
    }

    private double recentAmps() {
        if (window.size() < 2) return 0;
        double[] a = window.peekFirst(), b = window.peekLast();
        double hours = (b[0] - a[0]) / S / 3600;
        return hours <= 0 ? 0 : (b[1] - a[1]) / 1000 / hours;
    }

    /** Armed long enough, and drawing clearly more than sitting there does. */
    private boolean flying() {
        return armed && !sensorMissing && (lastNs - armedNs) / S >= 20 && recentAmps() > Math.max(0.5, 3 * restAmps);
    }

    public CellVoltage cell() {
        return cell;
    }

    /** Charge left from 0 to 1, or -1 when it can't be known. */
    public double charge() {
        return estimator == null ? -1 : sensorMissing ? setup.chemistry.charge(cell.volts()) : estimator.charge();
    }

    /** Minutes until {@link #RESERVE} at the draw of the last while, or -1 when not flying. */
    public double minutesLeft() {
        if (charge() < 0 || !flying()) return -1;
        return Math.max(0, charge() - RESERVE) * setup.packMah / 1000 / (recentAmps() * estimator.drain()) * 60;
    }

    /** By the flight controller's count, since it was powered up. */
    public long usedMah() {
        return Math.round(lastFc);
    }

    /** What this battery did: for the connect screen, and to set the current sensor; empty when it hasn't flown. */
    public String packSummary() {
        if (!flown || lastFc < 1 || restVolts <= 0) return lastPack;
        String time = flownS < 60 ? Math.round(flownS) + " s" : Math.round(flownS / 60) + " min";
        return String.format(Locale.US, "%s flown, %d mAh used, %.2f to %.2f V/cell", time, usedMah(), packStartVolts,
                armed ? cell.volts() : restVolts);
    }

    /** The line under the volts, for example "~68%  ~6 min"; empty when there is nothing to say. */
    public String text() {
        if (armed && cell.empty()) return "LAND NOW";
        if (armed && cell.low()) return "HEAD BACK";   // no percentage: it may well disagree, and the volts win
        double c = charge();
        if (c < 0) return "";
        String percent = "~" + Math.round(c * 100) + "%";
        if (armed && c <= RESERVE) return "HEAD BACK " + percent;
        if (sensorMissing) return percent + " volts only";
        double m = minutesLeft();
        return m < 0 ? percent : percent + String.format(Locale.US, "  ~%d min", (int) Math.min(99, m));
    }

    public String colour() {
        double c = charge();
        return cell.empty() || cell.low() ? cell.colour() : c >= 0 && c <= RESERVE ? "#FFA000" : cell.colour();
    }

    /** For tests and logs. */
    ChargeEstimator estimator() {
        return estimator;
    }
}
