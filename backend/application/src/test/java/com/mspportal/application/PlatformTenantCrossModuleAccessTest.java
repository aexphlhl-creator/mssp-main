package com.mspportal.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.entity.Tenant;
import com.mspportal.auth.entity.User;
import com.mspportal.auth.entity.UserTenantGrant;
import com.mspportal.auth.repository.TenantRepository;
import com.mspportal.auth.repository.UserRepository;
import com.mspportal.auth.repository.UserTenantGrantRepository;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.backup.entity.BackupAlert;
import com.mspportal.backup.entity.BackupRepository;
import com.mspportal.backup.enums.BackupAlertSeverity;
import com.mspportal.backup.enums.BackupAlertStatus;
import com.mspportal.backup.enums.BackupRepositoryStatus;
import com.mspportal.backup.enums.BackupRepositoryType;
import com.mspportal.backup.repository.BackupAlertRepository;
import com.mspportal.backup.repository.BackupRepositoryRepository;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.monitoring.entity.Alert;
import com.mspportal.monitoring.entity.Device;
import com.mspportal.monitoring.entity.Site;
import com.mspportal.monitoring.enums.AlertSeverity;
import com.mspportal.monitoring.enums.AlertStatus;
import com.mspportal.monitoring.enums.DeviceStatus;
import com.mspportal.monitoring.enums.DeviceType;
import com.mspportal.monitoring.enums.SiteStatus;
import com.mspportal.monitoring.repository.AlertRepository;
import com.mspportal.monitoring.repository.DeviceRepository;
import com.mspportal.monitoring.repository.SiteRepository;
import com.mspportal.security.entity.SecurityEvent;
import com.mspportal.security.enums.SecurityEventSeverity;
import com.mspportal.security.enums.SecurityEventStatus;
import com.mspportal.security.enums.SecurityEventType;
import com.mspportal.security.repository.SecurityEventRepository;
import com.mspportal.subscription.entity.Contract;
import com.mspportal.subscription.entity.CustomerAccount;
import com.mspportal.subscription.entity.Plan;
import com.mspportal.subscription.entity.TenantSubscription;
import com.mspportal.subscription.enums.FeatureKey;
import com.mspportal.subscription.enums.SubscriptionStatus;
import com.mspportal.subscription.repository.ContractRepository;
import com.mspportal.subscription.repository.CustomerAccountRepository;
import com.mspportal.subscription.repository.PlanRepository;
import com.mspportal.subscription.repository.TenantSubscriptionRepository;
import com.mspportal.ticketing.entity.SlaPolicy;
import com.mspportal.ticketing.entity.Ticket;
import com.mspportal.ticketing.enums.TicketCategory;
import com.mspportal.ticketing.enums.TicketPriority;
import com.mspportal.ticketing.enums.TicketSource;
import com.mspportal.ticketing.enums.TicketStatus;
import com.mspportal.ticketing.repository.SlaPolicyRepository;
import com.mspportal.ticketing.repository.TicketRepository;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PlatformTenantCrossModuleAccessTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;
    @Autowired PlatformTransactionManager transactionManager;

    @Autowired TenantRepository tenantRepository;
    @Autowired UserRepository userRepository;
    @Autowired UserTenantGrantRepository grantRepository;
    @Autowired PlanRepository planRepository;
    @Autowired TenantSubscriptionRepository subscriptionRepository;

    @Autowired SiteRepository siteRepository;
    @Autowired DeviceRepository deviceRepository;
    @Autowired AlertRepository alertRepository;
    @Autowired SecurityEventRepository securityEventRepository;
    @Autowired BackupRepositoryRepository backupRepositoryRepository;
    @Autowired BackupAlertRepository backupAlertRepository;
    @Autowired TicketRepository ticketRepository;
    @Autowired SlaPolicyRepository slaPolicyRepository;
    @Autowired CustomerAccountRepository customerAccountRepository;
    @Autowired ContractRepository contractRepository;

    private String tenantA;
    private String tenantB;
    private String sysAdminTenant;

    private User superAdminUser;
    private User regularTechUser;

    private String superAdminToken;
    private String regularTechToken;

    private UUID deviceAId;
    private UUID deviceBId;
    private UUID deviceSysAdminId;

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
        tenantA = "cross-a-" + run;
        tenantB = "cross-b-" + run;
        sysAdminTenant = "SYS_ADMIN";

        Plan plan = new Plan();
        plan.setName("PLAN_CROSS_" + run);
        plan.setFeatures(EnumSet.allOf(FeatureKey.class));
        Plan savedPlan = planRepository.saveAndFlush(plan);

        for (String t : List.of(tenantA, tenantB, sysAdminTenant)) {
            if (tenantRepository.findByTenantIdentifier(t).isEmpty()) {
                Tenant tenant = new Tenant();
                tenant.setName("Tenant " + t);
                tenant.setTenantIdentifier(t);
                tenantRepository.saveAndFlush(tenant);
            }
        }

        for (String t : List.of(tenantA, tenantB)) {
            final String tid = t;
            asTenant(tid, () -> {
                TenantSubscription sub = new TenantSubscription();
                sub.setTenantId(tid);
                sub.setPlan(savedPlan);
                sub.setStatus(SubscriptionStatus.ACTIVE);
                sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
                sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
                return subscriptionRepository.saveAndFlush(sub);
            });
        }

        // Create Super Admin user
        superAdminUser = new User();
        superAdminUser.setEmail("superadmin-" + run + "@mspportal.local");
        superAdminUser.setPasswordHash("$2a$10$dummy");
        superAdminUser.setRole("ROLE_PLATFORM_ADMIN");
        superAdminUser.setTenantIdentifier(sysAdminTenant);
        superAdminUser.setSuperAdmin(true);
        superAdminUser = userRepository.saveAndFlush(superAdminUser);

        // Create regular MSP Tech user
        regularTechUser = new User();
        regularTechUser.setEmail("tech-" + run + "@mspportal.local");
        regularTechUser.setPasswordHash("$2a$10$dummy");
        regularTechUser.setRole("ROLE_PLATFORM_TECH");
        regularTechUser.setTenantIdentifier(sysAdminTenant);
        regularTechUser.setSuperAdmin(false);
        regularTechUser = userRepository.saveAndFlush(regularTechUser);

        // Grant Tenant A to regularTechUser
        UserTenantGrant grantA = new UserTenantGrant();
        grantA.setUserId(regularTechUser.getId());
        grantA.setTenantIdentifier(tenantA);
        grantRepository.saveAndFlush(grantA);

        superAdminToken = "Bearer " + jwt.generateToken(superAdminUser.getEmail(), superAdminUser.getRole(), sysAdminTenant);
        regularTechToken = "Bearer " + jwt.generateToken(regularTechUser.getEmail(), regularTechUser.getRole(), sysAdminTenant);

        // Seed data in Tenant A
        asTenant(tenantA, () -> {
            Site site = new Site();
            site.setName("Site A " + run);
            site.setStatus(SiteStatus.ACTIVE);
            Site savedSite = siteRepository.save(site);

            Device device = new Device();
            device.setSiteId(savedSite.getId());
            device.setHostname("srv-a.local");
            device.setDisplayName("Server A");
            device.setDeviceType(DeviceType.SERVER);
            device.setStatus(DeviceStatus.ONLINE);
            deviceAId = deviceRepository.save(device).getId();

            BackupAlert ba = new BackupAlert();
            ba.setTitle("Alert A");
            ba.setSeverity(BackupAlertSeverity.CRITICAL);
            ba.setStatus(BackupAlertStatus.OPEN);
            backupAlertRepository.save(ba);

            Ticket t = new Ticket();
            t.setTicketNumber("TICK-A-" + run);
            t.setTitle("Ticket A");
            t.setDescription("Desc A");
            t.setStatus(TicketStatus.OPEN);
            t.setPriority(TicketPriority.MEDIUM);
            t.setCategory(TicketCategory.NETWORK);
            t.setSource(TicketSource.PORTAL);
            ticketRepository.save(t);
            return null;
        });

        // Seed data in Tenant B
        asTenant(tenantB, () -> {
            Site site = new Site();
            site.setName("Site B " + run);
            site.setStatus(SiteStatus.ACTIVE);
            Site savedSite = siteRepository.save(site);

            Device device = new Device();
            device.setSiteId(savedSite.getId());
            device.setHostname("srv-b.local");
            device.setDisplayName("Server B");
            device.setDeviceType(DeviceType.SERVER);
            device.setStatus(DeviceStatus.ONLINE);
            deviceBId = deviceRepository.save(device).getId();

            BackupAlert ba = new BackupAlert();
            ba.setTitle("Alert B");
            ba.setSeverity(BackupAlertSeverity.CRITICAL);
            ba.setStatus(BackupAlertStatus.OPEN);
            alertBId = backupAlertRepository.save(ba).getId();
            return null;
        });

        // Seed data in SYS_ADMIN
        asTenant(sysAdminTenant, () -> {
            Site site = new Site();
            site.setName("SysAdmin Site " + run);
            site.setStatus(SiteStatus.ACTIVE);
            Site savedSite = siteRepository.save(site);

            Device device = new Device();
            device.setSiteId(savedSite.getId());
            device.setHostname("sysadmin-core.local");
            device.setDisplayName("SysAdmin Core");
            device.setDeviceType(DeviceType.SERVER);
            device.setStatus(DeviceStatus.ONLINE);
            deviceSysAdminId = deviceRepository.save(device).getId();
            return null;
        });
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    // -------------------------------------------------------------------------
    // 1. Regular Tech without tenant context: Whitelist vs Blocked Business APIs
    // -------------------------------------------------------------------------

    @Test
    void regularTech_withoutTenantContext_permittedWhitelistEndpoints() throws Exception {
        // GET /auth/me -> 200
        mockMvc.perform(get("/api/v1/auth/me").header("Authorization", regularTechToken))
                .andExpect(status().isOk());

        // GET /auth/tenants -> 200, returns ONLY granted Tenant A
        MvcResult res = mockMvc.perform(get("/api/v1/auth/tenants").header("Authorization", regularTechToken))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode root = objectMapper.readTree(res.getResponse().getContentAsString());
        assertTrue(root.isArray());
        assertEquals(1, root.size());
        assertEquals(tenantA, root.get(0).get("id").asText());
    }

    @Test
    void regularTech_withoutTenantContext_blockedFromAllBusinessApis() throws Exception {
        // Monitoring
        mockMvc.perform(get("/api/v1/monitoring/devices").header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());

        // Backup
        mockMvc.perform(get("/api/v1/backup/alerts").header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());

        // Security
        mockMvc.perform(get("/api/v1/security/events").header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());

        // Tickets
        mockMvc.perform(get("/api/v1/tickets").header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());

        // Reading SYS_ADMIN object by ID without tenant context is strictly forbidden
        mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceSysAdminId).header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());

        // Reading Tenant B object by ID without tenant context is strictly forbidden
        mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceBId).header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());
    }

    // -------------------------------------------------------------------------
    // 2. Unauthorized Tenant Switching at Filter
    // -------------------------------------------------------------------------

    @Test
    void regularTech_switchingToUnauthorizedTenant_returns403FromFilter() throws Exception {
        // Tech tries to switch to Tenant B (not granted)
        mockMvc.perform(get("/api/v1/monitoring/devices?tenantId=" + tenantB).header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void regularTech_switchingToSysAdmin_returns403FromFilter() throws Exception {
        // Tech tries to switch to SYS_ADMIN
        mockMvc.perform(get("/api/v1/monitoring/devices?tenantId=" + sysAdminTenant).header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());
    }

    @Test
    void regularTech_switchingToUnknownTenant_returns400FromFilter() throws Exception {
        mockMvc.perform(get("/api/v1/monitoring/devices?tenantId=non-existent-xyz").header("Authorization", regularTechToken))
                .andExpect(status().isBadRequest());
    }

    // -------------------------------------------------------------------------
    // 3. Regular Tech on Granted Tenant A: Scoped Access & Cross-tenant Rejection
    // -------------------------------------------------------------------------

    @Test
    void regularTech_onGrantedTenantA_listsOnlyTenantAData() throws Exception {
        // Devices
        MvcResult res = mockMvc.perform(get("/api/v1/monitoring/devices?tenantId=" + tenantA).header("Authorization", regularTechToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rootDevices = objectMapper.readTree(res.getResponse().getContentAsString());
        JsonNode items = rootDevices.isArray() ? rootDevices : rootDevices.get("content");
        assertEquals(1, items.size());
        assertEquals(deviceAId.toString(), items.get(0).get("id").asText());

        // Backup alerts
        MvcResult alertRes = mockMvc.perform(get("/api/v1/backup/alerts?tenantId=" + tenantA).header("Authorization", regularTechToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode alertItems = objectMapper.readTree(alertRes.getResponse().getContentAsString()).get("content");
        assertEquals(1, alertItems.size());
        assertEquals("Alert A", alertItems.get(0).get("title").asText());
    }

    @Test
    void regularTech_onTenantA_cannotReadOrModifyTenantBObjectById() throws Exception {
        // Read device of Tenant B while targeting Tenant A
        mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceBId + "?tenantId=" + tenantA)
                        .header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());

        // Modify alert of Tenant B while targeting Tenant A
        mockMvc.perform(patch("/api/v1/backup/alerts/" + alertBId + "/acknowledge?tenantId=" + tenantA)
                        .header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());
    }

    // -------------------------------------------------------------------------
    // 4. Super Admin Management & Dynamic Grant/Revocation Flow
    // -------------------------------------------------------------------------

    @Test
    void superAdmin_canAccessAnyTenant_andCanManageGrantsDynamically() throws Exception {
        // Super admin can access Tenant A
        mockMvc.perform(get("/api/v1/monitoring/devices?tenantId=" + tenantA).header("Authorization", superAdminToken))
                .andExpect(status().isOk());

        // Super admin can access Tenant B
        mockMvc.perform(get("/api/v1/monitoring/devices?tenantId=" + tenantB).header("Authorization", superAdminToken))
                .andExpect(status().isOk());

        // Regular tech cannot call grant management API
        mockMvc.perform(post("/api/v1/platform/users/" + regularTechUser.getId() + "/tenant-grants")
                        .header("Authorization", regularTechToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantIdentifiers\":[\"" + tenantB + "\"]}"))
                .andExpect(status().isForbidden());

        // Super admin grants Tenant B to regular tech
        mockMvc.perform(post("/api/v1/platform/users/" + regularTechUser.getId() + "/tenant-grants")
                        .header("Authorization", superAdminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantIdentifiers\":[\"" + tenantB + "\"]}"))
                .andExpect(status().isOk());

        // Now regular tech CAN access Tenant B
        mockMvc.perform(get("/api/v1/monitoring/devices?tenantId=" + tenantB).header("Authorization", regularTechToken))
                .andExpect(status().isOk());

        // Super admin revokes Tenant B from regular tech
        mockMvc.perform(delete("/api/v1/platform/users/" + regularTechUser.getId() + "/tenant-grants/" + tenantB)
                        .header("Authorization", superAdminToken))
                .andExpect(status().isNoContent());

        // Regular tech is immediately blocked again from Tenant B
        mockMvc.perform(get("/api/v1/monitoring/devices?tenantId=" + tenantB).header("Authorization", regularTechToken))
                .andExpect(status().isForbidden());
    }
}
