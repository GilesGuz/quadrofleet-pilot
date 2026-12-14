package com.quadrofleet.sim;

import com.sun.jna.Library;
import com.sun.jna.Native;

import java.util.Locale;
import java.util.concurrent.locks.LockSupport;

/**
 * Precise waits for the simulator's fixed-rate loops. Sleeping alone is not good enough on Windows, where a
 * short sleep can last 1-16 ms: INAV then gets its sensor data in bursts and the quad jitters. So: ask Windows
 * for its 1 ms timer, sleep until shortly before the deadline, and spin the rest.
 */
final class Pace {

    private Pace() {
    }

    private interface WinMM extends Library {
        int timeBeginPeriod(int ms);
    }

    static {
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            try {
                Native.load("winmm", WinMM.class).timeBeginPeriod(1);
            } catch (Throwable t) {
                System.err.println("[sim] could not set the 1 ms Windows timer: " + t.getMessage());
            }
        }
    }

    static volatile boolean spin = true;

    static void init(boolean spinWait) {
        spin = spinWait;
    }

    /** Returns at (or just after) System.nanoTime() == deadline. */
    static void until(long deadline) {
        while (true) {
            long r = deadline - System.nanoTime();
            if (r <= 0) return;
            if (!spin) {
                LockSupport.parkNanos(r);
                return;
            }
            // with the 1 ms Windows timer a park ends within ~1 ms, so only the last 1 ms is spun (at 500 Hz the
            // old 2.5 ms window was longer than the 2 ms cycle and the thread never slept: a full core)
            if (r > 1_200_000L) LockSupport.parkNanos(r - 1_000_000L);
            else Thread.onSpinWait();
        }
    }
}
