package com.mspportal.backup.repository;

import com.mspportal.backup.entity.BackupRepository;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;
import java.util.Optional;

@Repository
public interface BackupRepositoryRepository extends JpaRepository<BackupRepository, UUID>, JpaSpecificationExecutor<BackupRepository> {
    Optional<BackupRepository> findByTenantIdAndProviderConnectionIdAndProviderObjectId(
            String tenantId, UUID providerConnectionId, String providerObjectId);
    List<BackupRepository> findByTenantIdAndProviderConnectionIdAndProviderName(
            String tenantId, UUID providerConnectionId, String providerName);
    List<BackupRepository> findByTenantIdAndActiveTrue(String tenantId);
}

