package com.quadrofleet.battery;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** One full pack's use since it was charged: what the charger's number is compared with. */
public final class PackUse {
    public String drone;
    public long startedMs;
    public double startVolts, endVolts;          // per cell, at rest
    /** What the station counted, before the drone's correction. */
    public double countedMah;

    public String describe(double correction) {
        return DateTimeFormatter.ofPattern("MMM d HH:mm", Locale.US).format(Instant.ofEpochMilli(startedMs).atZone(ZoneId.systemDefault()))
                + String.format(Locale.US, "   %.2f to %.2f V/cell   ~%d mAh", startVolts, endVolts, Math.round(countedMah * correction));
    }
}
