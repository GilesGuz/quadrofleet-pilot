package com.quadrofleet.sim;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Signal-quality profiles for a cellular link in the countryside, and a "tour" that cycles through them.
 * A profile sets the delay, jitter and loss (ramping delay and jitter over a few seconds, as signal fades
 * rather than switches) and fires tower handoffs at random intervals.
 *
 * <p>A clean handoff freezes the link: nothing is lost, everything arrives late in a burst. In weak
 * signal some handoffs fail: the phone loses the cell and has to find one again, and everything sent
 * meanwhile is lost. The numbers are estimates for rural LTE, not measurements.
 */
final class SignalConditions implements AutoCloseable {

    /**
     * @param delayMs  one-way delay          @param jitterMs extra random delay 0..jitterMs (in order)
     * @param lossPct  random loss, percent   @param hoEveryS handoff interval range, seconds
     * @param holdMs   clean handoff freeze range, ms
     * @param failPct  chance a handoff fails @param failMs   link lost range for a failed handoff, ms
     */
    record Level(String name, String label, int delayMs, int jitterMs, double lossPct,
                 int hoMinS, int hoMaxS, int holdMinMs, int holdMaxMs,
                 int failPct, int failMinMs, int failMaxMs) {
    }

    static final Level GOOD = new Level("good", "good (near a tower or town)",
            30, 10, 0, 60, 120, 40, 80, 0, 0, 0);
    static final Level OK = new Level("ok", "ok (2-3 bars)",
            45, 20, 0, 40, 90, 50, 120, 0, 0, 0);
    static final Level MEH = new Level("meh", "mediocre (1-2 bars, between towns)",
            70, 40, 0, 25, 60, 80, 200, 10, 500, 1000);
    static final Level BAD = new Level("bad", "bad (fringe: tree line, valley, far from towers)",
            110, 70, 0.1, 12, 35, 150, 400, 30, 600, 1400);
    static final Level DEAD = new Level("dead", "dead zone (no service)",
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

    static final List<Level> LEVELS = List.of(GOOD, OK, MEH, BAD, DEAD);
    /** good, ok, mediocre, bad, then back up, repeating. The dead zone is left out: it ends in a failsafe. */
    private static final List<Level> TOUR = List.of(GOOD, OK, MEH, BAD, MEH, OK);
    private static final long RAMP_NS = 3_000_000_000L;
    private static final long TICK_MS = 100;

    private final LinkImpairment link;
    private final Consumer<String> say;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sim-signal");
        t.setDaemon(true);
        return t;
    });

    // all guarded by this
    private Level level;                // null: profiles off (clean link or manual d/l/j)
    private boolean touring;
    private int tourIndex;
    private long segmentNs;
    private long segmentStartNs;
    private long rampStartNs;
    private int fromDelay, fromJitter;
    private long nextHandoffNs;

    SignalConditions(LinkImpairment link, Consumer<String> say) {
        this.link = link;
        this.say = say;
        timer.scheduleAtFixedRate(this::tick, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS);
    }

    static Level find(String name) {
        if (name.equals("mediocre") || name.equals("med")) return MEH;
        if (name.equals("none") || name.equals("nosignal")) return DEAD;
        for (Level l : LEVELS) {
            if (l.name().equals(name)) return l;
        }
        return null;
    }

    synchronized String set(Level l) {
        touring = false;
        enter(l);
        return "signal " + l.label() + describe(l);
    }

    synchronized String tour(double segmentSeconds) {
        touring = true;
        tourIndex = 0;
        segmentNs = Math.max(5, Math.round(segmentSeconds)) * 1_000_000_000L;
        enter(TOUR.get(0));
        return String.format(Locale.ROOT, "signal tour, %d s each: good > ok > mediocre > bad > mediocre > ok > repeat "
                + "(\"tour off\" stays on the current level, \"sig off\" for a clean link)", segmentNs / 1_000_000_000L);
    }

    synchronized String stopTour() {
        if (!touring) return "no tour running";
        touring = false;
        return "tour stopped; staying on " + level.name();
    }

    /** Back to a clean link: no delay, jitter, loss or handoffs. */
    synchronized String off() {
        boolean wasDead = level == DEAD;
        level = null;
        touring = false;
        link.setDelayMs(0);
        link.setJitterMs(0);
        link.setLossPercent(0);
        if (wasDead) link.clearBlackouts();
        return "signal profiles off: clean link (d 0, j 0, l 0, no handoffs)";
    }

    /** Called when the user sets d/l/j by hand: profiles stop changing them. */
    synchronized String manual() {
        if (level == null) return "";
        boolean wasDead = level == DEAD;
        level = null;
        touring = false;
        if (wasDead) link.clearBlackouts();
        return " (signal profile off)";
    }

    /** Manual handoff now; {@code holdMs} < 0 picks a duration for the current level. */
    synchronized String handoff(boolean fail, long holdMs) {
        Level l = level != null && level != DEAD ? level : MEH;
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        if (fail) {
            long ms = holdMs >= 0 ? holdMs : rnd.nextInt(Math.max(l.failMinMs(), 500), Math.max(l.failMaxMs(), 1000) + 1);
            link.blackout(ms, LinkImpairment.Channel.values());
            return String.format(Locale.ROOT, "handoff FAILED: link lost %.1f s, packets dropped", ms / 1000.0);
        }
        long ms = holdMs >= 0 ? holdMs : rnd.nextInt(l.holdMinMs(), l.holdMaxMs() + 1);
        link.freeze(ms);
        return "handoff: link frozen " + ms + " ms, nothing lost, then a burst";
    }

    /** Current level name ("good" ... "dead"), or null for a clean link. */
    synchronized String levelName() {
        return level == null ? null : level.name();
    }

    synchronized String status() {
        if (level == null) return null;
        StringBuilder b = new StringBuilder("SIG ").append(level.name());
        if (touring) {
            long left = (segmentNs - (System.nanoTime() - segmentStartNs)) / 1_000_000_000L;
            Level next = TOUR.get((tourIndex + 1) % TOUR.size());
            b.append('>').append(next.name()).append(' ').append(Math.max(0, left)).append('s');
        }
        return b.toString();
    }

    private static String describe(Level l) {
        if (l == DEAD) return ": no link at all (failsafe after 1.5 s). \"sig ok\" or \"sig off\" to come back";
        return String.format(Locale.ROOT, ": delay %d ms each way, jitter 0..%d, loss %s%%, handoff every %d-%d s%s",
                l.delayMs(), l.jitterMs(), fmtLoss(l.lossPct()), l.hoMinS(), l.hoMaxS(),
                l.failPct() > 0 ? " (" + l.failPct() + "% fail)" : "");
    }

    static String fmtLoss(double pct) {
        return pct == Math.rint(pct) ? String.valueOf((long) pct) : String.format(Locale.ROOT, "%.1f", pct);
    }

    private void enter(Level l) {
        Level previous = level;
        level = l;
        long now = System.nanoTime();
        segmentStartNs = now;
        rampStartNs = now;
        fromDelay = link.delayMs();
        fromJitter = link.jitterMs();
        link.setLossPercent(l.lossPct());
        link.setReorder(false);
        if (l == DEAD) {
            link.blackout(TICK_MS * 3, LinkImpairment.Channel.values());
        } else if (previous == DEAD) {
            link.clearBlackouts();
        }
        if (l != DEAD) {
            long next = now + randomIntervalNs(l);
            if (nextHandoffNs == 0 || next - nextHandoffNs < 0 || nextHandoffNs - now < 0) nextHandoffNs = next;
        }
    }

    private static long randomIntervalNs(Level l) {
        return ThreadLocalRandom.current().nextLong(l.hoMinS() * 1000L, l.hoMaxS() * 1000L + 1) * 1_000_000L;
    }

    private void tick() {
        String msg = null;
        try {
            synchronized (this) {
                if (level == null) return;
                long now = System.nanoTime();
                if (touring && now - segmentStartNs >= segmentNs) {
                    Level from = level;
                    tourIndex = (tourIndex + 1) % TOUR.size();
                    enter(TOUR.get(tourIndex));
                    msg = "signal " + from.name() + " -> " + level.label();
                }
                if (level == DEAD) {
                    link.blackout(TICK_MS * 3, LinkImpairment.Channel.values());
                    return;
                }
                double f = Math.min(1.0, (now - rampStartNs) / (double) RAMP_NS);
                link.setDelayMs((int) Math.round(fromDelay + (level.delayMs() - fromDelay) * f));
                link.setJitterMs((int) Math.round(fromJitter + (level.jitterMs() - fromJitter) * f));
                if (now - nextHandoffNs >= 0) {
                    nextHandoffNs = now + randomIntervalNs(level);
                    boolean fail = level.failPct() > 0 && ThreadLocalRandom.current().nextInt(100) < level.failPct();
                    String h = handoff(fail, -1);
                    msg = msg == null ? h : msg + "\n" + h;
                }
            }
        } catch (Throwable t) {
            msg = "[signal] " + t;
        }
        if (msg != null) say.accept(msg);
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
