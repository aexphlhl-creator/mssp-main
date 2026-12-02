package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultAlertSyncResponse;
import com.mspportal.backup.dto.CommvaultJobSyncResponse;
import com.mspportal.backup.dto.CommvaultStorageSyncResponse;
import com.mspportal.backup.service.CommvaultBackupScheduler.SyncExecutionResult;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link CommvaultBackupScheduler} and {@link CommvaultSyncLock}.
 * Tests verify:
 * <ul>
 *   <li>Clean tenant isolation (setting and restoring TenantContext)</li>
 *   <li>Single-point status aggregation (a failure in one phase is never overwritten by a success in another)</li>
 *   <li>True concurrent overlap prevention across multiple threads/backends</li>
 *   <li>Mutual exclusion between manual sync and scheduled sync (409 Conflict vs skipping)</li>
 *   <li>Strict requirement of a valid DB lease (no unleased execution)</li>
 *   <li>Unambiguous contract of {@link SyncExecutionResult} (SUCCESS, FAILED, SKIPPED_LOCKED)</li>
 * </ul>
 */
class CommvaultBackupSchedulerTest {

    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private final CommvaultJobSyncService jobSync = mock(CommvaultJobSyncService.class);
    private final CommvaultStorageSyncService storageSync = mock(CommvaultStorageSyncService.class);
    private final CommvaultAlertSyncService alertSync = mock(CommvaultAlertSyncService.class);
    private final com.mspportal.common.tenant.TenantEntitlementChecker entitlementChecker = mock(com.mspportal.common.tenant.TenantEntitlementChecker.class);
    private CommvaultSyncLock syncLock;
    private CommvaultBackupScheduler scheduler;

    @BeforeEach
    void setUp() {
        syncLock = new CommvaultSyncLock(connections);
        scheduler = new CommvaultBackupScheduler(connections, jobSync, storageSync, alertSync, syncLock, entitlementChecker);
        scheduler.syncJobsEnabled = true;
        scheduler.syncStorageEnabled = true;
        scheduler.syncAlertsEnabled = true;

        // Default: DB lease acquisition succeeds
        when(connections.tryAcquireSyncLease(any(), any(), anyLong())).thenReturn(1);
        when(connections.releaseSyncLease(any(), any())).thenReturn(1);
        when(connections.recordSyncResultWithLease(any(), any(), anyBoolean(), any())).thenReturn(1);
        when(connections.recordSuccessfulJobSyncWithLease(any(), any())).thenReturn(1);

        when(jobSync.syncForScheduler(any(), any())).thenReturn(jobResponse());
        when(storageSync.syncForScheduler(any(), any())).thenReturn(storageResponse());
        when(alertSync.syncForScheduler(any(), any())).thenReturn(alertResponse());
        when(entitlementChecker.hasEntitlement(any(), eq("BACKUP_ALERTS"))).thenReturn(true);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    // ── syncAll ────────────────────────────────────────────────────────────────

    @Test
    void syncAll_syncsEachEnabledConnection_andRecordsAggregatedResult() {
        ProviderConnection c1 = connection("tenant-A");
        ProviderConnection c2 = connection("tenant-B");
        when(connections.findEnabledCommvaultNative()).thenReturn(List.of(c1, c2));

        scheduler.syncAll();

        verify(jobSync, times(2)).syncForScheduler(any(), any());
        verify(storageSync, times(2)).syncForScheduler(any(), any());
        verify(alertSync, times(2)).syncForScheduler(any(), any());
        // Exactly ONE recordSyncResultWithLease per connection, both succeeded with their lease tokens
        verify(connections, times(1)).recordSyncResultWithLease(eq(c1.getId()), any(), eq(true), isNull());
        verify(connections, times(1)).recordSyncResultWithLease(eq(c2.getId()), any(), eq(true), isNull());
        verify(connections, times(2)).recordSyncResultWithLease(any(), any(), anyBoolean(), any());
        verify(connections, never()).recordSyncResult(any(), any(), anyBoolean(), any());
    }

    @Test
    void syncAll_whenOneConnectionThrowsInTryAcquire_logsErrorAndContinuesToNext() {
        ProviderConnection c1 = connection("tenant-A");
        ProviderConnection c2 = connection("tenant-B");
        when(connections.findEnabledCommvaultNative()).thenReturn(List.of(c1, c2));

        // c1 throws DB exception on lease acquisition
        when(connections.tryAcquireSyncLease(eq(c1.getId()), any(), anyLong()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("DB connection error on c1"));

        scheduler.syncAll();

        // c2 must still be processed and succeed
        verify(jobSync, times(1)).syncForScheduler(eq(c2), any());
        verify(storageSync, times(1)).syncForScheduler(eq(c2), any());
        verify(alertSync, times(1)).syncForScheduler(eq(c2), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(c2.getId()), any(), eq(true), isNull());
    }

    @Test
    void syncAll_doesNothingWhenNoConnections() {
        when(connections.findEnabledCommvaultNative()).thenReturn(List.of());

        scheduler.syncAll();

        verify(jobSync, never()).syncForScheduler(any(), any());
        verify(storageSync, never()).syncForScheduler(any(), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, never()).recordSyncResult(any(), any(), anyBoolean(), any());
        verify(connections, never()).recordSyncResultWithLease(any(), any(), anyBoolean(), any());
    }

    // ── Tenant isolation ───────────────────────────────────────────────────────

    @Test
    void syncOne_setsTenantContextBeforeCallingServices() {
        ProviderConnection conn = connection("tenant-X");
        final String[] capturedTenant = {null};
        when(jobSync.syncForScheduler(eq(conn), any())).thenAnswer(inv -> {
            capturedTenant[0] = TenantContext.getCurrentTenant();
            return jobResponse();
        });

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SUCCESS, result);

        assertEquals("tenant-X", capturedTenant[0],
                "TenantContext must match connection tenant during execution");
    }

    @Test
    void syncOne_restoresOuterTenantContext_afterSuccess() {
        TenantContext.setCurrentTenant("outer-tenant");

        SyncExecutionResult result = scheduler.syncConnection(connection("tenant-Y"));
        assertEquals(SyncExecutionResult.SUCCESS, result);

        assertEquals("outer-tenant", TenantContext.getCurrentTenant());
    }

    @Test
    void syncOne_restoresOuterTenantContext_afterJobFailure() {
        TenantContext.setCurrentTenant("outer-tenant");
        when(jobSync.syncForScheduler(any(), any())).thenThrow(new RuntimeException("network error"));

        SyncExecutionResult result = scheduler.syncConnection(connection("tenant-Z"));
        assertEquals(SyncExecutionResult.FAILED, result);

        assertEquals("outer-tenant", TenantContext.getCurrentTenant());
    }

    @Test
    void syncOne_clearsTenant_whenNoOuterTenantWasPresent() {
        assertNull(TenantContext.getCurrentTenant());

        SyncExecutionResult result = scheduler.syncConnection(connection("tenant-A"));
        assertEquals(SyncExecutionResult.SUCCESS, result);

        assertNull(TenantContext.getCurrentTenant());
    }

    // ── Strict DB Lease Requirement & Return Contract ──────────────────────────

    @Test
    void syncOne_requiresNonNullLease_throwsNpeWhenNull() {
        ProviderConnection conn = connection("tenant-A");
        NullPointerException ex = assertThrows(NullPointerException.class, () -> scheduler.syncOne(conn, null));
        assertTrue(ex.getMessage().contains("Sync lease is required"));
    }

    @Test
    void syncConnection_returnsSkippedLocked_whenLeaseCannotBeAcquired() {
        ProviderConnection conn = connection("tenant-A");
        // DB lease cannot be acquired (locked by another instance)
        when(connections.tryAcquireSyncLease(eq(conn.getId()), any(), anyLong())).thenReturn(0);

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SKIPPED_LOCKED, result);
        verify(jobSync, never()).syncForScheduler(any(), any());
    }

    @Test
    void syncConnection_whenTryAcquireThrowsException_returnsFailed_notSkippedLocked() {
        ProviderConnection conn = connection("tenant-A");
        // DB lease acquisition throws exception (DB failure / network outage)
        when(connections.tryAcquireSyncLease(eq(conn.getId()), any(), anyLong()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("DB connection error"));

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.FAILED, result,
                "DB error during lease acquisition must return FAILED, not SKIPPED_LOCKED");
        verify(jobSync, never()).syncForScheduler(any(), any());
        verify(storageSync, never()).syncForScheduler(any(), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, never()).recordSyncResultWithLease(any(), any(), anyBoolean(), any());
    }

    @Test
    void syncConnection_whenNoPhaseExecuted_returnsSkippedNoPhase_andDoesNotRecordResult() {
        scheduler.syncJobsEnabled = false;
        scheduler.syncStorageEnabled = false;
        scheduler.syncAlertsEnabled = false;
        ProviderConnection conn = connection("tenant-A");

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SKIPPED_NO_PHASE, result,
                "Must return SKIPPED_NO_PHASE when no phases are enabled");

        verify(jobSync, never()).syncForScheduler(any(), any());
        verify(storageSync, never()).syncForScheduler(any(), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, never()).recordSyncResultWithLease(any(), any(), anyBoolean(), any());
        verify(connections, never()).recordSyncResult(any(), any(), anyBoolean(), any());
    }

    @Test
    void syncConnection_whenAlertsUnentitledAndJobsStorageDisabled_returnsSkippedNoPhase() {
        scheduler.syncJobsEnabled = false;
        scheduler.syncStorageEnabled = false;
        scheduler.syncAlertsEnabled = true;
        when(entitlementChecker.hasEntitlement(any(), eq("BACKUP_ALERTS"))).thenReturn(false);

        ProviderConnection conn = connection("tenant-A");

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SKIPPED_NO_PHASE, result,
                "Must return SKIPPED_NO_PHASE when jobs/storage disabled and alerts skipped due to lack of entitlement");

        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, never()).recordSyncResultWithLease(any(), any(), anyBoolean(), any());
    }

    @Test
    void syncOne_returnsFailed_whenLeaseLostDuringJobs() {
        ProviderConnection conn = connection("tenant-A");
        CommvaultSyncLock.Lease mockLease = mock(CommvaultSyncLock.Lease.class);
        when(mockLease.isLost()).thenReturn(true); // Lost after jobs

        SyncExecutionResult result = scheduler.syncOne(conn, mockLease);
        assertEquals(SyncExecutionResult.FAILED, result, "Must return FAILED when lease was lost during jobs");
        verify(storageSync, never()).syncForScheduler(any(), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(mockLease, never()).recordResult(any(), anyBoolean(), any());
    }

    @Test
    void syncOne_returnsFailed_whenLeaseLostDuringStorage() {
        ProviderConnection conn = connection("tenant-A");
        CommvaultSyncLock.Lease mockLease = mock(CommvaultSyncLock.Lease.class);
        // Valid after jobs, but lost after storage
        when(mockLease.isLost()).thenReturn(false, true);

        SyncExecutionResult result = scheduler.syncOne(conn, mockLease);
        assertEquals(SyncExecutionResult.FAILED, result, "Must return FAILED when lease was lost during storage");
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(mockLease, never()).recordResult(any(), anyBoolean(), any());
    }

    @Test
    void syncOne_returnsFailed_whenLeaseLostDuringAlerts() {
        ProviderConnection conn = connection("tenant-A");
        CommvaultSyncLock.Lease mockLease = mock(CommvaultSyncLock.Lease.class);
        // Valid after jobs and storage, but lost after alerts
        when(mockLease.isLost()).thenReturn(false, false, true);

        SyncExecutionResult result = scheduler.syncOne(conn, mockLease);
        assertEquals(SyncExecutionResult.FAILED, result, "Must return FAILED when lease was lost during alerts");
        verify(mockLease, never()).recordResult(any(), anyBoolean(), any());
        verify(connections, never()).recordSyncResultWithLease(any(), any(), anyBoolean(), any());
    }

    @Test
    void syncOne_returnsFailed_whenRecordResultReturnsZero_leaseExpiredOrStolen() {
        ProviderConnection conn = connection("tenant-A");
        CommvaultSyncLock.Lease mockLease = mock(CommvaultSyncLock.Lease.class);
        when(mockLease.isLost()).thenReturn(false);
        // All phases succeed, but when recording result, DB says lease was stolen or expired (returns 0 rows updated)
        when(mockLease.recordResult(any(), eq(true), any())).thenReturn(0);

        SyncExecutionResult result = scheduler.syncOne(conn, mockLease);
        assertEquals(SyncExecutionResult.FAILED, result, "Must return FAILED when lease.recordResult returns <= 0 (status not updated under active lease)");
    }

    // ── Configuration Defaults & Gating ────────────────────────────────────────

    @Test
    void syncConnection_whenAlertsConfigUndeclared_defaultsToFalse_skipsAlerts() {
        CommvaultBackupScheduler freshScheduler = new CommvaultBackupScheduler(
                connections, jobSync, storageSync, alertSync, syncLock, entitlementChecker);
        assertFalse(freshScheduler.isSyncAlertsEnabled(), "syncAlertsEnabled must default to false");

        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();

        SyncExecutionResult result = freshScheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SUCCESS, result);

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(true), isNull());
    }

    @Test
    void syncConnection_whenAlertsConfigExplicitlyTrue_runsAlertsPhase() {
        scheduler.syncAlertsEnabled = true;
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SUCCESS, result);

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync).syncForScheduler(eq(conn), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(true), isNull());
    }

    @Test
    void syncConnection_whenAlertsConfigExplicitlyFalse_skipsAlertsPhase() {
        scheduler.syncAlertsEnabled = false;
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SUCCESS, result);

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(true), isNull());
    }

    // ── Aggregation of Sync Results & Contract Verification ────────────────────

    @Test
    void syncOne_aggregatesResult_whenJobsFailsAndStorageSucceeds_doesNotMaskError() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        when(jobSync.syncForScheduler(any(), any())).thenThrow(new RuntimeException("CommCell unreachable"));

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.FAILED, result, "Must return FAILED when jobs phase failed");

        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(false), contains("CommCell unreachable"));
        verify(connections, never()).recordSyncResultWithLease(eq(id), any(), eq(true), any());
        verify(connections, never()).recordSyncResult(any(), any(), anyBoolean(), any());
    }

    @Test
    void syncOne_aggregatesResult_whenJobsSucceedsAndStorageFails() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        when(storageSync.syncForScheduler(any(), any())).thenThrow(new RuntimeException("Library detail 500 error"));

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.FAILED, result, "Must return FAILED when storage phase failed");

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(connections, times(1)).recordSuccessfulJobSyncWithLease(eq(id), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(false), contains("Library detail 500 error"));
        verify(connections, never()).recordSyncResultWithLease(eq(id), any(), eq(true), any());
    }

    @Test
    void syncOne_whenJobSyncMilestoneReturnsZero_marksLeaseLostAndAbortsBeforeStorageAndAlerts() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();

        // Stolen lease when attempting to record job sync success: returns 0
        when(connections.recordSuccessfulJobSyncWithLease(eq(id), any())).thenReturn(0);

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.FAILED, result, "Must return FAILED when lease is lost on job milestone update");

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(connections, times(1)).recordSuccessfulJobSyncWithLease(eq(id), any());

        // CRITICAL: Scheduler must halt immediately - storageSync and alertSync must NEVER run
        verify(storageSync, never()).syncForScheduler(any(), any());
        verify(alertSync, never()).syncForScheduler(any(), any());

        // And aggregate status must NOT be recorded with lost lease
        verify(connections, never()).recordSyncResultWithLease(eq(id), any(), anyBoolean(), any());
        verify(connections, never()).recordSyncResult(any(), any(), anyBoolean(), any());
    }

    @Test
    void syncOne_whenJobsDisabled_storageAndAlertsSyncAlone_neverCallsRecordJobSyncSuccess() {
        scheduler.syncJobsEnabled = false;
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SUCCESS, result);

        verify(jobSync, never()).syncForScheduler(any(), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync).syncForScheduler(eq(conn), any());

        // Alert / Storage sync alone MUST NOT update last_successful_job_sync_at
        verify(connections, never()).recordSuccessfulJobSyncWithLease(any(), any());
        // But aggregate connection sync is recorded
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(true), isNull());
    }

    @Test
    void syncOne_aggregatesResult_whenBothFail_combinesErrors() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        when(jobSync.syncForScheduler(any(), any())).thenThrow(new RuntimeException("Job timeout"));
        when(storageSync.syncForScheduler(any(), any())).thenThrow(new RuntimeException("Storage 503"));

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.FAILED, result);

        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(false),
                argThat(err -> err != null && err.contains("Job timeout") && err.contains("Storage 503")));
        verify(connections, never()).recordSyncResultWithLease(eq(id), any(), eq(true), any());
    }

    @Test
    void syncOne_aggregatesResult_whenAllThreeSucceed_recordsSuccessOnce() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SUCCESS, result);

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync).syncForScheduler(eq(conn), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(true), isNull());
    }

    @Test
    void syncOne_alertsDisabled_skipsAlertsPhase_recordsSuccessForJobsAndStorage() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        scheduler.syncAlertsEnabled = false;

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SUCCESS, result);

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(true), isNull());
    }

    @Test
    void syncOne_checkerBeanMissing_failsClosed_andRecordsError() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        CommvaultBackupScheduler schedulerWithoutChecker = new CommvaultBackupScheduler(
                connections, jobSync, storageSync, alertSync, syncLock, null);
        schedulerWithoutChecker.syncJobsEnabled = true;
        schedulerWithoutChecker.syncStorageEnabled = true;
        schedulerWithoutChecker.syncAlertsEnabled = true;

        SyncExecutionResult result = schedulerWithoutChecker.syncConnection(conn);
        assertEquals(SyncExecutionResult.FAILED, result);

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(false),
                contains("Tenant entitlement checker is unavailable (fail-closed)"));
        verify(connections, never()).recordSyncResultWithLease(eq(id), any(), eq(true), any());
    }

    @Test
    void syncOne_checkerThrowsException_failsClosed_andRecordsError() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        when(entitlementChecker.hasEntitlement(eq("tenant-A"), eq("BACKUP_ALERTS")))
                .thenThrow(new RuntimeException("Database connection timeout"));

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.FAILED, result);

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(false),
                contains("Entitlement evaluation failed: Database connection timeout"));
        verify(connections, never()).recordSyncResultWithLease(eq(id), any(), eq(true), any());
    }

    @Test
    void syncOne_tenantMissingAlertEntitlement_cleanSkip_recordsSuccessForJobsAndStorage() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        when(entitlementChecker.hasEntitlement(eq("tenant-A"), eq("BACKUP_ALERTS"))).thenReturn(false);

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.SUCCESS, result);

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync, never()).syncForScheduler(any(), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(true), isNull());
    }

    @Test
    void syncOne_alertsFail_storageAndJobsSucceed_recordsErrorAndDoesNotMask() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        when(alertSync.syncForScheduler(any(), any())).thenThrow(new RuntimeException("Commvault Alert 500"));

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.FAILED, result);

        verify(jobSync).syncForScheduler(eq(conn), any());
        verify(storageSync).syncForScheduler(eq(conn), any());
        verify(alertSync).syncForScheduler(eq(conn), any());
        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(false), contains("Commvault Alert 500"));
        verify(connections, never()).recordSyncResultWithLease(eq(id), any(), eq(true), any());
    }

    @Test
    void syncOne_alertsSnapshotIncomplete_recordsConflictError() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        when(alertSync.syncForScheduler(any(), any())).thenThrow(
                ApiException.conflict("Sync incomplete: Commvault returned partial alerts snapshot (9 expected, 4 received)"));

        SyncExecutionResult result = scheduler.syncConnection(conn);
        assertEquals(SyncExecutionResult.FAILED, result);

        verify(connections, times(1)).recordSyncResultWithLease(eq(id), any(), eq(false),
                contains("Sync incomplete: Commvault returned partial alerts snapshot"));
        verify(connections, never()).recordSyncResultWithLease(eq(id), any(), eq(true), any());
    }

    @Test
    void syncOne_leaseLostDuringAlerts_abortsStatusUpdate_andReturnsFailed() {
        ProviderConnection conn = connection("tenant-A");
        UUID id = conn.getId();
        CommvaultSyncLock.Lease mockLease = mock(CommvaultSyncLock.Lease.class);
        when(mockLease.isLost()).thenReturn(false, false, true); // Lost after alerts phase

        SyncExecutionResult result = scheduler.syncOne(conn, mockLease);
        assertEquals(SyncExecutionResult.FAILED, result, "syncOne must return FAILED when lease is lost");

        verify(alertSync).syncForScheduler(eq(conn), eq(mockLease));
        verify(mockLease, never()).recordResult(any(), anyBoolean(), any());
        verify(connections, never()).recordSyncResultWithLease(any(), any(), anyBoolean(), any());
        verify(connections, never()).recordSyncResult(any(), any(), anyBoolean(), any());
    }

    // ── True Concurrent Overlap Prevention ─────────────────────────────────────

    @Test
    void concurrent_twoThreads_attemptingSimultaneousSync_onlyOneExecutes() throws Exception {
        ProviderConnection conn = connection("tenant-A");
        when(connections.findEnabledCommvaultNative()).thenReturn(List.of(conn));

        // Simulate DB lease atomic mutual exclusion: only the first call acquires lease (returns 1)
        AtomicBoolean leaseHeld = new AtomicBoolean(false);
        when(connections.tryAcquireSyncLease(eq(conn.getId()), any(), anyLong())).thenAnswer(inv ->
                leaseHeld.compareAndSet(false, true) ? 1 : 0);
        when(connections.releaseSyncLease(eq(conn.getId()), any())).thenAnswer(inv -> {
            leaseHeld.set(false);
            return 1;
        });

        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch inSyncGate = new CountDownLatch(1);
        AtomicInteger executedCount = new AtomicInteger(0);

        // When job sync runs on the winning thread, hold it until the second thread has definitely attempted
        when(jobSync.syncForScheduler(eq(conn), any())).thenAnswer(inv -> {
            executedCount.incrementAndGet();
            inSyncGate.countDown();
            // brief pause to guarantee the second thread encounters the locked connection
            Thread.sleep(50);
            return jobResponse();
        });

        // Launch thread 1
        CompletableFuture<Void> thread1 = CompletableFuture.runAsync(() -> {
            try {
                startGate.await();
                scheduler.syncAll();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        // Launch thread 2
        CompletableFuture<Void> thread2 = CompletableFuture.runAsync(() -> {
            try {
                startGate.await();
                // Ensure thread 1 has started the sync
                inSyncGate.await(1, TimeUnit.SECONDS);
                scheduler.syncAll();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        // Release both threads simultaneously
        startGate.countDown();
        CompletableFuture.allOf(thread1, thread2).get(5, TimeUnit.SECONDS);

        // Exactly ONE thread should have executed the sync
        assertEquals(1, executedCount.get(), "Only one thread must execute the sync; concurrent attempt must be skipped");
    }

    @Test
    void syncAll_skipsConnection_whenDatabaseLeaseIsHeldByAnotherBackend() {
        ProviderConnection conn = connection("tenant-A");
        when(connections.findEnabledCommvaultNative()).thenReturn(List.of(conn));
        // Another backend currently holds the lease -> tryAcquireSyncLease returns 0
        when(connections.tryAcquireSyncLease(eq(conn.getId()), any(), anyLong())).thenReturn(0);

        scheduler.syncAll();

        verify(jobSync, never()).syncForScheduler(any(), any());
        verify(storageSync, never()).syncForScheduler(any(), any());
    }

    @Test
    void manualSync_throwsConflict_whenAnotherSyncHoldsLease() {
        UUID connId = UUID.randomUUID();
        // Another sync holds lease in DB
        when(connections.tryAcquireSyncLease(eq(connId), any(), anyLong())).thenReturn(0);

        ApiException ex = assertThrows(ApiException.class, () -> syncLock.acquireOrConflict(connId));
        assertEquals(409, ex.getStatus(), "Manual sync must return 409 Conflict when connection is locked");
        assertTrue(ex.getMessage().contains("already in progress"));
    }

    @Test
    void manualSync_throwsConflict_whenDbContentionThrowsCannotAcquireLock() {
        UUID connId = UUID.randomUUID();
        when(connections.tryAcquireSyncLease(eq(connId), any(), anyLong()))
                .thenThrow(new CannotAcquireLockException("could not obtain lock on row in relation provider_connections"));

        ApiException ex = assertThrows(ApiException.class, () -> syncLock.acquireOrConflict(connId));
        assertEquals(409, ex.getStatus(), "DB lock contention must return 409 Conflict instead of 500");
        assertTrue(ex.getMessage().contains("already in progress"));
    }

    @Test
    void manualSync_throwsConflict_whenDbContentionThrowsPessimisticLockingFailure() {
        UUID connId = UUID.randomUUID();
        when(connections.tryAcquireSyncLease(eq(connId), any(), anyLong()))
                .thenThrow(new PessimisticLockingFailureException("lock timeout"));

        ApiException ex = assertThrows(ApiException.class, () -> syncLock.acquireOrConflict(connId));
        assertEquals(409, ex.getStatus(), "Pessimistic locking failure must return 409 Conflict instead of 500");
        assertTrue(ex.getMessage().contains("already in progress"));
    }

    @Test
    void leaseRelease_allowsSubsequentSyncToProceed() {
        UUID connId = UUID.randomUUID();
        when(connections.tryAcquireSyncLease(eq(connId), any(), anyLong())).thenReturn(1);

        // First sync acquires and closes
        try (var lease = syncLock.acquireOrConflict(connId)) {
            assertNotNull(lease);
        }
        verify(connections).releaseSyncLease(eq(connId), any());

        // Second sync immediately acquires successfully
        try (var lease2 = syncLock.acquireOrConflict(connId)) {
            assertNotNull(lease2);
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private static ProviderConnection connection(String tenantId) {
        ProviderConnection c = new ProviderConnection();
        try {
            var idField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(c, UUID.randomUUID());
            var tenantField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("tenantId");
            tenantField.setAccessible(true);
            tenantField.set(c, tenantId);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        c.setProviderType(ProviderType.BACKUP);
        c.setProviderName("COMMVAULT");
        c.setEnabled(true);
        c.setStatus(ProviderStatus.CONNECTED);
        return c;
    }

    private static CommvaultJobSyncResponse jobResponse() {
        return new CommvaultJobSyncResponse(1, 0, 1, 0, 1, 0);
    }

    private static CommvaultStorageSyncResponse storageResponse() {
        return new CommvaultStorageSyncResponse(1, 1, 2, 2, List.of());
    }

    private static CommvaultAlertSyncResponse alertResponse() {
        return new CommvaultAlertSyncResponse(9, 9, 7, 0, 2);
    }
}
