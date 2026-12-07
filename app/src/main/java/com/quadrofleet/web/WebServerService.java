package com.quadrofleet.web;

import com.quadrofleet.ConfigLoader;
import org.eclipse.jetty.server.Server;

public class WebServerService {

    private final Server SERVER;

    private final Thread THREAD;

    private volatile boolean started = false;

    public WebServerService() {
        // Fail-safe: if server.port is missing/invalid, default to 8080.
        int port = ConfigLoader.getInstance().getIntClamped("server.port", 8080, 1, 65535);
        SERVER = new Server(port);
        THREAD = new Thread(this::jettyInitialization, "quadrofleet-jetty");
        THREAD.setDaemon(true);
    }

    public void start() {
        if (started) return;
        started = true;
        THREAD.start();
    }

    /**
     * Stop Jetty and unblock the join() in the server thread.
     */
    public void stop() {
        started = false;
        try {
            if (SERVER.isRunning() || SERVER.isStarting()) {
                SERVER.stop();
            }
        } catch (Exception ignored) {
            // Best-effort shutdown; we don't want teardown to crash the app.
        }

        try {
            THREAD.interrupt();
            THREAD.join(1500);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void jettyInitialization() {
        SERVER.setHandler(new MainHandler());
        try {
            SERVER.start();
            SERVER.join();
        } catch (Exception e) {
            // Don't crash the whole station if the web UI fails to bind.
            // The rest of the application (video + control) should still run.
            System.err.println("Jetty failed to start: " + e.getMessage());
        }
    }

}
