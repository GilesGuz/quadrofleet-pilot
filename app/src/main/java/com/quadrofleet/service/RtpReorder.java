package com.quadrofleet.service;

import java.util.Arrays;

/**
 * Puts video packets back in order before the decoder sees them.
 *
 * On the real link nothing was lost, but about one packet in 400 arrived after the next one (December 30, 2026).
 * rtph265depay takes that for a loss and drops the whole picture; when it is the keyframe, the image stays grey
 * until the next one. Packets in order go straight through with no delay. After a gap the later packets wait up to
 * HOLD_NS for the missing one, then the video goes on without it. Used by one thread only.
 */
final class RtpReorder {

    interface Sink { void send(byte[] data, int length); }

    static final long HOLD_NS = 40_000_000L;
    private static final int SLOTS = 1024;                  // power of two; a larger jump is a restarted stream

    private final byte[][] slot = new byte[SLOTS][];        // waiting packets, by sequence number
    private int waiting;
    private int expected = -1;
    private long gapSince;

    void accept(byte[] data, int length, long nowNs, Sink sink) {
        if (length < 12 || (data[0] & 0xC0) != 0x80) {      // not RTP
            sink.send(data, length);
            return;
        }
        int seq = (data[2] & 0xFF) << 8 | data[3] & 0xFF;
        int ahead = expected < 0 ? 0 : (short) (seq - expected);
        if (ahead >= SLOTS || ahead <= -SLOTS) {            // the camera restarted its stream
            clear();
            ahead = 0;
        }
        if (ahead < 0) return;                              // too late (its place was given up) or a duplicate
        if (ahead == 0) {
            sink.send(data, length);
            expected = seq + 1 & 0xFFFF;
            drain(nowNs, sink);
            return;
        }
        if (waiting == 0) gapSince = nowNs;
        int i = seq & SLOTS - 1;
        if (slot[i] == null) waiting++;
        slot[i] = Arrays.copyOf(data, length);
        poll(nowNs, sink);
    }

    /** Gives up on a packet that has been missing for too long. */
    void poll(long nowNs, Sink sink) {
        if (waiting == 0 || nowNs - gapSince < HOLD_NS) return;
        while (slot[expected & SLOTS - 1] == null) expected = expected + 1 & 0xFFFF;
        drain(nowNs, sink);
    }

    /** Milliseconds until poll() has something to do, or 0 when nothing is waiting. */
    int waitMs(long nowNs) {
        return waiting == 0 ? 0 : (int) Math.max(1, (HOLD_NS - (nowNs - gapSince)) / 1_000_000L + 1);
    }

    private void drain(long nowNs, Sink sink) {
        if (waiting == 0) return;
        for (int i; slot[i = expected & SLOTS - 1] != null; expected = expected + 1 & 0xFFFF) {
            sink.send(slot[i], slot[i].length);
            slot[i] = null;
            waiting--;
        }
        gapSince = nowNs;                                   // anything left waits for a new gap
    }

    private void clear() {
        Arrays.fill(slot, null);
        waiting = 0;
    }
}
