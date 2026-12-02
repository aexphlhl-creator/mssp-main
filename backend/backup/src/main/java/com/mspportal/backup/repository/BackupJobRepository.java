package com.mspportal.backup.repository;

import com.mspportal.backup.entity.BackupJob;
import com.mspportal.backup.enums.BackupJobStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface BackupJobRepository extends JpaRepository<BackupJob, UUID>, org.springframework.data.jpa.repository.JpaSpecificationExecutor<BackupJob> {
    List<BackupJob> findByStatus(BackupJobStatus status);
    List<BackupJob> findByTenantIdAndProviderConnectionId(String tenantId, UUID providerConnectionId);
    Optional<BackupJob> findByTenantIdAndProviderConnectionIdAndProviderObjectId(String tenantId, UUID providerConnectionId, String providerObjectId);

    @Query("SELECT j FROM BackupJob j WHERE j.tenantId = :tenantId AND j.providerConnectionId = :connectionId AND (" +
           "EXISTS (SELECT 1 FROM CommvaultClientScope s WHERE s.tenantId = :tenantId AND s.providerConnectionId = :connectionId AND j.providerObjectId LIKE CONCAT('client:', s.clientId, ':%')))")
    List<BackupJob> findScopedJobsByConnection(@Param("tenantId") String tenantId, @Param("connectionId") UUID connectionId);
}
