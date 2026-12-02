package com.mspportal.backup.controller;

import com.mspportal.backup.dto.CommvaultAlertSyncResponse;
import com.mspportal.backup.dto.CommvaultClientResponse;
import com.mspportal.backup.dto.CommvaultConsoleAlertsResponse;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.backup.entity.CommvaultClientScope;
import com.mspportal.backup.repository.CommvaultClientScopeRepository;
import com.mspportal.backup.service.CommvaultAlertSyncService;
import com.mspportal.backup.service.CommvaultClientHealthSummaryService;
import com.mspportal.backup.service.CommvaultJobSyncService;
import com.mspportal.backup.service.CommvaultStorageSyncService;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.Optional;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class CommvaultDiscoveryControllerTest {
    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private final CommvaultClient commvault = mock(CommvaultClient.class);
    private final CommvaultClientScopeRepository scopes = mock(CommvaultClientScopeRepository.class);
    private final CommvaultJobSyncService jobSync = mock(CommvaultJobSyncService.class);
    private final CommvaultStorageSyncService storageSync = mock(CommvaultStorageSyncService.class);
    private final CommvaultAlertSyncService alertSync = mock(CommvaultAlertSyncService.class);
    private final CommvaultClientHealthSummaryService healthSummaryService = mock(CommvaultClientHealthSummaryService.class);
    private final CommvaultDiscoveryController controller = new CommvaultDiscoveryController(connections, commvault, scopes, jobSync, storageSync, alertSync, healthSummaryService);

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void refusesAnotherTenantsConnectionBeforeCallingProvider() {
        UUID id = UUID.randomUUID();
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("customer-b");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        when(connections.findById(id)).thenReturn(Optional.of(connection));
        TenantContext.setCurrentTenant("customer-a");

        assertThrows(AccessDeniedException.class, () -> controller.clients(id));
        verifyNoInteractions(commvault);
    }

    @Test
    void refusesMissingTenantContext() {
        assertThrows(AccessDeniedException.class, () -> controller.clients(UUID.randomUUID()));
        verifyNoInteractions(connections, commvault);
    }

    @Test
    void refusesAnotherTenantsSubclientRequestBeforeCallingProvider() {
        UUID id = UUID.randomUUID();
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("customer-b");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        when(connections.findById(id)).thenReturn(Optional.of(connection));
        TenantContext.setCurrentTenant("customer-a");

        assertThrows(AccessDeniedException.class, () -> controller.subclients(id, "2"));
        verifyNoInteractions(commvault);
    }

    @Test
    void refusesAnotherTenantsBackupJobsBeforeCallingProvider() {
        UUID id = UUID.randomUUID();
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("customer-b");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        when(connections.findById(id)).thenReturn(Optional.of(connection));
        TenantContext.setCurrentTenant("customer-a");

        assertThrows(AccessDeniedException.class, () -> controller.backupJobs(id, "2"));
        verifyNoInteractions(commvault);
    }

    @Test
    void refusesAnotherTenantsStorageSyncBeforeReadingProvider() {
        UUID id = UUID.randomUUID();
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("customer-b");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        when(connections.findById(id)).thenReturn(Optional.of(connection));
        TenantContext.setCurrentTenant("customer-a");

        assertThrows(AccessDeniedException.class, () -> controller.syncStorage(id));
        verifyNoInteractions(storageSync);
    }

    @Test
    void refusesJobsForClientNotVisibleToConnection() {
        UUID id = UUID.randomUUID();
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("customer-a");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);
        when(connections.findById(id)).thenReturn(Optional.of(connection));
        when(commvault.listClients(id)).thenReturn(List.of(new CommvaultClientResponse("2", "client", "client", "host", "guid")));
        TenantContext.setCurrentTenant("customer-a");

        assertThrows(com.mspportal.common.exception.ApiException.class, () -> controller.backupJobs(id, "3"));
        verify(commvault, never()).listBackupJobs(any(), any());
    }

    @Test
    void refusesUndiscoveredClientId() {
        UUID id = UUID.randomUUID();
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("customer-a");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);
        when(connections.findById(id)).thenReturn(Optional.of(connection));
        when(commvault.listClients(id)).thenReturn(List.of(new CommvaultClientResponse("2", "client", "client", "host", "guid")));
        TenantContext.setCurrentTenant("customer-a");

        assertThrows(com.mspportal.common.exception.ApiException.class, () -> controller.subclients(id, "3"));
        verify(commvault, never()).listSubclients(any(), any());
    }

    @Test
    void cannotSelectClientOutsideThisConnection() {
        UUID id = UUID.randomUUID();
        allowConnection(id, "customer-a");
        when(commvault.listClients(id)).thenReturn(List.of(new CommvaultClientResponse("2", "client", "client", "host", "guid")));

        assertThrows(com.mspportal.common.exception.ApiException.class, () -> controller.includeClient(id, "3"));
        verifyNoInteractions(scopes);
    }

    @Test
    void selectingClientIsIdempotentAndTenantScoped() {
        UUID id = UUID.randomUUID();
        allowConnection(id, "customer-a");
        when(commvault.listClients(id)).thenReturn(List.of(new CommvaultClientResponse("2", "client", "client", "host", "guid")));
        when(scopes.findByProviderConnectionIdAndClientId(id, "2")).thenReturn(Optional.empty());

        controller.includeClient(id, "2");
        org.mockito.ArgumentCaptor<CommvaultClientScope> saved = org.mockito.ArgumentCaptor.forClass(CommvaultClientScope.class);
        verify(scopes).save(saved.capture());
        assertEquals("customer-a", saved.getValue().getTenantId());
        assertEquals(id, saved.getValue().getProviderConnectionId());
        assertEquals("2", saved.getValue().getClientId());

        when(scopes.findByProviderConnectionIdAndClientId(id, "2")).thenReturn(Optional.of(saved.getValue()));
        controller.includeClient(id, "2");
        verify(scopes, times(1)).save(any());
    }

    @Test
    void cannotReadAnotherTenantsSelection() {
        UUID id = UUID.randomUUID();
        allowConnection(id, "customer-b");
        TenantContext.setCurrentTenant("customer-a");

        assertThrows(AccessDeniedException.class, () -> controller.includedClients(id));
        verifyNoInteractions(scopes);
    }

    @Test
    void removingSelectionDoesNotRequireClientStillVisibleAtProvider() {
        UUID id = UUID.randomUUID();
        allowConnection(id, "customer-a");
        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setTenantId("customer-a");
        scope.setClientId("2");
        when(scopes.findByProviderConnectionIdAndClientId(id, "2")).thenReturn(Optional.of(scope));

        controller.excludeClient(id, "2");
        verify(scopes).delete(scope);
        verifyNoInteractions(commvault);
    }

    @Test
    void refusesAnotherTenantsAlertsBeforeCallingProvider() {
        UUID id = UUID.randomUUID();
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("customer-b");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        when(connections.findById(id)).thenReturn(Optional.of(connection));
        TenantContext.setCurrentTenant("customer-a");

        assertThrows(AccessDeniedException.class, () -> controller.consoleAlerts(id, 50));
        verifyNoInteractions(commvault);
    }

    @Test
    void readsConsoleAlertsForAuthorizedTenantConnection() {
        UUID id = UUID.randomUUID();
        allowConnection(id, "customer-a");
        CommvaultConsoleAlertsResponse expected = new CommvaultConsoleAlertsResponse(0, 0, List.of());
        when(commvault.listConsoleAlerts(id, 25)).thenReturn(expected);

        CommvaultConsoleAlertsResponse response = controller.consoleAlerts(id, 25);
        assertEquals(expected, response);
        verify(commvault).listConsoleAlerts(id, 25);
    }

    @Test
    void refusesAnotherTenantsAlertSyncBeforeCallingService() {
        UUID id = UUID.randomUUID();
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId("customer-b");
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);
        when(connections.findById(id)).thenReturn(Optional.of(connection));
        TenantContext.setCurrentTenant("customer-a");

        assertThrows(AccessDeniedException.class, () -> controller.syncAlerts(id));
        verifyNoInteractions(alertSync);
    }

    @Test
    void refusesAlertSyncWhenTenantContextMissing() {
        UUID id = UUID.randomUUID();
        assertThrows(AccessDeniedException.class, () -> controller.syncAlerts(id));
        verifyNoInteractions(connections, alertSync);
    }

    @Test
    void syncAlertsDelegatesToAlertSyncServiceForAuthorizedTenant() {
        UUID id = UUID.randomUUID();
        allowConnection(id, "customer-a");
        CommvaultAlertSyncResponse expected = new CommvaultAlertSyncResponse(10, 10, 5, 2, 3);
        when(alertSync.sync(id)).thenReturn(expected);

        CommvaultAlertSyncResponse actual = controller.syncAlerts(id);
        assertEquals(expected, actual);
        verify(alertSync).sync(id);
    }

    private void allowConnection(UUID id, String tenantId) {
        ProviderConnection connection = new ProviderConnection();
        connection.setTenantId(tenantId);
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);
        when(connections.findById(id)).thenReturn(Optional.of(connection));
        TenantContext.setCurrentTenant(tenantId);
    }
}
