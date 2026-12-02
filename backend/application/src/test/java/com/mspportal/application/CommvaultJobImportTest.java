package com.mspportal.application;

import com.mspportal.backup.dto.CommvaultBackupJobResponse;
import com.mspportal.backup.enums.BackupExecutionStatus;
import com.mspportal.backup.repository.BackupExecutionRepository;
import com.mspportal.backup.repository.BackupJobRepository;
import com.mspportal.backup.service.CommvaultJobImporter;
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

@SpringBootTest(classes = MSPApplication.class)
@ActiveProfiles("test")
class CommvaultJobImportTest {
    @Autowired CommvaultJobImporter importer;
    @Autowired ProviderConnectionRepository connections;
    @Autowired BackupJobRepository jobs;
    @Autowired BackupExecutionRepository executions;

    @AfterEach void clearTenant() { TenantContext.clear(); }

    @Test
    void importsAllConnectionClientsForItsTenantAndUpdatesSameCommvaultIds() {
        String tenant = "import-" + UUID.randomUUID();
        TenantContext.setCurrentTenant(tenant);
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId(tenant);
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);
        UUID connectionId = connections.saveAndFlush(connection).getId();
        var first = List.of(new CommvaultJobImporter.ClientJobs("3", "Customer server", List.of(
                source("8", "Pending"), source("10", "Failed to Start"))));
        var imported = importer.importJobs(tenant, connectionId, first, 0);
        assertEquals(1, imported.jobsCreated());
        assertEquals(2, imported.executionsCreated());
        var job = jobs.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenant, connectionId, "client:3:subclient:9").orElseThrow();
        assertNull(job.getRepositoryId());
        assertEquals(BackupExecutionStatus.FAILED,
                executions.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenant, connectionId, "10").orElseThrow().getStatus());

        var second = List.of(new CommvaultJobImporter.ClientJobs("3", "Customer server", List.of(
                source("8", "Completed"), source("10", "Failed to Start"))));
        var updated = importer.importJobs(tenant, connectionId, second, 0);
        assertEquals(0, updated.jobsCreated());
        assertEquals(0, updated.executionsCreated());
        assertEquals(2, updated.executionsUpdated());
        assertEquals(BackupExecutionStatus.SUCCESS,
                executions.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenant, connectionId, "8").orElseThrow().getStatus());
        assertEquals(2, executions.findByJobIdOrderByStartedAtDesc(job.getId()).size());

        TenantContext.setCurrentTenant("another-tenant");
        assertThrows(ApiException.class, () -> importer.importJobs(tenant, connectionId, first, 0));
        assertTrue(jobs.findByTenantIdAndProviderConnectionIdAndProviderObjectId("another-tenant", connectionId,
                "client:3:subclient:9").isEmpty());
    }

    private static CommvaultBackupJobResponse source(String id, String status) {
        return new CommvaultBackupJobResponse(id, "3", "9", "default", status, "Full",
                Instant.parse("2026-11-03T10:00:00Z"), 60L, 100d, null, null, null);
    }
}
