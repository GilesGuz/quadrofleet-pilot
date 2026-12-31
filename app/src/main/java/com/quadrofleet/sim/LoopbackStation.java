package com.quadrofleet.sim;

import com.quadrofleet.App;
import com.quadrofleet.ConfigLoader;

/**
 * Starts the unmodified QuadroFleet station for single-PC testing against the simulator.
 *
 * <p>On one PC the station binds UDP 2223 to receive telemetry and also sends control to port 2223,
 * so nothing else can listen for that control traffic. This launcher changes two values in the
 * station's in-memory configuration before the station starts, without touching any file:
 * the default drone IP becomes 127.0.0.1 and the control target port becomes 2225 (override with
 * -Dquadrofleet.sim.controlPort=N). Everything else runs exactly as in {@code gradlew run}.
 *
 * <p>The main class must not extend javafx.application.Application, which lets JavaFX load from
 * the classpath; App.main() then calls launch() for the real App class.
 */
public final class LoopbackStation {

    private LoopbackStation() {
    }

    public static void main(String[] args) {
        String port = System.getProperty("quadrofleet.sim.controlPort", "2225");
        ConfigLoader config = ConfigLoader.getInstance();
        config.setProperty("controller.stream.target.ip", "127.0.0.1");
        config.setProperty("controller.stream.target.port", port);
        System.out.println("[loopback] QuadroFleet station: control -> 127.0.0.1:" + port
                + " (simulator), telemetry <- :" + config.getProperty("telemetry.stream.receiver.port")
                + ", OpenIPC <- :" + config.getProperty("oipc.stream.receiver.port") + ", video <- :10900");
        com.quadrofleet.battery.DroneProfile simulated = new com.quadrofleet.battery.DroneProfile();
        simulated.name = "Simulator";
        simulated.ip = "127.0.0.1";
        simulated.packMah = 650;
        simulated.standbyWatts = 0;             // the simulated current is the whole aircraft's
        com.quadrofleet.battery.BatteryService.useSimulatorProfile(simulated);
        App.main(args);
    }
}
