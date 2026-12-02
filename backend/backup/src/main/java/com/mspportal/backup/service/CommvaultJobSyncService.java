package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultBackupJobsResponse;
import com.mspportal.backup.dto.CommvaultClientResponse;
import com.mspportal.backup.dto.CommvaultJobSyncResponse;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class CommvaultJobSyncService {
    private final ProviderConnectionRepository connections;
    private final CommvaultClient commvault;
    private final CommvaultJobImporter importer;
    private final CommvaultSyncLock syncLock;

    public CommvaultJobSyncService(ProviderConnectionRepository connections,
                                   CommvaultClient commvault,
                                   CommvaultJobImporter importer,
                                   CommvaultSyncLock syncLock) {
        this.connections = connections;
        this.commvault = commvault;
        this.importer = importer;
        this.syncLock = syncLock;
    }

    /**
     * Manual sync triggered by an authenticated HTTP request. Validates the connection against the
     * current tenant from TenantContext (set by JwtAuthenticationFilter) and acquires an exclusive sync lease.
     * Throws 409 Conflict if another sync is currently in-flight for this connection.
     */
    public CommvaultJobSyncResponse sync(UUID connectionId) {
        String tenantId = TenantContext.getCurrentTenant();
        if (tenantId == null) throw ApiException.forbidden("Select a tenant before syncing Commvault jobs");
        ProviderConnection connection = connections.findById(connectionId)
                .orElseThrow(() -> ApiException.notFound("Connection not found"));
        if (!tenantId.equals(connection.getTenantId())) throw ApiException.forbidden("Connection belongs to another tenant");
        if (!connection.isEnabled() || connection.getProviderType() != ProviderType.BACKUP
                || !"COMMVAULT".equalsIgnoreCase(connection.getProviderName())) {
            throw ApiException.badRequest("Connection is not an enabled Commvault backup provider");
        }

        CommvaultSyncLock.Lease lease = null;
        try {
            lease = syncLock.acquireOrConflict(connectionId);
            CommvaultJobSyncResponse response = fetchAndImport(connection, tenantId, lease);
            lease.ensureValid();
            int recordedJob = lease.recordJobSyncSuccess();
            if (recordedJob <= 0) {
                throw ApiException.conflict("Job sync completed but lease was lost before recording milestone");
            }
            int recorded = lease.recordResult(Instant.now(), true, null);
            if (recorded <= 0) {
                throw ApiException.conflict("Job sync completed but lease was lost before recording status");
            }
            return response;
        } catch (ApiException e) {
            if (lease != null && !lease.isLost() && e.getStatus() != 409) {
                lease.recordResult(Instant.now(), false, "Job sync failed: " + e.getMessage());
            }
            throw e;
        } catch (PessimisticLockingFailureException e) {
            if (lease != null && !lease.isLost()) {
                lease.recordResult(Instant.now(), false, "Sync lock contention: " + e.getMessage());
            }
            throw ApiException.conflict("A sync is already in progress for this Commvault connection");
        } catch (Exception e) {
            if (lease != null && !lease.isLost()) {
                lease.recordResult(Instant.now(), false, "Job sync failed: " + e.getMessage());
            }
            throw e;
        } finally {
            if (lease != null) {
                lease.close();
            }
        }
    }

    /**
     * Scheduled sync entry point. The caller supplies the already-validated connection and its tenant,
     * and must have already acquired the sync lease.
     */
    public CommvaultJobSyncResponse syncForScheduler(ProviderConnection connection) {
        return syncForScheduler(connection, null);
    }

    public CommvaultJobSyncResponse syncForScheduler(ProviderConnection connection, CommvaultSyncLock.Lease lease) {
        String tenantId = connection.getTenantId();
        if (tenantId == null || !tenantId.equals(TenantContext.getCurrentTenant())) {
            throw ApiException.forbidden("Tenant context mismatch during scheduled Commvault job sync");
        }
        if (lease != null) lease.ensureValid();
        return fetchAndImport(connection, tenantId, lease);
    }

    // ── internal ──────────────────────────────────────────────────────────────

    private CommvaultJobSyncResponse fetchAndImport(ProviderConnection connection, String tenantId, CommvaultSyncLock.Lease lease) {
        // Customer-managed model: this Commvault installation belongs to exactly one tenant.
        // All clients visible to its credential therefore belong to the connection's tenant.
        if (lease != null) lease.ensureValid();
        List<CommvaultClientResponse> visibleClients = commvault.listClients(connection.getId());
        List<CommvaultJobImporter.ClientJobs> batches = new ArrayList<>();
        int clientsWithMoreJobs = 0;
        for (CommvaultClientResponse client : visibleClients) {
            if (lease != null) lease.ensureValid();
            String clientId = client.clientId();
            // Fetch all pages within the 7-day window before database import
            CommvaultBackupJobsResponse page = commvault.listAllBackupJobs(connection.getId(), clientId, lease);
            batches.add(new CommvaultJobImporter.ClientJobs(clientId,
                    client.displayName() == null || client.displayName().isBlank() ? client.clientName() : client.displayName(),
                    page.jobs()));
        }
        if (lease != null) lease.ensureValid();
        return importer.importJobs(tenantId, connection.getId(), batches, clientsWithMoreJobs, lease);
    }
}
