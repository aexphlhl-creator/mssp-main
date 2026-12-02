package com.mspportal.application;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.entity.Tenant;
import com.mspportal.auth.entity.User;
import com.mspportal.auth.entity.UserTenantGrant;
import com.mspportal.auth.repository.TenantRepository;
import com.mspportal.auth.repository.UserRepository;
import com.mspportal.auth.repository.UserTenantGrantRepository;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.backup.entity.BackupRepository;
import com.mspportal.backup.enums.BackupRepositoryStatus;
import com.mspportal.backup.enums.BackupRepositoryType;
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
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * A platform user's ?tenantId= switches the tenant before any transaction opens, so every query runs for the
 * target tenant; customers' tenantId is ignored; the switch never leaks into the next request; and a successful
 * switch to another tenant writes exactly one [AUDIT] line.
 */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PlatformTenantSwitchTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;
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
    @Autowired TicketRepository ticketRepository;
    @Autowired SlaPolicyRepository slaPolicyRepository;
    @Autowired CustomerAccountRepository customerAccountRepository;
    @Autowired ContractRepository contractRepository;

    /** One list endpoint per way the services handle tenantId: (a) helper inside the transaction, (b) switch before it, (c) explicit tenant in the query. */
    private static final List<String> ENDPOINTS = List.of(
            "/api/v1/monitoring/sites", "/api/v1/monitoring/devices", "/api/v1/monitoring/alerts",   // (a)
            "/api/v1/security/events", "/api/v1/backup/repositories",                               // (a)
            "/api/v1/tickets", "/api/v1/sla",                                                        // (b)
            "/api/v1/contracts");                                                                    // (c)

    private String s, a, b, c;                       // S = the platform users' own tenant, C = exists but has no contract
    private String admin, tech, customerA;
    private final Map<String, Map<String, Set<String>>> idsByTenant = new HashMap<>();
    private final ListAppender<ILoggingEvent> audit = new ListAppender<>();
    private final Logger auditLogger = (Logger) LoggerFactory.getLogger("msp.audit");

    @BeforeEach
    void setUp() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        s = "switch-s-" + run; a = "switch-a-" + run; b = "switch-b-" + run; c = "switch-c-" + run;
        jdbc.execute("CREATE SEQUENCE IF NOT EXISTS ticket_number_seq START WITH 1000");

        Plan plan = new Plan();
        plan.setName("SWITCH_" + run);
        plan.setFeatures(EnumSet.allOf(FeatureKey.class));
        Plan savedPlan = planRepository.saveAndFlush(plan);

        for (String t : List.of(s, a, b, c)) {
            Tenant tenant = new Tenant();
            tenant.setName("Tenant " + t);
            tenant.setTenantIdentifier(t);
            tenantRepository.saveAndFlush(tenant);
        }
        for (String t : List.of(a, b)) {
            subscribe(t, savedPlan);
            idsByTenant.put(t, seed(t));
        }
        Map<String, Set<String>> own = new HashMap<>();
        own.put("/api/v1/monitoring/sites", Set.of(asTenant(s, () -> site(s).toString())));
        idsByTenant.put(s, own);

        grantRepository.deleteAll();
        userRepository.deleteAll();

        User adminUser = new User();
        adminUser.setEmail("admin@test.com");
        adminUser.setName("Admin User");
        adminUser.setRole("ROLE_PLATFORM_ADMIN");
        adminUser.setStatus("ACTIVE");
        adminUser.setTenantIdentifier(s);
        adminUser.setSuperAdmin(true);
        adminUser.setPasswordHash("hash");
        userRepository.saveAndFlush(adminUser);

        User techUser = new User();
        techUser.setEmail("tech@test.com");
        techUser.setName("Tech User");
        techUser.setRole("ROLE_PLATFORM_TECH");
        techUser.setStatus("ACTIVE");
        techUser.setTenantIdentifier(s);
        techUser.setSuperAdmin(false);
        techUser.setPasswordHash("hash");
        techUser = userRepository.saveAndFlush(techUser);

        UserTenantGrant grantB = new UserTenantGrant();
        grantB.setUserId(techUser.getId());
        grantB.setTenantIdentifier(b);
        grantRepository.saveAndFlush(grantB);

        UserTenantGrant grantC = new UserTenantGrant();
        grantC.setUserId(techUser.getId());
        grantC.setTenantIdentifier(c);
        grantRepository.saveAndFlush(grantC);

        admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", s);
        tech = "Bearer " + jwt.generateToken("tech@test.com", "ROLE_PLATFORM_TECH", s);
        customerA = "Bearer " + jwt.generateToken("customer@test.com", "ROLE_CUSTOMER_ADMIN", a);

        audit.start();
        auditLogger.addAppender(audit);
    }

    @AfterEach
    void tearDown() {
        auditLogger.detachAppender(audit);
        TenantContext.clear();
    }

    // ---------------------------------------------------------------- data

    private <T> T asTenant(String tenant, Supplier<T> action) {
        TenantContext.setCurrentTenant(tenant);
        try {
            return new TransactionTemplate(transactionManager).execute(st -> action.get());
        } finally {
            TenantContext.clear();
        }
    }

    private void subscribe(String tenant, Plan plan) {
        asTenant(tenant, () -> {
            TenantSubscription sub = new TenantSubscription();
            sub.setTenantId(tenant);
            sub.setStatus(SubscriptionStatus.ACTIVE);
            sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
            sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
            sub.setPlan(plan);
            return subscriptionRepository.saveAndFlush(sub);
        });
    }

    private UUID site(String tenant) {
        Site site = new Site();
        site.setName("Site " + tenant);
        site.setStatus(SiteStatus.ACTIVE);
        return siteRepository.save(site).getId();
    }

    private Map<String, Set<String>> seed(String t) {
        return asTenant(t, () -> {
            Map<String, Set<String>> ids = new HashMap<>();
            UUID siteId = site(t);
            Device device = new Device();
            device.setSiteId(siteId);
            device.setHostname("host-" + t);
            device.setDeviceType(DeviceType.SERVER);
            device.setStatus(DeviceStatus.ONLINE);
            UUID deviceId = deviceRepository.save(device).getId();
            Alert alert = new Alert();
            alert.setDeviceId(deviceId);
            alert.setType("TEST");
            alert.setSeverity(AlertSeverity.WARNING);
            alert.setTitle("Alert " + t);
            alert.setStatus(AlertStatus.OPEN);
            SecurityEvent event = new SecurityEvent();
            event.setType(SecurityEventType.values()[0]);
            event.setSeverity(SecurityEventSeverity.LOW);
            event.setStatus(SecurityEventStatus.OPEN);
            event.setTitle("Event " + t);
            BackupRepository repo = new BackupRepository();
            repo.setName("Repo " + t);
            repo.setType(BackupRepositoryType.values()[0]);
            repo.setEndpoint("nfs://" + t);
            repo.setStatus(BackupRepositoryStatus.ONLINE);
            Ticket ticket = new Ticket();
            ticket.setTicketNumber("INC-" + t);
            ticket.setTitle("Ticket " + t);
            ticket.setDescription("Ticket of " + t);
            ticket.setStatus(TicketStatus.OPEN);
            ticket.setPriority(TicketPriority.MEDIUM);
            ticket.setCategory(TicketCategory.NETWORK);
            ticket.setSource(TicketSource.PORTAL);
            ticket.setRequesterId("user@" + t);
            SlaPolicy policy = new SlaPolicy();
            policy.setName("Policy " + t);
            policy.setTargetRpoMinutes(60);
            policy.setTargetRtoMinutes(120);
            CustomerAccount account = new CustomerAccount();
            account.setAccountName("Account " + t);
            account.setStatus("ACTIVE");
            CustomerAccount savedAccount = customerAccountRepository.save(account);
            Contract contract = new Contract();
            contract.setCustomerAccount(savedAccount);
            contract.setStatus("ACTIVE");
            contract.setStartDate(Instant.now().minus(1, ChronoUnit.DAYS));
            contract.setEndDate(Instant.now().plus(365, ChronoUnit.DAYS));

            ids.put("/api/v1/monitoring/sites", Set.of(siteId.toString()));
            ids.put("/api/v1/monitoring/devices", Set.of(deviceId.toString()));
            ids.put("/api/v1/monitoring/alerts", Set.of(alertRepository.save(alert).getId().toString()));
            ids.put("/api/v1/security/events", Set.of(securityEventRepository.save(event).getId().toString()));
            ids.put("/api/v1/backup/repositories", Set.of(backupRepositoryRepository.save(repo).getId().toString()));
            ids.put("/api/v1/tickets", Set.of(ticketRepository.save(ticket).getId().toString()));
            ids.put("/api/v1/sla", Set.of(slaPolicyRepository.save(policy).getId().toString()));
            ids.put("/api/v1/contracts", Set.of(contractRepository.save(contract).getId().toString()));
            return ids;
        });
    }

    // ---------------------------------------------------------------- calls

    private MvcResult call(String token, String url) throws Exception {
        audit.list.clear(); // only count the audit lines of this request
        MvcResult result = mockMvc.perform(get(url).header("Authorization", token)).andReturn();
        assertNull(TenantContext.getCurrentTenant(), "TenantContext must be empty after " + url);
        return result;
    }

    private Set<String> ids(MvcResult result) throws Exception {
        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        JsonNode items = root.isArray() ? root : root.get("content");
        Set<String> ids = new HashSet<>();
        items.forEach(n -> ids.add(n.get("id").asText()));
        return ids;
    }

    private void expectData(String token, String endpoint, String query, String tenant) throws Exception {
        MvcResult r = call(token, endpoint + query);
        assertEquals(200, r.getResponse().getStatus(), endpoint + query + ": " + r.getResponse().getContentAsString());
        assertEquals(idsByTenant.get(tenant).get(endpoint), ids(r), endpoint + query + " must return exactly the data of " + tenant);
    }

    private List<String> auditLines() {
        return audit.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    // ---------------------------------------------------------------- 1. switch reaches the queries

    @Test
    void platformAdminGetsExactlyTheTargetTenantsData() throws Exception {
        for (String endpoint : ENDPOINTS) {
            expectData(admin, endpoint, "?tenantId=" + b, b);
            expectData(admin, endpoint, "?tenantId=" + a, a);
        }
    }

    // ---------------------------------------------------------------- 2. the subscription interceptor sees the target tenant

    @Test
    void platformTechIsCheckedAgainstTheTargetTenantsSubscription() throws Exception {
        expectData(tech, "/api/v1/monitoring/sites", "?tenantId=" + b, b);
        assertEquals(403, call(tech, "/api/v1/monitoring/sites?tenantId=" + c).getResponse().getStatus());
    }

    // ---------------------------------------------------------------- 3. no switch

    @Test
    void missingBlankOrOwnTenantIdDoesNotSwitch() throws Exception {
        for (String query : List.of("", "?tenantId=", "?tenantId=" + s)) {
            expectData(admin, "/api/v1/monitoring/sites", query, s);
            assertTrue(auditLines().isEmpty(), "no audit for '" + query + "'");
        }
        // whitespace only: passed as a real parameter (a "%20" in the URL template would be encoded once more)
        audit.list.clear();
        MvcResult blank = mockMvc.perform(get("/api/v1/monitoring/sites").param("tenantId", "  ").header("Authorization", admin)).andReturn();
        assertNull(TenantContext.getCurrentTenant());
        assertEquals(200, blank.getResponse().getStatus(), blank.getResponse().getContentAsString());
        assertEquals(idsByTenant.get(s).get("/api/v1/monitoring/sites"), ids(blank));
        assertTrue(auditLines().isEmpty());
        assertEquals(200, call(admin, "/api/v1/providers").getResponse().getStatus());
    }

    // ---------------------------------------------------------------- 4. unknown tenant

    @Test
    void unknownTenantIsRefusedForPlatformUsers() throws Exception {
        MvcResult r = call(admin, "/api/v1/monitoring/sites?tenantId=no-such-" + UUID.randomUUID());
        assertEquals(400, r.getResponse().getStatus());
        assertTrue(auditLines().isEmpty());
    }

    // ---------------------------------------------------------------- 5. customers' tenantId is ignored

    @Test
    void customersTenantIdIsIgnored() throws Exception {
        expectData(customerA, "/api/v1/monitoring/sites", "?tenantId=" + b, a);
        assertTrue(auditLines().isEmpty());
        expectData(customerA, "/api/v1/monitoring/sites", "?tenantId=no-such-tenant", a); // no 400: tenants cannot be probed
        assertTrue(auditLines().isEmpty());
        String siteOfB = idsByTenant.get(b).get("/api/v1/monitoring/sites").iterator().next();
        assertEquals(403, call(customerA, "/api/v1/monitoring/sites/" + siteOfB + "?tenantId=" + b).getResponse().getStatus());
    }

    // ---------------------------------------------------------------- 6. nothing leaks into the next request

    @Test
    void aSwitchNeverLeaksIntoTheNextRequestOnTheSameThread() throws Exception {
        assertEquals(400, call(admin, "/api/v1/monitoring/sites?tenantId=no-such-tenant").getResponse().getStatus());
        expectData(admin, "/api/v1/monitoring/sites", "", s);
        expectData(customerA, "/api/v1/monitoring/sites", "", a);

        MvcResult failed = call(admin, "/api/v1/monitoring/sites/" + UUID.randomUUID() + "?tenantId=" + b);
        assertTrue(failed.getResponse().getStatus() >= 400, "unknown id in B must fail");
        expectData(admin, "/api/v1/monitoring/sites", "", s);
        expectData(customerA, "/api/v1/monitoring/sites", "", a);
    }

    // ---------------------------------------------------------------- 7. audit

    @Test
    void auditOnlyForSuccessfulSwitchesToAnotherTenant() throws Exception {
        expectData(admin, "/api/v1/monitoring/sites", "?tenantId=" + b, b);
        List<String> lines = auditLines();
        assertEquals(1, lines.size(), "one audit line for a successful switch: " + lines);
        assertTrue(lines.get(0).contains("[AUDIT] Platform user 'admin@test.com' switched tenant context from '" + s + "' to '" + b + "'"), lines.get(0));

        // a switch whose request fails writes nothing
        String siteOfA = idsByTenant.get(a).get("/api/v1/monitoring/sites").iterator().next();
        assertTrue(call(admin, "/api/v1/monitoring/sites/" + siteOfA + "?tenantId=" + b).getResponse().getStatus() >= 400);
        assertTrue(auditLines().isEmpty(), "no audit when the switched request fails: " + auditLines());
        assertTrue(call(admin, "/api/v1/monitoring/sites/" + UUID.randomUUID() + "?tenantId=" + b).getResponse().getStatus() >= 400);
        assertTrue(auditLines().isEmpty());
    }
}
