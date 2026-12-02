package com.mspportal.integrationcore.controller;

import com.mspportal.integrationcore.dto.DiscoveredResource;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class ProviderConnectionControllerTest {

    @Test
    void listsSavedConnectionsWithoutDecryptingProviderSecrets() {
        UUID id = UUID.randomUUID();
        ProviderConnection connection = new ProviderConnection();
        connection.setId(id);
        connection.setTenantId("SYS_ADMIN");
        connection.setProviderName("COMMVAULT");
        ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
        ProviderCredentialManager credentials = mock(ProviderCredentialManager.class);
        var syncRuns = mock(com.mspportal.integrationcore.repository.ProviderSyncRunRepository.class);
        when(connections.findAll()).thenReturn(List.of(connection));
        when(credentials.getCredentialType(id)).thenReturn(Optional.of("USERNAME_PASSWORD"));
        var controller = new ProviderConnectionController(
                mock(com.mspportal.integrationcore.service.ProviderHealthService.class),
                mock(com.mspportal.integrationcore.service.ProviderDiscoveryService.class),
                connections, credentials,
                mock(com.mspportal.integrationcore.repository.ProviderResourceMappingRepository.class),
                mock(com.mspportal.integrationcore.provider.MonitoringProviderRegistry.class),
                mock(org.springframework.transaction.PlatformTransactionManager.class),
                List.of(), syncRuns, mock(com.mspportal.integrationcore.service.HostGroupScopes.class));
        TenantContext.setCurrentTenant("SYS_ADMIN");
        try {
            assertEquals(1, controller.listConnections().getBody().size());
            verify(credentials).getCredentialType(id);
            verify(credentials, never()).getCredential(any());
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    void validatesPrivateConnectIpWithoutDnsLookupOrUrlSyntax() {
        assertEquals("192.168.1.123", ProviderConnectionController.checkConnectIp(" 192.168.1.123 "));
        assertEquals(null, ProviderConnectionController.checkConnectIp(""));
        for (String invalid : List.of("dc01.lab.local", "192.168.1.123:443", "256.1.1.1", "http://192.168.1.123")) {
            assertThrows(com.mspportal.common.exception.ApiException.class,
                    () -> ProviderConnectionController.checkConnectIp(invalid));
        }
    }

    @Test
    void rejectsPrivateKeyOrMalformedCertificateUpload() {
        assertThrows(com.mspportal.common.exception.ApiException.class,
                () -> ProviderConnectionController.checkTrustedCertPem("-----BEGIN PRIVATE KEY-----secret"));
        assertThrows(com.mspportal.common.exception.ApiException.class,
                () -> ProviderConnectionController.checkTrustedCertPem("-----BEGIN CERTIFICATE-----bad"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:8081", "https://zabbix.example.com", "HTTPS://zabbix.example.com/zabbix/",
            "http://10.0.0.5:8080/zabbix", "https://cv-host/SearchSvc/CVWebService.svc"})
    void acceptsHttpUrlsWithAHost(String url) {
        assertEquals(url, ProviderConnectionController.checkBaseUrl(url));
    }

    @Test
    void returnsTheUrlTrimmed() {
        assertEquals("http://localhost:8081", ProviderConnectionController.checkBaseUrl("  http://localhost:8081 \n"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "localhost:8081", "zabbix.example.com", "ftp://zabbix.example.com", "http://", "http:///zabbix",
            "http://user:secret@zabbix.example.com", "http://zabbix.example.com/?a=1", "http://zabbix.example.com/#top",
            "http://zabbix example.com"})
    void rejectsWithAReason(String url) {
        com.mspportal.common.exception.ApiException e = assertThrows(com.mspportal.common.exception.ApiException.class,
                () -> ProviderConnectionController.checkBaseUrl(url));
        assertEquals(400, e.getStatus(), "a bad URL is the caller's to fix, sent to them as written");
        assertFalse(e.getMessage().contains("secret"), "never echo a password back");
    }

    /** Discover answers the browser with the summary only; the provider's host object stays with the caller's copy. */
    @Test
    void discoverShowsTheBrowserOnlyTheSummaryAndLeavesTheProviderObjectToTheServer() {
        java.util.Map<String, Object> raw = new java.util.HashMap<>(java.util.Map.of("ipAddress", "10.0.0.5", "status", "ONLINE",
                "monitored", true, "source", java.util.Map.of("hostid", "10683", "interfaces", java.util.List.of())));
        DiscoveredResource host = new DiscoveredResource("10683", "web-01", "SERVER", raw);

        DiscoveredResource shown = host.forBrowser();
        assertEquals(java.util.Map.of("ipAddress", "10.0.0.5", "status", "ONLINE", "monitored", true), shown.getRawProperties());
        assertEquals(List.of("10683", "web-01", "SERVER"), List.of(shown.getExternalId(), shown.getName(), shown.getType()));
        assertEquals(4, raw.size(), "the sync's own copy keeps source");
        assertEquals(null, new DiscoveredResource("10684", "db-01", "SERVER", null).forBrowser().getRawProperties());
    }
}
