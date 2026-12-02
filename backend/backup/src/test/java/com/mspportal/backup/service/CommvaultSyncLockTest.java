package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultBackupJobResponse;
import com.mspportal.backup.dto.CommvaultBackupJobsResponse;
import com.mspportal.backup.dto.CommvaultClientResponse;
import com.mspportal.backup.dto.CommvaultJobSyncResponse;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for Commvault lease renewal, long-running sync heartbeat,
 * lost lease detection, and abort behavior without recording success.
 */
class CommvaultSyncLockTest {

    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private final CommvaultClient commvault = mock(CommvaultClient.class);
    private final CommvaultJobImporter importer = mock(CommvaultJobImporter.class);

    @BeforeEach
    void setUp() {
        when(connections.tryAcquireSyncLease(any(), any(), anyLong())).thenReturn(1);
        when(connections.releaseSyncLease(any(), any())).thenReturn(1);
        when(connections.renewSyncLease(any(), any(), anyLong())).thenReturn(1);
        when(connections.recordSyncResultWithLease(any(), any(), anyBoolean(), any())).thenReturn(1);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void longRunningSync_heartbeatAutomaticallyRenewsLease_beforeTimeout() throws Exception {
        // Lease duration: 300ms, Heartbeat interval: 80ms
        CommvaultSyncLock lock = new CommvaultSyncLock(connections,
                Duration.ofMillis(300), Duration.ofMillis(80));

        UUID connectionId = UUID.randomUUID();
        AtomicInteger renewCount = new AtomicInteger(0);

        when(connections.renewSyncLease(eq(connectionId), any(), anyLong())).thenAnswer(inv -> {
            renewCount.incrementAndGet();
            return 1;
        });

        try (var lease = lock.acquireOrConflict(connectionId)) {
            assertNotNull(lease.token());
            assertFalse(lease.isLost());

            // Simulate a task running longer than 2 heartbeat intervals
            Thread.sleep(250);

            // Heartbeat should have renewed at least twice
            assertTrue(renewCount.get() >= 2,
                    "Heartbeat should have triggered at least 2 times, actual: " + renewCount.get());
            assertDoesNotThrow(lease::ensureValid);
        } finally {
            lock.shutdown();
        }

        // After close, release should be called with matching token
        verify(connections).releaseSyncLease(eq(connectionId), any());
    }

    @Test
    void lostLease_whenRenewFails_marksLostAndEnsureValidThrowsConflict() {
        CommvaultSyncLock lock = new CommvaultSyncLock(connections,
                Duration.ofMinutes(10), Duration.ZERO); // Disable auto heartbeat for explicit test

        UUID connectionId = UUID.randomUUID();
        try (var lease = lock.acquireOrConflict(connectionId)) {
            // First manual renew succeeds
            assertTrue(lease.renew());
            assertDoesNotThrow(lease::ensureValid);

            // Token mismatch or lease stolen by another process -> renew returns 0
            when(connections.renewSyncLease(eq(connectionId), eq(lease.token()), anyLong())).thenReturn(0);

            assertFalse(lease.renew(), "Renew must return false when DB row was not updated");
            assertTrue(lease.isLost(), "Lease must be marked lost");

            // Calling ensureValid must throw 409 Conflict
            ApiException ex = assertThrows(ApiException.class, lease::ensureValid);
            assertEquals(409, ex.getStatus());
            assertTrue(ex.getMessage().contains("lease was lost"));
        } finally {
            lock.shutdown();
        }
    }

    @Test
    void manualJobSync_abortsWhenLeaseLost_andNeverRecordsSuccess() {
        CommvaultSyncLock lock = new CommvaultSyncLock(connections,
                Duration.ofMinutes(10), Duration.ZERO);
        CommvaultJobSyncService jobSyncService = new CommvaultJobSyncService(
                connections, commvault, importer, lock);

        UUID connectionId = UUID.randomUUID();
        String tenantId = "T-MANUAL-LOST";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = new ProviderConnection();
        ReflectionTestUtils.setField(conn, "id", connectionId);
        ReflectionTestUtils.setField(conn, "tenantId", tenantId);
        conn.setEnabled(true);
        conn.setProviderType(ProviderType.BACKUP);
        conn.setProviderName("COMMVAULT");

        when(connections.findById(connectionId)).thenReturn(Optional.of(conn));
        when(commvault.listClients(connectionId)).thenReturn(List.of(
                new CommvaultClientResponse("c1", "client-1", "Client 1", "host-1", "guid-1")));

        // Simulate lease loss during client job listing
        when(commvault.listAllBackupJobs(eq(connectionId), eq("c1"), any())).thenAnswer(inv -> {
            // Simulate another process taking the lease in DB
            when(connections.renewSyncLease(eq(connectionId), any(), anyLong())).thenReturn(0);
            return new CommvaultBackupJobsResponse(1, List.of(new CommvaultBackupJobResponse(
                    "j1", "c1", "sub-1", "Subclient 1", "Completed", "Full",
                    Instant.now(), 100L, 100.0, 1000L, 1000L, 0L)));
        });

        // When importer runs, lease.ensureValid() is called, but let's simulate lease marked lost
        when(importer.importJobs(eq(tenantId), eq(connectionId), any(), anyInt(), any()))
                .thenAnswer(inv -> {
                    CommvaultSyncLock.Lease lease = inv.getArgument(4);
                    // Force lease to renew and discover it is lost
                    lease.renew();
                    lease.ensureValid(); // Should throw 409 Conflict
                    return new CommvaultJobSyncResponse(1, 1, 0, 1, 0, 0);
                });

        try {
            ApiException ex = assertThrows(ApiException.class, () -> jobSyncService.sync(connectionId));
            assertEquals(409, ex.getStatus());
            assertTrue(ex.getMessage().contains("lease was lost"));

            // Must NOT record success
            verify(connections, never()).recordSyncResult(eq(connectionId), any(), eq(true), any());
            verify(connections, never()).recordSyncResultWithLease(eq(connectionId), any(), eq(true), any());
            // Stale process whose lease was lost must NOT overwrite DB state
            verify(connections, never()).recordSyncResult(eq(connectionId), any(), anyBoolean(), any());
        } finally {
            lock.shutdown();
        }
    }

    @Test
    void heartbeatFailure_whenDatabaseThrowsExceptionPastExpiration_marksLeaseLostAndThrowsConflict() throws Exception {
        // Lease duration: 60ms, heartbeat interval: 20ms
        CommvaultSyncLock lock = new CommvaultSyncLock(connections, Duration.ofMillis(60), Duration.ofMillis(20));
        UUID connectionId = UUID.randomUUID();

        // Simulate DB error during renewal
        when(connections.renewSyncLease(eq(connectionId), any(), anyLong()))
                .thenThrow(new RuntimeException("PostgreSQL connection failure"));

        try (var lease = lock.acquireOrConflict(connectionId)) {
            // Wait past the lease duration (60ms)
            Thread.sleep(100);

            // ensureValid must detect that the lease expired despite DB exceptions
            ApiException ex = assertThrows(ApiException.class, lease::ensureValid);
            assertEquals(409, ex.getStatus());
            assertTrue(ex.getMessage().contains("expired"), "Exception message must report expiration: " + ex.getMessage());
            assertTrue(lease.isLost(), "Lease must be marked lost when expired past deadline");
        } finally {
            lock.shutdown();
        }
    }

    @Test
    void staleBackend_recordResultFailsWhenLeaseTakenOver_doesNotOverwriteStatus() {
        CommvaultSyncLock lock = new CommvaultSyncLock(connections, Duration.ofMinutes(10), Duration.ZERO);
        UUID connectionId = UUID.randomUUID();

        try (var lease = lock.acquireOrConflict(connectionId)) {
            // Simulate another process taking over the lease in DB -> recordSyncResultWithLease returns 0
            when(connections.recordSyncResultWithLease(eq(connectionId), eq(lease.token()), anyBoolean(), any()))
                    .thenReturn(0);

            int updated = lease.recordResult(Instant.now(), true, null);
            assertEquals(0, updated, "Must return 0 rows updated when token no longer matches");
            assertTrue(lease.isLost(), "Lease must be marked lost when token does not match DB row");

            ApiException ex = assertThrows(ApiException.class, lease::ensureValid);
            assertEquals(409, ex.getStatus());
        } finally {
            lock.shutdown();
        }
    }

    @Test
    void recordJobSyncSuccess_whenActive_updatesMilestoneAndKeepsLeaseValid() {
        CommvaultSyncLock lock = new CommvaultSyncLock(connections, Duration.ofMinutes(10), Duration.ZERO);
        UUID connectionId = UUID.randomUUID();

        when(connections.recordSuccessfulJobSyncWithLease(eq(connectionId), any())).thenReturn(1);

        try (var lease = lock.acquireOrConflict(connectionId)) {
            int updated = lease.recordJobSyncSuccess();
            assertEquals(1, updated, "Must return 1 row updated when lease is active");
            assertFalse(lease.isLost(), "Lease must remain valid");
            assertDoesNotThrow(lease::ensureValid);
            verify(connections, times(1)).recordSuccessfulJobSyncWithLease(eq(connectionId), eq(lease.token()));
        } finally {
            lock.shutdown();
        }
    }

    @Test
    void recordJobSyncSuccess_whenDbReturnsZero_marksLeaseLostAndThrowsConflict() {
        CommvaultSyncLock lock = new CommvaultSyncLock(connections, Duration.ofMinutes(10), Duration.ZERO);
        UUID connectionId = UUID.randomUUID();

        // Stolen lease in DB: recordSuccessfulJobSyncWithLease returns 0
        when(connections.recordSuccessfulJobSyncWithLease(eq(connectionId), any())).thenReturn(0);

        try (var lease = lock.acquireOrConflict(connectionId)) {
            int updated = lease.recordJobSyncSuccess();
            assertEquals(0, updated, "Must return 0 when DB reports token mismatch");
            assertTrue(lease.isLost(), "Lease must be marked lost when DB row not updated");

            ApiException ex = assertThrows(ApiException.class, lease::ensureValid);
            assertEquals(409, ex.getStatus());
            assertTrue(ex.getMessage().contains("lease was lost"));
        } finally {
            lock.shutdown();
        }
    }

    @Test
    void recordJobSyncSuccess_whenLocallyExpired_marksLeaseLostAndNeverCallsDb() throws Exception {
        // Lease duration: 50ms
        CommvaultSyncLock lock = new CommvaultSyncLock(connections, Duration.ofMillis(50), Duration.ZERO);
        UUID connectionId = UUID.randomUUID();

        try (var lease = lock.acquireOrConflict(connectionId)) {
            Thread.sleep(70); // Wait past lease expiration

            int updated = lease.recordJobSyncSuccess();
            assertEquals(0, updated, "Must return 0 when lease expired locally");
            assertTrue(lease.isLost(), "Lease must be marked lost on local expiration");

            verify(connections, never()).recordSuccessfulJobSyncWithLease(any(), any());

            ApiException ex = assertThrows(ApiException.class, lease::ensureValid);
            assertEquals(409, ex.getStatus());
        } finally {
            lock.shutdown();
        }
    }

    @Test
    void recordJobSyncSuccess_whenLeaseAlreadyClosed_returnsZeroAndMarksLost() {
        CommvaultSyncLock lock = new CommvaultSyncLock(connections, Duration.ofMinutes(10), Duration.ZERO);
        UUID connectionId = UUID.randomUUID();

        var lease = lock.acquireOrConflict(connectionId);
        lease.close();

        int updated = lease.recordJobSyncSuccess();
        assertEquals(0, updated, "Must return 0 when lease is closed");
        assertTrue(lease.isLost(), "Lease must be marked lost when recordJobSyncSuccess called on closed lease");

        verify(connections, never()).recordSuccessfulJobSyncWithLease(any(), any());
        lock.shutdown();
    }

    @Test
    void scheduler_abortsWhenLeaseLost_andNeverRecordsSuccess() {
        CommvaultSyncLock lock = new CommvaultSyncLock(connections,
                Duration.ofMinutes(10), Duration.ZERO);
        CommvaultJobSyncService jobSync = mock(CommvaultJobSyncService.class);
        CommvaultStorageSyncService storageSync = mock(CommvaultStorageSyncService.class);
        CommvaultBackupScheduler scheduler = new CommvaultBackupScheduler(
                connections, jobSync, storageSync, lock);

        UUID connectionId = UUID.randomUUID();
        String tenantId = "T-SCHED-LOST";

        ProviderConnection conn = new ProviderConnection();
        ReflectionTestUtils.setField(conn, "id", connectionId);
        ReflectionTestUtils.setField(conn, "tenantId", tenantId);
        conn.setEnabled(true);
        conn.setProviderType(ProviderType.BACKUP);
        conn.setProviderName("COMMVAULT");

        when(connections.findEnabledCommvaultNative()).thenReturn(List.of(conn));

        // When job sync runs, simulate lease loss
        when(jobSync.syncForScheduler(eq(conn), any())).thenAnswer(inv -> {
            CommvaultSyncLock.Lease lease = inv.getArgument(1);
            // Stolen lease in DB
            when(connections.renewSyncLease(eq(connectionId), eq(lease.token()), anyLong())).thenReturn(0);
            lease.renew(); // discovers lease is lost
            return new CommvaultJobSyncResponse(1, 0, 0, 0, 0, 0);
        });

        try {
            scheduler.syncAll();

            // Storage sync must NEVER be attempted because lease was lost after jobs
            verify(storageSync, never()).syncForScheduler(any(), any());
            verify(storageSync, never()).syncForScheduler(any());

            // Must NOT record success or overwrite DB status
            verify(connections, never()).recordSyncResult(eq(connectionId), any(), anyBoolean(), any());
            verify(connections, never()).recordSyncResultWithLease(eq(connectionId), any(), anyBoolean(), any());
        } finally {
            lock.shutdown();
        }
    }
}
