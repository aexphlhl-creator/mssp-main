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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommvaultAlertImporterTest {

    private final BackupAlertRepository alertRepository = mock(BackupAlertRepository.class);
    private final BackupExecutionRepository executionRepository = mock(BackupExecutionRepository.class);
    private final CommvaultAlertImporter importer = new CommvaultAlertImporter(alertRepository, executionRepository);

    private final String tenantId = "tenant-a";
    private final UUID connectionId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        TenantContext.setCurrentTenant(tenantId);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void incompleteSnapshot_abortsBeforeDbWrite_andThrowsConflictException() {
        // Commvault reports 15 alerts, but feedsList has only 9
        List<CommvaultConsoleAlertItem> feeds = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            feeds.add(createFeed(String.valueOf(i), "Job Management - Data Protection", "No Data Protection", 3, (long) (1000 + i)));
        }
        CommvaultAlertsSnapshot incompleteSnapshot = new CommvaultAlertsSnapshot(15, 9, feeds);

        ApiException ex = assertThrows(ApiException.class, () ->
                importer.importAlerts(tenantId, connectionId, incompleteSnapshot)
        );

        assertEquals(409, ex.getStatus());
        assertTrue(ex.getMessage().contains("Sync incomplete: Commvault returned partial alerts snapshot (15 expected, 9 received)"));
        verifyNoInteractions(alertRepository);
    }

    @Test
    void leaseLostMidWayThroughImport_abortsImmediately_andThrowsConflictException() {
        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);
        // Valid at method entry (1) and on feed 1 (2), but lost on feed 2 (3)
        doNothing()
                .doNothing()
                .doThrow(ApiException.conflict("Sync lease was lost or expired for connection: " + connectionId))
                .when(lease).ensureValid();

        List<CommvaultConsoleAlertItem> feeds = List.of(
                createFeed("1", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 10L),
                createFeed("2", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 20L),
                createFeed("3", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 30L)
        );
        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(3, 3, feeds);

        ApiException ex = assertThrows(ApiException.class, () ->
                importer.importAlerts(tenantId, connectionId, snapshot, lease)
        );

        assertEquals(409, ex.getStatus());
        assertTrue(ex.getMessage().contains("Sync lease was lost or expired"));
        // Feed 3 must never be reached
        verify(alertRepository, never()).findByTenantIdAndProviderConnectionIdAndProviderObjectId(eq(tenantId), eq(connectionId), eq("3"));
    }

    @Test
    void lab9Feeds_filtersCorrectly_imports7DataProtectionAndSkips2SoftwareUpdates() {
        // Reconstruct exact 9 lab feeds
        List<CommvaultConsoleAlertItem> labFeeds = List.of(
                // 1 & 2: Software Updates (non-backup) -> SKIP
                createFeedWithClient("1", "Software Updates - Download Software", "Job Succeeded", 3, 1L, "0", "CommServe"),
                createFeedWithClient("2", "Software Updates - Download Software", "Job Succeeded", 3, 5L, "0", "CommServe"),
                // 3: Data Protection, Job Succeeded with Errors, severity 2 -> IMPORT (Actionable)
                createFeedWithClient("3", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 12L, null, "zabbix-vm"),
                // 4: Data Protection, Job Succeeded, severity 3 -> IMPORT (Routine, isActionable=false)
                createFeedWithClient("4", "Job Management - Data Protection", "Job Succeeded", 3, 13L, null, "zabbix-vm"),
                // 5, 6: Data Protection, No Data Protection, severity 3 -> IMPORT (Actionable, Warning)
                createFeedWithClient("5", "Job Management - Data Protection", "No Data Protection", 3, 1022L, null, "Trung-VM-Zabbix"),
                createFeedWithClient("6", "Job Management - Data Protection", "No Data Protection", 3, 1023L, null, "Trung-VM-Zabbix"),
                // 7, 8: Data Protection, No Data Protection, severity 3 -> IMPORT (Actionable, Warning)
                createFeedWithClient("7", "Job Management - Data Protection", "No Data Protection", 3, 1028L, null, "zabbix-vm"),
                createFeedWithClient("8", "Job Management - Data Protection", "No Data Protection", 3, 1027L, null, "zabbix-vm"),
                // 9: Data Protection, Job Activity, severity 3 -> IMPORT (Routine, isActionable=false)
                createFeedWithClient("9", "Job Management - Data Protection", "Job Activity", 3, 1026L, null, "zabbix-vm")
        );
        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(9, 9, labFeeds);

        when(alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(any(), any(), any()))
                .thenReturn(Optional.empty());
        when(alertRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        CommvaultAlertSyncResponse response = importer.importAlerts(tenantId, connectionId, snapshot);

        assertEquals(9, response.totalReported());
        assertEquals(9, response.feedsReceived());
        assertEquals(7, response.alertsImported(), "Must import all 7 Data Protection alerts (5 actionable + 2 routine)");
        assertEquals(2, response.alertsSkipped(), "Must skip 2 non-backup Software Updates feeds");
        assertEquals(0, response.alertsUpdated());

        // Verify that feed 3 was saved with WARNING, provider_severity = 2, isActionable = true
        verify(alertRepository).save(argThat(alert ->
                "3".equals(alert.getProviderObjectId())
                        && alert.getSeverity() == BackupAlertSeverity.WARNING
                        && Integer.valueOf(2).equals(alert.getProviderSeverity())
                        && alert.getStatus() == BackupAlertStatus.OPEN
                        && alert.isActionable()
                        && "zabbix-vm".equals(alert.getClientName())
        ));

        // Verify that feed 5 was saved with WARNING (needs verification), provider_severity = 3, isActionable = true
        verify(alertRepository).save(argThat(alert ->
                "5".equals(alert.getProviderObjectId())
                        && alert.getSeverity() == BackupAlertSeverity.WARNING
                        && Integer.valueOf(3).equals(alert.getProviderSeverity())
                        && alert.getStatus() == BackupAlertStatus.OPEN
                        && alert.isActionable()
                        && "Trung-VM-Zabbix".equals(alert.getClientName())
        ));

        // Verify that feeds 4 and 9 were saved with isActionable = false (Routine), severity = INFO
        verify(alertRepository).save(argThat(alert ->
                "4".equals(alert.getProviderObjectId())
                        && alert.getSeverity() == BackupAlertSeverity.INFO
                        && !alert.isActionable()
        ));
        verify(alertRepository).save(argThat(alert ->
                "9".equals(alert.getProviderObjectId())
                        && alert.getSeverity() == BackupAlertSeverity.INFO
                        && !alert.isActionable()
        ));

        // Verify that feeds 1 and 2 (Software Updates) were NEVER saved
        verify(alertRepository, never()).save(argThat(alert -> "1".equals(alert.getProviderObjectId())));
        verify(alertRepository, never()).save(argThat(alert -> "2".equals(alert.getProviderObjectId())));
    }

    @Test
    void idempotency_preservesAcknowledgedAndResolvedStatus_andDoesNotDuplicate() {
        CommvaultConsoleAlertItem feed3 = createFeed("3", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 12L);
        CommvaultConsoleAlertItem feed5 = createFeed("5", "Job Management - Data Protection", "No Data Protection", 3, 1022L);
        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(2, 2, List.of(feed3, feed5));

        // Simulate that feed 3 already exists as ACKNOWLEDGED, and feed 5 as RESOLVED
        BackupAlert existing3 = new BackupAlert();
        existing3.setId(UUID.randomUUID());
        existing3.setTenantId(tenantId);
        existing3.setProviderConnectionId(connectionId);
        existing3.setProviderObjectId("3");
        existing3.setStatus(BackupAlertStatus.ACKNOWLEDGED);

        BackupAlert existing5 = new BackupAlert();
        existing5.setId(UUID.randomUUID());
        existing5.setTenantId(tenantId);
        existing5.setProviderConnectionId(connectionId);
        existing5.setProviderObjectId("5");
        existing5.setStatus(BackupAlertStatus.RESOLVED);
        existing5.setResolvedAt(Instant.now().minusSeconds(3600));

        when(alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenantId, connectionId, "3"))
                .thenReturn(Optional.of(existing3));
        when(alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenantId, connectionId, "5"))
                .thenReturn(Optional.of(existing5));
        when(alertRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        CommvaultAlertSyncResponse response = importer.importAlerts(tenantId, connectionId, snapshot);

        assertEquals(0, response.alertsImported());
        assertEquals(2, response.alertsUpdated());
        assertEquals(0, response.alertsSkipped());

        // Status must NOT have been changed to OPEN
        assertEquals(BackupAlertStatus.ACKNOWLEDGED, existing3.getStatus(), "Existing alert #3 must stay ACKNOWLEDGED");
        assertEquals(BackupAlertStatus.RESOLVED, existing5.getStatus(), "Existing alert #5 must stay RESOLVED");
        assertNotNull(existing5.getResolvedAt());
    }

    @Test
    void severityMapping_autoPick_unknown_andExplicitLevels() {
        // 0 -> AUTO_PICK
        assertEquals(BackupAlertSeverity.AUTO_PICK, CommvaultAlertImporter.mapSeverity(0));
        // 1 -> CRITICAL
        assertEquals(BackupAlertSeverity.CRITICAL, CommvaultAlertImporter.mapSeverity(1));
        // 2 -> WARNING
        assertEquals(BackupAlertSeverity.WARNING, CommvaultAlertImporter.mapSeverity(2));
        // 3 -> INFO
        assertEquals(BackupAlertSeverity.INFO, CommvaultAlertImporter.mapSeverity(3));
        // null -> UNKNOWN (never AUTO_PICK)
        assertEquals(BackupAlertSeverity.UNKNOWN, CommvaultAlertImporter.mapSeverity(null));
        // -1, 99 -> UNKNOWN
        assertEquals(BackupAlertSeverity.UNKNOWN, CommvaultAlertImporter.mapSeverity(-1));
        assertEquals(BackupAlertSeverity.UNKNOWN, CommvaultAlertImporter.mapSeverity(99));

        // Test determineSeverity with "No Data Protection" -> WARNING
        CommvaultConsoleAlertItem ndpItem = createFeed("5", "Job Management - Data Protection", "No Data Protection", 3, 1022L);
        assertEquals(BackupAlertSeverity.WARNING, CommvaultAlertImporter.determineSeverity(ndpItem));
    }

    @Test
    void resolveClientKey_normalizesClientName_andHandlesMissingIdOrName() {
        UUID connId = UUID.randomUUID();

        // 1. Alert with clientName and no clientId
        BackupAlert a1 = new BackupAlert();
        a1.setProviderConnectionId(connId);
        a1.setClientName("Zabbix-VM ");
        assertEquals(connId + ":name:zabbix-vm", CommvaultAlertImporter.resolveClientKey(a1));

        // 2. Alert with same clientName lowercase -> identical key
        BackupAlert a2 = new BackupAlert();
        a2.setProviderConnectionId(connId);
        a2.setClientName("zabbix-vm");
        assertEquals(CommvaultAlertImporter.resolveClientKey(a1), CommvaultAlertImporter.resolveClientKey(a2));

        // 3. Alert with missing clientName but has providerClientId
        BackupAlert a3 = new BackupAlert();
        a3.setProviderConnectionId(connId);
        a3.setClientName(null);
        a3.setProviderClientId("105");
        assertEquals(connId + ":id:105", CommvaultAlertImporter.resolveClientKey(a3));

        // 4. Alert with missing clientName AND missing clientId -> returns null (not counted as a client)
        BackupAlert a4 = new BackupAlert();
        a4.setProviderConnectionId(connId);
        a4.setClientName(null);
        a4.setProviderClientId(null);
        assertNull(CommvaultAlertImporter.resolveClientKey(a4));
    }

    @Test
    void autoPickSeverityWithNonActionableCriteria_isNotImportedAsOpen() {
        // Commvault rule configured with severity 0 (Auto Pick), but event is routine "Job Activity"
        CommvaultConsoleAlertItem item = createFeed("100", "Job Management - Data Protection", "Job Activity", 0, 55L);
        assertFalse(CommvaultAlertImporter.isActionableAlert(item),
                "severity=0 does not prove an incident; routine Job Activity must not be actionable");

        // Commvault rule with severity 0, but criteria is "Job Failed" -> actionable!
        CommvaultConsoleAlertItem itemFailed = createFeed("101", "Job Management - Data Protection", "Job Failed", 0, 56L);
        assertTrue(CommvaultAlertImporter.isActionableAlert(itemFailed),
                "severity=0 with Job Failed criteria must be actionable");
    }

    @Test
    void correlatesJobIdWithBackupExecution() {
        CommvaultConsoleAlertItem item = createFeed("3", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 12L);
        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(1, 1, List.of(item));

        UUID internalJobId = UUID.randomUUID();
        BackupExecution exec = new BackupExecution();
        exec.setJobId(internalJobId);

        when(executionRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenantId, connectionId, "12"))
                .thenReturn(Optional.of(exec));
        when(alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(any(), any(), any()))
                .thenReturn(Optional.empty());
        when(alertRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        importer.importAlerts(tenantId, connectionId, snapshot);

        verify(alertRepository).save(argThat(alert -> internalJobId.equals(alert.getJobId())));
    }

    private CommvaultConsoleAlertItem createFeed(String liveFeedId, String alertType, String criteria, Integer severity, Long jobId) {
        return createFeedWithClient(liveFeedId, alertType, criteria, severity, jobId, "client-1", "client-1");
    }

    private CommvaultConsoleAlertItem createFeedWithClient(String liveFeedId, String alertType, String criteria,
                                                           Integer severity, Long jobId, String clientId, String clientName) {
        return new CommvaultConsoleAlertItem(
                liveFeedId,
                "Alert " + criteria,
                alertType,
                criteria,
                severity,
                8, // Commvault unread status
                jobId,
                clientId,
                clientName,
                clientName,
                Instant.now(),
                "2026-11-05 14:00:00",
                1,
                100L
        );
    }
}
