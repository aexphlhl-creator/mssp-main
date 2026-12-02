package com.mspportal.application;

import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** POST /api/v1/providers/{id}/test answers the reason with the status (ProviderHealthServiceTest covers each reason). */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProviderConnectionHealthTest {

    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenProvider jwt;
    @Autowired ProviderConnectionRepository connectionRepository;

    @Test
    void testHealthAnswersTheReason() throws Exception {
        String tenant = "health-test-" + UUID.randomUUID();
        TenantContext.setCurrentTenant(tenant);
        UUID id;
        try {
            ProviderConnection c = new ProviderConnection();
            c.setProviderType(ProviderType.MONITORING);
            c.setProviderName("ZABBIX");
            c.setBaseUrl("http://localhost:8081");
            c.setStatus(ProviderStatus.NOT_CONFIGURED);
            c.setEnabled(true);
            id = connectionRepository.save(c).getId();
        } finally {
            TenantContext.clear();
        }

        mockMvc.perform(post("/api/v1/providers/" + id + "/test")
                        .header("Authorization", "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY_FOR_CREDENTIALS"))
                .andExpect(jsonPath("$.reason").value("No credential saved."));
    }
}
