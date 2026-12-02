package com.mspportal.backup.service;

import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.backup.dto.BackupAlertResponse;
import com.mspportal.backup.entity.BackupAlert;
import com.mspportal.backup.enums.BackupAlertStatus;
import com.mspportal.backup.repository.BackupAlertRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class BackupAlertService {

    private final BackupAlertRepository alertRepository;
    private final BackupServiceHelper helper;

    public BackupAlertService(BackupAlertRepository alertRepository, BackupServiceHelper helper) {
        this.alertRepository = alertRepository;
        this.helper = helper;
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<BackupAlertResponse> listAlerts(
            String requestedTenantId,
            org.springframework.data.domain.Pageable pageable,
            String search,
            BackupAlertStatus status,
            com.mspportal.backup.enums.BackupAlertSeverity severity) {
        return listAlerts(requestedTenantId, pageable, search, status, severity, null, null);
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<BackupAlertResponse> listAlerts(
            String requestedTenantId,
            org.springframework.data.domain.Pageable pageable,
            String search,
            BackupAlertStatus status,
            com.mspportal.backup.enums.BackupAlertSeverity severity,
            Boolean isActionable,
            UUID connectionId) {
        String effectiveTenant = resolveEffectiveTenant(requestedTenantId);

        org.springframework.data.jpa.domain.Specification<BackupAlert> spec = (root, query, cb) -> {
            java.util.List<jakarta.persistence.criteria.Predicate> predicates = new java.util.ArrayList<>();
            if (effectiveTenant != null && !effectiveTenant.isBlank()) {
                predicates.add(cb.equal(root.get("tenantId"), effectiveTenant));
            }
            if (search != null && !search.isBlank()) {
                predicates.add(cb.like(cb.lower(root.get("title")), "%" + search.toLowerCase() + "%"));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (severity != null) {
                predicates.add(cb.equal(root.get("severity"), severity));
            }
            if (isActionable != null) {
                predicates.add(cb.equal(root.get("isActionable"), isActionable));
            }
            if (connectionId != null) {
                predicates.add(cb.equal(root.get("providerConnectionId"), connectionId));
            }
            if (query != null && query.getResultType() != Long.class && query.getResultType() != long.class) {
                query.orderBy(
                        cb.asc(cb.selectCase().when(cb.isNull(root.get("externalDetectedAt")), 1).otherwise(0)),
                        cb.desc(root.get("externalDetectedAt")),
                        cb.desc(root.get("createdAt")),
                        cb.desc(root.get("id"))
                );
            }
            return cb.and(predicates.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };

        int pageNumber = pageable != null ? pageable.getPageNumber() : 0;
        int pageSize = pageable != null ? pageable.getPageSize() : 10;
        org.springframework.data.domain.Pageable unpagedSort = org.springframework.data.domain.PageRequest.of(pageNumber, pageSize);

        return alertRepository.findAll(spec, unpagedSort).map(this::mapToResponse);
    }

    @Transactional(readOnly = true)
    public BackupAlertSummary getSummary(String requestedTenantId) {
        return getSummary(requestedTenantId, null);
    }

    @Transactional(readOnly = true)
    public BackupAlertSummary getSummary(String requestedTenantId, UUID connectionId) {
        String effectiveTenant = resolveEffectiveTenant(requestedTenantId);

        List<BackupAlert> all = effectiveTenant != null && !effectiveTenant.isBlank()
                ? alertRepository.findByTenantId(effectiveTenant)
                : alertRepository.findAll();

        if (connectionId != null) {
            all = all.stream()
                    .filter(a -> connectionId.equals(a.getProviderConnectionId()))
                    .toList();
        }

        BackupAlertSummary s = new BackupAlertSummary();
        s.setTotal((long) all.size());
        s.setRoutine(all.stream().filter(a -> !a.isActionable()).count());

        List<BackupAlert> actionableAlerts = all.stream().filter(BackupAlert::isActionable).toList();
        s.setActionable((long) actionableAlerts.size());
        
        List<BackupAlert> openActionable = actionableAlerts.stream()
                .filter(a -> a.getStatus() == BackupAlertStatus.OPEN)
                .toList();
        s.setOpen((long) openActionable.size());
        s.setAcknowledged(actionableAlerts.stream().filter(a -> a.getStatus() == BackupAlertStatus.ACKNOWLEDGED).count());
        s.setResolved(actionableAlerts.stream().filter(a -> a.getStatus() == BackupAlertStatus.RESOLVED).count());
        s.setCritical(openActionable.stream().filter(a -> a.getSeverity() == com.mspportal.backup.enums.BackupAlertSeverity.CRITICAL).count());
        s.setWarning(openActionable.stream().filter(a -> a.getSeverity() == com.mspportal.backup.enums.BackupAlertSeverity.WARNING).count());

        long affectedClients = openActionable.stream()
                .map(CommvaultAlertImporter::resolveClientKey)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .count();
        s.setAffectedClients(affectedClients);

        return s;
    }

    @Transactional(readOnly = true)
    public BackupAlertResponse getAlert(UUID id, String requestedTenantId) {
        resolveEffectiveTenant(requestedTenantId);
        BackupAlert alert = alertRepository.findById(id).orElseThrow(() -> ApiException.notFound("Alert not found"));
        validateAlertAccess(alert);
        return mapToResponse(alert);
    }

    @Transactional
    public BackupAlertResponse acknowledgeAlert(UUID id, String requestedTenantId) {
        if (!helper.isPlatformUser() && !helper.isCustomerAdmin()) {
            throw ApiException.forbidden("Customer users cannot acknowledge alerts");
        }
        resolveEffectiveTenant(requestedTenantId);
        BackupAlert alert = alertRepository.findById(id).orElseThrow(() -> ApiException.notFound("Alert not found"));
        validateAlertAccess(alert);
        
        if (!alert.isActionable()) {
            throw ApiException.badRequest("Routine alerts cannot be acknowledged or resolved");
        }

        if (alert.getStatus() == BackupAlertStatus.OPEN) {
            alert.setStatus(BackupAlertStatus.ACKNOWLEDGED);
            alert = alertRepository.save(alert);
        }
        return mapToResponse(alert);
    }

    @Transactional
    public BackupAlertResponse resolveAlert(UUID id, String requestedTenantId) {
        if (!helper.isPlatformUser() && !helper.isCustomerAdmin()) {
            throw ApiException.forbidden("Customer users cannot resolve alerts");
        }
        resolveEffectiveTenant(requestedTenantId);
        BackupAlert alert = alertRepository.findById(id).orElseThrow(() -> ApiException.notFound("Alert not found"));
        validateAlertAccess(alert);
        
        if (!alert.isActionable()) {
            throw ApiException.badRequest("Routine alerts cannot be acknowledged or resolved");
        }

        if (alert.getStatus() == BackupAlertStatus.OPEN || alert.getStatus() == BackupAlertStatus.ACKNOWLEDGED) {
            alert.setStatus(BackupAlertStatus.RESOLVED);
            alert.setResolvedAt(Instant.now());
            alert = alertRepository.save(alert);
        }
        return mapToResponse(alert);
    }

    private String resolveEffectiveTenant(String requestedTenantId) {
        String authenticatedTenant = TenantContext.getCurrentTenant();
        if (helper.isPlatformUser()) {
            if (requestedTenantId != null && !requestedTenantId.isBlank()) {
                String requested = requestedTenantId.trim();
                if (authenticatedTenant != null && !authenticatedTenant.isBlank() && !authenticatedTenant.equals(requested)) {
                    throw ApiException.forbidden("Tenant parameter mismatch with active tenant context");
                }
                return requested;
            }
            return authenticatedTenant;
        } else {
            // Customer user: strictly bound to authenticated TenantContext.
            // Any requestedTenantId parameter passed by customer is ignored, ensuring customer never sees or overrides tenant scope.
            if (authenticatedTenant == null || authenticatedTenant.isBlank()) {
                throw ApiException.forbidden("No active tenant context");
            }
            return authenticatedTenant;
        }
    }

    private void validateAlertAccess(BackupAlert alert) {
        String currentTenant = TenantContext.getCurrentTenant();
        if (currentTenant != null) {
            if (!currentTenant.equals(alert.getTenantId())) {
                throw ApiException.forbidden("Alert belongs to another tenant");
            }
        } else if (!helper.isPlatformUser()) {
            throw ApiException.forbidden("No active tenant context");
        }
    }

    private BackupAlertResponse mapToResponse(BackupAlert a) {
        BackupAlertResponse res = new BackupAlertResponse();
        res.setId(a.getId());
        res.setTenantId(a.getTenantId());
        res.setJobId(a.getJobId());
        res.setSeverity(a.getSeverity());
        res.setStatus(a.getStatus());
        res.setTitle(a.getTitle());
        res.setMessage(a.getMessage());
        res.setCreatedAt(a.getCreatedAt());
        res.setResolvedAt(a.getResolvedAt());
        res.setProviderConnectionId(a.getProviderConnectionId());
        res.setProviderName(a.getProviderName());
        res.setProviderObjectId(a.getProviderObjectId());
        res.setProviderSeverity(a.getProviderSeverity());
        res.setExternalDetectedAt(a.getExternalDetectedAt());
        res.setProviderClientId(a.getProviderClientId());
        res.setClientName(a.getClientName());
        res.setActionable(a.isActionable());
        return res;
    }
}
