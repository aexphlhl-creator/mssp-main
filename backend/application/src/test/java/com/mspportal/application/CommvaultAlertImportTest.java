package com.mspportal.application;

import com.mspportal.backup.dto.CommvaultAlertsSnapshot;
import com.mspportal.backup.dto.CommvaultConsoleAlertItem;
import com.mspportal.backup.repository.BackupAlertRepository;
import com.mspportal.backup.service.CommvaultAlertImporter;
import com.mspportal.backup.service.CommvaultSyncLock;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(classes = MSPApplication.class)
@ActiveProfiles("test")
class CommvaultAlertImportTest {

    @Autowired
    CommvaultAlertImporter importer;

    @Autowired
    ProviderConnectionRepository connections;

    @Autowired
    BackupAlertRepository alertRepository;

    @Autowired
    com.mspportal.backup.service.BackupAlertService alertService;

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void leaseLostMidImport_rollsBackTransaction_noPartialAlertsCommitted() {
        String tenant = "tenant-rollback-" + UUID.randomUUID().toString().substring(0, 8);
        TenantContext.setCurrentTenant(tenant);

        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId(tenant);
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);
        UUID connectionId = connections.saveAndFlush(connection).getId();

        // Feed 1 is valid actionable alert. Feed 2 is also valid.
        List<CommvaultConsoleAlertItem> feeds = List.of(
                createFeed("feed-rollback-1", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 101L),
                createFeed("feed-rollback-2", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 102L)
        );
        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(2, 2, feeds);

        // Simulate lease failure on feed 2
        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);
        doNothing() // method entry check
                .doNothing() // feed 1 iteration check
                .doThrow(ApiException.conflict("Sync lease was lost or expired for connection: " + connectionId)) // feed 2 check
                .when(lease).ensureValid();

        ApiException ex = assertThrows(ApiException.class, () ->
                importer.importAlerts(tenant, connectionId, snapshot, lease)
        );

        assertEquals(409, ex.getStatus());
        assertTrue(ex.getMessage().contains("Sync lease was lost or expired"));

        // Crucial transactional verification: feed-rollback-1 was processed, but because the transaction
        // rolled back, it MUST NOT exist in the database!
        var alert1 = alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(
                tenant, connectionId, "feed-rollback-1");
        assertTrue(alert1.isEmpty(), "Feed 1 must have been rolled back when lease was lost on Feed 2");

        var alert2 = alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(
                tenant, connectionId, "feed-rollback-2");
        assertTrue(alert2.isEmpty(), "Feed 2 must never have been saved");
    }

    @Test
    void completeSnapshotWithValidLease_commitsAllActionableAlerts() {
        String tenant = "tenant-commit-" + UUID.randomUUID().toString().substring(0, 8);
        TenantContext.setCurrentTenant(tenant);

        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId(tenant);
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);
        UUID connectionId = connections.saveAndFlush(connection).getId();

        List<CommvaultConsoleAlertItem> feeds = List.of(
                createFeed("feed-commit-1", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 201L),
                createFeed("feed-commit-2", "Job Management - Data Protection", "Job Succeeded", 3, 202L), // routine Data Protection alert
                createFeed("feed-commit-3", "Software Updates - Download Software", "Job Succeeded", 3, 203L) // Software Updates -> skipped
        );
        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(3, 3, feeds);

        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);

        var res = importer.importAlerts(tenant, connectionId, snapshot, lease);
        assertEquals(2, res.alertsImported(), "Must import 2 Data Protection alerts (1 actionable + 1 routine)");
        assertEquals(1, res.alertsSkipped(), "Must skip 1 Software Updates alert");

        var alert1 = alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(
                tenant, connectionId, "feed-commit-1");
        assertTrue(alert1.isPresent(), "Actionable alert must be committed to database");
        assertTrue(alert1.get().isActionable());

        var alert2 = alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(
                tenant, connectionId, "feed-commit-2");
        assertTrue(alert2.isPresent(), "Routine alert must also be committed for audit/history");
        assertFalse(alert2.get().isActionable());
    }

    @Test
    void labFeeds_idempotency_kpi5Actionable2Routine2Clients_andTenantIsolation() {
        String tenantA = "tenant-labA-" + UUID.randomUUID().toString().substring(0, 8);
        String tenantB = "tenant-labB-" + UUID.randomUUID().toString().substring(0, 8);

        // Connection for Tenant A
        TenantContext.setCurrentTenant(tenantA);
        ProviderConnection connA = new ProviderConnection();
        connA.setTenantId(tenantA);
        connA.setProviderType(ProviderType.BACKUP);
        connA.setProviderName("COMMVAULT");
        connA.setEnabled(true);
        UUID connAId = connections.saveAndFlush(connA).getId();

        // Connection for Tenant B
        TenantContext.setCurrentTenant(tenantB);
        ProviderConnection connB = new ProviderConnection();
        connB.setTenantId(tenantB);
        connB.setProviderType(ProviderType.BACKUP);
        connB.setProviderName("COMMVAULT");
        connB.setEnabled(true);
        UUID connBId = connections.saveAndFlush(connB).getId();

        // 9 feeds matching Commvault lab
        List<CommvaultConsoleAlertItem> labFeeds = List.of(
                // Feeds 1 & 2: Software Updates -> Skipped
                createFeedWithClient("1", "Software Updates - Download Software", "Job Succeeded", 3, 1L, "0", "CommServe"),
                createFeedWithClient("2", "Software Updates - Download Software", "Job Succeeded", 3, 5L, "0", "CommServe"),
                // Feed 3: Job Succeeded with Errors on zabbix-vm
                createFeedWithClient("3", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 12L, null, "zabbix-vm"),
                // Feed 4: Job Succeeded on zabbix-vm (Routine)
                createFeedWithClient("4", "Job Management - Data Protection", "Job Succeeded", 3, 13L, null, "zabbix-vm"),
                // Feeds 5 & 6: No Data Protection on Trung-VM-Zabbix
                createFeedWithClient("5", "Job Management - Data Protection", "No Data Protection", 3, 1022L, null, "Trung-VM-Zabbix"),
                createFeedWithClient("6", "Job Management - Data Protection", "No Data Protection", 3, 1023L, null, "Trung-VM-Zabbix"),
                // Feeds 7 & 8: No Data Protection on zabbix-vm
                createFeedWithClient("7", "Job Management - Data Protection", "No Data Protection", 3, 1028L, null, "zabbix-vm"),
                createFeedWithClient("8", "Job Management - Data Protection", "No Data Protection", 3, 1027L, null, "zabbix-vm"),
                // Feed 9: Job Activity on zabbix-vm (Routine)
                createFeedWithClient("9", "Job Management - Data Protection", "Job Activity", 3, 1026L, null, "zabbix-vm")
        );
        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(9, 9, labFeeds);

        // 1. Sync for Tenant A
        TenantContext.setCurrentTenant(tenantA);
        var syncResA = importer.importAlerts(tenantA, connAId, snapshot);
        assertEquals(7, syncResA.alertsImported(), "Must import 7 Data Protection feeds");
        assertEquals(2, syncResA.alertsSkipped(), "Must skip 2 Software Updates feeds");

        // Verify KPI for Tenant A
        var summaryA = alertService.getSummary(tenantA);
        assertEquals(7, summaryA.getTotal());
        assertEquals(5, summaryA.getOpen(), "Must count exactly 5 OPEN actionable alerts");
        assertEquals(5, summaryA.getWarning(), "Must count 5 WARNING actionable alerts (1 with errors + 4 needs verification)");
        assertEquals(0, summaryA.getCritical(), "Must count 0 CRITICAL alerts");
        assertEquals(2, summaryA.getRoutine(), "Must count 2 routine alerts");
        assertEquals(2, summaryA.getAffectedClients(), "Must count exactly 2 affected clients (zabbix-vm and Trung-VM-Zabbix)");

        // Verify Default Filter: listAlerts with isActionable=true returns 5 alerts
        var defaultPage = alertService.listAlerts(tenantA, org.springframework.data.domain.PageRequest.of(0, 10), null, null, null, true, null);
        assertEquals(5, defaultPage.getTotalElements(), "Default filter must show 5 actionable alerts");

        // Verify All History: listAlerts with isActionable=null returns all 7 Data Protection alerts
        var allPage = alertService.listAlerts(tenantA, org.springframework.data.domain.PageRequest.of(0, 10), null, null, null, null, null);
        assertEquals(7, allPage.getTotalElements(), "All History must show 7 alerts");

        // 2. Resolve 1 alert on Tenant A (e.g. Feed 3)
        var alert3 = alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenantA, connAId, "3").orElseThrow();
        alert3.setStatus(com.mspportal.backup.enums.BackupAlertStatus.RESOLVED);
        alert3.setResolvedAt(Instant.now());
        alertRepository.saveAndFlush(alert3);

        // 3. Re-sync for Tenant A (IDEMPOTENCY & STATUS PRESERVATION)
        var reSyncResA = importer.importAlerts(tenantA, connAId, snapshot);
        assertEquals(0, reSyncResA.alertsImported(), "No new alerts should be inserted");
        assertEquals(7, reSyncResA.alertsUpdated(), "All 7 alerts updated idempotently");

        var recheckedAlert3 = alertRepository.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenantA, connAId, "3").orElseThrow();
        assertEquals(com.mspportal.backup.enums.BackupAlertStatus.RESOLVED, recheckedAlert3.getStatus(), "RESOLVED status must be preserved");
        assertNotNull(recheckedAlert3.getResolvedAt(), "resolvedAt must be preserved");

        // Summary after resolving 1 alert: Open becomes 4, Resolved becomes 1
        var summaryAfterResolve = alertService.getSummary(tenantA);
        assertEquals(4, summaryAfterResolve.getOpen());
        assertEquals(1, summaryAfterResolve.getResolved());

        // 4. Tenant Isolation Check: Sync a different alert for Tenant B
        TenantContext.setCurrentTenant(tenantB);
        List<CommvaultConsoleAlertItem> feedsTenantB = List.of(
                createFeedWithClient("101", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 501L, null, "tenantB-server")
        );
        importer.importAlerts(tenantB, connBId, new CommvaultAlertsSnapshot(1, 1, feedsTenantB));

        // Verify Tenant B has only its 1 alert
        var summaryB = alertService.getSummary(tenantB);
        assertEquals(1, summaryB.getTotal());
        assertEquals(1, summaryB.getOpen());
        assertEquals(1, summaryB.getAffectedClients());

        // Verify Tenant A still has its 7 alerts and is NOT contaminated by Tenant B
        TenantContext.setCurrentTenant(tenantA);
        var reSummaryA = alertService.getSummary(tenantA);
        assertEquals(7, reSummaryA.getTotal());
    }

    @Test
    void missingClientNameAndId_notCountedAsAffectedClient() {
        String tenant = "tenant-sysalert-" + UUID.randomUUID().toString().substring(0, 8);
        TenantContext.setCurrentTenant(tenant);

        ProviderConnection conn = new ProviderConnection();
        conn.setTenantId(tenant);
        conn.setProviderType(ProviderType.BACKUP);
        conn.setProviderName("COMMVAULT");
        conn.setEnabled(true);
        UUID connId = connections.saveAndFlush(conn).getId();

        // Feed with missing clientName AND missing clientId (e.g. system alert)
        List<CommvaultConsoleAlertItem> feeds = List.of(
                createFeedWithClient("sys-1", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 901L, null, null)
        );
        importer.importAlerts(tenant, connId, new CommvaultAlertsSnapshot(1, 1, feeds));

        var summary = alertService.getSummary(tenant);
        assertEquals(1, summary.getOpen());
        assertEquals(0, summary.getAffectedClients(), "System alerts without client name or ID must not be counted as affected clients");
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
                8,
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
