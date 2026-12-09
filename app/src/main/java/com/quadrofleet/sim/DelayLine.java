package com.quadrofleet.sim;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.locks.LockSupport;

/**
 * Runs actions after a delay, strictly in the order they were submitted: an action never runs before
 * one submitted earlier, even if its own delay is shorter. One thread per line. This models a cellular
 * bearer, where delay varies but packets do not overtake each other. (A shared scheduled executor cannot
 * guarantee this: actions due at the same moment can fire in either order.)
 */
final class DelayLine implements AutoCloseable {

    private record Item(long releaseNs, Runnable action) {
    }

    private final LinkedBlockingQueue<Item> queue = new LinkedBlockingQueue<>();
    private final Thread thread;
    private volatile boolean running = true;
    private long lastReleaseNs;   // guarded by this

    DelayLine(String name) {
        thread = new Thread(this::loop, name);
        thread.setDaemon(true);
        thread.start();
    }

    /** Runs {@code action} after {@code delayNs}, but never before anything submitted earlier. */
    void submit(long delayNs, Runnable action) {
        submit(delayNs, action, System.nanoTime());
    }

    /**
     * Like {@link #submit(long, Runnable)}, and also not before {@code notBeforeNs} (a System.nanoTime
     * value). A tower handoff uses this to hold everything back, then release it as a burst.
     */
    synchronized void submit(long delayNs, Runnable action, long notBeforeNs) {
        long release = Math.max(System.nanoTime() + Math.max(0, delayNs), lastReleaseNs);
        if (notBeforeNs - release > 0) release = notBeforeNs;
        lastReleaseNs = release;
        queue.add(new Item(release, action));
    }

    private void loop() {
        try {
            while (running) {
                Item item = queue.take();
                long wait;
                while ((wait = item.releaseNs() - System.nanoTime()) > 0) {
                    LockSupport.parkNanos(wait);
                    if (!running) return;
                }
                try {
                    item.action().run();
                } catch (RuntimeException ignored) {
                    // one bad packet must not stop the line
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        running = false;
        thread.interrupt();
    }
}
