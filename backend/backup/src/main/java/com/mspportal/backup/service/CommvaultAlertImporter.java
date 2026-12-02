package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultAlertSyncResponse;
import com.mspportal.backup.dto.CommvaultAlertsSnapshot;
import com.mspportal.backup.dto.CommvaultConsoleAlertItem;
import com.mspportal.backup.entity.BackupAlert;
import com.mspportal.backup.entity.BackupExecution;
import com.mspportal.backup.enums.BackupAlertSeverity;
import com.mspportal.backup.enums.BackupAlertStatus;
import com.mspportal.backup.repository.BackupAlertRepository;
import com.mspportal.backup.repository.BackupExecutionRepository;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
public class CommvaultAlertImporter {

    private static final Logger log = LoggerFactory.getLogger(CommvaultAlertImporter.class);

    private static final Set<String> ACTIONABLE_CRITERIA = Set.of(
            "no data protection",
            "job failed",
            "job succeeded with errors",
            "job skipped",
            "job killed",
            "mediaagent offline",
            "library offline",
            "backup delayed",
            "backup window exceeded"
    );

    private final BackupAlertRepository alertRepository;
    private final BackupExecutionRepository executionRepository;

    public CommvaultAlertImporter(BackupAlertRepository alertRepository,
                                  BackupExecutionRepository executionRepository) {
        this.alertRepository = alertRepository;
        this.executionRepository = executionRepository;
    }

    @Transactional(rollbackFor = Throwable.class)
    public CommvaultAlertSyncResponse importAlerts(String tenantId, UUID connectionId, CommvaultAlertsSnapshot snapshot) {
        return importAlerts(tenantId, connectionId, snapshot, null);
    }

    @Transactional(rollbackFor = Throwable.class)
    public CommvaultAlertSyncResponse importAlerts(String tenantId, UUID connectionId, CommvaultAlertsSnapshot snapshot,
                                                   CommvaultSyncLock.Lease lease) {
        if (lease != null) {
            lease.ensureValid();
        }
        if (!tenantId.equals(TenantContext.getCurrentTenant())) {
            throw ApiException.forbidden("Tenant changed during alert sync");
        }

        // Strict completeness check: abort before any DB write if snapshot is not complete
        int totalExpected = snapshot.totalReported();
        int actualReceived = snapshot.allFeeds() != null ? snapshot.allFeeds().size() : 0;
        if (actualReceived != totalExpected) {
            String msg = String.format(
                    "Sync incomplete: Commvault returned partial alerts snapshot (%d expected, %d received). Aborting sync to preserve existing data.",
                    totalExpected, actualReceived
            );
            log.error(msg);
            throw ApiException.conflict(msg);
        }

        int importedCount = 0;
        int updatedCount = 0;
        int skippedCount = 0;

        for (CommvaultConsoleAlertItem item : snapshot.allFeeds()) {
            if (lease != null) {
                lease.ensureValid();
            }

            if (item.liveFeedId() == null || item.liveFeedId().isBlank()) {
                skippedCount++;
                continue;
            }

            // 1. Domain filter: must be related to backup / data protection (skip non-backup domains like Software Updates)
            if (!isBackupDomain(item.alertType())) {
                log.debug("Skipping non-backup Commvault alert liveFeedId={}, alertType={}", item.liveFeedId(), item.alertType());
                skippedCount++;
                continue;
            }

            // 2. Determine whether alert is an actionable incident or routine operational notification
            boolean actionable = isActionableAlert(item);

            // 3. Correlate with internal BackupExecution / BackupJob if jobId is present
            UUID linkedJobId = null;
            if (item.jobId() != null && item.jobId() > 0) {
                linkedJobId = executionRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(
                                tenantId, connectionId, String.valueOf(item.jobId()))
                        .map(BackupExecution::getJobId)
                        .orElse(null);
            }

            // 4. Idempotent upsert
            BackupAlert alert = alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(
                    tenantId, connectionId, item.liveFeedId()).orElse(null);

            if (alert == null) {
                alert = new BackupAlert();
                alert.setTenantId(tenantId);
                alert.setProviderConnectionId(connectionId);
                alert.setProviderName("COMMVAULT");
                alert.setProviderObjectId(item.liveFeedId());
                alert.setStatus(BackupAlertStatus.OPEN);
                importedCount++;
            } else {
                // IMPORTANT: Preserves existing ACKNOWLEDGED or RESOLVED status and resolvedAt!
                updatedCount++;
            }

            alert.setJobId(linkedJobId);
            alert.setSeverity(determineSeverity(item));
            alert.setProviderSeverity(item.severity());
            alert.setTitle(buildAlertTitle(item));
            alert.setMessage(buildAlertMessage(item));
            if (item.detectedTime() != null) {
                alert.setExternalDetectedAt(item.detectedTime());
            }
            alert.setClientName(resolveClientName(item));
            String providerClientId = (item.clientId() != null && !item.clientId().isBlank() && !"0".equals(item.clientId().trim()))
                    ? item.clientId().trim()
                    : null;
            alert.setProviderClientId(providerClientId);
            alert.setActionable(actionable);

            alertRepository.save(alert);
        }

        if (lease != null) {
            lease.ensureValid();
        }

        return new CommvaultAlertSyncResponse(totalExpected, actualReceived, importedCount, updatedCount, skippedCount);
    }

    public static boolean isBackupDomain(String alertType) {
        if (alertType == null || alertType.isBlank()) return false;
        String lower = alertType.trim().toLowerCase(Locale.ROOT);
        return lower.contains("data protection") || lower.contains("backup");
    }

    public static boolean isActionableAlert(CommvaultConsoleAlertItem item) {
        String criteria = item.alertCriteria() != null ? item.alertCriteria().trim().toLowerCase(Locale.ROOT) : "";
        Integer severity = item.severity();

        // Specific failure or SLA breach criteria
        if (ACTIONABLE_CRITERIA.contains(criteria)) {
            return true;
        }

        // Critical (1) or Warning (2) alerts
        if (severity != null && (severity == 1 || severity == 2)) {
            return true;
        }

        // Note: severity == 0 (Auto Pick) does NOT by itself prove an incident.
        // It is only actionable if its criteria indicates an issue (handled by ACTIONABLE_CRITERIA above).
        return false;
    }

    public static BackupAlertSeverity determineSeverity(CommvaultConsoleAlertItem item) {
        String criteria = item.alertCriteria() != null ? item.alertCriteria().trim().toLowerCase(Locale.ROOT) : "";
        // "No Data Protection": Keep as WARNING (needs verification); do not presume SLA breach or missing policy
        if ("no data protection".equals(criteria)) {
            return BackupAlertSeverity.WARNING;
        }
        return mapSeverity(item.severity());
    }

    public static BackupAlertSeverity mapSeverity(Integer raw) {
        if (raw == null) {
            return BackupAlertSeverity.UNKNOWN;
        }
        return switch (raw) {
            case 0 -> BackupAlertSeverity.AUTO_PICK;
            case 1 -> BackupAlertSeverity.CRITICAL;
            case 2 -> BackupAlertSeverity.WARNING;
            case 3 -> BackupAlertSeverity.INFO;
            default -> BackupAlertSeverity.UNKNOWN;
        };
    }

    public static String resolveClientName(CommvaultConsoleAlertItem item) {
        if (item.clientDisplayName() != null && !item.clientDisplayName().isBlank()) {
            return item.clientDisplayName().trim();
        }
        if (item.clientName() != null && !item.clientName().isBlank()) {
            return item.clientName().trim();
        }
        return null;
    }

    /**
     * Resolves a key identifying the client for distinct affected client counting.
     * <p>
     * Note: Keying by (connectionId, normalized clientName) when clientId is absent
     * has limitations if a client is renamed in Commvault or if two distinct VMs share
     * the exact same name within the same connection.
     */
    public static String resolveClientKey(BackupAlert a) {
        UUID connId = a.getProviderConnectionId();
        String connPrefix = connId != null ? connId.toString() : "none";
        if (a.getClientName() != null && !a.getClientName().isBlank()) {
            return connPrefix + ":name:" + a.getClientName().trim().toLowerCase(Locale.ROOT);
        }
        if (a.getProviderClientId() != null && !a.getProviderClientId().isBlank()) {
            return connPrefix + ":id:" + a.getProviderClientId().trim();
        }
        return null;
    }

    private String buildAlertTitle(CommvaultConsoleAlertItem item) {
        StringBuilder sb = new StringBuilder();
        if (item.alertCriteria() != null && !item.alertCriteria().isBlank()) {
            sb.append(item.alertCriteria().trim());
        } else if (item.alertName() != null && !item.alertName().isBlank()) {
            sb.append(item.alertName().trim());
        } else {
            sb.append("Commvault Backup Alert");
        }
        String clientName = item.clientDisplayName() != null && !item.clientDisplayName().isBlank()
                ? item.clientDisplayName().trim()
                : (item.clientName() != null && !item.clientName().isBlank() ? item.clientName().trim() : null);
        if (clientName != null) {
            sb.append(" - ").append(clientName);
        }
        String title = sb.toString();
        return title.length() > 255 ? title.substring(0, 255) : title;
    }

    private String buildAlertMessage(CommvaultConsoleAlertItem item) {
        StringBuilder sb = new StringBuilder();
        if (item.alertName() != null && !item.alertName().isBlank()) {
            sb.append("Rule: ").append(item.alertName().trim()).append("\n");
        }
        if (item.alertType() != null && !item.alertType().isBlank()) {
            sb.append("Type: ").append(item.alertType().trim()).append("\n");
        }
        if (item.alertCriteria() != null && !item.alertCriteria().isBlank()) {
            sb.append("Criteria: ").append(item.alertCriteria().trim()).append("\n");
        }
        if (item.clientName() != null && !item.clientName().isBlank()) {
            sb.append("Client: ").append(item.clientName().trim());
            if (item.clientDisplayName() != null && !item.clientDisplayName().isBlank()
                    && !item.clientDisplayName().equalsIgnoreCase(item.clientName())) {
                sb.append(" (").append(item.clientDisplayName().trim()).append(")");
            }
            sb.append("\n");
        }
        if (item.jobId() != null && item.jobId() > 0) {
            sb.append("Commvault Job ID: ").append(item.jobId()).append("\n");
        }
        if (item.timeValue() != null && !item.timeValue().isBlank()) {
            sb.append("Detected Time: ").append(item.timeValue().trim()).append("\n");
        }
        return sb.toString().trim();
    }
}
