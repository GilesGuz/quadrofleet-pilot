package com.quadrofleet.sim;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.WString;

/**
 * On Windows, puts child processes in a Job Object that the OS kills when this JVM exits for any
 * reason. Without it, stopping the simulator from Gradle (which terminates the JVM without running
 * shutdown hooks) would leave gst-launch streaming video to the station.
 *
 * <p>jna-platform 5.15 has no Job Object bindings, so the four kernel32 calls are declared here.
 * JOBOBJECT_EXTENDED_LIMIT_INFORMATION is passed as a zeroed 144-byte block (its x64 size) with only
 * BasicLimitInformation.LimitFlags (offset 16) set.
 */
final class WindowsJob {

    private interface Kernel32Jobs extends Library {
        Pointer CreateJobObjectW(Pointer securityAttributes, WString name);

        boolean SetInformationJobObject(Pointer job, int infoClass, Pointer info, int length);

        boolean AssignProcessToJobObject(Pointer job, Pointer process);

        Pointer OpenProcess(int desiredAccess, boolean inheritHandle, int processId);

        boolean CloseHandle(Pointer handle);
    }

    private static final int JOB_OBJECT_EXTENDED_LIMIT_INFORMATION = 9;
    private static final int EXTENDED_LIMIT_INFORMATION_SIZE_X64 = 144;
    private static final int LIMIT_FLAGS_OFFSET_X64 = 16;
    private static final int JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000;
    private static final int PROCESS_SET_QUOTA = 0x0100;
    private static final int PROCESS_TERMINATE = 0x0001;

    private static Kernel32Jobs kernel32;
    private static Pointer job;          // deliberately never closed: closing it is what kills the children
    private static boolean warned;

    private WindowsJob() {
    }

    static synchronized void killWithThisProcess(Process child) {
        if (!Platform.isWindows() || !Platform.is64Bit()) {
            return;
        }
        try {
            if (kernel32 == null) {
                kernel32 = Native.load("kernel32", Kernel32Jobs.class);
            }
            if (job == null) {
                Pointer j = kernel32.CreateJobObjectW(null, null);
                if (j == null) {
                    warn("CreateJobObject failed, error " + Native.getLastError());
                    return;
                }
                Memory info = new Memory(EXTENDED_LIMIT_INFORMATION_SIZE_X64);
                info.clear();
                info.setInt(LIMIT_FLAGS_OFFSET_X64, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE);
                if (!kernel32.SetInformationJobObject(j, JOB_OBJECT_EXTENDED_LIMIT_INFORMATION, info,
                        EXTENDED_LIMIT_INFORMATION_SIZE_X64)) {
                    warn("SetInformationJobObject failed, error " + Native.getLastError());
                    kernel32.CloseHandle(j);
                    return;
                }
                job = j;
            }
            Pointer handle = kernel32.OpenProcess(PROCESS_SET_QUOTA | PROCESS_TERMINATE, false, (int) child.pid());
            if (handle == null) {
                warn("OpenProcess failed, error " + Native.getLastError());
                return;
            }
            if (!kernel32.AssignProcessToJobObject(job, handle)) {
                warn("AssignProcessToJobObject failed, error " + Native.getLastError());
            }
            kernel32.CloseHandle(handle);
        } catch (Throwable t) {
            warn(t.toString());
        }
    }

    private static void warn(String detail) {
        if (!warned) {
            warned = true;
            System.out.println("[video] note: could not tie gst-launch to the simulator's lifetime (" + detail
                    + "). If the simulator is killed, end gst-launch-1.0.exe in Task Manager.");
        }
    }
}
