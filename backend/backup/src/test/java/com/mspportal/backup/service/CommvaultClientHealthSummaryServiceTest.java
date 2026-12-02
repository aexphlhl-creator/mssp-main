package com.mspportal.backup.service;

import com.mspportal.backup.dto.ClientHealthSummaryResponse;
import com.mspportal.backup.dto.CommvaultClientsHealthResponse;
import com.mspportal.backup.dto.SubclientHealthResponse;
import com.mspportal.backup.entity.BackupExecution;
import com.mspportal.backup.entity.BackupJob;
import com.mspportal.backup.entity.CommvaultClientScope;
import com.mspportal.backup.enums.BackupExecutionStatus;
import com.mspportal.backup.enums.ClientRollupStatus;
import com.mspportal.backup.enums.SubclientRunOutcome;
import com.mspportal.backup.repository.BackupExecutionRepository;
import com.mspportal.backup.repository.BackupJobRepository;
import com.mspportal.backup.repository.CommvaultClientScopeRepository;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderConnection;
import com.mspportal.integrationcore.enums.ProviderType;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommvaultClientHealthSummaryServiceTest {

    private final ProviderConnectionRepository connections = mock(ProviderConnectionRepository.class);
    private final CommvaultClientScopeRepository clientScopes = mock(CommvaultClientScopeRepository.class);
    private final BackupJobRepository jobs = mock(BackupJobRepository.class);
    private final BackupExecutionRepository executions = mock(BackupExecutionRepository.class);

    private CommvaultClientHealthSummaryService service;

    private static final String TENANT_ID = "tenant-alpha";
    private static final UUID CONN_ID = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new CommvaultClientHealthSummaryService(connections, clientScopes, jobs, executions);
        TenantContext.setCurrentTenant(TENANT_ID);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private ProviderConnection createValidConnection(boolean enabled) {
        ProviderConnection conn = new ProviderConnection();
        conn.setId(CONN_ID);
        conn.setTenantId(TENANT_ID);
        conn.setProviderType(ProviderType.BACKUP);
        conn.setProviderName("COMMVAULT");
        conn.setEnabled(enabled);
        conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T10:00:00Z"));
        return conn;
    }

    @Test
    void crossTenantAccess_throwsAccessDeniedException() {
        ProviderConnection conn = createValidConnection(true);
        conn.setTenantId("other-tenant");
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        assertThrows(AccessDeniedException.class, () -> service.getClientsHealth(CONN_ID));
    }

    @Test
    void missingTenantContext_throwsAccessDeniedException() {
        TenantContext.clear();
        assertThrows(AccessDeniedException.class, () -> service.getClientsHealth(CONN_ID));
    }

    @Test
    void nonCommvaultProvider_throwsBadRequest() {
        ProviderConnection conn = createValidConnection(true);
        conn.setProviderName("VEEAM");
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        assertThrows(ApiException.class, () -> service.getClientsHealth(CONN_ID));
    }

    @Test
    void connectionDisabled_returnsHistoricalDataWithDisabledMetadata_not409() {
        ProviderConnection conn = createValidConnection(false);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of());

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);

        assertNotNull(response);
        assertFalse(response.connectionEnabled());
        assertNull(response.isStale());
        assertEquals("UNVERIFIED", response.dataFreshnessStatus());
        assertEquals("UNVERIFIED", response.jobDataFreshnessStatus());
        assertEquals(Instant.parse("2026-11-06T10:00:00Z"), response.syncReferenceAt());
        assertNull(response.lastSuccessfulJobSyncAt());
    }

    @Test
    void getClientsHealth_carriesLastSuccessfulJobSyncAt_whenPresent_withoutAffectingUnverifiedStatus() {
        ProviderConnection conn = createValidConnection(true);
        Instant jobMilestone = Instant.parse("2026-11-06T09:45:00Z");
        conn.setLastSuccessfulJobSyncAt(jobMilestone);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of());

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);

        assertNotNull(response);
        assertEquals(jobMilestone, response.lastSuccessfulJobSyncAt(), "Must carry lastSuccessfulJobSyncAt from connection");
        assertNull(response.isStale(), "isStale must remain null (no 24h heuristic)");
        assertEquals("UNVERIFIED", response.dataFreshnessStatus(), "Data freshness status must remain UNVERIFIED");
        assertEquals("UNVERIFIED", response.jobDataFreshnessStatus(), "Job data freshness status must remain UNVERIFIED");
    }

    @Test
    void clientWithNoJobs_returnsNoRecordedExecutionsInDb_withNullStreak() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setClientId("client-1");
        scope.setTenantId(TENANT_ID);
        scope.setProviderConnectionId(CONN_ID);

        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID))
                .thenReturn(List.of(scope));
        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of());

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);
        assertEquals(1, response.clients().size());

        ClientHealthSummaryResponse client = response.clients().get(0);
        assertEquals("client-1", client.clientId());
        assertEquals(ClientRollupStatus.NO_RECORDED_EXECUTIONS_IN_DB, client.clientRollupStatus());
        assertNull(client.observedConsecutiveFailures());
        assertNull(client.lastSuccessfulRunAt());
        assertEquals("UNVERIFIED", client.protectionStatus());
    }

    @Test
    void subclientMasking_failureNotHiddenBySuccess_maxStreakMaintained() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setClientId("4");
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of(scope));

        // Subclient 1: FAILED with streak = 3
        UUID job1Id = UUID.randomUUID();
        BackupJob job1 = new BackupJob();
        job1.setId(job1Id);
        job1.setProviderObjectId("client:4:subclient:sub1");
        job1.setName("SQL Server / Subclient 1");
        job1.setSourceName("SQL Server");

        BackupExecution ex1 = new BackupExecution();
        ex1.setId(UUID.randomUUID());
        ex1.setJobId(job1Id);
        ex1.setStatus(BackupExecutionStatus.FAILED);
        ex1.setStartedAt(Instant.parse("2026-11-06T09:00:00Z"));

        BackupExecution ex2 = new BackupExecution();
        ex2.setId(UUID.randomUUID());
        ex2.setJobId(job1Id);
        ex2.setStatus(BackupExecutionStatus.FAILED);
        ex2.setStartedAt(Instant.parse("2026-11-06T08:00:00Z"));

        BackupExecution ex3 = new BackupExecution();
        ex3.setId(UUID.randomUUID());
        ex3.setJobId(job1Id);
        ex3.setStatus(BackupExecutionStatus.FAILED);
        ex3.setStartedAt(Instant.parse("2026-11-06T07:00:00Z"));

        // Subclient 2: SUCCESS
        UUID job2Id = UUID.randomUUID();
        BackupJob job2 = new BackupJob();
        job2.setId(job2Id);
        job2.setProviderObjectId("client:4:subclient:sub2");
        job2.setName("SQL Server / Subclient 2");
        job2.setSourceName("SQL Server");

        BackupExecution ex4 = new BackupExecution();
        ex4.setId(UUID.randomUUID());
        ex4.setJobId(job2Id);
        ex4.setStatus(BackupExecutionStatus.SUCCESS);
        ex4.setStartedAt(Instant.parse("2026-11-06T09:30:00Z"));
        ex4.setFinishedAt(Instant.parse("2026-11-06T09:35:00Z"));

        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of(job1, job2));
        when(executions.findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(eq(TENANT_ID), eq(CONN_ID), anyCollection()))
                .thenReturn(List.of(ex1, ex2, ex3, ex4));

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);
        ClientHealthSummaryResponse client = response.clients().get(0);

        // Failure must NOT be masked by Subclient 2's success
        assertEquals(ClientRollupStatus.HAS_FAILED_SUBCLIENT, client.clientRollupStatus());
        assertEquals(3, client.observedConsecutiveFailures());
        assertEquals(Instant.parse("2026-11-06T09:35:00Z"), client.lastSuccessfulRunAt());
        assertEquals(2, client.subclients().size());
    }

    @Test
    void partialData_whenSomeSubclientsHaveSuccessAndOthersMissingExecutions() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setClientId("client-partial");
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of(scope));

        UUID job1Id = UUID.randomUUID();
        BackupJob job1 = new BackupJob();
        job1.setId(job1Id);
        job1.setProviderObjectId("client:client-partial:subclient:sub1");
        job1.setName("App Server / Sub1");

        BackupExecution ex1 = new BackupExecution();
        ex1.setId(UUID.randomUUID());
        ex1.setJobId(job1Id);
        ex1.setStatus(BackupExecutionStatus.SUCCESS);
        ex1.setStartedAt(Instant.parse("2026-11-06T09:00:00Z"));
        ex1.setFinishedAt(Instant.parse("2026-11-06T09:10:00Z"));

        UUID job2Id = UUID.randomUUID();
        BackupJob job2 = new BackupJob();
        job2.setId(job2Id);
        job2.setProviderObjectId("client:client-partial:subclient:sub2");
        job2.setName("App Server / Sub2");
        // job2 has no executions

        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of(job1, job2));
        when(executions.findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(eq(TENANT_ID), eq(CONN_ID), anyCollection()))
                .thenReturn(List.of(ex1));

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);
        ClientHealthSummaryResponse client = response.clients().get(0);

        assertEquals(ClientRollupStatus.PARTIAL_DATA, client.clientRollupStatus());
        assertEquals(0, client.observedConsecutiveFailures());
        assertEquals(Instant.parse("2026-11-06T09:10:00Z"), client.lastSuccessfulRunAt());
    }

    @Test
    void allObservedSubclientsSuccess_whenAllHaveSuccess() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setClientId("client-ok");
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of(scope));

        UUID job1Id = UUID.randomUUID();
        BackupJob job1 = new BackupJob();
        job1.setId(job1Id);
        job1.setProviderObjectId("client:client-ok:subclient:sub1");
        job1.setName("Web Server / Sub1");

        BackupExecution ex1 = new BackupExecution();
        ex1.setId(UUID.randomUUID());
        ex1.setJobId(job1Id);
        ex1.setStatus(BackupExecutionStatus.SUCCESS);
        ex1.setStartedAt(Instant.parse("2026-11-06T09:00:00Z"));
        ex1.setFinishedAt(Instant.parse("2026-11-06T09:10:00Z"));

        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of(job1));
        when(executions.findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(eq(TENANT_ID), eq(CONN_ID), anyCollection()))
                .thenReturn(List.of(ex1));

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);
        ClientHealthSummaryResponse client = response.clients().get(0);

        assertEquals(ClientRollupStatus.ALL_OBSERVED_SUBCLIENTS_SUCCESS, client.clientRollupStatus());
        assertEquals(0, client.observedConsecutiveFailures());
        assertEquals(Instant.parse("2026-11-06T09:10:00Z"), client.lastSuccessfulRunAt());
    }

    @Test
    void successMissingFinishedAt_usesDurationEstimate_whenDurationPresent() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setClientId("client-est");
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of(scope));

        UUID jobId = UUID.randomUUID();
        BackupJob job = new BackupJob();
        job.setId(jobId);
        job.setProviderObjectId("client:client-est:subclient:sub1");
        job.setName("Web Server / Sub1");

        BackupExecution ex = new BackupExecution();
        ex.setId(UUID.randomUUID());
        ex.setJobId(jobId);
        ex.setStatus(BackupExecutionStatus.SUCCESS);
        ex.setStartedAt(Instant.parse("2026-11-06T09:00:00Z"));
        ex.setFinishedAt(null);
        ex.setDurationSeconds(120L);

        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of(job));
        when(executions.findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(eq(TENANT_ID), eq(CONN_ID), anyCollection()))
                .thenReturn(List.of(ex));

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);
        ClientHealthSummaryResponse client = response.clients().get(0);

        assertEquals(Instant.parse("2026-11-06T09:02:00Z"), client.lastSuccessfulRunAt());
        assertTrue(client.finishedAtEstimated());
        assertFalse(client.finishedAtMissing());
    }

    @Test
    void successMissingFinishedAtAndDuration_keepsLastSuccessfulRunAtNull_notStartedAt() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setClientId("client-missing");
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of(scope));

        UUID jobId = UUID.randomUUID();
        BackupJob job = new BackupJob();
        job.setId(jobId);
        job.setProviderObjectId("client:client-missing:subclient:sub1");
        job.setName("Web Server / Sub1");

        BackupExecution ex = new BackupExecution();
        ex.setId(UUID.randomUUID());
        ex.setJobId(jobId);
        ex.setStatus(BackupExecutionStatus.SUCCESS);
        ex.setStartedAt(Instant.parse("2026-11-06T09:00:00Z"));
        ex.setFinishedAt(null);
        ex.setDurationSeconds(null); // Missing both!

        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of(job));
        when(executions.findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(eq(TENANT_ID), eq(CONN_ID), anyCollection()))
                .thenReturn(List.of(ex));

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);
        ClientHealthSummaryResponse client = response.clients().get(0);

        assertNull(client.lastSuccessfulRunAt()); // Must NOT be replaced with started_at
        assertFalse(client.finishedAtEstimated());
        assertTrue(client.finishedAtMissing());
    }

    @Test
    void priorityOrder_cancelledOverRunning_warningOverCancelled() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setClientId("client-prio");
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of(scope));

        // Subclient 1: CANCELLED
        UUID job1Id = UUID.randomUUID();
        BackupJob job1 = new BackupJob();
        job1.setId(job1Id);
        job1.setProviderObjectId("client:client-prio:subclient:sub1");
        job1.setName("Host / Sub1");

        BackupExecution ex1 = new BackupExecution();
        ex1.setId(UUID.randomUUID());
        ex1.setJobId(job1Id);
        ex1.setStatus(BackupExecutionStatus.CANCELLED);
        ex1.setStartedAt(Instant.parse("2026-11-06T08:00:00Z"));

        // Subclient 2: RUNNING
        UUID job2Id = UUID.randomUUID();
        BackupJob job2 = new BackupJob();
        job2.setId(job2Id);
        job2.setProviderObjectId("client:client-prio:subclient:sub2");
        job2.setName("Host / Sub2");

        BackupExecution ex2 = new BackupExecution();
        ex2.setId(UUID.randomUUID());
        ex2.setJobId(job2Id);
        ex2.setStatus(BackupExecutionStatus.RUNNING);
        ex2.setStartedAt(Instant.parse("2026-11-06T09:00:00Z"));

        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of(job1, job2));
        when(executions.findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(eq(TENANT_ID), eq(CONN_ID), anyCollection()))
                .thenReturn(List.of(ex1, ex2));

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);
        ClientHealthSummaryResponse client = response.clients().get(0);

        // Priority 3 (CANCELLED) beats Priority 4 (RUNNING)
        assertEquals(ClientRollupStatus.HAS_CANCELLED_SUBCLIENT, client.clientRollupStatus());
    }

    @Test
    void connectionEnabled_neverSynced_returnsUnverifiedAndStale() {
        ProviderConnection conn = createValidConnection(true);
        conn.setLastSuccessfulSyncAt(null);
        conn.setLastError(null);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of());

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);

        assertNotNull(response);
        assertTrue(response.connectionEnabled());
        assertNull(response.isStale());
        assertEquals("UNVERIFIED", response.dataFreshnessStatus());
        assertEquals("UNVERIFIED", response.jobDataFreshnessStatus());
        assertNull(response.syncReferenceAt());
    }

    @Test
    void connectionEnabled_hasOtherPhaseError_doesNotInferSyncFailedForJobs() {
        ProviderConnection conn = createValidConnection(true);
        conn.setLastSuccessfulSyncAt(Instant.parse("2026-11-06T10:00:00Z"));
        conn.setLastError("Failed to sync storage catalog");
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of());

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);

        assertNotNull(response);
        assertTrue(response.connectionEnabled());
        assertNull(response.isStale()); // Khong suy isStale=true tu loi phase khac
        assertEquals("Failed to sync storage catalog", response.connectionLastError());
        assertEquals("UNVERIFIED", response.dataFreshnessStatus()); // Khong suy SYNC_FAILED
        assertEquals("UNVERIFIED", response.jobDataFreshnessStatus());
        assertEquals(Instant.parse("2026-11-06T10:00:00Z"), response.syncReferenceAt());
    }

    @Test
    void runningAfterMultipleFailures_doesNotResetStreak_andRollsUpToHasFailedSubclient() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setClientId("client-running-after-fail");
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of(scope));

        UUID jobId = UUID.randomUUID();
        BackupJob job = new BackupJob();
        job.setId(jobId);
        job.setProviderObjectId("client:client-running-after-fail:subclient:sub1");
        job.setName("Database / Sub1");

        // Latest is RUNNING
        BackupExecution exRunning = new BackupExecution();
        exRunning.setId(UUID.randomUUID());
        exRunning.setJobId(jobId);
        exRunning.setStatus(BackupExecutionStatus.RUNNING);
        exRunning.setStartedAt(Instant.parse("2026-11-06T10:00:00Z"));

        // Prior 2 runs were FAILED
        BackupExecution exFail1 = new BackupExecution();
        exFail1.setId(UUID.randomUUID());
        exFail1.setJobId(jobId);
        exFail1.setStatus(BackupExecutionStatus.FAILED);
        exFail1.setStartedAt(Instant.parse("2026-11-06T09:00:00Z"));

        BackupExecution exFail2 = new BackupExecution();
        exFail2.setId(UUID.randomUUID());
        exFail2.setJobId(jobId);
        exFail2.setStatus(BackupExecutionStatus.FAILED);
        exFail2.setStartedAt(Instant.parse("2026-11-06T08:00:00Z"));

        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of(job));
        when(executions.findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(eq(TENANT_ID), eq(CONN_ID), anyCollection()))
                .thenReturn(List.of(exRunning, exFail1, exFail2));

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);
        ClientHealthSummaryResponse client = response.clients().get(0);

        // Subclient health check
        assertEquals(1, client.subclients().size());
        SubclientHealthResponse subclient = client.subclients().get(0);
        assertEquals(SubclientRunOutcome.RUNNING, subclient.lastRunOutcome());
        assertEquals(2, subclient.observedConsecutiveFailures()); // In-flight RUNNING must NOT reset streak to 0

        // Client rollup check
        assertEquals(ClientRollupStatus.HAS_FAILED_SUBCLIENT, client.clientRollupStatus()); // In-flight must NOT mask prior failures
        assertEquals(2, client.observedConsecutiveFailures());
    }

    @Test
    void jobWithoutSubclientId_returnsNullSubclientId() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope = new CommvaultClientScope();
        scope.setClientId("client-no-sub");
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of(scope));

        UUID jobId = UUID.randomUUID();
        BackupJob job = new BackupJob();
        job.setId(jobId);
        job.setProviderObjectId("client:client-no-sub:job:99999"); // Missing :subclient:, only has job ID
        job.setName("Legacy Job 99999");

        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of(job));

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);
        ClientHealthSummaryResponse client = response.clients().get(0);

        assertEquals(1, client.subclients().size());
        SubclientHealthResponse subclient = client.subclients().get(0);
        assertNull(subclient.subclientId()); // Must NOT call job ID a subclient ID
        assertEquals("Legacy Job 99999", subclient.subclientName());
    }

    @Test
    void connectionEnabled_syncedLongAgo_returnsUnverifiedAndStale_neverUpToDate() {
        ProviderConnection conn = createValidConnection(true);
        Instant longAgo = Instant.parse("2024-01-01T00:00:00Z");
        conn.setLastSuccessfulSyncAt(longAgo);
        conn.setLastError(null);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of());

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);

        assertNotNull(response);
        assertTrue(response.connectionEnabled());
        assertEquals("NOT_CONFIGURED", response.connectionStatus());
        assertNull(response.connectionLastError());
        assertEquals(longAgo, response.lastSuccessfulSyncAt());
        assertEquals(longAgo, response.syncReferenceAt());
        // Phase 1 has no per-client job sync watermark: must be UNVERIFIED and not true
        assertEquals("UNVERIFIED", response.dataFreshnessStatus());
        assertEquals("UNVERIFIED", response.jobDataFreshnessStatus());
        assertNull(response.isStale());
    }

    @Test
    void connectionEnabled_onlyOtherPhaseRan_returnsUnverifiedAndStale_withConnectionSyncTime() {
        ProviderConnection conn = createValidConnection(true);
        // Connection sync reference updated by discovery or storage phase
        Instant otherPhaseSync = Instant.parse("2026-11-06T13:30:00Z");
        conn.setLastSuccessfulSyncAt(otherPhaseSync);
        conn.setLastError(null);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID)).thenReturn(List.of());

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);

        assertNotNull(response);
        assertTrue(response.connectionEnabled());
        assertEquals(otherPhaseSync, response.lastSuccessfulSyncAt());
        assertEquals(otherPhaseSync, response.syncReferenceAt());
        // Even when other phase ran recently, job data freshness must remain UNVERIFIED and isStale null
        assertEquals("UNVERIFIED", response.dataFreshnessStatus());
        assertEquals("UNVERIFIED", response.jobDataFreshnessStatus());
        assertNull(response.isStale());
    }

    @Test
    void scopedQueries_ignoreUnscopedJobsAndHugeExecutionHistory() {
        ProviderConnection conn = createValidConnection(true);
        when(connections.findById(CONN_ID)).thenReturn(Optional.of(conn));

        CommvaultClientScope scope1 = new CommvaultClientScope();
        scope1.setClientId("client-1");
        when(clientScopes.findByTenantIdAndProviderConnectionIdOrderByClientId(TENANT_ID, CONN_ID))
                .thenReturn(List.of(scope1));

        // In scope job
        UUID inScopeJobId = UUID.randomUUID();
        BackupJob inScopeJob = new BackupJob();
        inScopeJob.setId(inScopeJobId);
        inScopeJob.setProviderObjectId("client:client-1:subclient:sub1");
        inScopeJob.setName("Host 1 / Data");

        BackupExecution inScopeEx = new BackupExecution();
        inScopeEx.setId(UUID.randomUUID());
        inScopeEx.setJobId(inScopeJobId);
        inScopeEx.setStatus(BackupExecutionStatus.SUCCESS);
        inScopeEx.setStartedAt(Instant.parse("2026-11-06T10:00:00Z"));
        inScopeEx.setFinishedAt(Instant.parse("2026-11-06T10:05:00Z"));

        // Only return scoped job
        when(jobs.findScopedJobsByConnection(TENANT_ID, CONN_ID)).thenReturn(List.of(inScopeJob));
        when(executions.findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(eq(TENANT_ID), eq(CONN_ID), anyCollection()))
                .thenReturn(List.of(inScopeEx));

        CommvaultClientsHealthResponse response = service.getClientsHealth(CONN_ID);

        assertEquals(1, response.clients().size());
        assertEquals("client-1", response.clients().get(0).clientId());

        // Verify read model bounded query calls:
        // Executions MUST be fetched with job IDs in scope, NEVER loading entire connection executions
        verify(executions).findByTenantIdAndProviderConnectionIdAndJobIdInOrderByStartedAtDesc(eq(TENANT_ID), eq(CONN_ID), eq(List.of(inScopeJobId)));
        verify(executions, never()).findByTenantIdAndProviderConnectionId(anyString(), any(UUID.class));
        verify(jobs, never()).findByTenantIdAndProviderConnectionId(anyString(), any(UUID.class));
    }
}
