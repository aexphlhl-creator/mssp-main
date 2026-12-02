package com.mspportal.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.dto.DiscoveredResource;
import com.mspportal.integrationcore.dto.MetricHistory;
import com.mspportal.integrationcore.dto.MetricSnapshot;
import com.mspportal.integrationcore.dto.NormalizedAlert;
import com.mspportal.integrationcore.dto.NormalizedMetric;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.entity.ProviderResourceMapping;
import com.mspportal.integrationcore.enums.MappingSyncStatus;
import com.mspportal.integrationcore.entity.ProviderSyncRun;
import com.mspportal.integrationcore.enums.DataStatus;
import com.mspportal.integrationcore.enums.ProviderCapability;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.provider.MonitoringProvider;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.integrationcore.repository.ProviderErrorRepository;
import com.mspportal.integrationcore.repository.ProviderRawDataRepository;
import com.mspportal.integrationcore.repository.ProviderResourceMappingRepository;
import com.mspportal.integrationcore.repository.ProviderSyncRunRepository;
import com.mspportal.integrationcore.service.ProviderRawDataCleanupService;
import com.mspportal.integrationcore.service.ProviderSyncHistoryCleanupService;
import com.mspportal.integrationcore.service.ProviderResourceMappingService;
import com.mspportal.monitoring.entity.Alert;
import com.mspportal.monitoring.entity.Device;
import com.mspportal.monitoring.entity.DeviceMetric;
import com.mspportal.subscription.entity.Plan;
import com.mspportal.subscription.entity.TenantSubscription;
import com.mspportal.subscription.enums.FeatureKey;
import com.mspportal.subscription.enums.SubscriptionStatus;
import com.mspportal.subscription.repository.PlanRepository;
import com.mspportal.subscription.repository.TenantSubscriptionRepository;
import com.mspportal.monitoring.entity.Site;
import com.mspportal.monitoring.enums.AlertSeverity;
import com.mspportal.monitoring.enums.AlertStatus;
import com.mspportal.monitoring.enums.DeviceStatus;
import com.mspportal.monitoring.enums.DeviceType;
import com.mspportal.monitoring.enums.SiteStatus;
import com.mspportal.monitoring.repository.AlertRepository;
import com.mspportal.monitoring.repository.DeviceMetricRepository;
import com.mspportal.monitoring.repository.DeviceRepository;
import com.mspportal.monitoring.repository.SiteRepository;
import com.mspportal.monitoring.service.DeviceMetricCleanupService;
import com.mspportal.monitoring.service.MetricSliceWriter;
import com.mspportal.monitoring.service.MetricSliceWriter.Failure;
import com.mspportal.monitoring.service.MetricSliceWriter.Kind;
import com.mspportal.monitoring.service.MetricSliceWriter.Outcome;
import com.mspportal.monitoring.service.MetricSliceWriter.Slice;
import com.mspportal.monitoring.service.MonitoringSyncService;
import com.mspportal.monitoring.service.SyncCycleStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Phase 2 acceptance: one sync path, idempotent, failure-tolerant, and screens that never call the provider. */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(MonitoringSyncServiceTest.FakeProviderConfig.class)
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
class MonitoringSyncServiceTest {

    /** A provider the test controls; it counts every call so the read paths can prove they make none. */
    static class FakeProvider implements MonitoringProvider {
        final List<DiscoveredResource> hosts = new ArrayList<>();
        final Map<String, List<NormalizedMetric>> metrics = new HashMap<>();
        final Map<String, List<NormalizedAlert>> alerts = new HashMap<>();
        final Map<String, List<MetricSnapshot>> history = new HashMap<>();
        final AtomicInteger calls = new AtomicInteger();
        boolean failHosts;
        boolean failMetrics;
        boolean failAlerts;
        final Set<ProviderCapability> capabilities = new HashSet<>();

        boolean failUnexpectedly;
        RuntimeException hostFailure, alertFailure, metricFailure; // a provider error of a given kind, thrown as is
        Runnable duringHosts; // runs inside host.get: something that happens while a run is in flight
        String malformed; // "host.get" / "problem.get": the call gets an answer that is not a list

        void failIfMalformed(String rpc) {
            if (rpc.equals(malformed)) {
                throw new com.mspportal.monitoring.provider.ZabbixApiException(
                        com.mspportal.monitoring.provider.ZabbixApiException.Kind.INVALID_REQUEST, rpc + " returned a LinkedHashMap instead of a list");
            }
        }

        public Set<ProviderCapability> supportedCapabilities() {
            if (failUnexpectedly) throw new IllegalStateException("unexpected failure");
            return Set.copyOf(capabilities);
        }

        public String getProviderName() { return "FAKE"; }
        volatile boolean healthy = true; // what Test Health finds
        final AtomicInteger healthCalls = new AtomicInteger();
        public boolean testConnection() { healthCalls.incrementAndGet(); return healthy; }
        public List<Object> getSites() { return List.of(); }
        public List<Object> getDevices() { return List.of(); }
        public List<Object> getMetrics() { return List.of(); }
        public List<Object> getAlerts() { return List.of(); }
        public Object getSummary() { return Map.of(); }

        final AtomicInteger hostCalls = new AtomicInteger();

        public List<DiscoveredResource> discoverDevices(UUID connectionId) {
            calls.incrementAndGet();
            hostCalls.incrementAndGet();
            if (duringHosts != null) duringHosts.run();
            if (failHosts) throw new IllegalStateException("provider unreachable");
            if (hostFailure != null) throw hostFailure;
            failIfMalformed("host.get");
            return List.copyOf(hosts);
        }

        public Map<String, List<NormalizedMetric>> getMetricsBatch(UUID connectionId, Collection<String> ids) {
            calls.incrementAndGet();
            if (failMetrics) throw new IllegalStateException("item.get timed out");
            if (metricFailure != null) throw metricFailure;
            return Map.copyOf(metrics);
        }

        public MetricHistory getMetricHistory(UUID connectionId, Collection<String> ids, Instant from, Instant to, Instant deadline,
                                              java.util.function.LongConsumer rowsRead) {
            if (slowHistory) waitForTheDeadline(deadline, "history.get");
            calls.incrementAndGet();
            rowsRead.accept(history.size());
            return new MetricHistory(Map.copyOf(history));
        }

        boolean slowHosts;
        boolean slowAlerts;
        boolean slowMetrics;
        boolean slowHistory;

        public Map<String, List<NormalizedMetric>> getMetricsBatch(UUID connectionId, Collection<String> ids, Instant deadline) {
            if (slowMetrics) waitForTheDeadline(deadline, "item.get");
            return getMetricsBatch(connectionId, ids);
        }

        /** A provider call that only gives up when its deadline is about to pass, as ZabbixClient does. */
        private static void waitForTheDeadline(Instant deadline, String what) {
            try {
                Thread.sleep(Math.max(0, java.time.Duration.between(Instant.now(), deadline).toMillis() - 1000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException(what + ": stopped at the deadline");
        }

        /** Connections whose provider hangs: every host.get waits for its deadline. */
        final Set<UUID> hanging = java.util.concurrent.ConcurrentHashMap.newKeySet();
        boolean emptyAfterTheDeadline; // host.get answers [] just after the host step's deadline
        boolean scopeUnreadable; // a saved host group is no longer visible to the account
        boolean scopeUnreadableAfterTheDeadline; // ... and the provider says so just after the host step's deadline

        public List<DiscoveredResource> discoverDevices(UUID connectionId, Instant deadline) {
            if (slowHosts || hanging.contains(connectionId)) waitForTheDeadline(deadline, "host.get");
            if (scopeUnreadable || scopeUnreadableAfterTheDeadline) {
                if (scopeUnreadableAfterTheDeadline) {
                    try {
                        Thread.sleep(Math.max(0, java.time.Duration.between(Instant.now(), deadline).toMillis() + 200));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                calls.incrementAndGet();
                hostCalls.incrementAndGet();
                throw new com.mspportal.integrationcore.exception.HostScopeUnreadableException(
                        "Host groups 23 of the connection's scope are no longer visible to the API account");
            }
            if (emptyAfterTheDeadline) {
                try {
                    Thread.sleep(Math.max(0, java.time.Duration.between(Instant.now(), deadline).toMillis() + 200));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                calls.incrementAndGet();
                hostCalls.incrementAndGet();
                return List.of();
            }
            return discoverDevices(connectionId);
        }

        public Map<String, List<NormalizedAlert>> getAlertsBatch(UUID connectionId, Collection<String> ids, Instant deadline) {
            if (slowAlerts) waitForTheDeadline(deadline, "problem.get");
            return getAlertsBatch(connectionId, ids);
        }

        public Map<String, List<NormalizedAlert>> getAlertsBatch(UUID connectionId, Collection<String> ids) {
            calls.incrementAndGet();
            if (failAlerts) throw new IllegalStateException("problem.get timed out");
            if (alertFailure != null) throw alertFailure;
            failIfMalformed("problem.get");
            return Map.copyOf(alerts);
        }
    }

    /** H2 cannot run the slice writer's PostgreSQL SQL (MetricSliceWriterPostgresTest covers it): slices are recorded instead. */
    static class RecordingWriter extends MetricSliceWriter {
        final List<Slice> slices = new ArrayList<>();
        final Map<String, SliceFailedException> failFor = new HashMap<>();

        RecordingWriter() { super(null, null); }

        @Override public Instant currentMinute() { return Instant.now().truncatedTo(ChronoUnit.MINUTES); }
        @Override public void backOffMetrics(UUID mappingId, Long itemsFingerprint, UUID leaseToken) { }
        @Override public void resetMetricsBackoff(UUID mappingId, UUID leaseToken) { }

        @Override
        public Outcome write(Slice slice, Instant runDeadline, UUID leaseToken) {
            slices.add(slice);
            if (failFor.containsKey(slice.hostId())) throw failFor.get(slice.hostId());
            return new Outcome(slice.snapshots().size(), 0, 0, 0, 0, 0, 0, 0);
        }
    }

    @TestConfiguration
    static class FakeProviderConfig {
        @Bean
        FakeProvider fakeMonitoringProvider() { return new FakeProvider(); }

        @Bean
        @Primary
        RecordingWriter recordingWriter() { return new RecordingWriter(); }

        @Bean
        @Primary
        RecordingCycleStore recordingCycleStore() { return new RecordingCycleStore(); }
    }

    /**
     * The lease SQL does not run on H2 (SyncCyclePostgresTest covers it): runs are created and ended with JPA instead,
     * and the lease can be made busy or lost.
     */
    static class RecordingCycleStore extends SyncCycleStore {
        @Autowired ProviderSyncRunRepository runs;
        @Autowired ProviderConnectionRepository connections;
        final List<UUID> finished = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile String manualKind = "FULL";
        volatile boolean leaseTaken;
        volatile boolean renewFails;

        RecordingCycleStore() { super(null, null); }

        @Override
        public java.util.Optional<SyncCycleStore.Cycle> startManualRun(UUID connectionId) {
            if (leaseTaken) return java.util.Optional.empty();
            ProviderConnection connection = connections.findByIdNative(connectionId).orElseThrow();
            String previous = TenantContext.getCurrentTenant();
            TenantContext.setCurrentTenant(connection.getTenantId());
            try {
                UUID token = UUID.randomUUID();
                ProviderSyncRun run = new ProviderSyncRun();
                run.setProviderConnection(connection);
                run.setStartedAt(Instant.now());
                run.setStatus("RUNNING");
                run.setObjectsFetched(0);
                run.setObjectsCreated(0);
                run.setObjectsUpdated(0);
                run.setObjectsFailed(0);
                run.setLeaseToken(token);
                run.setRunKind(manualKind);
                run = runs.save(run);
                return java.util.Optional.of(new SyncCycleStore.Cycle(Instant.now().truncatedTo(ChronoUnit.MINUTES), run.getId(), token, manualKind));
            } finally {
                TenantContext.setCurrentTenant(previous);
            }
        }

        /** The scheduled path: busy means skipped, otherwise a run as Sync Now would start one. */
        @Override
        public java.util.Optional<SyncCycleStore.Cycle> startCycle(UUID connectionId, java.util.function.BooleanSupplier busy) {
            return busy.getAsBoolean() ? java.util.Optional.empty() : startManualRun(connectionId);
        }

        @Override public boolean renewLease(UUID connectionId, UUID token) { return !renewFails; }

        /** H2 cannot lock FOR NO KEY UPDATE (SyncCyclePostgresTest covers the real lock): the lease is lost at writing when set. */
        volatile boolean lostBeforeWriting;
        volatile Boolean lastHostsSynced; // false: hosts_synced_at stays, so the next minute is FULL again

        @Override public boolean holdLease(UUID connectionId, UUID token) { return !lostBeforeWriting; }

        @Override
        public boolean finishCycle(UUID connectionId, SyncCycleStore.Cycle cycle, ProviderSyncRun end, boolean succeeded, boolean hostsSynced) {
            end.setCompletedAt(Instant.now());
            runs.save(end);
            connections.recordSyncResult(connectionId, end.getCompletedAt(), succeeded, end.getErrorMessage());
            finished.add(cycle.runId());
            lastHostsSynced = hostsSynced;
            return true;
        }
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;
    @Autowired FakeProvider provider;
    @Autowired RecordingWriter writer;
    @Autowired RecordingCycleStore cycleStore;
    @Autowired MonitoringSyncService syncService;
    @Autowired ProviderConnectionRepository connectionRepository;
    @Autowired com.mspportal.integrationcore.credential.ProviderCredentialManager credentialManager;
    @Autowired ProviderResourceMappingService mappingService;
    @Autowired ProviderRawDataRepository rawDataRepository;
    @Autowired ProviderResourceMappingRepository mappingRepository;
    @Autowired SiteRepository siteRepository;
    @Autowired DeviceRepository deviceRepository;
    @Autowired DeviceMetricRepository metricRepository;
    @Autowired AlertRepository alertRepository;
    @Autowired PlatformTransactionManager txm;
    @Autowired ProviderSyncRunRepository syncRunRepository;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired ProviderErrorRepository errorRepository;
    @Autowired ProviderSyncHistoryCleanupService syncHistoryCleanup;
    @Autowired ProviderRawDataCleanupService rawDataCleanup;
    @Autowired DeviceMetricCleanupService metricCleanup;
    @Autowired PlanRepository planRepository;
    @Autowired TenantSubscriptionRepository subscriptionRepository;

    private String tenant;
    private UUID connectionId;
    private UUID siteId;
    private UUID deviceId;

    private <T> T asTenant(Supplier<T> action) {
        TenantContext.setCurrentTenant(tenant);
        try {
            return new TransactionTemplate(txm).execute(s -> action.get());
        } finally {
            TenantContext.clear();
        }
    }

    private static DiscoveredResource host(String id, String name, String status, String ip) {
        return DiscoveredResource.builder().externalId(id).name(name).type("SERVER")
                .rawProperties(Map.of("status", status, "ipAddress", ip, "source", Map.of("hostid", id, "name", name)))
                .build();
    }

    private static NormalizedAlert problem(String eventId, String status) {
        return NormalizedAlert.builder().externalId(eventId).title("Problem " + eventId).description("Zabbix event ID: " + eventId)
                .severity("CRITICAL").status(status).occurredAt(Instant.now()).source("FAKE").build();
    }

    @BeforeEach
    void setUp() {
        tenant = "sync-test-" + UUID.randomUUID();
        provider.hosts.clear();
        provider.metrics.clear();
        provider.alerts.clear();
        provider.history.clear();
        writer.slices.clear();
        writer.failFor.clear();
        provider.failHosts = false;
        provider.slowHosts = false;
        provider.slowAlerts = false;
        provider.slowMetrics = false;
        provider.slowHistory = false;
        provider.hanging.clear();
        provider.failUnexpectedly = false;
        provider.hostFailure = provider.alertFailure = provider.metricFailure = null;
        provider.duringHosts = null;
        provider.healthy = true;
        provider.healthCalls.set(0);
        cycleStore.manualKind = "FULL";
        cycleStore.leaseTaken = false;
        cycleStore.renewFails = false;
        cycleStore.lostBeforeWriting = false;
        provider.failMetrics = false;
        provider.capabilities.clear();
        provider.capabilities.addAll(Set.of(ProviderCapability.DEVICE_METRICS, ProviderCapability.DEVICE_ALERTS));
        provider.failAlerts = false;
        provider.malformed = null;
        provider.emptyAfterTheDeadline = false;
        provider.scopeUnreadable = provider.scopeUnreadableAfterTheDeadline = false;
        cycleStore.lastHostsSynced = null;
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1"));
        provider.metrics.put("h1", List.of(NormalizedMetric.builder().metricName("CPU").value(12.5).unit("%").timestamp(Instant.now()).source("FAKE").build()));
        provider.alerts.put("h1", List.of(problem("e1", "OPEN")));

        connectionId = asTenant(() -> {
            ProviderConnection c = new ProviderConnection();
            c.setProviderType(ProviderType.MONITORING);
            c.setProviderName("FAKE");
            c.setStatus(ProviderStatus.CONNECTED);
            c.setEnabled(true);
            return connectionRepository.save(c).getId();
        });
        siteId = asTenant(() -> {
            Site site = new Site();
            site.setName("Lab");
            site.setStatus(SiteStatus.ACTIVE);
            return siteRepository.save(site).getId();
        });
        deviceId = asTenant(() -> {
            Device d = new Device();
            d.setSiteId(siteId);
            d.setHostname("old-name");
            d.setDeviceType(DeviceType.SERVER);
            d.setStatus(DeviceStatus.UNKNOWN);
            return deviceRepository.saveAndFlush(d).getId();
        });
        TenantContext.setCurrentTenant(tenant);
        try {
            mappingService.upsert(connectionId, ProviderResourceType.DEVICE, "h1", null, deviceId);
        } finally {
            TenantContext.clear();
        }
    }

    private List<Alert> alerts() { return asTenant(() -> alertRepository.findByDeviceId(deviceId)); }
    private int metricRows() { return asTenant(() -> metricRepository.findByDeviceIdAndCollectedAtAfterOrderByCollectedAtAsc(deviceId, Instant.EPOCH).size()); }
    private long rawRows() { return asTenant(() -> rawDataRepository.findByProviderConnectionId(connectionId, PageRequest.of(0, 10)).getTotalElements()); }
    private ProviderConnection connection() { return asTenant(() -> connectionRepository.findById(connectionId).orElseThrow()); }

    @Test
    void repeatedSyncDoesNotDuplicate() {
        ProviderSyncRun first = syncService.syncConnection(connectionId);
        ProviderSyncRun second = syncService.syncConnection(connectionId);

        assertEquals("COMPLETED", first.getStatus());
        assertEquals("COMPLETED", second.getStatus());
        assertEquals(1, alerts().size(), "one alert per problem");
        assertEquals(1, rawRows(), "unchanged host payload keeps one raw row");
        Device device = asTenant(() -> deviceRepository.findById(deviceId).orElseThrow());
        assertEquals("web-01", device.getHostname());
        assertEquals("10.0.0.1", device.getIpAddress());
        assertEquals(DeviceStatus.ONLINE, device.getStatus());
        assertNotNull(device.getLastSeenAt());
        assertNotNull(connection().getLastSuccessfulSyncAt());
    }

    @Test
    void hostReturningToAnEarlierStateKeepsSyncing() {
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        provider.hosts.clear();
        provider.hosts.add(host("h1", "web-01-renamed", "OFFLINE", "10.0.0.1"));
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        provider.hosts.clear();
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1")); // same payload as the first sync

        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        assertEquals(2, rawRows(), "the first payload's row is reused, not inserted again");
        Device device = asTenant(() -> deviceRepository.findById(deviceId).orElseThrow());
        assertEquals("web-01", device.getHostname());
        assertEquals(DeviceStatus.ONLINE, device.getStatus());
    }

    @Test
    void providerAcknowledgementAndDisabledHostAreMirrored() {
        provider.hosts.clear();
        provider.hosts.add(DiscoveredResource.builder().externalId("h1").name("web-01").type("SERVER")
                .rawProperties(Map.of("status", "UNKNOWN", "monitored", false)).build());
        provider.alerts.put("h1", List.of(NormalizedAlert.builder().externalId("e1").title("Problem e1")
                .severity("WARNING").status("OPEN").acknowledged(true).source("FAKE").build()));

        syncService.syncConnection(connectionId);

        Device device = asTenant(() -> deviceRepository.findById(deviceId).orElseThrow());
        assertFalse(device.isMonitoringEnabled());
        assertEquals(AlertStatus.ACKNOWLEDGED, alerts().get(0).getStatus());
    }

    /** HOST-05: an answer that is not a list fails the step; it never reads as "the host is gone" or "the problem is over". */
    @Test
    void aMalformedHostOrProblemListChangesNoDeviceAndResolvesNoAlert() {
        syncService.syncConnection(connectionId);
        assertEquals(com.mspportal.integrationcore.enums.MappingSyncStatus.SYNCED, deviceMapping().getSyncStatus());
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus());

        provider.malformed = "problem.get";
        assertEquals("PARTIAL", syncService.syncConnection(connectionId).getStatus());
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus(), "not resolved");

        provider.malformed = "host.get";
        assertEquals("FAILED", syncService.syncConnection(connectionId).getStatus());
        assertEquals(com.mspportal.integrationcore.enums.MappingSyncStatus.SYNCED, deviceMapping().getSyncStatus(), "not STALE");
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus());
        assertTrue(connection().getLastError().contains("instead of a list"), connection().getLastError());
    }

    /** A second monitored host on the same connection, with its own device and mapping. */
    private UUID secondDevice(String hostId) {
        UUID id = asTenant(() -> {
            Device d = new Device();
            d.setSiteId(siteId);
            d.setHostname("db-01");
            d.setDeviceType(DeviceType.SERVER);
            d.setStatus(DeviceStatus.UNKNOWN);
            return deviceRepository.saveAndFlush(d).getId();
        });
        TenantContext.setCurrentTenant(tenant);
        try {
            mappingService.upsert(connectionId, ProviderResourceType.DEVICE, hostId, null, id);
        } finally {
            TenantContext.clear();
        }
        return id;
    }

    private AlertStatus alertOf(UUID device) {
        return asTenant(() -> alertRepository.findByDeviceId(device)).get(0).getStatus();
    }

    /**
     * Lỗi 1: only problems of the hosts asked in this run may be found over. A host missing from host.get (deleted, out of
     * scope, or no longer readable) keeps its open alerts: the portal has no evidence that its problem ended.
     */
    @Test
    void aHostNoLongerListedKeepsItsOpenAlertsInFullAndFastRuns() {
        UUID db = secondDevice("h2");
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        provider.alerts.put("h2", List.of(problem("e2", "OPEN")));
        syncService.syncConnection(connectionId);
        assertEquals(AlertStatus.OPEN, alertOf(deviceId));
        assertEquals(AlertStatus.OPEN, alertOf(db));

        provider.hosts.removeIf(h -> h.getExternalId().equals("h2")); // h2 is gone from host.get, so nobody asks for its problems
        provider.alerts.remove("h2");
        syncService.syncConnection(connectionId); // FULL
        assertEquals(AlertStatus.OPEN, alertOf(db), "FULL run: not resolved, h2 was not asked");
        cycleStore.manualKind = "FAST";
        syncService.syncConnection(connectionId);
        assertEquals(AlertStatus.OPEN, alertOf(db), "FAST run: not resolved, h2 was not asked");

        provider.alerts.remove("h1"); // a host that is asked still has its ended problems resolved
        syncService.syncConnection(connectionId);
        assertEquals(AlertStatus.RESOLVED, alertOf(deviceId));
        assertEquals(AlertStatus.OPEN, alertOf(db));

        cycleStore.manualKind = "FULL"; // h2 comes back without its problem: now there is evidence, so it is resolved
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        syncService.syncConnection(connectionId);
        assertEquals(AlertStatus.RESOLVED, alertOf(db));
    }

    /**
     * Phương án 1: an open alert of a host the last host step did not find stays OPEN (no evidence either way), but it is
     * marked hostMissing and left out of the open-alert counts of the dashboard and the site, which it would otherwise
     * inflate with something nobody can confirm any more. Its device still counts it, next to the device's own STALE.
     */
    @Test
    void anOpenAlertOfAMissingHostIsMarkedAndLeftOutOfTheOpenCounts() throws Exception {
        UUID db = secondDevice("h2");
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        provider.alerts.put("h2", List.of(problem("e2", "OPEN")));
        syncService.syncConnection(connectionId);
        provider.hosts.removeIf(h -> h.getExternalId().equals("h2"));
        provider.alerts.remove("h2");
        syncService.syncConnection(connectionId);
        UUID e2 = asTenant(() -> alertRepository.findByDeviceId(db)).get(0).getId();
        String token = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);

        mockMvc.perform(get("/api/v1/monitoring/summary").header("Authorization", token))
                .andExpect(jsonPath("$.openAlerts").value(1))       // e1 of h1 only
                .andExpect(jsonPath("$.criticalAlerts").value(1))
                .andExpect(jsonPath("$.unverifiedAlerts").value(1)); // e2
        mockMvc.perform(get("/api/v1/monitoring/sites/" + siteId).header("Authorization", token))
                .andExpect(jsonPath("$.activeAlertCount").value(1));
        mockMvc.perform(get("/api/v1/monitoring/alerts").header("Authorization", token))
                .andExpect(jsonPath("$[?(@.deviceId == '" + db + "')].hostMissing").value(true))
                .andExpect(jsonPath("$[?(@.deviceId == '" + deviceId + "')].hostMissing").value(false))
                .andExpect(jsonPath("$[?(@.deviceId == '" + db + "')].status").value("OPEN"));
        mockMvc.perform(get("/api/v1/monitoring/alerts/" + e2).header("Authorization", token))
                .andExpect(jsonPath("$.hostMissing").value(true));

        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2")); // h2 is back, its problem still on
        provider.alerts.put("h2", List.of(problem("e2", "OPEN")));
        syncService.syncConnection(connectionId);
        mockMvc.perform(get("/api/v1/monitoring/summary").header("Authorization", token))
                .andExpect(jsonPath("$.openAlerts").value(2))
                .andExpect(jsonPath("$.unverifiedAlerts").value(0));
    }

    // ── Lỗi 2: host.get answers [] while the connection has devices ──
    // Read as "every host is gone", it made every device STALE and still ended the run COMPLETED. Zabbix answers the same
    // to an API account that lost access to the host groups, so it is a failed host step: devices and alerts stay as they
    // are, the data says why, and the next minute is a FULL run again.

    private ProviderResourceMapping mappingOf(String hostId) {
        return asTenant(() -> mappingRepository.findByProviderConnectionIdAndResourceTypeAndExternalResourceId(
                connectionId, ProviderResourceType.DEVICE, hostId).orElseThrow());
    }

    @Test
    void noHostsWhileDevicesAreLinkedFailsTheRunAndChangesNothing() {
        secondDevice("h2");
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        provider.alerts.put("h2", List.of(problem("e2", "OPEN")));
        syncService.syncConnection(connectionId);
        Instant lastGood = connection().getLastSuccessfulSyncAt();
        provider.hosts.clear();

        for (int attempt = 1; attempt <= 2; attempt++) { // failing again and again moves nothing either
            int calls = provider.calls.get();
            ProviderSyncRun run = syncService.syncConnection(connectionId);

            assertEquals("FAILED", run.getStatus(), "attempt " + attempt);
            assertTrue(connection().getLastError().contains("no hosts while 2 devices"), connection().getLastError());
            assertEquals(lastGood, connection().getLastSuccessfulSyncAt(), "attempt " + attempt);
            assertEquals(Boolean.FALSE, cycleStore.lastHostsSynced, "the next minute is a FULL run again");
            assertEquals(calls + 1, provider.calls.get(), "only host.get: no alert or metric step");
            for (String hostId : List.of("h1", "h2")) {
                ProviderResourceMapping m = mappingOf(hostId);
                assertEquals(com.mspportal.integrationcore.enums.MappingSyncStatus.SYNCED, m.getSyncStatus(), hostId + " not STALE");
                assertEquals(DataStatus.SYNC_FAILED, m.getDataStatus(), hostId);
                assertTrue(m.getDataDetail().contains("no hosts"), m.getDataDetail());
            }
            assertTrue(alerts().stream().allMatch(a -> a.getStatus() == AlertStatus.OPEN), "no alert closed");
        }

        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1")); // access is back
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        assertEquals(Boolean.TRUE, cycleStore.lastHostsSynced);
        assertNotEquals(DataStatus.SYNC_FAILED, mappingOf("h2").getDataStatus());
    }

    @Test
    void noHostsOnAConnectionWithoutDevicesIsAnOrdinaryEmptyResult() {
        asTenant(() -> {
            deviceRepository.deleteById(deviceId); // the only linked device is gone; its mapping stays behind
            return null;
        });
        provider.hosts.clear();

        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        assertEquals(Boolean.TRUE, cycleStore.lastHostsSynced);
    }

    /**
     * Only devices still in sync count: when every linked device is already STALE, [] loses nothing and is an ordinary
     * result. The STALE mappings, their devices and alerts stay. (Losing access to every host at once after they went
     * STALE looks the same; that limit is lỗi 3's to narrow.)
     */
    @Test
    void noHostsWhenEveryLinkedDeviceIsAlreadyStaleIsAnOrdinaryEmptyResult() {
        provider.hosts.add(host("x9", "not-imported", "ONLINE", "10.0.0.9")); // in scope, never imported
        syncService.syncConnection(connectionId);
        provider.hosts.removeIf(h -> h.getExternalId().equals("h1")); // h1 goes while x9 keeps the answer non-empty
        syncService.syncConnection(connectionId);
        assertEquals(com.mspportal.integrationcore.enums.MappingSyncStatus.STALE, deviceMapping().getSyncStatus());

        provider.hosts.clear();
        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("COMPLETED", run.getStatus());
        assertEquals(Boolean.TRUE, cycleStore.lastHostsSynced);
        assertEquals(com.mspportal.integrationcore.enums.MappingSyncStatus.STALE, deviceMapping().getSyncStatus(), "kept, not removed");
        assertTrue(asTenant(() -> deviceRepository.findById(deviceId)).isPresent());
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus());
    }

    /**
     * Lỗi 4: every linked host leaves host.get at once. The run ends early (no device left to sync), which must not differ
     * from one host leaving: the alerts stay OPEN, marked missing and out of the open counts, through FULL, FAST and []
     * runs; when the hosts come back, their alerts are reconciled with the provider again.
     */
    @Test
    void everyHostGoneKeepsTheirAlertsOpenAndUncountedUntilTheyComeBack() throws Exception {
        UUID db = secondDevice("h2");
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        provider.hosts.add(host("x9", "not-imported", "ONLINE", "10.0.0.9")); // keeps host.get non-empty below
        provider.alerts.put("h2", List.of(problem("e2", "OPEN")));
        syncService.syncConnection(connectionId);
        String token = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        mockMvc.perform(get("/api/v1/monitoring/summary").header("Authorization", token))
                .andExpect(jsonPath("$.openAlerts").value(2))
                .andExpect(jsonPath("$.unverifiedAlerts").value(0));

        provider.hosts.removeIf(h -> !h.getExternalId().equals("x9")); // h1 and h2 both go
        provider.alerts.clear();
        ProviderSyncRun full = syncService.syncConnection(connectionId);

        assertEquals("COMPLETED", full.getStatus());
        assertEquals(MappingSyncStatus.STALE, mappingOf("h1").getSyncStatus());
        assertEquals(MappingSyncStatus.STALE, mappingOf("h2").getSyncStatus());
        assertEquals(AlertStatus.OPEN, alertOf(deviceId), "nothing proves e1 ended");
        assertEquals(AlertStatus.OPEN, alertOf(db), "nothing proves e2 ended");
        mockMvc.perform(get("/api/v1/monitoring/summary").header("Authorization", token))
                .andExpect(jsonPath("$.openAlerts").value(0))
                .andExpect(jsonPath("$.criticalAlerts").value(0))
                .andExpect(jsonPath("$.unverifiedAlerts").value(2));
        mockMvc.perform(get("/api/v1/monitoring/alerts").header("Authorization", token))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].hostMissing").value(true))
                .andExpect(jsonPath("$[1].hostMissing").value(true));
        mockMvc.perform(get("/api/v1/monitoring/sites/" + siteId).header("Authorization", token))
                .andExpect(jsonPath("$.activeAlertCount").value(0));

        cycleStore.manualKind = "FAST"; // asks nothing about STALE hosts
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        cycleStore.manualKind = "FULL";
        provider.hosts.clear(); // [] with every linked device already STALE: an ordinary empty answer
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        assertEquals(AlertStatus.OPEN, alertOf(deviceId));
        assertEquals(AlertStatus.OPEN, alertOf(db));

        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1")); // e1 ended meanwhile
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        provider.alerts.put("h2", List.of(problem("e2", "OPEN")));      // e2 is still on
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());

        assertEquals(MappingSyncStatus.SYNCED, mappingOf("h1").getSyncStatus());
        assertEquals(AlertStatus.RESOLVED, alertOf(deviceId));
        assertEquals(AlertStatus.OPEN, alertOf(db));
        assertEquals(1, asTenant(() -> alertRepository.findByDeviceId(db)).size(), "e2 is the same alert, not a new one");
        mockMvc.perform(get("/api/v1/monitoring/summary").header("Authorization", token))
                .andExpect(jsonPath("$.openAlerts").value(1))
                .andExpect(jsonPath("$.unverifiedAlerts").value(0));
    }

    // ── Lỗi 3: a saved host group the account can no longer read ──
    // Its hosts drop out of host.get as if deleted. It is a failed host step: nothing turns STALE, no alert is asked
    // for (problem.get would come back empty for hosts nobody can see and resolve their alerts), the next minute is FULL.

    @Test
    void anUnreadableHostGroupFailsTheRunAndChangesNothing() {
        syncService.syncConnection(connectionId);
        Instant lastGood = connection().getLastSuccessfulSyncAt();
        provider.scopeUnreadable = true;
        int calls = provider.calls.get();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus());
        assertTrue(connection().getLastError().contains("no longer visible"), connection().getLastError());
        assertEquals(lastGood, connection().getLastSuccessfulSyncAt());
        assertEquals(Boolean.FALSE, cycleStore.lastHostsSynced);
        assertEquals(calls + 1, provider.calls.get(), "only host.get: no alert or metric step");
        assertEquals(com.mspportal.integrationcore.enums.MappingSyncStatus.SYNCED, deviceMapping().getSyncStatus());
        assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus());
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus());
    }

    /** Said just after the host step's deadline: still a failed host step, never the deadline path that asks for alerts. */
    @Test
    void anUnreadableHostGroupReportedAfterTheHostDeadlineStillAsksNoAlerts() {
        syncService.syncConnection(connectionId);
        provider.scopeUnreadableAfterTheDeadline = true;
        int calls = provider.calls.get();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus());
        assertEquals(calls + 1, provider.calls.get(), "alerts and metrics were not asked with the old mappings");
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus());
        assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus());
    }

    /** The empty answer comes just after the host step's deadline: still a failed host step, never the deadline path. */
    @Test
    void noHostsArrivingAfterTheHostDeadlineStillEndsTheRunWithoutAlerts() {
        syncService.syncConnection(connectionId);
        provider.hosts.clear();
        provider.emptyAfterTheDeadline = true;
        int calls = provider.calls.get();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus());
        assertEquals(calls + 1, provider.calls.get(), "alerts and metrics were not asked with the old mappings");
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus());
        assertEquals(com.mspportal.integrationcore.enums.MappingSyncStatus.SYNCED, deviceMapping().getSyncStatus());
        assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus());
    }

    /** The lease is lost just as the empty answer is written down: nothing is written, nothing more runs. */
    @Test
    void noHostsWhenTheLeaseIsLostWritesNothing() {
        syncService.syncConnection(connectionId);
        DataStatus before = deviceMapping().getDataStatus();
        provider.hosts.clear();
        cycleStore.lostBeforeWriting = true;
        int calls = provider.calls.get();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus());
        assertEquals("lease lost", run.getErrorMessage());
        assertEquals(calls + 1, provider.calls.get());
        assertEquals(before, deviceMapping().getDataStatus(), "rolled back");
        assertEquals(com.mspportal.integrationcore.enums.MappingSyncStatus.SYNCED, deviceMapping().getSyncStatus());
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus());
    }

    /** The device page lists the alerts of that device only (it used to get every alert of the tenant). */
    @Test
    void theAlertsOfOneDeviceAreOnlyThatDevicesAlerts() throws Exception {
        UUID db = secondDevice("h2");
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        provider.alerts.put("h2", List.of(problem("e2", "OPEN")));
        syncService.syncConnection(connectionId);
        String token = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);

        mockMvc.perform(get("/api/v1/monitoring/alerts").param("deviceId", db.toString()).header("Authorization", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].deviceId").value(db.toString()))
                .andExpect(jsonPath("$[0].providerObjectId").value("e2"));
        mockMvc.perform(get("/api/v1/monitoring/alerts").header("Authorization", token))
                .andExpect(jsonPath("$.length()").value(2)); // without the parameter: every alert, as before
    }

    @Test
    void problemThatDisappearsIsResolved() {
        syncService.syncConnection(connectionId);
        provider.alerts.clear();
        syncService.syncConnection(connectionId);

        assertEquals(AlertStatus.RESOLVED, alerts().get(0).getStatus());
    }

    private static NormalizedAlert highCpu(boolean acknowledged) {
        return NormalizedAlert.builder().externalId("e7").title("CPU high").severity("CRITICAL")
                .providerSeverity("4").providerSeverityLabel("High").status("OPEN").acknowledged(acknowledged).source("FAKE")
                .raw(Map.of("eventid", "e7", "severity", "4", "acknowledged", acknowledged ? "1" : "0")).build();
    }

    @Test
    void newAlertRecordsWhereItCameFrom() {
        provider.alerts.put("h1", List.of(highCpu(false)));

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        Alert alert = alerts().get(0);
        assertEquals(connectionId, alert.getProviderConnectionId());
        assertEquals("FAKE", alert.getProviderName());
        assertEquals("e7", alert.getProviderObjectId());
        assertEquals(run.getId(), alert.getSyncRunId());
        assertEquals("4", alert.getProviderSeverity());
        assertEquals("High", alert.getProviderSeverityLabel());
        assertEquals("CRITICAL", alert.getSeverity().name(), "portal severity still folds to three levels");
        var raw = asTenant(() -> rawDataRepository.findById(alert.getRawDataReference()).orElseThrow());
        assertEquals("e7", raw.getProviderObjectId());
        assertEquals(ProviderResourceType.ALERT.name(), raw.getResourceType());
    }

    @Test
    void changedPayloadMovesRawReferenceButKeepsOrigin() {
        provider.alerts.put("h1", List.of(highCpu(false)));
        ProviderSyncRun first = syncService.syncConnection(connectionId);
        UUID firstRaw = alerts().get(0).getRawDataReference();

        provider.alerts.put("h1", List.of(highCpu(true)));
        syncService.syncConnection(connectionId);

        Alert alert = alerts().get(0);
        assertEquals(AlertStatus.ACKNOWLEDGED, alert.getStatus());
        assertNotNull(alert.getRawDataReference());
        assertFalse(firstRaw.equals(alert.getRawDataReference()), "points at the newer payload");
        assertEquals(first.getId(), alert.getSyncRunId(), "first detection is kept");
        assertEquals("High", alert.getProviderSeverityLabel());
    }

    private static NormalizedMetric cpu(double value, Instant at) {
        return NormalizedMetric.builder().metricName("CPU").value(value).unit("%").timestamp(at).source("FAKE")
                .raw(List.of(Map.of("itemid", "100", "key_", "system.cpu.util"))).build();
    }

    private long metricSourceRows() {
        return asTenant(() -> rawDataRepository.findByProviderConnectionId(connectionId, PageRequest.of(0, 50)).getContent().stream()
                .filter(r -> MonitoringSyncService.METRIC_RESOURCE.equals(r.getResourceType())).count());
    }

    @Test
    void metricHistoryIsWrittenAsSlicesOfTheRunAndItemsAreStoredOnce() {
        Instant t = Instant.now().minusSeconds(60);
        provider.history.put("h1", List.of(new MetricSnapshot(t.truncatedTo(ChronoUnit.MINUTES), t, List.of(cpu(12.5, t)), 1, 7, 7)));
        provider.metrics.put("h1", List.of(cpu(12.5, t)));
        syncService.syncConnection(connectionId);
        provider.metrics.put("h1", List.of(cpu(40.0, Instant.now())));
        writer.slices.clear();
        ProviderSyncRun second = syncService.syncConnection(connectionId);

        // a new device has no cursor: phase 1 refreshes the latest minutes, phase 2 starts the 24 h backfill
        Slice refresh = writer.slices.get(0);
        assertEquals(Kind.REFRESH_ONLY, refresh.kind());
        assertEquals(second.getId(), refresh.runId());
        assertEquals(connectionId, refresh.connectionId());
        assertEquals(deviceId, refresh.deviceId());
        assertEquals(7, refresh.snapshots().get(0).sampleFingerprint());
        assertTrue(writer.slices.stream().skip(1).allMatch(slice -> slice.kind() == Kind.ADVANCE && !slice.phase1()));
        assertEquals(1, second.getBackfillPending());
        assertNotNull(second.getPhase1Ms());
        assertEquals(1, metricSourceRows(), "same items, new values: the source record is not duplicated");
    }

    @Test
    void hostImportedAgainAsANewDeviceStartsItsHistoryOver() {
        Instant caughtUp = Instant.now().truncatedTo(ChronoUnit.MINUTES);
        jdbc.update("UPDATE provider_resource_mappings SET metrics_synced_until = ? WHERE provider_connection_id = ?",
                java.sql.Timestamp.from(caughtUp), connectionId);
        TenantContext.setCurrentTenant(tenant);
        try {
            mappingService.upsert(connectionId, ProviderResourceType.DEVICE, "h1", null, deviceId); // same device: kept
        } finally {
            TenantContext.clear();
        }
        assertEquals(caughtUp, cursorOfH1());

        UUID newDevice = asTenant(() -> {
            Device d = new Device();
            d.setSiteId(siteId);
            d.setHostname("web-01");
            d.setDeviceType(DeviceType.SERVER);
            d.setStatus(DeviceStatus.UNKNOWN);
            return deviceRepository.saveAndFlush(d).getId();
        });
        TenantContext.setCurrentTenant(tenant);
        try {
            mappingService.upsert(connectionId, ProviderResourceType.DEVICE, "h1", null, newDevice);
        } finally {
            TenantContext.clear();
        }
        assertNull(cursorOfH1(), "the old device's cursor does not carry over");

        syncService.syncConnection(connectionId);
        assertTrue(writer.slices.stream().anyMatch(s -> s.deviceId().equals(newDevice) && s.kind() == Kind.ADVANCE
                && s.from().isBefore(caughtUp.minus(23, ChronoUnit.HOURS))), "the new device gets the 24 h backfill");
    }

    private Instant cursorOfH1() {
        java.sql.Timestamp t = jdbc.queryForObject("SELECT metrics_synced_until FROM provider_resource_mappings "
                + "WHERE provider_connection_id = ? AND external_resource_id = 'h1'", java.sql.Timestamp.class, connectionId);
        return t != null ? t.toInstant() : null;
    }

    /** §8: the host step stops at its deadline (S + 0.25 C); alerts and metrics still run with the mappings there are. */
    @Test
    void hostStepCutAtItsDeadlineLetsAlertsAndMetricsRun() {
        syncService.syncConnection(connectionId); // h1 is known and monitored
        provider.slowHosts = true;
        writer.slices.clear();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("PARTIAL", run.getStatus(), "the host step is an error");
        assertTrue(asTenant(() -> errorRepository.findBySyncRunId(run.getId())).stream()
                .anyMatch(e -> "HOSTS".equals(e.getErrorType()) && e.getErrorMessage().contains("deadline")));
        assertTrue(writer.slices.stream().anyMatch(s -> s.hostId().equals("h1")), "metric history still ran for h1");
    }

    /** §8: alerts cut by the phase deadline are deferred, not an error; the next run reads them all again. */
    @Test
    void alertsCutByTheDeadlineAreDeferredNotFailed() {
        provider.slowAlerts = true;

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("COMPLETED", run.getStatus());
        assertTrue(asTenant(() -> errorRepository.findBySyncRunId(run.getId())).stream()
                .anyMatch(e -> "ALERTS".equals(e.getErrorType()) && "deferred: phase deadline".equals(e.getErrorMessage())));
        assertEquals(0, run.getObjectsFailed());
    }

    /** §7: a device backing off is not counted as failed; its data status says until when. */
    @Test
    void deviceBackingOffIsCountedNowhereAndSaysWhy() {
        jdbc.update("UPDATE provider_resource_mappings SET metrics_retry_after = ?, metrics_retry_minutes = 10 WHERE provider_connection_id = ?",
                java.sql.Timestamp.from(Instant.now().plusSeconds(600)), connectionId);

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals(0, run.getDevicesFailed());
        assertEquals(0, run.getDevicesDeferred());
        assertTrue(writer.slices.isEmpty(), "skipped in both phases");
        assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus());
        assertTrue(deviceMapping().getDataDetail().contains("retrying after"), deviceMapping().getDataDetail());
    }

    @Test
    void everyRunEndsThroughTheCycleStore() {
        cycleStore.finished.clear();
        ProviderSyncRun ok = syncService.syncConnection(connectionId);
        provider.failHosts = true;
        ProviderSyncRun failed = syncService.syncConnection(connectionId);

        assertEquals(List.of(ok.getId(), failed.getId()), cycleStore.finished, "§9's end of run, failed runs too");
    }

    /** §9: a FAST run has no host step; it uses the mappings there are. Updated counts hosts refreshed, so 0 (§8). */
    @Test
    void fastRunSkipsTheHostStepAndUsesTheMappings() {
        syncService.syncConnection(connectionId); // FULL: h1 known and monitored
        cycleStore.manualKind = "FAST";
        int hostCalls = provider.hostCalls.get();
        writer.slices.clear();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("COMPLETED", run.getStatus());
        assertEquals(hostCalls, provider.hostCalls.get(), "no host.get");
        assertEquals(0, run.getObjectsUpdated());
        assertTrue(writer.slices.stream().anyMatch(s -> s.hostId().equals("h1")));
    }

    @Test
    void fastRunLeavesOutDevicesThatWereDeleted() {
        syncService.syncConnection(connectionId);
        cycleStore.manualKind = "FAST";
        jdbc.update("DELETE FROM alerts WHERE device_id = ?", deviceId);
        jdbc.update("DELETE FROM devices WHERE id = ?", deviceId); // the mapping stays, as after deleting a device
        writer.slices.clear();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("COMPLETED", run.getStatus(), "no alert or slice for a device that is gone");
        assertTrue(writer.slices.isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM alerts WHERE device_id = ?", Integer.class, deviceId));
    }

    /** §9: a lease that cannot be renewed stops the run at once; it ends FAILED ("lease lost"). */
    @Test
    void aLostLeaseStopsTheRunAsFailed() {
        cycleStore.renewFails = true;

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus());
        assertEquals("lease lost", run.getErrorMessage());
        assertTrue(alerts().isEmpty(), "stopped after the host step: nothing more was written");
        assertTrue(writer.slices.isEmpty());
    }

    /** An error outside the guarded steps still ends the run (§9), so it does not hold the lease until it expires. */
    @Test
    void anUnexpectedErrorEndsTheRunAsFailed() {
        provider.failUnexpectedly = true;
        cycleStore.finished.clear();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus());
        assertEquals("Sync failed: unexpected failure", run.getErrorMessage());
        assertEquals(List.of(run.getId()), cycleStore.finished, "ended through the cycle store, lease released");
    }

    /** §9: by default Sync History shows only slow, failed, partial, abandoned, deferred or anomalous runs. */
    @Test
    void syncHistoryShowsOnlyNotableRunsByDefault() throws Exception {
        UUID plain = syncService.syncConnection(connectionId).getId();
        provider.failHosts = true;
        UUID failed = syncService.syncConnection(connectionId).getId();
        provider.failHosts = false;
        UUID slow = syncService.syncConnection(connectionId).getId();
        jdbc.update("UPDATE provider_sync_runs SET phase1_ms = phase1_budget_ms + 1 WHERE id = ?", slow);
        UUID deferredStep = syncService.syncConnection(connectionId).getId();
        asTenant(() -> {
            com.mspportal.integrationcore.entity.ProviderError deferred = new com.mspportal.integrationcore.entity.ProviderError();
            deferred.setSyncRunId(deferredStep);
            deferred.setProviderConnectionId(connectionId);
            deferred.setErrorType("ALERTS");
            deferred.setErrorMessage("deferred: phase deadline");
            deferred.setOccurredAt(Instant.now());
            return errorRepository.save(deferred);
        });
        UUID anomalous = syncService.syncConnection(connectionId).getId();
        jdbc.update("UPDATE provider_sync_runs SET anomalies = 1 WHERE id = ?", anomalous);
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        String url = "/api/v1/monitoring/connections/" + connectionId + "/sync-runs";

        String shown = mockMvc.perform(get(url).header("Authorization", admin)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertTrue(shown.contains(failed.toString()) && shown.contains(slow.toString())
                && shown.contains(deferredStep.toString()) && shown.contains(anomalous.toString()), shown);
        assertFalse(shown.contains(plain.toString()), "a plain completed run is hidden by default");
        mockMvc.perform(get(url + "?all=true").header("Authorization", admin)).andExpect(jsonPath("$.length()").value(5));
    }

    @Test
    void syncNowAnswers409WhileAnotherRunHoldsTheLease() throws Exception {
        cycleStore.leaseTaken = true;
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);

        mockMvc.perform(post("/api/v1/monitoring/connections/" + connectionId + "/sync").header("Authorization", admin))
                .andExpect(status().isConflict());
    }

    @Test
    void historyFailureFailsTheDeviceAndMakesTheRunPartial() {
        writer.failFor.put("h1", new MetricSliceWriter.SliceFailedException(Failure.OWNERSHIP_LOST, null, "mapping gone", null, false, 0, 0));

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("PARTIAL", run.getStatus());
        assertEquals(1, run.getDevicesFailed());
        assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus());
        assertTrue(deviceMapping().getDataDetail().contains("mapping gone"));
        assertTrue(asTenant(() -> errorRepository.findAll()).stream()
                .anyMatch(e -> run.getId().equals(e.getSyncRunId()) && "METRICS".equals(e.getErrorType())));
    }

    private static NormalizedMetric metric(String name, String status, Instant at) {
        return NormalizedMetric.builder().metricName(name).value(10.0).unit("%").timestamp(at).source("FAKE").status(status).build();
    }

    private ProviderResourceMapping deviceMapping() {
        return asTenant(() -> mappingRepository.findByProviderConnectionIdAndResourceType(connectionId, ProviderResourceType.DEVICE).get(0));
    }

    @Test
    void dataStatusSaysWhyMetricsAreThereOrNot() {
        Instant now = Instant.now();
        provider.metrics.put("h1", List.of(metric("CPU", null, now), metric("Memory", null, now), metric("Disk", null, now)));
        syncService.syncConnection(connectionId);
        assertEquals(DataStatus.OK, deviceMapping().getDataStatus());
        assertNotNull(deviceMapping().getDataCheckedAt());

        provider.metrics.put("h1", List.of(metric("CPU", null, now), metric("Memory", "STALE", now.minusSeconds(1500))));
        syncService.syncConnection(connectionId);
        assertEquals(DataStatus.PARTIAL, deviceMapping().getDataStatus());
        assertEquals("Missing: Disk; Stale: Memory (25 min)", deviceMapping().getDataDetail());

        provider.metrics.put("h1", List.of(metric("CPU", "STALE", now.minusSeconds(1500))));
        syncService.syncConnection(connectionId);
        assertEquals(DataStatus.STALE, deviceMapping().getDataStatus());

        provider.metrics.clear();
        syncService.syncConnection(connectionId);
        assertEquals(DataStatus.NO_DATA, deviceMapping().getDataStatus());
    }

    @Test
    void failuresAndUnsupportedMetricsAreToldApartFromMissingData() {
        provider.failMetrics = true;
        assertEquals("PARTIAL", syncService.syncConnection(connectionId).getStatus());
        assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus());
        assertEquals("Metric sync failed: item.get timed out", deviceMapping().getDataDetail());

        provider.failMetrics = false;
        provider.capabilities.remove(ProviderCapability.DEVICE_METRICS);
        int callsBefore = provider.calls.get();
        syncService.syncConnection(connectionId);
        assertEquals(DataStatus.UNSUPPORTED, deviceMapping().getDataStatus());
        assertEquals(callsBefore + 2, provider.calls.get(), "hosts and alerts are fetched, metrics are not even asked for");

        provider.failHosts = true;
        assertEquals("FAILED", syncService.syncConnection(connectionId).getStatus());
        assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus());
    }

    @Test
    void disabledOrVanishedHostsSayWhy() {
        provider.hosts.clear();
        provider.hosts.add(DiscoveredResource.builder().externalId("h1").name("web-01").type("SERVER")
                .rawProperties(Map.of("status", "UNKNOWN", "monitored", false)).build());
        syncService.syncConnection(connectionId);
        assertEquals(DataStatus.NOT_MONITORED, deviceMapping().getDataStatus());

        secondDevice("h2");
        provider.hosts.clear();
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2")); // another host is still listed: h1 alone is gone
        syncService.syncConnection(connectionId);
        assertEquals(DataStatus.NO_DATA, deviceMapping().getDataStatus());
        assertEquals("Not found by the last sync (deleted, out of scope, or no longer readable)", deviceMapping().getDataDetail());
    }

    @Test
    void unreachableProviderFailsTheRunButKeepsData() {
        syncService.syncConnection(connectionId);
        Instant lastGood = connection().getLastSuccessfulSyncAt();
        provider.failHosts = true;

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus());
        ProviderConnection c = connection();
        assertEquals(lastGood, c.getLastSuccessfulSyncAt());
        assertNotNull(c.getLastError());
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus(), "old data stays as it was");
    }

    @Test
    void failingAlertStepMakesARunPartial() {
        provider.failAlerts = true;

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("PARTIAL", run.getStatus());
        assertFalse(writer.slices.isEmpty(), "metric history still ran");
        assertEquals(0, alerts().size());
    }

    @Test
    void readingTheDashboardNeverCallsTheProvider() throws Exception {
        syncService.syncConnection(connectionId);
        provider.calls.set(0);
        String token = jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        String since = Instant.now().minus(1, ChronoUnit.HOURS).toString();

        // N-02: everything the React pages read comes from the database the sync keeps current
        for (String path : List.of("/api/v1/monitoring/summary", "/api/v1/monitoring/sites", "/api/v1/monitoring/sites/" + siteId,
                "/api/v1/monitoring/devices", "/api/v1/monitoring/devices/" + deviceId, "/api/v1/monitoring/devices/" + deviceId + "/metrics",
                "/api/v1/monitoring/devices/" + deviceId + "/metrics?since=" + since, "/api/v1/monitoring/devices/" + deviceId + "/metrics/latest",
                "/api/v1/monitoring/alerts", "/api/v1/monitoring/alerts?deviceId=" + deviceId, "/api/v1/monitoring/alerts/" + alerts().get(0).getId())) {
            mockMvc.perform(get(path).header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        }

        assertEquals(0, provider.calls.get());
    }

    @Test
    void importTakesHostDataFromTheProviderNotTheBrowser() throws Exception {
        provider.hosts.add(host("h2", "real-h2", "OFFLINE", "10.0.0.2"));
        String token = jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        Map<String, Object> request = Map.of(
                "providerConnectionId", connectionId,
                "siteId", siteId,
                "resources", List.of(
                        Map.of("externalId", "h2", "name", "forged", "rawProperties", Map.of("status", "ONLINE", "ipAddress", "6.6.6.6")),
                        Map.of("externalId", "missing", "name", "ghost")));

        mockMvc.perform(post("/api/v1/monitoring/devices/import").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newlyCreated").value(1))
                .andExpect(jsonPath("$.failed").value(1));

        Device imported = asTenant(() -> deviceRepository.findBySiteId(siteId).stream()
                .filter(d -> !d.getId().equals(deviceId)).findFirst().orElseThrow());
        assertEquals("real-h2", imported.getHostname());
        assertEquals("10.0.0.2", imported.getIpAddress());
        assertEquals(DeviceStatus.OFFLINE, imported.getStatus());
        assertNull(asTenant(() -> deviceRepository.findBySiteId(siteId).stream()
                .filter(d -> "forged".equals(d.getHostname())).findFirst().orElse(null)));
    }

    @Test
    void reimportKeepsADeviceTypeSomeoneCorrected() throws Exception {
        asTenant(() -> {
            Device d = deviceRepository.findById(deviceId).orElseThrow();
            d.setDeviceType(DeviceType.SWITCH); // an admin corrected the guess
            return deviceRepository.save(d);
        });
        String token = jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        Map<String, Object> request = Map.of("providerConnectionId", connectionId, "siteId", siteId,
                "resources", List.of(Map.of("externalId", "h1", "name", "web-01")));

        mockMvc.perform(post("/api/v1/monitoring/devices/import").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(request)))
                .andExpect(jsonPath("$.alreadyImported").value(1));
        assertEquals(1, deviceCount(), "P-03: imported again, still one device");

        assertEquals(DeviceType.SWITCH, asTenant(() -> deviceRepository.findById(deviceId).orElseThrow()).getDeviceType());
    }

    @Test
    void syncHistoryListsRunsNewestFirstWithTheirStepErrors() throws Exception {
        syncService.syncConnection(connectionId);
        provider.failHosts = true;
        syncService.syncConnection(connectionId);
        provider.failHosts = false;
        syncService.syncConnection(connectionId);
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        String url = "/api/v1/monitoring/connections/" + connectionId + "/sync-runs";

        mockMvc.perform(get(url + "?all=true").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$[1].status").value("FAILED"))
                .andExpect(jsonPath("$[1].errors[0].step").value("HOSTS"))
                .andExpect(jsonPath("$[1].errors[0].message").value(org.hamcrest.Matchers.containsString("provider unreachable")))
                .andExpect(jsonPath("$[2].errors.length()").value(0));
        mockMvc.perform(get(url + "?all=true&limit=1").header("Authorization", admin))
                .andExpect(jsonPath("$.length()").value(1));

        String customer = "Bearer " + jwt.generateToken("customer@test.com", "ROLE_CUSTOMER_ADMIN", tenant);
        mockMvc.perform(get(url).header("Authorization", customer)).andExpect(status().isForbidden());
        String otherTenantAdmin = "Bearer " + jwt.generateToken("admin@other.com", "ROLE_PLATFORM_ADMIN", "other-" + tenant);
        mockMvc.perform(get(url).header("Authorization", otherTenantAdmin)).andExpect(status().isForbidden());
    }

    @Test
    void cleanupJobsDeleteOldHistoryOfEveryTenant() {
        provider.failHosts = true;
        ProviderSyncRun old = syncService.syncConnection(connectionId);
        provider.failHosts = false;
        ProviderSyncRun recent = syncService.syncConnection(connectionId);
        Instant longAgo = Instant.now().minus(31, ChronoUnit.DAYS);
        asTenant(() -> {
            rawDataRepository.findByProviderConnectionId(connectionId, Pageable.unpaged()).forEach(r -> r.setCollectedAt(longAgo));
            ProviderSyncRun run = syncRunRepository.findById(old.getId()).orElseThrow();
            run.setStartedAt(longAgo);
            DeviceMetric oldSnapshot = new DeviceMetric();
            oldSnapshot.setDeviceId(deviceId);
            oldSnapshot.setCollectedAt(longAgo);
            metricRepository.save(oldSnapshot);
            DeviceMetric fresh = new DeviceMetric();
            fresh.setDeviceId(deviceId);
            fresh.setCollectedAt(Instant.now());
            metricRepository.save(fresh);
            return syncRunRepository.save(run);
        });
        assertEquals(2, metricRows(), "one old snapshot, one fresh");
        assertFalse(asTenant(() -> errorRepository.findBySyncRunId(old.getId()).isEmpty()), "the failed run left an error");
        assertFalse(asTenant(() -> rawDataRepository.findByProviderConnectionId(connectionId, Pageable.unpaged()).isEmpty()), "the sync stored raw data");

        // The scheduler calls these without a tenant, so they must reach rows of every tenant
        assertNull(TenantContext.getCurrentTenant());
        syncHistoryCleanup.cleanupOldRuns();
        rawDataCleanup.cleanupOldData();
        metricCleanup.cleanupOldMetrics();

        assertTrue(asTenant(() -> syncRunRepository.findById(old.getId()).isEmpty()));
        assertTrue(asTenant(() -> errorRepository.findBySyncRunId(old.getId()).isEmpty()));
        assertTrue(asTenant(() -> syncRunRepository.findById(recent.getId()).isPresent()), "recent runs are kept");
        assertTrue(asTenant(() -> rawDataRepository.findByProviderConnectionId(connectionId, Pageable.unpaged()).isEmpty()));
        assertEquals(1, metricRows(), "only the fresh snapshot is kept");
    }

    @Test
    void syncCountsHostsThatStillNeedImport() throws Exception {
        provider.hosts.add(host("h2", "new-01", "ONLINE", "10.0.0.2"));
        assertEquals(1, syncService.syncConnection(connectionId).getHostsNotImported());
        assertEquals(1, deviceCount(), "P-02: a sync never creates a device, h2 waits for Import Devices");

        // h1 vanished from the provider: it is not "new", so it must not hide h2 (fetched - updated would say 0)
        provider.hosts.removeIf(h -> h.getExternalId().equals("h1"));
        assertEquals(1, syncService.syncConnection(connectionId).getHostsNotImported());

        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        mockMvc.perform(get("/api/v1/monitoring/connections/" + connectionId + "/sync-runs?all=true").header("Authorization", admin))
                .andExpect(jsonPath("$[0].hostsNotImported").value(1))
                // the first run met h1 without a history cursor: it starts filling the last 24 h
                .andExpect(jsonPath("$[1].backfillPending").value(1))
                .andExpect(jsonPath("$[1].devicesDeferred").value(0))
                .andExpect(jsonPath("$[1].snapshotsInserted").value(0))
                .andExpect(jsonPath("$[1].maxLagSeconds").isEmpty());
    }

    /** Runs the action as another tenant, as asTenant does for the test's own tenant. */
    private <T> T asTenant(String other, Supplier<T> action) {
        TenantContext.setCurrentTenant(other);
        try {
            return new TransactionTemplate(txm).execute(s -> action.get());
        } finally {
            TenantContext.clear();
        }
    }

    // ── Lỗi 5: one owner per host; a host that just left its tenant stays reserved for it for a week ──

    /** A second tenant with its own connection to the same Zabbix server (its URL written differently) and a site. */
    private record OtherTenant(String id, UUID connection, UUID site, String token) {
    }

    private OtherTenant otherTenantOnTheSameServer() {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        asTenant(() -> {
            ProviderConnection c = connectionRepository.findById(connectionId).orElseThrow();
            c.setBaseUrl(server + "/");
            return connectionRepository.save(c);
        });
        String other = "other-" + tenant;
        UUID otherConnection = asTenant(other, () -> {
            ProviderConnection c = new ProviderConnection();
            c.setProviderType(ProviderType.MONITORING);
            c.setProviderName("FAKE");
            c.setStatus(ProviderStatus.CONNECTED);
            c.setEnabled(true);
            c.setBaseUrl(server.toUpperCase() + "/api_jsonrpc.php"); // the same server, written differently
            return connectionRepository.save(c).getId();
        });
        UUID otherSite = asTenant(other, () -> {
            Site site = new Site();
            site.setName("Other");
            site.setStatus(SiteStatus.ACTIVE);
            return siteRepository.save(site).getId();
        });
        return new OtherTenant(other, otherConnection, otherSite,
                "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", other));
    }

    private org.springframework.test.web.servlet.ResultActions importAs(OtherTenant other, String hostId) throws Exception {
        String request = objectMapper.writeValueAsString(Map.of("providerConnectionId", other.connection(), "siteId", other.site(),
                "resources", List.of(Map.of("externalId", hostId, "name", "web-01"))));
        return mockMvc.perform(post("/api/v1/monitoring/devices/import").header("Authorization", other.token())
                .contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isOk());
    }

    /** The host leaves this tenant's scope while x9 keeps host.get non-empty: an ordinary FULL run makes it STALE. */
    private void leaveScope(String hostId) {
        if (provider.hosts.stream().noneMatch(h -> h.getExternalId().equals("x9"))) {
            provider.hosts.add(host("x9", "not-imported", "ONLINE", "10.0.0.9"));
        }
        provider.hosts.removeIf(h -> h.getExternalId().equals(hostId));
        syncService.syncConnection(connectionId);
        assertEquals(MappingSyncStatus.STALE, mappingOf(hostId).getSyncStatus());
    }

    /** Moves the time a mapping last saw its host, as if it went STALE that long ago (null: a mapping from before V27). */
    private void lastSeen(UUID mappingId, Instant at) {
        if (at == null) {
            jdbc.update("UPDATE provider_resource_mappings SET last_synced_at = NULL WHERE id = ?", mappingId);
        } else {
            jdbc.update("UPDATE provider_resource_mappings SET last_synced_at = ? WHERE id = ?", java.sql.Timestamp.from(at), mappingId);
        }
    }

    private static Instant daysAgo(long days, long hours) {
        return Instant.now().minus(days, ChronoUnit.DAYS).minus(hours, ChronoUnit.HOURS);
    }

    private ProviderResourceMapping mappingOf(OtherTenant other, String hostId) {
        return asTenant(other.id(), () -> mappingRepository.findByProviderConnectionIdAndResourceTypeAndExternalResourceId(
                other.connection(), ProviderResourceType.DEVICE, hostId).orElseThrow());
    }

    @Test
    void aHostStaysWithItsTenantUntilItHasBeenGoneFromThatTenantForAWeek() throws Exception {
        syncService.syncConnection(connectionId);
        OtherTenant other = otherTenantOnTheSameServer();

        importAs(other, "h1")
                .andExpect(jsonPath("$.newlyCreated").value(0))
                .andExpect(jsonPath("$.failed").value(0))
                .andExpect(jsonPath("$.rejected[0].externalId").value("h1"))
                .andExpect(jsonPath("$.rejected[0].reason").value("Host is already monitored by tenant " + tenant));

        // h1 leaves the first tenant's scope; going STALE keeps the time it was last seen
        Instant seen = mappingOf("h1").getLastSyncedAt();
        leaveScope("h1");
        assertEquals(seen, mappingOf("h1").getLastSyncedAt(), "STALE does not move the time last seen");
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1")); // the other tenant's connection sees it

        importAs(other, "h1") // just gone: maybe only unreadable for a while, so still the first tenant's
                .andExpect(jsonPath("$.newlyCreated").value(0))
                .andExpect(jsonPath("$.rejected[0].externalId").value("h1"))
                .andExpect(jsonPath("$.rejected[0].reason").value(org.hamcrest.Matchers.startsWith(
                        "Host was monitored by tenant " + tenant + " until ")));
        lastSeen(mappingOf("h1").getId(), daysAgo(6, 23));
        importAs(other, "h1").andExpect(jsonPath("$.newlyCreated").value(0)).andExpect(jsonPath("$.rejected.length()").value(1));
        assertTrue(asTenant(other.id(), () -> deviceRepository.findBySiteId(other.site())).isEmpty(), "nothing was created");

        lastSeen(mappingOf("h1").getId(), daysAgo(7, 1)); // gone for more than a week: free
        importAs(other, "h1")
                .andExpect(jsonPath("$.newlyCreated").value(1))
                .andExpect(jsonPath("$.rejected.length()").value(0));

        // h1 comes back into the first tenant's scope: it stays with the new owner, ownership never moves by itself
        writer.slices.clear();
        syncService.syncConnection(connectionId);
        assertEquals(MappingSyncStatus.STALE, mappingOf("h1").getSyncStatus());
        assertEquals("Host is monitored by another tenant", mappingOf("h1").getDataDetail());
        assertTrue(writer.slices.stream().noneMatch(s -> s.deviceId().equals(deviceId)), "no metrics for the old owner");
        assertTrue(asTenant(() -> deviceRepository.findById(deviceId)).isPresent(), "the old owner keeps its device");
    }

    /** Mappings older than the column (V27) have no time last seen: free as before, never reserved for ever. */
    @Test
    void aStaleHostWithoutATimeLastSeenIsFree() throws Exception {
        syncService.syncConnection(connectionId);
        OtherTenant other = otherTenantOnTheSameServer();
        leaveScope("h1");
        lastSeen(mappingOf("h1").getId(), null);
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1"));

        importAs(other, "h1").andExpect(jsonPath("$.newlyCreated").value(1));
    }

    /**
     * The same week protects the new owner: the tenant that had the host before does not take it back while the new owner
     * lost it less than a week ago; after that its STALE mapping comes back to life as it always did.
     */
    @Test
    void theTenantThatHadTheHostBeforeWaitsAWeekAfterTheNewOwnerLostIt() throws Exception {
        syncService.syncConnection(connectionId);
        OtherTenant other = otherTenantOnTheSameServer();
        leaveScope("h1");
        lastSeen(mappingOf("h1").getId(), daysAgo(8, 0));
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1"));
        importAs(other, "h1").andExpect(jsonPath("$.newlyCreated").value(1));
        assertEquals(MappingSyncStatus.SYNCED, mappingOf(other, "h1").getSyncStatus());

        provider.hosts.removeIf(h -> h.getExternalId().equals("h1")); // the new owner loses it (x9 keeps the answer non-empty)
        syncService.syncConnection(other.connection());
        assertEquals(MappingSyncStatus.STALE, mappingOf(other, "h1").getSyncStatus());

        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1")); // and the first tenant sees it again
        syncService.syncConnection(connectionId);
        assertEquals(MappingSyncStatus.STALE, mappingOf("h1").getSyncStatus(), "not taken back within the new owner's week");
        assertTrue(mappingOf("h1").getDataDetail().startsWith("Host is kept for another tenant until "), mappingOf("h1").getDataDetail());

        lastSeen(mappingOf(other, "h1").getId(), daysAgo(7, 1));
        syncService.syncConnection(connectionId);
        assertEquals(MappingSyncStatus.SYNCED, mappingOf("h1").getSyncStatus(), "free again after the week");
    }

    /**
     * The way to hand a host over within the week without losing anything: unlink the old device (delete its mapping). The
     * device, its alerts and history stay; the alert is no longer known as a missing host's, so it counts as open again.
     * Only MSP staff, and only in the tenant the mapping belongs to.
     */
    @Test
    void unlinkingTheOldDeviceFreesTheHostAtOnceAndKeepsTheDevice() throws Exception {
        syncService.syncConnection(connectionId); // e1 is open on h1
        OtherTenant other = otherTenantOnTheSameServer();
        leaveScope("h1");
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1"));
        UUID mapping = mappingOf("h1").getId();
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        String customer = "Bearer " + jwt.generateToken("customer@test.com", "ROLE_CUSTOMER_ADMIN", tenant);
        String unlink = "/api/v1/integration/mappings/" + mapping;

        mockMvc.perform(delete(unlink).header("Authorization", customer)).andExpect(status().isForbidden());
        mockMvc.perform(delete(unlink).header("Authorization", other.token()))
                .andExpect(status().isForbidden()); // the other tenant's staff cannot free it
        importAs(other, "h1").andExpect(jsonPath("$.newlyCreated").value(0));
        mockMvc.perform(delete(unlink).header("Authorization", admin)).andExpect(status().isNoContent());

        importAs(other, "h1").andExpect(jsonPath("$.newlyCreated").value(1));
        assertTrue(asTenant(() -> deviceRepository.findById(deviceId)).isPresent(), "the old device stays");
        assertEquals(1, alerts().size(), "and its alert");
        mockMvc.perform(get("/api/v1/monitoring/summary").header("Authorization", admin))
                .andExpect(jsonPath("$.openAlerts").value(1))
                .andExpect(jsonPath("$.unverifiedAlerts").value(0));
    }

    /**
     * A device is linked to a host only by importing it, which checks who owns the host. The mapping API takes sites
     * only: by hand it would link the host of another tenant without that check.
     */
    @Test
    void aDeviceIsLinkedOnlyByImportNotByTheMappingApi() throws Exception {
        syncService.syncConnection(connectionId);
        OtherTenant other = otherTenantOnTheSameServer();
        UUID otherDevice = asTenant(other.id(), () -> {
            Device d = new Device();
            d.setSiteId(other.site());
            d.setHostname("web-01");
            d.setDeviceType(DeviceType.SERVER);
            d.setStatus(DeviceStatus.UNKNOWN);
            return deviceRepository.saveAndFlush(d).getId();
        });

        MvcResult byHand = mockMvc.perform(post("/api/v1/integration/mappings").header("Authorization", other.token())
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(Map.of(
                        "providerConnectionId", other.connection().toString(), "resourceType", "DEVICE",
                        "externalResourceId", "h1", "internalResourceId", otherDevice.toString())))).andReturn();

        assertEquals(400, byHand.getResponse().getStatus(), byHand.getResponse().getContentAsString());
        assertTrue(asTenant(other.id(), () -> mappingRepository.findByProviderConnectionIdAndResourceTypeAndExternalResourceId(
                other.connection(), ProviderResourceType.DEVICE, "h1")).isEmpty(), "no second owner of h1");
        mockMvc.perform(post("/api/v1/integration/mappings").header("Authorization", other.token())
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(Map.of(
                                "providerConnectionId", other.connection().toString(), "resourceType", "SITE",
                                "externalResourceId", "g1", "internalResourceId", other.site().toString()))))
                .andExpect(status().isOk()); // sites keep working
    }

    @Test
    void aRunThatGetsNothingBeforeItsDeadlinesFailsAndIsNoSuccess() {
        syncService.syncConnection(connectionId); // FULL: h1 known, monitored, checked
        Instant lastSuccess = connection().getLastSuccessfulSyncAt();
        Instant lastChecked = deviceMapping().getDataCheckedAt();
        cycleStore.manualKind = "FAST"; // no host step, as in 4 runs out of 5
        provider.slowAlerts = true;
        provider.slowMetrics = true;
        provider.slowHistory = true;
        writer.slices.clear();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus(), "every step stopped at its deadline: nothing was synced");
        assertTrue(run.getErrorMessage().startsWith("No data from the provider in this run"), run.getErrorMessage());
        assertEquals(lastSuccess, connection().getLastSuccessfulSyncAt());
        assertEquals(run.getErrorMessage(), connection().getLastError());
        assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus());
        assertEquals(lastChecked, deviceMapping().getDataCheckedAt(), "a failed sync checked nothing: the last real check stays");
        assertTrue(writer.slices.isEmpty(), "no snapshot");
    }

    @Test
    void metricsThatGetNothingMakeARunPartialAndLeaveWhenTheDeviceWasChecked() {
        syncService.syncConnection(connectionId);
        ProviderResourceMapping before = deviceMapping();
        Instant lastSuccess = connection().getLastSuccessfulSyncAt();
        cycleStore.manualKind = "FAST";
        provider.slowMetrics = true;
        provider.slowHistory = true;

        ProviderSyncRun run = syncService.syncConnection(connectionId);
        syncService.syncConnection(connectionId);

        assertEquals("PARTIAL", run.getStatus(), "alerts came, metrics did not");
        assertEquals("Metrics not updated in this run: every metric step stopped at its deadline", run.getErrorMessage());
        assertEquals(lastSuccess, connection().getLastSuccessfulSyncAt(), "a partial run is no successful sync");
        ProviderResourceMapping after = deviceMapping();
        assertEquals(before.getDataStatus(), after.getDataStatus());
        assertEquals(before.getDataCheckedAt(), after.getDataCheckedAt(), "nothing was checked, so the time stays");
        assertEquals(1, after.getDataDetail().split("History not updated in this run", -1).length - 1, "said once, not per run");
    }

    @Test
    void everyPartialRunKeepsTheLastSuccessAndOnlyACompleteRunMovesItAndClearsTheError() {
        syncService.syncConnection(connectionId);
        Instant success = connection().getLastSuccessfulSyncAt();
        assertNotNull(success);
        assertNull(connection().getLastError());
        Map<String, Runnable> causes = new java.util.LinkedHashMap<>();
        causes.put("host step out of time", () -> provider.slowHosts = true);
        causes.put("alerts failed, metrics came", () -> provider.failAlerts = true);
        causes.put("alerts came, metric step failed", () -> provider.failMetrics = true);
        causes.put("history of the device failed", () -> writer.failFor.put("h1",
                new MetricSliceWriter.SliceFailedException(Failure.OWNERSHIP_LOST, null, "mapping gone", null, false, 0, 0)));
        causes.put("alerts came, metrics out of time", () -> { provider.slowMetrics = true; provider.slowHistory = true; });

        causes.forEach((cause, setUp) -> {
            setUp.run();
            ProviderSyncRun run = syncService.syncConnection(connectionId);
            assertEquals("PARTIAL", run.getStatus(), cause);
            assertEquals(success, connection().getLastSuccessfulSyncAt(), cause);
            assertEquals(run.getErrorMessage(), connection().getLastError(), cause);
            provider.slowHosts = provider.failAlerts = provider.failMetrics = provider.slowMetrics = provider.slowHistory = false;
            writer.failFor.clear();
        });

        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        assertTrue(connection().getLastSuccessfulSyncAt().isAfter(success));
        assertNull(connection().getLastError());
    }

    @Test
    void aFastRunOfAConnectionWithoutDevicesAskedNothingSoItIsNoSuccess() {
        asTenant(() -> {
            deviceRepository.deleteById(deviceId); // a connection whose hosts are not imported (yet)
            return null;
        });
        syncService.syncConnection(connectionId); // FULL: the host step talks to the provider
        Instant success = connection().getLastSuccessfulSyncAt();
        assertNotNull(success);
        cycleStore.manualKind = "FAST";

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("COMPLETED", run.getStatus(), "nothing to do is no error");
        assertEquals(success, connection().getLastSuccessfulSyncAt(), "but the provider was not asked anything, so no success");
    }

    @Test
    void aHungProviderDoesNotHoldUpTheMinuteOfAnotherConnection() throws Exception {
        String other = "hung-" + tenant;
        UUID hung = asTenant(other, () -> {
            ProviderConnection c = new ProviderConnection();
            c.setProviderType(ProviderType.MONITORING);
            c.setProviderName("FAKE");
            c.setStatus(ProviderStatus.CONNECTED);
            c.setEnabled(true);
            return connectionRepository.save(c).getId();
        });
        // only these two take part: the connections other tests left behind stay out of this minute
        jdbc.update("UPDATE provider_connections SET enabled = false WHERE id NOT IN (?, ?)", connectionId, hung);
        provider.hanging.add(hung);

        long start = System.nanoTime();
        syncService.syncAll();
        assertTrue(java.time.Duration.ofNanos(System.nanoTime() - start).toMillis() < 1000, "syncAll only hands the connections out");
        syncService.syncAll(); // the hung connection is still busy: not handed out a second time

        // the host step of the hung connection stops at its deadline, 5 s in (C = 20 s in tests); ours must not wait for it
        while (connection().getLastSyncAt() == null) {
            assertTrue(java.time.Duration.ofNanos(System.nanoTime() - start).toMillis() < 4000, "the healthy connection waited for the hung one");
            Thread.sleep(50);
        }
        assertNull(asTenant(other, () -> connectionRepository.findById(hung).orElseThrow()).getLastSyncAt(), "the hung one is still running");

        while (asTenant(other, () -> connectionRepository.findById(hung).orElseThrow()).getLastSyncAt() == null) {
            assertTrue(java.time.Duration.ofNanos(System.nanoTime() - start).toMillis() < 30_000, "the hung connection never ended");
            Thread.sleep(100);
        }
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM provider_sync_runs WHERE provider_connection_id = ?", Integer.class, hung),
                "one cycle per connection at a time");
    }

    @Test
    void anOwnerThatLostItsLeaseAtWritingWritesNothing() {
        syncService.syncConnection(connectionId);
        DataStatus statusBefore = deviceMapping().getDataStatus();
        int alertsBefore = alerts().size();
        provider.hosts.clear();
        provider.hosts.add(host("h1", "renamed-by-the-provider", "OFFLINE", "10.0.0.9"));
        provider.alerts.put("h1", List.of(problem("e1", "OPEN"), problem("e2", "OPEN")));
        cycleStore.lostBeforeWriting = true; // another owner took the lease between the provider call and the write

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus());
        assertEquals("lease lost", run.getErrorMessage());
        Device device = asTenant(() -> deviceRepository.findById(deviceId).orElseThrow());
        assertEquals("web-01", device.getHostname(), "the host step was rolled back");
        assertEquals("10.0.0.1", device.getIpAddress());
        assertEquals(alertsBefore, alerts().size(), "no alert of the lost run");
        assertEquals(statusBefore, deviceMapping().getDataStatus());
        assertTrue(writer.slices.stream().noneMatch(s -> s.runId().equals(run.getId())), "it stopped before the metric history");
    }

    @Test
    void aConnectionWithoutARunForFiveMinutesSaysSo() throws Exception {
        syncService.syncConnection(connectionId);
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        String url = "/api/v1/providers/" + connectionId;
        mockMvc.perform(get(url).header("Authorization", admin)).andExpect(jsonPath("$.syncOverdue").value(false));

        asTenant(() -> {
            ProviderConnection c = connectionRepository.findById(connectionId).orElseThrow();
            c.setLastSyncAt(Instant.now().minus(6, ChronoUnit.MINUTES));
            return connectionRepository.save(c);
        });
        mockMvc.perform(get(url).header("Authorization", admin)).andExpect(jsonPath("$.syncOverdue").value(true));

        asTenant(() -> {
            ProviderConnection c = connectionRepository.findById(connectionId).orElseThrow();
            c.setEnabled(false); // no sync is expected from a disabled connection
            return connectionRepository.save(c);
        });
        mockMvc.perform(get(url).header("Authorization", admin)).andExpect(jsonPath("$.syncOverdue").value(false));
    }

    @Test
    void aDeviceJustCheckedIsShownAsChecked() throws Exception {
        // also guards the test setup: a time zone shift in how times are stored would show here as NOT_CHECKED
        syncService.syncConnection(connectionId);
        String token = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceId).header("Authorization", token))
                .andExpect(jsonPath("$.providerMappings[0].dataStatus").value(deviceMapping().getDataStatus().name()));
    }

    @Test
    void anotherTenantCannotReadOrChangeADeviceById() throws Exception {
        // findById skips the tenant filter (HHH-16830); a user of another tenant must still be stopped
        String outsider = "Bearer " + jwt.generateToken("admin@other.com", "ROLE_PLATFORM_ADMIN", "other-" + tenant);
        String owner = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        String url = "/api/v1/monitoring/devices/" + deviceId;

        mockMvc.perform(get(url).header("Authorization", outsider)).andExpect(status().isForbidden());
        mockMvc.perform(patch(url).header("Authorization", outsider).contentType(MediaType.APPLICATION_JSON)
                .content("{\"hostname\":\"hijacked\",\"monitoringEnabled\":true}")).andExpect(status().isForbidden());
        mockMvc.perform(delete(url).header("Authorization", outsider)).andExpect(status().isForbidden()); // Devices D4

        mockMvc.perform(get(url).header("Authorization", owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$.hostname").value("old-name"));
    }

    /** Devices A9: an import through another tenant's connection is refused and imports nothing, on either side. */
    @Test
    void anImportThroughAnotherTenantsConnectionIsRefused() throws Exception {
        OtherTenant other = otherTenantOnTheSameServer();
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2")); // no tenant has it yet
        String request = objectMapper.writeValueAsString(Map.of("providerConnectionId", other.connection(), "siteId", siteId,
                "resources", List.of(Map.of("externalId", "h2"))));

        mockMvc.perform(post("/api/v1/monitoring/devices/import")
                        .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant))
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isForbidden());

        assertEquals(1, deviceCount(), "only the fixture device");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM devices WHERE tenant_id = ?", Integer.class, other.id()));
    }

    private org.springframework.test.web.servlet.ResultActions importRequest(Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/monitoring/devices/import")
                .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant))
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    /** Devices A10: a provider that does not answer stops the import with its reason, and nothing is imported. */
    @Test
    void anImportWhileTheProviderIsDownSaysWhyAndImportsNothing() throws Exception {
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        provider.failHosts = true;

        String answer = importRequest(Map.of("providerConnectionId", connectionId, "resources", List.of(Map.of("externalId", "h2"))))
                .andExpect(status().isBadGateway()).andReturn().getResponse().getContentAsString();

        assertTrue(answer.contains("provider unreachable"), answer);
        assertEquals(1, deviceCount(), "only the fixture device");
    }

    /** Devices A11: an import without hosts is refused before the provider is asked. */
    @Test
    void anImportWithoutHostsIsRefusedBeforeTheProviderIsAsked() throws Exception {
        provider.calls.set(0);

        importRequest(Map.of("providerConnectionId", connectionId)).andExpect(status().isBadRequest());
        importRequest(Map.of("providerConnectionId", connectionId, "resources", List.of())).andExpect(status().isBadRequest());

        assertEquals(0, provider.calls.get());
    }

    private int alertMappings() {
        return jdbc.queryForObject("SELECT count(*) FROM provider_resource_mappings WHERE tenant_id = ? AND resource_type = 'ALERT'",
                Integer.class, tenant);
    }

    /**
     * Devices D5: deleting a device takes its provider links along, its own and its alerts', so the sync has nothing of it
     * left to read; a host still in the provider waits for Import Devices, and comes back as a new device with its open problems.
     */
    @Test
    void deletingADeviceDropsItsProviderLinksAndItsHostCanBeImportedAgain() throws Exception {
        syncService.syncConnection(connectionId); // h1 in sync, its open problem e1 an alert with a link of its own
        assertEquals(1, deviceMappings("h1"));
        assertEquals(1, alertMappings());

        mockMvc.perform(delete("/api/v1/monitoring/devices/" + deviceId)
                .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant)))
                .andExpect(status().isNoContent());

        assertEquals(0, deviceMappings("h1"));
        assertEquals(0, alertMappings());
        syncService.syncConnection(connectionId);
        assertEquals(0, deviceCount(), "a sync never brings a device back");

        importInto(siteId, "h1");
        UUID again = mappingOf("h1").getInternalResourceId();
        assertNotEquals(deviceId, again);
        assertEquals("OPEN", jdbc.queryForObject("SELECT status FROM alerts WHERE device_id = ? AND provider_object_id = 'e1'", String.class, again));
    }

    /**
     * Devices D5: a sync run of the device's connection in flight still has the device in its lists and would write for
     * it after the delete, so the delete is refused while the run holds its lease; a lease that ran out is no run.
     */
    @Test
    void aDeviceIsNotDeletedWhileASyncOfItsConnectionIsRunning() throws Exception {
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        String url = "/api/v1/monitoring/devices/" + deviceId;
        jdbc.update("UPDATE provider_connections SET sync_lease_owner = ?, sync_lease_until = ? WHERE id = ?",
                UUID.randomUUID(), java.sql.Timestamp.from(Instant.now().plus(3, ChronoUnit.MINUTES)), connectionId);

        String refused = mockMvc.perform(delete(url).header("Authorization", admin))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertTrue(refused.contains("is running"), refused);
        assertEquals(1, deviceCount());

        // the run died: its lease ran out
        jdbc.update("UPDATE provider_connections SET sync_lease_until = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minus(1, ChronoUnit.MINUTES)), connectionId);
        mockMvc.perform(delete(url).header("Authorization", admin)).andExpect(status().isNoContent());
        assertEquals(0, deviceCount());
    }

    // ── Sync test cases (danh sách 2026-10-21): AE-16..19, AE-21, MD-14, CC-12, CC-13, SD-09, SD-10 ──

    private static com.mspportal.monitoring.provider.ZabbixApiException zabbix(
            com.mspportal.monitoring.provider.ZabbixApiException.Kind kind, String message) {
        return new com.mspportal.monitoring.provider.ZabbixApiException(kind, message);
    }

    private int runsOfThisConnection() {
        return jdbc.queryForObject("SELECT count(*) FROM provider_sync_runs WHERE provider_connection_id = ?", Integer.class, connectionId);
    }

    /**
     * AE-16/17/18: a credential the provider rejects, a missing one, or one the key cannot decrypt fails the host step like
     * an unreachable provider: FAILED with the reason readable in last_error, the last success kept, no device STALE, no
     * alert touched, and the next minute is FULL again.
     */
    @Test
    void aCredentialProblemFailsTheRunWithItsReasonAndChangesNothing() {
        syncService.syncConnection(connectionId);
        Instant lastGood = connection().getLastSuccessfulSyncAt();
        Map<String, RuntimeException> causes = new java.util.LinkedHashMap<>();
        causes.put("Not authorized", zabbix(com.mspportal.monitoring.provider.ZabbixApiException.Kind.AUTH, "host.get: Not authorized."));
        causes.put("No credential configured", zabbix(com.mspportal.monitoring.provider.ZabbixApiException.Kind.AUTH,
                "No credential configured for connection " + connectionId));
        causes.put("could not be decrypted", new IllegalStateException("Provider credential could not be decrypted (wrong msp.credentials.key?)"));

        causes.forEach((reason, failure) -> {
            provider.hostFailure = failure;
            ProviderSyncRun run = syncService.syncConnection(connectionId);

            assertEquals("FAILED", run.getStatus(), reason);
            String lastError = connection().getLastError();
            assertTrue(lastError.startsWith("Host sync failed: ") && lastError.contains(reason), lastError);
            assertEquals(lastGood, connection().getLastSuccessfulSyncAt(), reason);
            assertEquals(MappingSyncStatus.SYNCED, deviceMapping().getSyncStatus(), reason + ": not STALE");
            assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus(), reason);
            assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus(), reason);
            assertEquals(Boolean.FALSE, cycleStore.lastHostsSynced, reason + ": the next minute is FULL again");
        });

        provider.hostFailure = null; // the credential is fixed
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        assertNull(connection().getLastError());
    }

    /**
     * AE-19: Zabbix answering "No permissions" to problem.get or item.get fails that step only: the run is PARTIAL with the
     * reason, the other step still runs, and no alert is resolved because its problems could not be read.
     */
    @Test
    void aPermissionErrorOnOneStepMakesTheRunPartialAndResolvesNothing() {
        syncService.syncConnection(connectionId);
        Instant lastGood = connection().getLastSuccessfulSyncAt();
        RuntimeException noPermission = zabbix(com.mspportal.monitoring.provider.ZabbixApiException.Kind.PERMISSION,
                "No permissions to referred object or it does not exist!");

        provider.alerts.clear(); // were problem.get answering, e1 would be resolved now
        provider.alertFailure = noPermission;
        ProviderSyncRun alertsDenied = syncService.syncConnection(connectionId);

        assertEquals("PARTIAL", alertsDenied.getStatus());
        assertTrue(alertsDenied.getErrorMessage().startsWith("Alert sync failed: "), alertsDenied.getErrorMessage());
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus(), "problems unread: nothing resolved");
        assertNotEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus(), "the metric step still ran");
        assertEquals(lastGood, connection().getLastSuccessfulSyncAt());

        provider.alertFailure = null;
        provider.metricFailure = noPermission;
        ProviderSyncRun metricsDenied = syncService.syncConnection(connectionId);

        assertEquals("PARTIAL", metricsDenied.getStatus());
        assertTrue(metricsDenied.getErrorMessage().startsWith("Metric sync failed: "), metricsDenied.getErrorMessage());
        assertEquals(DataStatus.SYNC_FAILED, deviceMapping().getDataStatus());
        assertEquals(AlertStatus.RESOLVED, alerts().get(0).getStatus(), "problems were read this time: e1 is over");
    }

    /** AE-21: only platform admins start a sync; a customer's Sync Now is refused before any run is created. */
    @Test
    void aCustomerCannotStartASync() throws Exception {
        subscribe(FeatureKey.MONITORING_BASIC); // without a plan SubscriptionInterceptor refuses first, whatever the role
        int runs = runsOfThisConnection();

        for (String role : List.of("ROLE_CUSTOMER_ADMIN", "ROLE_CUSTOMER_USER")) {
            String token = "Bearer " + jwt.generateToken("customer@test.com", role, tenant);
            mockMvc.perform(post("/api/v1/monitoring/connections/" + connectionId + "/sync").header("Authorization", token))
                    .andExpect(status().isForbidden());
        }

        assertEquals(runs, runsOfThisConnection(), "no run was started");
    }

    // ── Providers (danh sách 2026-10-24), high priority: B4, G3, A6 ──

    private String connectionStatus(String token) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/api/v1/providers/" + connectionId).header("Authorization", token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("status").asText();
    }

    /** Saves the connection as the edit form does when the secret field is left empty. */
    private org.springframework.test.web.servlet.ResultActions saveConnection(String token, String displayName, String baseUrl) throws Exception {
        return mockMvc.perform(put("/api/v1/providers/" + connectionId).header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("providerType", "MONITORING", "providerName", "FAKE",
                        "displayName", displayName, "baseUrl", baseUrl, "authenticationType", "API_TOKEN", "enabled", true))));
    }

    /**
     * Providers B4: Test Health's CONNECTED is about the URL it tested. Saving another URL without a new credential must
     * not leave that badge up; renaming the connection changes nothing and asks the provider nothing.
     */
    @Test
    void aConnectionSavedWithAnotherUrlIsNoLongerShownAsConnected() throws Exception {
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        TenantContext.setCurrentTenant(tenant);
        try {
            credentialManager.saveCredential(connectionId, "API_TOKEN", "test-token");
        } finally {
            TenantContext.clear();
        }
        saveConnection(admin, "Lab", "http://zabbix-a.test").andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/providers/" + connectionId + "/test").header("Authorization", admin))
                .andExpect(jsonPath("$.status").value("CONNECTED"));

        provider.healthy = false; // whatever is asked from now on fails, as a wrong server would
        int tests = provider.healthCalls.get();
        saveConnection(admin, "Lab renamed", "http://zabbix-a.test").andExpect(status().isOk());
        assertEquals("CONNECTED", connectionStatus(admin), "a new name changes nothing");
        assertEquals(tests, provider.healthCalls.get(), "and asks the provider nothing");

        saveConnection(admin, "Lab renamed", "http://zabbix-b.test").andExpect(status().isOk());
        assertNotEquals("CONNECTED", connectionStatus(admin), "the badge was earned by another URL");
    }

    /** Providers G3: MSP staff of another tenant change nothing of this tenant's connection, and nothing reaches its provider. */
    @Test
    void anotherTenantCannotChangeTestDiscoverOrSyncAConnection() throws Exception {
        String outsider = "Bearer " + jwt.generateToken("admin@other.com", "ROLE_PLATFORM_ADMIN", "other-" + tenant);
        String url = "/api/v1/providers/" + connectionId;
        String runs = "/api/v1/monitoring/connections/" + connectionId;
        provider.calls.set(0);

        saveConnection(outsider, "Hijacked", "http://evil.test").andExpect(status().isForbidden());
        mockMvc.perform(post(url + "/test").header("Authorization", outsider)).andExpect(status().isForbidden());
        mockMvc.perform(get(url + "/discover/DEVICE").header("Authorization", outsider)).andExpect(status().isForbidden());
        mockMvc.perform(post(runs + "/sync").header("Authorization", outsider)).andExpect(status().isForbidden());
        mockMvc.perform(get(runs + "/sync-runs").header("Authorization", outsider)).andExpect(status().isForbidden());
        mockMvc.perform(delete(url).header("Authorization", outsider)).andExpect(status().isForbidden());

        assertEquals(0, provider.calls.get() + provider.healthCalls.get(), "nothing reached the provider");
        ProviderConnection unchanged = connection();
        assertNull(unchanged.getDisplayName());
        assertNull(unchanged.getBaseUrl());
    }

    /** Providers A6: only a platform admin sets up a connection or runs it by hand; technicians and customers get 403. */
    @Test
    void onlyAPlatformAdminSetsUpOrRunsAConnection() throws Exception {
        subscribe(FeatureKey.MONITORING_BASIC); // a missing plan refuses /monitoring/** first (SubscriptionInterceptor): the role must
        String url = "/api/v1/providers/" + connectionId;
        String create = objectMapper.writeValueAsString(Map.of("providerType", "MONITORING", "providerName", "FAKE",
                "displayName", "Second", "baseUrl", "http://zabbix.test", "authenticationType", "API_TOKEN", "credentialSecret", "token"));
        provider.calls.set(0);

        for (String role : List.of("ROLE_PLATFORM_TECH", "ROLE_CUSTOMER_ADMIN", "ROLE_CUSTOMER_USER")) {
            String token = "Bearer " + jwt.generateToken("someone@test.com", role, tenant);
            mockMvc.perform(post("/api/v1/providers").header("Authorization", token).contentType(MediaType.APPLICATION_JSON).content(create))
                    .andExpect(status().isForbidden());
            saveConnection(token, "Renamed", "http://zabbix.test").andExpect(status().isForbidden());
            mockMvc.perform(delete(url).header("Authorization", token)).andExpect(status().isForbidden());
            mockMvc.perform(post(url + "/test").header("Authorization", token)).andExpect(status().isForbidden());
            mockMvc.perform(post("/api/v1/monitoring/connections/" + connectionId + "/sync").header("Authorization", token))
                    .andExpect(status().isForbidden());
        }

        assertEquals(0, provider.calls.get() + provider.healthCalls.get(), "nothing reached the provider");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM provider_connections WHERE tenant_id = ?", Integer.class, tenant));
        assertNull(connection().getDisplayName());
    }

    // ── Providers, medium priority: A1, A4, A5, B5, B6, E1, E2 ──

    private String admin() {
        return "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
    }

    private org.springframework.test.web.servlet.ResultActions createConnection(Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/providers").header("Authorization", admin())
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private int connectionsOfThisTenant() {
        return jdbc.queryForObject("SELECT count(*) FROM provider_connections WHERE tenant_id = ?", Integer.class, tenant);
    }

    /** Providers A1: a connection created with a credential is tested at once and shows what the test found. */
    @Test
    void aConnectionCreatedWithACredentialIsTestedAtOnce() throws Exception {
        Map<String, Object> body = Map.of("providerType", "MONITORING", "providerName", "FAKE", "displayName", "Second",
                "baseUrl", "http://zabbix.test", "authenticationType", "API_TOKEN", "credentialSecret", "token");
        createConnection(body).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("CONNECTED"));
        provider.healthy = false;
        createConnection(body).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("CONNECTION_FAILED"));
        assertEquals(2, provider.healthCalls.get());
    }

    /** Providers A4: a connection without its provider type or name is refused naming the field, not by a database error. */
    @Test
    void aConnectionWithoutItsProviderTypeOrNameIsRefusedByName() throws Exception {
        for (String field : List.of("providerType", "providerName")) {
            Map<String, Object> body = new HashMap<>(Map.of("providerType", "MONITORING", "providerName", "FAKE", "baseUrl", "http://zabbix.test"));
            body.remove(field);
            String answer = createConnection(body).andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
            assertTrue(answer.contains(field), field + " left out, answered: " + answer);
        }
        assertEquals(1, connectionsOfThisTenant(), "only the fixture's");
    }

    /** Providers A5: a monitoring connection is on only with a credential; without one it waits switched off. */
    @Test
    void aMonitoringConnectionIsOnOnlyWithACredential() throws Exception {
        Map<String, Object> later = new HashMap<>(Map.of("providerType", "MONITORING", "providerName", "FAKE",
                "displayName", "Credential later", "baseUrl", "http://zabbix.test", "authenticationType", "API_TOKEN"));
        String refused = createConnection(later).andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertTrue(refused.contains("needs a credential"), refused);
        assertEquals(1, connectionsOfThisTenant(), "nothing was stored");

        later.put("enabled", false);
        UUID id = UUID.fromString(objectMapper.readTree(createConnection(later).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asText());

        later.put("enabled", true);
        mockMvc.perform(put("/api/v1/providers/" + id).header("Authorization", admin()).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(later))).andExpect(status().isBadRequest());
        assertEquals(false, jdbc.queryForObject("SELECT enabled FROM provider_connections WHERE id = ?", Boolean.class, id));

        later.put("credentialSecret", "token");
        mockMvc.perform(put("/api/v1/providers/" + id).header("Authorization", admin()).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(later))).andExpect(status().isOk());
        assertEquals(true, jdbc.queryForObject("SELECT enabled FROM provider_connections WHERE id = ?", Boolean.class, id));
    }

    /** Providers B5: another authentication type needs a credential of its own; the stored one, of the old type, is not reused. */
    @Test
    void anotherAuthenticationTypeWithoutANewCredentialIsRefused() throws Exception {
        TenantContext.setCurrentTenant(tenant);
        try {
            credentialManager.saveCredential(connectionId, "API_TOKEN", "test-token");
        } finally {
            TenantContext.clear();
        }
        Map<String, Object> body = new HashMap<>(Map.of("providerType", "MONITORING", "providerName", "FAKE", "displayName", "Lab",
                "baseUrl", "http://zabbix.test", "authenticationType", "USERNAME_PASSWORD", "enabled", true));

        String refused = mockMvc.perform(put("/api/v1/providers/" + connectionId).header("Authorization", admin())
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertTrue(refused.contains("new credential"), refused);
        assertNotEquals("USERNAME_PASSWORD", connection().getAuthenticationType());

        body.put("credentialSecret", "msp-api:pass");
        mockMvc.perform(put("/api/v1/providers/" + connectionId).header("Authorization", admin())
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body))).andExpect(status().isOk());
        assertEquals("USERNAME_PASSWORD", connection().getAuthenticationType());
    }

    /** Providers B6: an edit that does not mention enabled leaves a disabled connection disabled. */
    @Test
    void anEditWithoutEnabledKeepsADisabledConnectionOff() throws Exception {
        jdbc.update("UPDATE provider_connections SET enabled = false WHERE id = ?", connectionId);

        mockMvc.perform(put("/api/v1/providers/" + connectionId).header("Authorization", admin()).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("providerType", "MONITORING", "providerName", "FAKE",
                        "displayName", "Renamed", "baseUrl", "http://zbx-" + UUID.randomUUID() + ".test")))) // a server of its own
                .andExpect(status().isOk());

        assertFalse(connection().isEnabled());
    }

    /** Providers E1: discovery shows the browser a host's address, status and whether it is monitored, never the provider's object. */
    @Test
    void discoveryShowsTheBrowserNoProviderObject() throws Exception {
        provider.capabilities.add(ProviderCapability.DISCOVER_DEVICES);

        JsonNode hosts = objectMapper.readTree(mockMvc.perform(get("/api/v1/providers/" + connectionId + "/discover/DEVICE")
                .header("Authorization", admin())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());

        assertEquals(1, hosts.size());
        JsonNode raw = hosts.get(0).path("rawProperties");
        assertEquals("10.0.0.1", raw.path("ipAddress").asText());
        raw.fieldNames().forEachRemaining(name -> assertTrue(Set.of("ipAddress", "status", "monitored").contains(name), name + " reached the browser"));
    }

    /** Providers E2: a disabled connection is not asked for its hosts. */
    @Test
    void aDisabledConnectionIsNotDiscovered() throws Exception {
        provider.capabilities.add(ProviderCapability.DISCOVER_DEVICES);
        jdbc.update("UPDATE provider_connections SET enabled = false WHERE id = ?", connectionId);
        provider.calls.set(0);

        mockMvc.perform(get("/api/v1/providers/" + connectionId + "/discover/DEVICE").header("Authorization", admin()))
                .andExpect(status().isConflict());

        assertEquals(0, provider.calls.get());
    }

    // ── Host group scope (2026-10-30): on one Zabbix server a host group is in the scope of one connection ──

    /** A switched-off monitoring connection to {@code baseUrl} with these host groups in its scope (none: every group). */
    private Map<String, Object> scoped(String name, String baseUrl, String... groups) {
        Map<String, Object> body = new HashMap<>(Map.of("providerType", "MONITORING", "providerName", "FAKE", "displayName", name,
                "baseUrl", baseUrl, "authenticationType", "API_TOKEN", "enabled", false));
        body.put("scopeGroupIds", List.of(groups));
        return body;
    }

    private UUID created(org.springframework.test.web.servlet.ResultActions create) throws Exception {
        return UUID.fromString(objectMapper.readTree(create.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
                .get("id").asText());
    }

    private org.springframework.test.web.servlet.ResultActions updateConnection(UUID id, Map<String, Object> body) throws Exception {
        return mockMvc.perform(put("/api/v1/providers/" + id).header("Authorization", admin())
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private String scopeOf(UUID id) {
        return jdbc.queryForObject("SELECT scope_group_ids FROM provider_connections WHERE id = ?", String.class, id);
    }

    /**
     * A host out of scope stays monitored through its connection until a host step finds it gone, every 5 minutes, and
     * import refuses it to the connection it went to meanwhile (e2e 2026-10-30: group moved to Sync T, hungckfs2 blocked for
     * 4 minutes). A scope saved with other groups makes the next run a host step: SyncCyclePostgresTest shows that run is
     * FULL. Saving the same groups waits as before.
     */
    @Test
    void savingAnotherScopeMakesTheNextRunReadTheHosts() throws Exception {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        UUID id = created(createConnection(scoped("First", server, "21")));
        Supplier<java.sql.Timestamp> hostsRead = () -> jdbc.queryForObject("SELECT hosts_synced_at FROM provider_connections WHERE id = ?", java.sql.Timestamp.class, id);
        Runnable hostStep = () -> jdbc.update("UPDATE provider_connections SET hosts_synced_at = ? WHERE id = ?", java.sql.Timestamp.from(Instant.now()), id);

        hostStep.run();
        updateConnection(id, scoped("Renamed", server, "21")).andExpect(status().isOk());
        assertNotNull(hostsRead.get(), "the same groups");
        Map<String, Object> scopeLeftOut = scoped("Renamed again", server);
        scopeLeftOut.remove("scopeGroupIds");
        updateConnection(id, scopeLeftOut).andExpect(status().isOk());
        assertNotNull(hostsRead.get(), "the scope stays as it is");

        updateConnection(id, scoped("Renamed", server, "21", "22")).andExpect(status().isOk());
        assertNull(hostsRead.get(), "a group added");
        hostStep.run();
        updateConnection(id, scoped("Renamed", server, "22")).andExpect(status().isOk());
        assertNull(hostsRead.get(), "a group moved away");

        jdbc.update("UPDATE provider_connections SET all_groups = true, scope_group_ids = NULL WHERE id = ?", id); // saved before ticks
        hostStep.run();
        updateConnection(id, scoped("Renamed", server)).andExpect(status().isOk());
        assertNull(hostsRead.get(), "from every group to none: no list of groups changed, yet every host left");
    }

    /**
     * Two connections to one server with a group in common both list its hosts, while each host is monitored through one of
     * them: the dialog of the other offers hosts it can never import, and the devices swap whenever a scope changes.
     */
    @Test
    void aHostGroupInTheScopeOfAnotherConnectionToTheSameServerIsRefused() throws Exception {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        created(createConnection(scoped("First", server, "21", "22")));

        String refused = createConnection(scoped("Second", server.toUpperCase() + "/api_jsonrpc.php", "22", "23"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertTrue(refused.contains("Host group 22") && refused.contains("'First'"), refused);
        assertEquals(2, connectionsOfThisTenant(), "the fixture's and First: nothing was stored");
        UUID second = created(createConnection(scoped("Second", server + "/", "23")));
        String added = updateConnection(second, scoped("Second", server, "21", "23")).andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertTrue(added.contains("Host group 21"), added);
        assertEquals("23", scopeOf(second));

        String otherTenantsAdmin = "Bearer " + jwt.generateToken("admin@other.com", "ROLE_PLATFORM_ADMIN", "other-" + tenant);
        String theirs = mockMvc.perform(post("/api/v1/providers").header("Authorization", otherTenantsAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(scoped("Theirs", server, "21"))))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertTrue(theirs.contains("of tenant " + tenant), theirs);

        created(createConnection(scoped("Elsewhere", "http://zbx-" + UUID.randomUUID() + ".test", "21"))); // another server
        created(createConnection(scoped("Everything", server))); // no group: which groups the credential reads is not known here
    }

    /** An overlap saved before the check is undone one connection at a time: a save is checked for the groups it adds. */
    @Test
    void connectionsThatAlreadyShareAGroupCanStillBeSavedToDropIt() throws Exception {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        UUID first = created(createConnection(scoped("First", server, "21")));
        UUID second = created(createConnection(scoped("Second", server, "22")));
        jdbc.update("UPDATE provider_connections SET scope_group_ids = '21,22' WHERE id IN (?, ?)", first, second); // saved before

        Map<String, Object> rename = scoped("First renamed", server);
        rename.remove("scopeGroupIds"); // the scope stays as it is
        updateConnection(first, rename).andExpect(status().isOk());
        updateConnection(first, scoped("First", server, "21")).andExpect(status().isOk());
        updateConnection(second, scoped("Second", server, "22")).andExpect(status().isOk());
        assertEquals("21", scopeOf(first));
        assertEquals("22", scopeOf(second));
        updateConnection(second, scoped("Second", server, "21", "22")).andExpect(status().isBadRequest());

        String other = "http://zbx-" + UUID.randomUUID() + ".test";
        created(createConnection(scoped("Third", other, "22")));
        String moved = updateConnection(second, scoped("Second", other, "22")).andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertTrue(moved.contains("'Third'"), "on another server every group of the scope is new there: " + moved);
    }

    /** The edit form locks the groups other connections to the server have, named as the save names them when it refuses. */
    @Test
    void theGroupsOtherConnectionsHaveAreListedForTheEditForm() throws Exception {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        created(createConnection(scoped("First", server, "21")));
        UUID second = created(createConnection(scoped("Second", server + "/", "22")));
        String otherTenantsAdmin = "Bearer " + jwt.generateToken("admin@other.com", "ROLE_PLATFORM_ADMIN", "other-" + tenant);
        mockMvc.perform(post("/api/v1/providers").header("Authorization", otherTenantsAdmin)
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(scoped("Theirs", server, "23"))))
                .andExpect(status().isCreated());
        created(createConnection(scoped("Elsewhere", "http://zbx-" + UUID.randomUUID() + ".test", "24")));

        mockMvc.perform(get("/api/v1/providers/" + second + "/scope-taken").header("Authorization", admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.groups.length()").value(2)) // not its own 22, not the other server's 24
                .andExpect(jsonPath("$.groups['21']").value("'First'"))
                .andExpect(jsonPath("$.groups['23']").value("'Theirs' of tenant other-" + tenant))
                .andExpect(jsonPath("$.everyGroupBy").isEmpty())
                .andExpect(jsonPath("$.otherConnection").value("'First'"));
        mockMvc.perform(get("/api/v1/providers/" + second + "/scope-taken").header("Authorization", otherTenantsAdmin))
                .andExpect(status().isForbidden());
        // it names other tenants' connections: MSP admins only, not this tenant's customers
        subscribe(FeatureKey.MONITORING_BASIC); // a missing plan would refuse them first, whatever the role
        mockMvc.perform(get("/api/v1/providers/" + second + "/scope-taken")
                        .header("Authorization", "Bearer " + jwt.generateToken("customer@test.com", "ROLE_CUSTOMER_ADMIN", tenant)))
                .andExpect(status().isForbidden());
    }

    /**
     * A scope without groups used to read every group: a connection whose last group was moved away read them all again, so
     * the group could not be moved. Every group is now a choice of its own; no group means the connection reads no host.
     */
    @Test
    void aConnectionWithNoGroupReadsNoHostAndItsDevicesGoMissing() throws Exception {
        syncService.syncConnection(connectionId); // h1 in sync, e1 open
        jdbc.update("UPDATE provider_connections SET all_groups = false, scope_group_ids = NULL WHERE id = ?", connectionId);
        int hostCalls = provider.hostCalls.get();

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("COMPLETED", run.getStatus(), "no group is a choice, not Zabbix answering [] for hosts in sync");
        assertEquals(hostCalls, provider.hostCalls.get(), "the provider is not asked for hosts");
        assertEquals(MappingSyncStatus.STALE, deviceMapping().getSyncStatus());
        assertEquals(AlertStatus.OPEN, alerts().get(0).getStatus(), "nothing proves e1 ended");
        assertTrue(candidates(connectionId, admin()).isEmpty(), "Import Devices offers nothing");
        mockMvc.perform(get("/api/v1/providers/" + connectionId).header("Authorization", admin()))
                .andExpect(jsonPath("$.allGroups").value(false))
                .andExpect(jsonPath("$.scopeGroupIds.length()").value(0));
    }

    /**
     * A connection reads the groups ticked for it: a new one reads no host until they are. One saved to read every group
     * before keeps it until its groups are saved, and nothing is added next to it meanwhile.
     */
    @Test
    void newConnectionsReadTheirTickedGroupsAndAnOldEveryGroupStaysUntilSaved() throws Exception {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        Map<String, Object> first = scoped("First", server);
        first.remove("scopeGroupIds"); // as the create form sends it: no scope at all
        first.put("allGroups", true); // asked for, not taken: every group is no scope any more
        String firstAnswer = createConnection(first).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertFalse(objectMapper.readTree(firstAnswer).get("allGroups").asBoolean(), "a new connection starts with no group");
        assertEquals(0, objectMapper.readTree(firstAnswer).get("scopeGroupIds").size());
        UUID firstId = UUID.fromString(objectMapper.readTree(firstAnswer).get("id").asText());
        UUID secondId = created(createConnection(scoped("Second", server + "/")));

        jdbc.update("UPDATE provider_connections SET all_groups = true, scope_group_ids = NULL WHERE id = ?", firstId); // saved before
        Map<String, Object> rename = scoped("First renamed", server);
        rename.remove("scopeGroupIds"); // the scope stays as it is
        updateConnection(firstId, rename).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/providers/" + firstId).header("Authorization", admin())).andExpect(jsonPath("$.allGroups").value(true));
        String blocked = updateConnection(secondId, scoped("Second", server, "21")).andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertTrue(blocked.contains("'First renamed'") && blocked.contains("every group"), blocked);

        updateConnection(firstId, scoped("First", server, "21")).andExpect(status().isOk()); // First's groups are saved
        mockMvc.perform(get("/api/v1/providers/" + firstId).header("Authorization", admin())).andExpect(jsonPath("$.allGroups").value(false));
        updateConnection(secondId, scoped("Second", server, "22")).andExpect(status().isOk());
        updateConnection(firstId, scoped("First", server)).andExpect(status().isOk()); // its last group moved away: no group
        mockMvc.perform(get("/api/v1/providers/" + firstId).header("Authorization", admin()))
                .andExpect(jsonPath("$.allGroups").value(false))
                .andExpect(jsonPath("$.scopeGroupIds.length()").value(0));
        updateConnection(secondId, scoped("Second", server, "21", "22")).andExpect(status().isOk()); // 21 is free now
    }

    /**
     * MD-14: a host without name, address or status and a problem without severity keep the run going: the device keeps
     * its name and address, an unknown status is UNKNOWN, the problem comes in as INFO. A problem without a title must not
     * keep the host's other problems out.
     */
    @Test
    void missingFieldsInHostsAndProblemsKeepTheRunGoing() {
        syncService.syncConnection(connectionId); // web-01, 10.0.0.1, e1
        provider.hosts.clear();
        provider.hosts.add(DiscoveredResource.builder().externalId("h1").type("SERVER").rawProperties(Map.of()).build());
        provider.alerts.put("h1", List.of(problem("e1", "OPEN"),
                NormalizedAlert.builder().externalId("e2").title("No severity").status("OPEN").source("FAKE").build(),
                NormalizedAlert.builder().externalId("e3").severity("WARNING").status("OPEN").source("FAKE").build()));

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        Device device = asTenant(() -> deviceRepository.findById(deviceId).orElseThrow());
        assertEquals("web-01", device.getHostname(), "no name: the old one stays");
        assertEquals("10.0.0.1", device.getIpAddress(), "no address: the old one stays");
        assertEquals(DeviceStatus.UNKNOWN, device.getStatus(), "no status: unknown");
        assertEquals("COMPLETED", run.getStatus(), run.getErrorMessage());
        Map<String, Alert> byEvent = new HashMap<>();
        alerts().forEach(a -> byEvent.put(a.getProviderObjectId(), a));
        assertEquals(java.util.Set.of("e1", "e2", "e3"), byEvent.keySet(), "a problem without a title keeps none of the others out");
        assertEquals(com.mspportal.monitoring.enums.AlertSeverity.INFO, byEvent.get("e2").getSeverity());
        assertEquals("Problem e3", byEvent.get("e3").getTitle(), "no title: named after its event");
    }

    /**
     * CC-12: an import while another run holds the lease still imports; its sync is skipped, not an error, and the next
     * run checks the new device.
     */
    @Test
    void anImportWhileAnotherRunHoldsTheLeaseImportsAndTheNextRunChecksTheDevice() throws Exception {
        syncService.syncConnection(connectionId);
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        int runs = runsOfThisConnection();
        cycleStore.leaseTaken = true; // a scheduled run is in flight
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);

        mockMvc.perform(post("/api/v1/monitoring/devices/import").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(Map.of(
                                "providerConnectionId", connectionId, "siteId", siteId,
                                "resources", List.of(Map.of("externalId", "h2", "name", "db-01"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newlyCreated").value(1))
                .andExpect(jsonPath("$.failed").value(0));
        assertEquals(runs, runsOfThisConnection(), "the sync after the import was skipped");
        assertNull(mappingOf("h2").getDataCheckedAt(), "not checked yet");

        cycleStore.leaseTaken = false; // the other run ended; the next one picks h2 up
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        assertNotNull(mappingOf("h2").getDataCheckedAt());
    }

    /**
     * CC-13: an admin disabling or renaming the connection while its run is in flight keeps the edit: the run ends normally
     * and writes only its own columns, and a disabled connection is handed no further minute.
     */
    @Test
    void anEditWhileARunIsInFlightIsKeptAndADisabledConnectionGetsNoFurtherRun() {
        provider.duringHosts = () -> jdbc.update("UPDATE provider_connections SET enabled = false, display_name = 'Renamed' WHERE id = ?",
                connectionId);

        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());

        ProviderConnection c = connection();
        assertFalse(c.isEnabled(), "the run did not write the connection back");
        assertEquals("Renamed", c.getDisplayName());
        assertNotNull(c.getLastSuccessfulSyncAt(), "its own columns were written");
        assertTrue(connectionRepository.findEnabledMonitoringNative().stream().noneMatch(x -> x.getId().equals(connectionId)),
                "no further minute is handed to it");
    }

    /**
     * SD-09: a connection that has not run yet is not overdue in its first five minutes (its first minute may simply not
     * have come); five minutes after it was created without any run, it is.
     */
    @Test
    void aNewConnectionIsNotOverdueBeforeItCouldHaveRun() throws Exception {
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        String url = "/api/v1/providers/" + connectionId;
        assertNull(connection().getLastSyncAt(), "no run yet");

        mockMvc.perform(get(url).header("Authorization", admin)).andExpect(jsonPath("$.syncOverdue").value(false));

        jdbc.update("UPDATE provider_connections SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minus(6, ChronoUnit.MINUTES)), connectionId);
        mockMvc.perform(get(url).header("Authorization", admin)).andExpect(jsonPath("$.syncOverdue").value(true));
    }

    /**
     * SD-10: a connection that fails every minute is not "overdue" (runs still happen). What tells an admin is the last
     * success growing old next to the reason in last_error, and the failed runs at the top of the sync history.
     */
    @Test
    void aConnectionFailingEveryMinuteShowsItsLastSuccessAndReasonButIsNotOverdue() throws Exception {
        syncService.syncConnection(connectionId);
        Instant lastGood = connection().getLastSuccessfulSyncAt();
        provider.failHosts = true;
        for (int minute = 0; minute < 3; minute++) {
            syncService.syncConnection(connectionId);
        }
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);

        MvcResult r = mockMvc.perform(get("/api/v1/providers/" + connectionId).header("Authorization", admin))
                .andExpect(jsonPath("$.syncOverdue").value(false))
                .andExpect(jsonPath("$.lastError").value("Host sync failed: provider unreachable"))
                .andReturn();
        com.fasterxml.jackson.databind.JsonNode json = objectMapper.readTree(r.getResponse().getContentAsString());
        assertEquals(lastGood, Instant.parse(json.get("lastSuccessfulSyncAt").asText()), "the last success stays where it was");
        assertTrue(Instant.parse(json.get("lastSyncAt").asText()).isAfter(lastGood), "the last run is newer");
        mockMvc.perform(get("/api/v1/monitoring/connections/" + connectionId + "/sync-runs").header("Authorization", admin))
                .andExpect(jsonPath("$[0].status").value("FAILED"))
                .andExpect(jsonPath("$[2].status").value("FAILED"))
                .andExpect(jsonPath("$[0].errors[0].message").value("provider unreachable"));
    }

    /**
     * LS-11: one device whose history keeps failing does not hold back the connection's last success while the others are
     * synced: the run stays PARTIAL with its reason, the device says why. When no device gets its history, no success.
     */
    @Test
    void oneDeviceWhoseHistoryFailsDoesNotHoldBackTheLastSuccess() {
        secondDevice("h2");
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        syncService.syncConnection(connectionId);
        Instant first = connection().getLastSuccessfulSyncAt();
        writer.failFor.put("h1", new MetricSliceWriter.SliceFailedException(Failure.OWNERSHIP_LOST, null, "mapping gone", null, false, 0, 0));

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("PARTIAL", run.getStatus());
        assertEquals(run.getErrorMessage(), connection().getLastError(), "the reason stays visible");
        assertTrue(connection().getLastSuccessfulSyncAt().isAfter(first), "h2 got its history: the connection was synced");
        assertEquals(DataStatus.SYNC_FAILED, mappingOf("h1").getDataStatus());

        Instant second = connection().getLastSuccessfulSyncAt();
        writer.failFor.put("h2", new MetricSliceWriter.SliceFailedException(Failure.OWNERSHIP_LOST, null, "mapping gone", null, false, 0, 0));
        assertEquals("PARTIAL", syncService.syncConnection(connectionId).getStatus());
        assertEquals(second, connection().getLastSuccessfulSyncAt(), "no device got its history: no success");
    }

    /**
     * LS-09: once the connection has recovered (last_error cleared), its last failure stays readable for MSP staff, with
     * its time, status and reason, taken from the sync history. Customers never see it.
     */
    @Test
    void theLastFailureStaysReadableAfterTheConnectionRecovers() throws Exception {
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        String customer = "Bearer " + jwt.generateToken("customer@test.com", "ROLE_CUSTOMER_ADMIN", tenant);
        String url = "/api/v1/providers/" + connectionId;
        syncService.syncConnection(connectionId);
        mockMvc.perform(get(url).header("Authorization", admin)).andExpect(jsonPath("$.lastFailure").isEmpty());

        provider.failHosts = true;
        ProviderSyncRun failed = syncService.syncConnection(connectionId);
        provider.failHosts = false;
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus()); // recovered

        MvcResult r = mockMvc.perform(get(url).header("Authorization", admin))
                .andExpect(jsonPath("$.lastError").isEmpty())
                .andExpect(jsonPath("$.lastFailure.status").value("FAILED"))
                .andExpect(jsonPath("$.lastFailure.message").value("Host sync failed: provider unreachable"))
                .andReturn();
        Instant at = Instant.parse(objectMapper.readTree(r.getResponse().getContentAsString()).get("lastFailure").get("at").asText());
        assertFalse(at.isBefore(failed.getStartedAt()), "the time of the failed run");
        assertTrue(at.isBefore(connection().getLastSuccessfulSyncAt()), "before the recovery");
        mockMvc.perform(get(url).header("Authorization", customer)).andExpect(jsonPath("$.lastFailure").doesNotExist());
    }

    /**
     * SD-11: when the connection has had no successful sync for over 15 minutes, its open alerts say they are not verified
     * since then, but still count: the last known problems are the best information there is during an outage.
     */
    @Test
    void openAlertsOfAConnectionWithoutASuccessFor15MinutesSayNotVerifiedButStillCount() throws Exception {
        syncService.syncConnection(connectionId); // e1 open
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        UUID e1 = alerts().get(0).getId();
        mockMvc.perform(get("/api/v1/monitoring/alerts").header("Authorization", admin))
                .andExpect(jsonPath("$[0].notVerified").value(false));

        Instant lastSuccess = Instant.now().minus(16, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("UPDATE provider_connections SET last_successful_sync_at = ? WHERE id = ?", java.sql.Timestamp.from(lastSuccess), connectionId);

        mockMvc.perform(get("/api/v1/monitoring/alerts").header("Authorization", admin))
                .andExpect(jsonPath("$[0].notVerified").value(true))
                .andExpect(jsonPath("$[0].lastVerifiedAt").value(lastSuccess.toString()));
        mockMvc.perform(get("/api/v1/monitoring/alerts/" + e1).header("Authorization", admin))
                .andExpect(jsonPath("$.notVerified").value(true));
        mockMvc.perform(get("/api/v1/monitoring/summary").header("Authorization", admin))
                .andExpect(jsonPath("$.openAlerts").value(1)); // still counted
    }

    /**
     * LS-13: a database error never reaches last_error, the run or its step errors with its SQL, table or column: they say
     * "Database error (ref x)" and the log has the details under the same ref, once.
     */
    @Test
    void aDatabaseErrorIsStoredAsARefNotAsItsSql(org.springframework.boot.test.system.CapturedOutput output) {
        syncService.syncConnection(connectionId);
        provider.alertFailure = new org.springframework.dao.DataIntegrityViolationException(
                "could not execute statement [insert into alerts (title) values (null)]",
                new java.sql.SQLException("NULL not allowed for column \"TITLE\"", "23502"));

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("PARTIAL", run.getStatus());
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^Alert sync failed: Database error \\(ref ([0-9a-f]{8})\\)$")
                .matcher(run.getErrorMessage());
        assertTrue(m.matches(), run.getErrorMessage());
        assertEquals(run.getErrorMessage(), connection().getLastError());
        List<String> stepErrors = asTenant(() -> errorRepository.findAll()).stream()
                .filter(e -> run.getId().equals(e.getSyncRunId())).map(e -> e.getErrorMessage()).toList();
        assertEquals(List.of("Database error (ref " + m.group(1) + ")"), stepErrors);
        assertTrue(output.getAll().contains("ref=" + m.group(1)), "the log has it under the same ref");
        assertTrue(output.getAll().contains("NULL not allowed for column"), "with its details");
    }

    /** LS-13: a bug (here a NullPointerException) says "Unexpected error (ref x)", not the code it failed in. */
    @Test
    void aBugIsStoredAsARefNotAsItsMessage() {
        provider.hostFailure = new NullPointerException("Cannot invoke \"java.util.Map.get(Object)\" because \"host\" is null");

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        assertEquals("FAILED", run.getStatus());
        assertTrue(run.getErrorMessage().matches("^Host sync failed: Unexpected error \\(ref [0-9a-f]{8}\\)$"), run.getErrorMessage());
        assertEquals(run.getErrorMessage(), connection().getLastError());
    }

    /**
     * A device whose history failed in the database shows customers no SQL in its data detail: the failure class, SQLSTATE
     * and a ref, the same ref as in the run's errors.
     */
    @Test
    void aDeviceWhoseHistoryFailedInTheDatabaseShowsNoSql() {
        java.sql.SQLException pg = new java.sql.SQLException("ERROR: deadlock detected\n  Detail: Process 1 waits for ShareLock on relation "
                + "device_metrics; SQL statement \"INSERT INTO device_metrics (device_id) VALUES ($1)\"", "40P01");
        writer.failFor.put("h1", new MetricSliceWriter.SliceFailedException(Failure.LOCK_CONFLICT, "40P01", pg.getMessage(),
                new org.springframework.dao.CannotAcquireLockException("lock", pg), false, 0, 0));

        ProviderSyncRun run = syncService.syncConnection(connectionId);

        String detail = deviceMapping().getDataDetail();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^Metric history failed: LOCK_CONFLICT \\(SQLSTATE 40P01\\): database error \\(ref ([0-9a-f]{8})\\)$").matcher(detail);
        assertTrue(m.matches(), detail);
        assertTrue(asTenant(() -> errorRepository.findAll()).stream()
                .filter(e -> run.getId().equals(e.getSyncRunId()) && "METRICS".equals(e.getErrorType()))
                .allMatch(e -> e.getErrorMessage().equals("Host h1: LOCK_CONFLICT (SQLSTATE 40P01): database error (ref " + m.group(1) + ")")));
    }

    // ── Zabbix data decisions (2026-10-22): PROB-11 severity changes, PROB-12 unacknowledge ──

    private static NormalizedAlert zabbixProblem(String eventId, String severity, String level, String label, boolean acknowledged) {
        return NormalizedAlert.builder().externalId(eventId).title("Problem " + eventId).severity(severity).providerSeverity(level)
                .providerSeverityLabel(label).status("OPEN").acknowledged(acknowledged).occurredAt(Instant.now()).source("FAKE").build();
    }

    private Alert alertOfEvent(String eventId) {
        return asTenant(() -> alertRepository.findByDeviceId(deviceId)).stream()
                .filter(a -> eventId.equals(a.getProviderObjectId())).findFirst().orElseThrow();
    }

    /**
     * PROB-11: Zabbix reports a problem's current severity, and an operator can change it. An open alert follows; a
     * resolved one keeps the severity it ended with.
     */
    @Test
    void anOpenAlertFollowsASeverityChangedInZabbix() {
        provider.alerts.put("h1", List.of(zabbixProblem("e1", "WARNING", "2", "Warning", false)));
        syncService.syncConnection(connectionId);
        assertEquals(com.mspportal.monitoring.enums.AlertSeverity.WARNING, alertOfEvent("e1").getSeverity());

        provider.alerts.put("h1", List.of(zabbixProblem("e1", "CRITICAL", "4", "High", false)));
        syncService.syncConnection(connectionId);

        Alert raised = alertOfEvent("e1");
        assertEquals(com.mspportal.monitoring.enums.AlertSeverity.CRITICAL, raised.getSeverity());
        assertEquals("4", raised.getProviderSeverity());
        assertEquals("High", raised.getProviderSeverityLabel());

        provider.alerts.remove("h1"); // e1 ends as CRITICAL
        syncService.syncConnection(connectionId);
        assertEquals(AlertStatus.RESOLVED, alertOfEvent("e1").getStatus());
        assertEquals(com.mspportal.monitoring.enums.AlertSeverity.CRITICAL, alertOfEvent("e1").getSeverity());
    }

    /**
     * PROB-12: an acknowledgement that came from Zabbix is withdrawn when Zabbix withdraws it (unacknowledge, 6.0+). One
     * made in the portal stays: the portal never writes back to Zabbix, so Zabbix not having it says nothing.
     */
    @Test
    void anAcknowledgementFromZabbixIsWithdrawnWithItButOneFromThePortalStays() throws Exception {
        provider.alerts.put("h1", List.of(zabbixProblem("e1", "WARNING", "2", "Warning", true), zabbixProblem("e2", "WARNING", "2", "Warning", false)));
        syncService.syncConnection(connectionId);
        assertEquals(AlertStatus.ACKNOWLEDGED, alertOfEvent("e1").getStatus());
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        mockMvc.perform(patch("/api/v1/monitoring/alerts/" + alertOfEvent("e2").getId() + "/acknowledge").header("Authorization", admin))
                .andExpect(status().isOk());

        provider.alerts.put("h1", List.of(zabbixProblem("e1", "WARNING", "2", "Warning", false), zabbixProblem("e2", "WARNING", "2", "Warning", false)));
        syncService.syncConnection(connectionId);

        Alert e1 = alertOfEvent("e1");
        assertEquals(AlertStatus.OPEN, e1.getStatus(), "Zabbix withdrew its acknowledgement");
        assertNull(e1.getAcknowledgedAt());
        assertNull(e1.getAcknowledgedBy());
        assertEquals(AlertStatus.ACKNOWLEDGED, alertOfEvent("e2").getStatus(), "acknowledged in the portal: kept");
    }

    // ── Normalisation and ID mapping (2026-10-22): a host is one device, however often it is synced or imported ──

    /** Devices of this test's tenant, counted in SQL: the H2 database keeps every test's rows, each under its own tenant. */
    private int deviceCount() {
        return jdbc.queryForObject("SELECT count(*) FROM devices WHERE tenant_id = ?", Integer.class, tenant);
    }

    private int deviceMappings(String hostId) {
        return jdbc.queryForObject("SELECT count(*) FROM provider_resource_mappings WHERE tenant_id = ? AND resource_type = 'DEVICE' "
                + "AND external_resource_id = ?", Integer.class, tenant, hostId);
    }

    private List<UUID> devicesWithAlert(String eventId) {
        return jdbc.queryForList("SELECT device_id FROM alerts WHERE tenant_id = ? AND provider_object_id = ?", UUID.class, tenant, eventId);
    }

    /** Import Devices as an MSP admin of this tenant; the request names hosts only, the provider gives the rest. */
    private org.springframework.test.web.servlet.ResultActions importHosts(UUID connection, String... hostIds) throws Exception {
        String request = objectMapper.writeValueAsString(Map.of("providerConnectionId", connection, "siteId", siteId,
                "resources", List.of(hostIds).stream().map(id -> Map.of("externalId", id)).toList()));
        return mockMvc.perform(post("/api/v1/monitoring/devices/import")
                .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant))
                .contentType(MediaType.APPLICATION_JSON).content(request)).andExpect(status().isOk());
    }

    /**
     * A second connection of this tenant. The H2 database is not emptied between tests, so every caller passes URLs of
     * its own: a host of another test on the same URL would make the ownership check refuse the import.
     */
    private UUID secondConnection(String ourUrl, String itsUrl) {
        asTenant(() -> {
            ProviderConnection c = connectionRepository.findById(connectionId).orElseThrow();
            c.setBaseUrl(ourUrl);
            c.setDisplayName("First");
            return connectionRepository.save(c);
        });
        return asTenant(() -> {
            ProviderConnection c = new ProviderConnection();
            c.setProviderType(ProviderType.MONITORING);
            c.setProviderName("FAKE");
            c.setStatus(ProviderStatus.CONNECTED);
            c.setEnabled(true);
            c.setDisplayName("Second");
            c.setBaseUrl(itsUrl);
            return connectionRepository.save(c).getId();
        });
    }

    /** P-01: an imported host stays one device, one mapping and one alert per problem through the syncs that follow. */
    @Test
    void importThenTwoSyncsKeepOneDevicePerHost() throws Exception {
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        provider.alerts.put("h2", List.of(problem("e2", "OPEN")));
        importHosts(connectionId, "h2").andExpect(jsonPath("$.newlyCreated").value(1)); // the import runs a sync as well

        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());
        assertEquals("COMPLETED", syncService.syncConnection(connectionId).getStatus());

        assertEquals(2, deviceCount(), "h1 from setUp and h2");
        assertEquals(1, deviceMappings("h2"));
        assertEquals(1, devicesWithAlert("e2").size());
    }

    /** P-04: a host listed twice in one import request becomes one device; the second entry finds the first one's mapping. */
    @Test
    void aHostListedTwiceInOneImportBecomesOneDevice() throws Exception {
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));

        importHosts(connectionId, "h2", "h2")
                .andExpect(jsonPath("$.newlyCreated").value(1))
                .andExpect(jsonPath("$.alreadyImported").value(1));

        assertEquals(2, deviceCount());
        assertEquals(1, deviceMappings("h2"));
    }

    /**
     * M-03: a problem whose trigger spans two hosts is listed under both. It is one alert, and it stays on the device it was
     * first attached to. Which device that is follows the provider's map order: not asserted, as no rule decides it yet.
     */
    @Test
    void aProblemOnTwoHostsIsOneAlert() {
        UUID db = secondDevice("h2");
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        provider.alerts.put("h2", List.of(problem("e1", "OPEN"))); // setUp lists e1 under h1 already

        syncService.syncConnection(connectionId);
        List<UUID> first = devicesWithAlert("e1");
        syncService.syncConnection(connectionId);

        assertEquals(1, first.size(), "one alert, not one per host");
        assertTrue(List.of(deviceId, db).contains(first.get(0)));
        assertEquals(first, devicesWithAlert("e1"), "the next sync neither adds one nor moves it");
    }

    /** M-06: a hostid is unique on its Zabbix server only: the same hostid on another server is another host. */
    @Test
    void theSameHostIdOnAnotherServerIsAnotherDevice() throws Exception {
        String run = UUID.randomUUID().toString();
        UUID other = secondConnection("http://zbx-a-" + run + ".test", "http://zbx-b-" + run + ".test");

        importHosts(other, "h1").andExpect(jsonPath("$.newlyCreated").value(1));

        assertEquals(2, deviceCount());
        assertEquals(2, deviceMappings("h1"), "one per connection");
    }

    /**
     * M-07: two connections of one tenant to the same server (its URL written differently) see the same hosts. A host that
     * one connection monitors is refused to the other, which says through which connection it is monitored.
     */
    @Test
    void aSecondConnectionToTheSameServerDoesNotDuplicateAHost() throws Exception {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        UUID other = secondConnection(server + "/", server.toUpperCase() + "/api_jsonrpc.php");

        importHosts(other, "h1")
                .andExpect(jsonPath("$.newlyCreated").value(0))
                .andExpect(jsonPath("$.rejected[0].reason").value("Host is already monitored through connection 'First' of this tenant"));

        assertEquals(1, deviceCount(), "h1 is already a device through the first connection");
    }

    /** h1 left the first connection's scope (STALE, its device kept) and 'Second', on the same server, sees it now. */
    private UUID hostGoneToSecond() {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        UUID second = secondConnection(server, server + "/");
        syncService.syncConnection(connectionId);
        leaveScope("h1");
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1")); // the fake shows every connection the same hosts
        return second;
    }

    private ProviderResourceMapping linkOn(UUID connection, ProviderResourceType type, String externalId) {
        return asTenant(() -> mappingRepository.findByProviderConnectionIdAndResourceTypeAndExternalResourceId(connection, type, externalId).orElseThrow());
    }

    /** What import did before a lost device moved with its host: a second device, linked through {@code connection}. */
    private UUID duplicateOn(UUID connection, String hostId) {
        UUID id = asTenant(() -> {
            Device d = new Device();
            d.setSiteId(siteId);
            d.setHostname("web-01");
            d.setDeviceType(DeviceType.SERVER);
            d.setStatus(DeviceStatus.ONLINE);
            return deviceRepository.saveAndFlush(d).getId();
        });
        TenantContext.setCurrentTenant(tenant);
        try {
            mappingService.upsert(connection, ProviderResourceType.DEVICE, hostId, null, id);
        } finally {
            TenantContext.clear();
        }
        return id;
    }

    /**
     * M-07, option A': within a tenant the week a lost host is kept does not apply, as the data stays with the same customer.
     * A host gone from one connection's scope is imported through another connection at once, and its device goes with it:
     * a second device would split the chart, the alerts and the tickets of one machine. When the host shows up again on
     * the first connection, nothing there takes it back.
     */
    @Test
    void aHostMovedToAnotherConnectionIsImportedThereAndNotTakenBack() throws Exception {
        UUID second = hostGoneToSecond();

        importHosts(second, "h1").andExpect(jsonPath("$.newlyCreated").value(0)).andExpect(jsonPath("$.updated").value(1));
        syncService.syncConnection(connectionId); // h1 is back on the first connection

        assertEquals(1, deviceCount(), "the same device goes on");
        assertEquals(1, deviceMappings("h1"), "moved, not copied: the metric writer refuses a device linked twice");
        ProviderResourceMapping link = linkOn(second, ProviderResourceType.DEVICE, "h1");
        assertEquals(deviceId, link.getInternalResourceId());
        assertEquals(MappingSyncStatus.SYNCED, link.getSyncStatus());
        assertEquals(DeviceStatus.ONLINE, asTenant(() -> deviceRepository.findById(deviceId).orElseThrow()).getStatus());
    }

    /** Moved back and forth, a host stays one device, one link and one alert: however often a group moves, nothing is added. */
    @Test
    void aHostMovedBackAndForthStaysOneDevice() throws Exception {
        UUID second = hostGoneToSecond();
        UUID alert = alerts().get(0).getId();
        UUID to = second;
        for (int move = 1; move <= 6; move++) {
            importHosts(to, "h1").andExpect(jsonPath("$.newlyCreated").value(0)).andExpect(jsonPath("$.updated").value(1));

            assertEquals(1, deviceCount(), "move " + move);
            assertEquals(1, deviceMappings("h1"), "move " + move);
            assertEquals(deviceId, linkOn(to, ProviderResourceType.DEVICE, "h1").getInternalResourceId(), "move " + move);
            assertEquals(List.of(alert), alerts().stream().map(Alert::getId).toList(), "move " + move);
            assertEquals(to, alerts().get(0).getProviderConnectionId(), "move " + move);

            provider.hosts.removeIf(h -> h.getExternalId().equals("h1")); // gone from this connection's scope too
            syncService.syncConnection(to);
            assertEquals(MappingSyncStatus.STALE, linkOn(to, ProviderResourceType.DEVICE, "h1").getSyncStatus(), "move " + move);
            provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1"));
            to = to.equals(second) ? connectionId : second;
        }
    }

    /** The chart goes on from where it stopped, and the device stays in its site: moving a group must not regroup its devices. */
    @Test
    void aMovedHostKeepsItsSiteAndItsMetricCursor() throws Exception {
        UUID second = hostGoneToSecond();
        Instant cursor = Instant.now().minus(30, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MINUTES);
        jdbc.update("UPDATE provider_resource_mappings SET metrics_synced_until = ? WHERE id = ?", java.sql.Timestamp.from(cursor), mappingOf("h1").getId());
        UUID elsewhere = asTenant(() -> {
            Site site = new Site();
            site.setName("Elsewhere");
            site.setStatus(SiteStatus.ACTIVE);
            return siteRepository.save(site).getId();
        });
        writer.slices.clear();

        assertEquals(1, importInto(second, elsewhere, "h1").get("updated").asInt());

        assertEquals(siteId, asTenant(() -> deviceRepository.findById(deviceId).orElseThrow()).getSiteId());
        assertEquals(cursor, linkOn(second, ProviderResourceType.DEVICE, "h1").getMetricsSyncedUntil());
        assertTrue(writer.slices.stream().anyMatch(s -> s.connectionId().equals(second) && s.deviceId().equals(deviceId)
                && cursor.equals(s.expected())), "the next slice starts at the old cursor");
    }

    /**
     * A connection follows the problems it has a link for. Left behind, the links would raise the open problem again as a
     * second alert, and the first one would stay open for good.
     */
    @Test
    void theAlertsOfAMovedHostMoveWithItAndCloseThroughTheNewConnection() throws Exception {
        UUID second = hostGoneToSecond();
        UUID alert = alerts().get(0).getId();

        importHosts(second, "h1"); // runs a sync of 'Second', which lists e1

        assertEquals(1, alerts().size(), "the same alert, not a second one");
        assertEquals(second, alerts().get(0).getProviderConnectionId());
        assertEquals(alert, linkOn(second, ProviderResourceType.ALERT, "e1").getInternalResourceId());

        provider.alerts.remove("h1"); // the problem ended
        syncService.syncConnection(second);

        assertEquals(AlertStatus.RESOLVED, alerts().get(0).getStatus());
    }

    /** A run of the old connection in flight has the link in its lists and would save it back over the move (as D5, deleting a device). */
    @Test
    void aHostDoesNotMoveWhileASyncOfTheOldConnectionIsRunning() throws Exception {
        UUID second = hostGoneToSecond();
        jdbc.update("UPDATE provider_connections SET sync_lease_owner = ?, sync_lease_until = ? WHERE id = ?",
                UUID.randomUUID(), java.sql.Timestamp.from(Instant.now().plus(3, ChronoUnit.MINUTES)), connectionId);

        importHosts(second, "h1").andExpect(jsonPath("$.updated").value(0))
                .andExpect(jsonPath("$.rejected[0].reason").value("A sync of 'First' is running; try again in a few seconds."));
        assertEquals(deviceId, mappingOf("h1").getInternalResourceId(), "still on the first connection");
        assertEquals(1, deviceCount());

        // the run died: its lease ran out
        jdbc.update("UPDATE provider_connections SET sync_lease_until = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minus(1, ChronoUnit.MINUTES)), connectionId);
        importHosts(second, "h1").andExpect(jsonPath("$.updated").value(1));
    }

    /** One customer's history never follows a host to another: after its week the other tenant starts a device of its own. */
    @Test
    void anotherTenantsLostDeviceIsNeverMovedHere() throws Exception {
        syncService.syncConnection(connectionId);
        OtherTenant other = otherTenantOnTheSameServer();
        leaveScope("h1");
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1"));
        lastSeen(mappingOf("h1").getId(), daysAgo(7, 1));

        importAs(other, "h1").andExpect(jsonPath("$.newlyCreated").value(1)).andExpect(jsonPath("$.updated").value(0));

        assertNotEquals(deviceId, mappingOf(other, "h1").getInternalResourceId());
        assertEquals(deviceId, mappingOf("h1").getInternalResourceId(), "the first tenant's link stays");
    }

    /** M-06 again: a hostid means nothing on another server, so a device lost there stays where it is. */
    @Test
    void aHostLostOnAnotherServerIsNotMovedHere() throws Exception {
        String run = UUID.randomUUID().toString();
        UUID other = secondConnection("http://zbx-a-" + run + ".test", "http://zbx-b-" + run + ".test");
        syncService.syncConnection(connectionId);
        leaveScope("h1");
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1"));

        importHosts(other, "h1").andExpect(jsonPath("$.newlyCreated").value(1));

        assertEquals(2, deviceCount());
        assertEquals(deviceId, mappingOf("h1").getInternalResourceId());
    }

    /**
     * A connection has one row per host and per problem (uq_provider_resource_mapping). What the new connection still has of
     * the host is older than what moves in: the link of a device deleted since, the link of a problem left by it.
     */
    @Test
    void whatTheNewConnectionStillHadOfTheHostMakesWay() throws Exception {
        UUID second = hostGoneToSecond();
        UUID alert = alerts().get(0).getId();
        UUID gone = duplicateOn(second, "h1");
        UUID oldAlert = asTenant(() -> {
            Alert a = new Alert();
            a.setDeviceId(gone);
            a.setType("FAKE");
            a.setSeverity(AlertSeverity.CRITICAL);
            a.setTitle("Problem e1");
            a.setStatus(AlertStatus.OPEN);
            return alertRepository.saveAndFlush(a).getId();
        });
        TenantContext.setCurrentTenant(tenant);
        try {
            mappingService.upsert(second, ProviderResourceType.ALERT, "e1", "h1", oldAlert);
        } finally {
            TenantContext.clear();
        }
        jdbc.update("DELETE FROM devices WHERE id = ?", gone);

        importHosts(second, "h1").andExpect(jsonPath("$.updated").value(1)).andExpect(jsonPath("$.failed").value(0));

        assertEquals(deviceId, linkOn(second, ProviderResourceType.DEVICE, "h1").getInternalResourceId());
        assertEquals(alert, linkOn(second, ProviderResourceType.ALERT, "e1").getInternalResourceId());
        assertEquals(1, alerts().size());
    }

    /** A connection with a device of its own for the host keeps it: a device another connection lost does not replace it. */
    @Test
    void aConnectionWithItsOwnDeviceForTheHostKeepsIt() throws Exception {
        UUID second = hostGoneToSecond();
        UUID own = duplicateOn(second, "h1");
        jdbc.update("UPDATE provider_resource_mappings SET sync_status = 'STALE' WHERE internal_resource_id = ?", own);

        assertEquals("IN_PORTAL", candidates(second, admin()).get("h1").get("status").asText());
        importHosts(second, "h1").andExpect(jsonPath("$.alreadyImported").value(1));

        assertEquals(own, linkOn(second, ProviderResourceType.DEVICE, "h1").getInternalResourceId());
        assertEquals(deviceId, mappingOf("h1").getInternalResourceId(), "the lost one stays where it is");
    }

    /** Two connections lost the host (a duplicate from before): the device that saw it last goes on, the other stays as it is. */
    @Test
    void theDeviceThatSawTheHostLastIsTheOneThatMoves() throws Exception {
        UUID second = hostGoneToSecond();
        String url = connection().getBaseUrl();
        UUID third = secondConnection(url, url);
        UUID newer = duplicateOn(third, "h1");
        jdbc.update("UPDATE provider_resource_mappings SET sync_status = 'STALE' WHERE internal_resource_id = ?", newer);
        lastSeen(mappingOf("h1").getId(), daysAgo(1, 0));

        importHosts(second, "h1").andExpect(jsonPath("$.updated").value(1));

        assertEquals(newer, linkOn(second, ProviderResourceType.DEVICE, "h1").getInternalResourceId());
        assertEquals(deviceId, mappingOf("h1").getInternalResourceId(), "the older one stays on its connection");
    }

    // ── Import candidates (2026-10-30): the Import Devices dialog shows what import will do with each host ──

    /** The import candidates of a connection, asked as {@code token}, by host id. */
    private Map<String, JsonNode> candidates(UUID connection, String token) throws Exception {
        JsonNode list = objectMapper.readTree(mockMvc.perform(get("/api/v1/monitoring/devices/import-candidates")
                        .param("providerConnectionId", connection.toString()).header("Authorization", token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        Map<String, JsonNode> byHost = new HashMap<>();
        list.forEach(c -> byHost.put(c.get("externalId").asText(), c));
        return byHost;
    }

    /**
     * The dialog worked out "in the portal" from the chosen connection's own links: a host monitored through another
     * connection of the tenant showed as New, ticked, and import then refused it. The answer now comes from the rules import
     * applies, and each status is checked against what import does with that host.
     */
    @Test
    void importCandidatesSayWhatImportWillDoWithEachHost() throws Exception {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        UUID second = secondConnection(server, server + "/");
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        syncService.syncConnection(connectionId); // h1 is monitored through 'First'

        Map<String, JsonNode> first = candidates(connectionId, admin());
        assertEquals("IN_PORTAL", first.get("h1").get("status").asText());
        assertEquals(siteId.toString(), first.get("h1").get("siteId").asText());
        assertEquals("NEW", first.get("h2").get("status").asText());
        Map<String, JsonNode> other = candidates(second, admin());
        assertEquals("BLOCKED", other.get("h1").get("status").asText());
        String reason = other.get("h1").get("reason").asText();
        assertEquals("Host is already monitored through connection 'First' of this tenant", reason);
        assertEquals("NEW", other.get("h2").get("status").asText());

        importHosts(second, "h1").andExpect(jsonPath("$.newlyCreated").value(0)).andExpect(jsonPath("$.rejected[0].reason").value(reason));
        importHosts(connectionId, "h1").andExpect(jsonPath("$.alreadyImported").value(1));
        importHosts(second, "h2").andExpect(jsonPath("$.newlyCreated").value(1));
        assertEquals("BLOCKED", candidates(connectionId, admin()).get("h2").get("status").asText(), "h2 is now Second's");
    }

    /**
     * A duplicate from before devices moved with their host: the old connection keeps its device, STALE, and can neither
     * import the host nor take it back when it shows up there again. The first device stays UNKNOWN saying why, in a text
     * shown to customers, so it names no connection.
     */
    @Test
    void aHostMonitoredThroughAnotherConnectionIsBlockedWhereItsOldDeviceStays() throws Exception {
        UUID second = hostGoneToSecond();
        duplicateOn(second, "h1");

        JsonNode h1 = candidates(connectionId, admin()).get("h1");
        assertEquals("BLOCKED", h1.get("status").asText(), "not IN_PORTAL: its link is STALE and 'Second' monitors the host");
        assertEquals("Host is already monitored through connection 'Second' of this tenant", h1.get("reason").asText());
        importHosts(connectionId, "h1").andExpect(jsonPath("$.rejected[0].reason").value(h1.get("reason").asText()));

        syncService.syncConnection(connectionId); // h1 is back on the first connection
        ProviderResourceMapping first = mappingOf("h1");
        assertEquals(MappingSyncStatus.STALE, first.getSyncStatus(), "not taken back from the connection monitoring it");
        assertEquals("Host is monitored through another connection", first.getDataDetail());
        assertEquals(DeviceStatus.UNKNOWN, asTenant(() -> deviceRepository.findById(deviceId).orElseThrow()).getStatus());
        assertEquals(2, deviceCount(), "the first device stays, no longer monitored");
    }

    /** The dialog says which device moves here, from where and in which site; the status is checked against what import does. */
    @Test
    void importCandidatesShowTheDeviceThatWillMoveHere() throws Exception {
        UUID second = hostGoneToSecond();

        JsonNode h1 = candidates(second, admin()).get("h1");
        assertEquals("MOVES_HERE", h1.get("status").asText());
        assertEquals(siteId.toString(), h1.get("siteId").asText());
        assertEquals("Moves here from 'First' with its history", h1.get("reason").asText());
        assertEquals(2, syncService.syncConnection(second).getHostsNotImported(), "h1 needs the import too, as does x9");

        importHosts(second, "h1").andExpect(jsonPath("$.updated").value(1));

        assertEquals("IN_PORTAL", candidates(second, admin()).get("h1").get("status").asText());
        assertEquals("BLOCKED", candidates(connectionId, admin()).get("h1").get("status").asText(), "'Second' monitors it now");
    }

    /** Another tenant's host is blocked with the reason import gives, until the week it is kept for is over. */
    @Test
    void anotherTenantsHostIsBlockedUntilItsWeekIsOver() throws Exception {
        syncService.syncConnection(connectionId);
        OtherTenant other = otherTenantOnTheSameServer();
        assertEquals("Host is already monitored by tenant " + tenant,
                candidates(other.connection(), other.token()).get("h1").get("reason").asText());
        leaveScope("h1");
        provider.hosts.add(host("h1", "web-01", "ONLINE", "10.0.0.1"));
        assertEquals("BLOCKED", candidates(other.connection(), other.token()).get("h1").get("status").asText(), "kept for a week");
        lastSeen(mappingOf("h1").getId(), daysAgo(7, 1));
        assertEquals("NEW", candidates(other.connection(), other.token()).get("h1").get("status").asText());
    }

    /** MSP work on the tenant's own enabled connection, and the browser gets the host summary only. */
    @Test
    void importCandidatesAreMspWorkOnTheTenantsOwnEnabledConnection() throws Exception {
        subscribe(FeatureKey.MONITORING_BASIC); // a missing plan would refuse customers first, whatever the role
        String url = "/api/v1/monitoring/devices/import-candidates";
        String id = connectionId.toString();
        provider.calls.set(0);
        for (String role : List.of("ROLE_CUSTOMER_ADMIN", "ROLE_CUSTOMER_USER")) {
            mockMvc.perform(get(url).param("providerConnectionId", id)
                            .header("Authorization", "Bearer " + jwt.generateToken("customer@test.com", role, tenant)))
                    .andExpect(status().isForbidden());
        }
        mockMvc.perform(get(url).param("providerConnectionId", id)
                        .header("Authorization", "Bearer " + jwt.generateToken("admin@other.com", "ROLE_PLATFORM_ADMIN", "other-" + tenant)))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE provider_connections SET enabled = false WHERE id = ?", connectionId);
        mockMvc.perform(get(url).param("providerConnectionId", id).header("Authorization", admin())).andExpect(status().isConflict());
        assertEquals(0, provider.calls.get(), "nothing reached the provider");

        jdbc.update("UPDATE provider_connections SET enabled = true WHERE id = ?", connectionId);
        JsonNode raw = candidates(connectionId, admin()).get("h1").get("rawProperties");
        assertEquals("10.0.0.1", raw.get("ipAddress").asText());
        raw.fieldNames().forEachRemaining(name -> assertTrue(Set.of("ipAddress", "status", "monitored").contains(name), name + " reached the browser"));
    }

    /**
     * Providers said "N hosts are not in the portal yet: use Import Devices" for hosts another connection monitors, which
     * import refuses. The count is the hosts import would create: the NEW ones of the dialog.
     */
    @Test
    void theHostsLeftToImportAreTheOnesImportWouldCreate() throws Exception {
        String server = "http://zbx-" + UUID.randomUUID() + ".test";
        UUID second = secondConnection(server, server + "/");
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        syncService.syncConnection(connectionId); // h1 is monitored through 'First'; h2 is in no device

        ProviderSyncRun run = syncService.syncConnection(second);

        assertEquals(1, run.getHostsNotImported(), "h2 only: h1 is in the portal through 'First'");
        assertEquals(1, candidates(second, admin()).values().stream().filter(c -> "NEW".equals(c.get("status").asText())).count());
    }

    /**
     * M-09: the mapping key is the hostid, not the name. A host deleted in Zabbix and created again under the same name has
     * a new hostid: the old device goes UNKNOWN and keeps its data, the new host is imported as a second device.
     */
    @Test
    void aHostRecreatedInZabbixIsANewDevice() throws Exception {
        syncService.syncConnection(connectionId); // h1 is "web-01"
        provider.hosts.clear();
        provider.hosts.add(host("h7", "web-01", "ONLINE", "10.0.0.1"));
        syncService.syncConnection(connectionId);

        importHosts(connectionId, "h7").andExpect(jsonPath("$.newlyCreated").value(1));

        assertEquals(MappingSyncStatus.STALE, mappingOf("h1").getSyncStatus());
        assertEquals(DeviceStatus.UNKNOWN, asTenant(() -> deviceRepository.findById(deviceId).orElseThrow()).getStatus());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM devices WHERE tenant_id = ? AND hostname = 'web-01'", Integer.class, tenant));
    }

    /** Devices E5: a host renamed in the provider is renamed in the portal, its display name too (the ticket form shows that one). */
    @Test
    void aHostRenamedInTheProviderIsRenamedEverywhere() throws Exception {
        provider.hosts.add(host("h2", "db-01", "ONLINE", "10.0.0.2"));
        importInto(siteId, "h2");
        provider.hosts.removeIf(h -> h.getExternalId().equals("h2"));
        provider.hosts.add(host("h2", "db-primary", "ONLINE", "10.0.0.2"));

        syncService.syncConnection(connectionId);

        Device renamed = asTenant(() -> deviceRepository.findById(mappingOf("h2").getInternalResourceId()).orElseThrow());
        assertEquals("db-primary", renamed.getHostname());
        assertEquals("db-primary", renamed.getDisplayName());
    }

    // ── PROB-10 (2026-10-23): a problem Zabbix suppresses (maintenance, or by hand) is marked, and counted as before ──

    private static NormalizedAlert suppressed(NormalizedAlert problem) {
        problem.setSuppressed(true);
        return problem;
    }

    /** The mark follows Zabbix on every sync, both ways, not only when the alert is created. */
    @Test
    void aProblemSuppressedInZabbixIsMarkedUntilZabbixLiftsIt() {
        provider.alerts.put("h1", List.of(suppressed(problem("e1", "OPEN"))));
        syncService.syncConnection(connectionId);
        assertTrue(alertOfEvent("e1").isProviderSuppressed(), "marked when the alert is created");

        provider.alerts.put("h1", List.of(problem("e1", "OPEN"))); // the maintenance is over
        syncService.syncConnection(connectionId);
        assertFalse(alertOfEvent("e1").isProviderSuppressed());

        provider.alerts.put("h1", List.of(suppressed(problem("e1", "OPEN")))); // an operator suppresses it later
        syncService.syncConnection(connectionId);
        assertTrue(alertOfEvent("e1").isProviderSuppressed());
    }

    /** R1-T1: the API says so while the alert is open, the counts do not change, and a resolved alert says nothing. */
    @Test
    void aSuppressedProblemIsMarkedAndCountedAsUsual() throws Exception {
        provider.alerts.put("h1", List.of(suppressed(problem("e1", "OPEN"))));
        syncService.syncConnection(connectionId);
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        UUID id = alertOfEvent("e1").getId();

        mockMvc.perform(get("/api/v1/monitoring/alerts/" + id).header("Authorization", admin))
                .andExpect(jsonPath("$.suppressed").value(true));
        mockMvc.perform(get("/api/v1/monitoring/summary").header("Authorization", admin))
                .andExpect(jsonPath("$.openAlerts").value(1));

        provider.alerts.put("h1", List.of(suppressed(problem("e1", "RESOLVED")))); // it ends while still suppressed
        syncService.syncConnection(connectionId);
        mockMvc.perform(get("/api/v1/monitoring/alerts/" + id).header("Authorization", admin))
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.suppressed").value(false));
    }

    /**
     * R1-T2: the problems of a missing host are not read while it is gone, so its mark is the one it had then. The API
     * leaves it out; the host missing note already says the alert cannot be confirmed, and it is not counted.
     */
    @Test
    void theSuppressedMarkOfAMissingHostIsNotShown() throws Exception {
        provider.alerts.put("h1", List.of(suppressed(problem("e1", "OPEN"))));
        syncService.syncConnection(connectionId);
        leaveScope("h1");
        assertTrue(alertOfEvent("e1").isProviderSuppressed(), "the stored mark stays as it was");
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);

        mockMvc.perform(get("/api/v1/monitoring/alerts/" + alertOfEvent("e1").getId()).header("Authorization", admin))
                .andExpect(jsonPath("$.hostMissing").value(true))
                .andExpect(jsonPath("$.suppressed").value(false));
        mockMvc.perform(get("/api/v1/monitoring/summary").header("Authorization", admin))
                .andExpect(jsonPath("$.openAlerts").value(0))
                .andExpect(jsonPath("$.unverifiedAlerts").value(1));
    }

    // ── Dashboard integration (2026-10-23): React reads normalised data from the backend, never from the provider ──

    /**
     * S-04: the calls that reach the provider (Test Health, discover, import) are MSP work. A customer gets 403 even with a
     * plan that has monitoring, which lets it read the devices, and the provider is not asked.
     */
    @Test
    void aCustomerCannotReachTheProviderThroughThePortal() throws Exception {
        Plan plan = new Plan();
        plan.setName("S04_" + UUID.randomUUID());
        plan.setFeatures(Set.of(FeatureKey.MONITORING_BASIC, FeatureKey.MONITORING_ADVANCED));
        Plan saved = planRepository.saveAndFlush(plan);
        asTenant(() -> {
            TenantSubscription sub = new TenantSubscription();
            sub.setTenantId(tenant);
            sub.setStatus(SubscriptionStatus.ACTIVE);
            sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
            sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
            sub.setPlan(saved);
            return subscriptionRepository.saveAndFlush(sub);
        });
        String importRequest = objectMapper.writeValueAsString(Map.of("providerConnectionId", connectionId,
                "resources", List.of(Map.of("externalId", "h1"))));
        provider.calls.set(0);

        for (String role : List.of("ROLE_CUSTOMER_ADMIN", "ROLE_CUSTOMER_USER")) {
            String token = "Bearer " + jwt.generateToken("customer@test.com", role, tenant);
            mockMvc.perform(get("/api/v1/monitoring/devices").header("Authorization", token))
                    .andExpect(status().isOk()); // the plan is not what stops the calls below
            mockMvc.perform(post("/api/v1/providers/" + connectionId + "/test").header("Authorization", token))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/v1/providers/" + connectionId + "/discover/DEVICE").header("Authorization", token))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post("/api/v1/monitoring/devices/import").header("Authorization", token)
                            .contentType(MediaType.APPLICATION_JSON).content(importRequest))
                    .andExpect(status().isForbidden());
        }

        assertEquals(0, provider.calls.get(), "nothing reached the provider");
    }

    /** N-03: the latest metric reaches React in the portal's own fields and units, with nothing of the provider's items. */
    @Test
    void theLatestMetricIsInTheNormalisedFieldsOnly() throws Exception {
        Instant at = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        asTenant(() -> {
            DeviceMetric m = new DeviceMetric();
            m.setDeviceId(deviceId);
            m.setCollectedAt(at);
            m.setMinuteBucket(at.truncatedTo(ChronoUnit.MINUTES));
            m.setCpuUsage(12.5);          // %
            m.setMemoryUsage(40.0);       // %
            m.setDiskUsage(55.0);         // %
            m.setNetworkIn(1_000_000L);   // bits per second
            m.setNetworkOut(250_000L);    // bits per second
            m.setUptimeSeconds(86_400L);  // seconds
            return metricRepository.saveAndFlush(m);
        });
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);

        String body = mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceId + "/metrics/latest").header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cpuUsage").value(12.5))
                .andExpect(jsonPath("$.memoryUsage").value(40.0))
                .andExpect(jsonPath("$.diskUsage").value(55.0))
                .andExpect(jsonPath("$.networkIn").value(1_000_000))
                .andExpect(jsonPath("$.networkOut").value(250_000))
                .andExpect(jsonPath("$.uptimeSeconds").value(86_400))
                .andReturn().getResponse().getContentAsString();

        Set<String> normalised = Set.of("id", "tenantId", "deviceId", "collectedAt", "cpuUsage", "memoryUsage", "diskUsage", "networkIn",
                "networkOut", "uptimeSeconds", "cpuMin", "cpuMax", "memoryMin", "memoryMax", "diskMin", "diskMax", "providerConnectionId", "syncRunId");
        Set<String> keys = new java.util.HashSet<>();
        objectMapper.readTree(body).fieldNames().forEachRemaining(keys::add);
        assertTrue(normalised.containsAll(keys), "fields beyond the normalised ones: " + keys);
        for (String providerWord : List.of("key_", "itemid", "hostid", "lastvalue", "lastclock", "units", "raw")) {
            assertFalse(body.contains("\"" + providerWord + "\""), providerWord + " in " + body);
        }
    }

    @Test
    void aDeviceSaysWhenItLastSentDataNotWhenItWasLastSynced() throws Exception {
        String admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        syncService.syncConnection(connectionId); // the host step: Last Synced is now
        String one = "/api/v1/monitoring/devices/" + deviceId;
        for (String path : List.of(one, one + "/detail")) {
            JsonNode device = objectMapper.readTree(mockMvc.perform(get(path).header("Authorization", admin))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            assertTrue(device.path("lastDataAt").isNull() || device.path("lastDataAt").isMissingNode(), "no data yet: " + path);
        }

        Instant newest = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS); // the device went quiet
        for (Instant at : List.of(newest.minus(5, ChronoUnit.MINUTES), newest)) {
            asTenant(() -> {
                DeviceMetric m = new DeviceMetric();
                m.setDeviceId(deviceId);
                m.setCollectedAt(at);
                m.setMinuteBucket(at.truncatedTo(ChronoUnit.MINUTES));
                m.setCpuUsage(10.0);
                return metricRepository.saveAndFlush(m);
            });
        }

        for (String path : List.of(one, one + "/detail", "/api/v1/monitoring/devices")) {
            JsonNode body = objectMapper.readTree(mockMvc.perform(get(path).header("Authorization", admin))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            JsonNode device = body.isArray() ? body.get(0) : body;
            assertEquals(newest, Instant.parse(device.path("lastDataAt").asText()), path);
            assertTrue(Instant.parse(device.path("lastSeenAt").asText()).isAfter(newest), "Last Synced stays the sync's time: " + path);
        }
    }

    /** Import Devices into {@code site} (null: no site); answers the import result. */
    private JsonNode importInto(UUID site, String... hostIds) throws Exception {
        return importInto(connectionId, site, hostIds);
    }

    private JsonNode importInto(UUID connection, UUID site, String... hostIds) throws Exception {
        Map<String, Object> request = new HashMap<>();
        request.put("providerConnectionId", connection);
        request.put("siteId", site);
        request.put("resources", List.of(hostIds).stream().map(id -> Map.of("externalId", id)).toList());
        return objectMapper.readTree(mockMvc.perform(post("/api/v1/monitoring/devices/import")
                        .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant))
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private UUID siteOfHost(String hostId) {
        return asTenant(() -> deviceRepository.findById(mappingOf(hostId).getInternalResourceId()).orElseThrow().getSiteId());
    }

    @Test
    void importingPutsEverySelectedHostInTheChosenSiteNewOrNot() throws Exception {
        provider.hosts.add(host("h2", "web-02", "ONLINE", "10.0.0.2")); // h1 is already a device, in siteId
        UUID branch = asTenant(() -> {
            Site site = new Site();
            site.setName("Branch");
            site.setStatus(SiteStatus.ACTIVE);
            return siteRepository.save(site).getId();
        });

        JsonNode first = importInto(branch, "h1", "h2");
        assertEquals(1, first.get("newlyCreated").asInt(), "h2 is created there");
        assertEquals(1, first.get("updated").asInt(), "h1 is moved there");
        assertEquals(0, first.get("alreadyImported").asInt());
        assertEquals(branch, siteOfHost("h1"));
        assertEquals(branch, siteOfHost("h2"));

        JsonNode again = importInto(branch, "h1");
        assertEquals(0, again.get("updated").asInt());
        assertEquals(1, again.get("alreadyImported").asInt(), "already in that site: unchanged");

        importInto(null, "h1");
        assertNull(siteOfHost("h1"), "no site takes it out of its site");
        assertEquals(branch, siteOfHost("h2"), "a host not selected keeps its site");
    }

    private UUID alertWith(AlertStatus status, Instant resolvedAt) {
        return asTenant(() -> {
            Alert a = new Alert();
            a.setDeviceId(deviceId);
            a.setType("TEST");
            a.setSeverity(AlertSeverity.WARNING);
            a.setTitle("alert " + status);
            a.setStatus(status);
            a.setResolvedAt(resolvedAt);
            return alertRepository.saveAndFlush(a).getId();
        });
    }

    private JsonNode getJson(String path) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get(path)
                        .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private static List<String> ids(JsonNode list) {
        List<String> ids = new ArrayList<>();
        list.forEach(a -> ids.add(a.get("id").asText()));
        return ids;
    }

    @Test
    void theAlertListFiltersByStatusNewestFirstAndShowsResolvedOnesOfTheLast30Days() throws Exception {
        UUID older = alertWith(AlertStatus.OPEN, null);
        UUID newer = alertWith(AlertStatus.OPEN, null);
        UUID acknowledged = alertWith(AlertStatus.ACKNOWLEDGED, null);
        UUID recent = alertWith(AlertStatus.RESOLVED, Instant.now().minus(1, ChronoUnit.DAYS));
        alertWith(AlertStatus.RESOLVED, Instant.now().minus(40, ChronoUnit.DAYS));

        JsonNode open = getJson("/api/v1/monitoring/alerts?status=OPEN");
        assertEquals(List.of(newer.toString(), older.toString()), ids(open), "open alerts, newest first");
        assertEquals("old-name", open.get(0).get("deviceName").asText(), "the list names the device");
        assertEquals(List.of(acknowledged.toString()), ids(getJson("/api/v1/monitoring/alerts?status=ACKNOWLEDGED")));
        assertEquals(List.of(recent.toString()), ids(getJson("/api/v1/monitoring/alerts?status=RESOLVED")), "resolved: the last 30 days only");

        JsonNode counts = getJson("/api/v1/monitoring/alerts/counts");
        assertEquals(2, counts.get("OPEN").asInt());
        assertEquals(1, counts.get("ACKNOWLEDGED").asInt());
        assertEquals(1, counts.get("RESOLVED").asInt());

        assertEquals(5, getJson("/api/v1/monitoring/alerts").size(), "no status: every alert, as the dashboard and pages expect");
    }

    // P1: while the portal can still read the provider, the provider says when a problem ended

    private org.springframework.test.web.servlet.ResultActions resolveInPortal(UUID alertId) throws Exception {
        return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/v1/monitoring/alerts/" + alertId + "/resolve")
                .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant)));
    }

    private void connectionLastSucceeded(Instant at) {
        asTenant(() -> {
            ProviderConnection c = connectionRepository.findById(connectionId).orElseThrow();
            c.setLastSuccessfulSyncAt(at);
            return connectionRepository.save(c);
        });
    }

    @Test
    void aProblemTheProviderStillReportsCannotBeResolvedInThePortal() throws Exception {
        syncService.syncConnection(connectionId); // e1 is OPEN in the provider

        resolveInPortal(alertOfEvent("e1").getId()).andExpect(status().isConflict());

        assertEquals(AlertStatus.OPEN, alertOfEvent("e1").getStatus());
    }

    @Test
    void aProblemThePortalCanNoLongerCheckCanBeResolvedByHand() throws Exception {
        syncService.syncConnection(connectionId);
        connectionLastSucceeded(Instant.now().minus(20, ChronoUnit.MINUTES)); // not verified
        resolveInPortal(alertOfEvent("e1").getId()).andExpect(status().isOk());
        assertEquals(AlertStatus.RESOLVED, alertOfEvent("e1").getStatus());

        UUID manual = alertWith(AlertStatus.OPEN, null); // no provider behind it
        resolveInPortal(manual).andExpect(status().isOk());
    }

    @Test
    void anAlertOfAMissingHostCanBeResolvedByHand() throws Exception {
        syncService.syncConnection(connectionId);
        leaveScope("h1"); // host missing: nothing can confirm its problem any more

        resolveInPortal(alertOfEvent("e1").getId()).andExpect(status().isOk());
    }

    @Test
    void aProblemResolvedByHandWhileUncheckedOpensAgainWhenTheProviderStillReportsIt() throws Exception {
        syncService.syncConnection(connectionId);
        connectionLastSucceeded(Instant.now().minus(20, ChronoUnit.MINUTES));
        resolveInPortal(alertOfEvent("e1").getId()).andExpect(status().isOk());

        syncService.syncConnection(connectionId); // the provider is read again and still reports e1

        Alert alert = alertOfEvent("e1");
        assertEquals(AlertStatus.OPEN, alert.getStatus());
        assertNull(alert.getResolvedAt());
        assertEquals(1, alerts().size(), "the same alert, not a second one");
    }

    @Test
    void aProblemThatEndsInTheProviderResolvesWithTheProvidersTime() {
        syncService.syncConnection(connectionId);
        Instant ended = Instant.now().minus(3, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        provider.alerts.put("h1", List.of(NormalizedAlert.builder().externalId("e1").title("Problem e1").severity("CRITICAL")
                .status("RESOLVED").occurredAt(Instant.now()).recoveredAt(ended).source("FAKE").build()));

        syncService.syncConnection(connectionId);

        assertEquals(AlertStatus.RESOLVED, alertOfEvent("e1").getStatus());
        assertEquals(ended, alertOfEvent("e1").getResolvedAt());
    }

    @Test
    void aProblemWhoseAlertWasDeletedGetsANewAlert() {
        syncService.syncConnection(connectionId);
        UUID gone = alertOfEvent("e1").getId();
        asTenant(() -> { alertRepository.deleteById(gone); return null; }); // as when its device was deleted

        syncService.syncConnection(connectionId); // e1 is still open in the provider

        Alert again = alertOfEvent("e1");
        assertNotEquals(gone, again.getId());
        assertEquals(AlertStatus.OPEN, again.getStatus());
    }

    // Alert test cases, high priority (2026-10-23)

    private org.springframework.test.web.servlet.ResultActions alertAction(UUID alertId, String action, String role) throws Exception {
        return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/v1/monitoring/alerts/" + alertId + "/" + action)
                .header("Authorization", "Bearer " + jwt.generateToken("someone@test.com", role, tenant)));
    }

    /** A plan for this test's tenant: customers pass the entitlement check, so only their role decides. */
    private void subscribe(FeatureKey... features) {
        Plan plan = new Plan();
        plan.setName("ALERTS_" + UUID.randomUUID());
        plan.setFeatures(Set.of(features));
        Plan saved = planRepository.saveAndFlush(plan);
        asTenant(() -> {
            TenantSubscription sub = new TenantSubscription();
            sub.setTenantId(tenant);
            sub.setStatus(SubscriptionStatus.ACTIVE);
            sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
            sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
            sub.setPlan(saved);
            return subscriptionRepository.saveAndFlush(sub);
        });
    }

    /** A7: a problem first read after it ended never was an open alert here. */
    @Test
    void aProblemAlreadyEndedWhenFirstReadMakesNoAlert() {
        provider.alerts.put("h1", List.of(problem("e9", "RESOLVED")));

        syncService.syncConnection(connectionId);

        assertEquals(0, alerts().size());
    }

    /** B7: acknowledging an alert does not keep it open once its problem ends. */
    @Test
    void anAcknowledgedAlertResolvesWhenItsProblemEnds() throws Exception {
        syncService.syncConnection(connectionId);
        alertAction(alertOfEvent("e1").getId(), "acknowledge", "ROLE_PLATFORM_ADMIN").andExpect(status().isOk());
        assertEquals(AlertStatus.ACKNOWLEDGED, alertOfEvent("e1").getStatus());
        provider.alerts.put("h1", List.of(problem("e1", "RESOLVED")));

        syncService.syncConnection(connectionId);

        assertEquals(AlertStatus.RESOLVED, alertOfEvent("e1").getStatus());
    }

    /** C6: an alert reopened by the sync takes the provider's acknowledgement, as a new one would. */
    @Test
    void aReopenedAlertTakesTheProvidersAcknowledgement() throws Exception {
        syncService.syncConnection(connectionId);
        connectionLastSucceeded(Instant.now().minus(20, ChronoUnit.MINUTES));
        resolveInPortal(alertOfEvent("e1").getId()).andExpect(status().isOk());
        provider.alerts.put("h1", List.of(NormalizedAlert.builder().externalId("e1").title("Problem e1").severity("CRITICAL")
                .status("OPEN").acknowledged(true).occurredAt(Instant.now()).source("FAKE").build()));

        syncService.syncConnection(connectionId);

        Alert alert = alertOfEvent("e1");
        assertEquals(AlertStatus.ACKNOWLEDGED, alert.getStatus());
        assertEquals("provider", alert.getAcknowledgedBy());
        assertNull(alert.getResolvedAt());
    }

    /** C10: a mapping whose alert is gone makes no alert for a problem that has ended. */
    @Test
    void aProblemThatEndedMakesNoAlertForAMappingWhoseAlertIsGone() {
        syncService.syncConnection(connectionId);
        UUID gone = alertOfEvent("e1").getId();
        asTenant(() -> { alertRepository.deleteById(gone); return null; });
        provider.alerts.put("h1", List.of(problem("e1", "RESOLVED")));

        syncService.syncConnection(connectionId);

        assertEquals(0, alerts().size());
    }

    /** G2, G3: a customer user only reads alerts; a customer admin acts on them under the same rule as the MSP. */
    @Test
    void customersActOnAlertsByRole() throws Exception {
        subscribe(FeatureKey.MONITORING_BASIC, FeatureKey.MONITORING_ALERTS);
        syncService.syncConnection(connectionId);
        UUID alert = alertOfEvent("e1").getId();

        alertAction(alert, "acknowledge", "ROLE_CUSTOMER_USER").andExpect(status().isForbidden());
        alertAction(alert, "resolve", "ROLE_CUSTOMER_USER").andExpect(status().isForbidden());
        assertEquals(AlertStatus.OPEN, alertOfEvent("e1").getStatus(), "a customer user changes nothing");

        alertAction(alert, "acknowledge", "ROLE_CUSTOMER_ADMIN").andExpect(status().isOk());
        alertAction(alert, "resolve", "ROLE_CUSTOMER_ADMIN").andExpect(status().isConflict()); // the provider still reports it
        connectionLastSucceeded(Instant.now().minus(20, ChronoUnit.MINUTES));
        alertAction(alert, "resolve", "ROLE_CUSTOMER_ADMIN").andExpect(status().isOk());
        assertEquals(AlertStatus.RESOLVED, alertOfEvent("e1").getStatus());
    }

    /** G5: the counts on the Alerts tabs are this tenant's only. */
    @Test
    void theAlertCountsAreTheTenantsOwn() throws Exception {
        alertWith(AlertStatus.OPEN, null);
        String other = "other-" + tenant;
        TenantContext.setCurrentTenant(other);
        try {
            Device device = new Device();
            device.setHostname("theirs");
            device.setDeviceType(DeviceType.SERVER);
            device.setStatus(DeviceStatus.ONLINE);
            UUID theirs = deviceRepository.saveAndFlush(device).getId();
            for (int i = 0; i < 2; i++) {
                Alert a = new Alert();
                a.setDeviceId(theirs);
                a.setType("TEST");
                a.setSeverity(AlertSeverity.CRITICAL);
                a.setTitle("theirs");
                a.setStatus(AlertStatus.OPEN);
                alertRepository.saveAndFlush(a);
            }
        } finally {
            TenantContext.clear();
        }

        assertEquals(1, getJson("/api/v1/monitoring/alerts/counts").get("OPEN").asInt());
        assertEquals(1, getJson("/api/v1/monitoring/alerts?status=OPEN").size());
    }

    // Alert test cases, medium priority (2026-10-23)

    private Alert alertById(UUID id) {
        return asTenant(() -> alertRepository.findById(id).orElseThrow());
    }

    /** B5: acknowledging an alert that has ended changes nothing. */
    @Test
    void acknowledgingAResolvedAlertChangesNothing() throws Exception {
        UUID ended = alertWith(AlertStatus.RESOLVED, Instant.now().minus(1, ChronoUnit.HOURS));

        alertAction(ended, "acknowledge", "ROLE_PLATFORM_ADMIN").andExpect(status().isOk());

        assertEquals(AlertStatus.RESOLVED, alertById(ended).getStatus());
        assertNull(alertById(ended).getAcknowledgedAt());
    }

    /** B6: resolving an alert again keeps the time it really ended. */
    @Test
    void resolvingAResolvedAlertAgainKeepsItsTime() throws Exception {
        UUID ended = alertWith(AlertStatus.RESOLVED, Instant.now().minus(1, ChronoUnit.HOURS));
        Instant when = alertById(ended).getResolvedAt();

        alertAction(ended, "resolve", "ROLE_PLATFORM_ADMIN").andExpect(status().isOk());

        assertEquals(AlertStatus.RESOLVED, alertById(ended).getStatus());
        assertEquals(when, alertById(ended).getResolvedAt());
    }

    /** B8: a trigger that fires again is a new problem in Zabbix (a new event), so a new alert; the ended one stays ended. */
    @Test
    void aTriggerFiringAgainIsANewAlert() {
        syncService.syncConnection(connectionId);
        provider.alerts.put("h1", List.of(problem("e1", "RESOLVED")));
        syncService.syncConnection(connectionId);
        provider.alerts.put("h1", List.of(problem("e2", "OPEN"))); // same trigger, next event

        syncService.syncConnection(connectionId);

        assertEquals(2, alerts().size());
        assertEquals(AlertStatus.RESOLVED, alertOfEvent("e1").getStatus());
        assertEquals(AlertStatus.OPEN, alertOfEvent("e2").getStatus());
    }

    /** F2: the Resolved tab holds 30 days: an alert resolved just inside them is listed, one just outside is not. */
    @Test
    void theResolvedTabEndsAtThirtyDays() throws Exception {
        UUID inside = alertWith(AlertStatus.RESOLVED, Instant.now().minus(Duration.ofDays(30).minusHours(1)));
        alertWith(AlertStatus.RESOLVED, Instant.now().minus(Duration.ofDays(30).plusHours(1)));

        assertEquals(List.of(inside.toString()), ids(getJson("/api/v1/monitoring/alerts?status=RESOLVED")));
        assertEquals(1, getJson("/api/v1/monitoring/alerts/counts").get("RESOLVED").asInt());
    }

    /** F3: resolved alerts come newest resolved first, not newest created first. */
    @Test
    void theResolvedTabIsOrderedByWhenAlertsEnded() throws Exception {
        UUID createdFirstEndedLast = alertWith(AlertStatus.RESOLVED, Instant.now().minus(1, ChronoUnit.HOURS));
        UUID createdLastEndedFirst = alertWith(AlertStatus.RESOLVED, Instant.now().minus(2, ChronoUnit.DAYS));

        assertEquals(List.of(createdFirstEndedLast.toString(), createdLastEndedFirst.toString()),
                ids(getJson("/api/v1/monitoring/alerts?status=RESOLVED")));
    }

    /** C7: a connection disabled a moment ago was checked a moment ago: its alerts are still the provider's to end. */
    @Test
    void aConnectionJustDisabledStillDecidesForItsAlerts() throws Exception {
        syncService.syncConnection(connectionId);
        asTenant(() -> {
            ProviderConnection c = connectionRepository.findById(connectionId).orElseThrow();
            c.setEnabled(false);
            return connectionRepository.save(c);
        });

        resolveInPortal(alertOfEvent("e1").getId()).andExpect(status().isConflict());
        connectionLastSucceeded(Instant.now().minus(20, ChronoUnit.MINUTES)); // 15 minutes later it is not verified any more
        resolveInPortal(alertOfEvent("e1").getId()).andExpect(status().isOk());
    }

    /** H1 (O1): a device's alert count is its active alerts: open or acknowledged, not resolved ones, not another device's. */
    @Test
    void aDevicesAlertCountIsItsActiveAlerts() throws Exception {
        alertWith(AlertStatus.OPEN, null);
        alertWith(AlertStatus.OPEN, null);
        alertWith(AlertStatus.ACKNOWLEDGED, null);
        alertWith(AlertStatus.RESOLVED, Instant.now());
        asTenant(() -> {
            Device other = new Device();
            other.setHostname("other");
            other.setDeviceType(DeviceType.SERVER);
            other.setStatus(DeviceStatus.ONLINE);
            UUID otherId = deviceRepository.saveAndFlush(other).getId();
            Alert a = new Alert();
            a.setDeviceId(otherId);
            a.setType("TEST");
            a.setSeverity(AlertSeverity.WARNING);
            a.setTitle("other's");
            a.setStatus(AlertStatus.OPEN);
            return alertRepository.saveAndFlush(a);
        });

        JsonNode device = getJson("/api/v1/monitoring/devices/" + deviceId);
        assertEquals(3, device.get("alertCount").asInt(), "an acknowledged problem still goes on");
        assertEquals(1, device.get("acknowledgedAlertCount").asInt());
    }

    // O1: every alert count is the active alerts (open or acknowledged) of hosts the last host step still found

    private void alertOn(UUID device, AlertStatus status, AlertSeverity severity) {
        asTenant(() -> {
            Alert a = new Alert();
            a.setDeviceId(device);
            a.setType("TEST");
            a.setSeverity(severity);
            a.setTitle(status + " " + severity);
            a.setStatus(status);
            a.setResolvedAt(status == AlertStatus.RESOLVED ? Instant.now() : null);
            a.setProviderConnectionId(connectionId);
            a.setProviderName("FAKE");
            return alertRepository.saveAndFlush(a);
        });
    }

    /** A second device on the fixture site whose host is still listed; the fixture device's host (h1) is missing. */
    private UUID aPresentHostNextToTheMissingFixtureHost() {
        provider.alerts.clear(); // this test's alerts are made below
        provider.hosts.add(host("h2", "web-02", "ONLINE", "10.0.0.2"));
        UUID present = asTenant(() -> {
            Device d = new Device();
            d.setSiteId(siteId);
            d.setHostname("web-02");
            d.setDeviceType(DeviceType.SERVER);
            d.setStatus(DeviceStatus.UNKNOWN);
            return deviceRepository.saveAndFlush(d).getId();
        });
        TenantContext.setCurrentTenant(tenant);
        try {
            mappingService.upsert(connectionId, ProviderResourceType.DEVICE, "h2", null, present);
        } finally {
            TenantContext.clear();
        }
        leaveScope("h1"); // the fixture device's host is missing now; h2 is still listed
        return present;
    }

    @Test
    void everyCountIsTheActiveAlertsAndTheCountsAgree() throws Exception {
        UUID present = aPresentHostNextToTheMissingFixtureHost();
        alertOn(present, AlertStatus.OPEN, AlertSeverity.CRITICAL);
        alertOn(present, AlertStatus.OPEN, AlertSeverity.WARNING);
        alertOn(present, AlertStatus.ACKNOWLEDGED, AlertSeverity.WARNING);
        alertOn(present, AlertStatus.RESOLVED, AlertSeverity.CRITICAL);
        alertOn(deviceId, AlertStatus.OPEN, AlertSeverity.CRITICAL);
        alertOn(deviceId, AlertStatus.ACKNOWLEDGED, AlertSeverity.WARNING);

        JsonNode summary = getJson("/api/v1/monitoring/summary");
        assertEquals(3, summary.get("activeAlerts").asInt());
        assertEquals(2, summary.get("openAlerts").asInt(), "the active ones nobody acknowledged yet");
        assertEquals(1, summary.get("criticalAlerts").asInt());
        assertEquals(2, summary.get("unverifiedAlerts").asInt(), "the missing host's, acknowledged or not");

        JsonNode site = getJson("/api/v1/monitoring/sites/" + siteId);
        assertEquals(3, site.get("activeAlertCount").asInt());
        assertEquals(1, site.get("criticalAlertCount").asInt());
        assertEquals(2, site.get("warningAlertCount").asInt());

        JsonNode web02 = getJson("/api/v1/monitoring/devices/" + present);
        assertEquals(3, web02.get("alertCount").asInt());
        assertEquals(1, web02.get("acknowledgedAlertCount").asInt());
        assertEquals(1, web02.get("criticalAlertCount").asInt());
        assertEquals(2, web02.get("warningAlertCount").asInt());
        assertEquals(0, getJson("/api/v1/monitoring/devices/" + deviceId).get("alertCount").asInt(), "unverified, not active");

        int devices = 0;
        for (JsonNode d : getJson("/api/v1/monitoring/devices")) {
            devices += d.get("alertCount").asInt();
        }
        assertEquals(summary.get("activeAlerts").asInt(), devices, "the device rows add up to the dashboard");
        assertEquals(summary.get("activeAlerts").asInt(), site.get("activeAlertCount").asInt(), "and to the site holding them all");
    }

    /** Sites E2: the site list counts as the site page does (the list reads the missing hosts once for every site). */
    @Test
    void theSiteListShowsTheSameCountsAsTheSitePage() throws Exception {
        UUID present = aPresentHostNextToTheMissingFixtureHost();
        alertOn(present, AlertStatus.OPEN, AlertSeverity.CRITICAL);
        alertOn(present, AlertStatus.ACKNOWLEDGED, AlertSeverity.WARNING);
        alertOn(deviceId, AlertStatus.OPEN, AlertSeverity.WARNING); // the missing host's: not counted

        JsonNode page = getJson("/api/v1/monitoring/sites/" + siteId);
        JsonNode row = null;
        for (JsonNode site : getJson("/api/v1/monitoring/sites")) {
            if (site.get("id").asText().equals(siteId.toString())) {
                row = site;
            }
        }

        assertEquals(2, page.get("activeAlertCount").asInt());
        for (String field : List.of("activeAlertCount", "criticalAlertCount", "warningAlertCount", "deviceCount")) {
            assertEquals(page.get(field).asInt(), row.get(field).asInt(), field);
        }
    }

    /** Sites E4: the alerts of a site are the alerts of its devices only. */
    @Test
    void theAlertsOfASiteAreItsDevicesAlertsOnly() throws Exception {
        alertOn(deviceId, AlertStatus.OPEN, AlertSeverity.WARNING); // the fixture device, on the fixture site
        UUID elsewhere = asTenant(() -> {
            Site site = new Site();
            site.setName("Elsewhere");
            site.setStatus(SiteStatus.ACTIVE);
            UUID otherSite = siteRepository.save(site).getId();
            Device d = new Device();
            d.setSiteId(otherSite);
            d.setHostname("far-away");
            d.setDeviceType(DeviceType.SERVER);
            d.setStatus(DeviceStatus.ONLINE);
            return deviceRepository.saveAndFlush(d).getId();
        });
        alertOn(elsewhere, AlertStatus.OPEN, AlertSeverity.CRITICAL);

        JsonNode alerts = getJson("/api/v1/monitoring/alerts?siteId=" + siteId);

        assertEquals(1, alerts.size());
        assertEquals(deviceId.toString(), alerts.get(0).get("deviceId").asText());
    }

    /** Devices B7: the alerts of a device, and of a site, follow the status as on the Alerts page: its tabs, in its order. */
    @Test
    void theAlertsOfADeviceOrASiteFollowTheStatusAsOnTheAlertsPage() throws Exception {
        UUID older = alertWith(AlertStatus.OPEN, null);
        UUID newer = alertWith(AlertStatus.OPEN, null);
        UUID acknowledged = alertWith(AlertStatus.ACKNOWLEDGED, null);
        UUID endedLast = alertWith(AlertStatus.RESOLVED, Instant.now().minus(1, ChronoUnit.HOURS)); // created first, ended last
        UUID endedFirst = alertWith(AlertStatus.RESOLVED, Instant.now().minus(2, ChronoUnit.DAYS));
        alertWith(AlertStatus.RESOLVED, Instant.now().minus(40, ChronoUnit.DAYS));

        for (String scope : List.of("deviceId=" + deviceId, "siteId=" + siteId)) {
            String url = "/api/v1/monitoring/alerts?" + scope + "&status=";
            assertEquals(List.of(newer.toString(), older.toString()), ids(getJson(url + "OPEN")), scope + ": open ones, newest first");
            assertEquals(List.of(acknowledged.toString()), ids(getJson(url + "ACKNOWLEDGED")), scope);
            assertEquals(List.of(endedLast.toString(), endedFirst.toString()), ids(getJson(url + "RESOLVED")),
                    scope + ": resolved in the last 30 days, the last to end first");
        }
    }

    /** Sites B7: deleting a site removes its links to provider groups, which nothing else would ever clean up. */
    @Test
    void deletingASiteDropsItsProviderLinks() throws Exception {
        TenantContext.setCurrentTenant(tenant);
        try {
            mappingService.upsert(connectionId, ProviderResourceType.SITE, "group-7", null, siteId);
        } finally {
            TenantContext.clear();
        }

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/v1/monitoring/sites/" + siteId)
                        .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant)))
                .andExpect(status().isNoContent());

        assertTrue(asTenant(() -> mappingRepository.findByProviderConnectionIdAndResourceTypeAndExternalResourceId(
                connectionId, ProviderResourceType.SITE, "group-7")).isEmpty());
    }
}
