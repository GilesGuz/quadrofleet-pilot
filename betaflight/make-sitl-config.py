#!/usr/bin/env python3
"""Turn a real quad's Betaflight `diff all` into a config file for Betaflight SITL.

Usage:  python3 make-sitl-config.py [your-diff.txt] > sitl-config.txt
        ./betaflight_SITL --config sitl-config.txt      (applies it, saves eeprom.bin, exits)

Keeps what decides how the quad behaves: modes (aux), failsafe, GPS Rescue, arming, rates, PIDs,
channel map, receiver ranges. Drops what belongs to the real hardware (pins, timers, DMA, receiver
protocol, motor protocol, sensor chips, OSD, VTX, LEDs), then adds sitl-base.txt so the simulator
can reach SITL. Without a diff, it writes SITL defaults plus ARM on AUX1 and ANGLE always on.
Any CLI lines in my-extra-settings.txt (same folder) are added after the diff.
"""
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))

# whole commands that only make sense on the real board
SKIP_COMMANDS = {
    "board_name", "manufacturer_id", "mcu_id", "signature", "resource", "timer", "dma", "serial",
    "save", "exit", "led", "color", "mode_color", "vtxtable", "vtx", "beacon", "beeper", "dshotprog",
    "bl", "msc", "status", "version", "diff", "dump", "get",
}

# settings that select hardware or a protocol SITL does not have
SKIP_SETTINGS = re.compile(
    r"^(serialrx_|rx_spi_|motor_pwm_protocol|motor_pwm_rate|dshot_|use_unsynced_pwm|"
    r"gyro_\d?_?(bustype|spibus|i2cBus|i2c_address|sensor_align|align_)|gyro_to_use|gyro_enabled_bitmask|"
    r"acc_hardware|baro_hardware|baro_bustype|baro_spi|baro_i2c|mag_hardware|mag_bustype|mag_spi|mag_i2c|"
    r"gps_provider|gps_sbas|gps_auto_|gps_ublox_|gps_set_home_point_once_disabled_dummy|"
    r"osd_|vtx_|vcd_|max7456_|displayport_|current_meter|ibata_|vbat_|battery_meter|"
    r"blackbox_device|sdcard_|flash_|ledstrip_|pinio_|box_user_|tlm_|frsky_|hott_|"
    r"rssi_adc|rssi_src|esc_sensor|dyn_idle_min_rpm|rpm_filter|motor_poles|"
    r"acc_calibration|acc_trim_|align_board_|mag_calibration|mag_align|"
    r"name|pilot_name|craft_name)", re.IGNORECASE)

# receiver features: SITL's receiver is the simulator over UDP
SKIP_FEATURES = {"RX_SERIAL", "RX_PPM", "RX_SPI", "RX_MSP", "RX_PARALLEL_PWM", "-RX_UDP",
                 "OSD", "LED_STRIP", "ESC_SENSOR", "TELEMETRY", "SOFTSERIAL", "TRANSPONDER"}


def read(path):
    with open(path, encoding="utf-8", errors="replace") as f:
        return f.read().splitlines()


def main():
    diff = read(sys.argv[1]) if len(sys.argv) > 1 else []
    out = ["# Betaflight SITL config for the QuadroFleet simulator (made by make-sitl-config.py)"]
    version = None
    kept = skipped = 0
    has_aux = False
    for raw in diff:
        line = raw.strip()
        m = re.match(r"#\s*Betaflight\s*/\s*\S+\s*(\(\S+\))?\s*(\S+)", line)
        if m and version is None:
            version = m.group(2)
            out.append(f"# from a diff of Betaflight {version}")
        if not line or line.startswith("#"):
            continue
        words = line.split()
        cmd = words[0].lower()
        if cmd in SKIP_COMMANDS:
            skipped += 1
            continue
        if cmd == "feature" and len(words) > 1 and words[1].upper() in SKIP_FEATURES:
            skipped += 1
            continue
        if cmd == "set" and len(words) > 1 and SKIP_SETTINGS.match(words[1]):
            skipped += 1
            continue
        if cmd == "aux":
            has_aux = True
        out.append(line)
        kept += 1

    extra = os.path.join(HERE, "my-extra-settings.txt")
    extra_lines = read(extra) if os.path.exists(extra) else []
    if any(l.strip().lower().startswith("aux ") for l in extra_lines):
        has_aux = True
    if not has_aux:
        out.append("")
        out.extend(read(os.path.join(HERE, "sitl-default-modes.txt")))
    if extra_lines:
        out.append("")
        out.append("# my-extra-settings.txt")
        out.extend(l for l in extra_lines if l.strip().lower() not in ("save", "exit"))
    out.append("")
    out.extend(read(os.path.join(HERE, "sitl-base.txt")))
    out.append("")
    out.append("save")
    print("\n".join(out))
    if diff:
        print(f"make-sitl-config: kept {kept} lines, skipped {skipped} hardware lines"
              + (f", diff is from Betaflight {version}" if version else ""), file=sys.stderr)
        if not has_aux:
            print("make-sitl-config: the diff has no 'aux' lines, so the default modes were added", file=sys.stderr)


if __name__ == "__main__":
    main()
