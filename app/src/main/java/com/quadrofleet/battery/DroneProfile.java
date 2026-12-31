package com.quadrofleet.battery;

/** What the station remembers about one drone. */
public final class DroneProfile {

    /** A camera and LTE modem, in watts so it holds for 3S and 6S alike. The correction absorbs the difference. */
    public static final double DEFAULT_STANDBY_W = 3.0;

    public String name = "My drone";
    public String ip = "";
    public int packMah;                          // 0 = not set: volts only
    public Chemistry chemistry = Chemistry.LIPO;
    public int cells;                            // 0 = count them
    public double standbyWatts = DEFAULT_STANDBY_W;
    /** Learned from the charger: real mAh for each mAh the station works out. */
    public double correction = 1.0;
    public int charges;                          // how many chargings the correction is based on
    /** Usual draw in the air in corrected amps, 0 until it has flown. */
    public double flyingAmps;

    /**
     * Learn from what the charger put back.
     *
     * @param pack a pack that started full
     * @return null when learned, otherwise why not
     */
    public String learn(PackUse pack, int chargerMah) {
        if (packMah <= 0) return "Enter the pack size first.";
        if (chargerMah < packMah * 0.10) return "Too little to learn from. Use at least " + Math.round(packMah * 0.10) + " mAh first.";
        if (chargerMah > packMah * 1.10) return "That's more than the pack holds. Check the number and the pack size.";
        double missingAtStart = packMah * (1 - chemistry.charge(pack.startVolts));
        double measured = (chargerMah - missingAtStart) / pack.countedMah;
        if (!(measured >= 0.1 && measured <= 10)) return "That doesn't fit this pack. Is it the right one?";
        int n = Math.min(charges, 3);            // later chargings keep some say, so it can follow a change
        double before = correction;
        correction = (correction * n + measured) / (n + 1);
        flyingAmps *= correction / before;
        charges++;
        return null;
    }

    @Override
    public String toString() {
        return name;
    }
}
