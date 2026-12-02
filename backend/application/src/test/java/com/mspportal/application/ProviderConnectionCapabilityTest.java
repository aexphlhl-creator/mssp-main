package com.mspportal.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.security.JwtTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A registered monitoring provider's capabilities come from its code, whatever the client sends. */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProviderConnectionCapabilityTest {

    private static final String[] ZABBIX = {"MONITORING", "DISCOVER_SITES", "DISCOVER_DEVICES", "DEVICE_METRICS", "DEVICE_ALERTS"};

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;

    private String admin;

    @BeforeEach
    void setUp() {
        admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", "capability-test-" + UUID.randomUUID());
    }

    private static String body(String type, String name, String capabilities) {
        // switched off: a monitoring connection is on only with a credential, and this test has none to give
        return "{\"providerType\":\"" + type + "\",\"providerName\":\"" + name + "\",\"baseUrl\":\"http://localhost:8081\","
                + "\"enabled\":false,\"capabilities\":" + capabilities + "}";
    }

    @Test
    void zabbixGetsTheCapabilitiesOfItsCode() throws Exception {
        String created = mockMvc.perform(post("/api/v1/providers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body("MONITORING", "ZABBIX", "[\"DEVICE_CORE\",\"TICKETING\"]")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.capabilities", containsInAnyOrder(ZABBIX)))
                .andReturn().getResponse().getContentAsString();
        String id = objectMapper.readTree(created).get("id").asText();

        mockMvc.perform(put("/api/v1/providers/" + id).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body("MONITORING", "ZABBIX", "[\"BACKUP_JOBS\"]")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.capabilities", containsInAnyOrder(ZABBIX)));
    }

    @Test
    void aProviderOutsideTheRegistryKeepsTheListSent() throws Exception {
        mockMvc.perform(post("/api/v1/providers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body("BACKUP", "COMMVAULT", "[\"BACKUP_JOBS\"]")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.capabilities", containsInAnyOrder("BACKUP_JOBS")));
    }
}
