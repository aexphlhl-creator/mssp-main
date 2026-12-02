package com.mspportal.integrationcore.repository;

import com.mspportal.integrationcore.entity.ProviderSyncRun;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface ProviderSyncRunRepository extends JpaRepository<ProviderSyncRun, UUID> {
    List<ProviderSyncRun> findByProviderConnectionIdOrderByStartedAtDesc(UUID providerConnectionId, Pageable page);

    /**
     * What Sync History shows by default (docs/THIET_KE_METRIC_1_PHUT.md §9): slow runs (phase 1 over its budget), failed,
     * partial or abandoned runs, runs with deferred devices or a deferred step, and runs with anomalies.
     */
    @org.springframework.data.jpa.repository.Query("""
            SELECT r FROM ProviderSyncRun r WHERE r.providerConnection.id = :id AND (
                r.status IN ('FAILED', 'PARTIAL', 'ABANDONED') OR r.devicesDeferred > 0 OR r.anomalies > 0
                OR r.phase1Ms > r.phase1BudgetMs
                OR EXISTS (SELECT e.id FROM ProviderError e WHERE e.syncRunId = r.id AND e.errorMessage LIKE 'deferred:%'))
            ORDER BY r.startedAt DESC""")
    List<ProviderSyncRun> findNotable(@org.springframework.data.repository.query.Param("id") UUID providerConnectionId, Pageable page);

    /** LS-09: the latest runs that did not complete (Pageable 1 for the last one), for the connection's last failure. */
    @org.springframework.data.jpa.repository.Query("""
            SELECT r FROM ProviderSyncRun r WHERE r.providerConnection.id = :id AND r.status IN ('FAILED', 'PARTIAL', 'ABANDONED')
            ORDER BY r.startedAt DESC""")
    List<ProviderSyncRun> findFailures(@org.springframework.data.repository.query.Param("id") UUID providerConnectionId, Pageable page);

    /** One cleanup batch, all tenants: the cleanup job runs without a tenant context. */
    @Modifying
    @Query(value = "DELETE FROM provider_sync_runs WHERE id IN "
            + "(SELECT id FROM provider_sync_runs WHERE started_at < :cutoff LIMIT :batch)", nativeQuery = true)
    int deleteStartedBeforeNative(@Param("cutoff") Instant cutoff, @Param("batch") int batch);
}
