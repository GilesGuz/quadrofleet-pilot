package com.quadrofleet.sim;

/** A flight controller's own firmware in the loop (Betaflight or INAV SITL), flying {@link QuadPhysics}. */
interface SitlAircraft extends Aircraft {

    /** Puts the quad back on the pad. */
    void reset();

    /** Multi-line status for the "i" command. */
    String details();

    /** Short note about something the physics just did (crash, ground contact), or "". */
    String recentEvent();

    /** The physics being flown (airframe, wind). */
    QuadPhysics physics();
}
