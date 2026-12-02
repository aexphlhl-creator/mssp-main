package com.mspportal.application;

import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.dto.NormalizedMetric;
import com.mspportal.monitoring.service.MetricSliceWriter;
import com.mspportal.monitoring.service.MetricSliceWriter.Kind;
import com.mspportal.monitoring.service.MetricSliceWriter.Slice;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One tenant, connection, device, mapping and run on real PostgreSQL for the slice writer tests. Needs a throwaway
 * database migrated by Flyway, e.g. MSP_PG_TEST_URL=jdbc:postgresql://localhost:5434/msp_portal_b2c_test with DB_USER / DB_PASS.
 */
@SpringBootTest(classes = MSPApplication.class, properties = {
        "spring.datasource.url=${MSP_PG_TEST_URL}",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.datasource.username=${DB_USER:postgres}",
        "spring.datasource.password=${DB_PASS:}",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.hibernate.ddl-auto=validate", // the entities must match the migrations
        "spring.flyway.enabled=true"})
@ActiveProfiles("test")
abstract class SliceWriterPostgresFixture {

    static final String TENANT = "PG_TEST_A";
    static final Instant TEN = Instant.parse("2026-10-16T10:00:00Z");

    @Autowired
    MetricSliceWriter writer;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    DataSource dataSource;

    final UUID connection = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID run = UUID.randomUUID();
    final String host = "h-" + UUID.randomUUID();

    @BeforeEach
    void createFixture() {
        insertConnection(connection, TENANT);
        insertDevice(device, TENANT);
        insertMapping(connection, TENANT, host, device);
        insertRun(run, TENANT, connection);
    }

    @AfterEach
    void dropFixture() {
        jdbc.update("DELETE FROM provider_connections WHERE tenant_id LIKE 'PG_TEST_%'"); // mappings and runs cascade
        jdbc.update("DELETE FROM devices WHERE tenant_id LIKE 'PG_TEST_%'");             // snapshots cascade
    }

    void insertConnection(UUID id, String tenant) {
        jdbc.update("INSERT INTO provider_connections (id, tenant_id, provider_type, provider_name, status) VALUES (?, ?, 'MONITORING', 'ZABBIX', 'ACTIVE')",
                id, tenant);
    }

    void insertDevice(UUID id, String tenant) {
        jdbc.update("INSERT INTO devices (id, tenant_id, hostname, device_type, status) VALUES (?, ?, 'pg-test', 'SERVER', 'ONLINE')", id, tenant);
    }

    void insertMapping(UUID conn, String tenant, String hostId, UUID dev) {
        jdbc.update("INSERT INTO provider_resource_mappings (tenant_id, provider_connection_id, resource_type, external_resource_id, internal_resource_id) "
                + "VALUES (?, ?, 'DEVICE', ?, ?)", tenant, conn, hostId, dev);
    }

    void insertRun(UUID id, String tenant, UUID conn) {
        jdbc.update("INSERT INTO provider_sync_runs (id, tenant_id, provider_connection_id, started_at, status) VALUES (?, ?, ?, now(), 'RUNNING')",
                id, tenant, conn);
    }

    static Instant at(String time) {
        return Instant.parse("2026-10-16T" + time + "Z");
    }

    static MetricSnapshot snap(String t, double cpu, int count, long fingerprint, long clockSum) {
        Instant collected = at(t);
        return new MetricSnapshot(collected.truncatedTo(ChronoUnit.MINUTES), collected,
                List.of(NormalizedMetric.builder().metricName("CPU").value(cpu).unit("%").build()), count, fingerprint, clockSum);
    }

    Slice slice(Kind kind, Instant from, Instant to, Instant expected, boolean phase1, MetricSnapshot... snapshots) {
        return new Slice(connection, host, device, run, kind, from, to, expected, List.of(snapshots), phase1);
    }

    static Instant deadline() {
        return Instant.now().plusSeconds(60);
    }

    Map<String, Object> runRow(UUID id) {
        return jdbc.queryForMap("SELECT * FROM provider_sync_runs WHERE id = ?", id);
    }

    Map<String, Object> runRow() {
        return runRow(run);
    }

    Instant cursorOf(UUID dev) {
        Timestamp t = jdbc.queryForObject("SELECT metrics_synced_until FROM provider_resource_mappings WHERE internal_resource_id = ?",
                Timestamp.class, dev);
        return t != null ? t.toInstant() : null;
    }

    Instant cursor() {
        return cursorOf(device);
    }

    double cpuAt(String minute) {
        return jdbc.queryForObject("SELECT cpu_usage FROM device_metrics WHERE device_id = ? AND minute_bucket = ?",
                Double.class, device, Timestamp.from(at(minute)));
    }

    int snapshotCount(UUID dev) {
        return jdbc.queryForObject("SELECT count(*) FROM device_metrics WHERE device_id = ?", Integer.class, dev);
    }

    static final ExecutorService SESSIONS = Executors.newCachedThreadPool();

    /**
     * Another session: runs {@code sql} on the row with this id (a FOR UPDATE or a DELETE) in its own transaction,
     * signals, keeps the transaction open for {@code millis}, then commits or rolls back.
     */
    CompletableFuture<Void> otherSession(String sql, UUID id, long millis, boolean commit, CountDownLatch started) {
        return CompletableFuture.runAsync(() -> {
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                try (PreparedStatement st = c.prepareStatement(sql)) {
                    st.setObject(1, id);
                    st.execute();
                }
                started.countDown();
                Thread.sleep(millis);
                if (commit) c.commit(); else c.rollback();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, SESSIONS);
    }

    /** Waits until a session running a statement that starts with {@code sql} waits for a lock; returns its pid and lock type. */
    Map<String, Object> waitingOn(String sql) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT a.pid, l.locktype FROM pg_stat_activity a JOIN pg_locks l ON l.pid = a.pid AND NOT l.granted
                    WHERE a.query LIKE ? AND a.pid <> pg_backend_pid()""", sql + "%");
            if (!rows.isEmpty()) {
                return rows.get(0);
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no session waited on: " + sql);
    }

    /** Opens the other session and returns once it holds its locks. */
    CompletableFuture<Void> holding(String sql, UUID id, long millis, boolean commit) throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<Void> session = otherSession(sql, id, millis, commit, started);
        assertTrue(started.await(5, TimeUnit.SECONDS), "the other session started");
        return session;
    }
}
