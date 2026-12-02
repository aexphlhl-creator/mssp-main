package com.mspportal.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.entity.Tenant;
import com.mspportal.auth.repository.TenantRepository;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.backup.dto.ClientHealthSummaryResponse;
import com.mspportal.backup.dto.CommvaultClientsHealthResponse;
import com.mspportal.backup.dto.SubclientHealthResponse;
import com.mspportal.backup.entity.BackupExecution;
import com.mspportal.backup.entity.BackupJob;
import com.mspportal.backup.entity.CommvaultClientScope;
import com.mspportal.backup.enums.BackupExecutionStatus;
import com.mspportal.backup.enums.BackupJobStatus;
import com.mspportal.backup.enums.ClientRollupStatus;
import com.mspportal.backup.enums.SubclientRunOutcome;
import com.mspportal.backup.repository.BackupExecutionRepository;
import com.mspportal.backup.repository.BackupJobRepository;
import com.mspportal.backup.repository.CommvaultClientScopeRepository;
import com.mspportal.backup.service.CommvaultClientHealthSummaryService;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.management.ManagementFactory;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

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
public class CommvaultScopedExecutionBenchmarkTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired TenantRepository tenantRepository;
    @Autowired PlanRepository planRepository;
    @Autowired TenantSubscriptionRepository subscriptionRepository;
    @Autowired ProviderConnectionRepository connectionRepository;
    @Autowired CommvaultClientScopeRepository scopeRepository;
    @Autowired BackupJobRepository jobRepository;
    @Autowired BackupExecutionRepository executionRepository;
    @Autowired CommvaultClientHealthSummaryService healthSummaryService;

    private String tenantId;
    private String authHeader;
    private UUID connectionId;
    private UUID jobAId;
    private UUID jobBId;

    private static final int WARMUP_ROUNDS = 10;
    private static final int MEASURED_ROUNDS = 30;

    @BeforeEach
    void setUp() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        tenantId = "bench-" + run;

        // Plan with full entitlements
        Plan plan = new Plan();
        plan.setName("PLAN_BENCH_" + run);
        plan.setFeatures(EnumSet.allOf(FeatureKey.class));
        Plan savedPlan = planRepository.saveAndFlush(plan);

        // Tenant
        Tenant tenant = new Tenant();
        tenant.setName("Tenant " + tenantId);
        tenant.setTenantIdentifier(tenantId);
        tenantRepository.saveAndFlush(tenant);

        // Subscription
        TenantContext.setCurrentTenant(tenantId);
        try {
            new TransactionTemplate(transactionManager).execute(st -> {
                TenantSubscription sub = new TenantSubscription();
                sub.setTenantId(tenantId);
                sub.setPlan(savedPlan);
                sub.setStatus(SubscriptionStatus.ACTIVE);
                sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
                sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
                subscriptionRepository.saveAndFlush(sub);

                // Provider Connection
                ProviderConnection conn = new ProviderConnection();
                conn.setTenantId(tenantId);
                conn.setProviderType(ProviderType.BACKUP);
                conn.setProviderName("COMMVAULT");
                conn.setBaseUrl("https://localhost/commandcenter/api");
                conn.setEnabled(true);
                conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T10:00:00Z"));
                connectionId = connectionRepository.saveAndFlush(conn).getId();

                // Client in scope: "client-perf"
                CommvaultClientScope scope = new CommvaultClientScope();
                scope.setTenantId(tenantId);
                scope.setProviderConnectionId(connectionId);
                scope.setClientId("client-perf");
                scopeRepository.saveAndFlush(scope);

                // Subclient A: Variable history
                BackupJob jA = new BackupJob();
                jA.setTenantId(tenantId);
                jA.setProviderConnectionId(connectionId);
                jA.setProviderName("COMMVAULT");
                jA.setProviderObjectId("client:client-perf:subclient:subA");
                jA.setName("DB Server / Subclient A");
                jA.setSourceName("DB Server");
                jA.setSchedule("Managed in Commvault");
                jA.setEnabled(true);
                jA.setStatus(BackupJobStatus.ACTIVE);
                jobAId = jobRepository.saveAndFlush(jA).getId();

                // Subclient B: Fixed 5 runs (latest SUCCESS at 09:35)
                BackupJob jB = new BackupJob();
                jB.setTenantId(tenantId);
                jB.setProviderConnectionId(connectionId);
                jB.setProviderName("COMMVAULT");
                jB.setProviderObjectId("client:client-perf:subclient:subB");
                jB.setName("DB Server / Subclient B");
                jB.setSourceName("DB Server");
                jB.setSchedule("Managed in Commvault");
                jB.setEnabled(true);
                jB.setStatus(BackupJobStatus.ACTIVE);
                jobBId = jobRepository.saveAndFlush(jB).getId();

                // Subclient B executions
                insertSingleExecution(tenantId, connectionId, jobBId, BackupExecutionStatus.SUCCESS,
                        Instant.parse("2026-11-06T09:30:00Z"), Instant.parse("2026-11-06T09:35:00Z"), 300L);
                for (int i = 1; i <= 4; i++) {
                    insertSingleExecution(tenantId, connectionId, jobBId, BackupExecutionStatus.SUCCESS,
                            Instant.parse("2026-11-06T0" + (5 - i) + ":00:00Z"), Instant.parse("2026-11-06T0" + (5 - i) + ":05:00Z"), 300L);
                }

                // 15 Unscoped jobs with 1,000 executions total
                for (int uj = 1; uj <= 15; uj++) {
                    BackupJob unJob = new BackupJob();
                    unJob.setTenantId(tenantId);
                    unJob.setProviderConnectionId(connectionId);
                    unJob.setProviderName("COMMVAULT");
                    unJob.setProviderObjectId("client:unscoped-" + uj + ":subclient:sub1");
                    unJob.setName("Unscoped " + uj + " / Sub1");
                    unJob.setSourceName("Unscoped " + uj);
                    unJob.setSchedule("Managed in Commvault");
                    unJob.setEnabled(true);
                    unJob.setStatus(BackupJobStatus.ACTIVE);
                    UUID uJobId = jobRepository.saveAndFlush(unJob).getId();

                    List<Object[]> unBatch = new ArrayList<>();
                    for (int k = 0; k < 66; k++) {
                        unBatch.add(new Object[]{
                                UUID.randomUUID(), tenantId, connectionId, "COMMVAULT", UUID.randomUUID().toString(),
                                uJobId, "FAILED", Timestamp.from(Instant.parse("2026-11-05T00:00:00Z").plus(k * 10, ChronoUnit.MINUTES)),
                                null, null, Timestamp.from(Instant.now()), Timestamp.from(Instant.now())
                        });
                    }
                    jdbcTemplate.batchUpdate("INSERT INTO backup_executions (id, tenant_id, provider_connection_id, provider_name, provider_object_id, job_id, status, started_at, finished_at, duration_seconds, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", unBatch);
                }

                return null;
            });
        } finally {
            TenantContext.clear();
        }

        authHeader = "Bearer " + jwt.generateToken("bench@local", "ROLE_CUSTOMER_USER", tenantId);
    }

    private void insertSingleExecution(String tId, UUID connId, UUID jId, BackupExecutionStatus status,
                                       Instant startedAt, Instant finishedAt, Long duration) {
        BackupExecution ex = new BackupExecution();
        ex.setTenantId(tId);
        ex.setProviderConnectionId(connId);
        ex.setProviderName("COMMVAULT");
        ex.setProviderObjectId(UUID.randomUUID().toString());
        ex.setJobId(jId);
        ex.setStatus(status);
        ex.setStartedAt(startedAt);
        ex.setFinishedAt(finishedAt);
        ex.setDurationSeconds(duration);
        executionRepository.saveAndFlush(ex);
    }

    private void seedSubclientAExecutions(int totalCount) {
        // Clear existing executions for jobAId
        jdbcTemplate.update("DELETE FROM backup_executions WHERE job_id = ?", jobAId);

        // Pattern:
        // Index 0 (latest): FAILED startedAt 09:00:00Z
        // Index 1: FAILED startedAt 08:00:00Z
        // Index 2: FAILED startedAt 07:00:00Z
        // Index 3: SUCCESS startedAt 06:00:00Z, finishedAt 06:05:00Z
        // Remaining (totalCount - 4): Historical SUCCESS/FAILED runs earlier than 06:00:00Z
        List<Object[]> batch = new ArrayList<>();
        Instant baseTime = Instant.parse("2026-11-06T09:00:00Z");

        // 3 consecutive failures
        batch.add(new Object[]{UUID.randomUUID(), tenantId, connectionId, "COMMVAULT", UUID.randomUUID().toString(),
                jobAId, "FAILED", Timestamp.from(baseTime), null, null, Timestamp.from(Instant.now()), Timestamp.from(Instant.now())});
        batch.add(new Object[]{UUID.randomUUID(), tenantId, connectionId, "COMMVAULT", UUID.randomUUID().toString(),
                jobAId, "FAILED", Timestamp.from(baseTime.minus(1, ChronoUnit.HOURS)), null, null, Timestamp.from(Instant.now()), Timestamp.from(Instant.now())});
        batch.add(new Object[]{UUID.randomUUID(), tenantId, connectionId, "COMMVAULT", UUID.randomUUID().toString(),
                jobAId, "FAILED", Timestamp.from(baseTime.minus(2, ChronoUnit.HOURS)), null, null, Timestamp.from(Instant.now()), Timestamp.from(Instant.now())});

        // 1 success at 06:00:00Z finished at 06:05:00Z
        batch.add(new Object[]{UUID.randomUUID(), tenantId, connectionId, "COMMVAULT", UUID.randomUUID().toString(),
                jobAId, "SUCCESS", Timestamp.from(baseTime.minus(3, ChronoUnit.HOURS)),
                Timestamp.from(baseTime.minus(3, ChronoUnit.HOURS).plus(5, ChronoUnit.MINUTES)), 300L,
                Timestamp.from(Instant.now()), Timestamp.from(Instant.now())});

        // Remaining historical runs
        Instant histTime = baseTime.minus(4, ChronoUnit.HOURS);
        for (int i = 4; i < totalCount; i++) {
            String status = (i % 2 == 0) ? "SUCCESS" : "FAILED";
            Instant sAt = histTime.minus(i * 10L, ChronoUnit.MINUTES);
            Instant fAt = "SUCCESS".equals(status) ? sAt.plus(5, ChronoUnit.MINUTES) : null;
            Long dur = "SUCCESS".equals(status) ? 300L : null;
            batch.add(new Object[]{UUID.randomUUID(), tenantId, connectionId, "COMMVAULT", UUID.randomUUID().toString(),
                    jobAId, status, Timestamp.from(sAt), fAt != null ? Timestamp.from(fAt) : null, dur,
                    Timestamp.from(Instant.now()), Timestamp.from(Instant.now())});
        }

        jdbcTemplate.batchUpdate("INSERT INTO backup_executions (id, tenant_id, provider_connection_id, provider_name, provider_object_id, job_id, status, started_at, finished_at, duration_seconds, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", batch);
    }

    private void runAnalyze() {
        try {
            jdbcTemplate.execute("ANALYZE commvault_client_scopes");
            jdbcTemplate.execute("ANALYZE backup_jobs");
            jdbcTemplate.execute("ANALYZE backup_executions");
        } catch (Exception e) {
            // In case of non-Postgres dialect in local tests
            System.out.println("ANALYZE note: " + e.getMessage());
        }
    }

    private String captureExplainAnalyze() {
        try {
            String sql = "EXPLAIN (ANALYZE, BUFFERS, COSTS, VERBOSE) " +
                    "SELECT be.id, be.created_at, be.tenant_id, be.updated_at, be.data_transferred_bytes, be.duration_seconds, " +
                    "       be.error_message, be.finished_at, be.job_id, be.provider_connection_id, be.provider_name, " +
                    "       be.provider_object_id, be.started_at, be.status " +
                    "FROM backup_executions be " +
                    "WHERE be.tenant_id = '" + tenantId + "' " +
                    "  AND be.provider_connection_id = '" + connectionId + "' " +
                    "  AND be.job_id IN ('" + jobAId + "', '" + jobBId + "') " +
                    "ORDER BY be.started_at DESC";

            List<String> lines = jdbcTemplate.query(sql, (rs, rowNum) -> rs.getString(1));
            return String.join("\n", lines);
        } catch (Exception e) {
            return "EXPLAIN unavailable: " + e.getMessage();
        }
    }

    @Test
    void executeFullBenchmarkSuite() throws Exception {
        int[] scaleCounts = {200, 1000, 5000, 10000};

        System.out.println("=========================================================================================");
        System.out.println(">>> STARTING COMMVAULT SCOPED EXECUTION BENCHMARK ON TEMPORARY POSTGRESQL DATABASE <<<");
        System.out.println("=========================================================================================\n");

        for (int scale : scaleCounts) {
            seedSubclientAExecutions(scale);
            runAnalyze();

            // 1. HEALTH CALCULATION VERIFICATION AT THIS SCALE
            TenantContext.setCurrentTenant(tenantId);
            CommvaultClientsHealthResponse healthResp;
            try {
                healthResp = healthSummaryService.getClientsHealth(connectionId);
            } finally {
                TenantContext.clear();
            }

            assertEquals(1, healthResp.clients().size(), "Must return exactly 1 scoped client at scale " + scale);
            ClientHealthSummaryResponse client = healthResp.clients().get(0);
            assertEquals("client-perf", client.clientId());
            assertEquals(ClientRollupStatus.HAS_FAILED_SUBCLIENT, client.clientRollupStatus(),
                    "Subclient A failure must NOT be masked by Subclient B at scale " + scale);
            assertEquals(3, client.observedConsecutiveFailures(), "Streak must be exactly 3 at scale " + scale);
            assertEquals(Instant.parse("2026-11-06T09:35:00Z"), client.lastSuccessfulRunAt(),
                    "Client lastSuccessfulRunAt must be Subclient B's 09:35 at scale " + scale);
            assertEquals(2, client.subclients().size());

            SubclientHealthResponse subA = client.subclients().stream().filter(s -> "subA".equals(s.subclientId())).findFirst().orElseThrow();
            assertEquals(SubclientRunOutcome.LAST_RUN_FAILED, subA.lastRunOutcome());
            assertEquals(3, subA.observedConsecutiveFailures());
            assertEquals(Instant.parse("2026-11-06T06:05:00Z"), subA.lastSuccessfulRunAt());

            SubclientHealthResponse subB = client.subclients().stream().filter(s -> "subB".equals(s.subclientId())).findFirst().orElseThrow();
            assertEquals(SubclientRunOutcome.LAST_RUN_SUCCESS, subB.lastRunOutcome());
            assertEquals(0, subB.observedConsecutiveFailures());
            assertEquals(Instant.parse("2026-11-06T09:35:00Z"), subB.lastSuccessfulRunAt());

            // 2. CAPTURE EXPLAIN (ANALYZE, BUFFERS)
            String explainPlan = captureExplainAnalyze();

            // 3. WARMUP (10 rounds)
            for (int w = 0; w < WARMUP_ROUNDS; w++) {
                mockMvc.perform(get("/api/v1/backup/commvault/connections/" + connectionId + "/clients/health")
                                .header("Authorization", authHeader))
                        .andExpect(status().isOk());

                TenantContext.setCurrentTenant(tenantId);
                try {
                    healthSummaryService.getClientsHealth(connectionId);
                } finally {
                    TenantContext.clear();
                }
            }

            // 4. MEASURED ROUNDS (30 rounds)
            List<Double> mockMvcTimes = new ArrayList<>();
            List<Double> serviceTimes = new ArrayList<>();
            List<Double> dbTimes = new ArrayList<>();
            int payloadBytes = 0;

            for (int r = 0; r < MEASURED_ROUNDS; r++) {
                // Measure MockMvc
                long t0 = System.nanoTime();
                MvcResult res = mockMvc.perform(get("/api/v1/backup/commvault/connections/" + connectionId + "/clients/health")
                                .header("Authorization", authHeader))
                        .andExpect(status().isOk())
                        .andReturn();
                long t1 = System.nanoTime();
                mockMvcTimes.add((t1 - t0) / 1_000_000.0);
                payloadBytes = res.getResponse().getContentAsByteArray().length;

                // Measure Service
                TenantContext.setCurrentTenant(tenantId);
                try {
                    long t2 = System.nanoTime();
                    healthSummaryService.getClientsHealth(connectionId);
                    long t3 = System.nanoTime();
                    serviceTimes.add((t3 - t2) / 1_000_000.0);
                } finally {
                    TenantContext.clear();
                }

                // Measure DB query for scoped executions directly
                long t4 = System.nanoTime();
                List<BackupExecution> execList = executionRepository
                        .findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(tenantId, connectionId, List.of(jobAId, jobBId));
                long t5 = System.nanoTime();
                dbTimes.add((t5 - t4) / 1_000_000.0);
            }

            // Measure Memory
            System.gc();
            Thread.sleep(100);
            long heapBefore = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
            TenantContext.setCurrentTenant(tenantId);
            try {
                healthSummaryService.getClientsHealth(connectionId);
            } finally {
                TenantContext.clear();
            }
            long heapAfter = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
            double heapDeltaMb = Math.max(0, (heapAfter - heapBefore) / (1024.0 * 1024.0));

            // Statistics calculation
            Collections.sort(mockMvcTimes);
            Collections.sort(serviceTimes);
            Collections.sort(dbTimes);

            double mockMvcP50 = mockMvcTimes.get(MEASURED_ROUNDS / 2);
            double mockMvcP95 = mockMvcTimes.get((int) (MEASURED_ROUNDS * 0.95));
            double serviceP50 = serviceTimes.get(MEASURED_ROUNDS / 2);
            double serviceP95 = serviceTimes.get((int) (MEASURED_ROUNDS * 0.95));
            double dbP50 = dbTimes.get(MEASURED_ROUNDS / 2);
            double dbP95 = dbTimes.get((int) (MEASURED_ROUNDS * 0.95));

            int totalEntitiesLoaded = scale + 5; // Subclient A + Subclient B

            System.out.println("-----------------------------------------------------------------------------------------");
            System.out.println("SCALE LEVEL: " + scale + " EXECUTIONS FOR SUBCLIENT A (TOTAL LOADED ENTITIES: " + totalEntitiesLoaded + ")");
            System.out.println("Health Assertion: PASS (HAS_FAILED_SUBCLIENT, Streak=3, SubB=Success, Unscoped filtered out)");
            System.out.println("Payload Size: " + payloadBytes + " bytes");
            System.out.println("Heap Delta (Service execution): " + String.format("%.2f MB", heapDeltaMb));
            System.out.println("Timings across " + MEASURED_ROUNDS + " rounds after " + WARMUP_ROUNDS + " warmup rounds:");
            System.out.println(String.format("  - T_MockMvc (HTTP + Auth + Service): p50 = %.2f ms | p95 = %.2f ms (min = %.2f ms, max = %.2f ms)",
                    mockMvcP50, mockMvcP95, mockMvcTimes.get(0), mockMvcTimes.get(MEASURED_ROUNDS - 1)));
            System.out.println(String.format("  - T_Service (Business logic + DB):  p50 = %.2f ms | p95 = %.2f ms (min = %.2f ms, max = %.2f ms)",
                    serviceP50, serviceP95, serviceTimes.get(0), serviceTimes.get(MEASURED_ROUNDS - 1)));
            System.out.println(String.format("  - T_DB (Executions query only):    p50 = %.2f ms | p95 = %.2f ms (min = %.2f ms, max = %.2f ms)",
                    dbP50, dbP95, dbTimes.get(0), dbTimes.get(MEASURED_ROUNDS - 1)));
            System.out.println("\nEXPLAIN (ANALYZE, BUFFERS) for actual JPA query at Scale " + scale + ":");
            System.out.println(explainPlan);
            System.out.println("-----------------------------------------------------------------------------------------\n");
        }
    }
}
