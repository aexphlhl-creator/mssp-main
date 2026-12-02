package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultAlertSyncResponse;
import com.mspportal.backup.dto.CommvaultAlertsSnapshot;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

@Service
public class CommvaultAlertSyncService {

    private static final Logger log = LoggerFactory.getLogger(CommvaultAlertSyncService.class);

    private final ProviderConnectionRepository connections;
    private final CommvaultClient commvault;
    private final CommvaultAlertImporter importer;
    private final CommvaultSyncLock syncLock;

    public CommvaultAlertSyncService(ProviderConnectionRepository connections,
                                     CommvaultClient commvault,
                                     CommvaultAlertImporter importer,
                                     CommvaultSyncLock syncLock) {
        this.connections = connections;
        this.commvault = commvault;
        this.importer = importer;
        this.syncLock = syncLock;
    }

    /**
     * Manual sync for Commvault Console Alerts triggered by authenticated platform operator.
     * Enforces active tenant context, verifies connection ownership, acquires lease lock.
     */
    public CommvaultAlertSyncResponse sync(UUID connectionId) {
        String tenantId = TenantContext.getCurrentTenant();
        if (tenantId == null) {
            throw ApiException.forbidden("Select a tenant before syncing Commvault alerts");
        }

        ProviderConnection connection = connections.findById(connectionId)
                .orElseThrow(() -> ApiException.notFound("Connection not found"));

        if (!tenantId.equals(connection.getTenantId())) {
            throw ApiException.forbidden("Connection belongs to another tenant");
        }

        if (!connection.isEnabled() || connection.getProviderType() != ProviderType.BACKUP
                || !"COMMVAULT".equalsIgnoreCase(connection.getProviderName())) {
            throw ApiException.badRequest("Connection is not an enabled Commvault backup provider");
        }

        CommvaultSyncLock.Lease lease = null;
        try {
            lease = syncLock.acquireOrConflict(connectionId);
            CommvaultAlertsSnapshot snapshot = commvault.fetchAlertsSnapshotForSync(connectionId);
            lease.ensureValid();

            CommvaultAlertSyncResponse response = importer.importAlerts(tenantId, connectionId, snapshot, lease);
            lease.ensureValid();

            int recorded = lease.recordResult(Instant.now(), true, null);
            if (recorded <= 0) {
                throw ApiException.conflict("Alert sync completed but lease was lost before recording status");
            }
            log.info("Commvault alert sync succeeded for connection {}: imported={}, updated={}, skipped={}",
                    connectionId, response.alertsImported(), response.alertsUpdated(), response.alertsSkipped());
            return response;
        } catch (ApiException e) {
            if (lease != null && !lease.isLost()) {
                lease.recordResult(Instant.now(), false, "Alert sync failed: " + e.getMessage());
            }
            throw e;
        } catch (PessimisticLockingFailureException e) {
            if (lease != null && !lease.isLost()) {
                lease.recordResult(Instant.now(), false, "Sync lock contention: " + e.getMessage());
            }
            throw ApiException.conflict("A sync is already in progress for this Commvault connection");
        } catch (Exception e) {
            if (lease != null && !lease.isLost()) {
                lease.recordResult(Instant.now(), false, "Alert sync failed: " + e.getMessage());
            }
            throw e;
        } finally {
            if (lease != null) {
                lease.close();
            }
        }
    }

    /**
     * Scheduled sync entry point.
     * Reuses the existing connection lease and tenant context from the scheduler.
     * Does NOT acquire a new lease, does NOT close the lease, and does NOT record sync results independently.
     * Strictly requires an active DB lease to prevent unleased sync execution.
     */
    public CommvaultAlertSyncResponse syncForScheduler(ProviderConnection connection, CommvaultSyncLock.Lease lease) {
        java.util.Objects.requireNonNull(lease, "Sync lease is required for scheduled sync");
        String tenantId = connection.getTenantId();
        if (tenantId == null || !tenantId.equals(TenantContext.getCurrentTenant())) {
            throw ApiException.forbidden("Tenant context mismatch during scheduled Commvault alert sync");
        }
        lease.ensureValid();
        CommvaultAlertsSnapshot snapshot = commvault.fetchAlertsSnapshotForSync(connection.getId());
        lease.ensureValid();
        return importer.importAlerts(tenantId, connection.getId(), snapshot, lease);
    }
}
