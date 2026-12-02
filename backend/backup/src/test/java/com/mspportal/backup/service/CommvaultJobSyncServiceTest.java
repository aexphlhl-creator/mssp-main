package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultJobSyncResponse;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CommvaultJobSyncServiceTest {

    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private final CommvaultClient commvault = mock(CommvaultClient.class);
    private final CommvaultJobImporter importer = mock(CommvaultJobImporter.class);
    private final CommvaultSyncLock syncLock = mock(CommvaultSyncLock.class);
    private CommvaultJobSyncService service;

    @BeforeEach
    void setUp() {
        service = new CommvaultJobSyncService(connections, commvault, importer, syncLock);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void sync_whenAnotherSyncHoldsLease_throwsConflict409() {
        UUID connId = UUID.randomUUID();
        String tenantId = "tenant-1";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = connection(connId, tenantId);
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        // When lease contention occurs, syncLock throws 409
        when(syncLock.acquireOrConflict(connId))
                .thenThrow(ApiException.conflict("A sync is already in progress for this Commvault connection"));

        ApiException ex = assertThrows(ApiException.class, () -> service.sync(connId));
        assertEquals(409, ex.getStatus());
        assertTrue(ex.getMessage().contains("already in progress"));
    }

    @Test
    void sync_whenDbLockContentionOccurs_throwsConflict409() {
        UUID connId = UUID.randomUUID();
        String tenantId = "tenant-1";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = connection(connId, tenantId);
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);
        when(syncLock.acquireOrConflict(connId)).thenReturn(lease);

        // Simulate DB lock contention during fetchAndImport / importer
        when(commvault.listClients(connId)).thenThrow(new CannotAcquireLockException("Lock wait timeout"));

        ApiException ex = assertThrows(ApiException.class, () -> service.sync(connId));
        assertEquals(409, ex.getStatus(), "DB lock contention must translate to 409 Conflict instead of 500");
        assertTrue(ex.getMessage().contains("already in progress"));
        verify(lease).recordResult(any(), eq(false), contains("lock contention"));
    }

    @Test
    void sync_whenPessimisticLockingFails_throwsConflict409() {
        UUID connId = UUID.randomUUID();
        String tenantId = "tenant-1";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = connection(connId, tenantId);
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);
        when(syncLock.acquireOrConflict(connId)).thenReturn(lease);

        when(commvault.listClients(connId)).thenThrow(new PessimisticLockingFailureException("Row is locked"));

        ApiException ex = assertThrows(ApiException.class, () -> service.sync(connId));
        assertEquals(409, ex.getStatus(), "Pessimistic lock failure must translate to 409 Conflict");
        assertTrue(ex.getMessage().contains("already in progress"));
        verify(lease).recordResult(any(), eq(false), contains("Row is locked"));
    }

    @Test
    void sync_whenClientPaginationFailsMidWay_abortsBeforeImportAndRecordsFailure() {
        UUID connId = UUID.randomUUID();
        String tenantId = "tenant-1";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = connection(connId, tenantId);
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);
        when(syncLock.acquireOrConflict(connId)).thenReturn(lease);

        when(commvault.listClients(connId)).thenReturn(List.of(
                new com.mspportal.backup.dto.CommvaultClientResponse("c1", "client-1", "Client 1", "host-1", "guid-1")));

        // Simulate page failure mid-way during pagination
        when(commvault.listAllBackupJobs(eq(connId), eq("c1"), any()))
                .thenThrow(new IllegalStateException("Commvault Job API returned HTTP 500 on page 2"));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.sync(connId));
        assertTrue(ex.getMessage().contains("HTTP 500 on page 2"));

        // Crucial verification: importer must NEVER be called if any page failed
        verify(importer, never()).importJobs(any(), any(), any(), anyInt(), any());

        // Lease must record failure, never success
        verify(lease).recordResult(any(), eq(false), contains("HTTP 500 on page 2"));
        verify(lease, never()).recordResult(any(), eq(true), any());
    }

    @Test
    void sync_whenAllPagesFetchSuccessfully_importsJobsAndRecordsSuccess() {
        UUID connId = UUID.randomUUID();
        String tenantId = "tenant-1";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = connection(connId, tenantId);
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);
        when(syncLock.acquireOrConflict(connId)).thenReturn(lease);
        when(lease.recordResult(any(), eq(true), isNull())).thenReturn(1);

        when(commvault.listClients(connId)).thenReturn(List.of(
                new com.mspportal.backup.dto.CommvaultClientResponse("c1", "client-1", "Client 1", "host-1", "guid-1")));

        when(commvault.listAllBackupJobs(eq(connId), eq("c1"), any()))
                .thenReturn(new com.mspportal.backup.dto.CommvaultBackupJobsResponse(2, List.of(
                        new com.mspportal.backup.dto.CommvaultBackupJobResponse("10", "c1", "s1", "sub-1", "Completed", "Full",
                                java.time.Instant.now(), 60L, 100d, 1000L, 1000L, 0L))));

        when(importer.importJobs(eq(tenantId), eq(connId), any(), eq(0), eq(lease)))
                .thenReturn(new CommvaultJobSyncResponse(1, 1, 0, 1, 0, 0));

        CommvaultJobSyncResponse res = service.sync(connId);
        assertNotNull(res);
        assertEquals(1, res.clientsSynced());

        // Importer called after all pages collected
        verify(importer, times(1)).importJobs(eq(tenantId), eq(connId), any(), eq(0), eq(lease));
        // Lease recorded success
        verify(lease).recordResult(any(), eq(true), isNull());
    }

    @Test
    void sync_refusesDifferentTenant() {
        UUID connId = UUID.randomUUID();
        TenantContext.setCurrentTenant("tenant-A");

        ProviderConnection conn = connection(connId, "tenant-B");
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        ApiException ex = assertThrows(ApiException.class, () -> service.sync(connId));
        assertEquals(403, ex.getStatus());
        verifyNoInteractions(syncLock);
    }

    private static ProviderConnection connection(UUID id, String tenantId) {
        ProviderConnection c = new ProviderConnection();
        try {
            var idField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("id");
            idField.setAccessible(true);
            idField.set(c, id);
            var tenantField = com.mspportal.common.entity.BaseTenantEntity.class.getDeclaredField("tenantId");
            tenantField.setAccessible(true);
            tenantField.set(c, tenantId);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
        c.setProviderType(ProviderType.BACKUP);
        c.setProviderName("COMMVAULT");
        c.setEnabled(true);
        return c;
    }
}
