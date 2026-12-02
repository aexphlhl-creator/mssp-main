package com.mspportal.integrationcore.service;

import com.mspportal.integrationcore.credential.ProviderCredentialManager;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.provider.MonitoringProvider;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Test Health says why it failed. */
class ProviderHealthServiceTest {

    private final UUID id = UUID.randomUUID();
    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private final ProviderCredentialManager credentials = mock(ProviderCredentialManager.class);
    private final ApplicationContext context = mock(ApplicationContext.class);
    private final MonitoringProvider zabbix = mock(MonitoringProvider.class);
    private final ProviderHealthService health = new ProviderHealthService(connections, credentials, context);

    private void connection(boolean withCredential) {
        ProviderConnection c = new ProviderConnection();
        c.setProviderType(ProviderType.MONITORING);
        c.setProviderName("ZABBIX");
        when(connections.findById(id)).thenReturn(Optional.of(c));
        when(credentials.getCredentialType(id)).thenReturn(withCredential ? Optional.of("USERNAME_PASSWORD") : Optional.empty());
        when(context.containsBean("zabbixMonitoringProvider")).thenReturn(true);
        when(context.getBean("zabbixMonitoringProvider")).thenReturn(zabbix);
    }

    @Test
    void noCredential() {
        connection(false);
        assertEquals(new ProviderHealthService.Health(ProviderStatus.READY_FOR_CREDENTIALS, "No credential saved."), health.testConnection(id));
    }

    @Test
    void connectedHasNoReason() {
        connection(true);
        when(zabbix.testConnection(id)).thenReturn(true);
        ProviderHealthService.Health result = health.testConnection(id);
        assertEquals(ProviderStatus.CONNECTED, result.status());
        assertNull(result.reason());
    }

    @Test
    void theProviderErrorIsTheReason() {
        connection(true);
        when(zabbix.testConnection(id)).thenThrow(new IllegalStateException("Cannot reach Zabbix: connection refused"));
        assertEquals(new ProviderHealthService.Health(ProviderStatus.CONNECTION_FAILED, "Cannot reach Zabbix: connection refused"),
                health.testConnection(id));
    }

    @Test
    void falseGivesAGeneralReason() {
        connection(true);
        when(zabbix.testConnection(id)).thenReturn(false);
        assertEquals("The provider rejected the test.", health.testConnection(id).reason());
    }

    @Test
    void noProviderBean() {
        connection(true);
        when(context.containsBean("zabbixMonitoringProvider")).thenReturn(false);
        assertEquals("No ZABBIX provider is available.", health.testConnection(id).reason());
    }
}
