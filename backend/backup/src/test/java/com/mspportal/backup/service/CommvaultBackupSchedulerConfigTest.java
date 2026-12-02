package com.mspportal.backup.service;

import com.mspportal.common.tenant.TenantEntitlementChecker;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Spring context test verifying the exact property resolution of
 * {@code msp.backup.commvault.sync-alerts} for {@link CommvaultBackupScheduler}.
 */
class CommvaultBackupSchedulerConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(ProviderConnectionRepository.class, () -> mock(ProviderConnectionRepository.class))
            .withBean(CommvaultJobSyncService.class, () -> mock(CommvaultJobSyncService.class))
            .withBean(CommvaultStorageSyncService.class, () -> mock(CommvaultStorageSyncService.class))
            .withBean(CommvaultAlertSyncService.class, () -> mock(CommvaultAlertSyncService.class))
            .withBean(CommvaultSyncLock.class, () -> mock(CommvaultSyncLock.class))
            .withBean(TenantEntitlementChecker.class, () -> mock(TenantEntitlementChecker.class))
            .withUserConfiguration(CommvaultBackupScheduler.class);

    @Test
    void syncAlertsEnabled_defaultsToFalse_whenPropertyNotDeclared() {
        runner.run(context -> {
            CommvaultBackupScheduler scheduler = context.getBean(CommvaultBackupScheduler.class);
            assertFalse(scheduler.isSyncAlertsEnabled(),
                    "When msp.backup.commvault.sync-alerts is undeclared in Spring context, it must default to false");
        });
    }

    @Test
    void syncAlertsEnabled_resolvesToTrue_whenPropertySetToTrue() {
        runner.withPropertyValues("msp.backup.commvault.sync-alerts=true")
                .run(context -> {
                    CommvaultBackupScheduler scheduler = context.getBean(CommvaultBackupScheduler.class);
                    assertTrue(scheduler.isSyncAlertsEnabled(),
                            "When msp.backup.commvault.sync-alerts=true is declared in Spring context, it must resolve to true");
                });
    }

    @Test
    void syncAlertsEnabled_resolvesToFalse_whenPropertySetToFalse() {
        runner.withPropertyValues("msp.backup.commvault.sync-alerts=false")
                .run(context -> {
                    CommvaultBackupScheduler scheduler = context.getBean(CommvaultBackupScheduler.class);
                    assertFalse(scheduler.isSyncAlertsEnabled(),
                            "When msp.backup.commvault.sync-alerts=false is declared in Spring context, it must resolve to false");
                });
    }
}
