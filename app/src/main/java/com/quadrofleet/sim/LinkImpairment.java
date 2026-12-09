package com.quadrofleet.sim;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Simulated cellular impairments: timed blackouts (link lost, packets dropped), freezes (a clean tower
 * handoff: packets are held, then delivered together), random loss, a fixed one-way delay
 * and random extra delay (jitter). Jitter keeps packets in order, as a cellular bearer does; the
 * optional reorder mode lets packets overtake each other as a worst case. Loss and jitter apply to
 * outbound video and telemetry; the fixed
 * delay also holds back inbound control (see ControlReceiver), so the round trip is twice the delay.
 * Blackouts can also drop inbound control.
 */
final class LinkImpairment implements AutoCloseable {

    enum Channel { VIDEO, TELEMETRY, CONTROL }

    private final Map<Channel, AtomicLong> blackoutUntilMs = new EnumMap<>(Channel.class);
    private final Map<Channel, AtomicLong> sent = new EnumMap<>(Channel.class);
    private final Map<Channel, AtomicLong> dropped = new EnumMap<>(Channel.class);
    // In-order delivery (normal): one FIFO delay line per outbound channel.
    private final Map<Channel, DelayLine> lines = new EnumMap<>(Channel.class);
    // Reorder mode: each packet is scheduled independently and may overtake others.
    private final ScheduledExecutorService shuffler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sim-reorder");
        t.setDaemon(true);
        return t;
    });

    private volatile double lossPercent = 0;
    private volatile long freezeUntilNs = System.nanoTime();
    private volatile int jitterMs = 0;
    private volatile boolean reorder = false;
    private volatile int delayMs = 0;

    LinkImpairment() {
        for (Channel c : Channel.values()) {
            blackoutUntilMs.put(c, new AtomicLong());
            sent.put(c, new AtomicLong());
            dropped.put(c, new AtomicLong());
        }
        lines.put(Channel.VIDEO, new DelayLine("sim-delay-video"));
        lines.put(Channel.TELEMETRY, new DelayLine("sim-delay-telemetry"));
    }

    void blackout(long durationMs, Channel... channels) {
        long until = System.currentTimeMillis() + durationMs;
        for (Channel c : channels) {
            blackoutUntilMs.get(c).set(until);
        }
    }

    /** Ends every blackout now (leaving a dead zone). */
    void clearBlackouts() {
        blackoutUntilMs.values().forEach(a -> a.set(0));
    }

    /**
     * Clean tower handoff: nothing is lost, but every packet in both directions is held until the freeze
     * ends and then delivered in a burst, in order (LTE forwards buffered data to the new cell).
     */
    void freeze(long durationMs) {
        long until = System.nanoTime() + durationMs * 1_000_000L;
        if (until - freezeUntilNs > 0) freezeUntilNs = until;
    }

    /** System.nanoTime() before which nothing is delivered. */
    long freezeUntilNs() {
        return freezeUntilNs;
    }

    long freezeRemainingMs() {
        return Math.max(0, (freezeUntilNs - System.nanoTime()) / 1_000_000L);
    }

    boolean isBlackedOut(Channel c) {
        return System.currentTimeMillis() < blackoutUntilMs.get(c).get();
    }

    long blackoutRemainingMs(Channel c) {
        return Math.max(0, blackoutUntilMs.get(c).get() - System.currentTimeMillis());
    }

    void setLossPercent(double pct) {
        lossPercent = Math.max(0, Math.min(100, pct));
    }

    void setJitterMs(int ms) {
        jitterMs = Math.max(0, Math.min(5000, ms));
    }

    /** true: each packet gets its own random delay and may overtake others; false: order is preserved. */
    void setReorder(boolean on) {
        reorder = on;
    }

    boolean reorder() {
        return reorder;
    }

    void setDelayMs(int ms) {
        delayMs = Math.max(0, Math.min(5000, ms));
    }

    int delayMs() {
        return delayMs;
    }

    double lossPercent() {
        return lossPercent;
    }

    int jitterMs() {
        return jitterMs;
    }

    long sent(Channel c) {
        return sent.get(c).get();
    }

    long dropped(Channel c) {
        return dropped.get(c).get();
    }

    /** Counts an inbound packet that was dropped (control blackout). */
    void countDrop(Channel c) {
        dropped.get(c).incrementAndGet();
    }

    /**
     * Sends one datagram through the impairment model. Blackout and loss drop it; it is then held for the
     * fixed delay plus a random 0..jitterMs. Normally a packet is never released before the one sent ahead
     * of it (in-order delivery, like a cellular bearer); in reorder mode it can be.
     */
    void send(Channel c, DatagramSocket socket, byte[] data, int length, InetSocketAddress dest) {
        if (isBlackedOut(c)) {
            dropped.get(c).incrementAndGet();
            return;
        }
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double loss = lossPercent;
        if (loss > 0 && rnd.nextDouble() * 100 < loss) {
            dropped.get(c).incrementAndGet();
            return;
        }
        int jitter = jitterMs;
        int delay = delayMs;
        long freezeUntil = freezeUntilNs;
        long now = System.nanoTime();
        if (jitter <= 0 && delay <= 0 && freezeUntil - now <= 0) {
            transmit(c, socket, data, length, dest);
            return;
        }
        byte[] copy = java.util.Arrays.copyOf(data, length);
        long delayNs = (delay + (jitter > 0 ? rnd.nextInt(jitter + 1) : 0)) * 1_000_000L;
        Runnable sendIt = () -> transmit(c, socket, copy, copy.length, dest);
        DelayLine line = lines.get(c);
        if (reorder || line == null) {
            shuffler.schedule(sendIt, Math.max(delayNs, freezeUntil - now), TimeUnit.NANOSECONDS);
        } else {
            line.submit(delayNs, sendIt, freezeUntil);
        }
    }

    private void transmit(Channel c, DatagramSocket socket, byte[] data, int length, InetSocketAddress dest) {
        try {
            socket.send(new DatagramPacket(data, length, dest));
            sent.get(c).incrementAndGet();
        } catch (Exception e) {
            dropped.get(c).incrementAndGet();
        }
    }

    @Override
    public void close() {
        shuffler.shutdownNow();
        lines.values().forEach(DelayLine::close);
    }
}
