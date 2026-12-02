package com.mspportal.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.integrationcore.dto.DiscoveredResource;
import com.mspportal.integrationcore.dto.NormalizedAlert;
import com.mspportal.integrationcore.entity.ProviderSyncRun;
import com.mspportal.integrationcore.enums.ProviderCapability;
import com.mspportal.monitoring.dto.ImportDeviceRequest;
import com.mspportal.monitoring.dto.ImportDeviceResult;
import com.mspportal.monitoring.service.DeviceService;
import com.mspportal.monitoring.service.MetricSliceWriter.Kind;
import com.mspportal.monitoring.service.MetricSliceWriter.Slice;
import com.mspportal.monitoring.service.MonitoringSyncService;
import com.mspportal.monitoring.service.SyncCycleStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A Zabbix host is one device on real PostgreSQL, however often it is synced or imported (docs/HUONG_DAN_CODEBASE.md §11).
 * The provider is MonitoringSyncServiceTest's fake; the lease, the cycle store and the locks are the real ones.
 */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
@AutoConfigureMockMvc
@Import(DeviceImportPostgresTest.FakeProviderOnly.class)
class DeviceImportPostgresTest extends SliceWriterPostgresFixture {

    /** The provider only: MonitoringSyncServiceTest's own config also swaps the cycle store and the writer for H2 stand-ins. */
    @TestConfiguration
    static class FakeProviderOnly {
        @Bean
        MonitoringSyncServiceTest.FakeProvider fakeMonitoringProvider() {
            return new MonitoringSyncServiceTest.FakeProvider();
        }
    }

    static final String IMPORT_TENANT = "PG_TEST_IMPORT";
    static final String LOCK_SERVER = "SELECT id FROM provider_connections"; // how HostOwnership.lockServer's statement starts

    @Autowired
    MockMvc mockMvc;
    @Autowired
    ObjectMapper objectMapper;
    @Autowired
    JwtTokenProvider jwt;
    @Autowired
    MonitoringSyncServiceTest.FakeProvider provider;
    @Autowired
    MonitoringSyncService syncService;
    @Autowired
    DeviceService deviceService;
    @Autowired
    SyncCycleStore cycleStore;

    private final UUID ours = UUID.randomUUID();

    @BeforeEach
    void ourConnection() {
        insertConnection(ours, IMPORT_TENANT);
        // a URL of its own: lockServer and the ownership check group connections by URL, and rows of a failed run may be left
        jdbc.update("UPDATE provider_connections SET provider_name = 'FAKE', status = 'CONNECTED', enabled = true, base_url = ? WHERE id = ?",
                "http://zbx-" + UUID.randomUUID() + ".test", ours);
        provider.hosts.clear();
        provider.alerts.clear();
        provider.capabilities.clear();
        provider.capabilities.add(ProviderCapability.DEVICE_ALERTS); // no metrics: the slice writer has tests of its own
        provider.hosts.add(DiscoveredResource.builder().externalId("h1").name("web-01").type("SERVER")
                .rawProperties(Map.of("status", "ONLINE", "ipAddress", "10.0.0.1", "source", Map.of("hostid", "h1"))).build());
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private int devices() {
        return count("SELECT count(*) FROM devices WHERE tenant_id = ?", IMPORT_TENANT);
    }

    private int deviceMappings() {
        return count("SELECT count(*) FROM provider_resource_mappings WHERE provider_connection_id = ? AND resource_type = 'DEVICE'", ours);
    }

    /** P-01: import a host, then sync twice: one device, one mapping, one alert per problem. */
    @Test
    void importThenTwoSyncsKeepOneDeviceOneMappingOneAlert() throws Exception {
        assertFalse(cycleStore instanceof MonitoringSyncServiceTest.RecordingCycleStore, "the real lease, not the H2 stand-in");
        provider.alerts.put("h1", List.of(NormalizedAlert.builder().externalId("e1").title("Problem e1").severity("CRITICAL")
                .status("OPEN").occurredAt(Instant.now()).source("FAKE").build()));

        mockMvc.perform(post("/api/v1/monitoring/devices/import")
                        .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", IMPORT_TENANT))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("providerConnectionId", ours,
                                "resources", List.of(Map.of("externalId", "h1"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newlyCreated").value(1)); // the import runs a sync as well
        for (int i = 0; i < 2; i++) {
            ProviderSyncRun run = syncService.syncConnection(ours);
            assertNotNull(run, "the lease is free: the import's own sync ended and released it");
            assertEquals("COMPLETED", run.getStatus());
        }

        assertEquals(1, devices());
        assertEquals(1, deviceMappings());
        assertEquals(1, count("SELECT count(*) FROM alerts WHERE tenant_id = ? AND provider_object_id = 'e1'", IMPORT_TENANT));
    }

    /**
     * P-05: two imports of one host at the same time. The import locks the connection first, so the second one waits and
     * then finds the first one's mapping. Another session holds the connection row until both imports wait on it, so the
     * race happens every time; without the lock neither would wait and the test fails there.
     */
    @Test
    void twoImportsOfOneHostAtOnceMakeOneDevice() throws Exception {
        CompletableFuture<Void> holder = holding("SELECT id FROM provider_connections WHERE id = ? FOR UPDATE", ours, 3_000, false);
        CompletableFuture<ImportDeviceResult> a = CompletableFuture.supplyAsync(() -> importH1(ours), SESSIONS);
        CompletableFuture<ImportDeviceResult> b = CompletableFuture.supplyAsync(() -> importH1(ours), SESSIONS);
        try {
            waitingAtTheLock(2);
            holder.get(10, TimeUnit.SECONDS);
            List<ImportDeviceResult> results = List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));

            assertEquals(1, results.stream().mapToInt(ImportDeviceResult::getNewlyCreated).sum());
            assertEquals(1, results.stream().mapToInt(ImportDeviceResult::getAlreadyImported).sum());
            assertEquals(0, results.stream().mapToInt(ImportDeviceResult::getFailed).sum());
            assertEquals(1, devices());
            assertEquals(1, deviceMappings());
        } finally {
            // the imports write until they end: the cleanup after the test must not run under them
            CompletableFuture.allOf(a, b).exceptionally(e -> null).get(30, TimeUnit.SECONDS);
        }
    }

    /**
     * C9: deleting a device deletes its alerts (foreign key) but not the provider's mapping of their problems. Imported
     * again, the device gets an alert for each problem that is still open: the old mapping must not hide it.
     */
    @Test
    void aDeviceDeletedAndImportedAgainGetsAlertsForItsOpenProblems() throws Exception {
        provider.alerts.put("h1", List.of(NormalizedAlert.builder().externalId("e1").title("Problem e1").severity("CRITICAL")
                .status("OPEN").occurredAt(Instant.now()).source("FAKE").build()));
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", IMPORT_TENANT);
        String importH1 = objectMapper.writeValueAsString(Map.of("providerConnectionId", ours, "resources", List.of(Map.of("externalId", "h1"))));
        mockMvc.perform(post("/api/v1/monitoring/devices/import").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(importH1)).andExpect(status().isOk());
        UUID first = jdbc.queryForObject("SELECT id FROM devices WHERE tenant_id = ?", UUID.class, IMPORT_TENANT);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/monitoring/devices/" + first)
                .header("Authorization", admin)).andExpect(status().isNoContent());
        assertEquals(0, count("SELECT count(*) FROM alerts WHERE tenant_id = ?", IMPORT_TENANT), "the alert went with its device");
        mockMvc.perform(post("/api/v1/monitoring/devices/import").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(importH1)).andExpect(status().isOk()); // runs a sync too

        UUID second = jdbc.queryForObject("SELECT id FROM devices WHERE tenant_id = ?", UUID.class, IMPORT_TENANT);
        assertNotEquals(first, second);
        assertEquals("OPEN", jdbc.queryForObject("SELECT status FROM alerts WHERE device_id = ? AND provider_object_id = 'e1'", String.class, second));
    }

    /** DeviceService as an MSP admin calls it; called directly, as MockMvc is not meant for requests from several threads. */
    private ImportDeviceResult importH1(UUID connection) {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("admin@test.com", null, "ROLE_PLATFORM_ADMIN"));
        try {
            ImportDeviceRequest request = new ImportDeviceRequest();
            request.setProviderConnectionId(connection);
            request.setResources(List.of(DiscoveredResource.builder().externalId("h1").build()));
            return deviceService.importDevices(request, IMPORT_TENANT);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** Waits until n sessions of this database wait for a lock in a statement of lockServer's shape. */
    private void waitingAtTheLock(int n) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            int waiting = count("""
                    SELECT count(DISTINCT a.pid) FROM pg_stat_activity a JOIN pg_locks l ON l.pid = a.pid AND NOT l.granted
                    WHERE a.datname = current_database() AND a.query LIKE ? AND a.pid <> pg_backend_pid()""", LOCK_SERVER + "%");
            if (waiting >= n) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("fewer than " + n + " imports waited on the connection lock");
    }

    private UUID connectionToTheSameServer() {
        UUID id = UUID.randomUUID();
        insertConnection(id, IMPORT_TENANT);
        jdbc.update("UPDATE provider_connections SET provider_name = 'FAKE', status = 'CONNECTED', enabled = true, base_url = "
                + "(SELECT upper(base_url) || '/api_jsonrpc.php' FROM provider_connections WHERE id = ?) WHERE id = ?", ours, id);
        return id;
    }

    /** M-07 on PostgreSQL: a second connection of the tenant to the same server is refused a host the first one monitors. */
    @Test
    void aSecondConnectionToTheSameServerIsRefusedTheHost() {
        UUID second = connectionToTheSameServer();

        assertEquals(1, importH1(ours).getNewlyCreated());
        ImportDeviceResult refused = importH1(second);

        assertEquals(0, refused.getNewlyCreated());
        assertEquals(1, refused.getRejected().size());
        assertEquals(1, devices());
    }

    /**
     * The writer refuses a device linked through two connections, so the link moves, and with its cursor the chart goes on
     * through the new connection. The alert moves with it, in PostgreSQL's own SQL.
     */
    @Test
    void aMovedHostGoesOnWritingItsChartThroughTheNewConnection() {
        provider.alerts.put("h1", List.of(NormalizedAlert.builder().externalId("e1").title("Problem e1").severity("CRITICAL")
                .status("OPEN").occurredAt(Instant.now()).source("FAKE").build()));
        assertEquals(1, importH1(ours).getNewlyCreated());
        UUID imported = jdbc.queryForObject("SELECT id FROM devices WHERE tenant_id = ?", UUID.class, IMPORT_TENANT);
        UUID second = connectionToTheSameServer();
        jdbc.update("UPDATE provider_resource_mappings SET sync_status = 'STALE', metrics_synced_until = ? "
                + "WHERE provider_connection_id = ? AND resource_type = 'DEVICE'", Timestamp.from(TEN), ours);

        assertEquals(1, importH1(second).getUpdated());

        assertEquals(1, devices());
        assertEquals(1, count("SELECT count(*) FROM alerts WHERE provider_connection_id = ?", second));
        assertEquals(1, count("SELECT count(*) FROM provider_resource_mappings WHERE provider_connection_id = ? AND resource_type = 'ALERT'", second));
        UUID nextRun = UUID.randomUUID();
        insertRun(nextRun, IMPORT_TENANT, second);
        writer.write(new Slice(second, "h1", imported, nextRun, Kind.ADVANCE, TEN, at("10:05:00"), TEN,
                List.of(snap("10:02:00", 5, 1, 1, 1)), false), deadline());
        assertEquals(at("10:05:00"), cursorOf(imported));
        assertEquals(1, snapshotCount(imported));
    }

    /** Two connections import a lost host at once: the lock lets one move it, and the other then finds it monitored. */
    @Test
    void twoImportsOfALostHostAtOnceMoveItOnce() throws Exception {
        assertEquals(1, importH1(ours).getNewlyCreated());
        UUID second = connectionToTheSameServer();
        UUID third = connectionToTheSameServer();
        jdbc.update("UPDATE provider_resource_mappings SET sync_status = 'STALE' WHERE provider_connection_id = ?", ours);
        CompletableFuture<Void> holder = holding("SELECT id FROM provider_connections WHERE id = ? FOR UPDATE", ours, 3_000, false);
        CompletableFuture<ImportDeviceResult> a = CompletableFuture.supplyAsync(() -> importH1(second), SESSIONS);
        CompletableFuture<ImportDeviceResult> b = CompletableFuture.supplyAsync(() -> importH1(third), SESSIONS);
        try {
            waitingAtTheLock(2);
            holder.get(10, TimeUnit.SECONDS);
            List<ImportDeviceResult> results = List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));

            assertEquals(1, results.stream().mapToInt(ImportDeviceResult::getUpdated).sum());
            assertEquals(1, results.stream().mapToInt(r -> r.getRejected().size()).sum());
            assertEquals(0, results.stream().mapToInt(ImportDeviceResult::getFailed).sum());
            assertEquals(1, devices());
            assertEquals(1, count("SELECT count(*) FROM provider_resource_mappings WHERE tenant_id = ? AND resource_type = 'DEVICE'", IMPORT_TENANT));
        } finally {
            CompletableFuture.allOf(a, b).exceptionally(e -> null).get(30, TimeUnit.SECONDS);
        }
    }

    /**
     * P-08, the second line of defence: device and mapping are written in one transaction (the mapping upsert joins it), and
     * V27 gives a host one mapping per connection. So a duplicate device cannot be committed even without the lock.
     */
    @Test
    void theDatabaseRefusesASecondMappingOfOneHost() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        insertDevice(first, IMPORT_TENANT);
        insertDevice(second, IMPORT_TENANT);
        insertMapping(ours, IMPORT_TENANT, "h1", first);

        assertThrows(DuplicateKeyException.class, () -> insertMapping(ours, IMPORT_TENANT, "h1", second));
    }
}
