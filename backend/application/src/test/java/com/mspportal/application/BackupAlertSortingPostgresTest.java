package com.mspportal.application;

import com.mspportal.auth.entity.Tenant;
import com.mspportal.auth.repository.TenantRepository;
import com.mspportal.backup.dto.BackupAlertResponse;
import com.mspportal.backup.entity.BackupAlert;
import com.mspportal.backup.enums.BackupAlertSeverity;
import com.mspportal.backup.enums.BackupAlertStatus;
import com.mspportal.backup.repository.BackupAlertRepository;
import com.mspportal.backup.service.BackupAlertService;
import com.mspportal.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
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
class BackupAlertSortingPostgresTest {

    @Autowired
    BackupAlertService alertService;

    @Autowired
    BackupAlertRepository alertRepository;

    @Autowired
    TenantRepository tenantRepository;

    private String tenantId;

    @BeforeEach
    void setUp() {
        tenantId = "sort-test-" + UUID.randomUUID().toString().substring(0, 8);
        Tenant tenant = new Tenant();
        tenant.setName("Tenant " + tenantId);
        tenant.setTenantIdentifier(tenantId);
        tenantRepository.saveAndFlush(tenant);

        TenantContext.setCurrentTenant(tenantId);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void postgresqlSorting_ordersByExternalDetectedAtDesc_nullsLast_withDeterministicTieBreaker() {
        // 1. Create alerts with identical detected times, distinct detected times, and null detected times
        Instant sameDetectedTime = Instant.parse("2026-11-04T10:23:18Z");
        Instant earlierDetectedTime = Instant.parse("2026-11-03T04:42:18Z");

        // Alert A: detected at 10:23:18, created earlier
        BackupAlert alertA = new BackupAlert();
        alertA.setTenantId(tenantId);
        alertA.setTitle("Alert A (Same Time, Created Earlier)");
        alertA.setStatus(BackupAlertStatus.OPEN);
        alertA.setSeverity(BackupAlertSeverity.INFO);
        alertA.setExternalDetectedAt(sameDetectedTime);
        alertA = alertRepository.saveAndFlush(alertA);

        // Alert B: detected at 10:23:18, created later
        BackupAlert alertB = new BackupAlert();
        alertB.setTenantId(tenantId);
        alertB.setTitle("Alert B (Same Time, Created Later)");
        alertB.setStatus(BackupAlertStatus.OPEN);
        alertB.setSeverity(BackupAlertSeverity.INFO);
        alertB.setExternalDetectedAt(sameDetectedTime);
        alertB = alertRepository.saveAndFlush(alertB);

        // Alert C: detected on Nov 3
        BackupAlert alertC = new BackupAlert();
        alertC.setTenantId(tenantId);
        alertC.setTitle("Alert C (Earlier Detected)");
        alertC.setStatus(BackupAlertStatus.OPEN);
        alertC.setSeverity(BackupAlertSeverity.WARNING);
        alertC.setExternalDetectedAt(earlierDetectedTime);
        alertC = alertRepository.saveAndFlush(alertC);

        // Alert D: legacy alert (external_detected_at is NULL)
        BackupAlert alertD = new BackupAlert();
        alertD.setTenantId(tenantId);
        alertD.setTitle("Alert D (Legacy Alert, Null Detected Time)");
        alertD.setStatus(BackupAlertStatus.OPEN);
        alertD.setSeverity(BackupAlertSeverity.CRITICAL);
        alertD.setExternalDetectedAt(null);
        alertD = alertRepository.saveAndFlush(alertD);

        // 2. Query Page 0 (size 2) sorting by externalDetectedAt DESC
        Page<BackupAlertResponse> page0 = alertService.listAlerts(
                tenantId,
                PageRequest.of(0, 2, Sort.by(Sort.Direction.DESC, "externalDetectedAt")),
                null, null, null
        );

        assertEquals(4, page0.getTotalElements(), "Must have 4 total alerts");
        assertEquals(2, page0.getContent().size(), "Page 0 must have 2 alerts");

        List<UUID> page0Ids = page0.getContent().stream().map(BackupAlertResponse::getId).toList();
        // The two alerts with detected time 10:23:18 must occupy Page 0
        assertTrue(page0Ids.contains(alertA.getId()));
        assertTrue(page0Ids.contains(alertB.getId()));
        // Null alert must NEVER be on Page 0!
        assertFalse(page0Ids.contains(alertD.getId()), "Legacy alert with NULL detected time must not be placed at top");
        // Earlier Nov 3 alert must not be on Page 0
        assertFalse(page0Ids.contains(alertC.getId()));

        // 3. Query Page 1 (size 2)
        Page<BackupAlertResponse> page1 = alertService.listAlerts(
                tenantId,
                PageRequest.of(1, 2, Sort.by(Sort.Direction.DESC, "externalDetectedAt")),
                null, null, null
        );

        assertEquals(2, page1.getContent().size(), "Page 1 must have 2 alerts");
        List<UUID> page1Ids = page1.getContent().stream().map(BackupAlertResponse::getId).toList();

        // Page 1 must have Alert C (earlier detected) first, followed by Alert D (NULL detected time)
        assertEquals(alertC.getId(), page1Ids.get(0), "Nov 3 alert must come before legacy NULL alert");
        assertEquals(alertD.getId(), page1Ids.get(1), "Legacy alert with NULL detected time must be last (NULLS LAST)");

        // 4. Verify no duplicates across pagination boundaries
        for (UUID id : page0Ids) {
            assertFalse(page1Ids.contains(id), "No alert should appear in both Page 0 and Page 1");
        }
    }
}
