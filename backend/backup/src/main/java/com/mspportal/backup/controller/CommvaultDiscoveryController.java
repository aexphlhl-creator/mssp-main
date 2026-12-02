package com.mspportal.backup.controller;

import com.mspportal.backup.dto.CommvaultAlertSyncResponse;
import com.mspportal.backup.dto.CommvaultClientResponse;
import com.mspportal.backup.dto.CommvaultClientsHealthResponse;
import com.mspportal.backup.dto.CommvaultBackupJobsResponse;
import com.mspportal.backup.dto.CommvaultConsoleAlertsResponse;
import com.mspportal.backup.dto.CommvaultJobSyncResponse;
import com.mspportal.backup.dto.CommvaultStoragePolicyCopyResponse;
import com.mspportal.backup.dto.CommvaultStorageSyncResponse;
import com.mspportal.backup.dto.CommvaultSubclientResponse;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.backup.entity.CommvaultClientScope;
import com.mspportal.backup.repository.CommvaultClientScopeRepository;
import com.mspportal.backup.service.CommvaultAlertSyncService;
import com.mspportal.backup.service.CommvaultClientHealthSummaryService;
import com.mspportal.backup.service.CommvaultJobSyncService;
import com.mspportal.backup.service.CommvaultStorageSyncService;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/backup/commvault/connections")
public class CommvaultDiscoveryController {
    private final ProviderConnectionRepository connections;
    private final CommvaultClient commvault;
    private final CommvaultClientScopeRepository clientScopes;
    private final CommvaultJobSyncService jobSync;
    private final CommvaultStorageSyncService storageSync;
    private final CommvaultAlertSyncService alertSync;
    private final CommvaultClientHealthSummaryService healthSummaryService;

    public CommvaultDiscoveryController(ProviderConnectionRepository connections, CommvaultClient commvault,
                                        CommvaultClientScopeRepository clientScopes, CommvaultJobSyncService jobSync,
                                        CommvaultStorageSyncService storageSync, CommvaultAlertSyncService alertSync,
                                        CommvaultClientHealthSummaryService healthSummaryService) {
        this.connections = connections;
        this.commvault = commvault;
        this.clientScopes = clientScopes;
        this.jobSync = jobSync;
        this.storageSync = storageSync;
        this.alertSync = alertSync;
        this.healthSummaryService = healthSummaryService;
    }

    @GetMapping("/{connectionId}/clients")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH')")
    public List<CommvaultClientResponse> clients(@PathVariable UUID connectionId) {
        validateConnection(connectionId);
        return commvault.listClients(connectionId);
    }

    @GetMapping("/{connectionId}/included-clients")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH')")
    public List<String> includedClients(@PathVariable UUID connectionId) {
        validateConnection(connectionId);
        return clientScopes.findByProviderConnectionIdOrderByClientId(connectionId).stream()
                .map(CommvaultClientScope::getClientId).toList();
    }

    @PostMapping("/{connectionId}/clients/{clientId}/include")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public void includeClient(@PathVariable UUID connectionId, @PathVariable String clientId) {
        validateVisibleClient(connectionId, clientId);
        if (clientScopes.findByProviderConnectionIdAndClientId(connectionId, clientId).isPresent()) return;
        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setProviderConnectionId(connectionId);
        scope.setClientId(clientId);
        scope.setTenantId(TenantContext.getCurrentTenant());
        clientScopes.save(scope);
    }

    @DeleteMapping("/{connectionId}/clients/{clientId}/include")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public void excludeClient(@PathVariable UUID connectionId, @PathVariable String clientId) {
        validateConnection(connectionId);
        validateClientId(clientId);
        clientScopes.findByProviderConnectionIdAndClientId(connectionId, clientId)
                .ifPresent(clientScopes::delete);
    }

    @GetMapping("/{connectionId}/clients/{clientId}/subclients")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH')")
    public List<CommvaultSubclientResponse> subclients(@PathVariable UUID connectionId, @PathVariable String clientId) {
        validateVisibleClient(connectionId, clientId);
        return commvault.listSubclients(connectionId, clientId);
    }

    @GetMapping("/{connectionId}/clients/{clientId}/backup-jobs")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH')")
    public CommvaultBackupJobsResponse backupJobs(@PathVariable UUID connectionId, @PathVariable String clientId) {
        validateVisibleClient(connectionId, clientId);
        return commvault.listBackupJobs(connectionId, clientId);
    }

    @GetMapping("/{connectionId}/clients/health")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH', 'CUSTOMER_ADMIN', 'CUSTOMER_USER') and @entitlement.has('BACKUP_JOBS')")
    public CommvaultClientsHealthResponse clientsHealth(@PathVariable UUID connectionId) {
        return healthSummaryService.getClientsHealth(connectionId);
    }

    @GetMapping(path = {"/{connectionId}/alerts", "/{connectionId}/console-alerts"})
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH') and @entitlement.has('BACKUP_ALERTS')")
    public CommvaultConsoleAlertsResponse consoleAlerts(
            @PathVariable UUID connectionId,
            @RequestParam(defaultValue = "50") int limit) {
        validateConnection(connectionId);
        return commvault.listConsoleAlerts(connectionId, limit);
    }

    @PostMapping("/{connectionId}/sync-alerts")
    @PreAuthorize("hasRole('PLATFORM_ADMIN') and @entitlement.has('BACKUP_ALERTS')")
    public CommvaultAlertSyncResponse syncAlerts(@PathVariable UUID connectionId) {
        validateConnection(connectionId);
        return alertSync.sync(connectionId);
    }

    @PostMapping("/{connectionId}/sync-jobs")
    @PreAuthorize("hasRole('PLATFORM_ADMIN') and @entitlement.has('BACKUP_JOBS')")
    public CommvaultJobSyncResponse syncJobs(@PathVariable UUID connectionId) {
        validateConnection(connectionId);
        return jobSync.sync(connectionId);
    }

    @PostMapping("/{connectionId}/sync-storage")
    @PreAuthorize("hasRole('PLATFORM_ADMIN') and @entitlement.has('BACKUP_BASIC')")
    public CommvaultStorageSyncResponse syncStorage(@PathVariable UUID connectionId) {
        validateConnection(connectionId);
        return storageSync.sync(connectionId);
    }

    @GetMapping("/{connectionId}/storage-policies")
    @PreAuthorize("hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH', 'CUSTOMER_ADMIN', 'CUSTOMER_USER') and @entitlement.has('BACKUP_BASIC')")
    public List<CommvaultStoragePolicyCopyResponse> storagePolicies(@PathVariable UUID connectionId) {
        validateConnection(connectionId);
        return storageSync.listPolicyCopies(connectionId);
    }

    private void validateVisibleClient(UUID connectionId, String clientId) {
        validateConnection(connectionId);
        validateClientId(clientId);
        boolean visible = commvault.listClients(connectionId).stream()
                .anyMatch(client -> clientId.equals(client.clientId()));
        if (!visible) throw ApiException.notFound("Commvault client not found for this connection");
    }

    private void validateClientId(String clientId) {
        if (clientId == null || !clientId.matches("[1-9][0-9]{0,18}")) {
            throw ApiException.badRequest("Invalid Commvault client ID");
        }
    }

    private void validateConnection(UUID connectionId) {
        String tenantId = TenantContext.getCurrentTenant();
        if (tenantId == null) throw new AccessDeniedException("No active tenant context");
        ProviderConnection connection = connections.findById(connectionId)
                .orElseThrow(() -> ApiException.notFound("Connection not found"));
        if (!tenantId.equals(connection.getTenantId())) {
            throw new AccessDeniedException("Unauthorized connection access");
        }
        if (connection.getProviderType() != ProviderType.BACKUP
                || !"COMMVAULT".equalsIgnoreCase(connection.getProviderName())) {
            throw ApiException.badRequest("Connection is not a Commvault backup provider");
        }
        if (!connection.isEnabled()) throw ApiException.conflict("Provider connection is disabled");
    }
}
