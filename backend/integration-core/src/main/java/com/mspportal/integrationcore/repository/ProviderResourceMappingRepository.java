package com.mspportal.integrationcore.repository;

import com.mspportal.integrationcore.entity.ProviderResourceMapping;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ProviderResourceMappingRepository extends JpaRepository<ProviderResourceMapping, UUID> {

    Optional<ProviderResourceMapping> findByProviderConnectionIdAndResourceTypeAndExternalResourceId(
            UUID providerConnectionId, ProviderResourceType resourceType, String externalResourceId);

    List<ProviderResourceMapping> findByInternalResourceIdAndResourceType(UUID internalResourceId, ProviderResourceType resourceType);

    // connection loaded with the mapping: the mappings endpoint serializes it after the transaction has ended
    @EntityGraph(attributePaths = {"providerConnection", "providerConnection.capabilities"})
    List<ProviderResourceMapping> findByTenantIdAndResourceTypeAndInternalResourceId(
            String tenantId, ProviderResourceType resourceType, UUID internalResourceId);

    boolean existsByProviderConnectionIdAndResourceTypeAndExternalResourceId(
            UUID providerConnectionId, ProviderResourceType resourceType, String externalResourceId);

    List<ProviderResourceMapping> findByProviderConnectionId(UUID providerConnectionId);

    List<ProviderResourceMapping> findByProviderConnectionIdAndResourceType(UUID providerConnectionId, ProviderResourceType resourceType);

    List<ProviderResourceMapping> findByResourceTypeAndSyncStatus(ProviderResourceType resourceType,
                                                                  com.mspportal.integrationcore.enums.MappingSyncStatus syncStatus);

    /** The metric history columns are not updatable through JPA (MetricSliceWriter owns them), so a reset is native. */
    @Modifying
    @Query(value = "UPDATE provider_resource_mappings SET metrics_synced_until = NULL, metrics_retry_after = NULL, metrics_retry_minutes = 0 WHERE id = :id",
           nativeQuery = true)
    int resetMetricHistoryNative(@Param("id") UUID id);

    /** Only the detail: a note that nothing was checked must not rewrite when the status was last checked. */
    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query(value = "UPDATE provider_resource_mappings SET data_detail = :detail WHERE id = :id", nativeQuery = true)
    int setDataDetailNative(@Param("id") UUID id, @Param("detail") String detail);

    /**
     * Native query variant that bypasses the Hibernate @TenantId filter.
     * Required for internal service calls (ProviderDataService) where
     * TenantContext may not be set, causing the JPA-derived query to return empty results.
     */
    @Query(value = "SELECT * FROM provider_resource_mappings WHERE internal_resource_id = :deviceId AND resource_type = :resourceType",
           nativeQuery = true)
    List<ProviderResourceMapping> findByInternalResourceIdAndResourceTypeNative(
            @Param("deviceId") UUID deviceId,
            @Param("resourceType") String resourceType);

    /**
     * Devices imported through the connection that still exist; mappings of deleted devices stay behind, so they are left out.
     * Reads the monitoring table devices (agreed for deleting a connection); bypasses the tenant filter, callers check the tenant.
     */
    @Query(value = """
            SELECT count(*) FROM provider_resource_mappings m JOIN devices d ON d.id = m.internal_resource_id
            WHERE m.provider_connection_id = :connectionId AND m.resource_type = 'DEVICE'""", nativeQuery = true)
    long countExistingDevicesNative(@Param("connectionId") UUID connectionId);

    /** As above, but only those the last host step found (SYNCED): what an empty host list would put at risk. */
    @Query(value = """
            SELECT count(*) FROM provider_resource_mappings m JOIN devices d ON d.id = m.internal_resource_id
            WHERE m.provider_connection_id = :connectionId AND m.resource_type = 'DEVICE' AND m.sync_status = 'SYNCED'""", nativeQuery = true)
    long countSyncedDevicesNative(@Param("connectionId") UUID connectionId);
}
