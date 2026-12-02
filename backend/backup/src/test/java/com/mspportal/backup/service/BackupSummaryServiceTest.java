package com.mspportal.backup.service;

import com.mspportal.backup.dto.BackupSummaryResponse;
import com.mspportal.backup.entity.BackupRepository;
import com.mspportal.backup.enums.BackupRepositoryStatus;
import com.mspportal.backup.enums.BackupRepositoryType;
import com.mspportal.backup.repository.BackupAlertRepository;
import com.mspportal.backup.repository.BackupExecutionRepository;
import com.mspportal.backup.repository.BackupJobRepository;
import com.mspportal.backup.repository.BackupRepositoryRepository;
import com.mspportal.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class BackupSummaryServiceTest {

    private final BackupRepositoryRepository repositoryRepository = mock(BackupRepositoryRepository.class);
    private final BackupJobRepository jobRepository = mock(BackupJobRepository.class);
    private final BackupExecutionRepository executionRepository = mock(BackupExecutionRepository.class);
    private final BackupAlertRepository alertRepository = mock(BackupAlertRepository.class);
    private final BackupServiceHelper helper = mock(BackupServiceHelper.class);

    private BackupSummaryService service;

    @BeforeEach
    void setUp() {
        service = new BackupSummaryService(repositoryRepository, jobRepository, executionRepository, alertRepository, helper);
        when(helper.withTenantImpersonationResult(any(), any())).thenAnswer(invocation -> {
            Supplier<?> supplier = invocation.getArgument(1);
            return supplier.get();
        });
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void getSummary_onlyCountsActiveRepositoriesAndCapacity() {
        // Active repository: 1000 capacity, 400 used, ONLINE
        BackupRepository activeRepo = new BackupRepository();
        activeRepo.setName("Active Library");
        activeRepo.setStatus(BackupRepositoryStatus.ONLINE);
        activeRepo.setType(BackupRepositoryType.LOCAL);
        activeRepo.setCapacityBytes(1000L);
        activeRepo.setUsedBytes(400L);
        activeRepo.setActive(true);

        // Inactive repository: 2000 capacity, 1500 used, OFFLINE (was deleted from Commvault)
        BackupRepository inactiveRepo = new BackupRepository();
        inactiveRepo.setName("Inactive Library");
        inactiveRepo.setStatus(BackupRepositoryStatus.OFFLINE);
        inactiveRepo.setType(BackupRepositoryType.LOCAL);
        inactiveRepo.setCapacityBytes(2000L);
        inactiveRepo.setUsedBytes(1500L);
        inactiveRepo.setActive(false);

        when(repositoryRepository.findAll()).thenReturn(List.of(activeRepo, inactiveRepo));
        when(jobRepository.count()).thenReturn(1L);
        when(executionRepository.findAll()).thenReturn(List.of());
        when(alertRepository.findByStatus(any())).thenReturn(List.of());
        when(alertRepository.findByStatusAndSeverity(any(), any())).thenReturn(List.of());

        BackupSummaryResponse summary = service.getSummary("tenant-1");

        // Total and online repositories must ONLY count active repositories
        assertEquals(1, summary.getTotalRepositories(), "Only active repositories must be counted in overview");
        assertEquals(1, summary.getOnlineRepositories(), "Only active online repositories must be counted");

        // Total storage capacity and used must ONLY sum active repositories
        assertEquals(1000L, summary.getStorageCapacity(), "Storage capacity must exclude inactive repositories");
        assertEquals(400L, summary.getStorageUsed(), "Storage used must exclude inactive repositories");
        assertTrue(summary.isStorageUsedKnown());
        assertEquals(0, summary.getStorageUnmeasuredRepositories());
    }
}
