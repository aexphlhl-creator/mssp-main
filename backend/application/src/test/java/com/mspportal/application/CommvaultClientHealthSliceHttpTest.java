package com.mspportal.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.entity.Tenant;
import com.mspportal.auth.entity.User;
import com.mspportal.auth.repository.TenantRepository;
import com.mspportal.auth.repository.UserRepository;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.backup.entity.BackupExecution;
import com.mspportal.backup.entity.BackupJob;
import com.mspportal.backup.entity.CommvaultClientScope;
import com.mspportal.backup.enums.BackupExecutionStatus;
import com.mspportal.backup.enums.BackupJobStatus;
import com.mspportal.backup.repository.BackupExecutionRepository;
import com.mspportal.backup.repository.BackupJobRepository;
import com.mspportal.backup.repository.CommvaultClientScopeRepository;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = MSPApplication.class, properties = {
        "spring.datasource.url=${MSP_PG_TEST_URL:jdbc:h2:mem:testdb;MODE=PostgreSQL;DB_CLOSE_DELAY=-1}",
        "spring.datasource.driver-class-name=${MSP_PG_DRIVER:org.h2.Driver}",
        "spring.datasource.username=${DB_USER:sa}",
        "spring.datasource.password=${DB_PASS:}",
        "spring.flyway.enabled=${MSP_FLYWAY_ENABLED:false}"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CommvaultClientHealthSliceHttpTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired TenantRepository tenantRepository;
    @Autowired UserRepository userRepository;
    @Autowired PlanRepository planRepository;
    @Autowired TenantSubscriptionRepository subscriptionRepository;
    @Autowired ProviderConnectionRepository connectionRepository;
    @Autowired CommvaultClientScopeRepository scopeRepository;
    @Autowired BackupJobRepository jobRepository;
    @Autowired BackupExecutionRepository executionRepository;

    private String tenantA;
    private String tenantB;
    private String tenantNoEntitlement;

    private String customerA;
    private String customerB;
    private String customerNoEntitlement;

    private UUID activeConnAId;
    private UUID disabledConnAId;
    private UUID connNoEntitlementId;
    private UUID neverSyncedConnAId;
    private UUID syncFailedConnAId;
    private UUID edgeCaseConnAId;
    private UUID syncedLongAgoConnAId;
    private UUID otherPhaseSyncConnAId;
    private UUID boundedConnAId;
    private UUID noScopeConnAId;
    private UUID nonCommvaultConnAId;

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
        String run = UUID.randomUUID().toString().substring(0, 8);
        tenantA = "health-a-" + run;
        tenantB = "health-b-" + run;
        tenantNoEntitlement = "health-no-ent-" + run;

        Plan fullPlan = new Plan();
        fullPlan.setName("PLAN_FULL_" + run);
        fullPlan.setFeatures(EnumSet.allOf(FeatureKey.class));
        Plan savedFullPlan = planRepository.saveAndFlush(fullPlan);

        Plan basicPlan = new Plan();
        basicPlan.setName("PLAN_NO_JOBS_" + run);
        EnumSet<FeatureKey> featuresWithoutJobs = EnumSet.allOf(FeatureKey.class);
        featuresWithoutJobs.remove(FeatureKey.BACKUP_JOBS);
        basicPlan.setFeatures(featuresWithoutJobs);
        Plan savedBasicPlan = planRepository.saveAndFlush(basicPlan);

        for (String t : List.of(tenantA, tenantB, tenantNoEntitlement)) {
            Tenant tenant = new Tenant();
            tenant.setName("Tenant " + t);
            tenant.setTenantIdentifier(t);
            tenantRepository.saveAndFlush(tenant);
        }

        // Subscriptions
        for (String t : List.of(tenantA, tenantB)) {
            final String tenantId = t;
            asTenant(tenantId, () -> {
                TenantSubscription sub = new TenantSubscription();
                sub.setTenantId(tenantId);
                sub.setPlan(savedFullPlan);
                sub.setStatus(SubscriptionStatus.ACTIVE);
                sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
                sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
                return subscriptionRepository.saveAndFlush(sub);
            });
        }

        asTenant(tenantNoEntitlement, () -> {
            TenantSubscription sub = new TenantSubscription();
            sub.setTenantId(tenantNoEntitlement);
            sub.setPlan(savedBasicPlan);
            sub.setStatus(SubscriptionStatus.ACTIVE);
            sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
            sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
            return subscriptionRepository.saveAndFlush(sub);
        });

        // Connections for Tenant A
        activeConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(true);
            conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T10:00:00Z"));
            return connectionRepository.saveAndFlush(conn).getId();
        });

        disabledConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(false);
            conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T08:00:00Z"));
            return connectionRepository.saveAndFlush(conn).getId();
        });

        connNoEntitlementId = asTenant(tenantNoEntitlement, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantNoEntitlement);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(true);
            conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T10:00:00Z"));
            return connectionRepository.saveAndFlush(conn).getId();
        });

        neverSyncedConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(true);
            conn.setLastSuccessfulSyncAt(null);
            conn.setLastError(null);
            return connectionRepository.saveAndFlush(conn).getId();
        });

        syncFailedConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(true);
            conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T09:00:00Z"));
            conn.setLastError("Failed to authenticate with Commvault API");
            return connectionRepository.saveAndFlush(conn).getId();
        });

        edgeCaseConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(true);
            conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T10:00:00Z"));
            UUID cId = connectionRepository.saveAndFlush(conn).getId();

            // Client edge-1: RUNNING after 2 FAILED runs
            CommvaultClientScope s1 = new CommvaultClientScope();
            s1.setTenantId(tenantA);
            s1.setProviderConnectionId(cId);
            s1.setClientId("edge-1");
            scopeRepository.saveAndFlush(s1);

            BackupJob j1 = createJob(tenantA, cId, "edge-1", "sub1", "DB Server / Data");
            createExecution(tenantA, cId, j1.getId(), BackupExecutionStatus.FAILED, Instant.parse("2026-11-06T08:00:00Z"), null, null);
            createExecution(tenantA, cId, j1.getId(), BackupExecutionStatus.FAILED, Instant.parse("2026-11-06T09:00:00Z"), null, null);
            createExecution(tenantA, cId, j1.getId(), BackupExecutionStatus.RUNNING, Instant.parse("2026-11-06T10:00:00Z"), null, null);

            // Client edge-2: Job lacking subclient ID
            CommvaultClientScope s2 = new CommvaultClientScope();
            s2.setTenantId(tenantA);
            s2.setProviderConnectionId(cId);
            s2.setClientId("edge-2");
            scopeRepository.saveAndFlush(s2);

            BackupJob j2 = new BackupJob();
            j2.setTenantId(tenantA);
            j2.setProviderConnectionId(cId);
            j2.setProviderName("COMMVAULT");
            j2.setProviderObjectId("client:edge-2:job:8888");
            j2.setName("File Server Job 8888");
            j2.setSourceName("File Server");
            j2.setSchedule("Managed in Commvault");
            j2.setEnabled(true);
            j2.setStatus(BackupJobStatus.ACTIVE);
            jobRepository.saveAndFlush(j2);

            return cId;
        });

        syncedLongAgoConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(true);
            conn.setLastSuccessfulSyncAt(Instant.parse("2024-01-01T00:00:00Z"));
            conn.setLastError(null);
            return connectionRepository.saveAndFlush(conn).getId();
        });

        otherPhaseSyncConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(true);
            // Updated by discovery/storage sync phase
            conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T13:30:00Z"));
            conn.setLastError(null);
            return connectionRepository.saveAndFlush(conn).getId();
        });

        boundedConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(true);
            conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T10:00:00Z"));
            UUID cId = connectionRepository.saveAndFlush(conn).getId();

            // 1. Scoped client: "scoped-1"
            CommvaultClientScope scope = new CommvaultClientScope();
            scope.setTenantId(tenantA);
            scope.setProviderConnectionId(cId);
            scope.setClientId("scoped-1");
            scopeRepository.saveAndFlush(scope);

            // In-scope job and executions
            BackupJob inJob = createJob(tenantA, cId, "scoped-1", "sub1", "Scoped Host / Data");
            createExecution(tenantA, cId, inJob.getId(), BackupExecutionStatus.SUCCESS, Instant.parse("2026-11-06T10:00:00Z"), Instant.parse("2026-11-06T10:05:00Z"), 300L);
            createExecution(tenantA, cId, inJob.getId(), BackupExecutionStatus.SUCCESS, Instant.parse("2026-11-06T09:00:00Z"), Instant.parse("2026-11-06T09:05:00Z"), 300L);

            // 2. 15 Unscoped jobs with 50 executions for other clients (NOT in CommvaultClientScope)
            for (int i = 1; i <= 15; i++) {
                BackupJob unscopedJob = createJob(tenantA, cId, "unscoped-" + i, "sub1", "Unscoped Host " + i + " / Data");
                for (int j = 1; j <= 3; j++) {
                    createExecution(tenantA, cId, unscopedJob.getId(), BackupExecutionStatus.FAILED, Instant.parse("2026-11-06T0" + (j + 5) + ":00:00Z"), null, null);
                }
            }

            return cId;
        });

        noScopeConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("COMMVAULT");
            conn.setBaseUrl("https://localhost/commandcenter/api");
            conn.setEnabled(true);
            conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T10:00:00Z"));
            return connectionRepository.saveAndFlush(conn).getId();
        });

        nonCommvaultConnAId = asTenant(tenantA, () -> {
            ProviderConnection conn = new ProviderConnection();
            conn.setTenantId(tenantA);
            conn.setProviderType(ProviderType.BACKUP);
            conn.setProviderName("VEEAM");
            conn.setBaseUrl("https://localhost/veeam/api");
            conn.setEnabled(true);
            conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T10:00:00Z"));
            return connectionRepository.saveAndFlush(conn).getId();
        });

        // Seed scopes and jobs in Tenant A for activeConnAId
        asTenant(tenantA, () -> {
            // Scopes: client-1, client-2, client-3, client-4, client-5, client-6
            for (String cid : List.of("client-1", "client-2", "client-3", "client-4", "client-5", "client-6")) {
                CommvaultClientScope s = new CommvaultClientScope();
                s.setTenantId(tenantA);
                s.setProviderConnectionId(activeConnAId);
                s.setClientId(cid);
                scopeRepository.saveAndFlush(s);
            }

            // Client 1: 2 subclients. Subclient 1: FAILED (streak=3), Subclient 2: SUCCESS
            BackupJob j1 = createJob(tenantA, activeConnAId, "client-1", "sub1", "App Host 1 / DB");
            createExecution(tenantA, activeConnAId, j1.getId(), BackupExecutionStatus.FAILED, Instant.parse("2026-11-06T09:00:00Z"), null, null);
            createExecution(tenantA, activeConnAId, j1.getId(), BackupExecutionStatus.FAILED, Instant.parse("2026-11-06T08:00:00Z"), null, null);
            createExecution(tenantA, activeConnAId, j1.getId(), BackupExecutionStatus.FAILED, Instant.parse("2026-11-06T07:00:00Z"), null, null);

            BackupJob j2 = createJob(tenantA, activeConnAId, "client-1", "sub2", "App Host 1 / OS");
            createExecution(tenantA, activeConnAId, j2.getId(), BackupExecutionStatus.SUCCESS, Instant.parse("2026-11-06T09:30:00Z"), Instant.parse("2026-11-06T09:35:00Z"), 300L);

            // Client 2: Partial data. Subclient 1: SUCCESS, Subclient 2: NO EXECUTIONS
            BackupJob j3 = createJob(tenantA, activeConnAId, "client-2", "sub1", "Web 2 / Files");
            createExecution(tenantA, activeConnAId, j3.getId(), BackupExecutionStatus.SUCCESS, Instant.parse("2026-11-06T09:10:00Z"), Instant.parse("2026-11-06T09:15:00Z"), 300L);
            createJob(tenantA, activeConnAId, "client-2", "sub2", "Web 2 / System"); // no execs

            // Client 3: All observed subclients success. Subclient 1: SUCCESS, Subclient 2: SUCCESS
            BackupJob j5 = createJob(tenantA, activeConnAId, "client-3", "sub1", "Mail 3 / Store");
            createExecution(tenantA, activeConnAId, j5.getId(), BackupExecutionStatus.SUCCESS, Instant.parse("2026-11-06T09:00:00Z"), Instant.parse("2026-11-06T09:20:00Z"), 1200L);
            BackupJob j6 = createJob(tenantA, activeConnAId, "client-3", "sub2", "Mail 3 / Logs");
            createExecution(tenantA, activeConnAId, j6.getId(), BackupExecutionStatus.SUCCESS, Instant.parse("2026-11-06T09:05:00Z"), Instant.parse("2026-11-06T09:10:00Z"), 300L);

            // Client 4: In scope, but has NO jobs at all

            // Client 5: SUCCESS with duration fallback
            BackupJob j7 = createJob(tenantA, activeConnAId, "client-5", "sub1", "Node 5 / Data");
            createExecution(tenantA, activeConnAId, j7.getId(), BackupExecutionStatus.SUCCESS, Instant.parse("2026-11-06T08:00:00Z"), null, 150L);

            // Client 6: SUCCESS with both finished_at and duration missing
            BackupJob j8 = createJob(tenantA, activeConnAId, "client-6", "sub1", "Node 6 / Data");
            createExecution(tenantA, activeConnAId, j8.getId(), BackupExecutionStatus.SUCCESS, Instant.parse("2026-11-06T08:00:00Z"), null, null);

            // Client 7: OUTSIDE SCOPE (Has job and execution, but NOT in scope)
            BackupJob j9 = createJob(tenantA, activeConnAId, "client-7-outside", "sub1", "Outside / Data");
            createExecution(tenantA, activeConnAId, j9.getId(), BackupExecutionStatus.SUCCESS, Instant.parse("2026-11-06T08:00:00Z"), Instant.parse("2026-11-06T08:05:00Z"), 300L);

            return null;
        });

        customerA = "Bearer " + jwt.generateToken("user@a.local", "ROLE_CUSTOMER_USER", tenantA);
        customerB = "Bearer " + jwt.generateToken("user@b.local", "ROLE_CUSTOMER_USER", tenantB);
        customerNoEntitlement = "Bearer " + jwt.generateToken("user@noent.local", "ROLE_CUSTOMER_USER", tenantNoEntitlement);
    }

    private BackupJob createJob(String tenantId, UUID connId, String clientId, String subId, String name) {
        BackupJob j = new BackupJob();
        j.setTenantId(tenantId);
        j.setProviderConnectionId(connId);
        j.setProviderName("COMMVAULT");
        j.setProviderObjectId("client:" + clientId + ":subclient:" + subId);
        j.setName(name);
        j.setSourceName(name.split(" / ")[0]);
        j.setSchedule("Managed in Commvault");
        j.setEnabled(true);
        j.setStatus(BackupJobStatus.ACTIVE);
        return jobRepository.saveAndFlush(j);
    }

    private BackupExecution createExecution(String tenantId, UUID connId, UUID jobId, BackupExecutionStatus status,
                                            Instant startedAt, Instant finishedAt, Long duration) {
        BackupExecution ex = new BackupExecution();
        ex.setTenantId(tenantId);
        ex.setProviderConnectionId(connId);
        ex.setProviderName("COMMVAULT");
        ex.setProviderObjectId(UUID.randomUUID().toString());
        ex.setJobId(jobId);
        ex.setStatus(status);
        ex.setStartedAt(startedAt);
        ex.setFinishedAt(finishedAt);
        ex.setDurationSeconds(duration);
        return executionRepository.saveAndFlush(ex);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void customerA_canGetClientsHealth_withAllRollupStatusesAndMaskingProtection() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + activeConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());

        // 1. Connection metadata & freshness
        assertEquals(activeConnAId.toString(), root.path("connectionId").asText());
        assertTrue(root.path("connectionEnabled").asBoolean());
        assertTrue(root.path("isStale").isNull());
        // Phase 1 has no per-client job sync watermark: must be UNVERIFIED and stale is null, never UP_TO_DATE
        assertEquals("UNVERIFIED", root.path("dataFreshnessStatus").asText());
        assertEquals("UNVERIFIED", root.path("jobDataFreshnessStatus").asText());
        assertEquals("2026-11-06T10:00:00Z", root.path("lastSuccessfulSyncAt").asText());
        assertEquals("2026-11-06T10:00:00Z", root.path("syncReferenceAt").asText());
        assertEquals("NOT_CONFIGURED", root.path("connectionStatus").asText());
        assertTrue(root.path("connectionLastError").isNull());

        JsonNode clients = root.path("clients");
        assertEquals(6, clients.size(), "Only 6 scoped clients must be returned; client-7 must be filtered out");

        // Client 1: Masking test - Subclient 1 failed (streak 3), Subclient 2 success -> HAS_FAILED_SUBCLIENT
        JsonNode c1 = clients.get(0);
        assertEquals("client-1", c1.path("clientId").asText());
        assertEquals("HAS_FAILED_SUBCLIENT", c1.path("clientRollupStatus").asText());
        assertEquals(3, c1.path("observedConsecutiveFailures").asInt());
        assertEquals("2026-11-06T09:35:00Z", c1.path("lastSuccessfulRunAt").asText());
        assertEquals("UNVERIFIED", c1.path("protectionStatus").asText());
        assertEquals(2, c1.path("subclients").size());

        // Client 2: Partial data - Subclient 1 success, Subclient 2 no executions -> PARTIAL_DATA
        JsonNode c2 = clients.get(1);
        assertEquals("client-2", c2.path("clientId").asText());
        assertEquals("PARTIAL_DATA", c2.path("clientRollupStatus").asText());
        assertEquals(0, c2.path("observedConsecutiveFailures").asInt());
        assertEquals("2026-11-06T09:15:00Z", c2.path("lastSuccessfulRunAt").asText());

        // Client 3: All observed subclients success -> ALL_OBSERVED_SUBCLIENTS_SUCCESS
        JsonNode c3 = clients.get(2);
        assertEquals("client-3", c3.path("clientId").asText());
        assertEquals("ALL_OBSERVED_SUBCLIENTS_SUCCESS", c3.path("clientRollupStatus").asText());
        assertEquals(0, c3.path("observedConsecutiveFailures").asInt());

        // Client 4: In scope with no jobs -> NO_RECORDED_EXECUTIONS_IN_DB, null streak
        JsonNode c4 = clients.get(3);
        assertEquals("client-4", c4.path("clientId").asText());
        assertEquals("NO_RECORDED_EXECUTIONS_IN_DB", c4.path("clientRollupStatus").asText());
        assertTrue(c4.path("observedConsecutiveFailures").isNull());
        assertTrue(c4.path("lastSuccessfulRunAt").isNull());
        assertEquals(0, c4.path("subclients").size());

        // Client 5: Finished at estimated from duration
        JsonNode c5 = clients.get(4);
        assertEquals("client-5", c5.path("clientId").asText());
        assertEquals("2026-11-06T08:02:30Z", c5.path("lastSuccessfulRunAt").asText());
        assertTrue(c5.path("finishedAtEstimated").asBoolean());
        assertFalse(c5.path("finishedAtMissing").asBoolean());

        // Client 6: Finished at missing (both finished_at and duration null) -> null lastSuccessfulRunAt, NOT started_at
        JsonNode c6 = clients.get(5);
        assertEquals("client-6", c6.path("clientId").asText());
        assertTrue(c6.path("lastSuccessfulRunAt").isNull());
        assertFalse(c6.path("finishedAtEstimated").asBoolean());
        assertTrue(c6.path("finishedAtMissing").asBoolean());
    }

    @Test
    void customerA_connectionDisabled_returns200WithDisabledMetadataAndHistory() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + disabledConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        assertEquals(disabledConnAId.toString(), root.path("connectionId").asText());
        assertFalse(root.path("connectionEnabled").asBoolean(), "Connection must be reported as disabled");
        assertTrue(root.path("isStale").isNull(), "Disabled connection does not infer isStale=true for unverified job data");
        assertEquals("UNVERIFIED", root.path("dataFreshnessStatus").asText());
        assertEquals("UNVERIFIED", root.path("jobDataFreshnessStatus").asText());
        assertEquals("2026-11-06T08:00:00Z", root.path("syncReferenceAt").asText());
    }

    @Test
    void customerB_cannotAccessConnectionOfTenantA_returns403() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + activeConnAId + "/clients/health")
                        .header("Authorization", customerB))
                .andExpect(status().isForbidden())
                .andReturn();

        MediaType contentType = MediaType.parseMediaType(res.getResponse().getContentType());
        assertEquals("text", contentType.getType());
        assertEquals("plain", contentType.getSubtype());
        assertEquals("Access denied", res.getResponse().getContentAsString());
    }

    @Test
    void customerWithoutBackupJobsEntitlement_returns403() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + connNoEntitlementId + "/clients/health")
                        .header("Authorization", customerNoEntitlement))
                .andExpect(status().isForbidden())
                .andReturn();

        MediaType contentType = MediaType.parseMediaType(res.getResponse().getContentType());
        assertEquals("text", contentType.getType());
        assertEquals("plain", contentType.getSubtype());
        assertEquals("Access Denied", res.getResponse().getContentAsString());
    }

    @Test
    void customerA_connectionNeverSynced_returnsUnverifiedAndStale() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + neverSyncedConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        assertTrue(root.path("connectionEnabled").asBoolean());
        assertTrue(root.path("isStale").isNull());
        assertEquals("UNVERIFIED", root.path("dataFreshnessStatus").asText());
        assertEquals("UNVERIFIED", root.path("jobDataFreshnessStatus").asText());
        assertTrue(root.path("syncReferenceAt").isNull());
    }

    @Test
    void customerA_connectionHasOtherPhaseError_doesNotInferSyncFailedForJobs() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + syncFailedConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        assertTrue(root.path("connectionEnabled").asBoolean());
        assertTrue(root.path("isStale").isNull()); // Khong suy isStale=true tu loi phase khac
        assertEquals("Failed to authenticate with Commvault API", root.path("connectionLastError").asText());
        assertEquals("UNVERIFIED", root.path("dataFreshnessStatus").asText()); // Khong suy SYNC_FAILED cho jobs
        assertEquals("UNVERIFIED", root.path("jobDataFreshnessStatus").asText());
        assertEquals("2026-11-06T09:00:00Z", root.path("syncReferenceAt").asText());
    }

    @Test
    void customerA_edgeCases_runningAfterFailuresAndNullSubclientId() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + edgeCaseConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        JsonNode clients = root.path("clients");
        assertEquals(2, clients.size());

        // Client edge-1: RUNNING after 2 FAILED runs
        // In-flight run must NOT reset failure streak or mask HAS_FAILED_SUBCLIENT rollup
        JsonNode c1 = clients.get(0);
        assertEquals("edge-1", c1.path("clientId").asText());
        assertEquals("HAS_FAILED_SUBCLIENT", c1.path("clientRollupStatus").asText());
        assertEquals(2, c1.path("observedConsecutiveFailures").asInt());
        assertEquals(1, c1.path("subclients").size());
        JsonNode s1 = c1.path("subclients").get(0);
        assertEquals("RUNNING", s1.path("lastRunOutcome").asText());
        assertEquals(2, s1.path("observedConsecutiveFailures").asInt());

        // Client edge-2: Job lacking subclient ID
        // subclientId must be null, never fallback to job ID
        JsonNode c2 = clients.get(1);
        assertEquals("edge-2", c2.path("clientId").asText());
        assertEquals(1, c2.path("subclients").size());
        JsonNode s2 = c2.path("subclients").get(0);
        assertTrue(s2.path("subclientId").isNull(), "subclientId must be null when job lacks subclient entity");
        assertEquals("File Server Job 8888", s2.path("subclientName").asText());
    }

    @Test
    void customerA_connectionSyncedLongAgo_returnsUnverifiedAndStale_neverUpToDate() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + syncedLongAgoConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        assertTrue(root.path("connectionEnabled").asBoolean());
        assertTrue(root.path("isStale").isNull());
        assertEquals("UNVERIFIED", root.path("dataFreshnessStatus").asText());
        assertEquals("UNVERIFIED", root.path("jobDataFreshnessStatus").asText());
        assertEquals("2024-01-01T00:00:00Z", root.path("lastSuccessfulSyncAt").asText());
        assertEquals("2024-01-01T00:00:00Z", root.path("syncReferenceAt").asText());
        assertEquals("NOT_CONFIGURED", root.path("connectionStatus").asText());
        assertTrue(root.path("connectionLastError").isNull());
    }

    @Test
    void customerA_connectionOnlyOtherPhaseRan_returnsUnverifiedAndStale() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + otherPhaseSyncConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        assertTrue(root.path("connectionEnabled").asBoolean());
        assertTrue(root.path("isStale").isNull());
        assertEquals("UNVERIFIED", root.path("dataFreshnessStatus").asText());
        assertEquals("UNVERIFIED", root.path("jobDataFreshnessStatus").asText());
        assertEquals("2026-11-06T13:30:00Z", root.path("lastSuccessfulSyncAt").asText());
        assertEquals("2026-11-06T13:30:00Z", root.path("syncReferenceAt").asText());
    }

    @Test
    void customerA_boundedQueries_ignoreUnscopedJobsAndLargeHistory() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + boundedConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        JsonNode clients = root.path("clients");

        // Exactly 1 client returned (scoped-1). All 15 unscoped jobs and 50 executions are excluded by query bounding!
        assertEquals(1, clients.size(), "Only scoped-1 must be returned");
        JsonNode c1 = clients.get(0);
        assertEquals("scoped-1", c1.path("clientId").asText());
        assertEquals("ALL_OBSERVED_SUBCLIENTS_SUCCESS", c1.path("clientRollupStatus").asText());
        assertEquals(1, c1.path("subclients").size());
        assertEquals("sub1", c1.path("subclients").get(0).path("subclientId").asText());
    }

    @Test
    void customerA_connectionNoScope_returns200WithEmptyClients() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + noScopeConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        assertTrue(res.getResponse().getContentType().startsWith("application/json"));
        JsonNode root = objectMapper.readTree(res.getResponse().getContentAsString());
        assertTrue(root.path("connectionEnabled").asBoolean());
        assertEquals("UNVERIFIED", root.path("jobDataFreshnessStatus").asText());
        assertEquals("UNVERIFIED", root.path("dataFreshnessStatus").asText());
        assertTrue(root.path("isStale").isNull());
        assertEquals(0, root.path("clients").size(), "Connection without scopes must return empty clients array");
    }

    @Test
    void customerA_connectionNotFound_returns404WithPlainText() throws Exception {
        UUID nonExistentId = UUID.randomUUID();
        MvcResult res = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + nonExistentId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isNotFound())
                .andReturn();

        MediaType contentType = MediaType.parseMediaType(res.getResponse().getContentType());
        assertEquals("text", contentType.getType());
        assertEquals("plain", contentType.getSubtype());
        assertEquals("Connection not found", res.getResponse().getContentAsString());
    }

    @Test
    void customerA_nonCommvaultProvider_returns400WithPlainText() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + nonCommvaultConnAId + "/clients/health")
                        .header("Authorization", customerA))
                .andExpect(status().isBadRequest())
                .andReturn();

        MediaType contentType = MediaType.parseMediaType(res.getResponse().getContentType());
        assertEquals("text", contentType.getType());
        assertEquals("plain", contentType.getSubtype());
        assertEquals("Connection is not a Commvault backup provider", res.getResponse().getContentAsString());
    }

    @Test
    void missingToken_returns401WithEmptyBody() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + activeConnAId + "/clients/health"))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertTrue(res.getResponse().getContentAsString().isEmpty(), "Spring Security HttpStatusEntryPoint returns empty body on 401");
    }
}
