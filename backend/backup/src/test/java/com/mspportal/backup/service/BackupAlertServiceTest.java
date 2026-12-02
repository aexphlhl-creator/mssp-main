package com.mspportal.backup.service;

import com.mspportal.backup.dto.BackupAlertResponse;
import com.mspportal.backup.entity.BackupAlert;
import com.mspportal.backup.enums.BackupAlertSeverity;
import com.mspportal.backup.enums.BackupAlertStatus;
import com.mspportal.backup.repository.BackupAlertRepository;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.domain.Specification;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class BackupAlertServiceTest {

    private final BackupAlertRepository alertRepository = mock(BackupAlertRepository.class);
    private final BackupServiceHelper helper = mock(BackupServiceHelper.class);

    private BackupAlertService service;

    @BeforeEach
    void setUp() {
        service = new BackupAlertService(alertRepository, helper);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private BackupAlert createAlert(UUID id, String tenantId, BackupAlertStatus status) {
        BackupAlert alert = new BackupAlert();
        alert.setId(id);
        alert.setTenantId(tenantId);
        alert.setTitle("Test Backup Failure");
        alert.setMessage("Storage full");
        alert.setSeverity(BackupAlertSeverity.CRITICAL);
        alert.setStatus(status);
        alert.setCreatedAt(Instant.parse("2026-11-05T00:00:00Z"));
        alert.setResolvedAt(null);
        return alert;
    }

    @Test
    void getAlert_tenantA_cannotViewTenantBAlert() {
        UUID alertBId = UUID.randomUUID();
        BackupAlert alertB = createAlert(alertBId, "tenant-B", BackupAlertStatus.OPEN);
        when(alertRepository.findById(alertBId)).thenReturn(Optional.of(alertB));

        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(false);

        ApiException ex = assertThrows(ApiException.class, () -> service.getAlert(alertBId, null));
        assertEquals(403, ex.getStatus());
        assertEquals("Alert belongs to another tenant", ex.getMessage());
    }

    @Test
    void getAlert_tenantA_cannotViewTenantBAlert_evenIfPassingRequestedTenantB() {
        UUID alertBId = UUID.randomUUID();
        BackupAlert alertB = createAlert(alertBId, "tenant-B", BackupAlertStatus.OPEN);
        when(alertRepository.findById(alertBId)).thenReturn(Optional.of(alertB));

        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(false);

        // Customer user cannot impersonate, requestedTenantId is ignored
        ApiException ex = assertThrows(ApiException.class, () -> service.getAlert(alertBId, "tenant-B"));
        assertEquals(403, ex.getStatus());
        assertEquals("Alert belongs to another tenant", ex.getMessage());
    }

    @Test
    void acknowledgeAlert_tenantA_cannotAcknowledgeTenantBAlert_andDataNotModified() {
        UUID alertBId = UUID.randomUUID();
        BackupAlert alertB = createAlert(alertBId, "tenant-B", BackupAlertStatus.OPEN);
        when(alertRepository.findById(alertBId)).thenReturn(Optional.of(alertB));

        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(false);
        when(helper.isCustomerAdmin()).thenReturn(true);

        ApiException ex = assertThrows(ApiException.class, () -> service.acknowledgeAlert(alertBId, null));
        assertEquals(403, ex.getStatus());
        assertEquals("Alert belongs to another tenant", ex.getMessage());

        // Verify alert repository save is NEVER called and alertB remains OPEN
        verify(alertRepository, never()).save(any());
        assertEquals(BackupAlertStatus.OPEN, alertB.getStatus());
        assertNull(alertB.getResolvedAt());
    }

    @Test
    void resolveAlert_tenantA_cannotResolveTenantBAlert_andDataNotModified() {
        UUID alertBId = UUID.randomUUID();
        BackupAlert alertB = createAlert(alertBId, "tenant-B", BackupAlertStatus.OPEN);
        when(alertRepository.findById(alertBId)).thenReturn(Optional.of(alertB));

        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(false);
        when(helper.isCustomerAdmin()).thenReturn(true);

        ApiException ex = assertThrows(ApiException.class, () -> service.resolveAlert(alertBId, null));
        assertEquals(403, ex.getStatus());
        assertEquals("Alert belongs to another tenant", ex.getMessage());

        // Verify alert repository save is NEVER called and alertB remains OPEN
        verify(alertRepository, never()).save(any());
        assertEquals(BackupAlertStatus.OPEN, alertB.getStatus());
        assertNull(alertB.getResolvedAt());
    }

    @Test
    void platformAdmin_withTenantAContext_cannotAccessTenantBAlert() {
        UUID alertBId = UUID.randomUUID();
        BackupAlert alertB = createAlert(alertBId, "tenant-B", BackupAlertStatus.OPEN);
        when(alertRepository.findById(alertBId)).thenReturn(Optional.of(alertB));

        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(true);

        // Platform user active tenant context is tenant-A
        ApiException getEx = assertThrows(ApiException.class, () -> service.getAlert(alertBId, "tenant-A"));
        assertEquals(403, getEx.getStatus());
        assertEquals("Alert belongs to another tenant", getEx.getMessage());

        ApiException ackEx = assertThrows(ApiException.class, () -> service.acknowledgeAlert(alertBId, "tenant-A"));
        assertEquals(403, ackEx.getStatus());

        ApiException resEx = assertThrows(ApiException.class, () -> service.resolveAlert(alertBId, "tenant-A"));
        assertEquals(403, resEx.getStatus());

        verify(alertRepository, never()).save(any());
        assertEquals(BackupAlertStatus.OPEN, alertB.getStatus());
    }

    @Test
    void platformAdmin_parameterMismatchWithActiveTenantContext_isForbidden() {
        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(true);

        // Active context is tenant-A, but caller passed requestedTenantId = "tenant-B"
        ApiException ex = assertThrows(ApiException.class, () -> service.getAlert(UUID.randomUUID(), "tenant-B"));
        assertEquals(403, ex.getStatus());
        assertEquals("Tenant parameter mismatch with active tenant context", ex.getMessage());
        verify(alertRepository, never()).findById(any());
    }

    @Test
    void nonPlatformUser_withoutTenantContext_isForbidden() {
        UUID alertBId = UUID.randomUUID();
        BackupAlert alertB = createAlert(alertBId, "tenant-B", BackupAlertStatus.OPEN);
        when(alertRepository.findById(alertBId)).thenReturn(Optional.of(alertB));

        TenantContext.clear();
        when(helper.isPlatformUser()).thenReturn(false);

        ApiException ex = assertThrows(ApiException.class, () -> service.getAlert(alertBId, null));
        assertEquals(403, ex.getStatus());
        assertEquals("No active tenant context", ex.getMessage());
    }

    @Test
    void platformAdmin_withoutTenantContext_canAccessAnyAlert() {
        UUID alertBId = UUID.randomUUID();
        BackupAlert alertB = createAlert(alertBId, "tenant-B", BackupAlertStatus.OPEN);
        when(alertRepository.findById(alertBId)).thenReturn(Optional.of(alertB));
        when(alertRepository.save(any(BackupAlert.class))).thenAnswer(inv -> inv.getArgument(0));

        TenantContext.clear();
        when(helper.isPlatformUser()).thenReturn(true);

        BackupAlertResponse response = service.getAlert(alertBId, null);
        assertNotNull(response);
        assertEquals(alertBId, response.getId());
        assertEquals("tenant-B", response.getTenantId());

        BackupAlertResponse ackResponse = service.acknowledgeAlert(alertBId, null);
        assertEquals(BackupAlertStatus.ACKNOWLEDGED, ackResponse.getStatus());
        verify(alertRepository, times(1)).save(alertB);

        BackupAlertResponse resResponse = service.resolveAlert(alertBId, null);
        assertEquals(BackupAlertStatus.RESOLVED, resResponse.getStatus());
        assertNotNull(resResponse.getResolvedAt());
        verify(alertRepository, times(2)).save(alertB);
    }

    @Test
    void sameTenant_validAccessAllowed() {
        UUID alertAId = UUID.randomUUID();
        BackupAlert alertA = createAlert(alertAId, "tenant-A", BackupAlertStatus.OPEN);
        when(alertRepository.findById(alertAId)).thenReturn(Optional.of(alertA));
        when(alertRepository.save(any(BackupAlert.class))).thenAnswer(inv -> inv.getArgument(0));

        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(false);
        when(helper.isCustomerAdmin()).thenReturn(true);

        // 1. Get alert succeeds
        BackupAlertResponse getRes = service.getAlert(alertAId, null);
        assertEquals(alertAId, getRes.getId());
        assertEquals("tenant-A", getRes.getTenantId());
        assertEquals(BackupAlertStatus.OPEN, getRes.getStatus());

        // 2. Acknowledge alert succeeds and updates status
        BackupAlertResponse ackRes = service.acknowledgeAlert(alertAId, null);
        assertEquals(BackupAlertStatus.ACKNOWLEDGED, ackRes.getStatus());
        verify(alertRepository, times(1)).save(alertA);

        // 3. Resolve alert succeeds and updates status and resolvedAt
        BackupAlertResponse resRes = service.resolveAlert(alertAId, null);
        assertEquals(BackupAlertStatus.RESOLVED, resRes.getStatus());
        assertNotNull(resRes.getResolvedAt());
        verify(alertRepository, times(2)).save(alertA);
    }

    @Test
    void listAlerts_andSummary_executeWithoutHelperTenantMutation() {
        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(false);

        BackupAlert alert = createAlert(UUID.randomUUID(), "tenant-A", BackupAlertStatus.OPEN);
        when(alertRepository.findAll(any(Specification.class), any(PageRequest.class)))
                .thenReturn(new PageImpl<>(List.of(alert)));
        when(alertRepository.findByTenantId("tenant-A")).thenReturn(List.of(alert));
        when(alertRepository.findAll()).thenReturn(List.of(alert));

        Page<BackupAlertResponse> page = service.listAlerts(null, PageRequest.of(0, 10), null, null, null);
        assertEquals(1, page.getTotalElements());

        BackupAlertSummary summary = service.getSummary(null);
        assertEquals(1L, summary.getTotal());
        assertEquals(1L, summary.getOpen());

        // Ensure helper.withTenantImpersonationResult was never called
        verify(helper, never()).withTenantImpersonationResult(any(), any());
        assertEquals("tenant-A", TenantContext.getCurrentTenant());
    }

    @Test
    void routineAlert_cannotBeAcknowledgedOrResolved_throwsBadRequest() {
        UUID alertId = UUID.randomUUID();
        BackupAlert routineAlert = createAlert(alertId, "tenant-A", BackupAlertStatus.OPEN);
        routineAlert.setActionable(false); // Routine notification

        when(alertRepository.findById(alertId)).thenReturn(Optional.of(routineAlert));
        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(false);
        when(helper.isCustomerAdmin()).thenReturn(true);

        ApiException ackEx = assertThrows(ApiException.class, () -> service.acknowledgeAlert(alertId, null));
        assertEquals(400, ackEx.getStatus());
        assertEquals("Routine alerts cannot be acknowledged or resolved", ackEx.getMessage());

        ApiException resEx = assertThrows(ApiException.class, () -> service.resolveAlert(alertId, null));
        assertEquals(400, resEx.getStatus());
        assertEquals("Routine alerts cannot be acknowledged or resolved", resEx.getMessage());

        verify(alertRepository, never()).save(any());
    }

    @Test
    void getSummary_tenantScope_calculatesDistinctAffectedClientsAndKPIs() {
        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(false);

        UUID conn1 = UUID.randomUUID();
        // 3 actionable OPEN alerts on "zabbix-vm"
        BackupAlert a1 = createAlert(UUID.randomUUID(), "tenant-A", BackupAlertStatus.OPEN);
        a1.setProviderConnectionId(conn1);
        a1.setClientName("zabbix-vm");
        a1.setActionable(true);
        a1.setSeverity(BackupAlertSeverity.WARNING);

        BackupAlert a2 = createAlert(UUID.randomUUID(), "tenant-A", BackupAlertStatus.OPEN);
        a2.setProviderConnectionId(conn1);
        a2.setClientName("zabbix-vm");
        a2.setActionable(true);
        a2.setSeverity(BackupAlertSeverity.WARNING);

        BackupAlert a3 = createAlert(UUID.randomUUID(), "tenant-A", BackupAlertStatus.OPEN);
        a3.setProviderConnectionId(conn1);
        a3.setClientName("zabbix-vm");
        a3.setActionable(true);
        a3.setSeverity(BackupAlertSeverity.WARNING);

        // 2 actionable OPEN alerts on "Trung-VM-Zabbix"
        BackupAlert a4 = createAlert(UUID.randomUUID(), "tenant-A", BackupAlertStatus.OPEN);
        a4.setProviderConnectionId(conn1);
        a4.setClientName("Trung-VM-Zabbix");
        a4.setActionable(true);
        a4.setSeverity(BackupAlertSeverity.WARNING);

        BackupAlert a5 = createAlert(UUID.randomUUID(), "tenant-A", BackupAlertStatus.OPEN);
        a5.setProviderConnectionId(conn1);
        a5.setClientName("Trung-VM-Zabbix");
        a5.setActionable(true);
        a5.setSeverity(BackupAlertSeverity.WARNING);

        // 2 routine alerts
        BackupAlert r1 = createAlert(UUID.randomUUID(), "tenant-A", BackupAlertStatus.OPEN);
        r1.setActionable(false);
        r1.setSeverity(BackupAlertSeverity.INFO);

        BackupAlert r2 = createAlert(UUID.randomUUID(), "tenant-A", BackupAlertStatus.OPEN);
        r2.setActionable(false);
        r2.setSeverity(BackupAlertSeverity.INFO);

        // 1 resolved actionable alert
        BackupAlert res1 = createAlert(UUID.randomUUID(), "tenant-A", BackupAlertStatus.RESOLVED);
        res1.setActionable(true);
        res1.setSeverity(BackupAlertSeverity.WARNING);

        when(alertRepository.findByTenantId("tenant-A")).thenReturn(List.of(a1, a2, a3, a4, a5, r1, r2, res1));

        BackupAlertSummary summary = service.getSummary(null);

        assertEquals(8, summary.getTotal());
        assertEquals(5, summary.getOpen(), "Must count 5 OPEN actionable alerts");
        assertEquals(1, summary.getResolved(), "Must count 1 RESOLVED actionable alert");
        assertEquals(5, summary.getWarning(), "Must count 5 WARNING actionable alerts");
        assertEquals(0, summary.getCritical(), "Must count 0 CRITICAL alerts");
        assertEquals(2, summary.getRoutine(), "Must count 2 routine alerts");
        assertEquals(2, summary.getAffectedClients(), "Must count exactly 2 distinct affected clients (zabbix-vm and Trung-VM-Zabbix)");
    }

    @Test
    void getAlert_notFound_throws404() {
        UUID missingId = UUID.randomUUID();
        when(alertRepository.findById(missingId)).thenReturn(Optional.empty());

        TenantContext.setCurrentTenant("tenant-A");
        when(helper.isPlatformUser()).thenReturn(false);

        ApiException ex = assertThrows(ApiException.class, () -> service.getAlert(missingId, null));
        assertEquals(404, ex.getStatus());
        assertEquals("Alert not found", ex.getMessage());
    }

    @Test
    void customerUser_withoutAdminRole_cannotAcknowledgeOrResolve() {
        UUID alertAId = UUID.randomUUID();

        when(helper.isPlatformUser()).thenReturn(false);
        when(helper.isCustomerAdmin()).thenReturn(false);

        ApiException ackEx = assertThrows(ApiException.class, () -> service.acknowledgeAlert(alertAId, null));
        assertEquals(403, ackEx.getStatus());
        assertEquals("Customer users cannot acknowledge alerts", ackEx.getMessage());

        ApiException resEx = assertThrows(ApiException.class, () -> service.resolveAlert(alertAId, null));
        assertEquals(403, resEx.getStatus());
        assertEquals("Customer users cannot resolve alerts", resEx.getMessage());

        verify(alertRepository, never()).findById(any());
        verify(alertRepository, never()).save(any());
    }
}
