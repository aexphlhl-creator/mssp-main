package com.mspportal.monitoring.service;

import com.mspportal.integrationcore.entity.ProviderSyncRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * The run-level SQL of docs/THIET_KE_METRIC_1_PHUT.md §9: claiming the minute, the lease, starting and ending a run.
 * Every time comes from the database clock (clock_timestamp()), never from now() or the JVM. PostgreSQL only.
 */
@Component
public class SyncCycleStore {

    private static final Logger log = LoggerFactory.getLogger(SyncCycleStore.class);
    static final Duration HOST_STEP_EVERY = Duration.ofMinutes(5);

    /** A run this backend owns: the minute M it was started for, its row, its lease token and FULL / FAST. */
    public record Cycle(Instant minute, UUID runId, UUID token, String kind) {
    }

    private final NamedParameterJdbcTemplate named;
    private final TransactionTemplate transactions;

    public SyncCycleStore(NamedParameterJdbcTemplate named, PlatformTransactionManager transactionManager) {
        this.named = named;
        this.transactions = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
    }

    /**
     * One minute's start, in one transaction on the connection row (§9 "Thứ tự một lượt"): claim the minute, check that
     * this backend is not busy, take the lease, mark runs left by a dead owner ABANDONED, create the RUNNING run.
     * Empty when another backend has the minute (nothing counted) or the cycle is skipped (cycles_skipped_busy + 1).
     */
    public Optional<Cycle> startCycle(UUID connectionId, BooleanSupplier busy) {
        UUID token = UUID.randomUUID();
        return transactions.execute(tx -> {
            MapSqlParameterSource p = new MapSqlParameterSource("id", connectionId).addValue("token", token);
            // clock_timestamp() changes on every call, so MATERIALIZED makes the CTE compute M exactly once
            List<Map<String, Object>> claimed = named.queryForList("""
                    WITH t AS MATERIALIZED (
                      SELECT to_timestamp(floor(extract(epoch FROM clock_timestamp()) / 60) * 60) AS m
                    )
                    UPDATE provider_connections pc
                    SET cycles_missed = pc.cycles_missed + CASE
                            WHEN pc.last_scheduled_minute IS NULL THEN 0
                            ELSE GREATEST((extract(epoch FROM (t.m - pc.last_scheduled_minute)) / 60)::int - 1, 0)
                          END,
                        last_scheduled_minute = t.m
                    FROM t
                    WHERE pc.id = :id
                      AND (pc.last_scheduled_minute IS NULL OR pc.last_scheduled_minute < t.m)
                    RETURNING t.m, pc.hosts_synced_at, pc.tenant_id""", p);
            if (claimed.isEmpty()) {
                return Optional.<Cycle>empty(); // another backend took this minute: stop, count nothing
            }
            Instant m = ((Timestamp) claimed.get(0).get("m")).toInstant();
            Timestamp hostsSyncedAt = (Timestamp) claimed.get(0).get("hosts_synced_at");
            String tenant = (String) claimed.get(0).get("tenant_id");
            if (busy.getAsBoolean() || acquireLease(p) == null) {
                named.update("UPDATE provider_connections SET cycles_skipped_busy = cycles_skipped_busy + 1 WHERE id = :id", p);
                return Optional.<Cycle>empty();
            }
            // Right only because we hold the lease now: the previous one expired, so its owner may no longer write
            int abandoned = named.update("""
                    UPDATE provider_sync_runs SET status = 'ABANDONED', error_message = 'backend stopped before finishing'
                    WHERE provider_connection_id = :id AND status = 'RUNNING' AND lease_token IS DISTINCT FROM :token""", p);
            if (abandoned > 0) {
                named.update("UPDATE provider_connections SET cycles_abandoned = cycles_abandoned + :n WHERE id = :id", p.addValue("n", abandoned));
            }
            String kind = hostsSyncedAt == null || !hostsSyncedAt.toInstant().isAfter(m.minus(HOST_STEP_EVERY)) ? "FULL" : "FAST";
            UUID runId = insertRun(p, tenant, kind);
            log.info("Connection {} minute {}: {} run {} under lease {} ({} abandoned runs marked)", connectionId, m, kind, runId,
                    shortToken(token), abandoned);
            return Optional.of(new Cycle(m, runId, token, kind));
        });
    }

    /** Sync Now (§9): take the lease and create the run in one transaction, always FULL; empty when the lease is taken (409). */
    public Optional<Cycle> startManualRun(UUID connectionId) {
        UUID token = UUID.randomUUID();
        return transactions.execute(tx -> {
            MapSqlParameterSource p = new MapSqlParameterSource("id", connectionId).addValue("token", token);
            Map<String, Object> lease = acquireLease(p);
            if (lease == null) {
                return Optional.<Cycle>empty();
            }
            UUID runId = insertRun(p, (String) lease.get("tenant_id"), "FULL");
            Instant m = ((Timestamp) lease.get("m")).toInstant();
            log.info("Connection {}: Sync Now run {} under lease {} until {}", connectionId, runId, shortToken(token), lease.get("sync_lease_until"));
            return Optional.of(new Cycle(m, runId, token, "FULL"));
        });
    }

    /** §9 "Lấy": only a free or expired lease can be taken; the row lock queues concurrent attempts. */
    private Map<String, Object> acquireLease(MapSqlParameterSource p) {
        List<Map<String, Object>> rows = named.queryForList("""
                UPDATE provider_connections SET sync_lease_owner = :token, sync_lease_until = clock_timestamp() + interval '3 minutes'
                WHERE id = :id AND (sync_lease_until IS NULL OR sync_lease_until < clock_timestamp())
                RETURNING sync_lease_until, tenant_id, to_timestamp(floor(extract(epoch FROM clock_timestamp()) / 60) * 60) AS m""", p);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private UUID insertRun(MapSqlParameterSource p, String tenant, String kind) {
        UUID runId = UUID.randomUUID();
        named.update("""
                INSERT INTO provider_sync_runs (id, tenant_id, provider_connection_id, started_at, status, objects_fetched,
                    objects_created, objects_updated, objects_failed, lease_token, run_kind, created_at, updated_at)
                VALUES (:run, :tenant, :id, clock_timestamp(), 'RUNNING', 0, 0, 0, 0, :token, :kind, clock_timestamp(), clock_timestamp())""",
                p.addValue("run", runId).addValue("tenant", tenant).addValue("kind", kind));
        return runId;
    }

    /**
     * §9 "Gia hạn", after each provider request and each slice. Expired means lost, even with no new owner yet:
     * false tells the run to stop writing and end as FAILED ("lease lost").
     */
    public boolean renewLease(UUID connectionId, UUID token) {
        List<Timestamp> until = named.queryForList("""
                UPDATE provider_connections SET sync_lease_until = clock_timestamp() + interval '3 minutes'
                WHERE id = :id AND sync_lease_owner = :token AND sync_lease_until > clock_timestamp()
                RETURNING sync_lease_until""", new MapSqlParameterSource("id", connectionId).addValue("token", token), Timestamp.class);
        if (until.isEmpty()) {
            log.warn("Connection {}: lease {} lost (expired or taken by another backend)", connectionId, shortToken(token));
            return false;
        }
        log.debug("Connection {}: lease {} renewed until {}", connectionId, shortToken(token), until.get(0).toInstant());
        return true;
    }

    /**
     * §9 fencing, inside the caller's write transaction: true when the lease is still ours, and then the connection row
     * stays locked until that transaction ends, so no other owner can take the lease while its writes are in flight.
     * False means the lease is gone: the caller must roll back and write nothing more, not even the run's end.
     */
    public boolean holdLease(UUID connectionId, UUID token) {
        return !named.queryForList("""
                SELECT id FROM provider_connections
                WHERE id = :id AND sync_lease_owner = :token AND sync_lease_until > clock_timestamp()
                FOR NO KEY UPDATE""", new MapSqlParameterSource("id", connectionId).addValue("token", token), UUID.class).isEmpty();
    }

    /**
     * §9 "Kết thúc lượt": one transaction that locks the connection first, then the run. {@code end} carries what the run
     * measured in memory: its event counters (§8) and other numbers are written whether or not the lease is still ours;
     * its status, error and the connection fields only while it is. Returns whether the lease was still ours; when it was
     * not, the new owner has already marked the run ABANDONED and its lease is left alone.
     */
    public boolean finishCycle(UUID connectionId, Cycle cycle, ProviderSyncRun end, boolean succeeded, boolean hostsSynced) {
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            MapSqlParameterSource p = new MapSqlParameterSource("id", connectionId).addValue("token", cycle.token())
                    .addValue("run", cycle.runId())
                    .addValue("lr", end.getLockRetries()).addValue("lf", end.getLockFailures())
                    .addValue("tr", end.getTimeoutRetries()).addValue("tf", end.getTimeoutFailures())
                    .addValue("rows", end.getHistoryRowsRead()).addValue("p1ms", end.getPhase1Ms(), java.sql.Types.BIGINT)
                    .addValue("p1budget", end.getPhase1BudgetMs(), java.sql.Types.BIGINT)
                    .addValue("d", end.getDevicesDeferred()).addValue("fd", end.getDevicesFailed())
                    .addValue("of", end.getObjectsFetched(), java.sql.Types.INTEGER).addValue("ou", end.getObjectsUpdated(), java.sql.Types.INTEGER)
                    .addValue("oc", end.getObjectsCreated(), java.sql.Types.INTEGER).addValue("ofl", end.getObjectsFailed(), java.sql.Types.INTEGER)
                    .addValue("hni", end.getHostsNotImported(), java.sql.Types.INTEGER)
                    .addValue("bp", end.getBackfillPending())
                    // pgjdbc takes OffsetDateTime, not Timestamp, for TIMESTAMP_WITH_TIMEZONE
                    .addValue("gap", end.getOldestGapAt() != null ? end.getOldestGapAt().atOffset(java.time.ZoneOffset.UTC) : null,
                            java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                    .addValue("final", end.getStatus()).addValue("error", end.getErrorMessage(), java.sql.Types.VARCHAR)
                    .addValue("succeeded", succeeded).addValue("hosts_ok", hostsSynced)
                    .addValue("m", Timestamp.from(cycle.minute()));
            List<UUID> owner = named.queryForList("SELECT sync_lease_owner FROM provider_connections WHERE id = :id FOR NO KEY UPDATE", p, UUID.class);
            named.update("""
                    UPDATE provider_sync_runs SET lock_retries = lock_retries + :lr, lock_failures = lock_failures + :lf,
                        timeout_retries = timeout_retries + :tr, timeout_failures = timeout_failures + :tf,
                        history_rows_read = history_rows_read + :rows, phase1_ms = :p1ms, phase1_budget_ms = :p1budget,
                        devices_deferred = :d, devices_failed = :fd,
                        objects_fetched = :of, objects_updated = :ou, objects_created = :oc, objects_failed = :ofl,
                        hosts_not_imported = :hni, backfill_pending = :bp, oldest_gap_at = :gap
                    WHERE id = :run""", p);
            boolean stillOwner = !owner.isEmpty() && cycle.token().equals(owner.get(0));
            if (stillOwner) {
                named.update("""
                        UPDATE provider_sync_runs SET status = :final, completed_at = clock_timestamp(), error_message = :error
                        WHERE id = :run AND status = 'RUNNING'""", p);
                named.update("""
                        UPDATE provider_connections SET sync_lease_owner = NULL, sync_lease_until = NULL,
                            last_sync_at = clock_timestamp(), last_error = :error,
                            last_successful_sync_at = CASE WHEN :succeeded THEN clock_timestamp() ELSE last_successful_sync_at END,
                            hosts_synced_at = CASE WHEN :hosts_ok THEN :m ELSE hosts_synced_at END
                        WHERE id = :id AND sync_lease_owner = :token""", p);
            }
            log.info("Connection {}: run {} ended {} (lease {} {})", connectionId, cycle.runId(), stillOwner ? end.getStatus() : "after losing the lease",
                    shortToken(cycle.token()), stillOwner ? "released" : "already taken by another owner");
            return stillOwner;
        }));
    }

    /** Only the first 8 characters go to the log: enough to match lines, never the whole token. */
    static String shortToken(UUID token) {
        return token.toString().substring(0, 8);
    }


}
