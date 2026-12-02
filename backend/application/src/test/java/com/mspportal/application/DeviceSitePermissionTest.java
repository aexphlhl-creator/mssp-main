package com.mspportal.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.subscription.entity.Plan;
import com.mspportal.subscription.entity.TenantSubscription;
import com.mspportal.subscription.enums.FeatureKey;
import com.mspportal.subscription.enums.SubscriptionStatus;
import com.mspportal.subscription.repository.PlanRepository;
import com.mspportal.subscription.repository.TenantSubscriptionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Only the MSP (platform roles) creates, edits or deletes devices and sites; customers only read them.
 * The customer's tenant has an active plan with MONITORING_BASIC, so a 403 here can only come from the role check.
 */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DeviceSitePermissionTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;
    @Autowired PlanRepository planRepository;
    @Autowired TenantSubscriptionRepository subscriptionRepository;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private String tenant;
    private String admin;
    private String customer;

    @BeforeEach
    void setUp() {
        tenant = subscribedTenant(FeatureKey.MONITORING_BASIC);
        admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        customer = "Bearer " + jwt.generateToken("customer@test.com", "ROLE_CUSTOMER_ADMIN", tenant);
    }

    /** A new tenant with an active plan of these features. */
    private String subscribedTenant(FeatureKey... features) {
        String id = "perm-test-" + UUID.randomUUID();
        Plan plan = new Plan();
        plan.setName("PERM_TEST_" + UUID.randomUUID());
        plan.setFeatures(Set.of(features));
        Plan savedPlan = planRepository.saveAndFlush(plan);
        TenantContext.setCurrentTenant(id);
        try {
            TenantSubscription sub = new TenantSubscription();
            sub.setTenantId(id);
            sub.setStatus(SubscriptionStatus.ACTIVE);
            sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
            sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
            sub.setPlan(savedPlan);
            subscriptionRepository.saveAndFlush(sub);
        } finally {
            TenantContext.clear();
        }
        return id;
    }

    private String createSite(String token, int expected) throws Exception {
        String body = mockMvc.perform(post("/api/v1/monitoring/sites").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Lab\",\"status\":\"ACTIVE\"}"))
                .andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString();
        return expected == 201 ? objectMapper.readTree(body).get("id").asText() : null;
    }

    private String createDevice(String token, String siteId, int expected) throws Exception {
        String body = mockMvc.perform(post("/api/v1/monitoring/devices").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"siteId\":\"" + siteId + "\",\"hostname\":\"web-01\",\"deviceType\":\"SERVER\",\"status\":\"UNKNOWN\"}"))
                .andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString();
        return expected == 201 ? objectMapper.readTree(body).get("id").asText() : null;
    }

    @Test
    void customersReadButCannotWriteDevicesOrSites() throws Exception {
        String siteId = createSite(admin, 201);
        String deviceId = createDevice(admin, siteId, 201);

        // reads stay open to the customer
        mockMvc.perform(get("/api/v1/monitoring/sites/" + siteId).header("Authorization", customer)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceId).header("Authorization", customer)).andExpect(status().isOk());

        // every write is refused
        createSite(customer, 403);
        createDevice(customer, siteId, 403);
        mockMvc.perform(patch("/api/v1/monitoring/sites/" + siteId).header("Authorization", customer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Renamed\"}")).andExpect(status().isForbidden());
        mockMvc.perform(patch("/api/v1/monitoring/devices/" + deviceId).header("Authorization", customer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"Renamed\"}")).andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/monitoring/devices/" + deviceId).header("Authorization", customer)).andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/monitoring/sites/" + siteId).header("Authorization", customer)).andExpect(status().isForbidden());

        // the MSP still can
        mockMvc.perform(patch("/api/v1/monitoring/devices/" + deviceId).header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"Web 01\"}")).andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/monitoring/devices/" + deviceId).header("Authorization", admin)).andExpect(status().isNoContent());
        mockMvc.perform(delete("/api/v1/monitoring/sites/" + siteId).header("Authorization", admin)).andExpect(status().isNoContent());
    }

    private JsonNode patchDevice(String deviceId, String body, int expected) throws Exception {
        String response = mockMvc.perform(patch("/api/v1/monitoring/devices/" + deviceId).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString();
        return expected == 200 ? objectMapper.readTree(response) : null;
    }

    private String siteOf(String deviceId) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceId).header("Authorization", admin))
                .andReturn().getResponse().getContentAsString()).path("siteId").asText(null);
    }

    @Test
    void theMspMovesADeviceToAnotherSiteOrToNoSite() throws Exception {
        String first = createSite(admin, 201);
        String second = createSite(admin, 201);
        String deviceId = createDevice(admin, first, 201);
        String otherTenant = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", "perm-other-" + UUID.randomUUID());
        String otherTenantsSite = createSite(otherTenant, 201);

        assertEquals(second, patchDevice(deviceId, "{\"siteId\":\"" + second + "\"}", 200).path("siteId").asText());
        assertEquals(second, patchDevice(deviceId, "{\"displayName\":\"Web 01\"}", 200).path("siteId").asText(), "no siteId: the site stays");
        patchDevice(deviceId, "{\"siteId\":\"" + otherTenantsSite + "\"}", 403); // another tenant's object: 403, as on every read by id
        assertEquals(second, siteOf(deviceId), "another tenant's site is refused and changes nothing");
        assertTrue(patchDevice(deviceId, "{\"siteId\":null}", 200).path("siteId").isNull(), "null: no site");
        assertEquals(null, siteOf(deviceId));
    }

    /** G7: the customer's plan has monitoring but not alerts: neither the alert list nor its counts are open to it. */
    @Test
    void aPlanWithoutAlertsGetsNoAlertsNorTheirCounts() throws Exception {
        mockMvc.perform(get("/api/v1/monitoring/alerts").header("Authorization", customer)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/monitoring/alerts/counts").header("Authorization", customer)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/monitoring/devices").header("Authorization", customer)).andExpect(status().isOk()); // the plan's own feature
    }

    // Site test cases, high priority (2026-10-23)

    private JsonNode site(String token, String siteId) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/api/v1/monitoring/sites/" + siteId).header("Authorization", token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    /** A3: a site created without a status is ACTIVE, not an error. */
    @Test
    void aSiteCreatedWithoutAStatusIsActive() throws Exception {
        String body = mockMvc.perform(post("/api/v1/monitoring/sites").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"No status given\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        assertEquals("ACTIVE", objectMapper.readTree(body).path("status").asText());
    }

    /** A5: a site cannot be renamed to nothing; creating it already requires a name. */
    @Test
    void aSiteCannotBeRenamedToNothing() throws Exception {
        String siteId = createSite(admin, 201);

        mockMvc.perform(patch("/api/v1/monitoring/sites/" + siteId).header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("Invalid value for 'name'"));

        assertEquals("Lab", site(admin, siteId).path("name").asText());
    }

    /** B5: an MSP admin working in another tenant cannot delete this tenant's site. */
    @Test
    void anotherTenantsSiteCannotBeDeleted() throws Exception {
        String siteId = createSite(admin, 201);
        String elsewhere = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", "perm-other-" + UUID.randomUUID());

        mockMvc.perform(delete("/api/v1/monitoring/sites/" + siteId).header("Authorization", elsewhere))
                .andExpect(status().is4xxClientError());

        site(admin, siteId); // still there
    }

    /** C2: a platform tech, MSP staff too, creates, edits and deletes sites. */
    @Test
    void aPlatformTechManagesSites() throws Exception {
        String tech = "Bearer " + jwt.generateToken("tech@test.com", "ROLE_PLATFORM_TECH", tenant);
        String siteId = createSite(tech, 201);

        mockMvc.perform(patch("/api/v1/monitoring/sites/" + siteId).header("Authorization", tech)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Renamed\"}")).andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/monitoring/sites/" + siteId).header("Authorization", tech)).andExpect(status().isNoContent());
    }

    /** C3: without monitoring in the plan, the sites are closed to the customer. */
    @Test
    void aPlanWithoutMonitoringGetsNoSites() throws Exception {
        String ticketsOnly = "Bearer " + jwt.generateToken("customer@test.com", "ROLE_CUSTOMER_ADMIN", subscribedTenant(FeatureKey.TICKETING));

        mockMvc.perform(get("/api/v1/monitoring/sites").header("Authorization", ticketsOnly)).andExpect(status().isForbidden());
    }

    /** Devices B6: a device that does not exist is a 404, not an error. */
    @Test
    void aDeviceThatDoesNotExistIsNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/monitoring/devices/" + UUID.randomUUID()).header("Authorization", admin)).andExpect(status().isNotFound());
    }

    /** Devices C5: MSP technicians move a device to another site, as admins do. */
    @Test
    void aPlatformTechMovesADevice() throws Exception {
        String tech = "Bearer " + jwt.generateToken("tech@test.com", "ROLE_PLATFORM_TECH", tenant);
        String second = createSite(admin, 201);
        String deviceId = createDevice(admin, createSite(admin, 201), 201);

        mockMvc.perform(patch("/api/v1/monitoring/devices/" + deviceId).header("Authorization", tech)
                .contentType(MediaType.APPLICATION_JSON).content("{\"siteId\":\"" + second + "\"}")).andExpect(status().isOk());

        assertEquals(second, siteOf(deviceId));
    }

    /** Devices C6: a device cannot be renamed to nothing, as a site cannot (A5). */
    @Test
    void aDeviceCannotBeRenamedToNothing() throws Exception {
        String deviceId = createDevice(admin, createSite(admin, 201), 201);

        for (String blank : List.of("", "   ")) {
            patchDevice(deviceId, "{\"hostname\":\"" + blank + "\"}", 400);
        }

        assertEquals("web-01", objectMapper.readTree(mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceId).header("Authorization", admin))
                .andReturn().getResponse().getContentAsString()).path("hostname").asText());
    }

    /** Devices F3: a chart start that is not a time is a 400 that says which value, not a 500. */
    @Test
    void aMetricStartThatIsNotATimeIsABadRequest() throws Exception {
        String deviceId = createDevice(admin, createSite(admin, 201), 201);

        String answer = mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceId + "/metrics?since=yesterday").header("Authorization", admin))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();

        assertTrue(answer.contains("since"), answer);
    }

    /** Devices G1: without monitoring in the plan, no device or metric API is open, neither to the customer nor to MSP staff. */
    @Test
    void aPlanWithoutMonitoringGetsNoDevices() throws Exception {
        String ticketsOnly = subscribedTenant(FeatureKey.TICKETING);
        String platformAdmin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", ticketsOnly); // no plan binds it
        String siteId = createSite(platformAdmin, 201);
        String device = "/api/v1/monitoring/devices/" + createDevice(platformAdmin, siteId, 201);
        String customerOfIt = "Bearer " + jwt.generateToken("customer@test.com", "ROLE_CUSTOMER_ADMIN", ticketsOnly);
        String techInIt = "Bearer " + jwt.generateToken("tech@test.com", "ROLE_PLATFORM_TECH", ticketsOnly);

        for (String path : List.of("/api/v1/monitoring/devices", device, device + "/detail", device + "/metrics", device + "/metrics/latest")) {
            mockMvc.perform(get(path).header("Authorization", customerOfIt)).andExpect(status().isForbidden());
        }
        createDevice(techInIt, siteId, 403);
        mockMvc.perform(patch(device).header("Authorization", techInIt).contentType(MediaType.APPLICATION_JSON)
                .content("{\"siteId\":null}")).andExpect(status().isForbidden());
        mockMvc.perform(delete(device).header("Authorization", techInIt)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/monitoring/devices/import").header("Authorization", techInIt).contentType(MediaType.APPLICATION_JSON)
                .content("{\"providerConnectionId\":\"" + UUID.randomUUID() + "\",\"resources\":[]}")).andExpect(status().isForbidden());
    }

    /**
     * E5: the site page counts the site's unresolved tickets: open, in progress or pending, not resolved ones, and only
     * this tenant's (the count is plain SQL, which no tenant filter guards).
     */
    @Test
    void aSiteCountsItsUnresolvedTickets() throws Exception {
        jdbc.execute("CREATE SEQUENCE IF NOT EXISTS ticket_number_seq START WITH 1000"); // Flyway makes it on PostgreSQL, not on H2
        String siteId = createSite(admin, 201);
        List<String> tickets = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String body = mockMvc.perform(post("/api/v1/tickets").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"title\":\"Printer down\",\"description\":\"Floor 2\",\"priority\":\"MEDIUM\",\"category\":\"NETWORK\",\"siteId\":\"" + siteId + "\"}"))
                    .andExpect(status().is2xxSuccessful())
                    .andReturn().getResponse().getContentAsString();
            tickets.add(objectMapper.readTree(body).path("id").asText());
        }
        jdbc.update("UPDATE tickets SET status = 'IN_PROGRESS' WHERE id = ?", UUID.fromString(tickets.get(1)));
        jdbc.update("UPDATE tickets SET status = 'RESOLVED' WHERE id = ?", UUID.fromString(tickets.get(2)));
        jdbc.update("UPDATE tickets SET tenant_id = 'perm-other' WHERE id = ?", UUID.fromString(tickets.get(3)));

        assertEquals(2, site(admin, siteId).path("unresolvedTicketCount").asInt(), "the open one and the one in progress");
    }

    // Site test cases, medium priority (2026-10-23)

    private String createDeviceWithStatus(String siteId, String status) throws Exception {
        String body = mockMvc.perform(post("/api/v1/monitoring/devices").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"siteId\":\"" + siteId + "\",\"hostname\":\"pc-" + status + "\",\"deviceType\":\"SERVER\",\"status\":\"" + status + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).get("id").asText();
    }

    /** A2: a site needs a name; nothing is created without one, and the answer is the one renaming to nothing gives. */
    @Test
    void aSiteWithoutANameIsRefused() throws Exception {
        long before = objectMapper.readTree(mockMvc.perform(get("/api/v1/monitoring/sites").header("Authorization", admin))
                .andReturn().getResponse().getContentAsString()).size();

        for (String body : List.of("{\"status\":\"ACTIVE\"}", "{\"name\":\"   \",\"status\":\"ACTIVE\"}")) {
            mockMvc.perform(post("/api/v1/monitoring/sites").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("Invalid value for 'name'"));
        }

        assertEquals(before, objectMapper.readTree(mockMvc.perform(get("/api/v1/monitoring/sites").header("Authorization", admin))
                .andReturn().getResponse().getContentAsString()).size());
    }

    /** A4: editing one field of a site leaves the others as they were. */
    @Test
    void editingOneFieldKeepsTheOthers() throws Exception {
        String body = mockMvc.perform(post("/api/v1/monitoring/sites").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"HQ\",\"identifier\":\"HQ-01\",\"city\":\"Hue\",\"timezone\":\"Asia/Ho_Chi_Minh\",\"status\":\"ACTIVE\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String siteId = objectMapper.readTree(body).get("id").asText();

        mockMvc.perform(patch("/api/v1/monitoring/sites/" + siteId).header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"city\":\"Hanoi\"}")).andExpect(status().isOk());

        JsonNode site = site(admin, siteId);
        assertEquals("Hanoi", site.path("city").asText());
        assertEquals("HQ", site.path("name").asText());
        assertEquals("HQ-01", site.path("identifier").asText());
        assertEquals("Asia/Ho_Chi_Minh", site.path("timezone").asText());
        assertEquals("ACTIVE", site.path("status").asText());
    }

    /** A6: the site list filters by status, whatever its case. */
    @Test
    void theSiteListFiltersByStatus() throws Exception {
        String active = createSite(admin, 201);
        String body = mockMvc.perform(post("/api/v1/monitoring/sites").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Closed branch\",\"status\":\"INACTIVE\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String inactive = objectMapper.readTree(body).get("id").asText();

        JsonNode list = objectMapper.readTree(mockMvc.perform(get("/api/v1/monitoring/sites?status=inactive").header("Authorization", admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());

        List<String> ids = new java.util.ArrayList<>();
        list.forEach(s -> ids.add(s.get("id").asText()));
        assertTrue(ids.contains(inactive));
        assertTrue(!ids.contains(active), "an active site is not in the inactive list");
    }

    /** C5: another tenant can neither read nor edit a site by its id. */
    @Test
    void anotherTenantNeitherReadsNorEditsASite() throws Exception {
        String siteId = createSite(admin, 201);
        String theirs = "Bearer " + jwt.generateToken("customer@other.com", "ROLE_CUSTOMER_ADMIN", subscribedTenant(FeatureKey.MONITORING_BASIC));
        String theirMsp = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", "perm-other-" + UUID.randomUUID());

        String read = mockMvc.perform(get("/api/v1/monitoring/sites/" + siteId).header("Authorization", theirs))
                .andExpect(status().is4xxClientError()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(patch("/api/v1/monitoring/sites/" + siteId).header("Authorization", theirMsp)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Taken\"}")).andExpect(status().is4xxClientError());

        assertTrue(!read.contains("Lab"), "nothing of the site in the answer: " + read);
        assertEquals("Lab", site(admin, siteId).path("name").asText());
    }

    /** D4: the device list of a site holds that site's devices only. */
    @Test
    void theDeviceListOfASiteHoldsItsDevicesOnly() throws Exception {
        String here = createSite(admin, 201);
        String there = createSite(admin, 201);
        String mine = createDeviceWithStatus(here, "ONLINE");
        createDeviceWithStatus(there, "ONLINE");

        JsonNode list = objectMapper.readTree(mockMvc.perform(get("/api/v1/monitoring/devices?siteId=" + here).header("Authorization", admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());

        assertEquals(1, list.size());
        assertEquals(mine, list.get(0).get("id").asText());
    }

    /** D5: a site counts its devices and, of them, the online ones. */
    @Test
    void aSiteCountsItsDevicesAndTheOnlineOnes() throws Exception {
        String siteId = createSite(admin, 201);
        createDeviceWithStatus(siteId, "ONLINE");
        createDeviceWithStatus(siteId, "OFFLINE");
        createDeviceWithStatus(siteId, "UNKNOWN");

        JsonNode site = site(admin, siteId);
        assertEquals(3, site.path("deviceCount").asInt());
        assertEquals(1, site.path("onlineDeviceCount").asInt());
    }

    /** E3: a site without devices shows zeros, not errors. */
    @Test
    void anEmptySiteCountsNothing() throws Exception {
        JsonNode site = site(admin, createSite(admin, 201));

        for (String field : List.of("deviceCount", "onlineDeviceCount", "activeAlertCount", "criticalAlertCount", "warningAlertCount",
                "unresolvedTicketCount")) {
            assertEquals(0, site.path(field).asInt(), field);
        }
    }

    // Sites A7, B6 (2026-10-23)

    private org.springframework.test.web.servlet.ResultActions postSite(String token, String json) throws Exception {
        return mockMvc.perform(post("/api/v1/monitoring/sites").header("Authorization", token).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private String idOf(org.springframework.test.web.servlet.ResultActions created) throws Exception {
        return objectMapper.readTree(created.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asText();
    }

    /** A7: a site code is unique within a tenant, whatever its case; another tenant may use it too. */
    @Test
    void aSiteCodeIsUniqueWithinATenant() throws Exception {
        String hq = idOf(postSite(admin, "{\"name\":\"Head office\",\"identifier\":\"HQ-01\"}"));

        String refused = postSite(admin, "{\"name\":\"Copy\",\"identifier\":\"hq-01\"}")
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertTrue(refused.contains("HQ-01") && refused.contains("Head office"), refused);

        String branch = idOf(postSite(admin, "{\"name\":\"Branch\",\"identifier\":\"BR-02\"}"));
        mockMvc.perform(patch("/api/v1/monitoring/sites/" + branch).header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"identifier\":\"HQ-01\"}")).andExpect(status().isConflict());
        mockMvc.perform(patch("/api/v1/monitoring/sites/" + hq).header("Authorization", admin) // its own code is no clash
                .contentType(MediaType.APPLICATION_JSON).content("{\"identifier\":\"HQ-01\",\"city\":\"Hue\"}")).andExpect(status().isOk());

        String otherTenant = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", "perm-other-" + UUID.randomUUID());
        postSite(otherTenant, "{\"name\":\"Their head office\",\"identifier\":\"HQ-01\"}").andExpect(status().isCreated());
    }

    /** A7: sites without a code never clash, and an empty code is kept as none. */
    @Test
    void emptySiteCodesNeitherClashNorAreKept() throws Exception {
        String first = idOf(postSite(admin, "{\"name\":\"One\",\"identifier\":\"\"}"));
        idOf(postSite(admin, "{\"name\":\"Two\",\"identifier\":\"   \"}"));

        assertTrue(site(admin, first).path("identifier").isNull(), "no code, not an empty one");
    }

    /** B6: a site with unresolved tickets cannot be deleted; once they are done, it can, and the tickets stay. */
    @Test
    void aSiteWithUnresolvedTicketsCannotBeDeleted() throws Exception {
        jdbc.execute("CREATE SEQUENCE IF NOT EXISTS ticket_number_seq START WITH 1000"); // Flyway makes it on PostgreSQL, not on H2
        String siteId = createSite(admin, 201);
        String ticket = objectMapper.readTree(mockMvc.perform(post("/api/v1/tickets").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Printer down\",\"description\":\"Floor 2\",\"priority\":\"MEDIUM\",\"category\":\"NETWORK\",\"siteId\":\"" + siteId + "\"}"))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString()).get("id").asText();

        String refused = mockMvc.perform(delete("/api/v1/monitoring/sites/" + siteId).header("Authorization", admin))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertTrue(refused.contains("1 unresolved ticket"), refused);
        site(admin, siteId); // still there

        jdbc.update("UPDATE tickets SET status = 'CLOSED' WHERE id = ?", UUID.fromString(ticket));
        mockMvc.perform(delete("/api/v1/monitoring/sites/" + siteId).header("Authorization", admin)).andExpect(status().isNoContent());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM tickets WHERE id = ?", Integer.class, UUID.fromString(ticket)), "the ticket stays");
    }

    /** Devices D5: as a site (B6), a device with unresolved tickets cannot be deleted; once they are done it can, and they stay. */
    @Test
    void aDeviceWithUnresolvedTicketsCannotBeDeleted() throws Exception {
        jdbc.execute("CREATE SEQUENCE IF NOT EXISTS ticket_number_seq START WITH 1000"); // Flyway makes it on PostgreSQL, not on H2
        String deviceId = createDevice(admin, createSite(admin, 201), 201);
        String ticket = objectMapper.readTree(mockMvc.perform(post("/api/v1/tickets").header("Authorization", admin).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Disk full\",\"description\":\"C: is full\",\"priority\":\"HIGH\",\"category\":\"HARDWARE\",\"deviceId\":\"" + deviceId + "\"}"))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString()).get("id").asText();

        String refused = mockMvc.perform(delete("/api/v1/monitoring/devices/" + deviceId).header("Authorization", admin))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertTrue(refused.contains("1 unresolved ticket"), refused);
        mockMvc.perform(get("/api/v1/monitoring/devices/" + deviceId).header("Authorization", admin)).andExpect(status().isOk()); // still there

        jdbc.update("UPDATE tickets SET status = 'RESOLVED' WHERE id = ?", UUID.fromString(ticket));
        mockMvc.perform(delete("/api/v1/monitoring/devices/" + deviceId).header("Authorization", admin)).andExpect(status().isNoContent());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM tickets WHERE id = ?", Integer.class, UUID.fromString(ticket)), "the ticket stays");
    }
}
