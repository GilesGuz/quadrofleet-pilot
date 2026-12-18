import com.quadrofleet.helper.FlightModeDecoder;
import com.quadrofleet.helper.LinkQuality;
import com.quadrofleet.model.FlightConfig;
import com.quadrofleet.model.FlightStatus;
import com.quadrofleet.service.*;
import systems.beep.crossfire.frame.AttitudeFrame;
import java.lang.reflect.*;

/** Replays the audit's C1-C3 / H1-H3 sequences against the real station classes. Fake controller + telemetry. */
public class AuditReplay {
    static int fails = 0;
    static void check(String name, boolean ok, String detail) { System.out.printf("%s  %-62s %s%n", ok ? "PASS" : "FAIL", name, detail); if (!ok) fails++; }
    static void g(String f, Object v) throws Exception { Field x = GamepadService.class.getDeclaredField(f); x.setAccessible(true); x.set(null, v); }
    static void controller(boolean live) throws Exception { g("connectedNow", live); g("polledLive", live); if (live) g("everConnected", true); g("lastPollNs", System.nanoTime()); }
    static void keepAlive() throws Exception { if (GamepadService.controllerConnected()) g("lastPollNs", System.nanoTime()); }
    static FlightConfig fc() { return FlightConfigService.getInstance().getFlightConfig(); }
    static FlightStatus st() { return FlightConfigService.getInstance().getFlightStatus(); }
    static void report(String mode) { FlightModeDecoder.Decoded d = FlightModeDecoder.decode(mode); st().updateFlightMode(d.raw(), d.display(), d.state()); }
    static RescueService R() { return RescueService.getInstance(); }
    static Method cts;
    static FrameSenderService newSender() throws Exception { FrameSenderService s = new FrameSenderService(); cts = FrameSenderService.class.getDeclaredMethod("channelsToSend", long.class); cts.setAccessible(true); return s; }
    /** ARM output: true high, false low, null = nothing sent. */
    static int missing;   // frames that were expected but not sent (reset per case)
    /** ARM (CH5, index 4) decoded on its own: high = above 1500 us. null = no frame sent (counted in missing). */
    static Boolean arm(FrameSenderService s, long start) throws Exception {
        keepAlive(); int[] ch = (int[]) cts.invoke(s, start); if (ch == null) { missing++; return null; } return ch[4] > 1500;
    }
    static void freshSession() { FlightConfigService.getInstance().flush(); R().resetSession(); }
    static void pilot(double arm, double thr) { fc().setChannel5(arm); fc().setThrottle(thr); }
    static void sleep(long ms) throws Exception { Thread.sleep(ms); }

    public static void main(String[] a) throws Exception {
        com.quadrofleet.ConfigLoader.getInstance().setProperty("controller.stream.target.ip", "127.0.0.1");
        com.quadrofleet.ConfigLoader.getInstance().setProperty("controller.stream.target.port", "29999");

        // ---- C1a: automatic hand-back after HOLD on a disarmed aircraft, switch held up
        freshSession(); missing = 0; controller(true); pilot(1, -1); report("ANGL*");
        FrameSenderService s = newSender(); long t0 = System.nanoTime();
        R().requestFromStation(RescueService.Request.HOLD, "test");
        boolean anyHigh = false; long end = System.nanoTime() + 3_000_000_000L;
        while (System.nanoTime() < end) { report("ANGL*"); Boolean v = arm(s, t0); if (Boolean.TRUE.equals(v)) anyHigh = true; sleep(20); }
        check("C1a auto hand-back: ARM stays low with switch held up", !anyHigh && !R().active() && missing == 0, "rescue now " + R().request() + ", missing frames " + missing);
        pilot(-1, -1); report("ANGL*"); Boolean lowTick = arm(s, t0); pilot(1, -1); Boolean afterFlip = arm(s, t0);
        check("C1a pilot flips ARM off->on: ARM goes high", Boolean.FALSE.equals(lowTick) && Boolean.TRUE.equals(afterFlip), "off tick " + lowTick + ", on " + afterFlip);

        // ---- C1b: manual TAKE CONTROL on a disarmed aircraft, switch up
        freshSession(); missing = 0; controller(true); pilot(1, -1); report("ANGL*");
        s = newSender(); t0 = System.nanoTime();
        R().requestFromStation(RescueService.Request.RTH, "test"); arm(s, t0); arm(s, t0);
        String refused = R().takeControl(); anyHigh = false;
        for (int i = 0; i < 20; i++) { report("ANGL*"); if (Boolean.TRUE.equals(arm(s, t0))) anyHigh = true; sleep(20); }
        check("C1b manual TAKE CONTROL: ARM stays low until a flip", refused == null && !anyHigh && missing == 0, "takeControl -> " + refused + ", missing " + missing);

        // ---- C1c: connect with the switch already up, aircraft disarmed
        freshSession(); controller(true); pilot(1, -1); report("ANGL*");
        s = newSender(); t0 = System.nanoTime(); anyHigh = false;
        for (int i = 0; i < 10; i++) { report("ANGL*"); if (Boolean.TRUE.equals(arm(s, t0))) anyHigh = true; sleep(20); }
        check("C1c connect with switch up, disarmed: ARM held low", !anyHigh, "");

        // ---- C1d: reconnect with switch up while the aircraft is flying: ARM must stay high
        freshSession(); missing = 0; controller(true); pilot(1, 0); report("ANGL");
        s = newSender(); t0 = System.nanoTime(); boolean anyLow = false;
        for (int i = 0; i < 10; i++) { report("ANGL"); if (Boolean.FALSE.equals(arm(s, t0))) anyLow = true; sleep(20); }
        check("C1d reconnect while armed, switch up: ARM stays high", !anyLow && missing == 0, "missing " + missing);

        // ---- C2: rescue state must not survive DISCONNECT/CONNECT; no guessing before telemetry
        freshSession(); controller(true); pilot(1, 0); report("ANGL");
        s = newSender(); t0 = System.nanoTime(); arm(s, t0);
        controller(false); fc().setFailsafeValues(); report("ANGL"); arm(s, t0);
        boolean wasRescue = R().active();
        freshSession(); s = newSender(); t0 = System.nanoTime(); boolean sentSomething = false;
        long until = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < until) { if (arm(s, t0) != null) sentSomething = true; sleep(50); }
        check("C2 reconnect, no controller, no telemetry: request cleared, nothing sent", wasRescue && !R().active() && !sentSomething,
                "rescue before " + wasRescue + ", after " + R().request() + ", sent " + sentSomething);
        report("ANGL"); Boolean afterReport = arm(s, t0);
        check("C2 ... then the aircraft reports armed: RTH rescue, ARM high", Boolean.TRUE.equals(afterReport) && R().request() == RescueService.Request.RTH, "rescue " + R().request());

        // ---- C3: controller lost 20 ms after the pilot armed, before the next mode report
        freshSession(); controller(true); pilot(-1, -1); report("ANGL*");
        s = newSender(); t0 = System.nanoTime(); arm(s, t0); arm(s, t0);
        pilot(-1, -1); arm(s, t0); sleep(26); pilot(1, -1); Boolean armedOut = arm(s, t0);
        sleep(20); controller(false); fc().setFailsafeValues();
        Boolean afterLoss = arm(s, t0);
        check("C3 lost 20 ms after arming: station keeps ARM high (RTH)", Boolean.TRUE.equals(armedOut) && Boolean.TRUE.equals(afterLoss)
                && R().active(), "arm out " + armedOut + ", after loss " + afterLoss + ", rescue " + R().request());

        // ---- G1 (GPT review #1): controller lost mid-flight, then re-plugged with ARM in either position.
        //      Roll held at full deflection throughout, so the ARM decode can't lean on the roll channel.
        String[][] g1 = {
            // name, switch at re-plug, mode reports after re-plug ("" = none), expect ARM, expect takeControl allowed
            {"G1a re-plug ARM OFF, fresh ARMED reports", "off", "ANGL", "high", "refused"},
            {"G1b re-plug ARM OFF, no new report", "off", "", "high", "refused"},
            {"G1c re-plug ARM ON, fresh ARMED reports", "on", "ANGL", "high", "allowed"},
            {"G1d re-plug ARM OFF, FC really DISARMED", "off", "ANGL*", "low", "allowed"},
        };
        for (String[] c : g1) {
            freshSession(); controller(true); pilot(1, 0); fc().setRoll(1); report("ANGL");
            s = newSender(); t0 = System.nanoTime(); missing = 0;
            for (int i = 0; i < 5; i++) { report("ANGL"); arm(s, t0); sleep(20); }
            controller(false); fc().setFailsafeValues(); fc().setRoll(1);
            for (int i = 0; i < 10; i++) { if (!c[2].isEmpty()) report(c[2].equals("ANGL*") ? "ANGL*" : "ANGL"); arm(s, t0); sleep(20); }
            boolean rescued = R().active();
            controller(true); pilot(c[1].equals("on") ? 1 : -1, 0); fc().setRoll(1);
            StringBuilder out = new StringBuilder(); boolean ok = true;
            for (int i = 0; i < 15; i++) {
                if (!c[2].isEmpty() && i % 5 == 0) report(c[2]);
                Boolean v = arm(s, t0); out.append(v == null ? "-" : v ? "H" : "L");
                if (v == null || v != c[3].equals("high")) ok = false;
                sleep(20);
            }
            String tc = R().active() ? R().takeControl() : null;
            boolean tcOk = c[4].equals("allowed") ? tc == null : tc != null;
            check(c[0] + ": ARM " + c[3] + ", TAKE CONTROL " + c[4], ok && tcOk && missing == 0 && (rescued || c[2].equals("ANGL*")),
                    "ARM " + out + ", rescue at loss " + rescued + ", takeControl -> " + (tc == null ? "allowed" : "refused"));
        }
        // ---- G1e: deliberate disarm after a re-plug: ARM on -> TAKE CONTROL -> ARM off sends ARM low
        freshSession(); controller(true); pilot(1, 0); report("ANGL");
        s = newSender(); t0 = System.nanoTime(); missing = 0;
        for (int i = 0; i < 5; i++) { report("ANGL"); arm(s, t0); sleep(20); }
        controller(false); fc().setFailsafeValues();
        for (int i = 0; i < 5; i++) { report("ANGL"); arm(s, t0); sleep(20); }
        controller(true); pilot(1, 0);
        for (int i = 0; i < 5; i++) { report("ANGL"); arm(s, t0); sleep(20); }
        String tcE = R().takeControl();
        for (int i = 0; i < 3; i++) { report("ANGL"); arm(s, t0); sleep(20); }
        pilot(-1, 0); Boolean offE = arm(s, t0);
        check("G1e re-plug ON, TAKE CONTROL, then ARM off: ARM low (deliberate disarm)", tcE == null && Boolean.FALSE.equals(offE) && missing == 0, "takeControl -> " + tcE + ", ARM after flip " + offE);
        // ---- G1f: deliberate ARM off during continuous input, controller lost 40 ms later: no rescue re-arm
        freshSession(); controller(true); pilot(1, 0); report("ANGL");
        s = newSender(); t0 = System.nanoTime(); missing = 0;
        for (int i = 0; i < 5; i++) { report("ANGL"); arm(s, t0); sleep(20); }
        pilot(-1, 0); arm(s, t0); sleep(20); arm(s, t0); sleep(20);
        controller(false); fc().setFailsafeValues();
        StringBuilder outF = new StringBuilder(); boolean anyHighF = false;
        for (int i = 0; i < 10; i++) { Boolean v = arm(s, t0); outF.append(v == null ? "-" : v ? "H" : "L"); if (Boolean.TRUE.equals(v)) anyHighF = true; sleep(20); }
        check("G1f ARM switched off on purpose, then controller lost: ARM stays low", !anyHighF && missing == 0, "ARM " + outF + ", rescue " + R().request());

        // ---- H1: unknown text is unknown
        check("H1 NOFC / WXYZ decode as unknown, ANGL as armed",
                FlightModeDecoder.decode("NOFC").state() == null && FlightModeDecoder.decode("WXYZ").state() == null
                        && FlightModeDecoder.decode("ANGL").state() == FlightStatus.ArmState.ARMED, "");

        // ---- H2: banner only while armed
        Method gb = OSDService.class.getDeclaredMethod("generateModeBanner"); gb.setAccessible(true);
        freshSession(); report("RTH!"); String[] b1 = (String[]) gb.invoke(null);
        freshSession(); report("RTH"); String[] b2 = (String[]) gb.invoke(null);
        check("H2 'RTH!' (disarmed, switch only): no banner; 'RTH' armed: banner", b1 == null && b2 != null, b2 == null ? "" : b2[0]);

        // ---- H3: fallback needs a report that arrived after the request
        freshSession(); controller(true); pilot(1, 0); report("ANGL");
        s = newSender(); t0 = System.nanoTime(); arm(s, t0);
        R().requestFromStation(RescueService.Request.RTH, "test");
        Field fb = RescueService.class.getDeclaredField("altHoldFallback"); fb.setAccessible(true);
        long stop = System.nanoTime() + 800_000_000L; while (System.nanoTime() < stop) { arm(s, t0); sleep(20); }
        boolean early = (boolean) fb.get(R());
        report("ANGL"); stop = System.nanoTime() + 200_000_000L; while (System.nanoTime() < stop) { arm(s, t0); sleep(20); }
        boolean onNewReport = (boolean) fb.get(R());
        check("H3 no fallback from an old report; fallback on a new ANGLE report", !early && onNewReport, "old-only " + early + ", new " + onNewReport);
        R().takeControl();

        // ---- pitch: true pitch 0 with roll +-5, +-10 deg
        StringBuilder pd = new StringBuilder(); boolean pitchOk = true;
        for (double rollDeg : new double[]{0, 5, -5, 10, -10}) {
            short p = 0, r = (short) Math.round(Math.toRadians(rollDeg) * 10000);
            byte[] f = {(byte) 0xC8, 8, 0x1E, (byte) (p >> 8), (byte) p, (byte) (r >> 8), (byte) r, 0, 0, 0};
            int crc = 0; for (int k = 2; k < 9; k++) { crc ^= f[k] & 0xFF; for (int b = 0; b < 8; b++) crc = (crc & 0x80) != 0 ? ((crc << 1) ^ 0xD5) & 0xFF : (crc << 1) & 0xFF; }
            f[9] = (byte) crc;
            AttitudeFrame af = new AttitudeFrame(f);
            Method pm = FrameReceiverService.class.getDeclaredMethod("pitchDegrees", AttitudeFrame.class); pm.setAccessible(true);
            float mine = (float) pm.invoke(null, af);
            pd.append(String.format("roll %+.0f: jcrsf %.2f, station %.2f; ", rollDeg, af.getPitch(), mine));
            if (Math.abs(mine) > 0.01) pitchOk = false;
        }
        check("Pitch with roll, true pitch 0", pitchOk, pd.toString());

        // ---- gauge: video only, and 'lost' vs 'back'
        LinkQuality.reset(); LinkQuality.markVideo();
        String v1 = LinkQuality.read().label();
        LinkQuality.reset(); for (int i = 0; i < 5; i++) { LinkQuality.markTelemetry(); sleep(50); }
        sleep(1600); String during = LinkQuality.read().label(); LinkQuality.markTelemetry(); String after = LinkQuality.read().label();
        check("Gauge: video only -> SIGNAL ?; 1.6 s gap -> LINK LOST, then LINK BACK", v1.equals("SIGNAL ?") && during.equals("LINK LOST")
                && after.startsWith("LINK BACK"), v1 + " / " + during + " / " + after);

        System.out.println(fails == 0 ? "\nALL PASS" : "\n" + fails + " FAILED");
        System.exit(fails);
    }
}
