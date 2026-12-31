package com.quadrofleet.battery;

import java.util.ArrayDeque;
import java.util.Locale;

/**
 * Works out how much charge is left and how long it lasts, from the pack voltage, amps and mAh in telemetry.
 * <ol>
 * <li>The resting voltage when telemetry starts gives the starting charge, so the pack needn't be full.</li>
 * <li>From there it counts down what is used: the flight controller's mAh, plus the camera and modem, which many
 * boards' current sensors don't see. They are running whenever telemetry arrives, and through gaps in it.</li>
 * <li>The drone's learned correction scales the total.</li>
 * </ol>
 * Volts per cell always has the last word. Not thread-safe: use from one thread. Times are System.nanoTime().
 */
public final class BatteryMonitor {

    /** Charge to land with: minutes left are counted down to this, not to zero. */
    public static final double RESERVE = 0.20;

    private static final double S = 1e9;
    private static final double SEED_S = 2;            // average the resting voltage this long before trusting it
    private static final double WINDOW_S = 45;         // minutes left go by the draw over this long
    private static final double SAME_PACK_V = 0.10;    // per cell
    private static final double SWAP_V = 0.08;

    /** Reads and writes the profile's flying draw; everything else in it is only read. */
    private final DroneProfile drone;
    private final CellVoltage cell;

    private long firstNs, lastNs;
    private double lastFc, baseFc, standbyMah;
    private double seedSum;
    private int seedCount;
    private double startCharge = -1;                   // 0..1, -1 = not known yet
    private double usedAtStart;                        // counted mAh when startCharge was set
    private boolean roughStart;
    private double restingStart;                       // volts per cell
    private boolean sensorSeen, sensorMissing;
    private boolean armed;
    private long armedNs, disarmedNs;
    private double restVolts;                          // last volts per cell while disarmed
    private boolean rechecked;
    private final ArrayDeque<double[]> window = new ArrayDeque<>();   // {ns, counted mAh}

    private PackUse pack;                              // null unless this pack started full
    private PackUse earlier;                           // the record left by the last session, may be the same pack
    private double packBefore;                         // counted mAh in earlier sessions on this pack
    private double pendingFlyingAmps;

    public BatteryMonitor(DroneProfile drone, PackUse earlier) {
        this.drone = drone;
        this.earlier = earlier;
        this.cell = new CellVoltage(drone.chemistry, drone.cells);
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
        boolean first = lastNs == 0;
        double gap = first ? 0 : (sampleNs - lastNs) / S;
        double before = cell.volts();
        boolean wasArmed = armed;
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
            if (restarted || swapped) {
                endSession();
                first = true;
                gap = 0;
            }
        }
        if (first) startSession(fcMah, sampleNs);
        cell.update(packVolts, sampleNs);
        standbyMah += drone.standbyWatts / packVolts * gap / 3.6;     // W / V * s -> mAh
        if (amps > 0.05 || fcMah > baseFc) sensorSeen = true;
        if (!sensorSeen && armed && (sampleNs - armedNs) / S > 15) sensorMissing = true;
        if (sensorSeen) sensorMissing = false;
        lastFc = fcMah;
        lastNs = sampleNs;
        if (!armed) restVolts = cell.volts();

        if (startCharge < 0) seed(packVolts, sampleNs);
        else if (!armed && !rechecked && disarmedNs != 0 && (sampleNs - disarmedNs) / S > 30) recheck();

        window.addLast(new double[]{sampleNs, counted()});
        while ((sampleNs - window.peekFirst()[0]) / S > WINDOW_S) window.removeFirst();
        if (flying() && (sampleNs - armedNs) / S > 60) pendingFlyingAmps = recentAmps();
        if (pack != null) {
            pack.countedMah = packBefore + counted();
            pack.endVolts = armed ? cell.volts() : restVolts;
        }
    }

    private void startSession(double fcMah, long ns) {
        firstNs = ns;
        baseFc = fcMah;
        standbyMah = 0;
        seedSum = 0;
        seedCount = 0;
        startCharge = -1;
        usedAtStart = 0;
        roughStart = false;
        sensorSeen = false;
        sensorMissing = false;
        disarmedNs = 0;
        rechecked = false;
        window.clear();
        cell.reset();
        packBefore = 0;
        if (armed) armedNs = ns;
    }

    /** Call when the session is over; keeps the pack's record for a later one. */
    public void endSession() {
        if (pack != null) earlier = pack;
        pack = null;
        if (pendingFlyingAmps > 0) {
            drone.flyingAmps = drone.flyingAmps > 0 ? (drone.flyingAmps + pendingFlyingAmps) / 2 : pendingFlyingAmps;
            pendingFlyingAmps = 0;
        }
    }

    private void seed(double packVolts, long ns) {
        seedSum += packVolts;
        seedCount++;
        boolean enough = seedCount >= 5 && (ns - firstNs) / S >= SEED_S;
        if (!enough && !armed) return;
        restingStart = seedSum / seedCount / cell.cells();
        startCharge = drone.chemistry.charge(restingStart);
        usedAtStart = counted();
        roughStart = armed;                            // connected in the air: the voltage is sagging, so this reads low
        if (armed) return;
        // the same pack again after a restart, or another one?
        if (earlier != null && drone.name.equals(earlier.drone)
                && Math.abs(restingStart - earlier.endVolts) <= SAME_PACK_V && restingStart < drone.chemistry.full) {
            pack = earlier;
            packBefore = earlier.countedMah;
        } else if (restingStart >= drone.chemistry.full) {
            pack = new PackUse();
            pack.drone = drone.name;
            pack.startedMs = System.currentTimeMillis();
            pack.startVolts = restingStart;
            pack.endVolts = restingStart;
        }
        earlier = null;
    }

    /** Half a minute after landing the voltage has mostly recovered: if it strongly disagrees, believe it. */
    private void recheck() {
        rechecked = true;
        double byVolts = drone.chemistry.charge(restVolts);
        if (sensorMissing || Math.abs(byVolts - charge()) > 0.15) {
            startCharge = byVolts;
            usedAtStart = counted();
            roughStart = true;
        }
    }

    /** Counted since this session began, before the correction. */
    private double counted() {
        return lastFc - baseFc + standbyMah;
    }

    private double recentAmps() {
        if (window.size() < 2) return 0;
        double[] a = window.peekFirst(), b = window.peekLast();
        double hours = (b[0] - a[0]) / S / 3600;
        return hours <= 0 ? 0 : (b[1] - a[1]) * drone.correction / 1000 / hours;
    }

    /** Armed long enough, and drawing clearly more than sitting there does. */
    private boolean flying() {
        if (!armed || sensorMissing || cell.cells() == 0 || (lastNs - armedNs) / S < 20) return false;
        double standbyAmps = drone.standbyWatts / (cell.volts() * cell.cells()) * drone.correction;
        return recentAmps() > 3 * standbyAmps;
    }

    public CellVoltage cell() {
        return cell;
    }

    /** The full pack in use, or the last one; null when it didn't start full. */
    public PackUse pack() {
        return pack != null ? pack : earlier;
    }

    /** Charge left from 0 to 1, or -1 when it can't be known. */
    public double charge() {
        if (drone.packMah <= 0 || startCharge < 0) return -1;
        if (sensorMissing) return drone.chemistry.charge(cell.volts());
        return Math.max(0, Math.min(1, startCharge - (counted() - usedAtStart) * drone.correction / drone.packMah));
    }

    /** Minutes until {@link #RESERVE}, or -1 when there is nothing to go on. */
    public double minutesLeft() {
        double left = charge() - RESERVE;
        if (charge() < 0 || sensorMissing) return -1;
        double amps = flying() ? recentAmps() : armed ? 0 : drone.flyingAmps;
        return amps <= 0 ? -1 : Math.max(0, left) * drone.packMah / 1000 / amps * 60;
    }

    /** Used since this session began, in real mAh as far as the station can tell. */
    public long usedMah() {
        return Math.round(counted() * drone.correction);
    }

    /** Not just an estimate: the correction is learned and the pack started full. */
    public boolean exact() {
        return drone.charges > 0 && !roughStart && !sensorMissing && restingStart >= drone.chemistry.full;
    }

    /** The line under the volts, for example "~68%  ~6 min"; empty when there is nothing to say. */
    public String text() {
        if (armed && cell.empty()) return "LAND NOW";
        double c = charge();
        String percent = c < 0 ? "" : (exact() ? "" : "~") + Math.round(c * 100) + "%";
        if (armed && cell.low()) return "HEAD BACK";   // no percentage: it may well disagree, and the volts win
        if (armed && c >= 0 && c <= RESERVE) return "HEAD BACK " + percent;
        if (c < 0) return "";
        if (sensorMissing) return percent + " volts only";
        double m = minutesLeft();
        return m < 0 ? percent : percent + String.format(Locale.US, "  ~%d min", (int) Math.min(99, m));
    }

    public String colour() {
        double c = charge();
        return cell.empty() || cell.low() ? cell.colour() : c >= 0 && c <= RESERVE ? "#FFA000" : cell.colour();
    }
}
