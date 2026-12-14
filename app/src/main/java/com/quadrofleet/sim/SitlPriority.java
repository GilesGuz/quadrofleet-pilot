package com.quadrofleet.sim;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;

import java.util.Locale;
import java.util.Optional;

/**
 * Windows: raises INAV SITL (inav_SITL.exe) to High priority. SITL's main loop never sleeps and uses two or more
 * cores; at normal priority, on a 4-core PC also running the station and the sim, Windows keeps handing its cores
 * to other programs and INAV freezes for 20-130 ms at a time (the quad shakes, RTH tumbles). INAV restarts as a
 * new process after every settings load, so this runs at every connect. High, never Realtime.
 */
final class SitlPriority {

    private SitlPriority() {
    }

    static volatile boolean enabled = true;              // --no-sitl-priority turns it off

    private interface K32 extends Library {
        Pointer OpenProcess(int access, boolean inherit, int pid);

        boolean SetPriorityClass(Pointer process, int priorityClass);

        int GetPriorityClass(Pointer process);

        boolean CloseHandle(Pointer handle);

        boolean SetProcessAffinityMask(Pointer process, long mask);   // DWORD_PTR: 64-bit Java only
    }

    private static final int PROCESS_SET_INFORMATION = 0x0200;
    private static final int PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;
    private static final int HIGH_PRIORITY_CLASS = 0x80;
    private static long lastPid = -1;

    /** Returns a line for the console, or null when there is nothing to say. */
    static synchronized String raise(String host) {
        if (!enabled || !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) return null;
        if (!host.equals("127.0.0.1") && !host.equalsIgnoreCase("localhost")) return null;
        try {
            Optional<ProcessHandle> sitl = ProcessHandle.allProcesses()
                    .filter(p -> p.info().command().map(c -> c.toLowerCase(Locale.ROOT).endsWith("sitl.exe")).orElse(false))
                    .findFirst();
            if (sitl.isEmpty()) return "SITL priority: inav_SITL.exe not found (set it to High in Task Manager)";
            long pid = sitl.get().pid();
            K32 k = Native.load("kernel32", K32.class);
            Pointer h = k.OpenProcess(PROCESS_SET_INFORMATION | PROCESS_QUERY_LIMITED_INFORMATION, false, (int) pid);
            if (h == null) return "SITL priority: cannot open PID " + pid + " (set it to High in Task Manager)";
            try {
                if (pid == lastPid) return null;
                lastPid = pid;
                boolean ok = k.GetPriorityClass(h) == HIGH_PRIORITY_CLASS || k.SetPriorityClass(h, HIGH_PRIORITY_CLASS);
                // The Windows build burns 2+ cores; keep it on the upper half of the CPUs so the station, the
                // sim and video always have the lower half (and can't take SITL's cores either).
                int n = Runtime.getRuntime().availableProcessors();
                String aff = "";
                if (n >= 4 && n <= 64) {
                    long mask = 0;
                    for (int c = n / 2; c < n; c++) mask |= 1L << c;
                    aff = k.SetProcessAffinityMask(h, mask) ? ", CPUs " + (n / 2) + "-" + (n - 1) : ", affinity refused";
                }
                return ok ? "SITL priority: inav_SITL.exe (PID " + pid + ") set to High" + aff
                        : "SITL priority: Windows refused for PID " + pid + aff + " (set it to High in Task Manager)";
            } finally {
                k.CloseHandle(h);
            }
        } catch (Throwable t) {
            return "SITL priority: " + t.getMessage();
        }
    }
}
