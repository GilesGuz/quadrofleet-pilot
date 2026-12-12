package com.quadrofleet.helper;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How good the cellular link is right now, as 0-4 bars, from two things:
 * <ul>
 *   <li>the modem's own figures (RSRP, SINR) from the AT+QENG="servingcell" line the camera sends every
 *       0.5 s, and</li>
 *   <li>how the link is actually behaving: the longest gap in telemetry (sent every 50 ms) and in video over
 *       the last few seconds. This catches handoffs and congestion even when the modem reports a strong
 *       signal, and is what the pilot feels.</li>
 * </ul>
 * The gauge shows the worse of the two.
 */
public final class LinkQuality {

    private static final long WINDOW_NS = 3_000_000_000L;
    private static final long MODEM_STALE_NS = 3_000_000_000L;
    // "servingcell",<state>,"LTE",<is_tdd>,<mcc>,<mnc>,<cellid>,<pcid>,<earfcn>,<band>,<ul_bw>,<dl_bw>,<tac>,<rsrp>,<rsrq>,<rssi>,<sinr>
    private static final Pattern QENG_LTE = Pattern.compile(
            "\\+QENG:\\s*\"servingcell\",\"([A-Z]+)\",\"LTE\",(?:\"[^\"]*\"|[^,]*),(?:[^,]*,){9}(-?\\d+),(-?\\d+),(-?\\d+),(-?\\d+)");
    private static final Pattern QENG_STATE = Pattern.compile("\\+QENG:\\s*\"servingcell\",\"([A-Z]+)\"");

    private static final Object LOCK = new Object();
    private static final ArrayDeque<Long> telemetry = new ArrayDeque<>();
    private static final ArrayDeque<Long> video = new ArrayDeque<>();
    private static long firstTelemetryNs, firstVideoNs;
    private static volatile Integer rsrp, rsrq, sinr;    // null = unknown
    private static volatile String modemState;          // NOCONN / CONNECT / SEARCH / LIMSRV ...
    private static volatile long modemNs;

    private LinkQuality() {
    }

    public static void markTelemetry() {
        long now = System.nanoTime();
        synchronized (LOCK) {
            if (firstTelemetryNs == 0) firstTelemetryNs = now;
            add(telemetry, now);
        }
    }

    public static void markVideo() {
        long now = System.nanoTime();
        synchronized (LOCK) {
            if (firstVideoNs == 0) firstVideoNs = now;
            add(video, now);
        }
    }

    private static void add(ArrayDeque<Long> q, long now) {
        q.addLast(now);
        while (!q.isEmpty() && now - q.peekFirst() > WINDOW_NS + 2_000_000_000L) q.pollFirst();
    }

    /** Parses the modem's serving-cell line (Quectel AT+QENG format); other text is ignored. */
    public static void modemLine(String text) {
        if (text == null || !text.contains("+QENG")) return;
        Matcher m = QENG_LTE.matcher(text);
        Matcher s = QENG_STATE.matcher(text);
        modemState = s.find() ? s.group(1) : "?";
        if (m.find()) {
            rsrp = Integer.parseInt(m.group(2));
            rsrq = Integer.parseInt(m.group(3));
            int raw = Integer.parseInt(m.group(5));
            // Some Quectel modems report SINR in dB, others as 0..250 with dB = value / 5 - 20. Above 40 can't
            // be dB, so treat it as the scaled form. (Confirm against a real line from the camera.)
            sinr = raw > 40 ? raw / 5 - 20 : raw;
        } else {
            rsrp = rsrq = sinr = null;                    // SEARCH, LIMSRV, or a format we don't read
        }
        modemNs = System.nanoTime();
    }

    public static void reset() {
        synchronized (LOCK) {
            telemetry.clear();
            video.clear();
            firstTelemetryNs = firstVideoNs = 0;
        }
        rsrp = rsrq = sinr = null;
        modemState = null;
        modemNs = 0;
    }

    /** Longest gap (ms) between arrivals in the last few seconds, counting the gap up to now; -1 = no data. */
    static long worstGapMs(ArrayDeque<Long> q, long first, long now) {
        if (first == 0) return -1;
        long worst = 0, prev = -1;
        for (Long t : q) {
            if (now - t > WINDOW_NS) {
                prev = t;
                continue;
            }
            if (prev >= 0) worst = Math.max(worst, t - prev);
            prev = t;
        }
        if (prev >= 0) worst = Math.max(worst, now - prev);
        return worst / 1_000_000;
    }

    /** What the gauge shows. */
    public record Reading(int bars, String label, String colour, String detail, boolean linkLost) {
    }

    public static Reading read() {
        long now = System.nanoTime();
        long tlmGap, vidGap;
        synchronized (LOCK) {
            tlmGap = worstGapMs(telemetry, firstTelemetryNs, now);
            vidGap = worstGapMs(video, firstVideoNs, now);
        }
        // link behaviour: telemetry is sent every 50 ms; video every ~33 ms
        int link = 4;
        if (tlmGap >= 0) link = Math.min(link, gapBars(tlmGap, 150, 300, 600, 1500));
        if (vidGap >= 0) link = Math.min(link, gapBars(vidGap, 200, 400, 800, 1500));
        long tlmNowMs, sinceTlm;
        synchronized (LOCK) {
            sinceTlm = telemetry.isEmpty() ? -1 : (now - telemetry.peekLast()) / 1_000_000L;
        }
        tlmNowMs = sinceTlm;
        boolean lost = tlmNowMs > 1500;                  // lost NOW (not just a gap in the last 3 s)
        boolean recovering = !lost && tlmGap > 1500;

        // the modem's view
        int radio = 4;
        boolean modemFresh = modemNs != 0 && now - modemNs < MODEM_STALE_NS;
        String radioText;
        if (!modemFresh) {
            radioText = modemNs == 0 ? "modem: no report" : "modem: report old";
        } else if (rsrp == null) {
            radio = 0;
            radioText = "modem: " + (modemState == null ? "?" : modemState.equals("SEARCH") ? "NO SERVICE" : modemState);
        } else {
            radio = Math.min(level(rsrp, -90, -100, -110, -120), level(sinr, 13, 5, 0, -3));
            radioText = String.format(Locale.US, "LTE %d dBm  SINR %d", rsrp, sinr);
        }

        // Video alone says nothing about telemetry or the control path: no bars until telemetry arrives.
        int bars = tlmGap < 0 ? -1 : Math.min(link, radio);
        String linkText = tlmGap < 0 ? "" : String.format(Locale.US, "  gap %d ms", Math.max(tlmGap, Math.max(vidGap, 0)));
        String detail = radioText + linkText;
        return switch (bars) {
            case -1 -> new Reading(0, "SIGNAL ?", "#AAAAAA", tlmGap < 0 && vidGap >= 0 ? "video only, no telemetry yet"
                    : "no link data yet", false);
            case 4 -> new Reading(4, "SIGNAL GOOD", "#44FF44", detail, false);
            case 3 -> new Reading(3, "SIGNAL OK", "#A8F040", detail, false);
            case 2 -> new Reading(2, "SIGNAL FAIR", "#FFD700", detail, false);
            case 1 -> new Reading(1, "SIGNAL POOR", "#FF8C00", detail, false);
            default -> new Reading(0, lost ? "LINK LOST" : recovering ? "LINK BACK (was lost)" : "SIGNAL BAD",
                    lost ? "#FF3030" : "#FF8C00", detail, lost);
        };
    }

    private static int gapBars(long gapMs, long b4, long b3, long b2, long b1) {
        if (gapMs < b4) return 4;
        if (gapMs < b3) return 3;
        if (gapMs < b2) return 2;
        if (gapMs < b1) return 1;
        return 0;
    }

    private static int level(int v, int b4, int b3, int b2, int b1) {
        if (v >= b4) return 4;
        if (v >= b3) return 3;
        if (v >= b2) return 2;
        if (v >= b1) return 1;
        return 0;
    }
}
