package com.mspportal.integrationcore.repository;

import com.mspportal.integrationcore.entity.ProviderConnection;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.mspportal.integrationcore.enums.ProviderStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.Optional;

@Repository
public interface ProviderConnectionRepository extends JpaRepository<ProviderConnection, UUID> {
    List<ProviderConnection> findByStatus(ProviderStatus status);
    Optional<ProviderConnection> findByIdAndTenantId(UUID id, String tenantId);

    /** §16: a connection delete locks its row first, before anything its foreign keys will touch. */
    @Query(value = "SELECT 1 FROM provider_connections WHERE id = :id FOR UPDATE", nativeQuery = true)
    List<Integer> lockForDeleteNative(@Param("id") UUID id);

    /**
     * Fetches a ProviderConnection by ID WITHOUT Hibernate @TenantId filter.
     * Used by ZabbixClient and other provider clients that authenticate across tenant contexts.
     * The caller is responsible for verifying authorization; this bypasses @TenantId only.
     */
    @Query(value = "SELECT * FROM provider_connections WHERE id = :id LIMIT 1", nativeQuery = true)
    Optional<ProviderConnection> findByIdNative(@Param("id") UUID id);

    /** Enabled monitoring connections of all tenants, for the background sync that runs without a tenant context. */
    @Query(value = "SELECT * FROM provider_connections WHERE provider_type = 'MONITORING' AND enabled = true", nativeQuery = true)
    List<ProviderConnection> findEnabledMonitoringNative();

    /** Enabled Commvault backup connections of all tenants, for the scheduled sync that runs without a request tenant context. */
    @Query(value = "SELECT * FROM provider_connections WHERE provider_type = 'BACKUP' AND provider_name = 'COMMVAULT' AND enabled = true", nativeQuery = true)
    List<ProviderConnection> findEnabledCommvaultNative();

    /**
     * Tries to acquire an exclusive sync lease for this connection across all backend instances.
     * Uses PostgreSQL clock_timestamp() as the authoritative time source to guard against clock drift.
     * Succeeds (returns 1) only if no active lease is held (or the existing lease has expired on DB clock).
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE provider_connections "
            + "SET sync_lease_owner = :token, "
            + "    sync_lease_until = clock_timestamp() + (cast(:durationSeconds as bigint) * INTERVAL '1 second') "
            + "WHERE id = :id AND (sync_lease_until IS NULL OR sync_lease_until < clock_timestamp())",
            nativeQuery = true)
    int tryAcquireSyncLease(@Param("id") UUID id, @Param("token") UUID token, @Param("durationSeconds") long durationSeconds);

    /** Releases the sync lease only if it is still owned by the given token. */
    @Modifying
    @Transactional
    @Query(value = "UPDATE provider_connections SET sync_lease_owner = NULL, sync_lease_until = NULL "
            + "WHERE id = :id AND sync_lease_owner = :token",
            nativeQuery = true)
    int releaseSyncLease(@Param("id") UUID id, @Param("token") UUID token);

    /**
     * Extends the sync lease duration using PostgreSQL clock_timestamp() as the authoritative time source.
     * Succeeds (returns 1) only if still owned by :token AND currently active (not expired) on PostgreSQL clock.
     * Guards against clock drift across multiple backends.
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE provider_connections "
            + "SET sync_lease_until = clock_timestamp() + (cast(:durationSeconds as bigint) * INTERVAL '1 second') "
            + "WHERE id = :id AND sync_lease_owner = :token AND sync_lease_until >= clock_timestamp()",
            nativeQuery = true)
    int renewSyncLease(@Param("id") UUID id, @Param("token") UUID token, @Param("durationSeconds") long durationSeconds);

    /** Writes only the sync bookkeeping columns, so a sync never overwrites a concurrent edit of the connection. */
    @Modifying
    @Transactional
    @Query(value = "UPDATE provider_connections SET last_sync_at = :at, last_error = :error, "
            + "last_successful_sync_at = CASE WHEN :succeeded THEN :at ELSE last_successful_sync_at END WHERE id = :id",
            nativeQuery = true)
    int recordSyncResult(@Param("id") UUID id, @Param("at") Instant at, @Param("succeeded") boolean succeeded, @Param("error") String error);

    /**
     * Writes sync bookkeeping columns strictly verified by lease ownership token AND active lease validity
     * evaluated against PostgreSQL clock_timestamp(). Sets timestamps from PostgreSQL clock so clock drift
     * on backends cannot distort sync history.
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE provider_connections "
            + "SET last_sync_at = clock_timestamp(), "
            + "    last_error = :error, "
            + "    last_successful_sync_at = CASE WHEN :succeeded THEN clock_timestamp() ELSE last_successful_sync_at END "
            + "WHERE id = :id AND sync_lease_owner = :token AND sync_lease_until >= clock_timestamp()",
            nativeQuery = true)
    int recordSyncResultWithLease(@Param("id") UUID id, @Param("token") UUID token,
                                  @Param("succeeded") boolean succeeded, @Param("error") String error);

    /**
     * Records successful completion of the job sync phase specifically under the active lease.
     * Updates ONLY last_successful_job_sync_at to PostgreSQL clock_timestamp() without touching
     * last_error, last_sync_at, or last_successful_sync_at.
     */
    @Modifying
    @Transactional
    @Query(value = "UPDATE provider_connections "
            + "SET last_successful_job_sync_at = clock_timestamp() "
            + "WHERE id = :id AND sync_lease_owner = :token AND sync_lease_until >= clock_timestamp()",
            nativeQuery = true)
    int recordSuccessfulJobSyncWithLease(@Param("id") UUID id, @Param("token") UUID token);

    /** The next minute's run reads the hosts instead of waiting for its 5 minutes; the sync owns this column, so it is native. */
    @Modifying
    @Transactional
    @Query(value = "UPDATE provider_connections SET hosts_synced_at = NULL WHERE id = :id", nativeQuery = true)
    int forgetHostStep(@Param("id") UUID id);

    @Modifying
    @Transactional
    @Query(value = "UPDATE provider_connections SET provider_version = :version WHERE id = :id", nativeQuery = true)
    int recordProviderVersion(@Param("id") UUID id, @Param("version") String version);
}
