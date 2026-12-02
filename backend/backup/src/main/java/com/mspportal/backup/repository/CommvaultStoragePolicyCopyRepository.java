package com.mspportal.backup.repository;

import com.mspportal.backup.entity.CommvaultStoragePolicyCopy;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CommvaultStoragePolicyCopyRepository extends JpaRepository<CommvaultStoragePolicyCopy, UUID> {
    Optional<CommvaultStoragePolicyCopy> findByTenantIdAndProviderConnectionIdAndPolicyIdAndCopyId(
            String tenantId, UUID connectionId, String policyId, String copyId);
    List<CommvaultStoragePolicyCopy> findByProviderConnectionIdOrderByPolicyNameAscCopyNameAsc(UUID connectionId);
    List<CommvaultStoragePolicyCopy> findByProviderConnectionIdAndActiveTrueOrderByPolicyNameAscCopyNameAsc(UUID connectionId);
    List<CommvaultStoragePolicyCopy> findAllByOrderByPolicyNameAscCopyNameAsc();
    List<CommvaultStoragePolicyCopy> findAllByActiveTrueOrderByPolicyNameAscCopyNameAsc();
    List<CommvaultStoragePolicyCopy> findByTenantIdAndProviderConnectionId(String tenantId, UUID connectionId);
}
