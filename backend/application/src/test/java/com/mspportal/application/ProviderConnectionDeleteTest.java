package com.mspportal.application;

import com.mspportal.auth.security.JwtTokenProvider;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.integrationcore.repository.ProviderResourceMappingRepository;
import com.mspportal.integrationcore.service.ProviderResourceMappingService;
import com.mspportal.monitoring.entity.Device;
import com.mspportal.monitoring.entity.Site;
import com.mspportal.monitoring.enums.DeviceStatus;
import com.mspportal.monitoring.enums.DeviceType;
import com.mspportal.monitoring.enums.SiteStatus;
import com.mspportal.monitoring.repository.DeviceRepository;
import com.mspportal.monitoring.repository.SiteRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Supplier;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** DELETE /api/v1/providers/{id}: the connection goes with its credential, or neither goes while it still has devices. */
@SpringBootTest(classes = MSPApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProviderConnectionDeleteTest {

    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenProvider jwt;
    @Autowired ProviderConnectionRepository connectionRepository;
    @Autowired ProviderCredentialManager credentialManager;
    @Autowired SiteRepository siteRepository;
    @Autowired DeviceRepository deviceRepository;
    @Autowired ProviderResourceMappingService mappingService;
    @Autowired ProviderResourceMappingRepository mappingRepository;
    @Autowired PlatformTransactionManager txm;
    @Autowired JdbcTemplate jdbc;

    private String tenant;
    private UUID connectionId;

    private <T> T asTenant(Supplier<T> action) {
        TenantContext.setCurrentTenant(tenant);
        try {
            return new TransactionTemplate(txm).execute(s -> action.get());
        } finally {
            TenantContext.clear();
        }
    }

    @BeforeEach
    void setUp() {
        tenant = "delete-test-" + UUID.randomUUID();
        connectionId = asTenant(() -> {
            ProviderConnection c = new ProviderConnection();
            c.setProviderType(ProviderType.MONITORING);
            c.setProviderName("FAKE");
            c.setStatus(ProviderStatus.CONNECTED);
            c.setEnabled(true);
            UUID id = connectionRepository.save(c).getId();
            credentialManager.saveCredential(id, "API_TOKEN", "not-a-real-secret");
            return id;
        });
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE provider_connection_id = ?", Integer.class, connectionId);
    }

    private UUID device(String host) {
        return asTenant(() -> {
            Site site = new Site();
            site.setName("Lab");
            site.setStatus(SiteStatus.ACTIVE);
            Device d = new Device();
            d.setSiteId(siteRepository.save(site).getId());
            d.setHostname(host);
            d.setDeviceType(DeviceType.SERVER);
            d.setStatus(DeviceStatus.UNKNOWN);
            return deviceRepository.saveAndFlush(d).getId();
        });
    }

    /** A device imported through the connection: the link is the DEVICE mapping (devices.provider_connection_id stays null). */
    private UUID importedDevice(String host) {
        UUID id = device(host);
        asTenant(() -> mappingService.upsert(connectionId, ProviderResourceType.DEVICE, host, null, id));
        return id;
    }

    private String admin() {
        return "Bearer " + jwt.generateToken("admin@test.com", "ROLE_PLATFORM_ADMIN", tenant);
    }

    @Test
    void deletesTheConnectionAndItsCredential() throws Exception {
        mockMvc.perform(delete("/api/v1/providers/" + connectionId).header("Authorization", admin()))
                .andExpect(status().isNoContent());

        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM provider_connections WHERE id = ?", Integer.class, connectionId));
        assertEquals(0, count("provider_credentials"));
    }

    @Test
    void answers409AndKeepsEverythingWhileItStillHasDevices() throws Exception {
        importedDevice("web-01");

        mockMvc.perform(delete("/api/v1/providers/" + connectionId).header("Authorization", admin()))
                .andExpect(status().isConflict())
                .andExpect(content().string(containsString("still has 1 imported device(s)")));

        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM provider_connections WHERE id = ?", Integer.class, connectionId));
        assertEquals(1, count("provider_credentials"));
        assertEquals(1, count("provider_resource_mappings"));
    }

    /** Deleting a device leaves its mapping behind: that mapping must not block the delete. */
    @Test
    void devicesThatWereDeletedDoNotCount() {
        UUID gone = importedDevice("old-01");
        importedDevice("web-01");
        jdbc.update("DELETE FROM devices WHERE id = ?", gone);

        assertEquals(1, mappingRepository.countExistingDevicesNative(connectionId));
    }

    /**
     * A foreign key without ON DELETE (V44 made V13's SET NULL; this stands for one added later) still answers 409 and rolls
     * back. H2 has no such column on devices (no JPA field), so it is added here without ON DELETE.
     */
    @Test
    void answers409AndKeepsTheCredentialWhenAForeignKeyWithoutOnDeleteBlocksTheDelete() throws Exception {
        jdbc.execute("ALTER TABLE devices ADD COLUMN IF NOT EXISTS provider_connection_id UUID REFERENCES provider_connections(id)");
        UUID deviceId = device("web-01"); // no mapping: only the V13 column points at the connection
        jdbc.update("UPDATE devices SET provider_connection_id = ? WHERE id = ?", connectionId, deviceId);

        mockMvc.perform(delete("/api/v1/providers/" + connectionId).header("Authorization", admin()))
                .andExpect(status().isConflict())
                .andExpect(content().string(containsString("still point at this connection")));

        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM provider_connections WHERE id = ?", Integer.class, connectionId));
        assertEquals(1, count("provider_credentials"), "rolled back with the connection");
        jdbc.update("UPDATE devices SET provider_connection_id = NULL WHERE id = ?", deviceId); // leave the shared H2 schema clean
    }
}
