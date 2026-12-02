package com.mspportal.application;

import com.mspportal.backup.dto.CommvaultAlertsSnapshot;
import com.mspportal.backup.dto.CommvaultConsoleAlertItem;
import com.mspportal.backup.dto.CommvaultJobSyncResponse;
import com.mspportal.backup.dto.CommvaultStorageSyncResponse;
import com.mspportal.backup.entity.BackupAlert;
import com.mspportal.backup.enums.BackupAlertSeverity;
import com.mspportal.backup.enums.BackupAlertStatus;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.backup.repository.BackupAlertRepository;
import com.mspportal.backup.service.CommvaultBackupScheduler;
import com.mspportal.backup.service.CommvaultBackupScheduler.SyncExecutionResult;
import com.mspportal.backup.service.CommvaultJobSyncService;
import com.mspportal.backup.service.CommvaultStorageSyncService;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.common.tenant.TenantEntitlementChecker;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.auth.entity.Tenant;
import com.mspportal.auth.repository.TenantRepository;
import com.mspportal.subscription.entity.Plan;
import com.mspportal.subscription.entity.TenantSubscription;
import com.mspportal.subscription.enums.FeatureKey;
import com.mspportal.subscription.enums.SubscriptionStatus;
import com.mspportal.subscription.repository.PlanRepository;
import com.mspportal.subscription.repository.TenantSubscriptionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Real PostgreSQL integration tests verifying the scheduled alert sync pipeline:
 * <ul>
 *   <li>Scheduled execution strictly through DB leases (no unleased execution).</li>
 *   <li>Strict tenant isolation (alerts for Tenant A are stored and visible only for Tenant A).</li>
 *   <li>Entitlement gating (Tenant B without BACKUP_ALERTS entitlement cleanly skips alerts).</li>
 *   <li>Idempotency and lifecycle preservation (re-sync preserves user-set ACKNOWLEDGED and RESOLVED).</li>
 *   <li>Atomic abortion and status protection on partial/corrupted alerts snapshot.</li>
 *   <li>Cycles with alerts disabled vs alerts enabled.</li>
 * </ul>
 */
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
public class CommvaultAlertScheduledSyncE2ETest {

    @Autowired
    CommvaultBackupScheduler scheduler;

    @Autowired
    BackupAlertRepository alertRepository;

    @Autowired
    ProviderConnectionRepository connectionRepository;

    @Autowired
    TenantRepository tenantRepository;

    @Autowired
    PlanRepository planRepository;

    @Autowired
    TenantSubscriptionRepository subscriptionRepository;

    @Autowired
    TenantEntitlementChecker entitlementChecker;

    @Autowired
    PlatformTransactionManager transactionManager;

    @MockBean
    CommvaultClient commvaultClient;

    @MockBean
    CommvaultJobSyncService jobSync;

    @MockBean
    CommvaultStorageSyncService storageSync;

    private String tenantA;
    private String tenantB;
    private UUID connAId;
    private UUID connBId;

    private <T> T asTenant(String tenant, Supplier<T> action) {
        TenantContext.setCurrentTenant(tenant);
        try {
            return new TransactionTemplate(transactionManager).execute(st -> action.get());
        } finally {
            TenantContext.clear();
        }
    }

    @BeforeEach
    void setUp() {
        // Explicitly enable alerts sync for scheduled sync tests
        ReflectionTestUtils.setField(scheduler, "syncAlertsEnabled", true);

        // Mock job and storage sync to succeed for scheduled sync tests
        when(jobSync.syncForScheduler(any(), any())).thenReturn(new CommvaultJobSyncResponse(1, 0, 1, 0, 1, 0));
        when(storageSync.syncForScheduler(any(), any())).thenReturn(new CommvaultStorageSyncResponse(1, 1, 2, 2, List.of()));

        String run = UUID.randomUUID().toString().substring(0, 8);
        tenantA = "e2e-a-" + run;
        tenantB = "e2e-b-" + run;

        // Plan with BACKUP_ALERTS for Tenant A
        Plan planWithAlerts = new Plan();
        planWithAlerts.setName("PLAN_WITH_ALERTS_" + run);
        planWithAlerts.setFeatures(EnumSet.of(FeatureKey.BACKUP_BASIC, FeatureKey.BACKUP_ALERTS));
        planRepository.saveAndFlush(planWithAlerts);

        // Plan WITHOUT BACKUP_ALERTS for Tenant B
        Plan planNoAlerts = new Plan();
        planNoAlerts.setName("PLAN_NO_ALERTS_" + run);
        planNoAlerts.setFeatures(EnumSet.of(FeatureKey.BACKUP_BASIC));
        planRepository.saveAndFlush(planNoAlerts);

        // Create Tenants
        for (String t : List.of(tenantA, tenantB)) {
            Tenant tenant = new Tenant();
            tenant.setName("Tenant " + t);
            tenant.setTenantIdentifier(t);
            tenantRepository.saveAndFlush(tenant);
        }

        // Subscriptions
        asTenant(tenantA, () -> {
            TenantSubscription subA = new TenantSubscription();
            subA.setTenantId(tenantA);
            subA.setPlan(planWithAlerts);
            subA.setStatus(SubscriptionStatus.ACTIVE);
            subA.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
            subA.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
            return subscriptionRepository.saveAndFlush(subA);
        });

        asTenant(tenantB, () -> {
            TenantSubscription subB = new TenantSubscription();
            subB.setTenantId(tenantB);
            subB.setPlan(planNoAlerts);
            subB.setStatus(SubscriptionStatus.ACTIVE);
            subB.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
            subB.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
            return subscriptionRepository.saveAndFlush(subB);
        });

        // Commvault connections
        connAId = asTenant(tenantA, () -> {
            ProviderConnection c = new ProviderConnection();
            c.setTenantId(tenantA);
            c.setProviderType(ProviderType.BACKUP);
            c.setProviderName("COMMVAULT");
            c.setBaseUrl("https://commvault-test.local:81");
            c.setEnabled(true);
            c.setStatus(ProviderStatus.CONNECTED);
            return connectionRepository.saveAndFlush(c).getId();
        });

        connBId = asTenant(tenantB, () -> {
            ProviderConnection c = new ProviderConnection();
            c.setTenantId(tenantB);
            c.setProviderType(ProviderType.BACKUP);
            c.setProviderName("COMMVAULT");
            c.setBaseUrl("https://commvault-test.local:81");
            c.setEnabled(true);
            c.setStatus(ProviderStatus.CONNECTED);
            return connectionRepository.saveAndFlush(c).getId();
        });
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void scheduledSync_tenantIsolation_andEntitlementFiltering_andIdempotency() {
        // Setup mock snapshot for Connection A: 7 Data Protection alerts (5 actionable, 2 routine) + 2 Software Updates skipped = 9 total
        List<CommvaultConsoleAlertItem> feeds = createSampleFeeds();
        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(9, 9, feeds);
        when(commvaultClient.fetchAlertsSnapshotForSync(eq(connAId))).thenReturn(snapshot);

        // 1. Verify Entitlement evaluation directly
        assertTrue(entitlementChecker.hasEntitlement(tenantA, "BACKUP_ALERTS"), "Tenant A must have BACKUP_ALERTS entitlement");
        assertFalse(entitlementChecker.hasEntitlement(tenantB, "BACKUP_ALERTS"), "Tenant B must NOT have BACKUP_ALERTS entitlement");

        // 2. Run Scheduled Sync for Connection A (strictly using real DB lease)
        ProviderConnection connA = connectionRepository.findById(connAId).orElseThrow();
        SyncExecutionResult syncAResult = scheduler.syncConnection(connA);
        assertEquals(SyncExecutionResult.SUCCESS, syncAResult, "Scheduled sync for Connection A must return SUCCESS");

        // Verify alerts created for Tenant A: exactly 7 (5 actionable, 2 routine)
        List<BackupAlert> alertsA = asTenant(tenantA, () -> alertRepository.findByTenantId(tenantA));
        assertEquals(7, alertsA.size(), "Tenant A must have exactly 7 Data Protection alerts");
        long actionableCount = alertsA.stream().filter(BackupAlert::isActionable).count();
        long routineCount = alertsA.stream().filter(a -> !a.isActionable()).count();
        assertEquals(5, actionableCount, "Must have 5 actionable alerts");
        assertEquals(2, routineCount, "Must have 2 routine alerts");

        // Verify Connection A status: succeeded once, lease released
        ProviderConnection updatedConnA = connectionRepository.findById(connAId).orElseThrow();
        assertNotNull(updatedConnA.getLastSyncAt());
        assertNotNull(updatedConnA.getLastSuccessfulSyncAt());
        assertNull(updatedConnA.getLastError());
        assertNull(updatedConnA.getSyncLeaseOwner(), "Sync lease must be released upon completion");

        // 3. Run Scheduled Sync for Connection B (Tenant B has NO entitlement)
        ProviderConnection connB = connectionRepository.findById(connBId).orElseThrow();
        SyncExecutionResult syncBResult = scheduler.syncConnection(connB);
        assertEquals(SyncExecutionResult.SUCCESS, syncBResult, "Scheduled sync for Connection B must return SUCCESS (cleanly skipping alerts)");

        // Verify Tenant B has 0 alerts (alerts phase was cleanly skipped due to entitlement)
        List<BackupAlert> alertsB = asTenant(tenantB, () -> alertRepository.findByTenantId(tenantB));
        assertEquals(0, alertsB.size(), "Tenant B must have 0 alerts because BACKUP_ALERTS is not entitled");
        verify(commvaultClient, never()).fetchAlertsSnapshotForSync(eq(connBId));

        // 4. Test Idempotency and Lifecycle Preservation on Tenant A
        // Acknowledge one alert and resolve another
        BackupAlert alertToAck = alertsA.get(0);
        BackupAlert alertToResolve = alertsA.get(1);
        Instant resolvedTimestamp = Instant.now().minus(2, ChronoUnit.HOURS);

        asTenant(tenantA, () -> {
            alertToAck.setStatus(BackupAlertStatus.ACKNOWLEDGED);
            alertRepository.saveAndFlush(alertToAck);

            alertToResolve.setStatus(BackupAlertStatus.RESOLVED);
            alertToResolve.setResolvedAt(resolvedTimestamp);
            alertRepository.saveAndFlush(alertToResolve);
            return null;
        });

        // Re-run scheduled sync on Tenant A
        SyncExecutionResult reSyncResult = scheduler.syncConnection(connA);
        assertEquals(SyncExecutionResult.SUCCESS, reSyncResult);

        // Verify: total count unchanged, ACKNOWLEDGED and RESOLVED preserved
        List<BackupAlert> reSyncedAlerts = asTenant(tenantA, () -> alertRepository.findByTenantId(tenantA));
        assertEquals(7, reSyncedAlerts.size(), "Total alerts must remain 7 (no duplicates)");

        BackupAlert reFetchedAck = asTenant(tenantA, () -> alertRepository.findById(alertToAck.getId()).orElseThrow());
        assertEquals(BackupAlertStatus.ACKNOWLEDGED, reFetchedAck.getStatus(), "ACKNOWLEDGED status must be preserved");

        BackupAlert reFetchedResolve = asTenant(tenantA, () -> alertRepository.findById(alertToResolve.getId()).orElseThrow());
        assertEquals(BackupAlertStatus.RESOLVED, reFetchedResolve.getStatus(), "RESOLVED status must be preserved");
        assertEquals(resolvedTimestamp.toEpochMilli(), reFetchedResolve.getResolvedAt().toEpochMilli(), "resolvedAt timestamp must be preserved");
    }

    @Test
    void scheduledSync_partialSnapshot_abortsAndPreservesExistingData_doesNotUpdateSuccessTimestamp() {
        // First sync succeeds
        List<CommvaultConsoleAlertItem> fullFeeds = createSampleFeeds();
        when(commvaultClient.fetchAlertsSnapshotForSync(eq(connAId))).thenReturn(new CommvaultAlertsSnapshot(9, 9, fullFeeds));

        ProviderConnection connA = connectionRepository.findById(connAId).orElseThrow();
        SyncExecutionResult firstSyncResult = scheduler.syncConnection(connA);
        assertEquals(SyncExecutionResult.SUCCESS, firstSyncResult);

        ProviderConnection connAfterSuccess = connectionRepository.findById(connAId).orElseThrow();
        Instant lastSuccess = connAfterSuccess.getLastSuccessfulSyncAt();
        assertNotNull(lastSuccess);

        // Second sync returns partial snapshot (reported 9, actual 4)
        List<CommvaultConsoleAlertItem> partialFeeds = fullFeeds.subList(0, 4);
        when(commvaultClient.fetchAlertsSnapshotForSync(eq(connAId))).thenReturn(new CommvaultAlertsSnapshot(9, 9, partialFeeds));

        // Re-run sync: must return FAILED because alerts phase aborted due to partial snapshot
        SyncExecutionResult secondSyncResult = scheduler.syncConnection(connAfterSuccess);
        assertEquals(SyncExecutionResult.FAILED, secondSyncResult, "Must return FAILED when a phase aborts");

        // Existing data preserved (still 7 alerts)
        List<BackupAlert> alerts = asTenant(tenantA, () -> alertRepository.findByTenantId(tenantA));
        assertEquals(7, alerts.size(), "Existing alerts must remain intact on partial sync failure");

        // Status updated: last_successful_sync_at NOT updated, last_error recorded
        ProviderConnection connAfterFailure = connectionRepository.findById(connAId).orElseThrow();
        assertEquals(lastSuccess.toEpochMilli(), connAfterFailure.getLastSuccessfulSyncAt().toEpochMilli(),
                "last_successful_sync_at must NOT be updated when a phase fails");
        assertNotNull(connAfterFailure.getLastError());
        assertTrue(connAfterFailure.getLastError().contains("partial alerts snapshot"),
                "last_error must record partial alerts snapshot failure");
        assertNull(connAfterFailure.getSyncLeaseOwner(), "Sync lease must be released even on failure");
    }

    @Test
    void scheduledSync_cycle1_alertsDisabled_and_cycle2_alertsEnabled_onRealDatabase() {
        List<CommvaultConsoleAlertItem> fullFeeds = createSampleFeeds();
        when(commvaultClient.fetchAlertsSnapshotForSync(eq(connAId)))
                .thenReturn(new CommvaultAlertsSnapshot(9, 9, fullFeeds));

        ProviderConnection connA = connectionRepository.findById(connAId).orElseThrow();

        // ── Cycle 1: Alerts Disabled ──────────────────────────────────────────
        ReflectionTestUtils.setField(scheduler, "syncAlertsEnabled", false);

        SyncExecutionResult cycle1Result = scheduler.syncConnection(connA);
        assertEquals(SyncExecutionResult.SUCCESS, cycle1Result, "Cycle 1 must succeed");

        // Verify: Jobs & storage ran, alerts phase did NOT run
        verify(commvaultClient, never()).fetchAlertsSnapshotForSync(any());
        List<BackupAlert> alertsAfterCycle1 = asTenant(tenantA, () -> alertRepository.findByTenantId(tenantA));
        assertEquals(0, alertsAfterCycle1.size(), "Cycle 1 must not import any alerts because alerts phase is disabled");

        ProviderConnection connAfterCycle1 = connectionRepository.findById(connAId).orElseThrow();
        assertNotNull(connAfterCycle1.getLastSuccessfulSyncAt(), "Cycle 1 last_successful_sync_at must be recorded");
        assertNull(connAfterCycle1.getLastError(), "Cycle 1 last_error must be null");
        assertNull(connAfterCycle1.getSyncLeaseOwner(), "Cycle 1 lease must be cleanly released in DB");
        Instant cycle1SuccessTimestamp = connAfterCycle1.getLastSuccessfulSyncAt();

        // ── Cycle 2: Alerts Enabled ───────────────────────────────────────────
        ReflectionTestUtils.setField(scheduler, "syncAlertsEnabled", true);

        SyncExecutionResult cycle2Result = scheduler.syncConnection(connA);
        assertEquals(SyncExecutionResult.SUCCESS, cycle2Result, "Cycle 2 must succeed");

        // Verify: Alerts phase ran, 7 alerts imported
        verify(commvaultClient, times(1)).fetchAlertsSnapshotForSync(eq(connAId));
        List<BackupAlert> alertsAfterCycle2 = asTenant(tenantA, () -> alertRepository.findByTenantId(tenantA));
        assertEquals(7, alertsAfterCycle2.size(), "Cycle 2 must import 7 Data Protection alerts");

        ProviderConnection connAfterCycle2 = connectionRepository.findById(connAId).orElseThrow();
        assertNotNull(connAfterCycle2.getLastSuccessfulSyncAt(), "Cycle 2 last_successful_sync_at must be recorded");
        assertTrue(connAfterCycle2.getLastSuccessfulSyncAt().isAfter(cycle1SuccessTimestamp)
                        || connAfterCycle2.getLastSuccessfulSyncAt().equals(cycle1SuccessTimestamp),
                "Cycle 2 last_successful_sync_at must be updated");
        assertNull(connAfterCycle2.getLastError(), "Cycle 2 last_error must be null");
        assertNull(connAfterCycle2.getSyncLeaseOwner(), "Cycle 2 lease must be cleanly released in DB");
    }

    private CommvaultConsoleAlertItem createFeed(String liveFeedId, String alertType, String criteria,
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
                Instant.now().minus(2, ChronoUnit.HOURS),
                "2026-11-05 14:00:00",
                1,
                100L
        );
    }

    private List<CommvaultConsoleAlertItem> createSampleFeeds() {
        List<CommvaultConsoleAlertItem> list = new ArrayList<>();
        // 5 Actionable Data Protection feeds
        list.add(createFeed("feed-1", "Job Management - Data Protection", "Job Failed", 1, 101L, "501", "client-alpha"));
        list.add(createFeed("feed-2", "Job Management - Data Protection", "Job Succeeded with Errors", 2, 102L, "501", "client-alpha"));
        list.add(createFeed("feed-3", "Job Management - Data Protection", "Job Failed", 1, 103L, "502", "client-beta"));
        list.add(createFeed("feed-4", "Job Management - Data Protection", "MediaAgent offline", 2, null, "502", "client-beta"));
        list.add(createFeed("feed-5", "Job Management - Data Protection", "No Data Protection", 2, null, "501", "client-alpha"));

        // 2 Routine Data Protection feeds
        list.add(createFeed("feed-6", "Job Management - Data Protection", "Job Succeeded", 3, 104L, "501", "client-alpha"));
        list.add(createFeed("feed-7", "Job Management - Data Protection", "Job Succeeded", 3, 105L, "502", "client-beta"));

        // 2 Feeds from outside Data Protection (should be skipped)
        list.add(createFeed("feed-8", "Software Updates", "Software Update Available", 3, null, null, null));
        list.add(createFeed("feed-9", "Software Updates", "Patch applied", 3, null, null, null));

        return list;
    }
}
