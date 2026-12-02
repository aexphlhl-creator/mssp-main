package com.mspportal.integrationcore.repository;

import com.mspportal.integrationcore.entity.ProviderError;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface ProviderErrorRepository extends JpaRepository<ProviderError, UUID> {
    List<ProviderError> findBySyncRunId(UUID syncRunId);
    List<ProviderError> findByProviderConnectionId(UUID providerConnectionId);
    List<ProviderError> findBySyncRunIdIn(Collection<UUID> syncRunIds);

    /** One cleanup batch, all tenants. A run's errors also go with it since V45 (ON DELETE CASCADE); this deletes them in batches first. */
    @Modifying
    @Query(value = "DELETE FROM provider_errors WHERE id IN (SELECT e.id FROM provider_errors e "
            + "JOIN provider_sync_runs r ON r.id = e.sync_run_id WHERE r.started_at < :cutoff LIMIT :batch)", nativeQuery = true)
    int deleteOfRunsStartedBeforeNative(@Param("cutoff") Instant cutoff, @Param("batch") int batch);
}
