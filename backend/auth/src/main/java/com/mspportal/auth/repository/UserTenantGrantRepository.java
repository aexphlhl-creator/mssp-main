package com.mspportal.auth.repository;

import com.mspportal.auth.entity.UserTenantGrant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UserTenantGrantRepository extends JpaRepository<UserTenantGrant, UUID> {
    List<UserTenantGrant> findByUserId(UUID userId);
    Optional<UserTenantGrant> findByUserIdAndTenantIdentifier(UUID userId, String tenantIdentifier);
    boolean existsByUserIdAndTenantIdentifier(UUID userId, String tenantIdentifier);
    void deleteByUserIdAndTenantIdentifier(UUID userId, String tenantIdentifier);
}
