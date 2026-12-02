package com.mspportal.backup.service;

import com.mspportal.backup.dto.CommvaultAlertSyncResponse;
import com.mspportal.backup.dto.CommvaultAlertsSnapshot;
import com.mspportal.backup.provider.CommvaultClient;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CommvaultAlertSyncServiceTest {

    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private final CommvaultClient commvault = mock(CommvaultClient.class);
    private final CommvaultAlertImporter importer = mock(CommvaultAlertImporter.class);
    private final CommvaultSyncLock syncLock = mock(CommvaultSyncLock.class);
    private CommvaultAlertSyncService service;

    @BeforeEach
    void setUp() {
        service = new CommvaultAlertSyncService(connections, commvault, importer, syncLock);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void sync_whenAnotherSyncHoldsLease_throwsConflict409_andDoesNotRecordFailure() {
        UUID connId = UUID.randomUUID();
        String tenantId = "tenant-1";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = connection(connId, tenantId);
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        // When lease contention occurs before acquiring lease, acquireOrConflict throws 409
        when(syncLock.acquireOrConflict(connId))
                .thenThrow(ApiException.conflict("A sync is already in progress for this Commvault connection"));

        ApiException ex = assertThrows(ApiException.class, () -> service.sync(connId));
        assertEquals(409, ex.getStatus());
        assertTrue(ex.getMessage().contains("already in progress"));

        // Crucial: no lease was acquired, so importer and lease recordResult must never be called
        verifyNoInteractions(commvault, importer);
        verify(connections, never()).recordSyncResultWithLease(any(), any(), anyBoolean(), any());
    }

    @Test
    void sync_whenSnapshotIncomplete_throwsConflict409_andRecordsFailureOnLease() {
        UUID connId = UUID.randomUUID();
        String tenantId = "tenant-1";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = connection(connId, tenantId);
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);
        when(syncLock.acquireOrConflict(connId)).thenReturn(lease);
        when(lease.isLost()).thenReturn(false);

        CommvaultAlertsSnapshot incompleteSnapshot = new CommvaultAlertsSnapshot(15, 9, List.of());
        when(commvault.fetchAlertsSnapshotForSync(connId)).thenReturn(incompleteSnapshot);

        // Importer throws 409 due to incomplete snapshot
        when(importer.importAlerts(eq(tenantId), eq(connId), eq(incompleteSnapshot), eq(lease)))
                .thenThrow(ApiException.conflict(
                        "Sync incomplete: Commvault returned partial alerts snapshot (15 expected, 9 received). Aborting sync to preserve existing data."));

        ApiException ex = assertThrows(ApiException.class, () -> service.sync(connId));
        assertEquals(409, ex.getStatus());
        assertTrue(ex.getMessage().contains("Sync incomplete: Commvault returned partial alerts snapshot"));

        // Crucial distinction: lease was acquired, so failure must be recorded on connection status
        verify(lease).recordResult(any(), eq(false), contains("Sync incomplete"));
        verify(lease, never()).recordResult(any(), eq(true), any());
        verify(lease).close();
    }

    @Test
    void sync_whenLeaseLostMidWayThroughImport_throwsConflict409_andDoesNotRecordSuccess() {
        UUID connId = UUID.randomUUID();
        String tenantId = "tenant-1";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = connection(connId, tenantId);
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);
        when(syncLock.acquireOrConflict(connId)).thenReturn(lease);

        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(5, 5, List.of());
        when(commvault.fetchAlertsSnapshotForSync(connId)).thenReturn(snapshot);

        // Importer throws because lease was lost mid-way
        when(importer.importAlerts(eq(tenantId), eq(connId), eq(snapshot), eq(lease))).thenAnswer(inv -> {
            when(lease.isLost()).thenReturn(true);
            throw ApiException.conflict("Sync lease was lost or expired for connection: " + connId);
        });

        ApiException ex = assertThrows(ApiException.class, () -> service.sync(connId));
        assertEquals(409, ex.getStatus());
        assertTrue(ex.getMessage().contains("Sync lease was lost or expired"));

        // Must never record success
        verify(lease, never()).recordResult(any(), eq(true), any());
        // Since lease is marked lost, dead token cannot record failure to DB either
        verify(lease, never()).recordResult(any(), eq(false), any());
        verify(lease).close();
    }

    @Test
    void sync_whenSuccessful_importsAlertsAndRecordsSuccess() {
        UUID connId = UUID.randomUUID();
        String tenantId = "tenant-1";
        TenantContext.setCurrentTenant(tenantId);

        ProviderConnection conn = connection(connId, tenantId);
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);
        when(syncLock.acquireOrConflict(connId)).thenReturn(lease);
        when(lease.isLost()).thenReturn(false);
        when(lease.recordResult(any(), eq(true), isNull())).thenReturn(1);

        CommvaultAlertsSnapshot snapshot = new CommvaultAlertsSnapshot(9, 9, List.of());
        when(commvault.fetchAlertsSnapshotForSync(connId)).thenReturn(snapshot);

        CommvaultAlertSyncResponse expectedResponse = new CommvaultAlertSyncResponse(9, 9, 5, 0, 4);
        when(importer.importAlerts(eq(tenantId), eq(connId), eq(snapshot), eq(lease))).thenReturn(expectedResponse);

        CommvaultAlertSyncResponse response = service.sync(connId);

        assertEquals(expectedResponse, response);
        verify(lease).recordResult(any(), eq(true), isNull());
        verify(lease, never()).recordResult(any(), eq(false), any());
        verify(lease).close();
    }

    @Test
    void sync_refusesDifferentTenant() {
        UUID connId = UUID.randomUUID();
        TenantContext.setCurrentTenant("tenant-A");

        ProviderConnection conn = connection(connId, "tenant-B");
        when(connections.findById(connId)).thenReturn(Optional.of(conn));

        ApiException ex = assertThrows(ApiException.class, () -> service.sync(connId));
        assertEquals(403, ex.getStatus());
        verifyNoInteractions(syncLock, commvault, importer);
    }

    @Test
    void syncForScheduler_requiresNonNullLease_throwsNpeWhenNull() {
        UUID connId = UUID.randomUUID();
        TenantContext.setCurrentTenant("tenant-A");

        ProviderConnection conn = connection(connId, "tenant-A");

        NullPointerException ex = assertThrows(NullPointerException.class,
                () -> service.syncForScheduler(conn, null));
        assertTrue(ex.getMessage().contains("Sync lease is required"));
        verifyNoInteractions(commvault, importer);
    }

    @Test
    void syncForScheduler_refusesDifferentTenant() {
        UUID connId = UUID.randomUUID();
        TenantContext.setCurrentTenant("tenant-A");

        ProviderConnection conn = connection(connId, "tenant-B");
        CommvaultSyncLock.Lease lease = mock(CommvaultSyncLock.Lease.class);

        ApiException ex = assertThrows(ApiException.class,
                () -> service.syncForScheduler(conn, lease));
        assertEquals(403, ex.getStatus());
        verifyNoInteractions(commvault, importer);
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
