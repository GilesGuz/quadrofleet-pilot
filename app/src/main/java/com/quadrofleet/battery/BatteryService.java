package com.quadrofleet.battery;

import com.quadrofleet.model.FlightStatus;

import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Connects the battery math to telemetry, the display and the saved profiles. Use from the JavaFX thread. */
public final class BatteryService {

    private static final long SAVE_EVERY_NS = 15_000_000_000L;
    private static BatteryService instance;

    private final DroneStore store;
    private final boolean saving;
    private final ExecutorService saver = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "drone-profiles");
        t.setDaemon(true);
        return t;
    });
    private DroneProfile drone = new DroneProfile();
    private BatteryMonitor monitor = new BatteryMonitor(drone, null);
    private long lastSaveNs = System.nanoTime();

    private BatteryService(DroneStore store, boolean saving) {
        this.store = store;
        this.saving = saving;
    }

    public static synchronized BatteryService getInstance() {
        if (instance == null) instance = new BatteryService(new DroneStore(DroneStore.defaultFile()), true);
        return instance;
    }

    /** For single-PC simulator runs: nothing is read from or written to the real drones' profiles. */
    public static synchronized void useSimulatorProfile(DroneProfile simulated) {
        DroneStore s = new DroneStore(java.nio.file.Path.of("no-such-folder", "none"));
        s.drones.add(simulated);
        s.lastUsed = simulated.name;
        instance = new BatteryService(s, false);
    }

    public DroneStore store() {
        return store;
    }

    public boolean simulated() {
        return !saving;
    }

    public DroneProfile drone() {
        return drone;
    }

    /** A new connection to this drone. */
    public void begin(DroneProfile d) {
        end();
        drone = d;
        store.lastUsed = d.name;
        var packs = store.packsOf(d.name);
        monitor = new BatteryMonitor(d, packs.isEmpty() ? null : packs.get(0));
        save();
    }

    /** Takes the newest battery reading; call as often as the display is drawn. */
    public BatteryMonitor poll(FlightStatus s) {
        long at = s.getBatteryNanos();
        if (at != 0) {
            FlightStatus.ArmState a = s.getArmState();
            monitor.update(s.getVoltage(), s.getCurrent(), s.getFuel(),
                    a == FlightStatus.ArmState.UNKNOWN ? null : a == FlightStatus.ArmState.ARMED, at);
            keepPack();
        }
        if (System.nanoTime() - lastSaveNs > SAVE_EVERY_NS) save();
        return monitor;
    }

    private void keepPack() {
        PackUse p = monitor.pack();
        if (p != null && (store.packs.isEmpty() || store.packs.get(0) != p)) store.remember(p);
    }

    public void end() {
        keepPack();
        monitor.endSession();
        monitor = new BatteryMonitor(drone, null);   // or a pack entered as charged would be kept again next time
        save();
    }

    public void save() {
        lastSaveNs = System.nanoTime();
        if (!saving) return;
        Properties p = store.snapshot();
        saver.execute(() -> store.write(p));
    }

    /** On the way out: wait briefly for the last save. */
    public void close() {
        end();
        saver.shutdown();
        try {
            saver.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
