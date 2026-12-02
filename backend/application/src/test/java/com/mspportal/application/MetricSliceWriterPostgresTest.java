package com.mspportal.application;

import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.dto.NormalizedMetric;
import com.mspportal.monitoring.service.MetricSliceWriter.Failure;
import com.mspportal.monitoring.service.MetricSliceWriter.Kind;
import com.mspportal.monitoring.service.MetricSliceWriter.Outcome;
import com.mspportal.monitoring.service.MetricSliceWriter.Slice;
import com.mspportal.monitoring.service.MetricSliceWriter.SliceFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The slice writer on real PostgreSQL (docs/THIET_KE_METRIC_1_PHUT.md §13): its SQL does not run on H2. */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class MetricSliceWriterPostgresTest extends SliceWriterPostgresFixture {

    private static final String HOLD_DEVICE = "SELECT id FROM devices WHERE id = ? FOR UPDATE";

    @Test
    void eachMinuteFallsIntoExactlyOneOutcomeAndCountersCommitWithTheSlice() {
        writer.write(slice(Kind.REFRESH_ONLY, TEN, at("10:05:00"), null, false,
                snap("10:01:10", 10, 2, 1, 100), snap("10:02:10", 20, 2, 2, 200), snap("10:03:10", 30, 2, 3, 300),
                snap("10:04:10", 40, 2, 4, 400)), deadline());

        Outcome second = writer.write(slice(Kind.REFRESH_ONLY, TEN, at("10:05:00"), null, false,
                snap("10:01:10", 10, 2, 1, 100),   // same T, same fingerprint
                snap("10:02:40", 21, 2, 5, 500),   // newer T
                snap("10:03:05", 31, 2, 6, 600),   // older T
                snap("10:04:10", 41, 1, 7, 350),   // same T, other fingerprint, fewer samples
                snap("10:05:10", 50, 2, 8, 800)),  // new minute (10:05 is the current one in phase 1)
                deadline());

        assertEquals(new Outcome(1, 2, 1, 1, 0, 2, 0, 0), second, "inserted, updated, unchanged, rejected, recomputed, anomalies");
        assertEquals(21.0, cpuAt("10:02:00"));
        assertEquals(30.0, cpuAt("10:03:00"), "an older T never replaces a newer one");
        assertEquals(41.0, cpuAt("10:04:00"));
        Map<String, Object> counters = runRow();
        assertEquals(5, counters.get("snapshots_inserted"));
        assertEquals(2, counters.get("snapshots_updated"));
        assertEquals(1, counters.get("snapshots_unchanged"));
        assertEquals(1, counters.get("snapshots_rejected_older"));
        assertEquals(2, counters.get("anomalies"));
        assertNull(counters.get("max_lag_seconds"), "only phase 1 slices measure lag");
        assertEquals(run, jdbc.queryForObject("SELECT sync_run_id FROM device_metrics WHERE device_id = ? AND minute_bucket = ?",
                UUID.class, device, Timestamp.from(at("10:01:00"))));
    }

    private Map<String, Object> row(String minute) {
        return jdbc.queryForMap("SELECT xmin::text AS xmin, * FROM device_metrics WHERE device_id = ? AND minute_bucket = ?",
                device, Timestamp.from(at(minute)));
    }

    /** §13 upsert evidence: rows that must not change keep their xmin (they were not written at all). */
    @Test
    void unchangedAndOlderRowsAreNotWrittenAndAnUpdateChangesEverythingAtOnce() {
        writer.write(slice(Kind.REFRESH_ONLY, TEN, at("10:05:00"), null, false,
                snap("10:01:10", 10, 2, 1, 100), snap("10:02:10", 20, 2, 2, 200), snap("10:03:10", 30, 2, 3, 300)), deadline());
        Map<String, Object> same = row("10:01:00");
        Map<String, Object> older = row("10:02:00");
        Map<String, Object> other = row("10:03:00");
        UUID secondRun = UUID.randomUUID();
        insertRun(secondRun, TENANT, connection);

        writer.write(new Slice(connection, host, device, secondRun, Kind.REFRESH_ONLY, TEN, at("10:05:00"), null, List.of(
                snap("10:01:10", 10, 2, 1, 100),        // same T, same fingerprint
                snap("10:02:05", 99, 2, 9, 900),        // older T
                snap("10:03:10", 33, 3, 4, 333)), false), deadline()); // same T, other fingerprint

        assertEquals(same.get("xmin"), row("10:01:00").get("xmin"));
        assertEquals(run, row("10:01:00").get("sync_run_id"), "an unchanged row keeps the run that wrote it");
        assertEquals(older.get("xmin"), row("10:02:00").get("xmin"));
        Map<String, Object> updated = row("10:03:00");
        assertTrue(!other.get("xmin").equals(updated.get("xmin")));
        assertEquals(33.0, updated.get("cpu_usage"));
        assertEquals(3, updated.get("sample_count"));
        assertEquals(4L, updated.get("sample_fingerprint"));
        assertEquals(333L, updated.get("sample_clock_sum"));
        assertEquals(secondRun, updated.get("sync_run_id"));
        assertEquals(other.get("collected_at"), updated.get("collected_at"), "same T");
    }

    @Test
    void advanceMovesTheCursorOnlyFromTheExpectedValue() {
        writer.write(slice(Kind.ADVANCE, TEN, at("11:00:00"), null, true, snap("10:30:00", 5, 1, 1, 1)), deadline());
        assertEquals(at("11:00:00"), cursor());
        assertTrue(((Number) runRow().get("max_lag_seconds")).intValue() > 0, "phase 1 records how old its newest minute is");

        SliceFailedException moved = assertThrows(SliceFailedException.class, () -> writer.write(
                slice(Kind.ADVANCE, at("11:00:00"), at("12:00:00"), at("10:00:00"), false, snap("11:30:00", 6, 1, 2, 2)), deadline()));

        assertEquals(Failure.CURSOR_MOVED, moved.getFailure());
        assertEquals(at("11:00:00"), cursor());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM device_metrics WHERE device_id = ? AND minute_bucket = ?",
                Integer.class, device, Timestamp.from(at("11:30:00"))), "the whole slice rolled back");
        assertEquals(1, runRow().get("snapshots_inserted"), "counters of the rolled-back slice are gone too");
    }

    @Test
    void refreshNeverTouchesTheCursorAndRefusesToStartAtOrBeforeIt() {
        writer.write(slice(Kind.ADVANCE, TEN, at("10:10:00"), null, false), deadline());

        writer.write(slice(Kind.REFRESH_ONLY, at("10:15:00"), at("10:30:00"), null, true, snap("10:20:00", 1, 1, 1, 1)), deadline());
        assertEquals(at("10:10:00"), cursor());

        SliceFailedException wrong = assertThrows(SliceFailedException.class, () -> writer.write(
                slice(Kind.REFRESH_ONLY, at("10:10:00"), at("10:30:00"), null, true, snap("10:21:00", 1, 1, 1, 1)), deadline()));
        assertEquals(Failure.INCONSISTENT, wrong.getFailure(), "a refresh at the cursor must be an ADVANCE: programming error");
    }

    @Test
    void recomputeRangeChangesAreCounted() {
        writer.write(slice(Kind.ADVANCE, TEN, at("10:10:00"), null, false, snap("10:08:00", 1, 1, 1, 1)), deadline());

        Outcome outcome = writer.write(slice(Kind.ADVANCE, at("10:10:00"), at("10:20:00"), at("10:10:00"), false,
                snap("10:08:30", 2, 2, 2, 2), snap("10:12:00", 3, 1, 3, 3)), deadline());

        assertEquals(1, outcome.recomputedChanged(), "10:08 lies before the slice start: a late value changed it");
        assertEquals(1, runRow().get("recomputed_minutes_changed"));
    }

    @Test
    void recomputingWithoutChangesAndRewritingTheCurrentMinuteAreNotLateValues() {
        writer.write(slice(Kind.ADVANCE, TEN, at("10:10:00"), null, false, snap("10:08:00", 1, 1, 1, 1)), deadline());
        Outcome same = writer.write(slice(Kind.ADVANCE, at("10:10:00"), at("10:20:00"), at("10:10:00"), false,
                snap("10:08:00", 1, 1, 1, 1), snap("10:12:00", 3, 1, 3, 3)), deadline());
        assertEquals(1, same.unchanged());
        assertEquals(0, same.recomputedChanged());

        // phase 1 wrote the current minute 10:20 early; the next run writes it with all its values
        writer.write(slice(Kind.ADVANCE, at("10:20:00"), at("10:20:00"), at("10:20:00"), true, snap("10:20:10", 4, 1, 4, 4)), deadline());
        Outcome full = writer.write(slice(Kind.ADVANCE, at("10:20:00"), at("10:21:00"), at("10:20:00"), true,
                snap("10:20:50", 5, 2, 5, 5)), deadline());
        assertEquals(1, full.updated());
        assertEquals(0, full.recomputedChanged(), "10:20 is at the cursor, not in the recompute range");
    }

    @Test
    void anotherTenantsDeviceOrASecondSourceIsRefused() {
        UUID foreign = UUID.randomUUID();
        insertDevice(foreign, "PG_TEST_B");
        Slice toForeign = new Slice(connection, host, foreign, run, Kind.REFRESH_ONLY, TEN, at("10:05:00"), null,
                List.of(snap("10:01:00", 1, 1, 1, 1)), false);
        assertEquals(Failure.OWNERSHIP_LOST, assertThrows(SliceFailedException.class, () -> writer.write(toForeign, deadline())).getFailure());

        UUID other = UUID.randomUUID();
        insertConnection(other, TENANT);
        insertMapping(other, TENANT, "other-host", device);
        assertEquals(Failure.OWNERSHIP_LOST, assertThrows(SliceFailedException.class, () -> writer.write(
                slice(Kind.REFRESH_ONLY, TEN, at("10:05:00"), null, false, snap("10:01:00", 1, 1, 1, 1)), deadline())).getFailure());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM device_metrics WHERE device_id IN (?, ?)", Integer.class, device, foreign));
    }

    @Test
    void aValueThatIsNotFiniteIsNeverStored() {
        Instant collected = at("10:01:10");
        MetricSnapshot snapshot = new MetricSnapshot(collected.truncatedTo(ChronoUnit.MINUTES), collected, List.of(
                NormalizedMetric.builder().metricName("CPU").value(Double.NaN).unit("%").build(),
                NormalizedMetric.builder().metricName("NetworkIn").value(Double.POSITIVE_INFINITY).unit("bps").build(),
                NormalizedMetric.builder().metricName("Memory").value(50.0).unit("%").build()), 3, 1, 1);

        writer.write(slice(Kind.REFRESH_ONLY, TEN, at("10:05:00"), null, false, snapshot), deadline());

        Map<String, Object> row = jdbc.queryForMap("SELECT cpu_usage, network_in, memory_usage FROM device_metrics WHERE device_id = ?", device);
        assertNull(row.get("cpu_usage"));
        assertNull(row.get("network_in"), "not Long.MAX_VALUE from infinity.longValue()");
        assertEquals(50.0, row.get("memory_usage"));
    }

    @Test
    void aHostTakenOverFromAnotherTenantGetsOnlyTheMinutesFromItsImportOn() {
        UUID earlierConnection = UUID.randomUUID();
        UUID earlierDevice = UUID.randomUUID();
        insertConnection(earlierConnection, "PG_TEST_B");
        insertDevice(earlierDevice, "PG_TEST_B");
        insertMapping(earlierConnection, "PG_TEST_B", host, earlierDevice);
        jdbc.update("UPDATE provider_resource_mappings SET created_at = ? WHERE provider_connection_id = ?", Timestamp.from(at("09:00:00")), earlierConnection);
        jdbc.update("UPDATE provider_connections SET base_url = 'http://ZBX.test/api_jsonrpc.php' WHERE id = ?", earlierConnection);
        jdbc.update("UPDATE devices SET created_at = ? WHERE id = ?", Timestamp.from(at("10:03:30")), device);

        // the same hostid on another server is another host: no limit
        jdbc.update("UPDATE provider_connections SET base_url = 'http://other.test' WHERE id = ?", connection);
        writer.write(slice(Kind.REFRESH_ONLY, TEN, at("10:02:00"), null, false, snap("10:01:00", 1, 1, 1, 1)), deadline());
        assertEquals(1, snapshotCount(device));

        // the same server: nothing from before the import minute ended (10:04), the recompute range included
        jdbc.update("UPDATE provider_connections SET base_url = 'http://zbx.test/' WHERE id = ?", connection);
        writer.write(slice(Kind.REFRESH_ONLY, at("10:02:00"), at("10:05:00"), null, false,
                snap("10:02:00", 2, 1, 2, 2), snap("10:03:40", 3, 1, 3, 3), snap("10:04:00", 4, 1, 4, 4)), deadline());
        assertEquals(List.of(Timestamp.from(at("10:01:00")), Timestamp.from(at("10:04:00"))), jdbc.queryForList(
                "SELECT minute_bucket FROM device_metrics WHERE device_id = ? ORDER BY minute_bucket", Timestamp.class, device));
        assertEquals(0, snapshotCount(earlierDevice));
    }

    /** Layer 1 of §10 on its own: even SQL that skips the lock statements cannot store a snapshot under another tenant. */
    @Test
    void theCompositeForeignKeyRefusesASnapshotOfAnotherTenant() {
        DataIntegrityViolationException e = assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "INSERT INTO device_metrics (id, tenant_id, device_id, minute_bucket, collected_at) VALUES (gen_random_uuid(), 'PG_TEST_B', ?, ?, ?)",
                device, Timestamp.from(TEN), Timestamp.from(TEN)));
        assertTrue(e.getMessage().contains("fk_device_metrics_device_tenant"), e.getMessage());
    }

    /** Two tenants whose hosts have the same external ID: each mapping keeps its own cursor and rows. */
    @Test
    void sameHostIdInTwoTenantsKeepsSeparateCursors() {
        UUID connB = UUID.randomUUID();
        UUID deviceB = UUID.randomUUID();
        UUID runB = UUID.randomUUID();
        insertConnection(connB, "PG_TEST_B");
        insertDevice(deviceB, "PG_TEST_B");
        insertMapping(connB, "PG_TEST_B", host, deviceB);
        insertRun(runB, "PG_TEST_B", connB);

        writer.write(slice(Kind.ADVANCE, TEN, at("10:30:00"), null, false, snap("10:10:00", 1, 1, 1, 1)), deadline());
        writer.write(new Slice(connB, host, deviceB, runB, Kind.ADVANCE, TEN, at("11:00:00"), null,
                List.of(snap("10:10:00", 2, 1, 2, 2), snap("10:40:00", 3, 1, 3, 3)), false), deadline());

        assertEquals(at("10:30:00"), cursor());
        assertEquals(at("11:00:00"), cursorOf(deviceB));
        assertEquals(1, snapshotCount(device));
        assertEquals(List.of("PG_TEST_B"), jdbc.queryForList("SELECT DISTINCT tenant_id FROM device_metrics WHERE device_id = ?",
                String.class, deviceB));
    }

    @Test
    void minuteEdgesPassTheDatabaseCheck() {
        writer.write(slice(Kind.REFRESH_ONLY, TEN, at("23:59:00"), null, false,
                snap("10:00:59.999999", 1, 1, 1, 1), snap("10:01:00", 2, 1, 2, 2)), deadline());
        writer.write(new Slice(connection, host, device, run, Kind.REFRESH_ONLY, at("23:59:00"), Instant.parse("2026-10-17T00:01:00Z"), null,
                List.of(new MetricSnapshot(Instant.parse("2026-10-17T00:00:00Z"), Instant.parse("2026-10-17T00:00:00Z"),
                        List.of(), 0, 9, 9)), false), deadline());

        assertEquals(1.0, cpuAt("10:00:00"), "the last microsecond of 10:00 stays in 10:00 (Java and the CHECK agree)");
        assertEquals(2.0, cpuAt("10:01:00"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM device_metrics WHERE device_id = ? AND minute_bucket = '2026-10-17T00:00:00Z'",
                Integer.class, device), "midnight UTC");
    }

    private UUID mappingId() {
        return jdbc.queryForObject("SELECT id FROM provider_resource_mappings WHERE internal_resource_id = ?", UUID.class, device);
    }

    /** The back-off writes check the lease (§9): give the fixture's connection one and return its token. */
    private UUID lease() {
        UUID token = UUID.randomUUID();
        jdbc.update("UPDATE provider_connections SET sync_lease_owner = ?, sync_lease_until = clock_timestamp() + interval '1 minute' WHERE id = ?",
                token, connection);
        return token;
    }

    private Map<String, Object> backOff() {
        return jdbc.queryForMap("SELECT metrics_retry_minutes AS minutes, metrics_retry_after AS until, metrics_items_fingerprint AS fp, "
                + "extract(epoch FROM metrics_retry_after - clock_timestamp()) AS left_s FROM provider_resource_mappings WHERE id = ?", mappingId());
    }

    /** §7: 0 → 5 → 10 → 20 → 40 → 60 → 60, each from the stored level, until = clock + level. */
    @Test
    void backOffClimbsOneLevelPerFailureAndStopsAtAnHour() {
        int[] expected = {5, 10, 20, 40, 60, 60};
        UUID token = lease();
        for (int level : expected) {
            writer.backOffMetrics(mappingId(), 77L, token);
            Map<String, Object> row = backOff();
            assertEquals(level, row.get("minutes"));
            double left = ((Number) row.get("left_s")).doubleValue();
            assertTrue(left > level * 60 - 5 && left <= level * 60, "retry after ~" + level + " min, got " + left + " s");
            assertEquals(77L, row.get("fp"));
        }
    }

    @Test
    void onlyAnAdvanceSliceOrAChangedItemSetResetsTheBackOff() {
        UUID token = lease();
        writer.backOffMetrics(mappingId(), 1L, token);
        writer.backOffMetrics(mappingId(), 1L, token); // level 10

        writer.write(slice(Kind.REFRESH_ONLY, TEN, at("10:05:00"), null, true, snap("10:01:00", 1, 1, 1, 1)), deadline());
        assertEquals(10, backOff().get("minutes"), "a refresh does not pass the stuck minute: it must not reset the level");

        writer.write(slice(Kind.ADVANCE, TEN, at("10:10:00"), null, false), deadline());
        assertEquals(0, backOff().get("minutes"));
        assertNull(backOff().get("until"));

        writer.backOffMetrics(mappingId(), 1L, token);
        writer.resetMetricsBackoff(mappingId(), token);
        assertEquals(0, backOff().get("minutes"));
        assertNull(backOff().get("until"));
    }

    @Test
    void theDatabaseRefusesABackOffLevelOutsideTheSteps() {
        DataIntegrityViolationException e = assertThrows(DataIntegrityViolationException.class, () -> jdbc.update(
                "UPDATE provider_resource_mappings SET metrics_retry_minutes = 7 WHERE id = ?", mappingId()));
        assertTrue(e.getMessage().contains("chk_mappings_metrics_retry_minutes"), e.getMessage());
    }

    /** §8: a minute "in the future" of the database clock (clocks disagree) counts as lag 0, with a warning. */
    @Test
    void negativeLagIsClampedToZero() {
        Instant future = Instant.now().plusSeconds(120).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        writer.write(new Slice(connection, host, device, run, Kind.REFRESH_ONLY, TEN, future.plusSeconds(60), null,
                List.of(new MetricSnapshot(future.truncatedTo(java.time.temporal.ChronoUnit.MINUTES), future, List.of(), 1, 1, 1)), true), deadline());

        assertEquals(0, runRow().get("max_lag_seconds"));
    }

    /** Another session holds the device row longer than lock_timeout: the first attempt gets 55P03, the retry succeeds. */
    @Test
    void lockConflictIsRetried() throws Exception {
        CompletableFuture<Void> holder = holding(HOLD_DEVICE, device, 6_000, false);

        Outcome outcome = writer.write(slice(Kind.REFRESH_ONLY, TEN, at("10:05:00"), null, false, snap("10:01:00", 1, 1, 1, 1)), deadline());

        holder.get(10, TimeUnit.SECONDS);
        assertEquals(1, outcome.lockRetries());
        assertEquals(1, outcome.inserted());
    }

    /** The run's deadline passes while waiting for a lock: TX_DEADLINE, deferred, not retried. */
    @Test
    void transactionStopsAtTheRunDeadline() throws Exception {
        CompletableFuture<Void> holder = holding(HOLD_DEVICE, device, 4_000, false);
        long started = System.nanoTime();

        SliceFailedException e = assertThrows(SliceFailedException.class, () -> writer.write(
                slice(Kind.REFRESH_ONLY, TEN, at("10:05:00"), null, false, snap("10:01:00", 1, 1, 1, 1)), Instant.now().plusMillis(1500)));
        long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        holder.get(10, TimeUnit.SECONDS);
        assertEquals(Failure.TX_DEADLINE, e.getFailure());
        assertEquals("57014", e.getSqlState(), "the original cause is kept");
        assertTrue(e.isDeferred());
        assertEquals(0, e.getTimeoutRetries());
        assertTrue(tookMillis < 2500, "took " + tookMillis + " ms for a 1.5 s deadline");
    }
}
