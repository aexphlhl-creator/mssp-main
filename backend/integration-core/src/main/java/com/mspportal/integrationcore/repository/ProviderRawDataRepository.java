package com.mspportal.integrationcore.repository;

import com.mspportal.integrationcore.entity.ProviderRawData;
import com.mspportal.integrationcore.enums.ProviderType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface ProviderRawDataRepository extends JpaRepository<ProviderRawData, UUID> {
    org.springframework.data.domain.Page<ProviderRawData> findByProviderConnectionId(UUID providerConnectionId, org.springframework.data.domain.Pageable pageable);
    /** One cleanup batch, all tenants: a derived delete would only see the "PUBLIC" tenant, since the job has no tenant context. */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query(value = "DELETE FROM provider_raw_data WHERE id IN "
            + "(SELECT id FROM provider_raw_data WHERE collected_at < :cutoff LIMIT :batch)", nativeQuery = true)
    int deleteCollectedBeforeNative(@org.springframework.data.repository.query.Param("cutoff") java.time.Instant cutoff,
                                    @org.springframework.data.repository.query.Param("batch") int batch);
    
    List<ProviderRawData> findByTenantIdAndProviderTypeAndResourceTypeOrderByProviderTimestampDesc(String tenantId, ProviderType providerType, String resourceType);
    
    java.util.Optional<ProviderRawData> findFirstByProviderObjectId(String providerObjectId);
    
    java.util.Optional<ProviderRawData> findFirstByTenantIdAndProviderObjectId(String tenantId, String providerObjectId);
    
    List<ProviderRawData> findByTenantIdAndSyncRunId(String tenantId, String syncRunId);

    /** Any earlier row with this exact payload; the unique key covers the whole history, not just the latest row. */
    java.util.Optional<ProviderRawData> findFirstByProviderConnectionIdAndResourceTypeAndProviderObjectIdAndPayloadHash(
            UUID providerConnectionId, String resourceType, String providerObjectId, String payloadHash);

    java.util.Optional<ProviderRawData> findFirstByProviderConnectionIdAndResourceTypeAndProviderObjectIdOrderByCollectedAtDesc(
            UUID providerConnectionId, String resourceType, String providerObjectId);
}
