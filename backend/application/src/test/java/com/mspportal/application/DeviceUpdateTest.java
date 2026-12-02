package com.mspportal.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.monitoring.entity.Site;
import com.mspportal.monitoring.enums.SiteStatus;
import com.mspportal.monitoring.repository.SiteRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A request without monitoringEnabled must not switch monitoring off (it used to default to false). */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DeviceUpdateTest {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwt;
    @Autowired SiteRepository siteRepository;

    private String admin;
    private UUID siteId;

    @BeforeEach
    void setUp() {
        String tenant = "device-test-" + UUID.randomUUID();
        admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
        TenantContext.setCurrentTenant(tenant);
        try {
            Site site = new Site();
            site.setName("Lab");
            site.setStatus(SiteStatus.ACTIVE);
            siteId = siteRepository.save(site).getId();
        } finally {
            TenantContext.clear();
        }
    }

    private String create() throws Exception {
        String body = mockMvc.perform(post("/api/v1/monitoring/devices").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"siteId\":\"" + siteId + "\",\"hostname\":\"web-01\",\"deviceType\":\"SERVER\",\"status\":\"UNKNOWN\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.monitoringEnabled").value(true))
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).get("id").asText();
    }

    private void patchDevice(String id, String json, boolean expected) throws Exception {
        mockMvc.perform(patch("/api/v1/monitoring/devices/" + id).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.monitoringEnabled").value(expected));
    }

    @Test
    void monitoringStaysAsItIsUnlessTheRequestSetsIt() throws Exception {
        String id = create(); // no monitoringEnabled: on, the Device default

        patchDevice(id, "{\"displayName\":\"Web 01\"}", true);
        patchDevice(id, "{\"monitoringEnabled\":false}", false);
        patchDevice(id, "{\"displayName\":\"Web one\"}", false);
        patchDevice(id, "{\"monitoringEnabled\":true}", true);
    }
}
