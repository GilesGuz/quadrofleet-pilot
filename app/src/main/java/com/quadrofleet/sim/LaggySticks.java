package com.quadrofleet.sim;

import com.sun.jna.Library;
import com.sun.jna.Native;
import io.github.libsdl4j.api.joystick.SDL_Joystick;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.Locale;
import java.util.Random;

import static io.github.libsdl4j.api.Sdl.SDL_Init;
import static io.github.libsdl4j.api.Sdl.SDL_Quit;
import static io.github.libsdl4j.api.SdlSubSystemConst.SDL_INIT_EVERYTHING;
import static io.github.libsdl4j.api.error.SdlError.SDL_GetError;
import static io.github.libsdl4j.api.hints.SdlHints.SDL_SetHint;
import static io.github.libsdl4j.api.joystick.SdlJoystick.*;

/**
 * Practice tool for commercial drone games (Liftoff and so on): reads the real radio, delays it like the LTE
 * link would, and passes it on as a vJoy virtual joystick that the game uses instead of the radio.
 * <p>
 * A game shows its picture without delay, so the whole loop (video plus sticks) is added on the stick side.
 * For the pilot that is nearly the same thing: what counts is the time from moving a stick to seeing the result.
 * What it cannot show is the picture itself freezing or going grey.
 * <p>
 * It never talks to the drone or the station. Windows only (vJoy).
 */
public final class LaggySticks {

    /** Extra delay, random jitter on top, and hiccups: everything held back for a moment, then released at once. */
    record Preset(String key, String name, int delayMs, int jitterMs, int hiccupMinMs, int hiccupMaxMs,
                  int everyMinS, int everyMaxS) {
    }

    // Estimates, not measurements. "hover" is the stick delay only: you watch the drone, not the screen.
    static final Preset[] PRESETS = {
            new Preset("0", "off (straight through)", 0, 0, 0, 0, 0, 0),
            new Preset("1", "watching the drone itself (sticks only)", 75, 20, 80, 200, 20, 60),
            new Preset("2", "flying by video, good signal", 175, 30, 100, 250, 20, 60),
            new Preset("3", "flying by video, ok signal", 250, 50, 150, 400, 15, 40),
            new Preset("4", "flying by video, rough signal", 350, 100, 300, 700, 10, 25),
    };

    static final int AXES = 8;
    static final int MAX_BUTTONS = 32;
    private static final long STATION_PERIOD_NS = 20_000_000L;   // the station sends the sticks 50 times a second

    /** One reading of the radio. */
    record Sticks(short[] axes, int buttons) {
    }

    interface Output extends AutoCloseable {
        void write(Sticks s);

        @Override
        void close();
    }

    /** The delay itself, separate from the radio and vJoy so it can be tested without either. */
    static final class Lag implements AutoCloseable {
        private final Output out;
        private final Random random;
        private final DelayLine line = new DelayLine("laggy-sticks");
        private Preset preset = PRESETS[0];
        private long nextSampleNs;
        private long nextHiccupNs;
        private long holdUntilNs;
        private int hiccups;

        Lag(Output out, Random random) {
            this.out = out;
            this.random = random;
        }

        synchronized void use(Preset p) {
            preset = p;
            long now = System.nanoTime();
            holdUntilNs = now;
            nextSampleNs = now;
            scheduleHiccup(now);
        }

        synchronized Preset preset() {
            return preset;
        }

        synchronized int hiccups() {
            return hiccups;
        }

        private void scheduleHiccup(long now) {
            nextHiccupNs = now + between(preset.everyMinS() * 1000, preset.everyMaxS() * 1000) * 1_000_000L;
        }

        private int between(int min, int max) {
            return max <= min ? min : min + random.nextInt(max - min + 1);
        }

        /** Call often with the latest reading. */
        synchronized void offer(Sticks s) {
            long now = System.nanoTime();
            boolean off = preset.delayMs() == 0 && preset.jitterMs() == 0;
            if (!off && now - nextSampleNs < 0) return;
            nextSampleNs = Math.max(nextSampleNs + STATION_PERIOD_NS, now);
            if (preset.hiccupMaxMs() > 0 && now - nextHiccupNs >= 0) {
                hiccups++;
                holdUntilNs = now + (preset.delayMs() + between(preset.hiccupMinMs(), preset.hiccupMaxMs())) * 1_000_000L;
                scheduleHiccup(now);
            }
            long delayNs = (preset.delayMs() + between(0, preset.jitterMs())) * 1_000_000L;
            line.submit(delayNs, () -> out.write(s), holdUntilNs);
        }

        @Override
        public void close() {
            line.close();
        }
    }

    // ---- vJoy ----

    private interface VJoyDll extends Library {
        int vJoyEnabled();

        int GetVJDStatus(int id);

        int AcquireVJD(int id);

        void RelinquishVJD(int id);

        int GetVJDAxisExist(int id, int usage);

        int GetVJDButtonNumber(int id);

        int SetAxis(int value, int id, int usage);

        int SetBtn(int down, int id, byte button);
    }

    private static final class VJoyOutput implements Output {
        private static final int ID = 1;
        private final VJoyDll dll;
        private final boolean[] hasAxis = new boolean[AXES];
        private final int buttons;

        VJoyOutput() {
            dll = load();
            if (dll.vJoyEnabled() == 0) throw new IllegalStateException("vJoy is installed but switched off. Open \"Configure vJoy\" and tick Enable vJoy.");
            int status = dll.GetVJDStatus(ID);           // 0 ours, 1 free, 2 used by another program, 3 not set up
            if (status == 2) throw new IllegalStateException("another program is already using vJoy device 1 (is this tool open twice?)");
            if (status > 2) throw new IllegalStateException("vJoy device 1 is not set up. Open \"Configure vJoy\" and add device 1 with all 8 axes.");
            if (dll.AcquireVJD(ID) == 0) throw new IllegalStateException("could not take over vJoy device 1");
            int found = 0;
            for (int i = 0; i < AXES; i++) if (hasAxis[i] = dll.GetVJDAxisExist(ID, 0x30 + i) == 1) found++;
            buttons = Math.min(MAX_BUTTONS, Math.max(0, dll.GetVJDButtonNumber(ID)));
            if (found < AXES) System.out.println("Note: vJoy device 1 has " + found + " of 8 axes. Tick all 8 in \"Configure vJoy\".");
        }

        private static VJoyDll load() {
            String pf = System.getenv().getOrDefault("ProgramFiles", "C:\\Program Files");
            File dllFile = new File(System.getenv().getOrDefault("VJOY_DLL", pf + "\\vJoy\\x64\\vJoyInterface.dll"));
            if (!dllFile.isFile()) throw new IllegalStateException("vJoy is not installed (looked for " + dllFile + ")");
            return Native.load(dllFile.getAbsolutePath(), VJoyDll.class);
        }

        @Override
        public void write(Sticks s) {
            for (int i = 0; i < AXES; i++) if (hasAxis[i]) dll.SetAxis(toVJoy(s.axes()[i]), ID, 0x30 + i);
            for (int b = 0; b < buttons; b++) dll.SetBtn(s.buttons() >> b & 1, ID, (byte) (b + 1));
        }

        @Override
        public void close() {
            dll.RelinquishVJD(ID);
        }
    }

    /** -32768..32767 to vJoy's 1..32768. */
    static int toVJoy(short v) {
        return ((v + 32768) >> 1) + 1;
    }

    // ---- program ----

    private static volatile boolean running = true;

    public static void main(String[] args) throws Exception {
        Output out;
        try {
            out = new VJoyOutput();
        } catch (IllegalStateException | UnsatisfiedLinkError e) {
            System.out.println("Can't start: " + e.getMessage());
            System.out.println("Setup steps are in LAGGY-STICKS.md.");
            System.exit(1);
            return;
        }
        SDL_SetHint("SDL_JOYSTICK_ALLOW_BACKGROUND_EVENTS", "1");   // the game has the focus, not this window
        if (SDL_Init(SDL_INIT_EVERYTHING) != 0) {
            System.out.println("Can't read joysticks: " + SDL_GetError());
            out.close();
            System.exit(1);
            return;
        }
        Pace.init(false);                                             // loads the 1 ms Windows timer
        Lag lag = new Lag(out, new Random());
        lag.use(args.length > 0 ? parse(args[0], PRESETS[2]) : PRESETS[2]);
        help();
        Thread keys = new Thread(() -> readCommands(lag), "commands");
        keys.setDaemon(true);
        keys.start();

        SDL_Joystick radio = null;
        long lastStatus = 0;
        while (running) {
            SDL_JoystickUpdate();
            if (radio != null && !SDL_JoystickGetAttached(radio)) {
                System.out.println("\nRadio unplugged.");
                SDL_JoystickClose(radio);
                radio = null;
            }
            if (radio == null) radio = openRadio();
            if (radio != null) lag.offer(read(radio));
            long now = System.nanoTime();
            if (now - lastStatus > 1_000_000_000L) {
                lastStatus = now;
                Preset p = lag.preset();
                System.out.printf(Locale.ROOT, "\r[%s] %s: +%d ms, jitter 0-%d ms, hiccups %d   ",
                        radio == null ? "NO RADIO" : "radio ok", p.name(), p.delayMs(), p.jitterMs(), lag.hiccups());
                System.out.flush();
            }
            Thread.sleep(radio == null ? 200 : 4);
        }
        lag.close();
        out.close();
        SDL_Quit();
        System.exit(0);
    }

    /** The first joystick that is not vJoy itself (reading our own output would be a loop). */
    static SDL_Joystick openRadio() {
        for (int i = 0; i < SDL_NumJoysticks(); i++) {
            String name = SDL_JoystickNameForIndex(i);
            if (isVirtual(name)) continue;
            SDL_Joystick j = SDL_JoystickOpen(i);
            if (j != null) {
                System.out.println("\nUsing: " + name);
                return j;
            }
        }
        return null;
    }

    static boolean isVirtual(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).contains("vjoy");
    }

    private static Sticks read(SDL_Joystick j) {
        short[] a = new short[AXES];
        int n = Math.min(AXES, SDL_JoystickNumAxes(j));
        for (int i = 0; i < n; i++) a[i] = SDL_JoystickGetAxis(j, i);
        int buttons = 0;
        int nb = Math.min(MAX_BUTTONS, SDL_JoystickNumButtons(j));
        for (int i = 0; i < nb; i++) if (SDL_JoystickGetButton(j, i) != 0) buttons |= 1 << i;
        return new Sticks(a, buttons);
    }

    private static void help() {
        System.out.println();
        for (Preset p : PRESETS) System.out.printf(Locale.ROOT, "  %s  %-42s +%d ms%n", p.key(), p.name(), p.delayMs());
        System.out.println("  or type any delay in ms, for example 120 (steady, no hiccups).  q quits.  Press Enter after each.\n");
    }

    /** "0".."4" is a preset, 5..2000 is a plain delay in ms; anything else gives {@code fallback}. */
    static Preset parse(String text, Preset fallback) {
        String t = text.trim();
        for (Preset p : PRESETS) if (p.key().equals(t)) return p;
        try {
            int ms = Integer.parseInt(t);
            if (ms >= 5 && ms <= 2000) return new Preset(t, "custom", ms, 0, 0, 0, 0, 0);
        } catch (NumberFormatException ignored) {
            // not a number
        }
        return fallback;
    }

    private static void readCommands(Lag lag) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in))) {
            for (String l; (l = in.readLine()) != null; ) {
                if (l.trim().equalsIgnoreCase("q")) {
                    running = false;
                    return;
                }
                Preset p = parse(l, null);
                if (p == null) help();
                else lag.use(p);
            }
        } catch (java.io.IOException ignored) {
            // console closed
        }
    }

    private LaggySticks() {
    }
}
