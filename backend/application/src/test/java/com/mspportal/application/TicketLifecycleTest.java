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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Ticket test cases, high priority (2026-10-23): status times, assigning, comments, first response, plan, summary. */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TicketLifecycleTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;
    @Autowired PlanRepository planRepository;
    @Autowired TenantSubscriptionRepository subscriptionRepository;
    @Autowired JdbcTemplate jdbc;

    private String tenant;
    private String admin;
    private String customerAdmin;

    @BeforeEach
    void setUp() {
        jdbc.execute("CREATE SEQUENCE IF NOT EXISTS ticket_number_seq START WITH 1000"); // Flyway makes it on PostgreSQL, not on H2
        tenant = subscribedTenant(FeatureKey.TICKETING);
        admin = token("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        customerAdmin = token("customer@test.com", "ROLE_CUSTOMER_ADMIN", tenant);
    }

    private String token(String user, String role, String tenantId) {
        return "Bearer " + jwt.generateToken(user, role, tenantId);
    }

    /** A new tenant with an active plan of these features. */
    private String subscribedTenant(FeatureKey... features) {
        String id = "ticket-test-" + UUID.randomUUID();
        Plan plan = new Plan();
        plan.setName("TICKET_TEST_" + UUID.randomUUID());
        plan.setFeatures(Set.of(features));
        Plan saved = planRepository.saveAndFlush(plan);
        TenantContext.setCurrentTenant(id);
        try {
            TenantSubscription sub = new TenantSubscription();
            sub.setTenantId(id);
            sub.setStatus(SubscriptionStatus.ACTIVE);
            sub.setStartAt(Instant.now().minus(1, ChronoUnit.DAYS));
            sub.setEndAt(Instant.now().plus(365, ChronoUnit.DAYS));
            sub.setPlan(saved);
            subscriptionRepository.saveAndFlush(sub);
        } finally {
            TenantContext.clear();
        }
        return id;
    }

    private String createTicket(String token, String priority) throws Exception {
        String body = mockMvc.perform(post("/api/v1/tickets").header("Authorization", token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Printer down\",\"description\":\"Floor 2\",\"priority\":\"" + priority + "\",\"category\":\"NETWORK\"}"))
                .andExpect(status().is2xxSuccessful())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).get("id").asText();
    }

    private ResultActions setStatus(String token, String ticketId, String newStatus) throws Exception {
        return mockMvc.perform(patch("/api/v1/tickets/" + ticketId + "/status").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"" + newStatus + "\"}"));
    }

    private JsonNode read(String token, String path) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get(path).header("Authorization", token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private JsonNode ticket(String id) throws Exception {
        return read(admin, "/api/v1/tickets/" + id);
    }

    private ResultActions comment(String token, String ticketId, String content, boolean internal) throws Exception {
        return mockMvc.perform(post("/api/v1/tickets/" + ticketId + "/comments").header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"" + content + "\",\"internal\":" + internal + "}"));
    }

    /** C2: resolving and closing a ticket record when they happened. */
    @Test
    void resolvingAndClosingRecordWhen() throws Exception {
        String id = createTicket(admin, "MEDIUM");

        setStatus(admin, id, "RESOLVED").andExpect(status().isOk());
        assertNotNull(ticket(id).get("resolvedAt").textValue());
        setStatus(admin, id, "CLOSED").andExpect(status().isOk());
        assertNotNull(ticket(id).get("closedAt").textValue());
    }

    /** C4: a ticket opened again is not resolved or closed any more, and resolving it again takes the new time. */
    @Test
    void aReopenedTicketIsNoLongerResolvedAndTakesTheNewTime() throws Exception {
        String id = createTicket(admin, "MEDIUM");
        setStatus(admin, id, "RESOLVED").andExpect(status().isOk());
        setStatus(admin, id, "CLOSED").andExpect(status().isOk());
        Instant firstResolved = Instant.parse(ticket(id).get("resolvedAt").asText());

        setStatus(admin, id, "IN_PROGRESS").andExpect(status().isOk()); // the problem came back
        JsonNode reopened = ticket(id);
        assertTrue(reopened.get("resolvedAt").isNull(), "an open ticket has no resolution time: " + reopened.get("resolvedAt"));
        assertTrue(reopened.get("closedAt").isNull(), "nor a closing time: " + reopened.get("closedAt"));

        Thread.sleep(5); // the clock moves between the two resolutions
        setStatus(admin, id, "RESOLVED").andExpect(status().isOk());
        assertTrue(Instant.parse(ticket(id).get("resolvedAt").asText()).isAfter(firstResolved), "the second resolution counts");
    }

    /** D4: only MSP staff assign tickets. */
    @Test
    void onlyMspStaffAssignTickets() throws Exception {
        String id = createTicket(customerAdmin, "MEDIUM");
        String assign = "{\"assigneeId\":\"tech@msp.test\"}";

        mockMvc.perform(patch("/api/v1/tickets/" + id + "/assignee").header("Authorization", customerAdmin)
                .contentType(MediaType.APPLICATION_JSON).content(assign)).andExpect(status().isForbidden());
        assertTrue(ticket(id).get("assigneeId").isNull(), "nobody assigned by the customer");

        mockMvc.perform(patch("/api/v1/tickets/" + id + "/assignee").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(assign)).andExpect(status().isOk());
        assertEquals("tech@msp.test", ticket(id).get("assigneeId").asText());
    }

    /** E2: a customer cannot write an internal note: the flag is dropped and the comment is public. */
    @Test
    void aCustomersInternalFlagIsDropped() throws Exception {
        String id = createTicket(customerAdmin, "MEDIUM");

        comment(customerAdmin, id, "Please hurry", true).andExpect(status().is2xxSuccessful());

        JsonNode comments = read(customerAdmin, "/api/v1/tickets/" + id + "/comments");
        assertEquals(1, comments.size(), "the customer sees it, so it is public");
        assertFalse(comments.get(0).get("internal").asBoolean());
    }

    /** E3: the first public reply of the MSP is the first response, once; customer comments and internal notes are not. */
    @Test
    void theFirstPublicMspReplyIsTheFirstResponseOnce() throws Exception {
        String id = createTicket(customerAdmin, "MEDIUM");

        comment(customerAdmin, id, "Any news?", false).andExpect(status().is2xxSuccessful());
        comment(admin, id, "Checking the logs", true).andExpect(status().is2xxSuccessful());
        assertTrue(ticket(id).get("firstResponseAt").isNull(), "no answer to the customer yet");

        comment(admin, id, "We are on it", false).andExpect(status().is2xxSuccessful());
        String first = ticket(id).get("firstResponseAt").asText();
        assertNotNull(first);
        Thread.sleep(5);
        comment(admin, id, "Fixed", false).andExpect(status().is2xxSuccessful());
        assertEquals(first, ticket(id).get("firstResponseAt").asText(), "the first response stays the first");
    }

    /** F1: without ticketing in the plan, tickets are closed to the customer. */
    @Test
    void aPlanWithoutTicketingGetsNoTickets() throws Exception {
        String monitoringOnly = token("customer@other.test", "ROLE_CUSTOMER_ADMIN", subscribedTenant(FeatureKey.MONITORING_BASIC));

        mockMvc.perform(get("/api/v1/tickets").header("Authorization", monitoringOnly)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/tickets").header("Authorization", monitoringOnly).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"x\",\"description\":\"x\",\"priority\":\"LOW\",\"category\":\"NETWORK\"}")).andExpect(status().isForbidden());
    }

    /** J1: the ticket summary counts this tenant's tickets by status. */
    @Test
    void theSummaryCountsThisTenantsTicketsByStatus() throws Exception {
        createTicket(admin, "LOW");
        createTicket(admin, "LOW");
        setStatus(admin, createTicket(admin, "LOW"), "IN_PROGRESS").andExpect(status().isOk());
        setStatus(admin, createTicket(admin, "LOW"), "PENDING_CUSTOMER").andExpect(status().isOk());
        setStatus(admin, createTicket(admin, "LOW"), "RESOLVED").andExpect(status().isOk());
        createTicket(token("admin@test.com", "ROLE_PLATFORM_ADMIN", subscribedTenant(FeatureKey.TICKETING)), "LOW"); // another tenant's

        JsonNode summary = read(admin, "/api/v1/tickets/summary");
        assertEquals(2, summary.get("openTickets").asInt());
        assertEquals(1, summary.get("inProgressTickets").asInt());
        assertEquals(1, summary.get("pendingCustomerTickets").asInt());
        assertEquals(1, summary.get("resolvedTickets").asInt());
    }

    /** J1: "Critical Priority" on the dashboard is critical work still to do, not every critical ticket ever. */
    @Test
    void theCriticalCountIsTheUnresolvedCriticalTickets() throws Exception {
        createTicket(admin, "CRITICAL");
        setStatus(admin, createTicket(admin, "CRITICAL"), "CLOSED").andExpect(status().isOk());

        assertEquals(1, read(admin, "/api/v1/tickets/summary").get("criticalTickets").asInt());
    }

    // Customers and tickets (A6, D6)

    private ResultActions edit(String token, String path, String json) throws Exception {
        return mockMvc.perform(patch(path).header("Authorization", token).contentType(MediaType.APPLICATION_JSON).content(json));
    }

    /** D6: after raising a ticket, a customer may still change its words; triage (priority, category, routing) is the MSP's. */
    @Test
    void aCustomerEditsTheWordsButNotTheTriage() throws Exception {
        String id = createTicket(customerAdmin, "MEDIUM");

        for (String json : java.util.List.of("{\"priority\":\"CRITICAL\"}", "{\"category\":\"SERVER\"}", "{\"assignmentGroup\":\"Network\"}")) {
            edit(customerAdmin, "/api/v1/tickets/" + id, json).andExpect(status().isForbidden());
        }
        edit(customerAdmin, "/api/v1/tickets/" + id + "/priority", "{\"priority\":\"CRITICAL\"}").andExpect(status().isForbidden());
        assertEquals("MEDIUM", ticket(id).get("priority").asText(), "no self-escalation");

        edit(customerAdmin, "/api/v1/tickets/" + id, "{\"title\":\"Printer on floor 2 is down\"}").andExpect(status().isOk());
        edit(admin, "/api/v1/tickets/" + id, "{\"priority\":\"HIGH\"}").andExpect(status().isOk());
        assertEquals("HIGH", ticket(id).get("priority").asText());
    }

    /**
     * A6, D6: a customer user raises tickets; customers confirm (close) or reopen a resolved ticket and withdraw one still
     * open, while the steps in between, and saying it is fixed, are the MSP's.
     */
    @Test
    void aCustomerMovesATicketOnlyAtItsEnds() throws Exception {
        String customerUser = token("user@test.com", "ROLE_CUSTOMER_USER", tenant);
        String id = createTicket(customerUser, "MEDIUM");

        setStatus(customerUser, id, "IN_PROGRESS").andExpect(status().isForbidden());
        setStatus(customerUser, id, "RESOLVED").andExpect(status().isForbidden());
        setStatus(admin, id, "RESOLVED").andExpect(status().isOk());
        setStatus(customerUser, id, "OPEN").andExpect(status().isOk()); // not fixed after all
        setStatus(admin, id, "RESOLVED").andExpect(status().isOk());
        setStatus(customerAdmin, id, "CLOSED").andExpect(status().isOk()); // fixed, confirmed
        setStatus(customerAdmin, id, "OPEN").andExpect(status().isForbidden()); // closed stays closed for a customer
        assertEquals("CLOSED", ticket(id).get("status").asText());

        String withdrawn = createTicket(customerAdmin, "LOW");
        setStatus(customerAdmin, withdrawn, "CANCELLED").andExpect(status().isOk());
    }
}
