package com.mspportal.integrationcore.entity;

import com.mspportal.common.entity.BaseTenantEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "provider_sync_runs")
@Getter
@Setter
public class ProviderSyncRun extends BaseTenantEntity {

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "provider_connection_id", nullable = false)
    private ProviderConnection providerConnection;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "status", nullable = false)
    private String status;

    @Column(name = "objects_fetched")
    private Integer objectsFetched;

    @Column(name = "objects_created")
    private Integer objectsCreated;

    @Column(name = "objects_updated")
    private Integer objectsUpdated;

    @Column(name = "objects_failed")
    private Integer objectsFailed;

    @Column(name = "error_message", columnDefinition = "TEXT") // TEXT in the migrations; tests build H2 from this
    private String errorMessage;

    @Column(name = "hosts_not_imported")
    private Integer hostsNotImported;

    // §9 (V42): the lease token of the run's owner and FULL / FAST; set when SyncCycleStore creates the run
    @Column(name = "lease_token", updatable = false)
    private java.util.UUID leaseToken;

    @Column(name = "run_kind", updatable = false)
    private String runKind;

    // Counters of docs/THIET_KE_METRIC_1_PHUT.md §8; devices_updated is objects_updated
    // updatable = false: the slice counters are added by MetricSliceWriter in SQL; saving the run must not reset them
    @Column(name = "devices_deferred", nullable = false)
    private int devicesDeferred;

    @Column(name = "devices_failed", nullable = false)
    private int devicesFailed;

    @Column(name = "backfill_pending", nullable = false)
    private int backfillPending;

    @Column(name = "oldest_gap_at")
    private Instant oldestGapAt;

    @Column(name = "history_rows_read", nullable = false)
    private long historyRowsRead;

    @Column(name = "anomalies", nullable = false, updatable = false)
    private int anomalies;

    @Column(name = "phase1_ms")
    private Long phase1Ms;

    /** 0.60·C minus the host step (§9, V43): the run is "slow" when phase1Ms exceeds it. */
    @Column(name = "phase1_budget_ms")
    private Long phase1BudgetMs;

    @Column(name = "max_lag_seconds", updatable = false)
    private Integer maxLagSeconds;

    @Column(name = "snapshots_inserted", nullable = false, updatable = false)
    private int snapshotsInserted;

    @Column(name = "snapshots_updated", nullable = false, updatable = false)
    private int snapshotsUpdated;

    @Column(name = "snapshots_unchanged", nullable = false, updatable = false)
    private int snapshotsUnchanged;

    @Column(name = "snapshots_rejected_older", nullable = false, updatable = false)
    private int snapshotsRejectedOlder;

    @Column(name = "recomputed_minutes_changed", nullable = false, updatable = false)
    private int recomputedMinutesChanged;

    @Column(name = "lock_retries", nullable = false)
    private int lockRetries;

    @Column(name = "lock_failures", nullable = false)
    private int lockFailures;

    @Column(name = "timeout_retries", nullable = false)
    private int timeoutRetries;

    @Column(name = "timeout_failures", nullable = false)
    private int timeoutFailures;
}
