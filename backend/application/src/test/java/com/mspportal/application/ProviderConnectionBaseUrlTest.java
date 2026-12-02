package com.mspportal.application;

import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Creating or editing a provider connection with a bad base URL answers 400 with the reason and stores nothing. */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProviderConnectionBaseUrlTest {

    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenProvider jwt;
    @Autowired ProviderConnectionRepository connectionRepository;
    @Autowired JdbcTemplate jdbc;

    private String tenant;
    private String admin;

    @BeforeEach
    void setUp() {
        tenant = "baseurl-test-" + UUID.randomUUID();
        admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
    }

    private static String body(String baseUrl) {
        return "{\"providerType\":\"MONITORING\",\"providerName\":\"ZABBIX\",\"displayName\":\"Lab\",\"baseUrl\":\"" + baseUrl + "\"}";
    }

    private int connections() {
        return jdbc.queryForObject("SELECT count(*) FROM provider_connections WHERE tenant_id = ?", Integer.class, tenant);
    }

    @Test
    void createRejectsAUrlWithoutHttp() throws Exception {
        mockMvc.perform(post("/api/v1/providers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body("localhost:8081")))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("http:// or https://")));

        assertEquals(0, connections());
    }

    /** Providers A2: each kind of bad URL is refused with its own reason, which never quotes the URL; nothing is stored. */
    @Test
    void createRefusesEachBadUrlWithItsReason() throws Exception {
        Map<String, String> reasons = Map.of(
                "", "Base URL is required",
                "http://msp-api:secret@zabbix.example.com", "must not contain a user name or password",
                "http://zabbix.example.com/#top", "? or #",
                "http:///api_jsonrpc.php", "host name",
                "http://zab bix.example.com", "not a valid URL");
        for (Map.Entry<String, String> bad : reasons.entrySet()) {
            String answer = mockMvc.perform(post("/api/v1/providers").header("Authorization", admin)
                            .contentType(MediaType.APPLICATION_JSON).content(body(bad.getKey())))
                    .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
            assertTrue(answer.contains(bad.getValue()), "'" + bad.getKey() + "' answered: " + answer);
            assertFalse(answer.contains("secret"), "the reason quotes no password");
        }
        assertEquals(0, connections());
    }

    @Test
    void createStoresTheUrlTrimmed() throws Exception {
        mockMvc.perform(post("/api/v1/providers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON) // off: it has no credential (the refusals above stay on)
                        .content(body("  http://localhost:8081/zabbix ").replace("{", "{\"enabled\":false,")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.baseUrl").value("http://localhost:8081/zabbix"));
    }

    @Test
    void updateRejectsABadUrlAndKeepsTheOldOne() throws Exception {
        TenantContext.setCurrentTenant(tenant);
        UUID id;
        try {
            ProviderConnection c = new ProviderConnection();
            c.setProviderType(ProviderType.MONITORING);
            c.setProviderName("ZABBIX");
            c.setBaseUrl("http://localhost:8081");
            c.setStatus(ProviderStatus.CONNECTED);
            c.setEnabled(true);
            id = connectionRepository.save(c).getId();
        } finally {
            TenantContext.clear();
        }

        mockMvc.perform(put("/api/v1/providers/" + id).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body("http://zabbix.example.com/?a=1")))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("? or #")));

        assertEquals("http://localhost:8081", jdbc.queryForObject("SELECT base_url FROM provider_connections WHERE id = ?", String.class, id));
    }
}
