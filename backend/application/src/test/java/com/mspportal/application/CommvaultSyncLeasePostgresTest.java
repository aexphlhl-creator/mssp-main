package com.mspportal.application;

import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies distributed DB lease behavior, mutual exclusion, and clock drift resilience
 * between multiple backends against real PostgreSQL (container on port 5434).
 */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class CommvaultSyncLeasePostgresTest extends SliceWriterPostgresFixture {

    @Autowired
    ProviderConnectionRepository connections;

    private Map<String, Object> connRow() {
        return jdbc.queryForMap(
                "SELECT sync_lease_owner, sync_lease_until, last_error, last_sync_at, last_successful_sync_at, last_successful_job_sync_at FROM provider_connections WHERE id = ?",
                connection);
    }

    @Test
    void twoBackends_competingForLease_onlyOneWins_andOtherFailsRenewal() {
        UUID backend1Token = UUID.randomUUID();
        UUID backend2Token = UUID.randomUUID();

        // 1. Backend 1 acquires lease for 600 seconds
        int acquired1 = connections.tryAcquireSyncLease(connection, backend1Token, 600L);
        assertEquals(1, acquired1, "Backend 1 must successfully acquire unheld lease");

        Map<String, Object> rowAfterB1 = connRow();
        assertEquals(backend1Token, rowAfterB1.get("sync_lease_owner"));
        assertNotNull(rowAfterB1.get("sync_lease_until"));

        // 2. Backend 2 attempts to acquire lease on the same connection while active
        int acquired2 = connections.tryAcquireSyncLease(connection, backend2Token, 600L);
        assertEquals(0, acquired2, "Backend 2 must fail to acquire lease held by Backend 1");

        // DB row must still belong to Backend 1
        assertEquals(backend1Token, connRow().get("sync_lease_owner"));

        // 3. Backend 2 attempts to maliciously or erroneously renew lease using Backend 2's token
        int renewedByB2 = connections.renewSyncLease(connection, backend2Token, 1200L);
        assertEquals(0, renewedByB2, "Backend 2 must not be able to renew a lease owned by Backend 1");

        // 4. Backend 1 legitimately extends its lease (long-running sync > 10 min)
        int renewedByB1 = connections.renewSyncLease(connection, backend1Token, 1800L);
        assertEquals(1, renewedByB1, "Backend 1 must succeed in extending its lease");

        // Verify DB reflects updated lease time (> 1000 seconds in future on DB clock)
        java.sql.Timestamp dbUntil = (java.sql.Timestamp) connRow().get("sync_lease_until");
        assertNotNull(dbUntil);
        assertTrue(dbUntil.toInstant().isAfter(Instant.now().plusSeconds(1700)),
                "sync_lease_until in PostgreSQL must be extended by 1800s from DB clock_timestamp()");

        // 5. Backend 1 releases its lease upon sync completion
        int released1 = connections.releaseSyncLease(connection, backend1Token);
        assertEquals(1, released1, "Backend 1 must successfully release its lease");

        Map<String, Object> rowAfterRelease = connRow();
        assertNull(rowAfterRelease.get("sync_lease_owner"));
        assertNull(rowAfterRelease.get("sync_lease_until"));

        // 6. Backend 2 can now acquire the lease
        int acquired2AfterRelease = connections.tryAcquireSyncLease(connection, backend2Token, 600L);
        assertEquals(1, acquired2AfterRelease, "Backend 2 must successfully acquire lease once released by Backend 1");
        assertEquals(backend2Token, connRow().get("sync_lease_owner"));

        // 7. Backend 1 tries to release Backend 2's lease with old token -> must fail (return 0)
        int staleRelease = connections.releaseSyncLease(connection, backend1Token);
        assertEquals(0, staleRelease, "Stale token from Backend 1 must not release Backend 2's active lease");
        assertEquals(backend2Token, connRow().get("sync_lease_owner"));

        // Clean up
        connections.releaseSyncLease(connection, backend2Token);
    }

    @Test
    void expiredLease_canBeTakenOver_byAnotherBackend() {
        UUID staleOwner = UUID.randomUUID();
        UUID newOwner = UUID.randomUUID();

        // Simulate an expired lease left behind by a dead backend instance using DB clock
        jdbc.update("UPDATE provider_connections "
                + "SET sync_lease_owner = ?, sync_lease_until = clock_timestamp() - INTERVAL '120 second' "
                + "WHERE id = ?", staleOwner, connection);

        // New backend checks lease
        int acquired = connections.tryAcquireSyncLease(connection, newOwner, 600L);
        assertEquals(1, acquired, "Another backend must be able to claim an expired lease");

        Map<String, Object> row = connRow();
        assertEquals(newOwner, row.get("sync_lease_owner"));

        // Stale owner tries to renew -> fails
        int staleRenew = connections.renewSyncLease(connection, staleOwner, 600L);
        assertEquals(0, staleRenew, "Stale owner must fail to renew after another backend claims the lease");

        // Clean up
        connections.releaseSyncLease(connection, newOwner);
    }

    @Test
    void expiredLease_tokenNotChangedInDb_staleBackendCannotRenewOrRecordSuccess() {
        UUID token = UUID.randomUUID();

        // 1. Lease expired in the past on DB clock, but sync_lease_owner has NOT been changed by another backend
        jdbc.update("UPDATE provider_connections "
                + "SET sync_lease_owner = ?, sync_lease_until = clock_timestamp() - INTERVAL '15 second' "
                + "WHERE id = ?", token, connection);

        // 2. Stale process tries to renew expired lease without any competitor claiming it yet
        int renewed = connections.renewSyncLease(connection, token, 600L);
        assertEquals(0, renewed, "Expired lease cannot be renewed even if token has not changed in DB");

        // Verify sync_lease_until was NOT extended in DB
        java.sql.Timestamp dbUntil = (java.sql.Timestamp) connRow().get("sync_lease_until");
        assertTrue(dbUntil.toInstant().isBefore(Instant.now()), "DB lease expiration must remain in the past");

        // 3. Stale process tries to record sync success with expired lease
        int recorded = connections.recordSyncResultWithLease(connection, token, true, null);
        assertEquals(0, recorded, "Stale process with expired lease must NOT record success even if token in DB matches");

        // Verify last_successful_sync_at was NOT modified in DB
        Map<String, Object> finalRow = connRow();
        assertNull(finalRow.get("last_successful_sync_at"), "last_successful_sync_at must remain null in DB");
    }

    @Test
    void staleBackend_cannotOverwriteSyncStatus_afterNewBackendClaimsLease() {
        UUID token1 = UUID.randomUUID();
        UUID token2 = UUID.randomUUID();

        // Simulate connection initially held by stale backend 1, but lease expired on DB clock
        jdbc.update("UPDATE provider_connections "
                + "SET sync_lease_owner = ?, sync_lease_until = clock_timestamp() - INTERVAL '70 second' "
                + "WHERE id = ?", token1, connection);

        // Backend 2 discovers expired lease and claims it
        int acquiredByB2 = connections.tryAcquireSyncLease(connection, token2, 600L);
        assertEquals(1, acquiredByB2, "Backend 2 must successfully claim expired lease");

        // Backend 2 completes its sync run and records success using its valid token
        int recordedByB2 = connections.recordSyncResultWithLease(connection, token2, true, null);
        assertEquals(1, recordedByB2, "Backend 2 must successfully record sync result under its lease");

        // Verify DB state set by Backend 2
        Map<String, Object> stateAfterB2 = connRow();
        assertEquals(token2, stateAfterB2.get("sync_lease_owner"));
        assertNull(stateAfterB2.get("last_error"));
        assertNotNull(stateAfterB2.get("last_successful_sync_at"));

        // Now, stale Backend 1 wakes up and attempts to record its error using stale token1
        int recordedByB1 = connections.recordSyncResultWithLease(
                connection, token1, false, "Stale Backend 1 job failure");
        assertEquals(0, recordedByB1, "Stale Backend 1 must NOT be allowed to write sync results (0 rows updated)");

        // Assert DB state was NOT modified or corrupted by Backend 1
        Map<String, Object> stateAfterB1Attempt = connRow();
        assertEquals(token2, stateAfterB1Attempt.get("sync_lease_owner"), "Lease owner must remain Backend 2");
        assertNull(stateAfterB1Attempt.get("last_error"), "last_error must remain null (not overwritten by stale backend)");
        assertEquals(
                ((java.sql.Timestamp) stateAfterB2.get("last_successful_sync_at")).getTime(),
                ((java.sql.Timestamp) stateAfterB1Attempt.get("last_successful_sync_at")).getTime(),
                "last_successful_sync_at must remain untouched by stale backend");

        // Clean up
        connections.releaseSyncLease(connection, token2);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Clock Skew / Clock Drift Resilience Tests
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    void clockSkew_backendWithFastClock_cannotAcquireLeaseEarly() {
        UUID backend1Token = UUID.randomUUID();
        UUID backend2Token = UUID.randomUUID();

        // 1. Backend 1 acquires lease for 600 seconds on DB clock
        int acquired1 = connections.tryAcquireSyncLease(connection, backend1Token, 600L);
        assertEquals(1, acquired1);

        // 2. Backend 2 has a heavily skewed clock running 1 hour ahead (or fast clock).
        // If Backend 2 were passing its local skewed clock to the DB check, it would believe
        // the 10-minute lease had expired 50 minutes ago and steal it.
        // But because PostgreSQL evaluates:
        //    sync_lease_until < clock_timestamp()
        // against PostgreSQL's authoritative clock, Backend 2's attempt MUST fail.
        int acquiredEarlyByB2 = connections.tryAcquireSyncLease(connection, backend2Token, 600L);
        assertEquals(0, acquiredEarlyByB2,
                "Backend 2 must NOT acquire lease early, regardless of any clock skew on Backend 2 machine");

        // Verify Backend 1 still owns the lease in PostgreSQL
        assertEquals(backend1Token, connRow().get("sync_lease_owner"));

        // Clean up
        connections.releaseSyncLease(connection, backend1Token);
    }

    @Test
    void clockSkew_backendWithSlowClock_cannotRenewExpiredLease() {
        UUID staleToken = UUID.randomUUID();

        // 1. Lease has expired 5 seconds ago according to PostgreSQL clock
        jdbc.update("UPDATE provider_connections "
                + "SET sync_lease_owner = ?, sync_lease_until = clock_timestamp() - INTERVAL '5 second' "
                + "WHERE id = ?", staleToken, connection);

        // 2. The backend instance running the sync has a slow clock (lagging by 1 hour),
        // so its local clock still believes the lease has 55 minutes remaining.
        // It sends a renew request to PostgreSQL.
        // PostgreSQL checks:
        //    sync_lease_until >= clock_timestamp()
        // and because the DB clock sees the lease has expired, PostgreSQL MUST reject renewal (0 rows updated).
        int renewed = connections.renewSyncLease(connection, staleToken, 600L);
        assertEquals(0, renewed,
                "Backend with slow clock must NOT be able to renew an expired lease");

        // Verify the lease expiration was not extended in DB
        java.sql.Timestamp dbUntil = (java.sql.Timestamp) connRow().get("sync_lease_until");
        assertTrue(dbUntil.toInstant().isBefore(Instant.now()),
                "sync_lease_until must remain in the past on DB clock");
    }

    @Test
    void clockSkew_backendWithSlowClock_cannotRecordStatusWithExpiredLease() {
        UUID staleToken = UUID.randomUUID();

        // 1. Lease expired 10 seconds ago according to PostgreSQL clock
        jdbc.update("UPDATE provider_connections "
                + "SET sync_lease_owner = ?, sync_lease_until = clock_timestamp() - INTERVAL '10 second', "
                + "    last_successful_sync_at = NULL, last_error = NULL "
                + "WHERE id = ?", staleToken, connection);

        // 2. Backend has a slow clock and attempts to record successful sync status.
        // PostgreSQL checks:
        //    sync_lease_until >= clock_timestamp()
        // and rejects the update because the lease has expired on DB clock.
        int recorded = connections.recordSyncResultWithLease(connection, staleToken, true, null);
        assertEquals(0, recorded,
                "Backend with slow clock must NOT be allowed to record success when lease expired in PostgreSQL");

        // Verify last_successful_sync_at remains NULL in DB
        Map<String, Object> row = connRow();
        assertNull(row.get("last_successful_sync_at"),
                "last_successful_sync_at must remain NULL because lease expired on DB clock");
        assertNull(row.get("last_error"));
    }

    @Test
    void clockSkew_recordResult_usesPostgresClockAsAuthoritativeTimeSource() {
        UUID token = UUID.randomUUID();

        // 1. Acquire lease
        int acquired = connections.tryAcquireSyncLease(connection, token, 600L);
        assertEquals(1, acquired);

        // Query PostgreSQL's current clock before recording
        Instant dbClockBefore = jdbc.queryForObject(
                "SELECT clock_timestamp()", (rs, rowNum) -> rs.getTimestamp(1).toInstant());

        // 2. Record success. Regardless of any local backend clock skew,
        // PostgreSQL sets last_sync_at = clock_timestamp() and last_successful_sync_at = clock_timestamp()
        int recorded = connections.recordSyncResultWithLease(connection, token, true, null);
        assertEquals(1, recorded);

        Instant dbClockAfter = jdbc.queryForObject(
                "SELECT clock_timestamp()", (rs, rowNum) -> rs.getTimestamp(1).toInstant());

        Map<String, Object> row = connRow();
        java.sql.Timestamp lastSyncAt = (java.sql.Timestamp) row.get("last_sync_at");
        java.sql.Timestamp lastSuccessAt = (java.sql.Timestamp) row.get("last_successful_sync_at");

        assertNotNull(lastSyncAt);
        assertNotNull(lastSuccessAt);

        // Verify timestamps are bounded by PostgreSQL's clock_timestamp() query bounds
        assertTrue(!lastSyncAt.toInstant().isBefore(dbClockBefore) && !lastSyncAt.toInstant().isAfter(dbClockAfter),
                "last_sync_at must be populated from PostgreSQL clock_timestamp()");
        assertTrue(!lastSuccessAt.toInstant().isBefore(dbClockBefore) && !lastSuccessAt.toInstant().isAfter(dbClockAfter),
                "last_successful_sync_at must be populated from PostgreSQL clock_timestamp()");

        // Clean up
        connections.releaseSyncLease(connection, token);
    }

    @Test
    void multipleConnections_concurrentSyncAndHeartbeat_noDeadlockOrInterference() throws Exception {
        int connectionCount = 5;
        UUID[] conns = new UUID[connectionCount];
        for (int i = 0; i < connectionCount; i++) {
            conns[i] = UUID.randomUUID();
            insertConnection(conns[i], TENANT);
        }

        CountDownLatch startGate = new CountDownLatch(1);
        CompletableFuture<?>[] tasks = new CompletableFuture[connectionCount];

        for (int i = 0; i < connectionCount; i++) {
            final UUID cId = conns[i];
            tasks[i] = CompletableFuture.runAsync(() -> {
                try {
                    startGate.await();
                    UUID token = UUID.randomUUID();

                    // Step 1: Acquire lease
                    int acq = connections.tryAcquireSyncLease(cId, token, 300L);
                    assertEquals(1, acq);

                    // Step 2: Multiple heartbeats
                    for (int h = 1; h <= 3; h++) {
                        int ren = connections.renewSyncLease(cId, token, 300L + h * 60L);
                        assertEquals(1, ren);
                    }

                    // Step 3: Record result with lease token
                    int rec = connections.recordSyncResultWithLease(cId, token, true, null);
                    assertEquals(1, rec);

                    // Step 4: Release
                    int rel = connections.releaseSyncLease(cId, token);
                    assertEquals(1, rel);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }

        startGate.countDown();
        CompletableFuture.allOf(tasks).get(15, TimeUnit.SECONDS);

        // Verify each connection was cleanly synced and lease cleared
        for (UUID cId : conns) {
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT sync_lease_owner, sync_lease_until, last_successful_sync_at FROM provider_connections WHERE id = ?",
                    cId);
            assertNull(row.get("sync_lease_owner"));
            assertNull(row.get("sync_lease_until"));
            assertNotNull(row.get("last_successful_sync_at"));
        }
    }

    @Test
    void concurrentContention_multipleThreads_atomicallyEnsureSingleWinner() throws Exception {
        int threadCount = 10;
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);

        CompletableFuture<?>[] futures = new CompletableFuture[threadCount];
        for (int i = 0; i < threadCount; i++) {
            futures[i] = CompletableFuture.runAsync(() -> {
                try {
                    startGate.await();
                    UUID token = UUID.randomUUID();
                    int res = connections.tryAcquireSyncLease(connection, token, 600L);
                    if (res == 1) {
                        successCount.incrementAndGet();
                    } else {
                        failCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }

        // Release all threads simultaneously against PostgreSQL
        startGate.countDown();
        CompletableFuture.allOf(futures).get(10, TimeUnit.SECONDS);

        assertEquals(1, successCount.get(), "Exactly ONE thread must acquire the DB lease");
        assertEquals(threadCount - 1, failCount.get(), "All other threads must fail to acquire the lease");
    }

    @Test
    void recordSuccessfulJobSyncWithLease_whenActiveLease_updatesOnlyJobMilestone_preservingOtherFields() {
        UUID token = UUID.randomUUID();
        int acq = connections.tryAcquireSyncLease(connection, token, 600L);
        assertEquals(1, acq);

        jdbc.update("UPDATE provider_connections SET last_error = 'pre-existing error', last_successful_sync_at = NULL, last_successful_job_sync_at = NULL WHERE id = ?",
                connection);

        int updated = connections.recordSuccessfulJobSyncWithLease(connection, token);
        assertEquals(1, updated, "Must successfully record job sync milestone under active lease");

        Map<String, Object> row = connRow();
        assertNotNull(row.get("last_successful_job_sync_at"), "last_successful_job_sync_at must be populated");
        assertEquals("pre-existing error", row.get("last_error"), "last_error must remain untouched");
        assertNull(row.get("last_successful_sync_at"), "last_successful_sync_at must remain null");
        assertEquals(token, row.get("sync_lease_owner"), "sync_lease_owner must remain held by token");

        connections.releaseSyncLease(connection, token);
    }

    @Test
    void recordSuccessfulJobSyncWithLease_whenLeaseExpired_returnsZeroAndDoesNotUpdate() {
        UUID token = UUID.randomUUID();
        connections.tryAcquireSyncLease(connection, token, 600L);

        // Expire lease in DB
        jdbc.update("UPDATE provider_connections SET sync_lease_until = clock_timestamp() - INTERVAL '30 second', last_successful_job_sync_at = NULL WHERE id = ?",
                connection);

        int updated = connections.recordSuccessfulJobSyncWithLease(connection, token);
        assertEquals(0, updated, "Expired lease must return 0 rows updated");

        Map<String, Object> row = connRow();
        assertNull(row.get("last_successful_job_sync_at"), "last_successful_job_sync_at must not be updated");

        connections.releaseSyncLease(connection, token);
    }

    @Test
    void recordSuccessfulJobSyncWithLease_whenLeaseOwnedByAnother_returnsZero() {
        UUID ownerToken = UUID.randomUUID();
        UUID attackerToken = UUID.randomUUID();

        connections.tryAcquireSyncLease(connection, ownerToken, 600L);
        jdbc.update("UPDATE provider_connections SET last_successful_job_sync_at = NULL WHERE id = ?", connection);

        int updated = connections.recordSuccessfulJobSyncWithLease(connection, attackerToken);
        assertEquals(0, updated, "Token mismatch must return 0 rows updated");

        Map<String, Object> row = connRow();
        assertNull(row.get("last_successful_job_sync_at"), "last_successful_job_sync_at must not be updated by mismatched token");

        connections.releaseSyncLease(connection, ownerToken);
    }

    @Test
    void subsequentFailureInAlertOrStorage_keepsJobMilestoneIntact_whileRecordingConnectionError() {
        UUID token = UUID.randomUUID();
        connections.tryAcquireSyncLease(connection, token, 600L);
        jdbc.update("UPDATE provider_connections SET last_successful_sync_at = NULL, last_error = NULL WHERE id = ?", connection);

        // 1. Job sync phase succeeds
        int jobUpdated = connections.recordSuccessfulJobSyncWithLease(connection, token);
        assertEquals(1, jobUpdated);

        Map<String, Object> rowAfterJobs = connRow();
        Object jobMilestone = rowAfterJobs.get("last_successful_job_sync_at");
        assertNotNull(jobMilestone);

        // 2. Alert/Storage phase subsequently fails
        int failRecorded = connections.recordSyncResultWithLease(connection, token, false, "Alert sync HTTP 500 upstream error");
        assertEquals(1, failRecorded);

        Map<String, Object> rowAfterFailure = connRow();
        assertEquals("Alert sync HTTP 500 upstream error", rowAfterFailure.get("last_error"));
        assertNull(rowAfterFailure.get("last_successful_sync_at"), "Connection aggregate success must NOT be set");
        assertEquals(jobMilestone, rowAfterFailure.get("last_successful_job_sync_at"),
                "Job sync milestone must remain intact and NOT be cleared or overwritten by subsequent phase failure");

        // 3. Release lease upon cycle termination
        int rel = connections.releaseSyncLease(connection, token);
        assertEquals(1, rel);
        assertNull(connRow().get("sync_lease_owner"), "Lease owner must be cleared after releaseSyncLease");
    }
}
