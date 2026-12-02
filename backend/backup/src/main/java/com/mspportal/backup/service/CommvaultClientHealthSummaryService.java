package com.mspportal.backup.service;

import com.mspportal.backup.dto.ClientHealthSummaryResponse;
import com.mspportal.backup.dto.CommvaultClientsHealthResponse;
import com.mspportal.backup.dto.SubclientHealthResponse;
import com.mspportal.backup.entity.BackupExecution;
import com.mspportal.backup.entity.BackupJob;
import com.mspportal.backup.entity.CommvaultClientScope;
import com.mspportal.backup.enums.BackupExecutionStatus;
import com.mspportal.backup.enums.ClientRollupStatus;
import com.mspportal.backup.enums.SubclientRunOutcome;
import com.mspportal.backup.repository.BackupExecutionRepository;
import com.mspportal.backup.repository.BackupJobRepository;
import com.mspportal.backup.repository.CommvaultClientScopeRepository;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class CommvaultClientHealthSummaryService {

    private final ProviderConnectionRepository connections;
    private final CommvaultClientScopeRepository clientScopes;
    private final BackupJobRepository jobs;
    private final BackupExecutionRepository executions;

    public CommvaultClientHealthSummaryService(ProviderConnectionRepository connections,
                                               CommvaultClientScopeRepository clientScopes,
                                               BackupJobRepository jobs,
                                               BackupExecutionRepository executions) {
        this.connections = connections;
        this.clientScopes = clientScopes;
        this.jobs = jobs;
        this.executions = executions;
    }

    @Transactional(readOnly = true)
    public CommvaultClientsHealthResponse getClientsHealth(UUID connectionId) {
        String tenantId = TenantContext.getCurrentTenant();
        if (tenantId == null) {
            throw new AccessDeniedException("No active tenant context");
        }

        ProviderConnection connection = connections.findById(connectionId)
                .orElseThrow(() -> ApiException.notFound("Connection not found"));

        if (!tenantId.equals(connection.getTenantId())) {
            throw new AccessDeniedException("Unauthorized connection access");
        }

        if (connection.getProviderType() != ProviderType.BACKUP
                || !"COMMVAULT".equalsIgnoreCase(connection.getProviderName())) {
            throw ApiException.badRequest("Connection is not a Commvault backup provider");
        }

        boolean isEnabled = connection.isEnabled();
        String connectionStatus = connection.getStatus() != null ? connection.getStatus().name() : "UNKNOWN";
        String connectionLastError = connection.getLastError();
        Instant lastSuccessfulSyncAt = connection.getLastSuccessfulSyncAt();
        Instant syncReferenceAt = lastSuccessfulSyncAt;
        Instant lastSuccessfulJobSyncAt = connection.getLastSuccessfulJobSyncAt();

        // Trong Phase 1 chua co moc job sync rieng theo client:
        // - Do moi cua jobs de UNVERIFIED
        // - Khong suy SYNC_FAILED hay isStale=true tu loi phase khac
        // - Voi connection disabled, da co co disabled rieng (connectionEnabled / isEnabled)
        String jobDataFreshnessStatus = "UNVERIFIED";
        String dataFreshnessStatus = "UNVERIFIED";
        Boolean isStale = null;

        // 1. Doc scopes cho tenant va connection nay
        List<CommvaultClientScope> scopes = clientScopes
                .findByTenantIdAndProviderConnectionIdOrderByClientId(tenantId, connectionId);

        if (scopes.isEmpty()) {
            return new CommvaultClientsHealthResponse(
                    connectionId,
                    isEnabled,
                    connectionStatus,
                    connectionLastError,
                    lastSuccessfulSyncAt,
                    syncReferenceAt,
                    lastSuccessfulJobSyncAt,
                    dataFreshnessStatus,
                    jobDataFreshnessStatus,
                    isStale,
                    List.of()
            );
        }

        // 2. Gioi han truy van jobs theo dung scoped clients (database-level filtering, khong nap toan bo connection)
        List<BackupJob> scopedJobs = jobs.findScopedJobsByConnection(tenantId, connectionId);

        // 3. Gioi han truy van executions theo dung danh sach job IDs trong scope (khong nap lich su toan bo connection)
        List<UUID> scopedJobIds = scopedJobs.stream().map(BackupJob::getId).toList();
        List<BackupExecution> scopedExecutions = scopedJobIds.isEmpty()
                ? List.of()
                : executions.findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(tenantId, connectionId, scopedJobIds);

        Map<UUID, List<BackupExecution>> execsByJobId = scopedExecutions.stream()
                .collect(Collectors.groupingBy(BackupExecution::getJobId));

        for (List<BackupExecution> list : execsByJobId.values()) {
            list.sort((e1, e2) -> {
                if (e1.getStartedAt() == null && e2.getStartedAt() == null) return 0;
                if (e1.getStartedAt() == null) return 1;
                if (e2.getStartedAt() == null) return -1;
                return e2.getStartedAt().compareTo(e1.getStartedAt());
            });
        }

        List<ClientHealthSummaryResponse> clientSummaries = new ArrayList<>();

        for (CommvaultClientScope scope : scopes) {
            String clientId = scope.getClientId();
            String prefix = "client:" + clientId + ":";

            List<BackupJob> matchedJobs = scopedJobs.stream()
                    .filter(j -> j.getProviderObjectId() != null && j.getProviderObjectId().startsWith(prefix))
                    .toList();

            String clientName = resolveClientName(matchedJobs, clientId);

            if (matchedJobs.isEmpty()) {
                clientSummaries.add(new ClientHealthSummaryResponse(
                        clientId,
                        clientName,
                        ClientRollupStatus.NO_RECORDED_EXECUTIONS_IN_DB,
                        null,
                        null,
                        false,
                        false,
                        "UNVERIFIED",
                        List.of()
                ));
                continue;
            }

            List<SubclientHealthResponse> subclientHealths = new ArrayList<>();
            for (BackupJob job : matchedJobs) {
                String subclientId = parseSubclientId(job.getProviderObjectId());
                String subclientName = parseSubclientName(job.getName());

                List<BackupExecution> jobExecs = execsByJobId.getOrDefault(job.getId(), List.of());
                SubclientHealthResponse sh = computeSubclientHealth(job.getId(), subclientId, subclientName, jobExecs);
                subclientHealths.add(sh);
            }

            ClientHealthSummaryResponse clientHealth = rollupClientHealth(clientId, clientName, subclientHealths);
            clientSummaries.add(clientHealth);
        }

        return new CommvaultClientsHealthResponse(
                connectionId,
                isEnabled,
                connectionStatus,
                connectionLastError,
                lastSuccessfulSyncAt,
                syncReferenceAt,
                lastSuccessfulJobSyncAt,
                dataFreshnessStatus,
                jobDataFreshnessStatus,
                isStale,
                clientSummaries
        );
    }

    private SubclientHealthResponse computeSubclientHealth(UUID jobId, String subclientId, String subclientName,
                                                           List<BackupExecution> execs) {
        if (execs == null || execs.isEmpty()) {
            return new SubclientHealthResponse(
                    subclientId,
                    subclientName,
                    jobId,
                    SubclientRunOutcome.NO_RECORDED_EXECUTIONS_IN_DB,
                    null,
                    null,
                    false,
                    false
            );
        }

        BackupExecution latest = execs.get(0);
        SubclientRunOutcome outcome = mapOutcome(latest.getStatus());

        // Tinh streak loi lien tiep tu execution completed moi nhat lui dan
        // In-flight executions (RUNNING, PENDING) chua hoan tat nen bo qua, khong che / khong reset streak da biet
        int failureStreak = 0;
        for (BackupExecution ex : execs) {
            if (ex.getStatus() == BackupExecutionStatus.RUNNING || ex.getStatus() == BackupExecutionStatus.PENDING) {
                continue;
            }
            if (ex.getStatus() == BackupExecutionStatus.FAILED) {
                failureStreak++;
            } else {
                break;
            }
        }

        // Tinh lastSuccessfulRunAt tu execution SUCCESS gan nhat
        Instant lastSuccess = null;
        boolean estimated = false;
        boolean missing = false;

        for (BackupExecution ex : execs) {
            if (ex.getStatus() == BackupExecutionStatus.SUCCESS) {
                if (ex.getFinishedAt() != null) {
                    lastSuccess = ex.getFinishedAt();
                    estimated = false;
                    missing = false;
                    break;
                } else if (ex.getDurationSeconds() != null && ex.getDurationSeconds() >= 0 && ex.getStartedAt() != null) {
                    lastSuccess = ex.getStartedAt().plusSeconds(ex.getDurationSeconds());
                    estimated = true;
                    missing = false;
                    break;
                } else {
                    // SUCCESS nhung thieu ca finished_at va duration_seconds: KHONG thay bang started_at
                    lastSuccess = null;
                    estimated = false;
                    missing = true;
                    break;
                }
            }
        }

        return new SubclientHealthResponse(
                subclientId,
                subclientName,
                jobId,
                outcome,
                failureStreak,
                lastSuccess,
                estimated,
                missing
        );
    }

    private ClientHealthSummaryResponse rollupClientHealth(String clientId, String clientName,
                                                           List<SubclientHealthResponse> subclients) {
        if (subclients == null || subclients.isEmpty()) {
            return new ClientHealthSummaryResponse(
                    clientId,
                    clientName,
                    ClientRollupStatus.NO_RECORDED_EXECUTIONS_IN_DB,
                    null,
                    null,
                    false,
                    false,
                    "UNVERIFIED",
                    List.of()
            );
        }

        ClientRollupStatus rollupStatus;

        boolean hasFailed = subclients.stream().anyMatch(s -> s.lastRunOutcome() == SubclientRunOutcome.LAST_RUN_FAILED
                || (s.observedConsecutiveFailures() != null && s.observedConsecutiveFailures() > 0));
        boolean hasWarning = subclients.stream().anyMatch(s -> s.lastRunOutcome() == SubclientRunOutcome.LAST_RUN_WARNING);
        boolean hasCancelled = subclients.stream().anyMatch(s -> s.lastRunOutcome() == SubclientRunOutcome.CANCELLED);
        boolean hasRunning = subclients.stream().anyMatch(s -> s.lastRunOutcome() == SubclientRunOutcome.RUNNING);
        boolean hasPending = subclients.stream().anyMatch(s -> s.lastRunOutcome() == SubclientRunOutcome.PENDING);
        boolean hasUnknown = subclients.stream().anyMatch(s -> s.lastRunOutcome() == SubclientRunOutcome.UNKNOWN);
        boolean allUnrecorded = subclients.stream().allMatch(s -> s.lastRunOutcome() == SubclientRunOutcome.NO_RECORDED_EXECUTIONS_IN_DB);
        boolean anyUnrecorded = subclients.stream().anyMatch(s -> s.lastRunOutcome() == SubclientRunOutcome.NO_RECORDED_EXECUTIONS_IN_DB);
        boolean allSuccess = !subclients.isEmpty() && subclients.stream().allMatch(s -> s.lastRunOutcome() == SubclientRunOutcome.LAST_RUN_SUCCESS);

        if (hasFailed) {
            rollupStatus = ClientRollupStatus.HAS_FAILED_SUBCLIENT;
        } else if (hasWarning) {
            rollupStatus = ClientRollupStatus.HAS_WARNING_SUBCLIENT;
        } else if (hasCancelled) {
            rollupStatus = ClientRollupStatus.HAS_CANCELLED_SUBCLIENT;
        } else if (hasRunning) {
            rollupStatus = ClientRollupStatus.ACTIVE_RUNNING;
        } else if (hasPending) {
            rollupStatus = ClientRollupStatus.ACTIVE_PENDING;
        } else if (hasUnknown) {
            rollupStatus = ClientRollupStatus.HAS_UNKNOWN_SUBCLIENT;
        } else if (allUnrecorded) {
            rollupStatus = ClientRollupStatus.NO_RECORDED_EXECUTIONS_IN_DB;
        } else if (anyUnrecorded) {
            rollupStatus = ClientRollupStatus.PARTIAL_DATA;
        } else if (allSuccess) {
            rollupStatus = ClientRollupStatus.ALL_OBSERVED_SUBCLIENTS_SUCCESS;
        } else {
            rollupStatus = ClientRollupStatus.PARTIAL_DATA;
        }

        // Tinh streak o cap Client: lay max cua cac streak khac null; neu tat ca null thi tra ve null
        List<Integer> nonNullStreaks = subclients.stream()
                .map(SubclientHealthResponse::observedConsecutiveFailures)
                .filter(Objects::nonNull)
                .toList();

        Integer clientStreak = nonNullStreaks.isEmpty() ? null : Collections.max(nonNullStreaks);

        // Tinh lastSuccess o cap Client: lay moc thoi gian moi nhat trong so cac subclient
        List<Instant> nonNullSuccesses = subclients.stream()
                .map(SubclientHealthResponse::lastSuccessfulRunAt)
                .filter(Objects::nonNull)
                .toList();

        Instant clientLastSuccess = nonNullSuccesses.isEmpty() ? null : Collections.max(nonNullSuccesses);

        boolean clientEstimated = false;
        boolean clientMissing = false;

        if (clientLastSuccess != null) {
            // Tim subclient co moc thanh cong nay xem co bi estimated khong
            clientEstimated = subclients.stream()
                    .anyMatch(s -> clientLastSuccess.equals(s.lastSuccessfulRunAt()) && s.finishedAtEstimated());
        } else {
            clientMissing = subclients.stream().anyMatch(SubclientHealthResponse::finishedAtMissing);
        }

        return new ClientHealthSummaryResponse(
                clientId,
                clientName,
                rollupStatus,
                clientStreak,
                clientLastSuccess,
                clientEstimated,
                clientMissing,
                "UNVERIFIED",
                subclients
        );
    }

    private SubclientRunOutcome mapOutcome(BackupExecutionStatus status) {
        if (status == null) return SubclientRunOutcome.UNKNOWN;
        return switch (status) {
            case SUCCESS -> SubclientRunOutcome.LAST_RUN_SUCCESS;
            case FAILED -> SubclientRunOutcome.LAST_RUN_FAILED;
            case WARNING -> SubclientRunOutcome.LAST_RUN_WARNING;
            case CANCELLED -> SubclientRunOutcome.CANCELLED;
            case RUNNING -> SubclientRunOutcome.RUNNING;
            case PENDING -> SubclientRunOutcome.PENDING;
            case UNKNOWN -> SubclientRunOutcome.UNKNOWN;
        };
    }

    private String resolveClientName(List<BackupJob> jobs, String clientId) {
        for (BackupJob job : jobs) {
            if (job.getSourceName() != null && !job.getSourceName().isBlank()) {
                return job.getSourceName();
            }
        }
        return "Client ID: " + clientId;
    }

    private String parseSubclientId(String providerObjectId) {
        if (providerObjectId == null) return null;
        int subIdx = providerObjectId.indexOf(":subclient:");
        if (subIdx != -1) {
            return providerObjectId.substring(subIdx + ":subclient:".length());
        }
        // Khong coi job ID hoac providerObjectId khong co subclient la subclient ID
        return null;
    }

    private String parseSubclientName(String jobName) {
        if (jobName == null || jobName.isBlank()) return "Unnamed Job/Subclient";
        int slashIdx = jobName.lastIndexOf(" / ");
        if (slashIdx != -1) {
            return jobName.substring(slashIdx + 3);
        }
        return jobName;
    }
}
