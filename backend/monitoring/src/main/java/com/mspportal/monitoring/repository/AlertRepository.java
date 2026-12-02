package com.mspportal.monitoring.repository;

import com.mspportal.monitoring.entity.Alert;
import com.mspportal.monitoring.enums.AlertStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;
import java.util.Optional;

@Repository
public interface AlertRepository extends JpaRepository<Alert, UUID> {
    List<Alert> findByDeviceId(UUID deviceId);
    List<Alert> findByDeviceIdIn(List<UUID> deviceIds);
    Optional<Alert> findByIdAndTenantId(UUID id, String tenantId);
    List<Alert> findByStatus(AlertStatus status);
    List<Alert> findByStatusIn(java.util.Collection<AlertStatus> statuses);
    List<Alert> findByDeviceIdAndStatusIn(UUID deviceId, java.util.Collection<AlertStatus> statuses);
    List<Alert> findByDeviceIdInAndStatusIn(List<UUID> deviceIds, java.util.Collection<AlertStatus> statuses);
    List<Alert> findByStatusOrderByCreatedAtDesc(AlertStatus status);
    List<Alert> findByStatusAndResolvedAtAfterOrderByResolvedAtDesc(AlertStatus status, java.time.Instant resolvedAfter);
    List<Alert> findByDeviceIdInAndStatusOrderByCreatedAtDesc(List<UUID> deviceIds, AlertStatus status);
    List<Alert> findByDeviceIdInAndStatusAndResolvedAtAfterOrderByResolvedAtDesc(List<UUID> deviceIds, AlertStatus status,
                                                                                java.time.Instant resolvedAfter);
    long countByStatus(AlertStatus status);
    long countByStatusAndResolvedAtAfter(AlertStatus status, java.time.Instant resolvedAfter);
}
