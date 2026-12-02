package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultStoragePolicyCopyResponse;
import com.mspportal.backup.dto.CommvaultStorageSyncResponse;
import com.mspportal.backup.entity.BackupRepository;
import com.mspportal.backup.entity.CommvaultStoragePolicyCopy;
import com.mspportal.backup.enums.BackupRepositoryStatus;
import com.mspportal.backup.enums.BackupRepositoryType;
import com.mspportal.backup.provider.CommvaultStorageCatalog;
import com.mspportal.backup.repository.BackupRepositoryRepository;
import com.mspportal.backup.repository.CommvaultStoragePolicyCopyRepository;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CommvaultStorageSyncServiceTest {

    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private final CommvaultStorageCatalog catalog = mock(CommvaultStorageCatalog.class);
    private final BackupRepositoryRepository repositories = mock(BackupRepositoryRepository.class);
    private final CommvaultStoragePolicyCopyRepository copies = mock(CommvaultStoragePolicyCopyRepository.class);
    private final EntityManager entityManager = mock(EntityManager.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final CommvaultSyncLock syncLock = mock(CommvaultSyncLock.class);

    private CommvaultStorageSyncService service;

    private final String tenantId = "tenant-1";
    private final UUID connectionId = UUID.randomUUID();
    private ProviderConnection connection;
    private CommvaultSyncLock.Lease lease;

    @BeforeEach
    void setUp() {
        TenantContext.setCurrentTenant(tenantId);
        service = new CommvaultStorageSyncService(connections, catalog, repositories, copies, entityManager, transactions, syncLock);

        connection = new ProviderConnection();
        try {
            var idField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(connection, connectionId);
            var tenantField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("tenantId");
            tenantField.setAccessible(true);
            tenantField.set(connection, tenantId);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        connection.setProviderType(ProviderType.BACKUP);
        connection.setProviderName("COMMVAULT");
        connection.setEnabled(true);

        when(connections.findById(connectionId)).thenReturn(Optional.of(connection));
        when(entityManager.find(eq(ProviderConnection.class), eq(connectionId), any(jakarta.persistence.LockModeType.class))).thenReturn(connection);

        lease = mock(CommvaultSyncLock.Lease.class);
        when(syncLock.acquireOrConflict(connectionId)).thenReturn(lease);
        when(lease.recordResult(any(), anyBoolean(), any())).thenReturn(1);

        when(transactions.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    void sync_whenLibraryAndPolicyRemovedFromProvider_marksInactiveWithoutHardDelete() {
        // Existing in DB: Library 1 and 2, Policy Copy 1 and 2
        BackupRepository repo1 = createRepo("lib-1", "Disk1", 1000L, 500L, true, BackupRepositoryStatus.ONLINE);
        BackupRepository repo2 = createRepo("lib-2", "Disk2", 2000L, 1000L, true, BackupRepositoryStatus.ONLINE);
        when(repositories.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenantId, connectionId, "lib-1"))
                .thenReturn(Optional.of(repo1));
        when(repositories.findByTenantIdAndProviderConnectionIdAndProviderName(tenantId, connectionId, "COMMVAULT"))
                .thenReturn(List.of(repo1, repo2));

        CommvaultStoragePolicyCopy copy1 = createCopy("p1", "Policy1", "c1", "Copy1", true);
        CommvaultStoragePolicyCopy copy2 = createCopy("p2", "Policy2", "c2", "Copy2", true);
        when(copies.findByTenantIdAndProviderConnectionIdAndPolicyIdAndCopyId(tenantId, connectionId, "p1", "c1"))
                .thenReturn(Optional.of(copy1));
        when(copies.findByTenantIdAndProviderConnectionId(tenantId, connectionId))
                .thenReturn(List.of(copy1, copy2));

        // Provider snapshot returns ONLY lib-1 and p1:c1 (lib-2 and p2:c2 were deleted on Commvault)
        // No warnings -> complete and trustworthy
        var snapshot = new CommvaultStorageCatalog.Catalog(
                List.of(new CommvaultStorageCatalog.Library("lib-1", "Disk1", BackupRepositoryType.LOCAL, BackupRepositoryStatus.ONLINE, 1000L, 500L)),
                List.of(new CommvaultStorageCatalog.PolicyCopy("p1", "Policy1", "c1", "Copy1", "lib-1", "Disk1", "MA1", 30)),
                1,
                List.of()
        );
        when(catalog.fetch(connectionId)).thenReturn(snapshot);

        CommvaultStorageSyncResponse response = service.sync(connectionId);
        assertNotNull(response);
        assertEquals(1, response.librariesSynced());
        assertEquals(1, response.copiesSynced());

        // repo1 remains active and ONLINE
        assertTrue(repo1.isActive());
        assertEquals(BackupRepositoryStatus.ONLINE, repo1.getStatus());

        // repo2 is marked inactive and OFFLINE (soft delete, not removed from DB)
        assertFalse(repo2.isActive());
        assertEquals(BackupRepositoryStatus.OFFLINE, repo2.getStatus());
        verify(repositories).save(repo2);
        verify(repositories, never()).delete(any(BackupRepository.class));

        // copy1 remains active
        assertTrue(copy1.isActive());

        // copy2 is marked inactive (soft delete, not removed from DB)
        assertFalse(copy2.isActive());
        verify(copies).save(copy2);
        verify(copies, never()).delete(any(CommvaultStoragePolicyCopy.class));

        // Lease recorded success
        verify(lease).recordResult(any(), eq(true), isNull());
    }

    @Test
    void sync_whenInactiveLibraryAndPolicyReappear_reactivatesSameRecord() {
        // Previously inactive in DB: repo2 and copy2
        BackupRepository repo2 = createRepo("lib-2", "Disk2", 2000L, 1000L, false, BackupRepositoryStatus.OFFLINE);
        UUID originalRepoId = repo2.getId();
        when(repositories.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenantId, connectionId, "lib-2"))
                .thenReturn(Optional.of(repo2));
        when(repositories.findByTenantIdAndProviderConnectionIdAndProviderName(tenantId, connectionId, "COMMVAULT"))
                .thenReturn(List.of(repo2));

        CommvaultStoragePolicyCopy copy2 = createCopy("p2", "Policy2", "c2", "Copy2", false);
        UUID originalCopyId = copy2.getId();
        when(copies.findByTenantIdAndProviderConnectionIdAndPolicyIdAndCopyId(tenantId, connectionId, "p2", "c2"))
                .thenReturn(Optional.of(copy2));
        when(copies.findByTenantIdAndProviderConnectionId(tenantId, connectionId))
                .thenReturn(List.of(copy2));

        // Provider now returns lib-2 and p2:c2
        var snapshot = new CommvaultStorageCatalog.Catalog(
                List.of(new CommvaultStorageCatalog.Library("lib-2", "Disk2", BackupRepositoryType.LOCAL, BackupRepositoryStatus.ONLINE, 2000L, 1000L)),
                List.of(new CommvaultStorageCatalog.PolicyCopy("p2", "Policy2", "c2", "Copy2", "lib-2", "Disk2", "MA1", 30)),
                1,
                List.of()
        );
        when(catalog.fetch(connectionId)).thenReturn(snapshot);

        service.sync(connectionId);

        // repo2 reactivated on the SAME record (idempotency)
        assertTrue(repo2.isActive());
        assertEquals(BackupRepositoryStatus.ONLINE, repo2.getStatus());
        assertEquals(originalRepoId, repo2.getId());

        // copy2 reactivated on the SAME record (idempotency)
        assertTrue(copy2.isActive());
        assertEquals(originalCopyId, copy2.getId());
    }

    @Test
    void sync_manual_whenWarningsPresent_doesNotCreateUpdateOrPruneAndLeavesDbUnchanged() {
        // Initial DB state: repo1 and repo2 are active, copy1 and copy2 are active
        BackupRepository repo1 = createRepo("lib-1", "Disk1", 1000L, 500L, true, BackupRepositoryStatus.ONLINE);
        BackupRepository repo2 = createRepo("lib-2", "Disk2", 2000L, 1000L, true, BackupRepositoryStatus.ONLINE);
        CommvaultStoragePolicyCopy copy1 = createCopy("p1", "Policy1", "c1", "Copy1", true);
        CommvaultStoragePolicyCopy copy2 = createCopy("p2", "Policy2", "c2", "Copy2", true);

        when(repositories.findByTenantIdAndProviderConnectionIdAndProviderObjectId(tenantId, connectionId, "lib-1"))
                .thenReturn(Optional.of(repo1));
        when(repositories.findByTenantIdAndProviderConnectionIdAndProviderName(tenantId, connectionId, "COMMVAULT"))
                .thenReturn(List.of(repo1, repo2));
        when(copies.findByTenantIdAndProviderConnectionId(tenantId, connectionId))
                .thenReturn(List.of(copy1, copy2));

        // Provider returns a snapshot with altered capacity for lib-1, omits lib-2, but has warnings
        var snapshot = new CommvaultStorageCatalog.Catalog(
                List.of(new CommvaultStorageCatalog.Library("lib-1", "AlteredDisk1", BackupRepositoryType.LOCAL, BackupRepositoryStatus.WARNING, 9999L, 8888L)),
                List.of(), // Omits copies
                0,
                List.of("Storage policy list unavailable; libraries were still synced.")
        );
        when(catalog.fetch(connectionId)).thenReturn(snapshot);

        // Manual sync must throw IllegalStateException
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.sync(connectionId));
        assertTrue(ex.getMessage().contains("Storage sync incomplete"));

        // Crucial: no DB transaction was committed, no entities were created, updated, or marked inactive!
        verify(repositories, never()).save(any());
        verify(copies, never()).save(any());

        // Verify existing entities in memory/DB were completely untouched
        assertEquals(1000L, repo1.getCapacityBytes(), "repo1 capacity must remain unchanged");
        assertEquals(500L, repo1.getUsedBytes(), "repo1 usedBytes must remain unchanged");
        assertEquals(BackupRepositoryStatus.ONLINE, repo1.getStatus(), "repo1 status must remain unchanged");
        assertTrue(repo1.isActive(), "repo1 must remain active");

        assertEquals(2000L, repo2.getCapacityBytes(), "repo2 capacity must remain unchanged");
        assertEquals(BackupRepositoryStatus.ONLINE, repo2.getStatus(), "repo2 status must remain unchanged");
        assertTrue(repo2.isActive(), "repo2 must NOT be marked inactive when warnings exist");

        assertTrue(copy1.isActive(), "copy1 must remain active");
        assertTrue(copy2.isActive(), "copy2 must NOT be marked inactive when warnings exist");

        // Lease recorded failure with the incomplete error, never success
        verify(lease).recordResult(any(), eq(false), contains("Storage sync failed: Storage sync incomplete"));
        verify(lease, never()).recordResult(any(), eq(true), any());
    }

    @Test
    void sync_scheduled_whenWarningsPresent_doesNotCreateUpdateOrPruneAndLeavesDbUnchanged() {
        BackupRepository repo1 = createRepo("lib-1", "Disk1", 1000L, 500L, true, BackupRepositoryStatus.ONLINE);
        BackupRepository repo2 = createRepo("lib-2", "Disk2", 2000L, 1000L, true, BackupRepositoryStatus.ONLINE);
        CommvaultStoragePolicyCopy copy1 = createCopy("p1", "Policy1", "c1", "Copy1", true);

        // Snapshot has warnings (e.g. skipped library, missing copy details)
        var snapshot = new CommvaultStorageCatalog.Catalog(
                List.of(new CommvaultStorageCatalog.Library("lib-1", "Disk1", BackupRepositoryType.LOCAL, BackupRepositoryStatus.ONLINE, 1000L, 500L)),
                List.of(),
                1,
                List.of("Library 108 details unavailable; capacity was not imported.")
        );
        when(catalog.fetch(connectionId)).thenReturn(snapshot);

        // Scheduled sync must throw IllegalStateException before importCatalog
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.syncForScheduler(connection, lease));
        assertTrue(ex.getMessage().contains("Storage sync incomplete"));

        // No DB save or prune calls
        verify(repositories, never()).save(any());
        verify(copies, never()).save(any());

        // Entities remain completely unchanged
        assertTrue(repo1.isActive());
        assertEquals(BackupRepositoryStatus.ONLINE, repo1.getStatus());
        assertEquals(1000L, repo1.getCapacityBytes());
        assertTrue(repo2.isActive(), "repo2 must remain active");
        assertTrue(copy1.isActive(), "copy1 must remain active");
    }

    @Test
    void sync_enforcesTenantIsolation_neverAffectsOtherTenantsOrOtherConnections() {
        // Managed repo for this tenant and connection
        BackupRepository myRepo = createRepo("lib-1", "Disk1", 1000L, 500L, true, BackupRepositoryStatus.ONLINE);
        when(repositories.findByTenantIdAndProviderConnectionIdAndProviderName(tenantId, connectionId, "COMMVAULT"))
                .thenReturn(List.of(myRepo));

        // Another tenant's repo (should never be touched)
        BackupRepository otherTenantRepo = createRepo("lib-1", "OtherDisk", 5000L, 2000L, true, BackupRepositoryStatus.ONLINE);

        // Clean snapshot without warnings: lib-1 is omitted, so myRepo should be deactivated
        var snapshot = new CommvaultStorageCatalog.Catalog(List.of(), List.of(), 0, List.of());
        when(catalog.fetch(connectionId)).thenReturn(snapshot);

        service.sync(connectionId);

        // myRepo is deactivated
        assertFalse(myRepo.isActive());
        assertEquals(BackupRepositoryStatus.OFFLINE, myRepo.getStatus());

        // otherTenantRepo is completely untouched
        assertTrue(otherTenantRepo.isActive());
        assertEquals(BackupRepositoryStatus.ONLINE, otherTenantRepo.getStatus());

        // Verification: queries strictly isolated to tenantId and connectionId
        verify(repositories).findByTenantIdAndProviderConnectionIdAndProviderName(eq(tenantId), eq(connectionId), eq("COMMVAULT"));
        verify(copies).findByTenantIdAndProviderConnectionId(eq(tenantId), eq(connectionId));
        verify(repositories, never()).findByTenantIdAndProviderConnectionIdAndProviderName(eq("tenant-2"), any(), any());
    }

    private BackupRepository createRepo(String objectId, String name, Long cap, Long used, boolean active, BackupRepositoryStatus status) {
        BackupRepository r = new BackupRepository();
        try {
            var idField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(r, UUID.randomUUID());
            var tenantField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("tenantId");
            tenantField.setAccessible(true);
            tenantField.set(r, tenantId);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        r.setProviderConnectionId(connectionId);
        r.setProviderName("COMMVAULT");
        r.setProviderObjectId(objectId);
        r.setName(name);
        r.setType(BackupRepositoryType.LOCAL);
        r.setStatus(status);
        r.setCapacityBytes(cap);
        r.setUsedBytes(used);
        r.setActive(active);
        return r;
    }

    private CommvaultStoragePolicyCopy createCopy(String policyId, String policyName, String copyId, String copyName, boolean active) {
        CommvaultStoragePolicyCopy c = new CommvaultStoragePolicyCopy();
        try {
            var idField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(c, UUID.randomUUID());
            var tenantField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("tenantId");
            tenantField.setAccessible(true);
            tenantField.set(c, tenantId);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        c.setProviderConnectionId(connectionId);
        c.setPolicyId(policyId);
        c.setPolicyName(policyName);
        c.setCopyId(copyId);
        c.setCopyName(copyName);
        c.setLastSyncedAt(Instant.now());
        c.setActive(active);
        return c;
    }
}
