package com.mspportal.integrationcore.cleanup;

import java.time.Instant;
import java.util.UUID;

/**
 * Rows of business modules that point at integration-core rows (raw data, sync runs, connections) with
 * ON DELETE SET NULL. Before integration-core deletes such rows, it asks every implementation to remove or lock those
 * references in the module's own deadlock-safe order (docs/THIET_KE_METRIC_1_PHUT.md §16): otherwise the foreign keys
 * would update many rows of the module in an order nobody controls.
 */
public interface ProviderDataReferences {

    /** Clears references to raw data collected before the cutoff, in short transactions. False when some are left. */
    boolean detachRawDataCollectedBefore(Instant cutoff);

    /** Clears references to sync runs started before the cutoff, in short transactions. False when some are left. */
    boolean detachSyncRunsStartedBefore(Instant cutoff);

    /**
     * Inside the caller's transaction, after it has locked the connection row and before it deletes the connection:
     * locks what that delete will update, so the foreign keys update it under these locks.
     */
    void lockBeforeConnectionDelete(UUID connectionId);
}
