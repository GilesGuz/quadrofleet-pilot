package com.quadrofleet.helper;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight, zero-dependency health counters/timestamps.
 *
 * Goal: observability without changing behavior.
 * All timestamps are epoch millis (System.currentTimeMillis()).
 */
public final class HealthMonitor {

    private static final AtomicLong lastControlSendMs = new AtomicLong(0);
    private static final AtomicLong lastTelemetryPacketMs = new AtomicLong(0);
    private static final AtomicLong lastOipcPacketMs = new AtomicLong(0);
    private static final AtomicLong lastVideoRelayPacketMs = new AtomicLong(0);
    private static final AtomicLong lastVideoFrameMs = new AtomicLong(0);
    // monotonic time of the last frame painted on screen, 0 = none this session (for the OSD's staleness)
    private static volatile long lastVideoFrameNanos = 0;

    private HealthMonitor() {}

    public static void markControlSend() { lastControlSendMs.set(System.currentTimeMillis()); }
    public static void markTelemetryPacket() { lastTelemetryPacketMs.set(System.currentTimeMillis()); }
    public static void markOipcPacket() { lastOipcPacketMs.set(System.currentTimeMillis()); }
    public static void markVideoRelayPacket() { lastVideoRelayPacketMs.set(System.currentTimeMillis()); }
    public static void markVideoFrame() {
        lastVideoFrameMs.set(System.currentTimeMillis());
        lastVideoFrameNanos = System.nanoTime();
        LinkQuality.markVideo();
    }

    /** Milliseconds since the last video frame was painted (monotonic clock), or -1 if none this session. */
    public static long getVideoFrameAgeMs() {
        long t = lastVideoFrameNanos;
        return t == 0 ? -1 : (System.nanoTime() - t) / 1_000_000L;
    }

    /** Forgets the last video frame, so a new session starts at "no video yet". */
    public static void resetVideoFrameAge() {
        lastVideoFrameNanos = 0;
        LinkQuality.reset();
    }

    public static long getLastControlSendMs() { return lastControlSendMs.get(); }
    public static long getLastTelemetryPacketMs() { return lastTelemetryPacketMs.get(); }
    public static long getLastOipcPacketMs() { return lastOipcPacketMs.get(); }
    public static long getLastVideoRelayPacketMs() { return lastVideoRelayPacketMs.get(); }
    public static long getLastVideoFrameMs() { return lastVideoFrameMs.get(); }

    /**
     * Returns a compact JSON string without requiring Jackson.
     */
    public static String toJson() {
        return "{"
                + "\"lastControlSendMs\":" + getLastControlSendMs()
                + ",\"lastTelemetryPacketMs\":" + getLastTelemetryPacketMs()
                + ",\"lastOipcPacketMs\":" + getLastOipcPacketMs()
                + ",\"lastVideoRelayPacketMs\":" + getLastVideoRelayPacketMs()
                + ",\"lastVideoFrameMs\":" + getLastVideoFrameMs()
                + "}";
    }
}
