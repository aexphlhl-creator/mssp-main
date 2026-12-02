package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultStoragePolicyCopyResponse;
import com.mspportal.backup.dto.CommvaultStorageSyncResponse;
import com.mspportal.backup.entity.BackupRepository;
import com.mspportal.backup.entity.CommvaultStoragePolicyCopy;
import com.mspportal.backup.enums.BackupRepositoryStatus;
import com.mspportal.backup.provider.CommvaultStorageCatalog;
import com.mspportal.backup.repository.BackupRepositoryRepository;
import com.mspportal.backup.repository.CommvaultStoragePolicyCopyRepository;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class CommvaultStorageSyncService {
    private final ProviderConnectionRepository connections;
    private final CommvaultStorageCatalog catalog;
    private final BackupRepositoryRepository repositories;
    private final CommvaultStoragePolicyCopyRepository copies;
    private final EntityManager entityManager;
    private final TransactionTemplate transactions;
    private final CommvaultSyncLock syncLock;

    public CommvaultStorageSyncService(ProviderConnectionRepository connections, CommvaultStorageCatalog catalog,
            BackupRepositoryRepository repositories, CommvaultStoragePolicyCopyRepository copies,
            EntityManager entityManager, TransactionTemplate transactions,
            CommvaultSyncLock syncLock) {
        this.connections = connections;
        this.catalog = catalog;
        this.repositories = repositories;
        this.copies = copies;
        this.entityManager = entityManager;
        this.transactions = transactions;
        this.syncLock = syncLock;
    }

    /**
     * Manual sync triggered by an authenticated HTTP request. Validates the connection against the
     * current tenant from TenantContext (set by JwtAuthenticationFilter) and acquires an exclusive sync lease.
     * Throws 409 Conflict if another sync is currently in-flight for this connection.
     */
    public CommvaultStorageSyncResponse sync(UUID connectionId) {
        String tenantId = TenantContext.getCurrentTenant();
        validate(connectionId, tenantId);

        CommvaultSyncLock.Lease lease = null;
        try {
            lease = syncLock.acquireOrConflict(connectionId);
            lease.ensureValid();
            CommvaultStorageCatalog.Catalog snapshot = catalog.fetch(connectionId);
            lease.ensureValid();
            if (snapshot.warnings() != null && !snapshot.warnings().isEmpty()) {
                throw new IllegalStateException("Storage sync incomplete: " + String.join("; ", snapshot.warnings()));
            }
            CommvaultSyncLock.Lease activeLease = lease;
            CommvaultStorageSyncResponse response = transactions.execute(status -> importCatalog(tenantId, connectionId, snapshot, activeLease));
            lease.ensureValid();
            int recorded = lease.recordResult(Instant.now(), true, null);
            if (recorded <= 0) {
                throw ApiException.conflict("Storage sync completed but lease was lost before recording status");
            }
            return response;
        } catch (ApiException e) {
            if (lease != null && !lease.isLost() && e.getStatus() != 409) {
                lease.recordResult(Instant.now(), false, "Storage sync failed: " + e.getMessage());
            }
            throw e;
        } catch (PessimisticLockingFailureException e) {
            throw ApiException.conflict("A sync is already in progress for this Commvault connection");
        } catch (Exception e) {
            if (lease != null && !lease.isLost()) {
                lease.recordResult(Instant.now(), false, "Storage sync failed: " + e.getMessage());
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
    public CommvaultStorageSyncResponse syncForScheduler(ProviderConnection connection) {
        return syncForScheduler(connection, null);
    }

    public CommvaultStorageSyncResponse syncForScheduler(ProviderConnection connection, CommvaultSyncLock.Lease lease) {
        String tenantId = connection.getTenantId();
        if (tenantId == null || !tenantId.equals(TenantContext.getCurrentTenant())) {
            throw ApiException.forbidden("Tenant context mismatch during scheduled Commvault storage sync");
        }
        if (lease != null) lease.ensureValid();
        CommvaultStorageCatalog.Catalog snapshot = catalog.fetch(connection.getId());
        if (lease != null) lease.ensureValid();
        if (snapshot.warnings() != null && !snapshot.warnings().isEmpty()) {
            throw new IllegalStateException("Storage sync incomplete: " + String.join("; ", snapshot.warnings()));
        }
        return transactions.execute(status -> importCatalog(tenantId, connection.getId(), snapshot, lease));
    }

    @Transactional(readOnly = true)
    public List<CommvaultStoragePolicyCopyResponse> listPolicyCopies(UUID connectionId) {
        validate(connectionId, TenantContext.getCurrentTenant());
        return copies.findByProviderConnectionIdAndActiveTrueOrderByPolicyNameAscCopyNameAsc(connectionId).stream()
                .map(copy -> new CommvaultStoragePolicyCopyResponse(copy.getPolicyId(), copy.getPolicyName(),
                        copy.getCopyId(), copy.getCopyName(), copy.getLibraryId(), copy.getLibraryName(),
                        copy.getMediaAgentName(), copy.getRetentionDays(), copy.getLastSyncedAt(), copy.isActive()))
                .toList();
    }

    // ── internal ──────────────────────────────────────────────────────────────

    private void validate(UUID connectionId, String tenantId) {
        if (tenantId == null) throw ApiException.forbidden("Select a tenant before accessing Commvault storage");
        ProviderConnection connection = connections.findById(connectionId)
                .orElseThrow(() -> ApiException.notFound("Connection not found"));
        if (!tenantId.equals(connection.getTenantId())) throw ApiException.forbidden("Connection belongs to another tenant");
        if (!connection.isEnabled() || connection.getProviderType() != ProviderType.BACKUP
                || !"COMMVAULT".equalsIgnoreCase(connection.getProviderName())) {
            throw ApiException.badRequest("Connection is not an enabled Commvault backup provider");
        }
    }

    private CommvaultStorageSyncResponse importCatalog(String tenantId, UUID connectionId,
            CommvaultStorageCatalog.Catalog snapshot, CommvaultSyncLock.Lease lease) {
        if (lease != null) lease.ensureValid();
        if (!tenantId.equals(TenantContext.getCurrentTenant())) throw ApiException.forbidden("Tenant changed during sync");
        ProviderConnection connection = entityManager.find(ProviderConnection.class, connectionId, LockModeType.PESSIMISTIC_WRITE);
        if (connection == null || !tenantId.equals(connection.getTenantId()) || !connection.isEnabled()) {
            throw ApiException.forbidden("Commvault connection is no longer available to this tenant");
        }
        Instant now = Instant.now();
        int withCapacity = 0;
        Set<String> activeLibraryIds = new HashSet<>();
        for (CommvaultStorageCatalog.Library library : snapshot.libraries()) {
            if (lease != null) lease.ensureValid();
            BackupRepository repository = repositories.findByTenantIdAndProviderConnectionIdAndProviderObjectId(
                    tenantId, connectionId, library.id()).orElseGet(() -> {
                        BackupRepository created = new BackupRepository();
                        created.setTenantId(tenantId);
                        created.setProviderConnectionId(connectionId);
                        created.setProviderName("COMMVAULT");
                        created.setProviderObjectId(library.id());
                        return created;
                    });
            repository.setName(library.name().length() > 255 ? library.name().substring(0, 255) : library.name());
            repository.setType(library.type());
            repository.setStatus(library.status());
            repository.setCapacityBytes(library.capacityBytes());
            repository.setUsedBytes(library.usedBytes());
            repository.setLastCheckAt(now);
            repository.setActive(true);
            repositories.save(repository);
            activeLibraryIds.add(library.id());
            if (library.usedBytes() != null) withCapacity++;
        }
        Set<String> activeCopyKeys = new HashSet<>();
        for (CommvaultStorageCatalog.PolicyCopy source : snapshot.policyCopies()) {
            if (lease != null) lease.ensureValid();
            CommvaultStoragePolicyCopy copy = copies.findByTenantIdAndProviderConnectionIdAndPolicyIdAndCopyId(
                    tenantId, connectionId, source.policyId(), source.copyId()).orElseGet(() -> {
                        CommvaultStoragePolicyCopy created = new CommvaultStoragePolicyCopy();
                        created.setTenantId(tenantId);
                        created.setProviderConnectionId(connectionId);
                        created.setPolicyId(source.policyId());
                        created.setCopyId(source.copyId());
                        return created;
                    });
            copy.setPolicyName(limit(source.policyName()));
            copy.setCopyName(limit(source.copyName()));
            copy.setLibraryId(limit(source.libraryId()));
            copy.setLibraryName(limit(source.libraryName()));
            copy.setMediaAgentName(limit(source.mediaAgentName()));
            copy.setRetentionDays(source.retentionDays());
            copy.setLastSyncedAt(now);
            copy.setActive(true);
            copies.save(copy);
            activeCopyKeys.add(source.policyId() + ":" + source.copyId());
        }

        // Only prune unlisted records if the snapshot was fully and reliably fetched (no warnings or partial data)
        boolean isTrustworthy = (snapshot.warnings() == null || snapshot.warnings().isEmpty());
        if (isTrustworthy) {
            List<BackupRepository> existingRepos = repositories.findByTenantIdAndProviderConnectionIdAndProviderName(
                    tenantId, connectionId, "COMMVAULT");
            for (BackupRepository repo : existingRepos) {
                if (repo.getProviderObjectId() != null && !activeLibraryIds.contains(repo.getProviderObjectId())) {
                    if (repo.isActive()) {
                        repo.setActive(false);
                        repo.setStatus(BackupRepositoryStatus.OFFLINE);
                        repositories.save(repo);
                    }
                }
            }

            List<CommvaultStoragePolicyCopy> existingCopies = copies.findByTenantIdAndProviderConnectionId(
                    tenantId, connectionId);
            for (CommvaultStoragePolicyCopy copy : existingCopies) {
                String copyKey = copy.getPolicyId() + ":" + copy.getCopyId();
                if (!activeCopyKeys.contains(copyKey)) {
                    if (copy.isActive()) {
                        copy.setActive(false);
                        copies.save(copy);
                    }
                }
            }
        }

        return new CommvaultStorageSyncResponse(snapshot.libraries().size(), withCapacity,
                snapshot.policies(), snapshot.policyCopies().size(), snapshot.warnings());
    }

    private static String limit(String value) {
        return value == null || value.length() <= 255 ? value : value.substring(0, 255);
    }
}
