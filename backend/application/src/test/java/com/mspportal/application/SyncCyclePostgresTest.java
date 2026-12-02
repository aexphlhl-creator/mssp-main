package com.mspportal.application;

import com.mspportal.monitoring.service.MetricSliceWriter.Failure;
import com.mspportal.monitoring.service.MetricSliceWriter.Kind;
import com.mspportal.monitoring.service.MetricSliceWriter.Outcome;
import com.mspportal.monitoring.service.MetricSliceWriter.Slice;
import com.mspportal.monitoring.service.MetricSliceWriter.SliceFailedException;
import com.mspportal.monitoring.service.LeaseLostException;
import com.mspportal.monitoring.service.SyncCycleStore;
import com.mspportal.monitoring.service.SyncCycleStore.Cycle;
import com.mspportal.integrationcore.entity.ProviderSyncRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Minute claim, lease and end of run on real PostgreSQL (docs/THIET_KE_METRIC_1_PHUT.md §9; §13 "Kịch bản lease",
 * "Kịch bản kết thúc lượt", acceptance of step C). Two lease tokens in one JVM play two backends.
 */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class SyncCyclePostgresTest extends SliceWriterPostgresFixture {

    private static final Logger log = LoggerFactory.getLogger(SyncCyclePostgresTest.class);

    @Autowired
    SyncCycleStore cycles;
    @Autowired
    com.mspportal.integrationcore.repository.ProviderConnectionRepository connections;
    @Autowired
    org.springframework.transaction.PlatformTransactionManager txm;

    @BeforeEach
    void noRunLeftOver() {
        jdbc.update("UPDATE provider_sync_runs SET status = 'COMPLETED' WHERE id = ?", run); // the fixture's run is not a dead owner's
    }

    private Map<String, Object> connRow() {
        return jdbc.queryForMap("SELECT sync_lease_owner, sync_lease_until, hosts_synced_at, last_scheduled_minute, cycles_missed, "
                + "cycles_skipped_busy, cycles_abandoned, last_error, last_sync_at FROM provider_connections WHERE id = ?", connection);
    }

    private String status(UUID runId) {
        return jdbc.queryForObject("SELECT status FROM provider_sync_runs WHERE id = ?", String.class, runId);
    }

    private void expireLease() {
        jdbc.update("UPDATE provider_connections SET sync_lease_until = clock_timestamp() - interval '1 second' WHERE id = ?", connection);
    }

    /** Stands for "the next minute": the claim only takes a minute later than the last one claimed. */
    private void nextMinute() {
        jdbc.update("UPDATE provider_connections SET last_scheduled_minute = last_scheduled_minute - interval '1 minute' WHERE id = ?", connection);
    }

    /** Tests that need both claims in one real minute start away from its end. */
    private void awayFromMinuteEnd() throws InterruptedException {
        double second = jdbc.queryForObject("SELECT extract(second FROM clock_timestamp())", Double.class);
        if (second > 50) {
            Thread.sleep((long) ((61 - second) * 1000));
        }
    }

    private String hostname() {
        return jdbc.queryForObject("SELECT hostname FROM devices WHERE id = ?", String.class, device);
    }

    /** One group of a run's writes, fenced as MonitoringSyncService.fenced does: the lease check first, in the same transaction. */
    private void fencedWrite(Cycle owner, String hostname, java.util.concurrent.CountDownLatch locked, java.util.concurrent.CountDownLatch release) {
        new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(tx -> {
            if (!cycles.holdLease(connection, owner.token())) {
                throw new LeaseLostException("lease lost before writing");
            }
            jdbc.update("UPDATE devices SET hostname = ? WHERE id = ?", hostname, device);
            locked.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private Cycle start() {
        return cycles.startCycle(connection, () -> false).orElseThrow();
    }

    /** What a run measured in memory, as MonitoringSyncService hands it to finishCycle. */
    private static ProviderSyncRun end(String status, String error) {
        ProviderSyncRun measured = new ProviderSyncRun();
        measured.setStatus(status);
        measured.setErrorMessage(error);
        measured.setObjectsFetched(3);
        measured.setObjectsUpdated(3);
        measured.setObjectsCreated(0);
        measured.setObjectsFailed(0);
        measured.setHostsNotImported(0);
        return measured;
    }

    private Slice sliceOf(Cycle cycle, boolean phase1) {
        return new Slice(connection, host, device, cycle.runId(), Kind.REFRESH_ONLY, TEN, at("10:05:00"), null,
                List.of(snap("10:01:00", 1, 1, 1, 1)), phase1);
    }

    // --- fencing every write of a run (§9): the lease check and the writes share one transaction ---

    @Test
    void aWriteInFlightHoldsOffATakeoverAndAfterTheTakeoverTheOldOwnerWritesNothing() throws Exception {
        Cycle a = start();
        nextMinute(); // so B's claim of the minute really needs the connection row

        // phase 1: A's write holds the lease; B has to wait for it, and A's write commits whole
        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        CompletableFuture<Void> aWrite = CompletableFuture.runAsync(() -> fencedWrite(a, "written-by-a", locked, release), SESSIONS);
        assertTrue(locked.await(5, TimeUnit.SECONDS));
        CompletableFuture<Optional<Cycle>> bWhileAWrites = CompletableFuture.supplyAsync(() -> cycles.startCycle(connection, () -> false), SESSIONS);
        waitingOn("WITH t AS MATERIALIZED"); // B's claim waits on the row A's write transaction holds
        assertFalse(bWhileAWrites.isDone());
        release.countDown();
        aWrite.get(10, TimeUnit.SECONDS);
        assertTrue(bWhileAWrites.get(10, TimeUnit.SECONDS).isEmpty(), "A's lease is still valid: B skips this minute");
        assertEquals("written-by-a", hostname());

        // phase 2: A's lease runs out and B takes over; A's next write is refused and changes nothing
        expireLease();
        nextMinute();
        Cycle b = start();
        assertNotEquals(a.token(), b.token());
        java.util.concurrent.CountDownLatch never = new java.util.concurrent.CountDownLatch(1);
        assertThrows(LeaseLostException.class, () -> fencedWrite(a, "written-by-a-after-takeover", never, never));
        assertEquals("written-by-a", hostname(), "nothing of A's refused transaction is left");
        assertEquals("ABANDONED", status(a.runId()), "B's takeover ended A's run; A cannot end it with its old token");
        assertFalse(cycles.finishCycle(connection, a, end("FAILED", "lease lost"), false, false));
        assertEquals("ABANDONED", status(a.runId()));
        assertTrue(cycles.holdLease(connection, b.token()), "B holds the lease");
    }

    private Map<String, Object> retry(UUID mapping) {
        return jdbc.queryForMap("SELECT metrics_retry_minutes, metrics_retry_after, metrics_items_fingerprint FROM provider_resource_mappings WHERE id = ?", mapping);
    }

    @Test
    void anOwnerWhoseLeaseWasTakenCannotTouchTheMetricBackOff() {
        Cycle a = start();
        UUID mapping = jdbc.queryForObject("SELECT id FROM provider_resource_mappings WHERE internal_resource_id = ?", UUID.class, device);
        jdbc.update("UPDATE provider_resource_mappings SET metrics_retry_minutes = 10, metrics_retry_after = clock_timestamp() + interval '10 minutes', "
                + "metrics_items_fingerprint = 5 WHERE id = ?", mapping);
        Map<String, Object> before = retry(mapping);

        expireLease();
        nextMinute();
        Cycle b = start(); // B takes over

        assertThrows(LeaseLostException.class, () -> writer.backOffMetrics(mapping, 9L, a.token()));
        assertThrows(LeaseLostException.class, () -> writer.resetMetricsBackoff(mapping, a.token()));
        assertEquals(before, retry(mapping), "A changed nothing");

        writer.resetMetricsBackoff(mapping, b.token()); // the owner still may
        assertEquals(0, retry(mapping).get("metrics_retry_minutes"));
    }

    // --- claiming the minute (§9 "Thứ tự một lượt", acceptance: two backends, one minute) ---

    @Test
    void twoBackendsClaimingTheSameMinuteOneWinsAndNothingIsCountedTwice() throws Exception {
        awayFromMinuteEnd();
        CompletableFuture<Optional<Cycle>> a = CompletableFuture.supplyAsync(() -> cycles.startCycle(connection, () -> false), SESSIONS);
        CompletableFuture<Optional<Cycle>> b = CompletableFuture.supplyAsync(() -> cycles.startCycle(connection, () -> false), SESSIONS);

        int won = (a.get(10, TimeUnit.SECONDS).isPresent() ? 1 : 0) + (b.get(10, TimeUnit.SECONDS).isPresent() ? 1 : 0);

        assertEquals(1, won);
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM provider_sync_runs WHERE provider_connection_id = ? AND lease_token IS NOT NULL",
                Integer.class, connection));
        Map<String, Object> c = connRow();
        assertEquals(0, c.get("cycles_missed"));
        assertEquals(0, c.get("cycles_skipped_busy"), "losing the claim counts nothing");
        assertEquals(0, c.get("cycles_abandoned"));
    }

    @Test
    void missedMinutesAreCountedButNotTheFirstTime() {
        Cycle first = start();
        assertEquals(0, connRow().get("cycles_missed"), "no previous minute: nothing to count");
        cycles.finishCycle(connection, first, end("COMPLETED", null), true, false);

        jdbc.update("UPDATE provider_connections SET last_scheduled_minute = last_scheduled_minute - interval '3 minutes' WHERE id = ?", connection);
        start();

        assertEquals(2, connRow().get("cycles_missed"), "three minutes since the last claim: two were not claimed");
    }

    /** Busy here, or the lease held by another backend: the cycle is skipped, and that backend's run is left alone. */
    @Test
    void busyOrLeasedElsewhereSkipsTheCycleWithoutTouchingTheOtherRun() {
        assertTrue(cycles.startCycle(connection, () -> true).isEmpty());
        assertEquals(1, connRow().get("cycles_skipped_busy"));
        assertNull(connRow().get("sync_lease_owner"), "a busy cycle takes no lease");

        Cycle other = cycles.startManualRun(connection).orElseThrow(); // another backend's run, lease valid
        nextMinute();
        assertTrue(cycles.startCycle(connection, () -> false).isEmpty());

        assertEquals(2, connRow().get("cycles_skipped_busy"));
        assertEquals("RUNNING", status(other.runId()), "a restarted backend never marks a run whose lease is still valid");
        assertEquals(0, connRow().get("cycles_abandoned"));
    }

    @Test
    void theHostStepRunsEveryFiveMinutes() {
        Cycle first = start();
        assertEquals("FULL", first.kind(), "hosts never synced");
        cycles.finishCycle(connection, first, end("COMPLETED", null), true, true);
        assertEquals(first.minute(), ((Timestamp) connRow().get("hosts_synced_at")).toInstant(), "hosts_synced_at = M of the run");

        jdbc.update("UPDATE provider_connections SET hosts_synced_at = ? WHERE id = ?", Timestamp.from(first.minute().minusSeconds(4 * 60)), connection);
        nextMinute();
        Cycle fast = start();
        assertEquals("FAST", fast.kind());
        cycles.finishCycle(connection, fast, end("COMPLETED", null), true, false);

        jdbc.update("UPDATE provider_connections SET hosts_synced_at = last_scheduled_minute - interval '5 minutes' WHERE id = ?", connection);
        nextMinute();
        assertEquals("FULL", start().kind(), "exactly five minutes ago is due");
    }

    /** A scope saved with other groups: the next minute reads the hosts, and a FAST run in flight does not undo it (it wrote no host step). */
    @Test
    void aSavedScopeMakesTheNextMinuteAHostStep() {
        cycles.finishCycle(connection, start(), end("COMPLETED", null), true, true);
        nextMinute();
        Cycle fast = start();
        assertEquals("FAST", fast.kind());

        connections.forgetHostStep(connection);
        cycles.finishCycle(connection, fast, end("COMPLETED", null), true, false);
        nextMinute();

        assertEquals("FULL", start().kind());
    }

    @Test
    void syncNowTakesTheLeaseAsAFullRunOrGetsNothing() {
        Cycle manual = cycles.startManualRun(connection).orElseThrow();
        assertEquals("FULL", manual.kind());
        assertEquals(manual.token(), jdbc.queryForObject("SELECT lease_token FROM provider_sync_runs WHERE id = ?", UUID.class, manual.runId()));

        assertTrue(cycles.startManualRun(connection).isEmpty(), "lease taken: the API answers 409");
    }

    // --- §13 "Kịch bản lease" ---

    @Test
    void anExpiredLeaseIsLostEvenWithoutANewOwner() {
        Cycle a = start();
        expireLease();

        assertFalse(cycles.renewLease(connection, a.token()));
        SliceFailedException e = assertThrows(SliceFailedException.class, () -> writer.write(
                new Slice(connection, host, device, a.runId(), Kind.ADVANCE, TEN, at("10:10:00"), null, List.of(snap("10:01:00", 1, 1, 1, 1)), false),
                deadline(), a.token()));
        assertEquals(Failure.LEASE_LOST, e.getFailure());
        assertNull(cursor(), "rolled back: the cursor did not move");
        assertEquals(0, snapshotCount(device));

        assertTrue(cycles.finishCycle(connection, a, end("FAILED", "lease lost"), false, false), "still the owner on record: it may end its own run");
        assertEquals("FAILED", status(a.runId()));
        assertEquals("lease lost", connRow().get("last_error"));
        assertNull(connRow().get("sync_lease_owner"));
    }

    @Test
    void aNewOwnerAbandonsTheOldRunAndTheOldOwnerCanNeitherWriteNorEndItNorReleaseTheLease() {
        Cycle a = start();
        expireLease();
        nextMinute();

        Cycle b = start();

        assertEquals("ABANDONED", status(a.runId()));
        assertEquals(1, connRow().get("cycles_abandoned"));
        assertFalse(cycles.renewLease(connection, a.token()));
        assertEquals(Failure.LEASE_LOST, assertThrows(SliceFailedException.class,
                () -> writer.write(sliceOf(a, true), deadline(), a.token())).getFailure());

        ProviderSyncRun counters = end("COMPLETED", null);
        counters.setLockRetries(2);
        counters.setLockFailures(1);
        counters.setHistoryRowsRead(500);
        counters.setPhase1Ms(1234L);
        counters.setDevicesFailed(1);
        counters.setBackfillPending(2);
        counters.setOldestGapAt(Instant.parse("2026-10-16T03:25:00Z"));
        assertFalse(cycles.finishCycle(connection, a, counters, true, true));

        Map<String, Object> runA = runRow(a.runId());
        assertEquals("ABANDONED", runA.get("status"), "the old owner never overwrites ABANDONED");
        assertEquals(2, runA.get("lock_retries"), "its event counters are kept all the same");
        assertEquals(1234L, runA.get("phase1_ms"));
        assertEquals(500L, runA.get("history_rows_read"));
        assertEquals(2, runA.get("backfill_pending"), "written with the event counters (§9)");
        assertEquals(Instant.parse("2026-10-16T03:25:00Z"), ((Timestamp) runA.get("oldest_gap_at")).toInstant());
        assertEquals(b.token(), connRow().get("sync_lease_owner"), "the new owner's lease is untouched");
        assertEquals(1, connRow().get("cycles_abandoned"), "counted exactly once");
        assertTrue(cycles.renewLease(connection, b.token()));
    }

    /**
     * The lease expires while a write holds the connection lock: the write commits; the other backend waits for it,
     * then takes the lease and abandons the old run; the old owner's next renewal fails. The committed phase 1 slice
     * keeps its max_lag_seconds; phase1_ms arrives with the old owner's end of run.
     */
    @Test
    void aLeaseExpiringDuringAWriteLetsTheWriteCommitAndTheNextOwnerWait() throws Exception {
        Cycle a = start();
        nextMinute(); // before the write takes the connection lock
        jdbc.update("UPDATE provider_connections SET sync_lease_until = clock_timestamp() + interval '2 seconds' WHERE id = ?", connection);
        CompletableFuture<Void> runHolder = holding("SELECT id FROM provider_sync_runs WHERE id = ? FOR NO KEY UPDATE", a.runId(), 3_500, false);
        CompletableFuture<Outcome> write = CompletableFuture.supplyAsync(() -> writer.write(sliceOf(a, true), deadline(), a.token()), SESSIONS);
        Thread.sleep(2_500); // the write holds the connection; the lease is now past its time

        long t2 = System.nanoTime();
        CompletableFuture<Optional<Cycle>> b = CompletableFuture.supplyAsync(() -> cycles.startCycle(connection, () -> false), SESSIONS);
        Optional<Cycle> taken = b.get(15, TimeUnit.SECONDS);
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2);
        runHolder.get(10, TimeUnit.SECONDS);

        assertEquals(1, write.get(10, TimeUnit.SECONDS).inserted(), "the write that held the lock committed");
        assertTrue(taken.isPresent(), "then the other backend took the expired lease");
        log.info("next owner waited {} ms for the write to commit", waited);
        assertTrue(waited >= 500, "it had to wait for the commit: " + waited + " ms");
        assertEquals("ABANDONED", status(a.runId()));
        assertFalse(cycles.renewLease(connection, a.token()));
        assertTrue(runRow(a.runId()).get("max_lag_seconds") != null, "the committed phase 1 slice kept its lag");

        ProviderSyncRun lost = end("FAILED", "lease lost");
        lost.setPhase1Ms(900L);
        cycles.finishCycle(connection, a, lost, false, false);
        assertEquals(900L, runRow(a.runId()).get("phase1_ms"));
        assertEquals("ABANDONED", status(a.runId()));
    }

    @Test
    void aLeaseExpiredBeforeTheWriteIsRefusedAtTheConnectionLock() {
        Cycle a = start();
        expireLease();

        assertEquals(Failure.LEASE_LOST, assertThrows(SliceFailedException.class,
                () -> writer.write(sliceOf(a, false), deadline(), a.token())).getFailure());
        assertEquals(0, snapshotCount(device));
        assertNull(cursor());
    }

    @Test
    void aValidLeaseWritesNormally() {
        Cycle a = start();
        assertTrue(cycles.renewLease(connection, a.token()));
        assertEquals(1, writer.write(sliceOf(a, false), deadline(), a.token()).inserted());
    }

    // --- §13 "Kịch bản kết thúc lượt" ---

    @Test
    void theOwnerEndsFirstThenTheNextOwnerHasNothingToAbandon() {
        Cycle a = start();
        assertTrue(cycles.finishCycle(connection, a, end("COMPLETED", null), true, false));
        nextMinute();

        Cycle b = start();

        assertEquals("COMPLETED", status(a.runId()));
        assertEquals(0, connRow().get("cycles_abandoned"));
        assertEquals(b.token(), connRow().get("sync_lease_owner"));
    }

    private static final String ENDING = "SELECT sync_lease_owner FROM provider_connections";
    private static final String TAKEOVER = "WITH t AS MATERIALIZED";

    /**
     * §13 "Kịch bản kết thúc lượt", both orders forced: a third session holds the connection row, the first contender
     * queues behind it, then the second; PostgreSQL grants the row lock in that order. No deadlock either way.
     */
    private void raceInOrder(boolean endingFirst) throws Exception {
        Cycle a = start();
        expireLease();
        nextMinute();
        CompletableFuture<Void> gate = holding("SELECT id FROM provider_connections WHERE id = ? FOR NO KEY UPDATE", connection, 2_000, false);
        long started = System.nanoTime();
        CompletableFuture<Boolean> ending;
        CompletableFuture<Optional<Cycle>> takeover;
        if (endingFirst) {
            ending = CompletableFuture.supplyAsync(() -> cycles.finishCycle(connection, a, end("COMPLETED", null), true, false), SESSIONS);
            waitingOn(ENDING);
            takeover = CompletableFuture.supplyAsync(() -> cycles.startCycle(connection, () -> false), SESSIONS);
            waitingOn(TAKEOVER);
        } else {
            takeover = CompletableFuture.supplyAsync(() -> cycles.startCycle(connection, () -> false), SESSIONS);
            waitingOn(TAKEOVER);
            ending = CompletableFuture.supplyAsync(() -> cycles.finishCycle(connection, a, end("COMPLETED", null), true, false), SESSIONS);
            waitingOn(ENDING);
        }

        boolean aStillOwned = ending.get(15, TimeUnit.SECONDS);
        long endedAfter = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        Optional<Cycle> b = takeover.get(15, TimeUnit.SECONDS);
        long tookOverAfter = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        gate.get(10, TimeUnit.SECONDS);
        log.info("{} first: old owner's end done after {} ms, takeover after {} ms", endingFirst ? "ending" : "takeover", endedAfter, tookOverAfter);

        assertTrue(b.isPresent(), "the lease had expired, so the takeover succeeds");
        assertEquals(b.get().token(), connRow().get("sync_lease_owner"));
        assertNotEquals(a.token(), b.get().token());
        if (endingFirst) {
            assertTrue(aStillOwned, "nobody had taken the lease yet: the old owner ends its own run");
            assertEquals("COMPLETED", status(a.runId()));
            assertEquals(0, connRow().get("cycles_abandoned"), "no RUNNING run left to abandon");
        } else {
            assertFalse(aStillOwned, "the owner changed: the old owner neither ends the run nor releases the lease");
            assertEquals("ABANDONED", status(a.runId()));
            assertEquals(1, connRow().get("cycles_abandoned"));
        }
    }

    @Test
    void oldOwnerEndingFirstThenTakeover() throws Exception {
        raceInOrder(true);
    }

    @Test
    void takeoverFirstThenOldOwnerEnding() throws Exception {
        raceInOrder(false);
    }
}
