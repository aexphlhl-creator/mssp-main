package com.mspportal.monitoring.service;

import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.dto.NormalizedMetric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Array;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Writes one slice of per-minute snapshots of one device in one short transaction (docs/THIET_KE_METRIC_1_PHUT.md
 * §5, §7, §10, §16): lock connection → mapping → device, read the existing minutes, classify them in Java, upsert with
 * the same rules enforced by the database, move the cursor (ADVANCE only) and add the slice's counters to the run.
 * Native SQL skips the tenant filter, so ownership is checked by the lock statements and the upsert itself.
 */
@Component
public class MetricSliceWriter {

    private static final Logger log = LoggerFactory.getLogger(MetricSliceWriter.class);
    static final Duration TX_BUDGET = Duration.ofSeconds(20);
    private static final int MAX_ATTEMPTS = 3; // first try + 2 retries, for LOCK_CONFLICT and TX_DEADLINE only

    /** ADVANCE moves the cursor from {@code expected} to {@code to}; REFRESH_ONLY never touches it. */
    public enum Kind { ADVANCE, REFRESH_ONLY }

    /** Internal failure classes of §16; the original SQLSTATE is kept next to them. */
    public enum Failure { LOCK_CONFLICT, TX_DEADLINE, CANCELED, SESSION_LOST, OWNERSHIP_LOST, LEASE_LOST, CURSOR_MOVED, INCONSISTENT }

    /**
     * One device's minutes to write. Snapshots before {@code from} belong to the recompute range; for ADVANCE the
     * cursor goes from {@code expected} (may be null) to {@code to}. {@code phase1} slices report max_lag_seconds.
     */
    public record Slice(UUID connectionId, String hostId, UUID deviceId, UUID runId, Kind kind,
                        Instant from, Instant to, Instant expected, List<MetricSnapshot> snapshots, boolean phase1) {
    }

    /** What a committed slice did; the retries happened before it succeeded. */
    public record Outcome(int inserted, int updated, int unchanged, int rejectedOlder, int recomputedChanged,
                          int anomalies, int lockRetries, int timeoutRetries) {
    }

    /** A slice that was rolled back; {@code deferred} when it ran out of the run's time rather than failed. */
    public static class SliceFailedException extends RuntimeException {
        private final Failure failure;
        private final String sqlState;
        private final boolean deferred;
        private final int lockRetries;
        private final int timeoutRetries;

        public SliceFailedException(Failure failure, String sqlState, String message, Throwable cause,
                             boolean deferred, int lockRetries, int timeoutRetries) {
            super(failure + (sqlState != null ? " (SQLSTATE " + sqlState + ")" : "") + ": " + message, cause);
            this.failure = failure;
            this.sqlState = sqlState;
            this.deferred = deferred;
            this.lockRetries = lockRetries;
            this.timeoutRetries = timeoutRetries;
        }

        public Failure getFailure() { return failure; }
        public String getSqlState() { return sqlState; }
        public boolean isDeferred() { return deferred; }
        public int getLockRetries() { return lockRetries; }
        public int getTimeoutRetries() { return timeoutRetries; }
    }

    /** One existing row as read before the upsert. */
    record Existing(Instant collectedAt, Long fingerprint, Integer sampleCount, Long clockSum, String tenantId) {
    }

    enum Decision { INSERTED, UPDATED, UNCHANGED, REJECTED_OLDER }

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public MetricSliceWriter(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** M of §7: the start of the current UTC minute by the database clock, the one time every boundary of a run uses. */
    public Instant currentMinute() {
        return jdbc.getJdbcOperations().queryForObject(
                "SELECT to_timestamp(floor(extract(epoch FROM clock_timestamp()) / 60) * 60)", Timestamp.class).toInstant();
    }

    /**
     * A minute too large to read (§7): the next back-off level from the stored one (0, 5, 10, 20, 40, then 60 stays),
     * computed once now; the device is skipped until clock + level. A committed ADVANCE slice resets both.
     */
    public void backOffMetrics(UUID mappingId, Long itemsFingerprint, UUID leaseToken) {
        fencedMappingWrite(mappingId, leaseToken, """
                UPDATE provider_resource_mappings SET
                    metrics_retry_minutes = CASE metrics_retry_minutes WHEN 0 THEN 5 WHEN 5 THEN 10 WHEN 10 THEN 20 WHEN 20 THEN 40 ELSE 60 END,
                    metrics_retry_after = clock_timestamp() + make_interval(mins =>
                        CASE metrics_retry_minutes WHEN 0 THEN 5 WHEN 5 THEN 10 WHEN 10 THEN 20 WHEN 20 THEN 40 ELSE 60 END),
                    metrics_items_fingerprint = :fingerprint
                WHERE id = :mapping""",
                new MapSqlParameterSource("mapping", mappingId).addValue("fingerprint", itemsFingerprint, Types.BIGINT));
    }

    /** The device's item set changed while it was backing off: try it again now (§7). */
    public void resetMetricsBackoff(UUID mappingId, UUID leaseToken) {
        fencedMappingWrite(mappingId, leaseToken,
                "UPDATE provider_resource_mappings SET metrics_retry_minutes = 0, metrics_retry_after = NULL WHERE id = :mapping",
                new MapSqlParameterSource("mapping", mappingId));
    }

    /**
     * §9 fencing for the back-off columns, as for slices: in one transaction, lock the mapping's connection while the
     * lease is still ours, then write; a lost lease writes nothing.
     */
    private void fencedMappingWrite(UUID mappingId, UUID leaseToken, String sql, MapSqlParameterSource params) {
        transactions.executeWithoutResult(tx -> {
            if (jdbc.queryForList("""
                    SELECT c.id FROM provider_connections c JOIN provider_resource_mappings m ON m.provider_connection_id = c.id
                    WHERE m.id = :mapping AND c.sync_lease_owner = :token AND c.sync_lease_until > clock_timestamp()
                    FOR NO KEY UPDATE OF c""", new MapSqlParameterSource("mapping", mappingId).addValue("token", leaseToken),
                    UUID.class).isEmpty()) {
                throw new LeaseLostException("lease " + SyncCycleStore.shortToken(leaseToken) + " lost before writing the metric back-off");
            }
            jdbc.update(sql, params);
        });
    }

    /** Writes the slice without a lease check (B2: one backend). */
    public Outcome write(Slice slice, Instant runDeadline) {
        return write(slice, runDeadline, null);
    }

    /**
     * Writes the slice, retrying lock conflicts and transaction deadlines up to twice; must run outside a transaction.
     * With a lease token, statement (a) also checks the lease (§9): it must be ours and unexpired when the lock is taken.
     */
    public Outcome write(Slice slice, Instant runDeadline, UUID leaseToken) {
        int lockRetries = 0;
        int timeoutRetries = 0;
        for (int attempt = 1; ; attempt++) {
            Instant txDeadline = min(Instant.now().plus(TX_BUDGET), runDeadline);
            RuntimeException[] inside = new RuntimeException[1];
            try {
                Outcome outcome = transactions.execute(status -> {
                    try {
                        return writeOnce(slice, txDeadline, leaseToken);
                    } catch (RuntimeException e) {
                        inside[0] = e; // a failed rollback (session gone) would replace it with an error that has no SQLSTATE
                        throw e;
                    }
                });
                return new Outcome(outcome.inserted(), outcome.updated(), outcome.unchanged(), outcome.rejectedOlder(),
                        outcome.recomputedChanged(), outcome.anomalies(), lockRetries, timeoutRetries);
            } catch (RuntimeException e) {
                SliceFailedException failed = classify(inside[0] != null ? inside[0] : e, txDeadline, runDeadline, lockRetries, timeoutRetries);
                boolean retryable = (failed.getFailure() == Failure.LOCK_CONFLICT || failed.getFailure() == Failure.TX_DEADLINE)
                        && !failed.isDeferred() && attempt < MAX_ATTEMPTS;
                if (!retryable) {
                    throw failed;
                }
                if (failed.getFailure() == Failure.LOCK_CONFLICT) lockRetries++; else timeoutRetries++;
                log.warn("Metric slice of device {} attempt {} failed, retrying: {}", slice.deviceId(), attempt, failed.getMessage());
                sleep(100 + ThreadLocalRandom.current().nextInt(401));
            }
        }
    }

    private Outcome writeOnce(Slice slice, Instant deadline, UUID leaseToken) {
        jdbc.getJdbcOperations().queryForList(
                "SELECT set_config('lock_timeout', '5s', true), set_config('idle_in_transaction_session_timeout', '10s', true)");
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("conn", slice.connectionId()).addValue("host", slice.hostId())
                .addValue("device", slice.deviceId()).addValue("run", slice.runId()).addValue("token", leaseToken);

        // (a) connection, the source of the tenant, and the lease in the same statement (§9, §10); FOR NO KEY UPDATE still
        // lets other rows reference it. shortcut: no token = the B2 path without a lease, until step C2 passes one everywhere
        String leaseCheck = leaseToken != null ? " AND sync_lease_owner = :token AND sync_lease_until > clock_timestamp()" : "";
        List<String> tenants = query(deadline, "SELECT tenant_id FROM provider_connections WHERE id = :conn" + leaseCheck + " FOR NO KEY UPDATE",
                p, (rs, i) -> rs.getString(1));
        if (tenants.isEmpty()) {
            throw new SliceFailedException(Failure.LEASE_LOST, null, leaseToken != null
                    ? "the lease is no longer ours (expired or taken) or the connection is gone" : "connection is gone", null, false, 0, 0);
        }
        String tenant = tenants.get(0);
        p.addValue("tenant", tenant);
        // (b) this connection's mapping of the host to this device
        record Mapping(UUID id, Instant cursor) { }
        List<Mapping> mappings = query(deadline, """
                SELECT id, metrics_synced_until FROM provider_resource_mappings
                WHERE provider_connection_id = :conn AND resource_type = 'DEVICE' AND external_resource_id = :host
                  AND internal_resource_id = :device AND tenant_id = :tenant
                ORDER BY id FOR UPDATE""", p, (rs, i) -> new Mapping(rs.getObject(1, UUID.class), instant(rs.getTimestamp(2))));
        if (mappings.isEmpty()) {
            throw ownershipLost("no mapping of host " + slice.hostId() + " to device " + slice.deviceId());
        }
        Mapping mapping = mappings.get(0);
        if (slice.kind() == Kind.REFRESH_ONLY && mapping.cursor() != null && !slice.from().isAfter(mapping.cursor())) {
            throw new IllegalStateException("REFRESH_ONLY slice starts at " + slice.from() + ", not after the cursor " + mapping.cursor());
        }
        // (c) the device, same tenant, and where its history may start: a host another tenant had before gets only the
        // minutes from its import on (§7). shortcut: a host that goes back to an earlier owner keeps that owner's old
        // device and its 24 h catch-up; upgrade by recording when each mapping last became active
        List<Instant> ownedFrom = query(deadline, """
                SELECT CASE WHEN EXISTS (
                    SELECT 1 FROM provider_resource_mappings o
                    JOIN provider_connections oc ON oc.id = o.provider_connection_id
                    JOIN provider_connections c ON c.id = :conn
                    WHERE o.resource_type = 'DEVICE' AND o.external_resource_id = :host AND o.tenant_id <> :tenant
                      AND o.created_at < d.created_at AND %s = %s)
                  THEN d.created_at END
                FROM devices d WHERE d.id = :device AND d.tenant_id = :tenant FOR UPDATE"""
                .formatted(HostOwnership.SERVER.formatted("oc.base_url"), HostOwnership.SERVER.formatted("c.base_url")),
                p, (rs, i) -> instant(rs.getTimestamp(1)));
        if (ownedFrom.isEmpty()) {
            throw ownershipLost("device " + slice.deviceId() + " is gone or belongs to another tenant");
        }
        if (ownedFrom.get(0) != null) {
            Instant importedAt = ownedFrom.get(0);
            Instant minute = importedAt.truncatedTo(ChronoUnit.MINUTES);
            Instant floor = minute.equals(importedAt) ? minute : minute.plus(1, ChronoUnit.MINUTES); // the import minute began before it
            slice = new Slice(slice.connectionId(), slice.hostId(), slice.deviceId(), slice.runId(), slice.kind(), slice.from(),
                    slice.to(), slice.expected(), slice.snapshots().stream()
                    .filter(s -> !s.collectedAt().truncatedTo(ChronoUnit.MINUTES).isBefore(floor)).toList(), slice.phase1());
        }
        // (d) one metric source per device: no other connection maps it
        Long others = query(deadline, """
                SELECT count(*) FROM provider_resource_mappings
                WHERE resource_type = 'DEVICE' AND internal_resource_id = :device AND provider_connection_id <> :conn""",
                p, (rs, i) -> rs.getLong(1)).get(0);
        if (others > 0) {
            throw ownershipLost("device " + slice.deviceId() + " is also mapped by another connection");
        }

        int[] counts = new int[6]; // inserted, updated, unchanged, rejected, recomputed, anomalies
        Instant newestWritten = slice.snapshots().isEmpty() ? null : upsert(slice, deadline, p, tenant, counts);
        if (slice.kind() == Kind.ADVANCE) {
            p.addValue("to", utc(slice.to())).addValue("expected", utc(slice.expected()), Types.TIMESTAMP_WITH_TIMEZONE)
                    .addValue("mapping", mapping.id());
            if (update(deadline, """
                    UPDATE provider_resource_mappings SET metrics_synced_until = :to, metrics_retry_after = NULL, metrics_retry_minutes = 0
                    WHERE id = :mapping AND metrics_synced_until IS NOT DISTINCT FROM :expected""", p) == 0) {
                throw new SliceFailedException(Failure.CURSOR_MOVED, null, "cursor of device " + slice.deviceId()
                        + " is no longer " + slice.expected(), null, false, 0, 0);
            }
        }
        // Slice counters commit or roll back with the slice (§8); the run row is locked last (§16)
        Instant newest = slice.phase1() ? newestWritten : null; // backfill is old by design, it says nothing about lag
        p.addValue("ins", counts[0]).addValue("upd", counts[1]).addValue("same", counts[2]).addValue("rej", counts[3])
                .addValue("rec", counts[4]).addValue("anom", counts[5])
                .addValue("newest", utc(newest), Types.TIMESTAMP_WITH_TIMEZONE);
        List<Double> rawLag = query(deadline, """
                UPDATE provider_sync_runs SET
                    snapshots_inserted = snapshots_inserted + :ins, snapshots_updated = snapshots_updated + :upd,
                    snapshots_unchanged = snapshots_unchanged + :same, snapshots_rejected_older = snapshots_rejected_older + :rej,
                    recomputed_minutes_changed = recomputed_minutes_changed + :rec, anomalies = anomalies + :anom,
                    max_lag_seconds = CASE WHEN CAST(:newest AS timestamptz) IS NULL THEN max_lag_seconds
                        ELSE GREATEST(max_lag_seconds, GREATEST(0, CEIL(EXTRACT(EPOCH FROM clock_timestamp() - CAST(:newest AS timestamptz))))::int) END
                WHERE id = :run
                RETURNING EXTRACT(EPOCH FROM clock_timestamp() - CAST(:newest AS timestamptz))::float8""", p, (rs, i) -> (Double) rs.getObject(1));
        if (!rawLag.isEmpty() && rawLag.get(0) != null && rawLag.get(0) < 0) {
            // clamped to 0 above; a negative lag means the Zabbix and database clocks disagree (§8 assumes NTP)
            log.warn("Device {}: newest minute is {} s in the future of the database clock; lag counted as 0", slice.deviceId(), -rawLag.get(0));
        }
        return new Outcome(counts[0], counts[1], counts[2], counts[3], counts[4], counts[5], 0, 0);
    }

    /** Classifies, upserts and cross-checks the slice's minutes; returns the newest T written, or null. */
    private Instant upsert(Slice slice, Instant deadline, MapSqlParameterSource p, String tenant, int[] counts) {
        List<MetricSnapshot> snapshots = slice.snapshots();
        int n = snapshots.size();
        Instant[] minutes = new Instant[n];
        Instant[] collected = new Instant[n];
        Double[] cpu = new Double[n], memory = new Double[n], disk = new Double[n];
        Long[] netIn = new Long[n], netOut = new Long[n], uptime = new Long[n], fingerprints = new Long[n], clockSums = new Long[n];
        Integer[] sampleCounts = new Integer[n];
        for (int i = 0; i < n; i++) {
            MetricSnapshot s = snapshots.get(i);
            Instant t = s.collectedAt().truncatedTo(ChronoUnit.MICROS);
            minutes[i] = t.truncatedTo(ChronoUnit.MINUTES); // one Instant gives both columns (§4)
            collected[i] = t;
            for (NormalizedMetric m : s.metrics()) {
                if (m.getValue() == null || !Double.isFinite(m.getValue())) {
                    continue; // never stored: NaN or infinity in a column would read back as a real value
                }
                switch (m.getMetricName()) {
                    case "CPU" -> cpu[i] = m.getValue();
                    case "Memory" -> memory[i] = m.getValue();
                    case "Disk" -> disk[i] = m.getValue();
                    case "NetworkIn" -> netIn[i] = m.getValue().longValue();
                    case "NetworkOut" -> netOut[i] = m.getValue().longValue();
                    case "Uptime" -> uptime[i] = m.getValue().longValue();
                    default -> { }
                }
            }
            sampleCounts[i] = s.sampleCount();
            fingerprints[i] = s.sampleFingerprint();
            clockSums[i] = s.sampleClockSum();
        }
        // Times travel as epoch microseconds: a timestamp array would be written in the JVM's time zone
        p.addValue("minutes", array("int8", micros(minutes)));

        record Row(Instant minute, Existing existing) { }
        Map<Instant, Existing> existing = new HashMap<>();
        query(deadline, """
                SELECT minute_bucket, collected_at, sample_fingerprint, sample_count, sample_clock_sum, tenant_id
                FROM device_metrics WHERE device_id = :device
                  AND minute_bucket IN (SELECT TIMESTAMPTZ 'epoch' + m * INTERVAL '1 microsecond' FROM unnest(:minutes) m)
                ORDER BY minute_bucket FOR UPDATE""", p, (rs, i) -> new Row(instant(rs.getTimestamp(1)), new Existing(
                instant(rs.getTimestamp(2)), (Long) rs.getObject(3), (Integer) rs.getObject(4), (Long) rs.getObject(5), rs.getString(6))))
                .forEach(row -> existing.put(row.minute(), row.existing()));

        Map<Instant, Decision> decisions = new HashMap<>();
        Instant newest = null;
        for (int i = 0; i < n; i++) {
            Instant minute = minutes[i];
            Existing old = existing.get(minute);
            if (old != null && !tenant.equals(old.tenantId())) {
                throw ownershipLost("minute " + minute + " of device " + slice.deviceId() + " belongs to tenant " + old.tenantId());
            }
            Decision decision = decide(old, collected[i], fingerprints[i]);
            decisions.put(minute, decision);
            if ((decision == Decision.INSERTED || decision == Decision.UPDATED) && (newest == null || collected[i].isAfter(newest))) {
                newest = collected[i];
            }
            switch (decision) {
                case INSERTED -> counts[0]++;
                case UPDATED -> {
                    counts[1]++;
                    if (minute.isBefore(slice.from())) counts[4]++;
                    if (old.collectedAt().equals(collected[i]) && shrank(old, sampleCounts[i], clockSums[i])) {
                        counts[5]++;
                        log.warn("Device {} minute {}: same T, fewer samples than before ({} -> {})", slice.deviceId(), minute,
                                old.sampleCount(), sampleCounts[i]);
                    }
                }
                case UNCHANGED -> counts[2]++;
                case REJECTED_OLDER -> {
                    counts[3]++;
                    counts[5]++;
                    log.warn("Device {} minute {}: stored T {} is newer than {}, kept", slice.deviceId(), minute,
                            old.collectedAt(), collected[i]);
                }
            }
        }

        p.addValue("collected", array("int8", micros(collected)))
                .addValue("cpu", array("float8", cpu)).addValue("memory", array("float8", memory)).addValue("disk", array("float8", disk))
                .addValue("netIn", array("int8", netIn)).addValue("netOut", array("int8", netOut)).addValue("uptime", array("int8", uptime))
                .addValue("counts", array("int4", sampleCounts)).addValue("fingerprints", array("int8", fingerprints))
                .addValue("clockSums", array("int8", clockSums));
        Map<Instant, Boolean> returned = new HashMap<>();
        // The WHERE repeats the Java rules, so a wrong decision above cannot overwrite a newer or another tenant's row
        query(deadline, """
                INSERT INTO device_metrics AS dm (id, tenant_id, device_id, minute_bucket, collected_at,
                    cpu_usage, memory_usage, disk_usage, network_in, network_out, uptime_seconds,
                    provider_connection_id, sync_run_id, sample_count, sample_fingerprint, sample_clock_sum, created_at, updated_at)
                SELECT gen_random_uuid(), :tenant, :device,
                       TIMESTAMPTZ 'epoch' + v.minute_us * INTERVAL '1 microsecond',
                       TIMESTAMPTZ 'epoch' + v.collected_us * INTERVAL '1 microsecond',
                       v.cpu_usage, v.memory_usage, v.disk_usage, v.network_in, v.network_out, v.uptime_seconds,
                       :conn, :run, v.sample_count, v.sample_fingerprint, v.sample_clock_sum, clock_timestamp(), clock_timestamp()
                FROM unnest(:minutes, :collected, :cpu, :memory, :disk, :netIn, :netOut, :uptime, :counts, :fingerprints, :clockSums)
                     AS v(minute_us, collected_us, cpu_usage, memory_usage, disk_usage, network_in, network_out, uptime_seconds,
                          sample_count, sample_fingerprint, sample_clock_sum)
                ON CONFLICT (device_id, minute_bucket) DO UPDATE SET
                    collected_at = EXCLUDED.collected_at,
                    cpu_usage = EXCLUDED.cpu_usage, memory_usage = EXCLUDED.memory_usage, disk_usage = EXCLUDED.disk_usage,
                    network_in = EXCLUDED.network_in, network_out = EXCLUDED.network_out, uptime_seconds = EXCLUDED.uptime_seconds,
                    provider_connection_id = EXCLUDED.provider_connection_id, sync_run_id = EXCLUDED.sync_run_id,
                    sample_count = EXCLUDED.sample_count, sample_fingerprint = EXCLUDED.sample_fingerprint,
                    sample_clock_sum = EXCLUDED.sample_clock_sum, updated_at = clock_timestamp()
                WHERE dm.tenant_id = EXCLUDED.tenant_id
                  AND (EXCLUDED.collected_at > dm.collected_at
                       OR (EXCLUDED.collected_at = dm.collected_at
                           AND EXCLUDED.sample_fingerprint IS DISTINCT FROM dm.sample_fingerprint))
                RETURNING dm.minute_bucket, (xmax = 0) AS inserted""", p,
                (rs, i) -> returned.put(instant(rs.getTimestamp(1)), rs.getBoolean(2)));

        // Cross-check: the database wrote exactly what Java decided (xmax = 0 is only used here, never to decide)
        Map<Instant, Boolean> expected = new HashMap<>();
        decisions.forEach((minute, d) -> {
            if (d == Decision.INSERTED || d == Decision.UPDATED) expected.put(minute, d == Decision.INSERTED);
        });
        if (!expected.equals(returned)) {
            throw new SliceFailedException(Failure.INCONSISTENT, null, "device " + slice.deviceId() + ": expected writes "
                    + expected + " but the database wrote " + returned, null, false, 0, 0);
        }
        return newest;
    }

    /** The §5 table for one minute; a different tenant is refused before this. */
    static Decision decide(Existing old, Instant collectedAt, Long fingerprint) {
        if (old == null) return Decision.INSERTED;
        int byTime = collectedAt.compareTo(old.collectedAt());
        if (byTime > 0) return Decision.UPDATED;
        if (byTime < 0) return Decision.REJECTED_OLDER;
        return Objects.equals(fingerprint, old.fingerprint()) ? Decision.UNCHANGED : Decision.UPDATED;
    }

    private static boolean shrank(Existing old, Integer sampleCount, Long clockSum) {
        return (old.sampleCount() != null && sampleCount != null && sampleCount < old.sampleCount())
                || (old.clockSum() != null && clockSum != null && clockSum < old.clockSum());
    }

    private static Long[] micros(Instant[] times) {
        Long[] micros = new Long[times.length];
        for (int i = 0; i < times.length; i++) {
            micros[i] = ChronoUnit.MICROS.between(Instant.EPOCH, times[i]);
        }
        return micros;
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant != null ? instant.atOffset(ZoneOffset.UTC) : null;
    }

    /** Maps a failed attempt to the §16 classes, keeping the original SQLSTATE. */
    static SliceFailedException classify(RuntimeException e, Instant txDeadline, Instant runDeadline, int lockRetries, int timeoutRetries) {
        if (e instanceof SliceFailedException failed) {
            boolean deferred = failed.getFailure() == Failure.TX_DEADLINE && !Instant.now().isBefore(runDeadline);
            return new SliceFailedException(failed.getFailure(), failed.getSqlState(), failed.getMessage(), failed.getCause(),
                    deferred, lockRetries, timeoutRetries);
        }
        String state = sqlState(e);
        Failure failure;
        if ("40P01".equals(state) || "55P03".equals(state)) {
            failure = Failure.LOCK_CONFLICT;
        } else if ("57014".equals(state)) {
            // statement_timeout is the time left, so a cancel after the deadline is ours; before it, someone else's
            failure = Instant.now().isBefore(txDeadline) ? Failure.CANCELED : Failure.TX_DEADLINE;
        } else if (state != null && (state.equals("25P03") || state.equals("57P01") || state.startsWith("08"))) {
            failure = Failure.SESSION_LOST;
        } else {
            failure = Failure.INCONSISTENT; // unexpected: rolled back, the device fails this run
        }
        boolean deferred = failure == Failure.TX_DEADLINE && !Instant.now().isBefore(runDeadline);
        return new SliceFailedException(failure, state, String.valueOf(e.getMessage()), e, deferred, lockRetries, timeoutRetries);
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    /** Before every statement: its timeout is the time left, so the whole transaction ends by the deadline (§16). */
    private void limit(Instant deadline) {
        long left = Duration.between(Instant.now(), deadline).toMillis();
        if (left <= 0) {
            throw new SliceFailedException(Failure.TX_DEADLINE, null, "transaction deadline reached", null, false, 0, 0);
        }
        jdbc.getJdbcOperations().queryForList("SELECT set_config('statement_timeout', ?, true)", String.valueOf(left));
    }

    private <T> List<T> query(Instant deadline, String sql, MapSqlParameterSource p, org.springframework.jdbc.core.RowMapper<T> mapper) {
        limit(deadline);
        return jdbc.query(sql, p, mapper);
    }

    private int update(Instant deadline, String sql, MapSqlParameterSource p) {
        limit(deadline);
        return jdbc.update(sql, p);
    }

    /** A SQL array on the transaction's own connection. */
    private Array array(String type, Object[] values) {
        return jdbc.getJdbcOperations().execute((ConnectionCallback<Array>) connection -> connection.createArrayOf(type, values));
    }

    private static SliceFailedException ownershipLost(String message) {
        return new SliceFailedException(Failure.OWNERSHIP_LOST, null, message, null, false, 0, 0);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp != null ? timestamp.toInstant() : null;
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
