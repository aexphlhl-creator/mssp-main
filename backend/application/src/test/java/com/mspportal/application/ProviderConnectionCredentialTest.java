package com.mspportal.application;

import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A credential sent with a create or update must be usable (AUTH-04, LOGIN-05). Leaving it out is not the same as
 * sending an empty one: no credentialSecret, or "", keeps the stored credential, which is what the edit form relies on.
 */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProviderConnectionCredentialTest {

    static final String STORED = "stored-token-0123456789";

    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenProvider jwt;
    @Autowired ProviderConnectionRepository connectionRepository;
    @Autowired ProviderCredentialManager credentialManager;
    @Autowired JdbcTemplate jdbc;

    private String tenant;
    private String admin;

    @BeforeEach
    void setUp() {
        tenant = "credential-test-" + UUID.randomUUID();
        admin = "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
    }

    private static String body(String authType, String secretJson) {
        return "{\"providerType\":\"MONITORING\",\"providerName\":\"ZABBIX\",\"displayName\":\"Lab\",\"baseUrl\":\"http://127.0.0.1:9\","
                + "\"authenticationType\":\"" + authType + "\"" + (secretJson == null ? "" : ",\"credentialSecret\":" + secretJson) + "}";
    }

    private UUID connectionWithStoredToken() {
        TenantContext.setCurrentTenant(tenant);
        try {
            ProviderConnection c = new ProviderConnection();
            c.setProviderType(ProviderType.MONITORING);
            c.setProviderName("ZABBIX");
            c.setBaseUrl("http://127.0.0.1:9");
            c.setAuthenticationType("API_TOKEN");
            c.setStatus(ProviderStatus.CONNECTED);
            c.setEnabled(true);
            UUID id = connectionRepository.save(c).getId();
            credentialManager.saveCredential(id, "API_TOKEN", STORED);
            return id;
        } finally {
            TenantContext.clear();
        }
    }

    private String storedSecret(UUID id) {
        return credentialManager.getCredential(id).orElseThrow().getSecretValue();
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', value = {
            "API_TOKEN|'\"   \"'",
            "USERNAME_PASSWORD|'\"msp-api:\"'",
            "USERNAME_PASSWORD|'\":secret-pass\"'",
            "USERNAME_PASSWORD|'\"msp-api\"'",
            "USERNAME_PASSWORD|'\"{\\\"username\\\":\\\"msp-api\\\",\\\"password\\\":\\\"\\\"}\"'"})
    void createRefusesAnUnusableCredentialAndStoresNothing(String authType, String secretJson) throws Exception {
        mockMvc.perform(post("/api/v1/providers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body(authType, secretJson)))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(not(containsString("secret-pass"))));

        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM provider_connections WHERE tenant_id = ?", Integer.class, tenant));
    }

    @Test
    void updateRefusesABlankCredentialAndKeepsTheStoredOne() throws Exception {
        UUID id = connectionWithStoredToken();

        mockMvc.perform(put("/api/v1/providers/" + id).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body("API_TOKEN", "\"   \"")))
                .andExpect(status().isBadRequest());

        assertEquals(STORED, storedSecret(id));
    }

    @ParameterizedTest(name = "credentialSecret {0}")
    @CsvSource(nullValues = "absent", value = {"absent", "'\"\"'"})
    void anUpdateWithoutANewCredentialKeepsTheStoredOne(String secretJson) throws Exception {
        UUID id = connectionWithStoredToken();

        mockMvc.perform(put("/api/v1/providers/" + id).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body("API_TOKEN", secretJson)))
                .andExpect(status().isOk());

        assertEquals(STORED, storedSecret(id));
    }

    /**
     * C-02: nothing the API tells MSP staff about a connection carries its credential, whatever the call: the credential is
     * written, never read back (the edit form only learns credentialConfigured).
     */
    @org.junit.jupiter.api.Test
    void noAnswerAboutAConnectionCarriesItsCredential() throws Exception {
        String first = "zbx-c02-first-7f3a9c41e2";
        String second = "zbx-c02-second-5b8d0f3a91";

        String created = mockMvc.perform(post("/api/v1/providers").header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body("API_TOKEN", "\"" + first + "\"")))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(com.jayway.jsonpath.JsonPath.read(created, "$.id"));
        String updated = mockMvc.perform(put("/api/v1/providers/" + id).header("Authorization", admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body("API_TOKEN", "\"" + second + "\"")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String one = mockMvc.perform(get("/api/v1/providers/" + id).header("Authorization", admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String all = mockMvc.perform(get("/api/v1/providers").header("Authorization", admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        for (String answer : java.util.List.of(created, updated, one, all)) {
            assertFalse(answer.contains(first) || answer.contains(second), answer);
        }
        assertEquals(second, storedSecret(id), "the credential was stored all the same");
    }
}
