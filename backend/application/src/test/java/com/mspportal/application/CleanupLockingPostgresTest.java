package com.mspportal.application;

import com.mspportal.monitoring.service.DeviceMetricCleanupService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The nightly cleanups on real PostgreSQL (§16): one device per transaction, the device locked first, one retry on 40P01. */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class CleanupLockingPostgresTest extends SliceWriterPostgresFixture {

    @Autowired
    DeviceMetricCleanupService metricCleanup;
    @Autowired
    com.mspportal.integrationcore.service.ProviderRawDataCleanupService rawCleanup;
    @Autowired
    com.mspportal.integrationcore.service.ProviderSyncHistoryCleanupService historyCleanup;
    @Autowired
    com.mspportal.integrationcore.controller.ProviderConnectionController connections;
    @Autowired
    com.mspportal.monitoring.service.DeviceLocks deviceLocks;
    @Autowired
    org.springframework.transaction.PlatformTransactionManager txm;

    private static final Instant OLD = Instant.now().minus(31, ChronoUnit.DAYS);
    private static final Instant RECENT = Instant.now().minus(1, ChronoUnit.DAYS);

    private UUID raw(Instant collected) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO provider_raw_data (id, tenant_id, provider_connection_id, provider_type, provider_name, resource_type, "
                + "provider_object_id, collected_at) VALUES (?, ?, ?, 'MONITORING', 'ZABBIX', 'ALERT', 'e1', ?)", id, TENANT, connection, utc(collected));
        return id;
    }

    /**
     * Pins a raw row with a reference that has no ON DELETE, as one added later would be (V44 made V13's references SET
     * NULL, so nothing in the schema pins a row any more): the batch holding it fails to delete.
     */
    private void pin(UUID raw) {
        jdbc.execute("CREATE TABLE IF NOT EXISTS test_raw_pin (raw_id UUID REFERENCES provider_raw_data(id))");
        jdbc.update("INSERT INTO test_raw_pin VALUES (?)", raw);
    }

    private void unpin() {
        jdbc.execute("DROP TABLE IF EXISTS test_raw_pin");
    }

    private UUID runStarted(Instant started) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO provider_sync_runs (id, tenant_id, provider_connection_id, started_at, status) VALUES (?, ?, ?, ?, 'COMPLETED')",
                id, TENANT, connection, utc(started));
        return id;
    }

    private UUID alert(UUID dev, UUID rawRef, UUID runRef) {
        return jdbc.queryForObject("INSERT INTO alerts (tenant_id, device_id, type, severity, title, status, raw_data_reference, sync_run_id, "
                + "provider_connection_id) VALUES (?, ?, 'DEVICE_OFFLINE', 'CRITICAL', 'pg-test', 'OPEN', ?, ?, ?) RETURNING id",
                UUID.class, TENANT, dev, rawRef, runRef, connection);
    }

    private Object column(String table, String column, UUID id) {
        List<java.util.Map<String, Object>> rows = jdbc.queryForList("SELECT " + column + " FROM " + table + " WHERE id = ?", id);
        return rows.isEmpty() ? "GONE" : rows.get(0).get(column); // a NULL value is null, a missing row is "GONE"
    }

    private List<UUID> twoDevices() {
        List<UUID> ids = Stream.generate(UUID::randomUUID).limit(2).sorted(Comparator.comparing(UUID::toString)).toList();
        ids.forEach(id -> insertDevice(id, TENANT));
        return ids;
    }

    @Test
    void rawDataCleanupClearsOnlyOldReferencesThenDeletesOnlyOldRows() {
        UUID oldRaw = raw(OLD), recentRaw = raw(RECENT);
        UUID onOld = alert(device, oldRaw, null), onRecent = alert(device, recentRaw, null);

        rawCleanup.cleanupOldData();

        assertEquals(null, column("alerts", "raw_data_reference", onOld), "the alert stays, its old reference is cleared");
        assertEquals(recentRaw, column("alerts", "raw_data_reference", onRecent));
        assertEquals("GONE", column("provider_raw_data", "id", oldRaw));
        assertEquals(recentRaw, column("provider_raw_data", "id", recentRaw));
    }

    @Test
    void syncHistoryCleanupClearsOldRunReferencesThenDeletesOldErrorsAndRuns() {
        UUID oldRun = runStarted(OLD), recentRun = runStarted(RECENT);
        jdbc.update("INSERT INTO provider_errors (sync_run_id, error_type) VALUES (?, 'HOSTS'), (?, 'HOSTS')", oldRun, recentRun);
        UUID onOld = alert(device, null, oldRun), onRecent = alert(device, null, recentRun);
        UUID oldSnapshot = snapshot(device, OLD);
        jdbc.update("UPDATE device_metrics SET sync_run_id = ? WHERE id = ?", oldRun, oldSnapshot);

        historyCleanup.cleanupOldRuns();

        assertEquals(null, column("alerts", "sync_run_id", onOld));
        assertEquals(recentRun, column("alerts", "sync_run_id", onRecent));
        assertEquals(null, column("device_metrics", "sync_run_id", oldSnapshot), "the snapshot stays (its own cleanup removes it)");
        assertEquals("GONE", column("provider_sync_runs", "id", oldRun));
        assertEquals(recentRun, column("provider_sync_runs", "id", recentRun));
        assertEquals(List.of(recentRun), jdbc.queryForList("SELECT sync_run_id FROM provider_errors WHERE sync_run_id IN (?, ?)", UUID.class, oldRun, recentRun));
    }

    /** A sync alert group holds two devices and their alerts; the raw data cleanup waits for the devices, then finishes. */
    @Test
    void rawDataCleanupWaitsForASyncAlertGroupInsteadOfDeadlocking() throws Exception {
        List<UUID> devices = twoDevices();
        UUID oldRaw = raw(OLD);
        UUID a1 = alert(devices.get(0), oldRaw, null), a2 = alert(devices.get(1), oldRaw, null);
        CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1);
        CompletableFuture<Void> sync = CompletableFuture.runAsync(() -> new org.springframework.transaction.support.TransactionTemplate(txm)
                .executeWithoutResult(tx -> {
                    deviceLocks.lockInOrder(List.of(devices.get(1), devices.get(0)));
                    jdbc.update("UPDATE alerts SET status = 'ACKNOWLEDGED' WHERE id IN (?, ?)", a2, a1);
                    locked.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }), SESSIONS);
        assertTrue(locked.await(5, TimeUnit.SECONDS));

        CompletableFuture<Void> cleanup = CompletableFuture.runAsync(rawCleanup::cleanupOldData, SESSIONS);
        waitingOn("SELECT id FROM devices WHERE id"); // it asks for the device before touching any alert
        release.countDown();
        sync.get(10, TimeUnit.SECONDS);
        cleanup.get(10, TimeUnit.SECONDS);
        assertEquals("ACKNOWLEDGED", column("alerts", "status", a1));
        assertEquals(null, column("alerts", "raw_data_reference", a1));
        assertEquals(null, column("alerts", "raw_data_reference", a2));
        assertEquals("GONE", column("provider_raw_data", "id", oldRaw));
    }

    /** Control: clearing the references without the device locks, as the foreign key did, against the same sync group. */
    @Test
    void withoutTheDeviceLocksTheSameClearingDeadlocks() throws Exception {
        List<UUID> devices = twoDevices();
        UUID oldRaw = raw(OLD);
        UUID a1 = alert(devices.get(0), oldRaw, null), a2 = alert(devices.get(1), oldRaw, null);
        CountDownLatch a1Held = new CountDownLatch(1), syncHoldsA2 = new CountDownLatch(1);
        CompletableFuture<Void> unorderedCleanup = CompletableFuture.runAsync(() -> new org.springframework.transaction.support.TransactionTemplate(txm)
                .executeWithoutResult(tx -> {
                    jdbc.update("UPDATE alerts SET raw_data_reference = NULL WHERE id = ?", a1);
                    a1Held.countDown();
                    try {
                        assertTrue(syncHoldsA2.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    jdbc.update("UPDATE alerts SET raw_data_reference = NULL WHERE id = ?", a2);
                }), SESSIONS);
        assertTrue(a1Held.await(5, TimeUnit.SECONDS));
        CompletableFuture<Void> sync = CompletableFuture.runAsync(() -> new org.springframework.transaction.support.TransactionTemplate(txm)
                .executeWithoutResult(tx -> {
                    deviceLocks.lockInOrder(devices);
                    jdbc.update("UPDATE alerts SET status = 'ACKNOWLEDGED' WHERE id = ?", a2);
                    syncHoldsA2.countDown();
                    jdbc.update("UPDATE alerts SET status = 'ACKNOWLEDGED' WHERE id = ?", a1);
                }), SESSIONS);

        int deadlocked = 0;
        for (CompletableFuture<Void> side : List.of(unorderedCleanup, sync)) {
            try {
                side.get(15, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                assertEquals("40P01", com.mspportal.common.db.DeadlockRetry.sqlState(e), e.getCause().toString());
                deadlocked++;
            }
        }
        assertEquals(1, deadlocked);
    }

    /** A raw data row that a reference without ON DELETE still points at (see pin) stops the run. */
    @Test
    void aRawDataBatchStillReferencedIsRolledBackAndStopsTheRun() {
        UUID pinned = raw(OLD), free = raw(OLD);
        pin(pinned);
        try {
            rawCleanup.cleanupOldData(); // no exception: the job logs INCOMPLETE and returns

            assertEquals(pinned, column("provider_raw_data", "id", pinned));
            assertEquals(free, column("provider_raw_data", "id", free), "same batch, rolled back with it");
        } finally {
            unpin();
        }
    }

    /** Batches of 2 instead of 5000: batch 1 commits, batch 2 hits 23503 and is rolled back, batch 3 never runs. */
    @Test
    @org.junit.jupiter.api.Timeout(60) // a run that went on after the failure would hit the same rows forever
    void aFailedBatchStopsTheRunAndKeepsTheBatchesCommittedBeforeIt() {
        List<UUID> rows = Stream.iterate(OLD, t -> t.plusSeconds(1)).limit(6).map(this::raw).toList(); // oldest first
        pin(rows.get(2));
        java.util.concurrent.atomic.AtomicInteger batches = new java.util.concurrent.atomic.AtomicInteger();
        try {
            boolean complete = com.mspportal.integrationcore.cleanup.CleanupBatches.run("Test raw cleanup", OLD,
                    new org.springframework.transaction.support.TransactionTemplate(txm), () -> {
                        batches.incrementAndGet();
                        return jdbc.update("""
                                DELETE FROM provider_raw_data WHERE id IN (SELECT id FROM provider_raw_data
                                WHERE provider_connection_id = ? ORDER BY collected_at LIMIT 2)""", connection);
                    });

            assertEquals(false, complete, "INCOMPLETE");
            assertEquals(2, batches.get(), "no batch after the failed one");
            assertEquals(List.of("GONE", "GONE"), rows.subList(0, 2).stream().map(id -> column("provider_raw_data", "id", id)).toList(),
                    "batch 1 stays committed");
            assertEquals(rows.subList(2, 6), rows.subList(2, 6).stream().map(id -> column("provider_raw_data", "id", id)).toList(),
                    "batch 2 rolled back, batch 3 untouched");
        } finally {
            unpin();
        }
    }

    /** §16 for a connection delete: the connection row, then the devices whose alerts its foreign keys update. */
    @Test
    void aConnectionDeleteHoldsItsRowThenWaitsForTheDevicesItsForeignKeysTouch() throws Exception {
        jdbc.update("DELETE FROM provider_resource_mappings WHERE provider_connection_id = ?", connection); // an unlinked device
        jdbc.update("UPDATE provider_connections SET status = 'CONNECTED' WHERE id = ?", connection);
        UUID orphanAlert = alert(device, null, null);
        CompletableFuture<Void> holder = holding("SELECT id FROM devices WHERE id = ? FOR UPDATE", device, 2_000, false);

        CompletableFuture<Object> delete = CompletableFuture.supplyAsync(() -> {
            com.mspportal.common.tenant.TenantContext.setCurrentTenant(TENANT);
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("admin@test", null,
                            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"))));
            try {
                return connections.deleteConnection(connection).getStatusCode().value();
            } finally {
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
                com.mspportal.common.tenant.TenantContext.clear();
            }
        }, SESSIONS);
        waitingOn("SELECT id FROM devices WHERE id"); // after taking the connection row
        org.springframework.dao.DataAccessException taken = org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.dao.DataAccessException.class, () -> new org.springframework.transaction.support.TransactionTemplate(txm)
                        .executeWithoutResult(tx -> jdbc.queryForList("SELECT id FROM provider_connections WHERE id = ? FOR UPDATE NOWAIT", connection)));
        assertEquals("55P03", com.mspportal.common.db.DeadlockRetry.sqlState(taken), "the delete already holds the connection row");

        holder.get(10, TimeUnit.SECONDS);
        assertEquals(204, delete.get(10, TimeUnit.SECONDS));
        assertEquals(null, column("alerts", "provider_connection_id", orphanAlert), "the alert stays, unlinked from the connection");
    }

    private static OffsetDateTime utc(Instant t) {
        return t.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private UUID snapshot(UUID dev, Instant collected) {
        return jdbc.queryForObject("INSERT INTO device_metrics (tenant_id, device_id, collected_at, minute_bucket) VALUES (?, ?, ?, ?) RETURNING id",
                UUID.class, TENANT, dev, utc(collected), utc(collected.truncatedTo(ChronoUnit.MINUTES)));
    }

    private List<Instant> snapshotsOf(UUID dev) {
        return jdbc.queryForList("SELECT collected_at FROM device_metrics WHERE device_id = ? ORDER BY collected_at", java.sql.Timestamp.class, dev)
                .stream().map(java.sql.Timestamp::toInstant).toList();
    }

    private long deadlocks() {
        return jdbc.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()", Long.class);
    }

    @Test
    void keepsEverySnapshotStillWithinRetentionEvenWhenItsMinuteStartedBeforeTheCutoff() throws Exception {
        while (true) { // the cutoff must sit 10..50 s into its minute, so "cutoff + 5 s" is in a minute that began before it
            int second = Instant.now().atOffset(ZoneOffset.UTC).getSecond();
            if (second >= 10 && second <= 50) break;
            Thread.sleep(500);
        }
        Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS); // the job takes its own a moment later, so a bit later than this
        Instant older = cutoff.minus(2, ChronoUnit.MINUTES);
        Instant straddling = cutoff.plusSeconds(5);
        Instant newer = cutoff.plus(2, ChronoUnit.MINUTES);
        snapshot(device, older);
        snapshot(device, straddling);
        snapshot(device, newer);
        assertTrue(straddling.truncatedTo(ChronoUnit.MINUTES).isBefore(cutoff), "precondition: its minute_bucket is before the cutoff");

        metricCleanup.cleanupOldMetrics();

        assertEquals(List.of(straddling.truncatedTo(ChronoUnit.MICROS), newer.truncatedTo(ChronoUnit.MICROS)), snapshotsOf(device),
                "only the snapshot taken before the cutoff is gone");
    }

    @Test
    void eachDeviceIsItsOwnTransactionSoOneHeldDeviceHoldsUpNoOther() throws Exception {
        List<UUID> ids = Stream.generate(UUID::randomUUID).limit(2).sorted(Comparator.comparing(UUID::toString)).toList();
        UUID first = ids.get(0), second = ids.get(1);
        Instant old = Instant.now().minus(31, ChronoUnit.DAYS);
        for (UUID id : ids) {
            insertDevice(id, TENANT);
            snapshot(id, old);
        }
        CompletableFuture<Void> holder = holding("SELECT id FROM devices WHERE id = ? FOR UPDATE", second, 3_000, false);

        CompletableFuture<Void> run = CompletableFuture.runAsync(metricCleanup::cleanupOldMetrics, SESSIONS);
        waitingOn("SELECT id FROM devices WHERE id"); // waits for the second device
        assertEquals(List.of(), snapshotsOf(first), "the first device's delete is already committed: no transaction spans devices");
        assertEquals(1, snapshotsOf(second).size());

        holder.get(10, TimeUnit.SECONDS);
        run.get(10, TimeUnit.SECONDS);
        assertEquals(List.of(), snapshotsOf(second));
    }

    /**
     * A controlled deadlock: another session holds one old snapshot and then asks for its device, while the cleanup
     * holds the device and deletes that snapshot. The other session waits 10 s before checking for deadlocks, the
     * cleanup 1 s, so the cleanup is the side PostgreSQL ends; its retry must then finish the device.
     */
    @Test
    void aCleanupEndedToBreakADeadlockRetriesOnceAndFinishes() throws Exception {
        UUID oldRow = snapshot(device, Instant.now().minus(31, ChronoUnit.DAYS));
        long deadlocksBefore = deadlocks();
        CountDownLatch rowHeld = new CountDownLatch(1), cleanupWaits = new CountDownLatch(1);
        CompletableFuture<Void> other = CompletableFuture.runAsync(() -> {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                c.createStatement().execute("SET LOCAL deadlock_timeout = '10s'");
                try (PreparedStatement st = c.prepareStatement("SELECT id FROM device_metrics WHERE id = ? FOR UPDATE")) {
                    st.setObject(1, oldRow);
                    st.execute();
                }
                rowHeld.countDown();
                assertTrue(cleanupWaits.await(10, TimeUnit.SECONDS));
                try (PreparedStatement st = c.prepareStatement("SELECT id FROM devices WHERE id = ? FOR UPDATE")) {
                    st.setObject(1, device); // the circle: the cleanup holds the device and waits for our row
                    st.execute();
                }
                Thread.sleep(500);
                c.commit();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, SESSIONS);
        assertTrue(rowHeld.await(5, TimeUnit.SECONDS));

        CompletableFuture<Void> run = CompletableFuture.runAsync(metricCleanup::cleanupOldMetrics, SESSIONS);
        waitingOn("DELETE FROM device_metrics");
        cleanupWaits.countDown();

        other.get(20, TimeUnit.SECONDS); // the other session was not the one ended
        run.get(20, TimeUnit.SECONDS);
        assertEquals(List.of(), snapshotsOf(device), "the retry deleted the old snapshot");
        for (int i = 0; i < 40 && deadlocks() == deadlocksBefore; i++) {
            Thread.sleep(100); // the statistics are flushed a moment later
        }
        assertEquals(deadlocksBefore + 1, deadlocks(), "exactly one deadlock happened");
    }
}
