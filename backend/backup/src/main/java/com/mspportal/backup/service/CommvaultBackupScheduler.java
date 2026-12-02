package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultAlertSyncResponse;
import com.mspportal.backup.dto.CommvaultJobSyncResponse;
import com.mspportal.backup.dto.CommvaultStorageSyncResponse;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.common.tenant.TenantEntitlementChecker;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Scheduled sync for all enabled Commvault backup connections.
 *
 * <p>Design rules:
 * <ul>
 *   <li>Each connection is protected across all backend instances and manual sync operations
 *       via {@link CommvaultSyncLock} (database lease + in-memory guard). If a sync is already
 *       in-flight, the connection is safely skipped.</li>
 *   <li>TenantContext is set to the connection's own tenant before calling services and cleared/restored
 *       after, regardless of outcome, ensuring strict tenant isolation.</li>
 *   <li>Job sync, storage sync, and alerts sync are run sequentially under the SAME single lease.
 *       If one fails, the remaining phases still run.
 *       The final sync status and error are aggregated and written <b>once</b> to the database,
 *       ensuring a subsequent success never overwrites or masks an earlier failure.</li>
 *   <li>Alerts sync enforces fail-closed tenant entitlement checking: if the checker is unavailable
 *       or errors out, the phase fails closed and records an error; if the tenant lacks the
 *       BACKUP_ALERTS entitlement, the phase is cleanly skipped without failing other phases.</li>
 * </ul>
 *
 * <p>Cron default: {@code 0 0 * * * *} (every hour at :00). Override with
 * {@code msp.backup.commvault.sync-cron} in application properties.
 */
@Service
public class CommvaultBackupScheduler {

    private static final Logger log = LoggerFactory.getLogger(CommvaultBackupScheduler.class);

    private final ProviderConnectionRepository connections;
    private final CommvaultJobSyncService jobSync;
    private final CommvaultStorageSyncService storageSync;
    private final CommvaultAlertSyncService alertSync;
    private final CommvaultSyncLock syncLock;
    private final TenantEntitlementChecker entitlementChecker;

    @Value("${msp.backup.commvault.sync-jobs:true}")
    boolean syncJobsEnabled = true;

    @Value("${msp.backup.commvault.sync-storage:true}")
    boolean syncStorageEnabled = true;

    @Value("${msp.backup.commvault.sync-alerts:false}")
    boolean syncAlertsEnabled = false;

    public boolean isSyncAlertsEnabled() {
        return syncAlertsEnabled;
    }

    public enum SyncExecutionResult {
        SKIPPED_LOCKED,
        SKIPPED_NO_PHASE,
        SUCCESS,
        FAILED
    }

    public CommvaultBackupScheduler(ProviderConnectionRepository connections,
                                    CommvaultJobSyncService jobSync,
                                    CommvaultStorageSyncService storageSync,
                                    CommvaultSyncLock syncLock) {
        this(connections, jobSync, storageSync, null, syncLock, null);
    }

    @Autowired
    public CommvaultBackupScheduler(ProviderConnectionRepository connections,
                                    CommvaultJobSyncService jobSync,
                                    CommvaultStorageSyncService storageSync,
                                    CommvaultAlertSyncService alertSync,
                                    CommvaultSyncLock syncLock,
                                    @Autowired(required = false) TenantEntitlementChecker entitlementChecker) {
        this.connections = connections;
        this.jobSync = jobSync;
        this.storageSync = storageSync;
        this.alertSync = alertSync;
        this.syncLock = syncLock;
        this.entitlementChecker = entitlementChecker;
    }

    @Scheduled(cron = "${msp.backup.commvault.sync-cron:0 0 * * * *}")
    public void syncAll() {
        List<ProviderConnection> enabled = connections.findEnabledCommvaultNative();
        log.debug("Commvault scheduled sync: {} enabled connection(s)", enabled.size());
        for (ProviderConnection connection : enabled) {
            try {
                syncConnection(connection);
            } catch (Exception e) {
                log.error("Commvault scheduled sync: unexpected error processing connection {}: {}",
                        connection.getId(), e.getMessage(), e);
            }
        }
    }

    /**
     * Executes scheduled sync for a single connection under a strict DB lease.
     *
     * @param connection the provider connection to sync
     * @return {@link SyncExecutionResult#SKIPPED_LOCKED} if the connection was locked by another run;
     *         {@link SyncExecutionResult#SKIPPED_NO_PHASE} if lease was acquired but no phase was executed;
     *         {@link SyncExecutionResult#SUCCESS} if lease was acquired, all attempted phases succeeded,
     *         and results were recorded under an active lease;
     *         {@link SyncExecutionResult#FAILED} if DB lease acquisition threw an error, lease was lost,
     *         any phase failed, recording failed, or an unhandled error occurred.
     */
    public SyncExecutionResult syncConnection(ProviderConnection connection) {
        UUID id = connection.getId();
        Optional<CommvaultSyncLock.Lease> leaseOpt;
        try {
            leaseOpt = syncLock.tryAcquire(id);
        } catch (Exception e) {
            log.error("Commvault scheduled sync: DB error while acquiring lease for connection {}: {}", id, e.getMessage(), e);
            return SyncExecutionResult.FAILED;
        }

        if (leaseOpt.isEmpty()) {
            log.info("Commvault scheduled sync: connection {} is currently locked by another sync run, skipping", id);
            return SyncExecutionResult.SKIPPED_LOCKED;
        }

        try (var lease = leaseOpt.get()) {
            return syncOne(connection, lease);
        } catch (Exception e) {
            log.error("Commvault scheduled sync connection={} failed unexpectedly: {}", id, e.getMessage(), e);
            return SyncExecutionResult.FAILED;
        }
    }

    /**
     * Syncs a single connection: jobs first, then storage, then alerts. All phases run under the same lease.
     * Strictly requires a non-null CommvaultSyncLock.Lease to prevent unleased sync execution.
     * The final result is aggregated and written once via the lease.
     * If the DB lease was lost at any point during sync or recording fails, returns FAILED.
     * If no phase was enabled or entitled, returns SKIPPED_NO_PHASE.
     *
     * @return {@link SyncExecutionResult}
     */
    SyncExecutionResult syncOne(ProviderConnection connection, CommvaultSyncLock.Lease lease) {
        java.util.Objects.requireNonNull(lease, "Sync lease is required for scheduled sync");
        UUID id = connection.getId();
        String tenantId = connection.getTenantId();
        String previousTenant = TenantContext.getCurrentTenant();
        try {
            TenantContext.setCurrentTenant(tenantId);
            lease.ensureValid();

            boolean jobsAttempted = false;
            boolean jobsSuccess = false;
            String jobsError = null;

            if (syncJobsEnabled) {
                jobsAttempted = true;
                try {
                    CommvaultJobSyncResponse result = jobSync.syncForScheduler(connection, lease);
                    int recordedJob = lease.recordJobSyncSuccess();
                    if (recordedJob <= 0) {
                        jobsSuccess = false;
                        jobsError = "Job sync completed but lease was lost before recording milestone";
                        log.warn("Commvault sync connection={}: failed to record job sync milestone (updated={}), lease marked lost",
                                id, recordedJob);
                    } else {
                        jobsSuccess = true;
                        log.info("Commvault job sync connection={} clients={} jobsCreated={} jobsUpdated={} execCreated={} execUpdated={}",
                                id, result.clientsSynced(), result.jobsCreated(), result.jobsUpdated(),
                                result.executionsCreated(), result.executionsUpdated());
                    }
                } catch (Exception e) {
                    jobsError = "Job sync failed: " + e.getMessage();
                    log.error("Commvault job sync connection={} failed: {}", id, e.getMessage(), e);
                }
            }

            if (lease.isLost()) {
                log.warn("Commvault sync connection={} aborted after jobs: lease was lost, skipping remaining steps and status update", id);
                return SyncExecutionResult.FAILED;
            }

            boolean storageAttempted = false;
            boolean storageSuccess = false;
            String storageError = null;

            if (syncStorageEnabled) {
                storageAttempted = true;
                try {
                    CommvaultStorageSyncResponse result = storageSync.syncForScheduler(connection, lease);
                    if (result.warnings() != null && !result.warnings().isEmpty()) {
                        storageSuccess = false;
                        storageError = "Storage sync incomplete: " + String.join("; ", result.warnings());
                        log.warn("Commvault storage sync connection={} incomplete with warnings: {}", id, storageError);
                    } else {
                        storageSuccess = true;
                        log.info("Commvault storage sync connection={} libraries={} policies={} copies={} warnings=0",
                                id, result.librariesSynced(), result.policiesSynced(), result.copiesSynced());
                    }
                } catch (Exception e) {
                    storageError = "Storage sync failed: " + e.getMessage();
                    log.error("Commvault storage sync connection={} failed: {}", id, e.getMessage(), e);
                }
            }

            if (lease.isLost()) {
                log.warn("Commvault sync connection={} aborted after storage: lease was lost, skipping status update", id);
                return SyncExecutionResult.FAILED;
            }

            boolean alertsAttempted = false;
            boolean alertsSuccess = false;
            String alertsError = null;

            if (syncAlertsEnabled) {
                if (entitlementChecker == null) {
                    // Fail-closed: entitlement checker is missing/unavailable
                    alertsAttempted = true;
                    alertsSuccess = false;
                    alertsError = "Alert sync failed: Tenant entitlement checker is unavailable (fail-closed)";
                    log.error("Commvault alert sync connection={}: Entitlement checker is unavailable; failing closed", id);
                } else {
                    boolean entitled = false;
                    boolean checkFailed = false;
                    try {
                        entitled = entitlementChecker.hasEntitlement(tenantId, "BACKUP_ALERTS");
                    } catch (Exception e) {
                        checkFailed = true;
                        alertsAttempted = true;
                        alertsSuccess = false;
                        alertsError = "Alert sync failed: Entitlement evaluation failed: " + e.getMessage();
                        log.error("Commvault alert sync connection={}: Entitlement evaluation failed for tenant {}", id, tenantId, e);
                    }

                    if (!checkFailed) {
                        if (entitled) {
                            alertsAttempted = true;
                            try {
                                lease.ensureValid();
                                CommvaultAlertSyncResponse result = alertSync.syncForScheduler(connection, lease);
                                alertsSuccess = true;
                                log.info("Commvault alert sync connection={} imported={} updated={} skipped={}",
                                        id, result.alertsImported(), result.alertsUpdated(), result.alertsSkipped());
                            } catch (Exception e) {
                                alertsSuccess = false;
                                alertsError = "Alert sync failed: " + e.getMessage();
                                log.error("Commvault alert sync connection={} failed: {}", id, e.getMessage(), e);
                            }
                        } else {
                            // Clean skip: tenant lacks entitlement
                            alertsAttempted = false;
                            log.info("Commvault alert sync skipped for connection {}: tenant {} lacks BACKUP_ALERTS entitlement", id, tenantId);
                        }
                    }
                }
            }

            if (lease.isLost()) {
                log.warn("Commvault sync connection={} aborted after alerts: lease was lost, skipping status update", id);
                return SyncExecutionResult.FAILED;
            }

            if (jobsAttempted || storageAttempted || alertsAttempted) {
                boolean allSucceeded = (!jobsAttempted || jobsSuccess)
                        && (!storageAttempted || storageSuccess)
                        && (!alertsAttempted || alertsSuccess);
                String aggregatedError = null;
                if (!allSucceeded) {
                    List<String> errors = new ArrayList<>();
                    if (jobsError != null) errors.add(jobsError);
                    if (storageError != null) errors.add(storageError);
                    if (alertsError != null) errors.add(alertsError);
                    aggregatedError = truncate(String.join("; ", errors), 1000);
                }
                int updated = lease.recordResult(Instant.now(), allSucceeded, aggregatedError);
                if (updated <= 0) {
                    log.warn("Commvault sync connection={}: skipped status update because DB lease was taken over or expired", id);
                    return SyncExecutionResult.FAILED;
                }
                return allSucceeded ? SyncExecutionResult.SUCCESS : SyncExecutionResult.FAILED;
            }

            log.debug("Commvault sync connection={}: no phase was executed, skipping result record", id);
            return SyncExecutionResult.SKIPPED_NO_PHASE;
        } finally {
            if (previousTenant == null) {
                TenantContext.clear();
            } else {
                TenantContext.setCurrentTenant(previousTenant);
            }
        }
    }

    private static String truncate(String value, int max) {
        return value == null ? null : value.length() <= max ? value : value.substring(0, max);
    }
}
