package com.quadrofleet.sim;

import java.util.List;

/**
 * An aircraft whose flight controller makes its own CRSF telemetry (INAV through a real CRSF port). The
 * sender passes those frames on as they are, in place of the ones it would generate from the snapshot.
 */
interface TelemetrySource {

    /** Complete CRSF frames received since the last call, oldest first. */
    List<byte[]> drainTelemetry();
}
