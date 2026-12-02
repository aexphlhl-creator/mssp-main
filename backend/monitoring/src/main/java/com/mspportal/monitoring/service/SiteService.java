package com.mspportal.monitoring.service;

import com.mspportal.common.exception.ApiException;
import com.mspportal.common.tenant.TenantContext;
import com.mspportal.integrationcore.entity.ProviderResourceMapping;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import com.mspportal.integrationcore.service.ProviderResourceMappingService;
import com.mspportal.monitoring.dto.CreateSiteRequest;
import com.mspportal.monitoring.dto.ProviderMappingSummary;
import com.mspportal.monitoring.dto.SiteResponse;
import com.mspportal.monitoring.dto.UpdateSiteRequest;
import com.mspportal.monitoring.entity.Site;
import com.mspportal.monitoring.enums.DeviceStatus;
import com.mspportal.monitoring.enums.SiteStatus;
import com.mspportal.monitoring.enums.AlertStatus;
import com.mspportal.monitoring.repository.AlertRepository;
import com.mspportal.monitoring.repository.DeviceRepository;
import com.mspportal.monitoring.repository.SiteRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class SiteService {

    private final SiteRepository siteRepository;
    private final DeviceRepository deviceRepository;
    private final AlertRepository alertRepository;
    private final ProviderResourceMappingService providerResourceMappingService;
    private final MonitoringServiceHelper helper;
    private final DeviceLocks deviceLocks;
    private final MissingHosts missingHosts;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    public SiteService(SiteRepository siteRepository, 
                       DeviceRepository deviceRepository,
                       AlertRepository alertRepository,
                       ProviderResourceMappingService providerResourceMappingService,
                       MonitoringServiceHelper helper,
                       DeviceLocks deviceLocks,
                       MissingHosts missingHosts,
                       org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.siteRepository = siteRepository;
        this.deviceRepository = deviceRepository;
        this.alertRepository = alertRepository;
        this.providerResourceMappingService = providerResourceMappingService;
        this.helper = helper;
        this.deviceLocks = deviceLocks;
        this.missingHosts = missingHosts;
        this.jdbc = jdbc;
    }

    @Transactional
    public SiteResponse createSite(CreateSiteRequest request, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Site site = new Site();
            site.setName(request.getName());
            String code = code(request.getIdentifier());
            codeFree(code, null);
            site.setIdentifier(code);
            site.setDescription(request.getDescription());
            site.setAddress(request.getAddress());
            site.setCity(request.getCity());
            site.setCountry(request.getCountry());
            site.setTimezone(request.getTimezone());
            site.setStatus(request.getStatus() != null ? request.getStatus() : SiteStatus.ACTIVE); // the column needs one

            Site saved = siteRepository.save(site);
            return mapToResponse(saved);
        });
    }

    @Transactional(readOnly = true)
    public List<SiteResponse> listSites(String requestedTenantId, String statusFilter) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            List<Site> sites;
            if (statusFilter != null && !statusFilter.isEmpty()) {
                sites = siteRepository.findAll().stream()
                        .filter(s -> s.getStatus() != null && s.getStatus().name().equalsIgnoreCase(statusFilter))
                        .collect(Collectors.toList());
            } else {
                sites = siteRepository.findAll();
            }
            var missing = missingHosts.now(); // once for the whole list, as AlertService.listAlerts does
            return sites.stream().map(site -> mapToResponse(site, missing)).collect(Collectors.toList());
        });
    }

    @Transactional(readOnly = true)
    public SiteResponse getSite(UUID id, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Site site = siteRepository.findById(id).orElseThrow(() -> ApiException.notFound("Site not found"));
            return mapToResponse(site);
        });
    }

    @Transactional
    public SiteResponse updateSite(UUID id, UpdateSiteRequest request, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Site site = siteRepository.findById(id).orElseThrow(() -> ApiException.notFound("Site not found"));
            if (request.getName() != null) {
                if (request.getName().isBlank()) {
                    throw ApiException.badRequest("Invalid value for 'name'"); // what create's @NotBlank answers
                }
                site.setName(request.getName());
            }
            if (request.getIdentifier() != null) {
                String code = code(request.getIdentifier());
                codeFree(code, site.getId());
                site.setIdentifier(code);
            }
            if (request.getDescription() != null) site.setDescription(request.getDescription());
            if (request.getAddress() != null) site.setAddress(request.getAddress());
            if (request.getCity() != null) site.setCity(request.getCity());
            if (request.getCountry() != null) site.setCountry(request.getCountry());
            if (request.getTimezone() != null) site.setTimezone(request.getTimezone());
            if (request.getStatus() != null) site.setStatus(request.getStatus());

            Site saved = siteRepository.save(site);
            return mapToResponse(saved);
        });
    }

    @Transactional
    public void deleteSite(UUID id, String requestedTenantId) {
        helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Site site = siteRepository.findById(id).orElseThrow(() -> ApiException.notFound("Site not found"));
            deviceLocks.lockSiteForDelete(site.getId()); // §16: the cascade must not meet a sync holding its devices in another order
            // after the lock: a new ticket for the site checks its foreign key on the locked row, so it waits for this
            long unresolved = unresolvedTickets(site);
            if (unresolved > 0) {
                throw ApiException.conflict("This site still has " + unresolved + " unresolved ticket(s). Resolve or close them, "
                        + "or move them to another site, before deleting it.");
            }
            // its links to provider groups mean nothing without it, and no foreign key would remove them
            jdbc.update("DELETE FROM provider_resource_mappings WHERE tenant_id = ? AND resource_type = 'SITE' AND internal_resource_id = ?",
                    site.getTenantId(), site.getId());
            siteRepository.delete(site);
            return null;
        });
    }

    private SiteResponse mapToResponse(Site s) {
        return mapToResponse(s, missingHosts.now());
    }

    /**
     * Tickets belong to the ticketing module, which depends on this one: counted in SQL, the tenant named here as no
     * tenant filter applies to plain SQL. Unresolved: open, in progress or pending.
     */
    private long unresolvedTickets(Site s) {
        return UnresolvedTickets.of(jdbc, s.getTenantId(), "site_id", s.getId());
    }

    /** A site code as kept: trimmed, and an empty one is none. */
    private static String code(String identifier) {
        return identifier == null || identifier.isBlank() ? null : identifier.trim();
    }

    /** A site code is unique within the tenant, whatever its case (V48 keeps it so in the database too). */
    private void codeFree(String code, UUID siteId) {
        if (code == null) {
            return;
        }
        siteRepository.findFirstByIdentifierIgnoreCase(code).filter(other -> !other.getId().equals(siteId)).ifPresent(other -> {
            throw ApiException.conflict("Identifier " + other.getIdentifier() + " is already used by site " + other.getName());
        });
    }

    private SiteResponse mapToResponse(Site s, java.util.Set<List<UUID>> missing) {
        SiteResponse r = new SiteResponse();
        r.setId(s.getId());
        r.setTenantId(s.getTenantId());
        r.setName(s.getName());
        r.setIdentifier(s.getIdentifier());
        r.setDescription(s.getDescription());
        r.setAddress(s.getAddress());
        r.setCity(s.getCity());
        r.setCountry(s.getCountry());
        r.setTimezone(s.getTimezone());
        r.setStatus(s.getStatus());
        r.setCreatedAt(s.getCreatedAt());
        r.setUpdatedAt(s.getUpdatedAt());

        // Fill dynamic metrics
        r.setDeviceCount(deviceRepository.countBySiteId(s.getId()));
        r.setOnlineDeviceCount(deviceRepository.countBySiteIdAndStatus(s.getId(), DeviceStatus.ONLINE));

        List<UUID> deviceIds = deviceRepository.findIdsBySiteId(s.getId());
        if (!deviceIds.isEmpty()) {
            // as on the dashboard (ActiveAlerts)
            var active = alertRepository.findByDeviceIdInAndStatusIn(deviceIds, ActiveAlerts.NOT_RESOLVED).stream()
                    .filter(a -> ActiveAlerts.isActive(missing, a)).toList();
            r.setActiveAlertCount(active.size());
            r.setCriticalAlertCount(active.stream().filter(a -> a.getSeverity() == com.mspportal.monitoring.enums.AlertSeverity.CRITICAL).count());
            r.setWarningAlertCount(active.stream().filter(a -> a.getSeverity() == com.mspportal.monitoring.enums.AlertSeverity.WARNING).count());
        } else {
            r.setActiveAlertCount(0);
            r.setCriticalAlertCount(0);
            r.setWarningAlertCount(0);
        }

        r.setUnresolvedTicketCount(unresolvedTickets(s));

        // Fill provider mappings
        List<ProviderResourceMapping> mappings = providerResourceMappingService.getMappingsForResource(ProviderResourceType.SITE, s.getId());
        r.setProviderMappings(mappings.stream().map(m -> {
            ProviderMappingSummary pms = new ProviderMappingSummary();
            pms.setProviderConnectionId(m.getProviderConnection().getId());
            pms.setProviderName(m.getProviderConnection().getProviderName());
            pms.setProviderDisplayName(m.getProviderConnection().getDisplayName() != null ? m.getProviderConnection().getDisplayName() : m.getProviderConnection().getProviderName());
            pms.setProviderType(m.getProviderConnection().getProviderType().name());
            pms.setExternalResourceId(m.getExternalResourceId());
            pms.setSyncStatus(m.getSyncStatus().name());
            pms.setLastSyncedAt(m.getLastSyncedAt());
            pms.setDataStatus(m.getDataStatus() != null ? m.getDataStatus().name() : null);
            pms.setDataDetail(m.getDataDetail());
            pms.setDataCheckedAt(m.getDataCheckedAt());
            return pms;
        }).collect(Collectors.toList()));

        return r;
    }
}
