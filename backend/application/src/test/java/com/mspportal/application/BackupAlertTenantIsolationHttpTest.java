package com.mspportal.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.entity.Tenant;
import com.mspportal.auth.entity.User;
import com.mspportal.auth.repository.TenantRepository;
import com.mspportal.auth.repository.UserRepository;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.backup.entity.BackupAlert;
import com.mspportal.backup.enums.BackupAlertSeverity;
import com.mspportal.backup.enums.BackupAlertStatus;
import com.mspportal.backup.repository.BackupAlertRepository;
import com.mspportal.common.tenant.TenantContext;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BackupAlertTenantIsolationHttpTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired TenantRepository tenantRepository;
    @Autowired UserRepository userRepository;
    @Autowired PlanRepository planRepository;
    @Autowired TenantSubscriptionRepository subscriptionRepository;
    @Autowired BackupAlertRepository backupAlertRepository;

    private String tenantA;
    private String tenantB;
    private String platformTenant;
    private String customerA;
    private String customerAdminA;
    private String platformAdmin;

    private UUID alertAId;
    private UUID alertBId;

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
        tenantA = "alert-a-" + run;
        tenantB = "alert-b-" + run;
        platformTenant = "platform-" + run;

        Plan plan = new Plan();
        plan.setName("PLAN_ALERT_" + run);
        plan.setFeatures(EnumSet.allOf(FeatureKey.class));
        Plan savedPlan = planRepository.saveAndFlush(plan);

        for (String t : List.of(tenantA, tenantB, platformTenant)) {
            Tenant tenant = new Tenant();
            tenant.setName("Tenant " + t);
            tenant.setTenantIdentifier(t);
            tenantRepository.saveAndFlush(tenant);
        }

        for (String t : List.of(tenantA, tenantB)) {
            final String tenantId = t;
            asTenant(tenantId, () -> {
                TenantSubscription sub = new TenantSubscription();
                sub.setTenantId(tenantId);
                sub.setPlan(savedPlan);
                sub.setStatus(SubscriptionStatus.ACTIVE);
                sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
                sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
                return subscriptionRepository.saveAndFlush(sub);
            });
        }

        // Seed alert for Tenant A
        alertAId = asTenant(tenantA, () -> {
            BackupAlert alertA = new BackupAlert();
            alertA.setTitle("Alert Tenant A");
            alertA.setMessage("Disk full on client A");
            alertA.setSeverity(BackupAlertSeverity.CRITICAL);
            alertA.setStatus(BackupAlertStatus.OPEN);
            alertA.setCreatedAt(Instant.now());
            return backupAlertRepository.saveAndFlush(alertA).getId();
        });

        // Seed alert for Tenant B
        alertBId = asTenant(tenantB, () -> {
            BackupAlert alertB = new BackupAlert();
            alertB.setTitle("Alert Tenant B");
            alertB.setMessage("Network failure on client B");
            alertB.setSeverity(BackupAlertSeverity.WARNING);
            alertB.setStatus(BackupAlertStatus.OPEN);
            alertB.setCreatedAt(Instant.now());
            return backupAlertRepository.saveAndFlush(alertB).getId();
        });

        customerA = "Bearer " + jwt.generateToken("user@a.local", "ROLE_CUSTOMER_USER", tenantA);
        customerAdminA = "Bearer " + jwt.generateToken("admin@a.local", "ROLE_CUSTOMER_ADMIN", tenantA);

        userRepository.deleteAll();

        User superAdmin = new User();
        superAdmin.setEmail("superadmin@mspportal.local");
        superAdmin.setName("Super Admin");
        superAdmin.setRole("ROLE_PLATFORM_ADMIN");
        superAdmin.setStatus("ACTIVE");
        superAdmin.setTenantIdentifier(platformTenant);
        superAdmin.setSuperAdmin(true);
        superAdmin.setPasswordHash("hash");
        userRepository.saveAndFlush(superAdmin);

        platformAdmin = "Bearer " + jwt.generateToken("superadmin@mspportal.local", "ROLE_PLATFORM_ADMIN", platformTenant);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void customerA_cannotViewAlertOfTenantB_returns403() throws Exception {
        mockMvc.perform(get("/api/v1/backup/alerts/" + alertBId)
                        .header("Authorization", customerA))
                .andExpect(status().isForbidden());
    }

    @Test
    void customerA_passingTenantBQueryParam_isIgnoredByFilter_andReturnsOnlyTenantAAlerts() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/backup/alerts?tenantId=" + tenantB)
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(res.getResponse().getContentAsString());
        JsonNode items = root.get("content");
        assertNotNull(items);
        assertTrue(items.size() > 0);
        for (JsonNode item : items) {
            assertEquals(tenantA, item.get("tenantId").asText());
            assertNotEquals(alertBId.toString(), item.get("id").asText());
        }
    }

    @Test
    void customerA_callingAlertsWithoutParams_returnsOnlyTenantAAlerts() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/backup/alerts")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(res.getResponse().getContentAsString());
        JsonNode items = root.get("content");
        assertNotNull(items);
        assertEquals(1, items.size());
        assertEquals(tenantA, items.get(0).get("tenantId").asText());
        assertEquals(alertAId.toString(), items.get(0).get("id").asText());
    }

    @Test
    void customerA_callingSummaryWithTenantBQueryParam_isIgnored_andReturnsOnlyTenantAKPI() throws Exception {
        // Alert A in tenantA has CRITICAL severity (status=OPEN).
        // Alert B in tenantB has WARNING severity (status=OPEN).
        MvcResult res = mockMvc.perform(get("/api/v1/backup/alerts/summary?tenantId=" + tenantB)
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode summary = objectMapper.readTree(res.getResponse().getContentAsString());
        assertEquals(1, summary.get("total").asInt());
        assertEquals(1, summary.get("open").asInt());
        assertEquals(1, summary.get("critical").asInt(), "Tenant A has 1 CRITICAL alert");
        assertEquals(0, summary.get("warning").asInt(), "Must NOT see Tenant B's WARNING alert");
    }

    @Test
    void customerA_callingSummaryWithoutParams_returnsOnlyTenantAKPI() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/backup/alerts/summary")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode summary = objectMapper.readTree(res.getResponse().getContentAsString());
        assertEquals(1, summary.get("total").asInt());
        assertEquals(1, summary.get("open").asInt());
        assertEquals(1, summary.get("critical").asInt(), "Tenant A has 1 CRITICAL alert");
        assertEquals(0, summary.get("warning").asInt(), "Must NOT see Tenant B's WARNING alert");
    }

    @Test
    void customerAdminA_cannotAcknowledgeOrResolveAlertOfTenantB_dataRemainsIntact() throws Exception {
        mockMvc.perform(patch("/api/v1/backup/alerts/" + alertBId + "/acknowledge")
                        .header("Authorization", customerAdminA))
                .andExpect(status().isForbidden());

        mockMvc.perform(patch("/api/v1/backup/alerts/" + alertBId + "/resolve")
                        .header("Authorization", customerAdminA))
                .andExpect(status().isForbidden());

        // Verify alert B in DB is unchanged
        asTenant(tenantB, () -> {
            BackupAlert alertB = backupAlertRepository.findById(alertBId).orElseThrow();
            assertEquals(BackupAlertStatus.OPEN, alertB.getStatus());
            assertNull(alertB.getResolvedAt());
            return null;
        });
    }

    @Test
    void platformAdmin_switchingToTenantB_seesOnlyTenantBAlerts() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/backup/alerts?tenantId=" + tenantB)
                        .header("Authorization", platformAdmin))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(res.getResponse().getContentAsString());
        JsonNode items = root.get("content");
        assertNotNull(items);
        assertEquals(1, items.size());
        assertEquals(alertBId.toString(), items.get(0).get("id").asText());
        assertEquals(tenantB, items.get(0).get("tenantId").asText());
    }

    @Test
    void platformAdmin_withTenantBContext_cannotAccessAlertOfTenantA() throws Exception {
        // Platform admin targeting Tenant B attempts to read Alert A (belonging to Tenant A)
        mockMvc.perform(get("/api/v1/backup/alerts/" + alertAId + "?tenantId=" + tenantB)
                        .header("Authorization", platformAdmin))
                .andExpect(status().isForbidden());
    }

    @Test
    void unknownTenant_returns400FromFilter() throws Exception {
        mockMvc.perform(get("/api/v1/backup/alerts?tenantId=non-existent-tenant-xyz")
                        .header("Authorization", platformAdmin))
                .andExpect(status().isBadRequest());
    }

    @Test
    void alertActionableBooleanContract_onlyActionableInJson_filterReturns5ActionableAlerts() throws Exception {
        // Seed 4 additional actionable alerts (alertAId is the 1st) -> Total 5 actionable alerts in Tenant A
        asTenant(tenantA, () -> {
            for (int i = 2; i <= 5; i++) {
                BackupAlert extraActionable = new BackupAlert();
                extraActionable.setTitle("Actionable Alert " + i);
                extraActionable.setMessage("Actionable issue " + i);
                extraActionable.setSeverity(BackupAlertSeverity.WARNING);
                extraActionable.setStatus(BackupAlertStatus.OPEN);
                extraActionable.setActionable(true);
                extraActionable.setCreatedAt(Instant.now());
                backupAlertRepository.saveAndFlush(extraActionable);
            }
            return null;
        });

        // Seed 2 routine alerts in Tenant A
        UUID routineAlert1Id = asTenant(tenantA, () -> {
            BackupAlert routineAlert1 = new BackupAlert();
            routineAlert1.setTitle("Routine Alert 1 - Job Activity");
            routineAlert1.setMessage("Job activity info");
            routineAlert1.setSeverity(BackupAlertSeverity.INFO);
            routineAlert1.setStatus(BackupAlertStatus.OPEN);
            routineAlert1.setActionable(false);
            routineAlert1.setCreatedAt(Instant.now());
            return backupAlertRepository.saveAndFlush(routineAlert1).getId();
        });

        UUID routineAlert2Id = asTenant(tenantA, () -> {
            BackupAlert routineAlert2 = new BackupAlert();
            routineAlert2.setTitle("Routine Alert 2 - Job Succeeded");
            routineAlert2.setMessage("Job completed successfully");
            routineAlert2.setSeverity(BackupAlertSeverity.INFO);
            routineAlert2.setStatus(BackupAlertStatus.OPEN);
            routineAlert2.setActionable(false);
            routineAlert2.setCreatedAt(Instant.now());
            return backupAlertRepository.saveAndFlush(routineAlert2).getId();
        });

        // 1. Single alert detail GET - actionable alert: has "actionable": true, NO "isActionable"
        MvcResult actionableRes = mockMvc.perform(get("/api/v1/backup/alerts/" + alertAId)
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode actionableJson = objectMapper.readTree(actionableRes.getResponse().getContentAsString());
        assertTrue(actionableJson.has("actionable"), "JSON must have 'actionable' field");
        assertFalse(actionableJson.has("isActionable"), "JSON must NOT have 'isActionable' field");
        assertTrue(actionableJson.get("actionable").asBoolean());

        // 2. Single alert detail GET - routine alert: has "actionable": false, NO "isActionable"
        MvcResult routineRes = mockMvc.perform(get("/api/v1/backup/alerts/" + routineAlert1Id)
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode routineJson = objectMapper.readTree(routineRes.getResponse().getContentAsString());
        assertTrue(routineJson.has("actionable"), "JSON must have 'actionable' field");
        assertFalse(routineJson.has("isActionable"), "JSON must NOT have 'isActionable' field");
        assertFalse(routineJson.get("actionable").asBoolean());

        // 3. Filter ?isActionable=true returns EXACTLY 5 actionable alerts
        MvcResult filteredRes = mockMvc.perform(get("/api/v1/backup/alerts?isActionable=true")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode filteredContent = objectMapper.readTree(filteredRes.getResponse().getContentAsString()).get("content");
        assertEquals(5, filteredContent.size(), "Filter isActionable=true must return exactly 5 actionable alerts");
        for (JsonNode item : filteredContent) {
            assertTrue(item.has("actionable"), "Filtered items must have 'actionable'");
            assertFalse(item.has("isActionable"), "Filtered items must NOT have 'isActionable'");
            assertTrue(item.get("actionable").asBoolean(), "Filtered items must have actionable == true");
            assertNotEquals(routineAlert1Id.toString(), item.get("id").asText());
            assertNotEquals(routineAlert2Id.toString(), item.get("id").asText());
        }

        // 4. All alerts (no filter) returns 7 alerts (5 actionable + 2 routine)
        MvcResult allRes = mockMvc.perform(get("/api/v1/backup/alerts")
                        .header("Authorization", customerA))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode allContent = objectMapper.readTree(allRes.getResponse().getContentAsString()).get("content");
        assertEquals(7, allContent.size(), "All alerts list must contain 7 items (5 actionable + 2 routine)");
        for (JsonNode item : allContent) {
            assertTrue(item.has("actionable"), "All items must have 'actionable'");
            assertFalse(item.has("isActionable"), "All items must NOT have 'isActionable'");
        }

        // 5. Routine alerts reject Ack/Resolve with 400 Bad Request
        mockMvc.perform(patch("/api/v1/backup/alerts/" + routineAlert1Id + "/acknowledge")
                        .header("Authorization", customerAdminA))
                .andExpect(status().isBadRequest());

        mockMvc.perform(patch("/api/v1/backup/alerts/" + routineAlert1Id + "/resolve")
                        .header("Authorization", customerAdminA))
                .andExpect(status().isBadRequest());

        // 6. Actionable alerts permit Ack and Resolve
        mockMvc.perform(patch("/api/v1/backup/alerts/" + alertAId + "/acknowledge")
                        .header("Authorization", customerAdminA))
                .andExpect(status().isOk());

        mockMvc.perform(patch("/api/v1/backup/alerts/" + alertAId + "/resolve")
                        .header("Authorization", customerAdminA))
                .andExpect(status().isOk());
    }
}
