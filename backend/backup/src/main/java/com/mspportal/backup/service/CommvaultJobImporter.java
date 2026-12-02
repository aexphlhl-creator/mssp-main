package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultBackupJobResponse;
import com.mspportal.backup.dto.CommvaultJobSyncResponse;
import com.mspportal.backup.entity.BackupExecution;
import com.mspportal.backup.entity.BackupJob;
import com.mspportal.backup.enums.BackupExecutionStatus;
import com.mspportal.backup.enums.BackupJobStatus;
import com.mspportal.backup.repository.BackupExecutionRepository;
import com.mspportal.backup.repository.BackupJobRepository;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class CommvaultJobImporter {
    private final EntityManager entityManager;
    private final BackupJobRepository jobs;
    private final BackupExecutionRepository executions;

    public CommvaultJobImporter(EntityManager entityManager,
                                BackupJobRepository jobs, BackupExecutionRepository executions) {
        this.entityManager = entityManager;
        this.jobs = jobs;
        this.executions = executions;
    }

    public record ClientJobs(String clientId, String clientName, List<CommvaultBackupJobResponse> jobs) {}

    @Transactional
    public CommvaultJobSyncResponse importJobs(String tenantId, UUID connectionId, List<ClientJobs> batches,
                                               int clientsWithMoreJobs) {
        return importJobs(tenantId, connectionId, batches, clientsWithMoreJobs, null);
    }

    @Transactional
    public CommvaultJobSyncResponse importJobs(String tenantId, UUID connectionId, List<ClientJobs> batches,
                                               int clientsWithMoreJobs, CommvaultSyncLock.Lease lease) {
        if (lease != null) lease.ensureValid();
        if (!tenantId.equals(TenantContext.getCurrentTenant())) throw ApiException.forbidden("Tenant changed during sync");
        ProviderConnection connection = entityManager.find(ProviderConnection.class, connectionId, LockModeType.PESSIMISTIC_WRITE);
        if (connection == null || !tenantId.equals(connection.getTenantId()) || !connection.isEnabled()) {
            throw ApiException.forbidden("Commvault connection is no longer available to this tenant");
        }
        int jobsCreated = 0, jobsUpdated = 0, executionsCreated = 0, executionsUpdated = 0;
        for (ClientJobs batch : batches) {
            if (lease != null) lease.ensureValid();
            if (batch.jobs() == null) continue;
            for (CommvaultBackupJobResponse source : batch.jobs()) {
                if (lease != null) lease.ensureValid();
                if (!batch.clientId().equals(source.clientId())) continue;
                String subclientId = source.subclientId();
                String jobKey = "client:" + batch.clientId() + (subclientId == null || subclientId.isBlank()
                        ? ":job:" + source.jobId() : ":subclient:" + subclientId);
                BackupJob job = jobs.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenantId, connectionId, jobKey)
                        .orElse(null);
                if (job == null) {
                    job = new BackupJob();
                    job.setTenantId(tenantId);
                    job.setProviderConnectionId(connectionId);
                    job.setProviderName("COMMVAULT");
                    job.setProviderObjectId(jobKey);
                    job.setSchedule("Managed in Commvault");
                    job.setEnabled(true);
                    job.setStatus(BackupJobStatus.ACTIVE);
                    jobsCreated++;
                } else {
                    jobsUpdated++;
                }
                String clientName = batch.clientName() == null || batch.clientName().isBlank() ? batch.clientId() : batch.clientName();
                String subclientName = source.subclientName() == null || source.subclientName().isBlank()
                        ? "Subclient " + (subclientId == null || subclientId.isBlank() ? source.jobId() : subclientId)
                        : source.subclientName();
                job.setName(limit(clientName + " / " + subclientName, 255));
                job.setSourceType("COMMVAULT");
                job.setSourceName(limit(clientName, 255));
                if (source.startedAt() != null && (job.getLastRunAt() == null || source.startedAt().isAfter(job.getLastRunAt()))) {
                    job.setLastRunAt(source.startedAt());
                }
                job = jobs.saveAndFlush(job);

                BackupExecution execution = executions.findByTenantIdAndProviderConnectionIdAndProviderObjectId(
                        tenantId, connectionId, source.jobId()).orElse(null);
                if (execution == null) {
                    execution = new BackupExecution();
                    execution.setTenantId(tenantId);
                    execution.setProviderConnectionId(connectionId);
                    execution.setProviderName("COMMVAULT");
                    execution.setProviderObjectId(source.jobId());
                    executionsCreated++;
                } else {
                    executionsUpdated++;
                }
                execution.setJobId(job.getId());
                execution.setStartedAt(source.startedAt());
                execution.setDurationSeconds(source.elapsedSeconds());
                BackupExecutionStatus status = mapStatus(source.status());
                execution.setStatus(status);
                execution.setFinishedAt(finishedAt(source.startedAt(), source.elapsedSeconds(), status));
                execution.setErrorMessage(status == BackupExecutionStatus.FAILED ? limit("Commvault status: " + source.status(), 1000) : null);
                executions.save(execution);
            }
        }
        return new CommvaultJobSyncResponse(batches.size(), jobsCreated, jobsUpdated,
                executionsCreated, executionsUpdated, clientsWithMoreJobs);
    }

    static BackupExecutionStatus mapStatus(String raw) {
        String value = raw == null ? "" : raw.toLowerCase(Locale.ROOT).trim();
        if (value.contains("fail")) return BackupExecutionStatus.FAILED;
        if (value.contains("cancel") || value.contains("kill")) return BackupExecutionStatus.CANCELLED;
        if (value.contains("complete") && (value.contains("error") || value.contains("warning"))) return BackupExecutionStatus.WARNING;
        if (value.contains("complete") || value.contains("success")) return BackupExecutionStatus.SUCCESS;
        if (value.contains("pending") || value.contains("wait") || value.contains("queue") || value.contains("suspend")) return BackupExecutionStatus.PENDING;
        if (value.contains("run") || value.contains("progress")) return BackupExecutionStatus.RUNNING;
        return BackupExecutionStatus.UNKNOWN;
    }

    private static Instant finishedAt(Instant startedAt, Long seconds, BackupExecutionStatus status) {
        if (startedAt == null || seconds == null || seconds < 0 || status == BackupExecutionStatus.RUNNING
                || status == BackupExecutionStatus.PENDING || status == BackupExecutionStatus.UNKNOWN) return null;
        try {
            return startedAt.plusSeconds(seconds);
        } catch (DateTimeException | ArithmeticException ignored) {
            return null;
        }
    }

    private static String limit(String value, int length) {
        if (value == null) return null;
        return value.length() <= length ? value : value.substring(0, length);
    }
}
