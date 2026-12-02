package com.mspportal.monitoring.service;

import com.mspportal.common.exception.ApiException;
import com.mspportal.monitoring.dto.AlertResponse;
import com.mspportal.monitoring.entity.Alert;
import com.mspportal.monitoring.enums.AlertStatus;
import com.mspportal.monitoring.repository.AlertRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class AlertService {

    private final AlertRepository alertRepository;
    private final com.mspportal.monitoring.repository.DeviceRepository deviceRepository;
    private final MonitoringServiceHelper helper;
    private final MissingHosts missingHosts;
    private final com.mspportal.integrationcore.repository.ProviderConnectionRepository connectionRepository;

    /** SD-11: a connection without a successful sync for this long cannot confirm its open alerts; they still count. */
    static final java.time.Duration UNVERIFIED_AFTER = java.time.Duration.ofMinutes(15);
    // the Alerts page lists resolved alerts of this long; older ones stay in the database (tickets and SLA history)
    static final java.time.Duration RESOLVED_LISTED_FOR = java.time.Duration.ofDays(30);

    public AlertService(AlertRepository alertRepository, com.mspportal.monitoring.repository.DeviceRepository deviceRepository, MonitoringServiceHelper helper,
                        MissingHosts missingHosts, com.mspportal.integrationcore.repository.ProviderConnectionRepository connectionRepository) {
        this.alertRepository = alertRepository;
        this.deviceRepository = deviceRepository;
        this.helper = helper;
        this.missingHosts = missingHosts;
        this.connectionRepository = connectionRepository;
    }

    /**
     * The current tenant's connections past UNVERIFIED_AFTER without a success, with that last success (null: never). A
     * connection that never succeeded counts from its creation, as its first minutes may simply not have come.
     */
    private java.util.Map<UUID, Instant> unverifiedConnections() {
        Instant cutoff = Instant.now().minus(UNVERIFIED_AFTER);
        java.util.Map<UUID, Instant> unverified = new java.util.HashMap<>();
        for (var c : connectionRepository.findAll()) {
            Instant since = c.getLastSuccessfulSyncAt() != null ? c.getLastSuccessfulSyncAt() : c.getCreatedAt();
            if (since == null || since.isBefore(cutoff)) {
                unverified.put(c.getId(), c.getLastSuccessfulSyncAt());
            }
        }
        return unverified;
    }

    @Transactional(readOnly = true)
    public List<AlertResponse> listAlerts(String requestedTenantId, UUID siteId, UUID deviceId, AlertStatus status) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            // the devices of a device or site page (null: the whole tenant); tenant-filtered, so another tenant's id finds nothing
            List<UUID> scope = deviceId != null ? List.of(deviceId) : siteId != null ? deviceRepository.findIdsBySiteId(siteId) : null;
            if (scope != null && scope.isEmpty()) {
                return java.util.Collections.emptyList();
            }
            // one status tab at a time, newest first (resolved: of the last 30 days, by when they ended), on every page alike
            Instant resolvedAfter = Instant.now().minus(RESOLVED_LISTED_FOR);
            List<Alert> alerts;
            if (status == AlertStatus.RESOLVED) {
                alerts = scope == null ? alertRepository.findByStatusAndResolvedAtAfterOrderByResolvedAtDesc(status, resolvedAfter)
                        : alertRepository.findByDeviceIdInAndStatusAndResolvedAtAfterOrderByResolvedAtDesc(scope, status, resolvedAfter);
            } else if (status != null) {
                alerts = scope == null ? alertRepository.findByStatusOrderByCreatedAtDesc(status)
                        : alertRepository.findByDeviceIdInAndStatusOrderByCreatedAtDesc(scope, status);
            } else {
                alerts = scope == null ? alertRepository.findAll() : alertRepository.findByDeviceIdIn(scope);
            }
            var missing = missingHosts.now(); // once for the whole list
            var unverified = unverifiedConnections();
            java.util.Map<UUID, String> names = new java.util.HashMap<>(); // one query for the devices of the whole list
            deviceRepository.findAllById(alerts.stream().map(Alert::getDeviceId).filter(java.util.Objects::nonNull).distinct().toList())
                    .forEach(d -> names.put(d.getId(), d.getHostname()));
            return alerts.stream().map(a -> {
                AlertResponse r = mapToResponse(a, missing, unverified);
                r.setDeviceName(names.get(a.getDeviceId()));
                return r;
            }).collect(Collectors.toList());
        });
    }

    @Transactional(readOnly = true)
    public java.util.Map<AlertStatus, Long> countAlerts(String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            java.util.Map<AlertStatus, Long> counts = new java.util.EnumMap<>(AlertStatus.class);
            counts.put(AlertStatus.OPEN, alertRepository.countByStatus(AlertStatus.OPEN));
            counts.put(AlertStatus.ACKNOWLEDGED, alertRepository.countByStatus(AlertStatus.ACKNOWLEDGED));
            counts.put(AlertStatus.RESOLVED, alertRepository.countByStatusAndResolvedAtAfter(AlertStatus.RESOLVED, Instant.now().minus(RESOLVED_LISTED_FOR)));
            return counts;
        });
    }

    @Transactional(readOnly = true)
    public AlertResponse getAlert(UUID id, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Alert alert = alertRepository.findById(id).orElseThrow(() -> ApiException.notFound("Alert not found"));
            return mapToResponse(alert);
        });
    }

    @Transactional
    public AlertResponse acknowledgeAlert(UUID id, String requestedTenantId) {
        if (!helper.isPlatformUser() && !helper.isCustomerAdmin()) {
            throw ApiException.forbidden("Customer users cannot acknowledge alerts");
        }

        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Alert alert = alertRepository.findById(id).orElseThrow(() -> ApiException.notFound("Alert not found"));
            
            if (alert.getStatus() == AlertStatus.OPEN) {
                alert.setStatus(AlertStatus.ACKNOWLEDGED);
                alert.setAcknowledgedAt(Instant.now());
                alert.setAcknowledgedBy(helper.getCurrentUserId());
                alert = alertRepository.save(alert);
            }
            return mapToResponse(alert);
        });
    }

    @Transactional
    public AlertResponse resolveAlert(UUID id, String requestedTenantId) {
        if (!helper.isPlatformUser() && !helper.isCustomerAdmin()) {
            throw ApiException.forbidden("Customer users cannot resolve alerts");
        }

        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Alert alert = alertRepository.findById(id).orElseThrow(() -> ApiException.notFound("Alert not found"));
            
            if (alert.getStatus() == AlertStatus.OPEN || alert.getStatus() == AlertStatus.ACKNOWLEDGED) {
                // while the provider can still be read it says when its problem ended: resolved here, a problem it
                // still reports would drop out of Open Alerts and never come back (the sync knows the event)
                AlertResponse now = mapToResponse(alert);
                if (alert.getProviderConnectionId() != null && !now.isHostMissing() && !now.isNotVerified()) {
                    throw ApiException.conflict(String.format("%s still reports this problem. Acknowledge it here, or fix it in %s;"
                            + " the alert resolves when the problem ends there.", alert.getProviderName(), alert.getProviderName()));
                }
                alert.setStatus(AlertStatus.RESOLVED);
                alert.setResolvedAt(Instant.now());
                alert = alertRepository.save(alert);
            }
            return mapToResponse(alert);
        });
    }

    private AlertResponse mapToResponse(Alert a) {
        return mapToResponse(a, missingHosts.now(), unverifiedConnections());
    }

    private AlertResponse mapToResponse(Alert a, java.util.Set<java.util.List<UUID>> missing, java.util.Map<UUID, Instant> unverified) {
        AlertResponse r = new AlertResponse();
        r.setHostMissing(MissingHosts.covers(missing, a));
        if (a.getStatus() != AlertStatus.RESOLVED && a.getProviderConnectionId() != null && unverified.containsKey(a.getProviderConnectionId())) {
            r.setNotVerified(true);
            r.setLastVerifiedAt(unverified.get(a.getProviderConnectionId()));
        }
        // not for a missing host: its problems are not read while it is gone, so the mark is the one it had then
        r.setSuppressed(a.isProviderSuppressed() && a.getStatus() != AlertStatus.RESOLVED && !r.isHostMissing());
        r.setId(a.getId());
        r.setTenantId(a.getTenantId());
        r.setDeviceId(a.getDeviceId());
        r.setType(a.getType());
        r.setSeverity(a.getSeverity());
        r.setTitle(a.getTitle());
        r.setMessage(a.getMessage());
        r.setStatus(a.getStatus());
        r.setAcknowledgedAt(a.getAcknowledgedAt());
        r.setResolvedAt(a.getResolvedAt());
        r.setAcknowledgedBy(a.getAcknowledgedBy());
        r.setCreatedAt(a.getCreatedAt());
        r.setUpdatedAt(a.getUpdatedAt());
        r.setProviderConnectionId(a.getProviderConnectionId());
        r.setProviderName(a.getProviderName());
        r.setProviderObjectId(a.getProviderObjectId());
        r.setProviderSeverity(a.getProviderSeverity());
        r.setProviderSeverityLabel(a.getProviderSeverityLabel());
        r.setSyncRunId(a.getSyncRunId());
        return r;
    }
}
