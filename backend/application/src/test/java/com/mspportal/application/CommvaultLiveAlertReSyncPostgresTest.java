package com.mspportal.application;

import com.mspportal.backup.dto.CommvaultAlertSyncResponse;
import com.mspportal.backup.entity.BackupAlert;
import com.mspportal.backup.enums.BackupAlertSeverity;
import com.mspportal.backup.enums.BackupAlertStatus;
import com.mspportal.backup.repository.BackupAlertRepository;
import com.mspportal.backup.service.BackupAlertService;
import com.mspportal.backup.service.BackupAlertSummary;
import com.mspportal.backup.service.CommvaultAlertSyncService;
import com.mspportal.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = MSPApplication.class, properties = {
        "spring.datasource.url=${MSP_PG_TEST_URL}",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.datasource.username=${DB_USER:postgres}",
        "spring.datasource.password=${DB_PASS:localpassword123}",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"
})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class CommvaultLiveAlertReSyncPostgresTest {

    private static final UUID CONN_ID = UUID.fromString("a578d438-28fe-4858-abc7-8569be823ca7");
    private static final String TENANT_ID = "SYS_ADMIN";

    @Autowired
    CommvaultAlertSyncService syncService;

    @Autowired
    BackupAlertService alertService;

    @Autowired
    BackupAlertRepository alertRepository;

    @AfterEach
    void cleanup() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    @Test
    void liveReSyncCommvaultLab_increasesAlertsFrom5To7_andUpdatesKpisCorrectly() {
        // Set platform operator authentication with active SYS_ADMIN tenant context
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin@mspportal.local", "hash",
                        List.of(new SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"))));
        TenantContext.setCurrentTenant(TENANT_ID);

        // Perform live re-sync against Commvault lab API
        CommvaultAlertSyncResponse syncRes = syncService.sync(CONN_ID);
        assertNotNull(syncRes);

        System.out.println("Sync Result: totalReported=" + syncRes.totalReported()
                + ", feedsReceived=" + syncRes.feedsReceived()
                + ", imported=" + syncRes.alertsImported()
                + ", updated=" + syncRes.alertsUpdated()
                + ", skipped=" + syncRes.alertsSkipped());

        assertEquals(9, syncRes.totalReported());
        assertEquals(9, syncRes.feedsReceived());
        // 2 routine Data Protection alerts imported newly (feeds 4 & 9)
        assertEquals(2, syncRes.alertsImported(), "Must import 2 routine Data Protection alerts");
        // 5 existing actionable alerts updated idempotently (feeds 3, 5, 6, 7, 8)
        assertEquals(5, syncRes.alertsUpdated(), "Must update 5 existing actionable alerts with client_name and severity");
        // 2 Software Updates feeds skipped (feeds 1 & 2)
        assertEquals(2, syncRes.alertsSkipped(), "Must skip 2 Software Updates feeds");

        // Verify Database Records for SYS_ADMIN in PostgreSQL
        List<BackupAlert> dbAlerts = alertRepository.findByTenantId(TENANT_ID);
        assertEquals(7, dbAlerts.size(), "DB Dev must now have exactly 7 Data Protection alerts (up from 5)");

        for (BackupAlert alert : dbAlerts) {
            assertNotNull(alert.getClientName(), "clientName must be backfilled for feed " + alert.getProviderObjectId());
            assertFalse(alert.getClientName().isBlank());
        }

        // Verify actionable vs routine counts
        long actionableCount = dbAlerts.stream().filter(BackupAlert::isActionable).count();
        long routineCount = dbAlerts.stream().filter(a -> !a.isActionable()).count();
        assertEquals(5, actionableCount, "Must have 5 actionable alerts");
        assertEquals(2, routineCount, "Must have 2 routine alerts");

        // Verify KPI summary
        BackupAlertSummary summary = alertService.getSummary(TENANT_ID);
        assertNotNull(summary);
        assertEquals(7, summary.getTotal());
        assertEquals(5, summary.getOpen(), "Must have 5 OPEN actionable alerts");
        assertEquals(2, summary.getAffectedClients(), "Must have exactly 2 distinct affected clients (zabbix-vm and Trung-VM-Zabbix)");
        assertEquals(5, summary.getWarning(), "Must have 5 WARNING alerts (1 with errors + 4 needs verification)");
        assertEquals(0, summary.getCritical(), "Must have 0 CRITICAL alerts");
        assertEquals(2, summary.getRoutine(), "Must have 2 routine alerts");

        // Verify default actionable filter returns 5
        var actionablePage = alertService.listAlerts(TENANT_ID,
                org.springframework.data.domain.PageRequest.of(0, 10), null, null, null, true, null);
        assertEquals(5, actionablePage.getTotalElements());

        // Verify all history filter returns 7
        var allHistoryPage = alertService.listAlerts(TENANT_ID,
                org.springframework.data.domain.PageRequest.of(0, 10), null, null, null, null, null);
        assertEquals(7, allHistoryPage.getTotalElements());
    }
}
