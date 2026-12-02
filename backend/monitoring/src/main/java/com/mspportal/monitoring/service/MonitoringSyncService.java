package com.mspportal.monitoring.service;

import com.mspportal.common.exception.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.dto.DiscoveredResource;
import com.mspportal.integrationcore.dto.NormalizedAlert;
import com.mspportal.integrationcore.dto.NormalizedMetric;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.entity.ProviderError;
import com.mspportal.integrationcore.entity.ProviderRawData;
import com.mspportal.integrationcore.entity.ProviderResourceMapping;
import com.mspportal.integrationcore.entity.ProviderSyncRun;
import com.mspportal.integrationcore.enums.DataStatus;
import com.mspportal.integrationcore.enums.MappingSyncStatus;
import com.mspportal.integrationcore.enums.ProviderCapability;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import com.mspportal.integrationcore.provider.MonitoringProvider;
import com.mspportal.integrationcore.provider.MonitoringProviderRegistry;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.integrationcore.repository.ProviderErrorRepository;
import com.mspportal.integrationcore.repository.ProviderRawDataRepository;
import com.mspportal.integrationcore.repository.ProviderResourceMappingRepository;
import com.mspportal.integrationcore.repository.ProviderSyncRunRepository;
import com.mspportal.integrationcore.service.ProviderResourceMappingService;
import com.mspportal.integrationcore.sync.BaseProviderSyncService;
import com.mspportal.monitoring.entity.Alert;
import com.mspportal.monitoring.entity.Device;
import com.mspportal.monitoring.enums.AlertSeverity;
import com.mspportal.monitoring.enums.AlertStatus;
import com.mspportal.monitoring.enums.DeviceStatus;
import com.mspportal.monitoring.repository.AlertRepository;
import com.mspportal.monitoring.repository.DeviceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import com.mspportal.monitoring.service.SyncCycleStore.Cycle;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The only path that pulls monitoring data from providers. One run per connection: hosts, then problems, then
 * metrics (current values for the data status, per-minute history for the charts), written to the database with a
 * sync run, raw evidence and errors.
 * Screens and APIs read the database only.
 */
@Service
public class MonitoringSyncService extends BaseProviderSyncService {

    private static final Logger log = LoggerFactory.getLogger(MonitoringSyncService.class);
    /** acknowledgedBy value for acknowledgements that came from the provider. */
    static final String PROVIDER_ACK = "provider";
    /** raw data resource type for metric sources; not a ProviderResourceType, metrics are never mapped. */
    public static final String METRIC_RESOURCE = "METRIC";

    private final ProviderConnectionRepository connectionRepository;
    private final MonitoringProviderRegistry providerRegistry;
    private final ProviderResourceMappingRepository mappingRepository;
    private final ProviderResourceMappingService mappingService;
    private final ProviderErrorRepository errorRepository;
    private final DeviceRepository deviceRepository;
    private final MetricHistorySync historySync;
    private final SyncCycleStore cycleStore;
    private final long syncIntervalMs;
    private final AlertRepository alertRepository;
    private final HostOwnership hostOwnership;
    private final DeviceLocks deviceLocks;
    private final Set<UUID> running = ConcurrentHashMap.newKeySet();
    /** Connections handed to the pool and not finished yet: at most one waiting or running cycle each. */
    private final Set<UUID> queued = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ExecutorService connectionRuns;
    private final org.springframework.transaction.support.TransactionTemplate writeTransactions;

    public MonitoringSyncService(ProviderSyncRunRepository syncRunRepository,
                                 ProviderRawDataRepository rawDataRepository,
                                 ObjectMapper objectMapper,
                                 ProviderConnectionRepository connectionRepository,
                                 MonitoringProviderRegistry providerRegistry,
                                 ProviderResourceMappingRepository mappingRepository,
                                 ProviderResourceMappingService mappingService,
                                 ProviderErrorRepository errorRepository,
                                 DeviceRepository deviceRepository,
                                 MetricHistorySync historySync,
                                 SyncCycleStore cycleStore,
                                 AlertRepository alertRepository,
                                 HostOwnership hostOwnership,
                                 DeviceLocks deviceLocks,
                                 org.springframework.transaction.PlatformTransactionManager transactionManager,
                                 @Value("${msp.monitoring.sync-interval-ms:60000}") long syncIntervalMs,
                                 @Value("${msp.monitoring.sync-threads:8}") int syncThreads) {
        super(syncRunRepository, rawDataRepository, objectMapper);
        this.connectionRepository = connectionRepository;
        this.providerRegistry = providerRegistry;
        this.mappingRepository = mappingRepository;
        this.mappingService = mappingService;
        this.errorRepository = errorRepository;
        this.deviceRepository = deviceRepository;
        this.historySync = historySync;
        this.cycleStore = cycleStore;
        this.syncIntervalMs = syncIntervalMs;
        this.alertRepository = alertRepository;
        this.hostOwnership = hostOwnership;
        this.deviceLocks = deviceLocks;
        this.writeTransactions = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        // §9: connections run side by side, so a provider that hangs cannot hold up the minutes of the others.
        // shortcut: more hung providers at once than threads still delays the rest; raise sync-threads if that happens
        if (syncThreads < 1) {
            throw new IllegalArgumentException("msp.monitoring.sync-threads must be at least 1, was " + syncThreads);
        }
        this.connectionRuns = java.util.concurrent.Executors.newFixedThreadPool(syncThreads,
                Thread.ofPlatform().name("monitoring-sync-", 1).daemon().factory());
    }

    @jakarta.annotation.PreDestroy
    void stopConnectionRuns() {
        connectionRuns.shutdownNow();
    }

    /**
     * Every minute (docs/THIET_KE_METRIC_1_PHUT.md §9): each enabled connection is handed to the sync pool, where it
     * claims the minute, takes the lease and runs once. A connection still waiting or running is not handed over again,
     * and a cycle still running when the next minute starts is never run again to catch up.
     */
    @Scheduled(cron = "${msp.monitoring.sync-cron:0 * * * * *}")
    public void syncAll() {
        for (ProviderConnection connection : connectionRepository.findEnabledMonitoringNative()) {
            UUID connectionId = connection.getId();
            if (providerRegistry.resolve(connection.getProviderName()).isEmpty() || !queued.add(connectionId)) {
                continue;
            }
            try {
                connectionRuns.execute(() -> {
                    try {
                        cycleStore.startCycle(connectionId, () -> running.contains(connectionId))
                                .ifPresent(cycle -> runCycle(connectionId, cycle));
                    } catch (Exception e) {
                        log.error("Monitoring sync of connection {} crashed: {}", connectionId, e.getMessage(), e);
                    } finally {
                        queued.remove(connectionId);
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                queued.remove(connectionId); // the pool is shutting down: nothing ran, so nothing may stay marked as queued
                log.warn("Monitoring sync of connection {} not started: the sync pool is shut down", connectionId);
            }
        }
    }

    /**
     * Sync Now, and the sync after Import Devices (§9): the same path under a lease, always a FULL run. Returns null when
     * the lease is taken (the API answers 409; after an import the next minute's run catches up).
     * Must not be called inside a transaction: every write commits on its own under the connection's tenant.
     */
    public ProviderSyncRun syncConnection(UUID connectionId) {
        Optional<Cycle> cycle = cycleStore.startManualRun(connectionId);
        if (cycle.isEmpty()) {
            log.info("Sync of connection {} skipped: another run holds its lease", connectionId);
            return null;
        }
        return runCycle(connectionId, cycle.get());
    }

    private ProviderSyncRun runCycle(UUID connectionId, Cycle cycle) {
        running.add(connectionId);
        String previousTenant = TenantContext.getCurrentTenant();
        try {
            ProviderConnection connection = connectionRepository.findByIdNative(connectionId)
                    .orElseThrow(() -> ApiException.notFound("Connection not found"));
            // The tenant is set before any session opens, so every query and insert below is scoped to it.
            TenantContext.setCurrentTenant(connection.getTenantId());
            ProviderSyncRun run = syncRunRepository.findById(cycle.runId()).orElseThrow();
            try {
                return run(connection, providerRegistry.resolveOrThrow(connection.getProviderName()), cycle, run);
            } catch (LeaseLostException e) {
                // §9: stop at once, write nothing more; the run ends FAILED if the lease is still ours on record
                return finish(connection, cycle, run, "FAILED", "lease lost", false);
            } catch (RuntimeException e) {
                // a run that ran ends COMPLETED, PARTIAL or FAILED (§9); left RUNNING it would hold the lease until it expires
                String ref = com.mspportal.common.exception.ErrorRef.next();
                log.error("Monitoring sync of connection {} failed unexpectedly, ref={}: {}", connectionId, ref, e.getMessage(), e);
                String kind = hiddenKind(e);
                return finish(connection, cycle, run, "FAILED", "Sync failed: " + (kind == null ? e.getMessage() : kind + " (ref " + ref + ")"), false);
            }
        } finally {
            TenantContext.setCurrentTenant(previousTenant);
            running.remove(connectionId);
        }
    }

    /** §9: after each provider call and each slice; a lease that expired or was taken stops the run. */
    private void renewOrStop(UUID connectionId, Cycle cycle) {
        if (!cycleStore.renewLease(connectionId, cycle.token())) {
            throw new LeaseLostException("lease " + SyncCycleStore.shortToken(cycle.token()) + " lost");
        }
    }

    /**
     * §9 fencing: one group of the run's writes, in one transaction that first checks the lease and locks the
     * connection row. A lease lost before it rolls everything back, so an owner that stalled past its lease never
     * writes over the next owner's results. Never call the provider in here: the lock must not wait for the network.
     */
    private void fenced(UUID connectionId, Cycle cycle, Runnable writes) {
        writeTransactions.executeWithoutResult(tx -> {
            if (!cycleStore.holdLease(connectionId, cycle.token())) {
                throw new LeaseLostException("lease " + SyncCycleStore.shortToken(cycle.token()) + " lost before writing");
            }
            writes.run();
        });
    }

    private ProviderSyncRun run(ProviderConnection connection, MonitoringProvider provider, Cycle cycle, ProviderSyncRun run) {
        UUID connectionId = connection.getId();
        // Absolute deadlines of the run (docs/THIET_KE_METRIC_1_PHUT.md §8), C = the sync interval; every provider call gets one
        Instant started = Instant.now();
        Instant hostDeadline = started.plusMillis(syncIntervalMs * 25 / 100);
        Instant phase1Deadline = started.plusMillis(syncIntervalMs * 60 / 100);
        Instant runDeadline = started.plusMillis(syncIntervalMs * 85 / 100);
        Map<String, UUID> devicesByHost = new HashMap<>();
        for (ProviderResourceMapping mapping : mappingRepository.findByProviderConnectionIdAndResourceType(connectionId, ProviderResourceType.DEVICE)) {
            devicesByHost.put(mapping.getExternalResourceId(), mapping.getInternalResourceId());
        }
        Map<String, ProviderResourceMapping> monitoredHosts = new HashMap<>();
        String firstError = null;
        boolean hostsSynced = false;
        boolean alertsSynced = false;
        boolean metricsSynced = false;
        // a step of the whole connection failed; per-device history failures are not one (§9, LS-11)
        boolean stepFailed = false;
        boolean historyUpdated = false;

        if (!"FULL".equals(cycle.kind())) {
            existingMappings(connectionId, monitoredHosts, devicesByHost); // §9: a FAST run has no host step
        } else {
            RuntimeException hostStepFailed = null; // ends the run after the catch blocks, never on the deadline path
            try {
                // a connection with no host group reads no host on purpose: its devices go missing like hosts that left the scope
                boolean readsNoHost = connection.readsNoHost();
                List<DiscoveredResource> hosts = readsNoHost ? List.of() : provider.discoverDevices(connectionId, hostDeadline); // outside any transaction
                long inSync = hosts.isEmpty() && !readsNoHost ? mappingRepository.countSyncedDevicesNative(connectionId) : 0;
                if (inSync > 0) {
                    // §9: Zabbix answers [] alike to "no hosts" and to an API account that lost access to the host groups;
                    // only devices still in sync count, STALE ones have nothing left to lose
                    hostStepFailed = new IllegalStateException("Zabbix returned no hosts while " + inSync + " devices are linked and in sync: "
                            + "the API account may have lost access to their host groups, or the scope is empty");
                } else {
                    fenced(connectionId, cycle, () -> {
                        deviceLocks.lockInOrder(devicesByHost.values()); // §16: connection, then its devices in id order
                        syncHosts(connection, run, hosts, devicesByHost, monitoredHosts);
                    });
                    hostsSynced = true;
                }
            } catch (LeaseLostException e) {
                throw e; // not a host failure: nothing more may be written
            } catch (com.mspportal.integrationcore.exception.HostScopeUnreadableException e) {
                hostStepFailed = e; // §9: hosts of an unreadable group would look deleted
            } catch (RuntimeException e) {
                if (!MetricHistorySync.outOfTime(hostDeadline)) {
                    return failHostStep(connection, cycle, run, e);
                }
                // §8: the host step stops at its deadline; alerts and metrics still run with the mappings there are
                recordError(run, connection, "HOSTS", new IllegalStateException("Host step stopped at its deadline: " + e.getMessage(), e));
                firstError = "Host step stopped at its deadline";
                stepFailed = true;
                existingMappings(connectionId, monitoredHosts, devicesByHost);
            }
            if (hostStepFailed != null) {
                // ended here, whatever the time: the deadline path would ask for the problems of hosts nobody can see
                return failHostStep(connection, cycle, run, hostStepFailed);
            }
            renewOrStop(connectionId, cycle);
        }
        if (devicesByHost.isEmpty()) {
            // nothing to sync; only a host step that really ran is a successful sync (a FAST run asked the provider nothing)
            return finish(connection, cycle, run, "COMPLETED", null, hostsSynced, hostsSynced);
        }
        Set<ProviderCapability> capabilities = provider.supportedCapabilities();
        // Alerts before metrics: they matter more than chart points (§8)
        Instant phase1Started = Instant.now();
        run.setPhase1BudgetMs(Duration.between(phase1Started, phase1Deadline).toMillis()); // 0.60·C minus the host step (§9)
        if (capabilities.contains(ProviderCapability.DEVICE_ALERTS)) {
            try {
                Map<String, List<NormalizedAlert>> alerts = provider.getAlertsBatch(connectionId, devicesByHost.keySet(), phase1Deadline);
                fenced(connectionId, cycle, () -> {
                    deviceLocks.lockInOrder(devicesByHost.values()); // before any alert row of theirs (§16)
                    syncAlerts(connection, run, alerts, devicesByHost);
                });
                alertsSynced = true;
            } catch (LeaseLostException e) {
                throw e;
            } catch (RuntimeException e) {
                if (MetricHistorySync.outOfTime(phase1Deadline)) {
                    // §8: deferred, not an error; the next run reads every open and recently closed problem again
                    saveError(run, connection, "ALERTS", "deferred: phase deadline", false);
                } else {
                    String why = recordError(run, connection, "ALERTS", e);
                    firstError = firstError != null ? firstError : "Alert sync failed: " + why;
                    stepFailed = true;
                }
            }
            renewOrStop(connectionId, cycle);
        }
        if (!capabilities.contains(ProviderCapability.DEVICE_METRICS)) {
            fenced(connectionId, cycle, () -> monitoredHosts.values().forEach(mapping -> setDataStatus(mapping,
                    new DataCheck(DataStatus.UNSUPPORTED, "The provider does not offer device metrics"))));
        } else {
            // The data status and the item sources come from current values: one item.get, within the phase 1 window (§8)
            try {
                Map<String, List<NormalizedMetric>> metricsByHost = provider.getMetricsBatch(connectionId, devicesByHost.keySet(), phase1Deadline);
                fenced(connectionId, cycle, () -> {
                    saveMetricSources(connection, run, metricsByHost, devicesByHost);
                    monitoredHosts.forEach((hostId, mapping) ->
                            setDataStatus(mapping, checkMetrics(metricsByHost.getOrDefault(hostId, List.of()), Instant.now())));
                });
                metricsSynced = true;
            } catch (LeaseLostException e) {
                throw e;
            } catch (RuntimeException e) {
                if (MetricHistorySync.outOfTime(phase1Deadline)) {
                    saveError(run, connection, "METRICS", "deferred: phase deadline (data status not refreshed)", false);
                } else {
                    String why = recordError(run, connection, "METRICS", e);
                    firstError = firstError != null ? firstError : "Metric sync failed: " + why;
                    stepFailed = true;
                    DataCheck failed = new DataCheck(DataStatus.SYNC_FAILED, "Metric sync failed: " + why);
                    fenced(connectionId, cycle, () -> monitoredHosts.values().forEach(mapping -> setDataStatus(mapping, failed)));
                }
            }
            renewOrStop(connectionId, cycle);
            HistoryOutcome history = syncHistory(connection, run, provider, cycle, monitoredHosts, phase1Started, phase1Deadline, runDeadline);
            firstError = firstError != null ? firstError : history.error();
            metricsSynced |= history.updated();
            historyUpdated = history.updated();
        }
        boolean askedProvider = capabilities.contains(ProviderCapability.DEVICE_ALERTS) || capabilities.contains(ProviderCapability.DEVICE_METRICS);
        if (askedProvider && !hostsSynced && !alertsSynced && !metricsSynced) {
            // §8: a deferred step is no error, but a run that got nothing at all from the provider is no sync either
            String error = "No data from the provider in this run: " + (firstError != null ? firstError : "every step stopped at its deadline");
            DataCheck failed = new DataCheck(DataStatus.SYNC_FAILED, error);
            fenced(connectionId, cycle, () -> monitoredHosts.values().forEach(mapping -> setDataStatus(mapping, failed)));
            return finish(connection, cycle, run, "FAILED", error, false);
        }
        if (capabilities.contains(ProviderCapability.DEVICE_METRICS) && !metricsSynced && firstError == null) {
            firstError = "Metrics not updated in this run: every metric step stopped at its deadline";
            stepFailed = true;
        }
        // LS-11: one device whose history keeps failing must not freeze the last success that customers see while the
        // others are synced; the run stays PARTIAL with its reason. With no device's history written there is no success.
        boolean succeeded = firstError == null || (!stepFailed && historyUpdated);
        return finish(connection, cycle, run, firstError == null ? "COMPLETED" : "PARTIAL", firstError, hostsSynced, succeeded);
    }

    /**
     * The mappings there are, for a run without a (finished) host step (§8, §9): synced, monitored, and whose device still
     * exists. Hosts of deleted devices also leave devicesByHost, as the host step would have done.
     */
    /** A failed host step: devices keep their state, their data says why, no alert or metric step runs (§8, §9). */
    private ProviderSyncRun failHostStep(ProviderConnection connection, Cycle cycle, ProviderSyncRun run, RuntimeException e) {
        String error = "Host sync failed: " + recordError(run, connection, "HOSTS", e);
        fenced(connection.getId(), cycle, () -> mappingRepository.findByProviderConnectionIdAndResourceType(connection.getId(), ProviderResourceType.DEVICE)
                .forEach(mapping -> setDataStatus(mapping, new DataCheck(DataStatus.SYNC_FAILED, error))));
        return finish(connection, cycle, run, "FAILED", error, false);
    }

    private void existingMappings(UUID connectionId, Map<String, ProviderResourceMapping> monitoredHosts, Map<String, UUID> devicesByHost) {
        List<ProviderResourceMapping> mappings = mappingRepository.findByProviderConnectionIdAndResourceType(connectionId, ProviderResourceType.DEVICE);
        Set<UUID> existing = new HashSet<>();
        deviceRepository.findAllById(mappings.stream().map(ProviderResourceMapping::getInternalResourceId).toList())
                .forEach(device -> existing.add(device.getId()));
        devicesByHost.values().removeIf(deviceId -> !existing.contains(deviceId));
        // as after a host step: a host the last one did not find is not asked for problems, so its alerts stay as they are
        mappings.stream().filter(m -> m.getSyncStatus() == MappingSyncStatus.STALE).forEach(m -> devicesByHost.remove(m.getExternalResourceId()));
        monitoredHosts.clear();
        mappings.stream()
                .filter(m -> existing.contains(m.getInternalResourceId()))
                .filter(m -> m.getSyncStatus() == MappingSyncStatus.SYNCED && m.getDataStatus() != DataStatus.NOT_MONITORED)
                .forEach(m -> monitoredHosts.put(m.getExternalResourceId(), m));
    }

    /** What the metric history step did: an error for the run (or null), and whether any device got its history written. */
    record HistoryOutcome(String error, boolean updated) {
    }

    /**
     * Per-minute snapshots from the provider's history (docs/THIET_KE_METRIC_1_PHUT.md): the counters go on the run,
     * failures into provider_errors and the data status. Returns its error for the run and whether any device got history.
     */
    private HistoryOutcome syncHistory(ProviderConnection connection, ProviderSyncRun run, MonitoringProvider provider, Cycle cycle,
                               Map<String, ProviderResourceMapping> monitoredHosts, Instant phase1Started,
                               Instant phase1Deadline, Instant runDeadline) {
        MetricHistorySync.Result result;
        try {
            Duration p1Window = Duration.ofMillis(3 * syncIntervalMs).truncatedTo(ChronoUnit.MINUTES);
            MetricHistorySync.Lease lease = new MetricHistorySync.Lease(cycle.token(), () -> renewOrStop(connection.getId(), cycle));
            result = historySync.sync(provider, connection.getId(), run.getId(), lease, monitoredHosts.values(), p1Window,
                    phase1Deadline, runDeadline);
        } catch (Exception e) {
            return new HistoryOutcome("Metric history failed: " + recordError(run, connection, "METRICS", e), false);
        }
        MetricHistorySync.Totals totals = result.totals();
        run.setHistoryRowsRead(totals.rowsRead);
        run.setLockRetries(totals.lockRetries);
        run.setLockFailures(totals.lockFailures);
        run.setTimeoutRetries(totals.timeoutRetries);
        run.setTimeoutFailures(totals.timeoutFailures);
        run.setBackfillPending(totals.backfillPending);
        run.setOldestGapAt(totals.oldestGapAt);
        run.setPhase1Ms(Duration.between(phase1Started, totals.phase1End != null ? totals.phase1End : Instant.now()).toMillis());
        Map<String, String> problemByHost = new HashMap<>();
        int failures = 0;
        for (MetricHistorySync.Problem problem : result.problems()) {
            boolean failure = !"METRICS_GAP_SKIPPED".equals(problem.type()); // a skipped gap is reported, not an error
            saveError(run, connection, problem.type(), "Host " + problem.hostId() + ": " + problem.message(), failure);
            if (failure) {
                failures++;
                problemByHost.putIfAbsent(problem.hostId(), problem.message());
            }
        }
        if (result.leaseLost()) {
            throw new LeaseLostException("lease lost during the metric history"); // its counters are on the run already
        }
        fenced(connection.getId(), cycle, () -> {
            result.states().forEach((hostId, state) -> {
                ProviderResourceMapping mapping = monitoredHosts.get(hostId);
                if (state == MetricHistorySync.State.FAILED) {
                    run.setDevicesFailed(run.getDevicesFailed() + 1);
                    setDataStatus(mapping, new DataCheck(DataStatus.SYNC_FAILED,
                            "Metric history failed: " + problemByHost.getOrDefault(hostId, "retrying later")));
                } else if (state == MetricHistorySync.State.DEFERRED) {
                    run.setDevicesDeferred(run.getDevicesDeferred() + 1);
                    // nothing was checked: the status and when it was checked stay as they were, the detail says why
                    String note = "History not updated in this run (out of time)";
                    String detail = mapping.getDataDetail();
                    if (detail == null || !detail.contains(note)) {
                        mapping.setDataDetail(detail != null ? detail + "; " + note : note);
                        mappingRepository.setDataDetailNative(mapping.getId(), mapping.getDataDetail());
                    }
                }
            });
            // §7: devices backing off count in no state; their data status says why and until when
            result.waiting().forEach((hostId, until) -> setDataStatus(monitoredHosts.get(hostId), new DataCheck(DataStatus.SYNC_FAILED,
                    "Metric history paused: a minute holds too much history to read; retrying after " + until)));
        });
        return new HistoryOutcome(failures == 0 ? null : "Metric history failed " + failures + " time(s); see the errors of this run",
                result.states().containsValue(MetricHistorySync.State.UPDATED));
    }

    /** The metrics every device is expected to have; anything else missing is not reported. */
    private static final List<String> CORE_METRICS = List.of("CPU", "Memory", "Disk");

    record DataCheck(DataStatus status, String detail) {
    }

    /** Why a host has, or lacks, current metrics: STALE entries are values the provider has but that are too old to show. */
    static DataCheck checkMetrics(List<NormalizedMetric> metrics, Instant now) {
        if (metrics.isEmpty()) {
            return new DataCheck(DataStatus.NO_DATA, "No matching items in the provider");
        }
        Set<String> current = new HashSet<>();
        Map<String, Instant> stale = new LinkedHashMap<>();
        for (NormalizedMetric m : metrics) {
            if ("STALE".equals(m.getStatus())) {
                stale.put(m.getMetricName(), m.getTimestamp());
            } else {
                current.add(m.getMetricName());
            }
        }
        if (current.isEmpty()) {
            Instant latest = stale.values().stream().filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
            return new DataCheck(DataStatus.STALE, latest != null ? "Latest value at " + latest : "Only old values");
        }
        List<String> missing = CORE_METRICS.stream().filter(name -> !current.contains(name) && !stale.containsKey(name)).toList();
        List<String> old = CORE_METRICS.stream().filter(stale::containsKey)
                .map(name -> name + " (" + (stale.get(name) != null ? Duration.between(stale.get(name), now).toMinutes() + " min" : "old") + ")")
                .toList();
        if (missing.isEmpty() && old.isEmpty()) {
            return new DataCheck(DataStatus.OK, null);
        }
        List<String> parts = new ArrayList<>();
        if (!missing.isEmpty()) parts.add("Missing: " + String.join(", ", missing));
        if (!old.isEmpty()) parts.add("Stale: " + String.join(", ", old));
        return new DataCheck(DataStatus.PARTIAL, String.join("; ", parts));
    }

    /** data_checked_at is when the device was last really checked: a failed sync says so, but checked nothing. */
    private void setDataStatus(ProviderResourceMapping mapping, DataCheck check) {
        mapping.setDataStatus(check.status());
        String detail = check.detail();
        mapping.setDataDetail(detail != null && detail.length() > 1000 ? detail.substring(0, 1000) : detail);
        if (check.status() != DataStatus.SYNC_FAILED) {
            mapping.setDataCheckedAt(Instant.now());
        }
        mappingRepository.save(mapping);
    }

    /**
     * Refreshes imported devices from the provider's current host list; hosts that disappeared are marked, not deleted.
     * Mappings of hosts that are present and monitored go into {@code monitoredHosts}, whose data status the metric step sets.
     */
    private void syncHosts(ProviderConnection connection, ProviderSyncRun run, List<DiscoveredResource> hosts,
                           Map<String, UUID> devicesByHost, Map<String, ProviderResourceMapping> monitoredHosts) {
        run.setObjectsFetched(hosts.size());
        Map<String, DiscoveredResource> byId = new HashMap<>();
        hosts.forEach(h -> byId.put(h.getExternalId(), h));
        Instant now = Instant.now();
        for (ProviderResourceMapping mapping : mappingRepository.findByProviderConnectionIdAndResourceType(connection.getId(), ProviderResourceType.DEVICE)) {
            Device device = deviceRepository.findById(mapping.getInternalResourceId()).orElse(null);
            if (device == null) {
                devicesByHost.remove(mapping.getExternalResourceId());
                continue;
            }
            DiscoveredResource host = byId.get(mapping.getExternalResourceId());
            if (host == null) {
                device.setStatus(DeviceStatus.UNKNOWN);
                mapping.setSyncStatus(MappingSyncStatus.STALE);
                devicesByHost.remove(mapping.getExternalResourceId());
                setDataStatus(mapping, new DataCheck(DataStatus.NO_DATA, "Not found by the last sync (deleted, out of scope, or no longer readable)"));
            } else if (mapping.getSyncStatus() == MappingSyncStatus.STALE
                    && hostOwnership.ownerElsewhere(connection.getId(), mapping.getExternalResourceId()) instanceof HostOwnership.Owner owner) {
                // the host is back, but another connection monitors it now, or another tenant lost it less than a week
                // ago: ownership never moves by itself
                device.setStatus(DeviceStatus.UNKNOWN);
                devicesByHost.remove(mapping.getExternalResourceId());
                setDataStatus(mapping, new DataCheck(DataStatus.NO_DATA, owner.detail()));
            } else {
                Map<String, Object> props = host.getRawProperties() != null ? host.getRawProperties() : Map.of();
                if (host.getName() != null) device.rename(host.getName());
                if (props.get("ipAddress") instanceof String ip) device.setIpAddress(ip);
                device.setStatus(parseStatus(props.get("status")));
                if (props.get("monitored") instanceof Boolean monitored) {
                    device.setMonitoringEnabled(monitored);
                }
                device.setLastSeenAt(now);
                mapping.setSyncStatus(MappingSyncStatus.SYNCED);
                mapping.setLastSyncedAt(now);
                saveRawData(connection, run, ProviderResourceType.DEVICE.name(), host.getExternalId(), props.getOrDefault("source", host), "host.get");
                if (Boolean.FALSE.equals(props.get("monitored"))) {
                    setDataStatus(mapping, new DataCheck(DataStatus.NOT_MONITORED, "Monitoring is disabled for this host in the provider"));
                } else {
                    monitoredHosts.put(mapping.getExternalResourceId(), mapping);
                }
            }
            deviceRepository.save(device);
            mappingRepository.save(mapping);
            run.setObjectsUpdated(run.getObjectsUpdated() + 1);
        }
        // devicesByHost now holds only hosts that have a device; the rest need Import Devices, but for the hosts another
        // connection owns, which import refuses: the count is what import would create or move here
        List<String> withoutDevice = hosts.stream().map(DiscoveredResource::getExternalId).filter(id -> !devicesByHost.containsKey(id)).toList();
        Map<String, HostOwnership.Owner> ownedElsewhere = hostOwnership.ownersElsewhere(connection.getId(), withoutDevice);
        run.setHostsNotImported((int) withoutDevice.stream().filter(id -> !ownedElsewhere.containsKey(id)).count());
    }

    /** Which provider items each metric of a host is computed from; one row per host until that set changes. */
    private void saveMetricSources(ProviderConnection connection, ProviderSyncRun run, Map<String, List<NormalizedMetric>> metricsByHost,
                                   Map<String, UUID> devicesByHost) {
        metricsByHost.forEach((hostId, metrics) -> {
            if (!devicesByHost.containsKey(hostId)) {
                return;
            }
            Map<String, Object> sources = new LinkedHashMap<>();
            metrics.stream().filter(m -> m.getRaw() != null).forEach(m -> sources.put(m.getMetricName(), m.getRaw()));
            if (!sources.isEmpty()) {
                saveRawData(connection, run, METRIC_RESOURCE, hostId, sources, "item.get");
            }
        });
    }

    private void syncAlerts(ProviderConnection connection, ProviderSyncRun run, Map<String, List<NormalizedAlert>> alertsByHost, Map<String, UUID> devicesByHost) {
        Map<String, ProviderResourceMapping> known = new HashMap<>();
        for (ProviderResourceMapping mapping : mappingRepository.findByProviderConnectionIdAndResourceType(connection.getId(), ProviderResourceType.ALERT)) {
            known.put(mapping.getExternalResourceId(), mapping);
        }
        Set<String> seen = new HashSet<>();
        for (Map.Entry<String, List<NormalizedAlert>> entry : alertsByHost.entrySet()) {
            UUID deviceId = devicesByHost.get(entry.getKey());
            if (deviceId == null) {
                continue;
            }
            for (NormalizedAlert problem : entry.getValue()) {
                if (!seen.add(problem.getExternalId())) {
                    continue; // a trigger spanning several hosts is reported once per host
                }
                ProviderRawData raw = problem.getRaw() == null ? null
                        : saveRawData(connection, run, ProviderResourceType.ALERT.name(), problem.getExternalId(), problem.getRaw(), "problem.get");
                ProviderResourceMapping mapping = known.get(problem.getExternalId());
                // a mapping whose alert is gone (its device was deleted) is read as a new problem: still open, it gets a new alert
                if (mapping != null && alertRepository.findById(mapping.getInternalResourceId()).isPresent()) {
                    linkRawData(mapping.getInternalResourceId(), raw);
                    if ("RESOLVED".equalsIgnoreCase(problem.getStatus())) {
                        resolve(mapping.getInternalResourceId(), problem.getRecoveredAt());
                    } else {
                        follow(mapping.getInternalResourceId(), problem);
                    }
                } else if ("OPEN".equalsIgnoreCase(problem.getStatus())) {
                    Alert alert = new Alert();
                    alert.setDeviceId(deviceId);
                    alert.setType(problem.getSource());
                    alert.setSeverity(parseSeverity(problem.getSeverity()));
                    alert.setProviderSeverity(problem.getProviderSeverity());
                    alert.setProviderSeverityLabel(problem.getProviderSeverityLabel());
                    alert.setProviderSuppressed(problem.isSuppressed());
                    // the column is required: one problem without a name must not keep the others of the run out
                    alert.setTitle(problem.getTitle() != null ? problem.getTitle() : "Problem " + problem.getExternalId());
                    alert.setMessage(problem.getDescription());
                    alert.setStatus(AlertStatus.OPEN);
                    if (problem.isAcknowledged()) {
                        alert.setStatus(AlertStatus.ACKNOWLEDGED);
                        alert.setAcknowledgedAt(Instant.now());
                        alert.setAcknowledgedBy(PROVIDER_ACK);
                    }
                    alert.setProviderConnectionId(connection.getId());
                    alert.setProviderName(connection.getProviderName());
                    alert.setProviderObjectId(problem.getExternalId());
                    alert.setSyncRunId(run.getId());
                    alert.setRawDataReference(raw != null ? raw.getId() : null);
                    Alert saved = alertRepository.saveAndFlush(alert);
                    mappingService.upsert(connection.getId(), ProviderResourceType.ALERT, problem.getExternalId(), entry.getKey(), saved.getId());
                    run.setObjectsCreated(run.getObjectsCreated() + 1);
                }
            }
        }
        // Problems drop out of the provider's list some time after they recover; anything still open here was missed.
        // Only for hosts asked in this run: a host missing from host.get (deleted, out of scope, no longer readable) or
        // left out of a FAST run gives no evidence that its problem ended, so its alerts stay as they are.
        known.forEach((eventId, mapping) -> {
            if (!seen.contains(eventId) && devicesByHost.containsKey(mapping.getExternalParentId())) {
                resolve(mapping.getInternalResourceId(), null);
            }
        });
    }

    /** Points the alert at its latest raw payload; writes only when that payload became a new row. */
    private void linkRawData(UUID alertId, ProviderRawData raw) {
        if (raw == null) {
            return;
        }
        alertRepository.findById(alertId)
                .filter(alert -> !raw.getId().equals(alert.getRawDataReference()))
                .ifPresent(alert -> {
                    alert.setRawDataReference(raw.getId());
                    alertRepository.save(alert);
                });
    }

    /**
     * An open alert follows its problem: the current severity, which an operator can change in Zabbix (PROB-11), Zabbix's
     * acknowledgement both ways (PROB-12), and whether Zabbix suppresses it (PROB-10). Only an acknowledgement that came
     * from Zabbix is withdrawn with it; one made in the portal stays, as the portal never writes back to Zabbix.
     * A resolved alert whose problem is still reported opens again: it was resolved by hand while nothing could check it.
     */
    private void follow(UUID alertId, NormalizedAlert problem) {
        alertRepository.findById(alertId).ifPresent(alert -> {
            boolean changed = false;
            if (alert.getStatus() == AlertStatus.RESOLVED) {
                alert.setStatus(AlertStatus.OPEN);
                alert.setResolvedAt(null);
                alert.setAcknowledgedAt(null);
                alert.setAcknowledgedBy(null);
                changed = true;
            }
            AlertSeverity severity = parseSeverity(problem.getSeverity());
            if (alert.getSeverity() != severity || !Objects.equals(alert.getProviderSeverity(), problem.getProviderSeverity())) {
                alert.setSeverity(severity);
                alert.setProviderSeverity(problem.getProviderSeverity());
                alert.setProviderSeverityLabel(problem.getProviderSeverityLabel());
                changed = true;
            }
            if (problem.isAcknowledged() && alert.getStatus() == AlertStatus.OPEN) {
                alert.setStatus(AlertStatus.ACKNOWLEDGED);
                alert.setAcknowledgedAt(Instant.now());
                alert.setAcknowledgedBy(PROVIDER_ACK);
                changed = true;
            } else if (!problem.isAcknowledged() && alert.getStatus() == AlertStatus.ACKNOWLEDGED && PROVIDER_ACK.equals(alert.getAcknowledgedBy())) {
                alert.setStatus(AlertStatus.OPEN);
                alert.setAcknowledgedAt(null);
                alert.setAcknowledgedBy(null);
                changed = true;
            }
            if (alert.isProviderSuppressed() != problem.isSuppressed()) {
                alert.setProviderSuppressed(problem.isSuppressed());
                changed = true;
            }
            if (changed) {
                alertRepository.save(alert);
            }
        });
    }

    private void resolve(UUID alertId, Instant recoveredAt) {
        alertRepository.findById(alertId)
                .filter(alert -> alert.getStatus() != AlertStatus.RESOLVED)
                .ifPresent(alert -> {
                    alert.setStatus(AlertStatus.RESOLVED);
                    alert.setResolvedAt(recoveredAt != null ? recoveredAt : Instant.now());
                    alertRepository.save(alert);
                });
    }

    /** Ends the run under §9's rules (connection locked first; status only while the lease is still ours). */
    private ProviderSyncRun finish(ProviderConnection connection, Cycle cycle, ProviderSyncRun run, String status, String error,
                                   boolean hostsSynced) {
        // only a complete run counts as a successful sync: PARTIAL says what is missing through last_error
        return finish(connection, cycle, run, status, error, hostsSynced, "COMPLETED".equals(status));
    }

    private ProviderSyncRun finish(ProviderConnection connection, Cycle cycle, ProviderSyncRun run, String status, String error,
                                   boolean hostsSynced, boolean succeeded) {
        run.setStatus(status);
        run.setErrorMessage(error);
        cycleStore.finishCycle(connection.getId(), cycle, run, succeeded, hostsSynced);
        log.info("Monitoring sync of connection {}: {} (hosts={}, devices={}, new alerts={}){}", connection.getId(), status,
                run.getObjectsFetched(), run.getObjectsUpdated(), run.getObjectsCreated(), error != null ? " - " + error : "");
        return syncRunRepository.findById(run.getId()).orElse(run); // as stored, with the counters written in SQL
    }

    /** Saves the step's error and returns what it says: its own message, or a kind and ref for one that must not show (LS-13). */
    private String recordError(ProviderSyncRun run, ProviderConnection connection, String step, Exception e) {
        String kind = hiddenKind(e);
        String why;
        if (kind == null) {
            why = e.getMessage();
            log.warn("Monitoring sync of connection {} failed at {}: {}", connection.getId(), step, why);
        } else {
            String ref = com.mspportal.common.exception.ErrorRef.next();
            why = kind + " (ref " + ref + ")";
            log.error("Monitoring sync of connection {} failed at {}, ref={}: {}", connection.getId(), step, ref, e.getMessage(), e);
        }
        saveError(run, connection, step, why, true);
        return why;
    }

    /**
     * LS-13: stored errors are read by MSP staff in the portal. Provider and sync errors are written for them and kept; a
     * database error would show SQL, tables and values, and a bug (NullPointerException, ClassCastException) the code it
     * failed in, so those say only their kind, with a ref to the log. Null when the message can be shown.
     */
    static String hiddenKind(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.dao.DataAccessException || t instanceof java.sql.SQLException) {
                return "Database error";
            }
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof NullPointerException || t instanceof ClassCastException) {
                return "Unexpected error";
            }
        }
        return null;
    }

    private void saveError(ProviderSyncRun run, ProviderConnection connection, String type, String message, boolean failure) {
        if (failure) {
            run.setObjectsFailed(run.getObjectsFailed() + 1);
        }
        ProviderError error = new ProviderError();
        error.setSyncRunId(run.getId());
        error.setProviderConnectionId(connection.getId());
        error.setErrorType(type);
        error.setErrorMessage(message);
        error.setOccurredAt(Instant.now());
        errorRepository.save(error);
    }

    private static DeviceStatus parseStatus(Object value) {
        try {
            return DeviceStatus.valueOf(String.valueOf(value).toUpperCase());
        } catch (IllegalArgumentException e) {
            return DeviceStatus.UNKNOWN;
        }
    }

    private static AlertSeverity parseSeverity(String value) {
        try {
            return AlertSeverity.valueOf(String.valueOf(value).toUpperCase());
        } catch (IllegalArgumentException e) {
            return AlertSeverity.INFO;
        }
    }
}
