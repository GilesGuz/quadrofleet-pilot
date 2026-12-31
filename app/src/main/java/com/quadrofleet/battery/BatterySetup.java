package com.quadrofleet.battery;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/**
 * What the connect screen asks for. The last values are kept in the user's home folder (.quadrofleet/last.properties)
 * so they needn't be typed again; nothing depends on that file, and it never ends up in the repository.
 */
public final class BatterySetup {

    public String ip = "";
    public int packMah;                          // rated; 0 = not set: volts only
    public Chemistry chemistry = Chemistry.LIPO;
    public int cells;                            // 0 = count them
    /** What the last battery used, by the flight controller's own count: for setting its current sensor. */
    public String lastPack = "";

    public static Path defaultFile() {
        String set = System.getProperty("quadrofleet.last");
        return set != null ? Path.of(set) : Path.of(System.getProperty("user.home"), ".quadrofleet", "last.properties");
    }

    public static BatterySetup load(Path file) {
        BatterySetup b = new BatterySetup();
        Properties p = new Properties();
        if (Files.isRegularFile(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                p.load(in);
            } catch (IOException | IllegalArgumentException e) {
                System.err.println("[BATTERY] can't read " + file + ", starting empty: " + e);
                p.clear();
            }
        }
        b.ip = p.getProperty("ip", "");
        b.packMah = whole(p, "packMah", 100_000);
        b.chemistry = Chemistry.of(p.getProperty("chemistry", ""));
        b.cells = whole(p, "cells", 14);
        b.lastPack = p.getProperty("lastPack", "");
        return b;
    }

    /** A hand-edited value must not stop the station. */
    private static int whole(Properties p, String key, int max) {
        try {
            int v = Integer.parseInt(p.getProperty(key));
            return v >= 0 && v <= max ? v : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    public Properties snapshot() {
        Properties p = new Properties();
        p.setProperty("ip", ip);
        p.setProperty("packMah", "" + packMah);
        p.setProperty("chemistry", chemistry.name());
        p.setProperty("cells", "" + cells);
        p.setProperty("lastPack", lastPack);
        return p;
    }

    /** Written next to the old file and then swapped in. */
    static void write(Properties p, Path file) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".new");
            try (OutputStream out = Files.newOutputStream(tmp)) {
                p.store(out, "QuadroFleet: last values on the connect screen");
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[BATTERY] can't save " + file + ": " + e);
        }
    }
}
