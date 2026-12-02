package com.mspportal.application;

import com.mspportal.auth.security.JwtTokenProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Tenant isolation of the monitoring read API on real PostgreSQL: a customer of one tenant cannot read another tenant's
 * objects, also not by adding ?tenantId= (only platform roles switch tenant), and the owner can read the same objects.
 * Both tenants get the same plan, so a refusal comes from the tenant check, not from a missing feature.
 */
@SpringBootTest(classes = MSPApplication.class, properties = {
        "spring.datasource.url=${MSP_PG_TEST_URL}",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.datasource.username=${DB_USER:postgres}",
        "spring.datasource.password=${DB_PASS:}",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class TenantIsolationPostgresTest {

    static final String GOLD = "PG_TEST_ISO_GOLD";
    static final String BRONZE = "PG_TEST_ISO_BRONZE";
    static final List<String> SPOOF = List.of("", "?tenantId=" + GOLD);

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    JwtTokenProvider jwt;

    final UUID connection = UUID.randomUUID();
    final UUID site = UUID.randomUUID();
    final UUID device = UUID.randomUUID();
    final UUID bronzeDevice = UUID.randomUUID();
    final String rawObject = "iso-" + UUID.randomUUID();
    UUID alert;
    String goldToken;
    String bronzeToken;

    /** Everything of Gold that may show up in a response; none of it may reach Bronze. */
    List<String> goldMarkers() {
        return List.of(connection.toString(), site.toString(), device.toString(), alert.toString(), rawObject,
                "iso-gold-conn", "iso-gold-site", "iso-gold-host", "iso-gold-alert", GOLD);
    }

    @BeforeEach
    void createTwoTenants() {
        for (String tenant : List.of(GOLD, BRONZE)) {
            jdbc.update("INSERT INTO tenants (name, tenant_identifier) VALUES (?, ?)", tenant, tenant);
            jdbc.update("INSERT INTO tenant_subscriptions (tenant_id, plan_id, status, start_at) SELECT ?, id, 'ACTIVE', now() - interval '1 day' FROM plans WHERE name = 'Gold'", // started: the DB clock may run ahead of the JVM's
                    tenant);
        }
        jdbc.update("INSERT INTO provider_connections (id, tenant_id, provider_type, provider_name, display_name, status) "
                + "VALUES (?, ?, 'MONITORING', 'ZABBIX', 'iso-gold-conn', 'CONNECTED')", connection, GOLD);
        jdbc.update("INSERT INTO sites (id, tenant_id, name, status) VALUES (?, ?, 'iso-gold-site', 'ACTIVE')", site, GOLD);
        jdbc.update("INSERT INTO devices (id, tenant_id, site_id, hostname, device_type, status) VALUES (?, ?, ?, 'iso-gold-host', 'SERVER', 'ONLINE')",
                device, GOLD, site);
        jdbc.update("INSERT INTO devices (id, tenant_id, hostname, device_type, status) VALUES (?, ?, 'iso-bronze-host', 'SERVER', 'ONLINE')",
                bronzeDevice, BRONZE);
        jdbc.update("INSERT INTO provider_resource_mappings (tenant_id, provider_connection_id, resource_type, external_resource_id, internal_resource_id) "
                + "VALUES (?, ?, 'DEVICE', 'iso-host', ?)", GOLD, connection, device);
        alert = jdbc.queryForObject("INSERT INTO alerts (tenant_id, device_id, type, severity, title, status, provider_connection_id) "
                + "VALUES (?, ?, 'DEVICE_OFFLINE', 'CRITICAL', 'iso-gold-alert', 'OPEN', ?) RETURNING id", UUID.class, GOLD, device, connection);
        jdbc.update("INSERT INTO device_metrics (tenant_id, device_id, collected_at, minute_bucket, cpu_usage) "
                + "VALUES (?, ?, now(), date_trunc('minute', now()), 42)", GOLD, device);
        jdbc.update("INSERT INTO provider_raw_data (id, tenant_id, provider_connection_id, provider_type, provider_name, resource_type, "
                + "provider_object_id, collected_at, payload) VALUES (?, ?, ?, 'MONITORING', 'ZABBIX', 'DEVICE', ?, now(), '{\"host\":\"iso-gold-host\"}')",
                UUID.randomUUID(), GOLD, connection, rawObject);
        goldToken = jwt.generateToken("gold@iso.test", "ROLE_CUSTOMER_ADMIN", GOLD);
        bronzeToken = jwt.generateToken("bronze@iso.test", "ROLE_CUSTOMER_ADMIN", BRONZE);
    }

    @AfterEach
    void dropTwoTenants() {
        Object[] tenants = {GOLD, BRONZE};
        jdbc.update("DELETE FROM provider_connections WHERE tenant_id IN (?, ?)", tenants); // mappings, runs, raw data cascade
        jdbc.update("DELETE FROM devices WHERE tenant_id IN (?, ?)", tenants);              // alerts, snapshots cascade
        jdbc.update("DELETE FROM sites WHERE tenant_id IN (?, ?)", tenants);
        jdbc.update("DELETE FROM tenant_subscriptions WHERE tenant_id IN (?, ?)", tenants);
        jdbc.update("DELETE FROM tenants WHERE tenant_identifier IN (?, ?)", tenants);
    }

    /** The reads of one Gold object each, all open to a customer of the owning tenant. */
    List<String> goldObjects() {
        return List.of("/api/v1/monitoring/devices/" + device, "/api/v1/monitoring/devices/" + device + "/detail",
                "/api/v1/monitoring/devices/" + device + "/metrics", "/api/v1/monitoring/devices/" + device + "/metrics/latest",
                "/api/v1/monitoring/sites/" + site, "/api/v1/monitoring/alerts/" + alert, "/api/v1/providers/" + connection,
                "/api/integration/data-lineage/object/" + rawObject);
    }

    MvcResult call(String path, String token) throws Exception {
        return mvc.perform(get(path).header("Authorization", "Bearer " + token)).andReturn();
    }

    @Test
    void goldReadsEachOfItsObjects() throws Exception {
        for (String path : goldObjects()) {
            assertEquals(200, call(path, goldToken).getResponse().getStatus(), path);
        }
    }

    @Test
    void bronzeCannotReadAnyGoldObjectEvenWhenItNamesGoldsTenant() throws Exception {
        List<String> paths = new java.util.ArrayList<>(goldObjects());
        // its own owner checks; covered here only from the refusing side
        paths.add("/api/v1/monitoring/devices/" + device + "/provider-data?capability=DEVICE_METRICS");
        for (String path : paths) {
            for (String spoof : SPOOF) {
                String url = path + (path.contains("?") ? spoof.replace('?', '&') : spoof);
                MvcResult r = call(url, bronzeToken);
                int status = r.getResponse().getStatus();
                assertTrue(status >= 400 && status < 500, url + " answered " + status);
                assertNoGold(url, body(r));
            }
        }
    }

    @Test
    void bronzeListsShowOnlyBronzeEvenWhenItNamesGoldsTenant() throws Exception {
        for (String spoof : SPOOF) {
            for (String list : List.of("/api/v1/monitoring/devices", "/api/v1/monitoring/sites", "/api/v1/monitoring/alerts",
                    "/api/v1/monitoring/summary", "/api/v1/providers")) {
                MvcResult r = call(list + spoof, bronzeToken);
                assertEquals(200, r.getResponse().getStatus(), list + spoof);
                assertNoGold(list + spoof, body(r));
            }
            assertTrue(body(call("/api/v1/monitoring/devices" + spoof, bronzeToken)).contains("iso-bronze-host"), "Bronze sees its own device");
            MvcResult goldDeviceAlerts = call("/api/v1/monitoring/alerts?deviceId=" + device + spoof.replace('?', '&'), bronzeToken);
            assertEquals("[]", body(goldDeviceAlerts), "a Gold device id gives Bronze nothing");
        }
        assertTrue(body(call("/api/v1/monitoring/devices", goldToken)).contains("iso-gold-host"), "Gold sees its own device");
        assertTrue(body(call("/api/v1/monitoring/alerts?deviceId=" + device, goldToken)).contains("iso-gold-alert"), "Gold sees its device's alert");
    }

    /** The contract of the mapping lookup: another tenant's resource has no mappings, so the list is empty. */
    @Test
    void theMappingsOfAGoldDeviceAreAnEmptyListForBronze() throws Exception {
        for (String spoof : SPOOF) {
            MvcResult r = call("/api/v1/integration/mappings/resource/DEVICE/" + device + spoof, bronzeToken);
            assertEquals(200, r.getResponse().getStatus());
            assertEquals("[]", body(r));
        }
        assertTrue(body(call("/api/v1/integration/mappings/resource/DEVICE/" + device, goldToken)).contains("iso-host"));
    }

    // ── What each role is told (same tenant, so only the role differs) ──

    static final java.util.Set<String> CUSTOMER_PROVIDER_FIELDS = java.util.Set.of("id", "displayName", "providerName", "providerType",
            "status", "lastSuccessfulSyncAt", "syncOverdue");
    static final java.util.Set<String> LINEAGE_METADATA = java.util.Set.of("id", "providerType", "providerName", "resourceType",
            "providerObjectId", "collectedAt", "payloadHash", "syncRunId");

    @Autowired
    com.fasterxml.jackson.databind.ObjectMapper json;

    String platformAdminToken() {
        return jwt.generateToken("admin@iso.test", "ROLE_PLATFORM_ADMIN", "SYS_ADMIN");
    }

    java.util.Set<String> keys(com.fasterxml.jackson.databind.JsonNode node) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    @Test
    void aCustomerSeesItsProvidersWithoutTheMspSetup() throws Exception {
        MvcResult list = call("/api/v1/providers", goldToken);
        assertEquals(200, list.getResponse().getStatus());
        com.fasterxml.jackson.databind.JsonNode first = json.readTree(body(list)).get(0);
        assertEquals(CUSTOMER_PROVIDER_FIELDS, keys(first));
        assertEquals("iso-gold-conn", first.get("displayName").asText());
        assertEquals(CUSTOMER_PROVIDER_FIELDS, keys(json.readTree(body(call("/api/v1/providers/" + connection, goldToken)))));
    }

    @Test
    void mspStaffStillSeeTheWholeProviderSetup() throws Exception {
        com.fasterxml.jackson.databind.JsonNode first = json.readTree(body(call("/api/v1/providers?tenantId=" + GOLD, platformAdminToken()))).get(0);
        assertTrue(keys(first).containsAll(java.util.Set.of("baseUrl", "scopeGroupIds", "lastError", "authenticationType",
                "credentialConfigured", "providerVersion", "tenantId", "enabled", "capabilities")), keys(first).toString());
    }

    @Test
    void aCustomerTracesLineageWithoutTheRawPayload() throws Exception {
        MvcResult r = call("/api/integration/data-lineage/object/" + rawObject, goldToken);
        assertEquals(200, r.getResponse().getStatus());
        assertEquals(LINEAGE_METADATA, keys(json.readTree(body(r))));
        assertFalse(body(r).contains("iso-gold-host"), "nothing of the payload, also not nested");
    }

    @Test
    void mspStaffStillReadTheRawPayloadOfALineage() throws Exception {
        com.fasterxml.jackson.databind.JsonNode lineage = json.readTree(body(call(
                "/api/integration/data-lineage/object/" + rawObject + "?tenantId=" + GOLD, platformAdminToken())));
        assertEquals("iso-gold-host", lineage.get("payload").get("host").asText());
    }

    /** Intended errors of a real endpoint: a missing alert is 404, an action a customer user may not do is 403, as written. */
    @Test
    void aMissingAlertIs404AndACustomerUsersActionIs403() throws Exception {
        MvcResult missing = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .patch("/api/v1/monitoring/alerts/" + UUID.randomUUID() + "/resolve").header("Authorization", "Bearer " + goldToken)).andReturn();
        String userToken = jwt.generateToken("user@iso.test", "ROLE_CUSTOMER_USER", GOLD);
        MvcResult refused = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .patch("/api/v1/monitoring/alerts/" + alert + "/acknowledge").header("Authorization", "Bearer " + userToken)).andReturn();

        assertEquals(404, missing.getResponse().getStatus());
        assertEquals("Alert not found", body(missing));
        assertEquals(403, refused.getResponse().getStatus());
        assertEquals("Customer users cannot acknowledge alerts", body(refused));
        assertEquals("OPEN", jdbc.queryForObject("SELECT status FROM alerts WHERE id = ?", String.class, alert), "nothing changed");
    }

    static String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString();
    }

    void assertNoGold(String url, String body) {
        // a 4xx body may echo the requested path, which Bronze wrote itself
        String withoutPath = body.replace(url.split("\\?")[0], "");
        for (String marker : goldMarkers()) {
            assertFalse(withoutPath.contains(marker), url + " leaked " + marker);
        }
    }
}
