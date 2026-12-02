package com.mspportal.application;

import com.mspportal.backup.entity.CommvaultClientScope;
import com.mspportal.backup.repository.CommvaultClientScopeRepository;
import com.mspportal.backup.dto.CommvaultClientResponse;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CommvaultClientScopePersistenceTest {
    @Autowired ProviderConnectionRepository connections;
    @Autowired CommvaultClientScopeRepository scopes;
    @Autowired MockMvc mvc;
    @Autowired JwtTokenProvider tokens;
    @Autowired JdbcTemplate jdbc;
    @MockBean CommvaultClient commvault;

    @AfterEach
    void clearTenant() { TenantContext.clear(); }

    @Test
    void savesSelectedClientForActiveTenant() {
        TenantContext.setCurrentTenant("SYS_ADMIN");
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("SYS_ADMIN");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);
        connection = connections.saveAndFlush(connection);

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setTenantId("SYS_ADMIN");
        scope.setProviderConnectionId(connection.getId());
        scope.setClientId("6");
        scopes.saveAndFlush(scope);

        assertEquals("6", scopes.findByProviderConnectionIdAndClientId(connection.getId(), "6")
                .orElseThrow().getClientId());
    }

    @Test
    void selectingClientThroughAuthenticatedApiPersistsScope() throws Exception {
        TenantContext.setCurrentTenant("SYS_ADMIN");
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("SYS_ADMIN");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);
        UUID connectionId = connections.saveAndFlush(connection).getId();
        TenantContext.clear();
        when(commvault.listClients(connectionId)).thenReturn(List.of(
                new CommvaultClientResponse("6", "client", "client", "host", "guid")));
        String token = tokens.generateToken("admin@test.local", "ROLE_PLATFORM_ADMIN", "SYS_ADMIN");

        mvc.perform(post("/api/v1/backup/commvault/connections/{connectionId}/clients/6/include", connectionId)
                .header("Authorization", "Bearer " + token)).andExpect(status().isOk());

        Integer count = jdbc.queryForObject("SELECT count(*) FROM commvault_client_scopes "
                + "WHERE provider_connection_id = ? AND tenant_id = 'SYS_ADMIN' AND client_id = '6'", Integer.class, connectionId);
        assertEquals(1, count);
    }
}
