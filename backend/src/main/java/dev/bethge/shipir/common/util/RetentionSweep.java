package dev.bethge.shipir.common.util;

import java.time.Instant;

/**
 * A purge of data outside the database that the daily retention job runs after its SQL deletes. A feature implements it
 * as a bean; the retention module collects them, so it never depends on the feature. A sweep must tolerate what vanishes
 * meanwhile and must not log secrets. An exception from one sweep is logged and does not stop the others.
 */
public interface RetentionSweep {

    /** Short stable name (used as key in the audit details of the purge). */
    String name();

    /** Removes what is stale as of {@code now}; returns how many items it removed. */
    int sweep(Instant now);
}
