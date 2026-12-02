package com.mspportal.monitoring.controller;

import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderError;
import com.mspportal.integrationcore.entity.ProviderSyncRun;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.integrationcore.repository.ProviderErrorRepository;
import com.mspportal.integrationcore.repository.ProviderSyncRunRepository;
import com.mspportal.monitoring.service.MonitoringSyncService;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1/monitoring/connections")
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
public class MonitoringSyncController {

    private final MonitoringSyncService syncService;
    private final ProviderConnectionRepository connectionRepository;
    private final ProviderSyncRunRepository syncRunRepository;
    private final ProviderErrorRepository errorRepository;

    public MonitoringSyncController(MonitoringSyncService syncService, ProviderConnectionRepository connectionRepository,
                                    ProviderSyncRunRepository syncRunRepository, ProviderErrorRepository errorRepository) {
        this.syncService = syncService;
        this.connectionRepository = connectionRepository;
        this.syncRunRepository = syncRunRepository;
        this.errorRepository = errorRepository;
    }

    /** "Sync now": runs the same sync as the scheduler and returns the run summary. */
    @PostMapping("/{id}/sync")
    public ResponseEntity<Map<String, Object>> sync(@PathVariable UUID id) {
        verifyConnection(id);
        ProviderSyncRun run = syncService.syncConnection(id);
        if (run == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("status", "ALREADY_RUNNING"));
        }
        return ResponseEntity.ok(summary(run));
    }

    /**
     * Latest sync runs of the connection, newest first, each with the errors of its failed steps. With a run every minute,
     * only the slow, failed, deferred or anomalous runs by default (§9); {@code all=true} lists every run.
     */
    @GetMapping("/{id}/sync-runs")
    public List<Map<String, Object>> syncRuns(@PathVariable UUID id, @RequestParam(defaultValue = "20") int limit,
                                              @RequestParam(defaultValue = "false") boolean all) {
        verifyConnection(id);
        PageRequest page = PageRequest.of(0, Math.max(1, Math.min(limit, 100)));
        List<ProviderSyncRun> runs = all ? syncRunRepository.findByProviderConnectionIdOrderByStartedAtDesc(id, page)
                : syncRunRepository.findNotable(id, page);
        if (runs.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<ProviderError>> errorsByRun = errorRepository.findBySyncRunIdIn(runs.stream().map(ProviderSyncRun::getId).toList())
                .stream().collect(Collectors.groupingBy(ProviderError::getSyncRunId));
        return runs.stream().map(run -> {
            Map<String, Object> body = summary(run);
            body.put("errors", errorsByRun.getOrDefault(run.getId(), List.of()).stream()
                    .sorted(Comparator.comparing(ProviderError::getOccurredAt, Comparator.nullsLast(Comparator.naturalOrder())))
                    .map(error -> {
                        Map<String, Object> step = new LinkedHashMap<>();
                        step.put("step", error.getErrorType());
                        step.put("message", error.getErrorMessage());
                        step.put("occurredAt", error.getOccurredAt());
                        return step;
                    }).toList());
            return body;
        }).toList();
    }

    private void verifyConnection(UUID id) {
        connectionRepository.findByIdAndTenantId(id, TenantContext.getCurrentTenant())
                .orElseThrow(() -> new AccessDeniedException("Unauthorized connection access"));
    }

    private static Map<String, Object> summary(ProviderSyncRun run) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", run.getId());
        body.put("status", run.getStatus());
        body.put("startedAt", run.getStartedAt());
        body.put("completedAt", run.getCompletedAt());
        body.put("hostsFetched", run.getObjectsFetched());
        body.put("devicesUpdated", run.getObjectsUpdated());
        body.put("alertsOpened", run.getObjectsCreated());
        body.put("failedSteps", run.getObjectsFailed());
        body.put("hostsNotImported", run.getHostsNotImported());
        // Metric history (docs/THIET_KE_METRIC_1_PHUT.md §8)
        body.put("devicesDeferred", run.getDevicesDeferred());
        body.put("devicesFailed", run.getDevicesFailed());
        body.put("backfillPending", run.getBackfillPending());
        body.put("oldestGapAt", run.getOldestGapAt());
        body.put("maxLagSeconds", run.getMaxLagSeconds());
        body.put("snapshotsInserted", run.getSnapshotsInserted());
        body.put("snapshotsUpdated", run.getSnapshotsUpdated());
        body.put("snapshotsUnchanged", run.getSnapshotsUnchanged());
        body.put("snapshotsRejectedOlder", run.getSnapshotsRejectedOlder());
        body.put("recomputedMinutesChanged", run.getRecomputedMinutesChanged());
        body.put("anomalies", run.getAnomalies());
        body.put("historyRowsRead", run.getHistoryRowsRead());
        body.put("phase1Ms", run.getPhase1Ms());
        body.put("phase1BudgetMs", run.getPhase1BudgetMs());
        body.put("lockRetries", run.getLockRetries());
        body.put("lockFailures", run.getLockFailures());
        body.put("timeoutRetries", run.getTimeoutRetries());
        body.put("timeoutFailures", run.getTimeoutFailures());
        body.put("error", run.getErrorMessage());
        return body;
    }
}
