package com.mspportal.application;

import com.mspportal.integrationcore.dto.MetricHistory;
import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.dto.NormalizedMetric;
import com.mspportal.integrationcore.entity.ProviderResourceMapping;
import com.mspportal.integrationcore.provider.MonitoringProvider;
import com.mspportal.monitoring.service.MetricHistorySync;
import com.mspportal.monitoring.service.MetricSliceWriter.Failure;
import com.mspportal.monitoring.service.MetricSliceWriter.Kind;
import com.mspportal.monitoring.service.MetricSliceWriter.Outcome;
import com.mspportal.monitoring.service.MetricSliceWriter.SliceFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lock contention, cancels and deadlines of the slice writer on real PostgreSQL (docs/THIET_KE_METRIC_1_PHUT.md §13, §16).
 * The writer itself is one of the sessions: holding the run row from a third session stops it at its last statement,
 * after it has taken the connection, mapping and device locks and upserted, so no SQL is copied into the test.
 * The start signal is a latch in the JVM, never a database lock, so it cannot be why a session waits.
 */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class MetricSliceConcurrencyPostgresTest extends SliceWriterPostgresFixture {

    private static final Logger log = LoggerFactory.getLogger(MetricSliceConcurrencyPostgresTest.class);
    private static final Set<String> ROW_LOCK_WAITS = Set.of("transactionid", "tuple");
    // these tests are about slices and cursors, not the lease (SyncCyclePostgresTest): no token, nothing to renew
    private static final MetricHistorySync.Lease NO_LEASE = new MetricHistorySync.Lease(null, () -> { });
    // NO KEY UPDATE: blocks the writer's UPDATE of the run row but not the FOR KEY SHARE its upsert takes through
    // device_metrics.sync_run_id, so the writer stops at its last statement, after the upsert
    private static final String HOLD_RUN = "SELECT id FROM provider_sync_runs WHERE id = ? FOR NO KEY UPDATE";

    @Autowired
    MetricHistorySync historySync;
    @Autowired
    com.mspportal.monitoring.service.SyncCycleStore cycleStore;
    @Autowired
    org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate namedJdbc;
    @Autowired
    org.springframework.transaction.PlatformTransactionManager transactionManager;

    private UUID mappingId() {
        return jdbc.queryForObject("SELECT id FROM provider_resource_mappings WHERE internal_resource_id = ?", UUID.class, device);
    }

    private CompletableFuture<Outcome> writeInBackground() {
        return CompletableFuture.supplyAsync(() -> writer.write(slice(Kind.ADVANCE, TEN, at("10:10:00"), null, false,
                snap("10:01:00", 1, 1, 1, 1), snap("10:02:00", 2, 1, 2, 2)), deadline()), SESSIONS);
    }

    /** Runs a statement in its own autocommit session and returns how long it took, and the rows it changed. */
    private CompletableFuture<long[]> timed(String sql, UUID id) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection c = dataSource.getConnection(); var st = c.prepareStatement(sql)) {
                st.setObject(1, id);
                long t2 = System.nanoTime();
                int rows = st.executeUpdate();
                return new long[]{TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2), rows};
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, SESSIONS);
    }

    /**
     * §13, deletes during a slice: the writer holds (a)(b)(c) and its upsert while it waits on the run row; the delete
     * waits for the writer, then succeeds once the writer has committed.
     */
    private long[] deleteDuringSlice(String deleteSql, UUID id) throws Exception {
        CompletableFuture<Void> runHolder = holding(HOLD_RUN, run, 2_000, false);
        CompletableFuture<Outcome> slice = writeInBackground();
        assertEquals("transactionid", waitingOn("UPDATE provider_sync_runs").get("locktype"), "writer stopped at its last statement");

        CompletableFuture<long[]> delete = timed(deleteSql, id);
        Map<String, Object> deleteWait = waitingOn("DELETE FROM");
        assertTrue(ROW_LOCK_WAITS.contains(String.valueOf(deleteWait.get("locktype"))), "delete waits on a row lock: " + deleteWait);

        runHolder.get(10, TimeUnit.SECONDS);
        Outcome outcome = slice.get(10, TimeUnit.SECONDS);
        long[] deleted = delete.get(10, TimeUnit.SECONDS);
        assertEquals(2, outcome.inserted(), "the slice committed");
        log.info("{}: waited {} ms for the slice, {} row(s)", deleteSql, deleted[0], deleted[1]);
        assertTrue(deleted[0] >= 500, "the delete had to wait for the slice: " + deleted[0] + " ms");
        return deleted;
    }

    @Test
    void mappingDeletedDuringASliceWaitsForIt() throws Exception {
        UUID mapping = mappingId();
        assertEquals(1, deleteDuringSlice("DELETE FROM provider_resource_mappings WHERE id = ?", mapping)[1]);
    }

    @Test
    void deviceDeletedDuringASliceWaitsAndTakesTheNewSnapshotsWithIt() throws Exception {
        assertEquals(1, deleteDuringSlice("DELETE FROM devices WHERE id = ?", device)[1]);
        assertEquals(0, snapshotCount(device));
    }

    @Test
    void connectionDeletedDuringASliceWaitsWithoutDeadlock() throws Exception {
        assertEquals(1, deleteDuringSlice("DELETE FROM provider_connections WHERE id = ?", connection)[1]);
    }

    /** §13, a slice during an uncommitted delete: it waits at the lock statement, then finds nothing and rolls back. */
    private SliceFailedException sliceDuringDelete(String deleteSql, UUID id, String waitsAt) throws Exception {
        CompletableFuture<Void> deleting = holding(deleteSql, id, 1_500, true);
        long started = System.nanoTime();
        CompletableFuture<Outcome> slice = writeInBackground();
        Map<String, Object> wait = waitingOn(waitsAt);
        assertTrue(ROW_LOCK_WAITS.contains(String.valueOf(wait.get("locktype"))), "slice waits on a row lock: " + wait);

        deleting.get(10, TimeUnit.SECONDS);
        CompletionException e = assertThrows(CompletionException.class, slice::join);
        long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        log.info("slice during {}: waited {} ms, then {}", deleteSql, tookMillis, e.getCause().getMessage());
        assertTrue(tookMillis >= 1_000, "the slice waited for the delete: " + tookMillis + " ms");
        return (SliceFailedException) e.getCause();
    }

    @Test
    void sliceDuringAMappingDeleteIsRefused() throws Exception {
        UUID mapping = mappingId();
        assertEquals(Failure.OWNERSHIP_LOST, sliceDuringDelete("DELETE FROM provider_resource_mappings WHERE id = ?", mapping,
                "SELECT id, metrics_synced_until FROM provider_resource_mappings").getFailure());
        assertEquals(0, snapshotCount(device));
    }

    @Test
    void sliceDuringADeviceDeleteLeavesNoSnapshot() throws Exception {
        assertEquals(Failure.OWNERSHIP_LOST, sliceDuringDelete("DELETE FROM devices WHERE id = ?", device,
                "SELECT CASE WHEN EXISTS").getFailure()); // the writer's device statement
        assertEquals(0, snapshotCount(device), "a deleted device never gets snapshots again");
    }

    @Test
    void sliceDuringAConnectionDeleteIsRefused() throws Exception {
        assertEquals(Failure.LEASE_LOST, sliceDuringDelete("DELETE FROM provider_connections WHERE id = ?", connection,
                "SELECT tenant_id FROM provider_connections").getFailure());
        assertEquals(0, snapshotCount(device));
    }

    /** Runs the slice while the device row is held, then does {@code action} to the waiting writer's backend. */
    private SliceFailedException interruptWaitingSlice(String action) throws Exception {
        CompletableFuture<Void> holder = holding("SELECT id FROM devices WHERE id = ? FOR UPDATE", device, 3_000, false);
        CompletableFuture<Outcome> slice = writeInBackground();
        Object pid = waitingOn("SELECT CASE WHEN EXISTS").get("pid"); // the writer's device statement
        jdbc.queryForObject("SELECT " + action + "(?)", Boolean.class, pid);
        ExecutionException e = assertThrows(ExecutionException.class, () -> slice.get(10, TimeUnit.SECONDS));
        holder.get(10, TimeUnit.SECONDS);
        return (SliceFailedException) e.getCause();
    }

    @Test
    void sliceCanceledFromOutsideIsNotRetried() throws Exception {
        SliceFailedException e = interruptWaitingSlice("pg_cancel_backend");
        assertEquals(Failure.CANCELED, e.getFailure(), "57014 before the deadline is someone else's cancel");
        assertEquals("57014", e.getSqlState());
        assertEquals(0, e.getLockRetries() + e.getTimeoutRetries());
        assertEquals(0, snapshotCount(device));
    }

    @Test
    void terminatedSessionIsNotRetried() throws Exception {
        SliceFailedException e = interruptWaitingSlice("pg_terminate_backend");
        assertEquals(Failure.SESSION_LOST, e.getFailure(), e.getMessage());
        assertNotNull(e.getSqlState());
        assertEquals(0, snapshotCount(device));
    }

    /** §13 counters: the first attempt upserts, then times out on the run row and rolls back; only the retry counts. */
    @Test
    void retryAfterARolledBackUpsertCountsTheSnapshotsOnce() throws Exception {
        CompletableFuture<Void> runHolder = holding(HOLD_RUN, run, 6_000, false);

        Outcome outcome = writer.write(slice(Kind.ADVANCE, TEN, at("10:10:00"), null, false,
                snap("10:01:00", 1, 1, 1, 1), snap("10:02:00", 2, 1, 2, 2)), deadline());

        runHolder.get(10, TimeUnit.SECONDS);
        assertEquals(1, outcome.lockRetries());
        assertEquals(2, outcome.inserted(), "the retry inserted again: the first upsert was rolled back");
        assertEquals(2, runRow().get("snapshots_inserted"), "one commit, counted once");
        assertEquals(2, snapshotCount(device));
        assertEquals(at("10:10:00"), cursor());
    }

    /** Three attempts of 5 s lock_timeout each, all blocked: two retries, then a lock failure (about 16 s). */
    @Test
    void threeLockTimeoutsFailTheSliceAfterTwoRetries() throws Exception {
        CompletableFuture<Void> holder = holding("SELECT id FROM devices WHERE id = ? FOR UPDATE", device, 17_000, false);

        SliceFailedException e = assertThrows(SliceFailedException.class, () -> writer.write(
                slice(Kind.ADVANCE, TEN, at("10:10:00"), null, false, snap("10:01:00", 1, 1, 1, 1)), deadline()));

        holder.get(20, TimeUnit.SECONDS);
        assertEquals(Failure.LOCK_CONFLICT, e.getFailure());
        assertEquals("55P03", e.getSqlState());
        assertEquals(2, e.getLockRetries());
        assertEquals(0, e.getTimeoutRetries());
        assertNull(cursor(), "the cursor stays at the start of the slice");
    }

    /** History every 10 minutes, the same each time it is read; a call can be made to fail. */
    static class TenMinuteProvider implements MonitoringProvider {
        final List<Instant> reads = new ArrayList<>();
        Instant failFrom;

        public MetricHistory getMetricHistory(UUID connectionId, Collection<String> hosts, Instant from, Instant to, Instant deadline,
                                              java.util.function.LongConsumer rowsRead) {
            reads.add(from);
            if (from.equals(failFrom)) {
                throw new IllegalStateException("history.get failed");
            }
            List<MetricSnapshot> snapshots = new ArrayList<>();
            for (Instant m = from.truncatedTo(ChronoUnit.HOURS); m.isBefore(to); m = m.plus(Duration.ofMinutes(10))) {
                Instant t = m.plusSeconds(30);
                if (!m.isBefore(from) && t.isBefore(to)) {
                    snapshots.add(new MetricSnapshot(m, t, List.of(NormalizedMetric.builder().metricName("CPU").value((double) (m.getEpochSecond() % 97))
                            .unit("%").build()), 1, m.getEpochSecond(), m.getEpochSecond() * 1000));
                }
            }
            Map<String, List<MetricSnapshot>> byHost = new HashMap<>();
            hosts.forEach(h -> byHost.put(h, snapshots));
            rowsRead.accept(snapshots.size());
            return new MetricHistory(byHost);
        }

        public String getProviderName() { return "FAKE"; }
        public boolean testConnection() { return true; }
        public List<Object> getSites() { return List.of(); }
        public List<Object> getDevices() { return List.of(); }
        public List<Object> getMetrics() { return List.of(); }
        public List<Object> getAlerts() { return List.of(); }
        public Object getSummary() { return Map.of(); }
    }

    private MetricHistorySync.Result syncOnce(MonitoringProvider provider, UUID runId) {
        ProviderResourceMapping mapping = new ProviderResourceMapping();
        mapping.setId(mappingId());
        mapping.setExternalResourceId(host);
        mapping.setInternalResourceId(device);
        mapping.setMetricsSyncedUntil(cursor());
        Instant far = Instant.now().plusSeconds(120);
        return historySync.sync(provider, connection, runId, NO_LEASE, List.of(mapping), Duration.ofMinutes(15), far, far);
    }

    /**
     * §13: a slice commits but its answer is lost (the session dies after COMMIT). The device stops safely in that run; a
     * slice still expecting the old cursor gets CURSOR_MOVED; the next run reads the real cursor and goes on without duplicates.
     */
    @Test
    void aCommitWhoseAnswerIsLostStopsSafelyAndTheNextRunGoesOn() {
        Instant m = writer.currentMinute();
        jdbc.update("UPDATE provider_resource_mappings SET metrics_synced_until = ? WHERE id = ?", Timestamp.from(m.minus(Duration.ofHours(3))), mappingId());
        com.mspportal.monitoring.service.MetricSliceWriter lossy = new com.mspportal.monitoring.service.MetricSliceWriter(namedJdbc, transactionManager) {
            boolean lost;

            @Override
            public Outcome write(com.mspportal.monitoring.service.MetricSliceWriter.Slice slice, Instant runDeadline, UUID leaseToken) {
                Outcome outcome = super.write(slice, runDeadline, leaseToken);
                if (slice.kind() == Kind.ADVANCE && !lost) {
                    lost = true;
                    throw new SliceFailedException(Failure.SESSION_LOST, "08006", "connection lost after COMMIT", null, false, 0, 0);
                }
                return outcome;
            }
        };
        TenMinuteProvider provider = new TenMinuteProvider();
        new MetricHistorySync(lossy).sync(provider, connection, run, NO_LEASE, List.of(mappingNow()), Duration.ofMinutes(15),
                Instant.now().plusSeconds(120), Instant.now().plusSeconds(120));

        Instant committed = m.minus(Duration.ofHours(2));
        assertEquals(committed, cursor(), "slice 1 did commit although the run saw an error");
        SliceFailedException moved = assertThrows(SliceFailedException.class, () -> writer.write(
                new com.mspportal.monitoring.service.MetricSliceWriter.Slice(connection, host, device, run, Kind.ADVANCE,
                        committed, committed.plus(Duration.ofHours(1)), m.minus(Duration.ofHours(3)), List.of(), false), deadline()));
        assertEquals(Failure.CURSOR_MOVED, moved.getFailure(), "a slice that still expects the old cursor stops");

        UUID secondRun = UUID.randomUUID();
        insertRun(secondRun, TENANT, connection);
        historySync.sync(provider, connection, secondRun, NO_LEASE, List.of(mappingNow()), Duration.ofMinutes(15),
                Instant.now().plusSeconds(120), Instant.now().plusSeconds(120));

        assertEquals(m, cursor(), "the next run read the real cursor and caught up");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) - count(DISTINCT minute_bucket) FROM device_metrics WHERE device_id = ?",
                Integer.class, device), "no duplicate minutes");
    }

    private ProviderResourceMapping mappingNow() {
        ProviderResourceMapping mapping = new ProviderResourceMapping();
        mapping.setId(mappingId());
        mapping.setExternalResourceId(host);
        mapping.setInternalResourceId(device);
        mapping.setMetricsSyncedUntil(cursor());
        return mapping;
    }

    /**
     * §13: a session that stays idle inside a transaction longer than idle_in_transaction_session_timeout is cut by
     * PostgreSQL; the error that follows is one the writer classes as SESSION_LOST (MetricSliceWriterTest has the table).
     */
    @Test
    void idleInTransactionTimeoutCutsTheSession() throws Exception {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (var st = c.createStatement()) {
                st.execute("SET LOCAL idle_in_transaction_session_timeout = '1s'");
            }
            Thread.sleep(1_800);
            java.sql.SQLException e = assertThrows(java.sql.SQLException.class, () -> {
                try (var st = c.createStatement()) {
                    st.execute("SELECT 1");
                }
            });
            assertTrue(Set.of("25P03", "08006", "08003", "57P01").contains(e.getSQLState()), "SQLSTATE " + e.getSQLState());
        }
    }

    /** §13 slice scenarios end to end: phase 2 slice 2 fails, slice 1 stays; the next run resumes at slice 2. */
    @Test
    void backfillResumesAtTheSliceThatFailed() {
        Instant m = writer.currentMinute();
        jdbc.update("UPDATE provider_resource_mappings SET metrics_synced_until = ? WHERE id = ?",
                Timestamp.from(m.minus(Duration.ofHours(3))), mappingId());
        TenMinuteProvider provider = new TenMinuteProvider();
        provider.failFrom = m.minus(Duration.ofHours(2)); // the second backfill slice reads from its own start

        syncOnce(provider, run);

        Instant sliceTwo = m.minus(Duration.ofHours(2));
        assertEquals(sliceTwo, cursor(), "the cursor stops at the start of the failed slice");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM device_metrics WHERE device_id = ? AND minute_bucket >= ? AND minute_bucket < ?",
                Integer.class, device, Timestamp.from(sliceTwo), Timestamp.from(sliceTwo.plus(Duration.ofHours(1)))), "nothing of slice 2");
        assertEquals(6, jdbc.queryForObject("SELECT count(*) FROM device_metrics WHERE device_id = ? AND minute_bucket >= ? AND minute_bucket < ?",
                Integer.class, device, Timestamp.from(sliceTwo.minus(Duration.ofHours(1))), Timestamp.from(sliceTwo)), "slice 1 stays");

        UUID secondRun = UUID.randomUUID();
        insertRun(secondRun, TENANT, connection);
        provider.failFrom = null;
        syncOnce(provider, secondRun);

        assertEquals(sliceTwo.minus(Duration.ofMinutes(10)), provider.reads.get(provider.reads.size() - 2),
                "the resumed range re-reads the last 10 minutes of slice 1");
        assertEquals(m, cursor(), "two hours later the device has caught up");
        Map<String, Object> counters = runRow(secondRun);
        assertTrue(((Number) counters.get("snapshots_unchanged")).intValue() >= 1, "the recompute range found what slice 1 wrote");
        assertEquals(0, counters.get("recomputed_minutes_changed"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) - count(DISTINCT minute_bucket) FROM device_metrics WHERE device_id = ?",
                Integer.class, device), "no duplicate minutes");
    }
}
