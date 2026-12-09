package com.quadrofleet.sim;

/**
 * What the simulator flies: either the built-in angle-mode model ({@link FlightModel}) or Betaflight
 * SITL in the loop ({@link BetaflightAircraft}). Channels arrive after the simulated link delay.
 */
interface Aircraft extends AutoCloseable {

    /** One decoded control frame; {@code us} holds CH1..CH16 in microseconds (AETR order). */
    void onChannels(int[] us, long nowNs);

    /** Brings the state up to {@code nowNs}; safe to call from several threads. */
    void advance(long nowNs);

    FlightModel.Snapshot snapshot(long nowNs);

    @Override
    default void close() {
    }
}
