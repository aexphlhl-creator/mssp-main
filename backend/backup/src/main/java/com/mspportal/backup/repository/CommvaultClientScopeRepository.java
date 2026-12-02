package com.mspportal.backup.repository;

import com.mspportal.backup.entity.CommvaultClientScope;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CommvaultClientScopeRepository extends JpaRepository<CommvaultClientScope, UUID> {
    List<CommvaultClientScope> findByProviderConnectionIdOrderByClientId(UUID providerConnectionId);

    List<CommvaultClientScope> findByTenantIdAndProviderConnectionIdOrderByClientId(String tenantId, UUID providerConnectionId);

    Optional<CommvaultClientScope> findByProviderConnectionIdAndClientId(UUID providerConnectionId, String clientId);

    Optional<CommvaultClientScope> findByTenantIdAndProviderConnectionIdAndClientId(String tenantId, UUID providerConnectionId, String clientId);
}
