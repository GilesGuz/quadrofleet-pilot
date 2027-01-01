package com.quadrofleet.battery;

import com.quadrofleet.model.FlightStatus;

import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Connects the battery math to telemetry, the display and the connect screen. Use from the JavaFX thread. */
public final class BatteryService {

    private static final long SAVE_EVERY_NS = 15_000_000_000L;
    private static BatteryService instance;

    private final BatterySetup setup;
    private final Path file;                           // null: a simulator run, nothing is saved
    private final ExecutorService saver = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "battery-setup");
        t.setDaemon(true);
        return t;
    });
    private BatteryMonitor monitor;
    private BatteryMonitor earlier;
    private long lastSaveNs = System.nanoTime();
    private Properties saved;

    private BatteryService(BatterySetup setup, Path file) {
        this.setup = setup;
        this.file = file;
        this.monitor = new BatteryMonitor(setup);
    }

    public static synchronized BatteryService getInstance() {
        if (instance == null) {
            Path f = BatterySetup.defaultFile();
            instance = new BatteryService(BatterySetup.load(f), f);
        }
        return instance;
    }

    /** For single-PC simulator runs: the values for the real drone are neither read nor changed. */
    public static synchronized void useSimulator(BatterySetup simulated) {
        instance = new BatteryService(simulated, null);
    }

    public BatterySetup setup() {
        return setup;
    }

    /** A new connection, with what is in {@link #setup()} now. */
    public void begin() {
        monitor = new BatteryMonitor(setup, earlier);
        save();
    }

    /** Takes the newest battery reading; call as often as the display is drawn. */
    public BatteryMonitor poll(FlightStatus s) {
        long at = s.getBatteryNanos();
        if (at != 0) {
            FlightStatus.ArmState a = s.getArmState();
            monitor.update(s.getVoltage(), s.getCurrent(), s.getFuel(),
                    a == FlightStatus.ArmState.UNKNOWN ? null : a == FlightStatus.ArmState.ARMED, at);
        }
        if (System.nanoTime() - lastSaveNs > SAVE_EVERY_NS) save();
        return monitor;
    }

    /** The session is over. */
    public void end() {
        save();
        earlier = monitor;
        monitor = new BatteryMonitor(setup);
    }

    private void save() {
        lastSaveNs = System.nanoTime();
        String pack = monitor.packSummary();
        if (!pack.isEmpty()) setup.lastPack = pack;
        Properties p = setup.snapshot();
        if (file == null || p.equals(saved)) return;
        saved = p;
        saver.execute(() -> BatterySetup.write(p, file));
    }

    /** On the way out: wait briefly for the last save. */
    public void close() {
        end();
        saver.shutdown();
        try {
            saver.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
