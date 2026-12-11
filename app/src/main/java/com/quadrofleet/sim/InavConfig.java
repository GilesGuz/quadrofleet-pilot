package com.quadrofleet.sim;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a real quad's INAV {@code diff all} into CLI lines for INAV SITL in this simulator.
 *
 * <p>Everything that decides how the quad behaves is kept exactly as in the diff: modes (aux), logic
 * conditions, failsafe, navigation, rates, PIDs, filters, mixer, motor direction, battery profile. Only two
 * kinds of line change:
 * <ul>
 *   <li>Sensor chips and the motor protocol: SITL has no chips; the simulator feeds gyro, accelerometer,
 *       attitude, baro and GPS through INAV's simulator interface. A sensor set to NONE stays NONE. A compass
 *       is not simulated yet (with one, INAV reports it unhealthy).</li>
 *   <li>Serial ports: SITL's UARTs are TCP sockets, and the simulator needs two of them.
 *       UART1 MSP (tcp 5760, INAV Configurator), UART2 MSP (tcp 5761, simulator: sensors in, motors out),
 *       UART3 serial RX CRSF (tcp 5762: the drone bridge's frames in, as on the SSC30KQ's UART),
 *       UART4 GPS (tcp 5763, unused: GPS data comes over MSP). The receiver stays serial CRSF with
 *       telemetry on, as on the real board.</li>
 * </ul>
 * Lines in {@code my-extra-settings.txt} next to the diff are added after it.
 */
final class InavConfig {

    private static final Pattern VERSION = Pattern.compile("#\\s*INAV/(\\S+)\\s+(\\S+)");
    private static final Pattern SKIP_SETTING = Pattern.compile(
            "(acc_hardware|baro_hardware|rangefinder_hardware|opflow_hardware|motor_pwm_protocol|motor_pwm_rate|"
                    + "gyro_zero_[xyz])", Pattern.CASE_INSENSITIVE);
    private static final List<String> SKIP_COMMANDS = List.of("save", "exit", "serial", "resource",
            "timer_output_mode", "led", "color", "mode_color", "osd_layout", "status", "version", "diff", "dump", "get");
    static final List<String> PORTS = List.of(
            "serial 0 1 115200 115200 0 115200",
            "serial 1 1 115200 115200 0 115200",
            "serial 2 64 115200 115200 0 115200",
            "serial 3 2 115200 115200 0 115200",
            "set receiver_type = SERIAL",
            "set serialrx_provider = CRSF",
            "feature TELEMETRY");

    private InavConfig() {
    }

    /** CLI lines to apply, ending in "save". Reports what it changed through {@code say}. */
    static List<String> fromDiff(Path diff, Consumer<String> say) throws IOException {
        List<String> out = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        List<String> serials = new ArrayList<>();
        String version = null;
        for (String raw : Files.readAllLines(diff, StandardCharsets.UTF_8)) {
            String line = raw.strip();
            Matcher m = VERSION.matcher(line);
            if (version == null && m.find()) version = m.group(2) + " (" + m.group(1) + ")";
            if (line.isEmpty() || line.startsWith("#") || line.toLowerCase(Locale.ROOT).startsWith("entering cli")) continue;
            String[] w = line.split("\\s+");
            String cmd = w[0].toLowerCase(Locale.ROOT);
            if (cmd.equals("serial")) {
                serials.add(line);
                continue;
            }
            if (SKIP_COMMANDS.contains(cmd)) continue;
            if (cmd.equals("batch") && w.length > 1 && w[1].equalsIgnoreCase("end")) continue;
            if (cmd.equals("set") && w.length > 3) {
                String name = w[1].toLowerCase(Locale.ROOT);
                if (name.matches("(mag|baro|rangefinder|opflow)_hardware") && w[3].equalsIgnoreCase("NONE")) {
                    out.add(line);              // a sensor the quad does not have stays off
                    continue;
                }
                if (name.equals("mag_hardware")) {
                    changed.add(line);
                    out.add("set mag_hardware = FAKE");
                    continue;
                }
                if (SKIP_SETTING.matcher(name).matches()) {
                    changed.add(line);
                    continue;
                }
            }
            out.add(line);
        }
        out.addAll(PORTS);
        Path extra = diff.toAbsolutePath().getParent().resolve("my-extra-settings.txt");
        int extraCount = 0;
        if (Files.exists(extra)) {
            for (String l : Files.readAllLines(extra, StandardCharsets.UTF_8)) {
                l = l.strip();
                if (l.isEmpty() || l.startsWith("#")) continue;
                out.add(l);
                extraCount++;
            }
        }
        out.add("batch end");
        out.add("save");

        if (version == null) {
            say.accept("INAV: " + diff.getFileName() + " has no INAV version line; is it an INAV 'diff all'?");
        } else {
            say.accept("INAV: diff of INAV " + version + (version.startsWith("8.") ? ""
                    : " (tested with INAV 8.0.0 SITL: use the SITL of the quad's version)"));
        }
        StringBuilder sb = new StringBuilder();
        for (String c : changed) sb.append(sb.length() == 0 ? "" : ", ").append(c.split("\\s+")[1]);
        say.accept("INAV: config = the diff as is, except sensor chips/motor protocol (" + sb
                + ") and serial ports (the quad has: " + String.join("; ", serials) + ")"
                + (extraCount > 0 ? "; plus " + extraCount + " lines from my-extra-settings.txt" : ""));
        return out;
    }
}
