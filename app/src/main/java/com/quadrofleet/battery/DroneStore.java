package com.quadrofleet.battery;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Drone profiles and recent packs, kept in the user's home folder (.quadrofleet/drones.properties), so a pull or a
 * rebuild leaves them alone and nothing about them ends up in the repository.
 */
public final class DroneStore {

    private static final int KEEP_PACKS = 4;

    private final Path file;
    public final List<DroneProfile> drones = new ArrayList<>();
    /** Packs that started full and haven't been matched with a charge yet, newest first. */
    public final List<PackUse> packs = new ArrayList<>();
    public String lastUsed = "";

    public DroneStore(Path file) {
        this.file = file;
        load();
    }

    public static Path defaultFile() {
        String set = System.getProperty("quadrofleet.drones");
        return set != null ? Path.of(set) : Path.of(System.getProperty("user.home"), ".quadrofleet", "drones.properties");
    }

    public DroneProfile find(String name) {
        for (DroneProfile d : drones) if (d.name.equalsIgnoreCase(name)) return d;
        return null;
    }

    public void remember(PackUse p) {
        if (p == null) return;
        packs.remove(p);
        packs.add(0, p);
        while (packs.size() > KEEP_PACKS) packs.remove(packs.size() - 1);
    }

    /** The packs of one drone. */
    public List<PackUse> packsOf(String drone) {
        List<PackUse> l = new ArrayList<>();
        for (PackUse p : packs) if (p.drone.equals(drone)) l.add(p);
        return l;
    }

    private void load() {
        if (!Files.isRegularFile(file)) return;
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("[DRONES] can't read " + file + ", keeping it as .damaged: " + e);
            try {
                Files.move(file, file.resolveSibling(file.getFileName() + ".damaged"), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {
                // it will be overwritten by the next save
            }
            return;
        }
        lastUsed = p.getProperty("last", "");
        for (int i = 0; p.getProperty("drone." + i + ".name") != null; i++) {
            String k = "drone." + i + ".";
            DroneProfile d = new DroneProfile();
            d.name = p.getProperty(k + "name");
            d.ip = p.getProperty(k + "ip", "");
            d.packMah = (int) num(p, k + "packMah", 0, 0, 100_000);
            d.chemistry = Chemistry.of(p.getProperty(k + "chemistry", ""));
            d.cells = (int) num(p, k + "cells", 0, 0, 14);
            d.standbyWatts = num(p, k + "standbyWatts", DroneProfile.DEFAULT_STANDBY_W, 0, 100);
            d.correction = num(p, k + "correction", 1, 0.1, 10);
            d.charges = (int) num(p, k + "charges", 0, 0, 1_000_000);
            d.flyingAmps = num(p, k + "flyingAmps", 0, 0, 1000);
            drones.add(d);
        }
        for (int i = 0; p.getProperty("pack." + i + ".drone") != null; i++) {
            String k = "pack." + i + ".";
            PackUse u = new PackUse();
            u.drone = p.getProperty(k + "drone");
            u.startedMs = (long) num(p, k + "startedMs", 0, 0, 1e15);
            u.startVolts = num(p, k + "startVolts", 0, 0, 5);
            u.endVolts = num(p, k + "endVolts", 0, 0, 5);
            u.countedMah = num(p, k + "countedMah", 0, 0, 1e6);
            packs.add(u);
        }
    }

    /** A damaged or hand-edited value must not stop the station: fall back, and stay in range. */
    private static double num(Properties p, String key, double fallback, double min, double max) {
        try {
            double v = Double.parseDouble(p.getProperty(key));
            return v >= min && v <= max ? v : fallback;
        } catch (NullPointerException | NumberFormatException e) {
            return fallback;
        }
    }

    /** The current contents, to be written later by {@link #write} on another thread. */
    public Properties snapshot() {
        Properties p = new Properties();
        p.setProperty("last", lastUsed);
        int i = 0;
        for (DroneProfile d : drones) {
            String k = "drone." + i++ + ".";
            p.setProperty(k + "name", d.name);
            p.setProperty(k + "ip", d.ip);
            p.setProperty(k + "packMah", "" + d.packMah);
            p.setProperty(k + "chemistry", d.chemistry.name());
            p.setProperty(k + "cells", "" + d.cells);
            p.setProperty(k + "standbyWatts", "" + d.standbyWatts);
            p.setProperty(k + "correction", "" + d.correction);
            p.setProperty(k + "charges", "" + d.charges);
            p.setProperty(k + "flyingAmps", "" + d.flyingAmps);
        }
        i = 0;
        for (PackUse u : packs) {
            String k = "pack." + i++ + ".";
            p.setProperty(k + "drone", u.drone);
            p.setProperty(k + "startedMs", "" + u.startedMs);
            p.setProperty(k + "startVolts", "" + u.startVolts);
            p.setProperty(k + "endVolts", "" + u.endVolts);
            p.setProperty(k + "countedMah", "" + u.countedMah);
        }
        return p;
    }

    /** Written next to the old file and then swapped in, so a crash half way can't lose it. */
    public synchronized void write(Properties p) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".new");
            try (OutputStream out = Files.newOutputStream(tmp)) {
                p.store(out, "QuadroFleet drones. standbyWatts is the camera and modem; correction is learned from the charger.");
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[DRONES] can't save " + file + ": " + e);
        }
    }
}
