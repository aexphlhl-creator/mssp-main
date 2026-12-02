package com.mspportal.monitoring.service;

import com.mspportal.common.exception.ApiException;
import com.mspportal.integrationcore.entity.ProviderResourceMapping;
import com.mspportal.integrationcore.enums.ProviderCapability;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import com.mspportal.integrationcore.repository.ProviderRawDataRepository;
import com.mspportal.integrationcore.service.ProviderResourceMappingService;
import com.mspportal.monitoring.dto.*;
import com.mspportal.monitoring.entity.Device;
import com.mspportal.monitoring.entity.DeviceMetric;
import com.mspportal.monitoring.entity.Alert;
import com.mspportal.monitoring.enums.AlertSeverity;
import com.mspportal.monitoring.enums.AlertStatus;
import com.mspportal.monitoring.repository.AlertRepository;
import com.mspportal.monitoring.repository.DeviceMetricRepository;
import com.mspportal.monitoring.repository.DeviceRepository;
import com.mspportal.monitoring.repository.SiteRepository;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import com.mspportal.integrationcore.provider.MonitoringProviderRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeviceService {

    private static final Logger log = LoggerFactory.getLogger(DeviceService.class);

    private final DeviceRepository deviceRepository;
    private final SiteRepository siteRepository;
    private final AlertRepository alertRepository;
    private final DeviceMetricRepository deviceMetricRepository;
    private final ProviderResourceMappingService providerResourceMappingService;
    private final com.mspportal.integrationcore.repository.ProviderResourceMappingRepository mappingRepository;
    private final ProviderRawDataRepository rawDataRepository;
    private final DeviceProviderDataMapper deviceProviderDataMapper;
    private final MonitoringServiceHelper helper;
    private final MonitoringProviderRegistry monitoringProviderRegistry;
    private final ProviderConnectionRepository providerConnectionRepository;
    private final MonitoringSyncService monitoringSyncService;
    private final HostOwnership hostOwnership;
    private final org.springframework.transaction.PlatformTransactionManager transactionManager;
    private final DeviceLocks deviceLocks;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    public DeviceService(DeviceRepository deviceRepository,
                         SiteRepository siteRepository,
                         AlertRepository alertRepository,
                         DeviceMetricRepository deviceMetricRepository,
                         ProviderResourceMappingService providerResourceMappingService,
                         com.mspportal.integrationcore.repository.ProviderResourceMappingRepository mappingRepository,
                         ProviderRawDataRepository rawDataRepository,
                         DeviceProviderDataMapper deviceProviderDataMapper,
                         MonitoringServiceHelper helper,
                         MonitoringProviderRegistry monitoringProviderRegistry,
                         ProviderConnectionRepository providerConnectionRepository,
                         MonitoringSyncService monitoringSyncService,
                         HostOwnership hostOwnership,
                         org.springframework.transaction.PlatformTransactionManager transactionManager,
                         DeviceLocks deviceLocks,
                         org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.deviceRepository = deviceRepository;
        this.siteRepository = siteRepository;
        this.alertRepository = alertRepository;
        this.deviceMetricRepository = deviceMetricRepository;
        this.providerResourceMappingService = providerResourceMappingService;
        this.mappingRepository = mappingRepository;
        this.rawDataRepository = rawDataRepository;
        this.deviceProviderDataMapper = deviceProviderDataMapper;
        this.helper = helper;
        this.monitoringProviderRegistry = monitoringProviderRegistry;
        this.providerConnectionRepository = providerConnectionRepository;
        this.monitoringSyncService = monitoringSyncService;
        this.hostOwnership = hostOwnership;
        this.transactionManager = transactionManager;
        this.deviceLocks = deviceLocks;
        this.jdbc = jdbc;
    }

    // No outer transaction: each write commits on its own so the sync that follows can see the new devices.
    public com.mspportal.monitoring.dto.ImportDeviceResult importDevices(com.mspportal.monitoring.dto.ImportDeviceRequest request, String requestedTenantId) {
        if (request.getResources() == null || request.getResources().isEmpty()) {
            throw ApiException.badRequest("Choose at least one host to import"); // before the provider is asked
        }
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            // Verify site exists and belongs to this tenant
            if (request.getSiteId() != null) {
                siteRepository.findById(request.getSiteId()).orElseThrow(() -> ApiException.notFound("Site not found"));
            }

            int newlyCreated = 0;
            int updated = 0;
            int alreadyImported = 0;
            int failed = 0;
            List<com.mspportal.monitoring.dto.ImportDeviceResult.Rejected> rejected = new ArrayList<>();

            com.mspportal.integrationcore.entity.ProviderConnection connection = connectionOfThisTenant(request.getProviderConnectionId());
            // The browser only says which hosts to import; names, addresses and status come from the provider itself.
            java.util.Map<String, com.mspportal.integrationcore.dto.DiscoveredResource> current = new java.util.HashMap<>();
            hostsOf(connection).forEach(r -> current.put(r.getExternalId(), r));

            for (com.mspportal.integrationcore.dto.DiscoveredResource requested : request.getResources()) {
                com.mspportal.integrationcore.dto.DiscoveredResource res = current.get(requested.getExternalId());
                if (res == null) {
                    log.warn("Import skipped: host {} not found at provider connection {}", requested.getExternalId(), connection.getId());
                    failed++;
                    continue;
                }
                try {
                    // one transaction per host: the lock makes the ownership check and the new mapping one step
                    Imported outcome = new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(tx -> {
                        hostOwnership.lockServer(connection.getId());
                        HostOwnership.Owner owner = hostOwnership.ownerElsewhere(connection.getId(), res.getExternalId());
                        if (owner != null) {
                            rejected.add(new com.mspportal.monitoring.dto.ImportDeviceResult.Rejected(res.getExternalId(), res.getName(),
                                    owner.reason()));
                            return null;
                        }
                        HostOwnership.LostDevice lost = hostOwnership.lostElsewhere(connection.getId(), res.getExternalId());
                        if (lost == null) {
                            return importHost(request, res);
                        }
                        if (lost.syncing()) { // the lock above keeps a new run from starting; as deleting a device, ask to try again
                            rejected.add(new com.mspportal.monitoring.dto.ImportDeviceResult.Rejected(res.getExternalId(), res.getName(),
                                    "A sync of '" + lost.connection() + "' is running; try again in a few seconds."));
                            return null;
                        }
                        return moveHere(connection.getId(), lost, res);
                    });
                    if (outcome == null) {
                        log.warn("Import rejected: host {} of connection {}", res.getExternalId(), connection.getId());
                    } else {
                        switch (outcome) {
                            case CREATED -> newlyCreated++;
                            case MOVED -> updated++;
                            case UNCHANGED -> alreadyImported++;
                        }
                    }
                } catch (Exception e) {
                    log.error("Failed to import resource {}: {}", res.getExternalId(), e.getMessage(), e);
                    failed++;
                }
            }

            log.info("[SYNC] connectionId={}, provider=ZABBIX, discoveredHosts={}, importedDevices={}",
                    request.getProviderConnectionId(), "ZABBIX", request.getResources().size(), newlyCreated);

            try {
                monitoringSyncService.syncConnection(request.getProviderConnectionId());
            } catch (Exception e) {
                log.warn("Sync after import failed for connection {}: {}", request.getProviderConnectionId(), e.getMessage(), e);
            }

            com.mspportal.monitoring.dto.ImportDeviceResult result = new com.mspportal.monitoring.dto.ImportDeviceResult(newlyCreated, updated, alreadyImported, failed);
            result.setRejected(rejected);
            return result;
        });
    }

    /**
     * What Import Devices would do now with each host of the connection, decided by the rules import applies: another
     * connection owning the host blocks it ({@link #importDevices} refuses it with the same reason), a device of this
     * connection changes site, a device another connection lost moves here, anything else is created. A snapshot: import
     * checks again under the server lock.
     */
    public List<ImportCandidate> importCandidates(UUID connectionId, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            com.mspportal.integrationcore.entity.ProviderConnection connection = connectionOfThisTenant(connectionId);
            if (!connection.isEnabled()) {
                throw ApiException.conflict("Provider connection is disabled"); // as discovery: a connection switched off is not asked
            }
            List<com.mspportal.integrationcore.dto.DiscoveredResource> hosts = hostsOf(connection);
            List<String> hostIds = hosts.stream().map(com.mspportal.integrationcore.dto.DiscoveredResource::getExternalId).toList();
            Map<String, HostOwnership.Owner> owners = hostOwnership.ownersElsewhere(connection.getId(), hostIds);
            Map<String, HostOwnership.LostDevice> lostDevices = hostOwnership.lostElsewhere(connection.getId(), hostIds);
            Map<String, UUID> linked = new HashMap<>();
            mappingRepository.findByProviderConnectionIdAndResourceType(connection.getId(), ProviderResourceType.DEVICE)
                    .forEach(m -> linked.put(m.getExternalResourceId(), m.getInternalResourceId()));
            Map<UUID, Device> devices = deviceRepository.findAllById(linked.values()).stream()
                    .collect(Collectors.toMap(Device::getId, d -> d));
            return hosts.stream().map(com.mspportal.integrationcore.dto.DiscoveredResource::forBrowser).map(host -> {
                HostOwnership.Owner owner = owners.get(host.getExternalId());
                HostOwnership.LostDevice lost = lostDevices.get(host.getExternalId());
                Device device = devices.get(linked.get(host.getExternalId())); // a link whose device was deleted makes a new one
                ImportCandidate.Status status = owner != null ? ImportCandidate.Status.BLOCKED
                        : device != null ? ImportCandidate.Status.IN_PORTAL
                        : lost != null ? ImportCandidate.Status.MOVES_HERE : ImportCandidate.Status.NEW;
                return new ImportCandidate(host.getExternalId(), host.getName(), host.getType(), host.getRawProperties(), status,
                        switch (status) {
                            case IN_PORTAL -> device.getSiteId();
                            case MOVES_HERE -> lost.siteId();
                            default -> null;
                        },
                        status == ImportCandidate.Status.BLOCKED ? owner.reason() : status == ImportCandidate.Status.MOVES_HERE ? lost.reason() : null);
            }).toList();
        });
    }

    private com.mspportal.integrationcore.entity.ProviderConnection connectionOfThisTenant(UUID connectionId) {
        com.mspportal.integrationcore.entity.ProviderConnection connection = providerConnectionRepository.findByIdNative(connectionId)
                .orElseThrow(() -> ApiException.notFound("Connection not found"));
        if (!connection.getTenantId().equals(com.mspportal.common.tenant.TenantContext.getCurrentTenant())) {
            throw new org.springframework.security.access.AccessDeniedException("Provider connection belongs to a different tenant");
        }
        return connection;
    }

    /** The hosts the provider reports for the connection now; a provider failure reaches the MSP staff with its reason. */
    private List<com.mspportal.integrationcore.dto.DiscoveredResource> hostsOf(com.mspportal.integrationcore.entity.ProviderConnection connection) {
        if (connection.readsNoHost()) {
            return List.of(); // its host groups all went to other connections
        }
        com.mspportal.integrationcore.provider.MonitoringProvider provider = monitoringProviderRegistry.resolveOrThrow(connection.getProviderName());
        try {
            return provider.discoverDevices(connection.getId());
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            // the provider failed (unreachable, refused, scope unreadable)
            log.warn("Connection {} could not read the hosts: {}", connection.getId(), e.getMessage());
            throw ApiException.providerFailed(e.getMessage());
        }
    }

    /** What importing one host did: a new device, an existing one moved to the chosen site or to this connection, or one already there. */
    private enum Imported { CREATED, MOVED, UNCHANGED }

    /** Imports one host the provider reported into the chosen site (null: no site), the device new or not. */
    private Imported importHost(com.mspportal.monitoring.dto.ImportDeviceRequest request, com.mspportal.integrationcore.dto.DiscoveredResource res) {
        java.util.Optional<com.mspportal.integrationcore.entity.ProviderResourceMapping> mappingOpt = 
            mappingRepository.findByProviderConnectionIdAndResourceTypeAndExternalResourceId(
                request.getProviderConnectionId(), ProviderResourceType.DEVICE, res.getExternalId());
        
        Device device;
        if (mappingOpt.isPresent()) {
            com.mspportal.integrationcore.entity.ProviderResourceMapping mapping = mappingOpt.get();
            device = deviceRepository.findById(mapping.getInternalResourceId()).orElse(null);
            
            if (device != null) {
                updateFromProvider(device, res);
                // the dialog lists this move before it is made, and an existing host is only imported when picked
                boolean moved = !java.util.Objects.equals(device.getSiteId(), request.getSiteId());
                device.setSiteId(request.getSiteId());
                deviceRepository.saveAndFlush(device);
                
                providerResourceMappingService.upsert(
                    request.getProviderConnectionId(), ProviderResourceType.DEVICE,
                    res.getExternalId(), null, device.getId());
                    
                return moved ? Imported.MOVED : Imported.UNCHANGED;
            }
        }
        
        // Not found or device was deleted
        device = new Device();
        device.setSiteId(request.getSiteId());
        device.setHostname(res.getName() != null ? res.getName() : "Unknown");
        device.setDisplayName(res.getName() != null ? res.getName() : device.getHostname());
        
        String ipAddress = res.getRawProperties() != null ? (String) res.getRawProperties().get("ipAddress") : null;
        device.setIpAddress(ipAddress);
        
        if (res.getType() != null) {
            try {
                device.setDeviceType(com.mspportal.monitoring.enums.DeviceType.valueOf(res.getType().toUpperCase()));
            } catch(Exception e) {
                device.setDeviceType(com.mspportal.monitoring.enums.DeviceType.OTHER);
            }
        } else {
            device.setDeviceType(com.mspportal.monitoring.enums.DeviceType.OTHER);
        }
        
        String status = res.getRawProperties() != null ? (String) res.getRawProperties().get("status") : null;
        if (status != null) {
            try {
                device.setStatus(com.mspportal.monitoring.enums.DeviceStatus.valueOf(status.toUpperCase()));
            } catch(Exception e) {
                device.setStatus(com.mspportal.monitoring.enums.DeviceStatus.UNKNOWN);
            }
        } else {
            device.setStatus(com.mspportal.monitoring.enums.DeviceStatus.UNKNOWN);
        }
        
        device.setMonitoringEnabled(true);
        
        Device saved = deviceRepository.saveAndFlush(device);
        
        log.info("[MAPPING] deviceId={}, resourceType=DEVICE, externalHostId={}, connectionId={}",
                saved.getId(), res.getExternalId(), request.getProviderConnectionId());

        providerResourceMappingService.upsert(
            request.getProviderConnectionId(), ProviderResourceType.DEVICE,
            res.getExternalId(), null, saved.getId());
            
        return Imported.CREATED;
    }

    /** The device goes on through this connection, in its site: moving a host group must not regroup its devices. */
    private Imported moveHere(UUID connectionId, HostOwnership.LostDevice lost, com.mspportal.integrationcore.dto.DiscoveredResource res) {
        hostOwnership.moveHere(connectionId, lost);
        log.info("[MAPPING] deviceId={}, externalHostId={}, moved from connectionId={} to connectionId={}",
                lost.deviceId(), res.getExternalId(), lost.connectionId(), connectionId);
        Device device = deviceRepository.findById(lost.deviceId()).orElseThrow(() -> ApiException.notFound("Device not found"));
        updateFromProvider(device, res);
        deviceRepository.saveAndFlush(device);
        providerResourceMappingService.upsert(connectionId, ProviderResourceType.DEVICE, res.getExternalId(), null, device.getId());
        return Imported.MOVED;
    }

    /** Updates the device with provider data only if provider gave it. */
    private void updateFromProvider(Device device, com.mspportal.integrationcore.dto.DiscoveredResource res) {
        if (res.getName() != null) device.rename(res.getName());

        String ipAddress = res.getRawProperties() != null ? (String) res.getRawProperties().get("ipAddress") : null;
        if (ipAddress != null) device.setIpAddress(ipAddress);
        // The type is guessed once, when the device is created; people may have corrected it since.

        String status = res.getRawProperties() != null ? (String) res.getRawProperties().get("status") : null;
        if (status != null) {
            try {
                device.setStatus(com.mspportal.monitoring.enums.DeviceStatus.valueOf(status.toUpperCase()));
            } catch(Exception e) {
                device.setStatus(com.mspportal.monitoring.enums.DeviceStatus.UNKNOWN);
            }
        }
    }

    @Transactional
    public DeviceResponse createDevice(CreateDeviceRequest request, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            // Verify site exists and belongs to this tenant
            if (request.getSiteId() != null) {
                siteRepository.findById(request.getSiteId()).orElseThrow(() -> ApiException.notFound("Site not found"));
            }

            Device device = new Device();
            device.setSiteId(request.getSiteId());
            device.setHostname(request.getHostname());
            device.setDisplayName(request.getDisplayName());
            device.setIpAddress(request.getIpAddress());
            device.setDeviceType(request.getDeviceType());
            device.setOperatingSystem(request.getOperatingSystem());
            device.setStatus(request.getStatus());
            if (request.getMonitoringEnabled() != null) device.setMonitoringEnabled(request.getMonitoringEnabled());

            Device saved = deviceRepository.save(device);
            return mapToResponse(saved);
        });
    }

    @Transactional(readOnly = true)
    public List<DeviceResponse> listDevices(String requestedTenantId, UUID siteId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            List<Device> devices;
            if (siteId != null) {
                // Since Device extends BaseTenantEntity, this is implicitly scoped to the active tenant
                devices = deviceRepository.findBySiteId(siteId);
            } else {
                devices = deviceRepository.findAll();
            }
            return devices.stream().map(this::mapToResponse).collect(Collectors.toList());
        });
    }

    @Transactional(readOnly = true)
    public DeviceResponse getDevice(UUID id, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Device device = deviceRepository.findById(id).orElseThrow(() -> ApiException.notFound("Device not found"));
            return mapToResponse(device);
        });
    }

    /**
     * Returns an enriched DeviceDetailResponse by loading the base device data
     * and then extracting additional fields from ProviderRawData payloads.
     * Only populates sections that the connected provider actually exposes.
     */
    @Transactional(readOnly = true)
    public DeviceDetailResponse getDeviceDetail(UUID id, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Device device = deviceRepository.findById(id)
                    .orElseThrow(() -> ApiException.notFound("Device not found"));

            // Build base response
            DeviceResponse base = mapToResponse(device);
            DeviceDetailResponse detail = new DeviceDetailResponse();

            // Copy all base fields
            detail.setId(base.getId());
            detail.setTenantId(base.getTenantId());
            detail.setSiteId(base.getSiteId());
            detail.setSiteName(base.getSiteName());
            detail.setHostname(base.getHostname());
            detail.setDisplayName(base.getDisplayName());
            detail.setIpAddress(base.getIpAddress());
            detail.setDeviceType(base.getDeviceType());
            detail.setOperatingSystem(base.getOperatingSystem());
            detail.setStatus(base.getStatus());
            detail.setMonitoringEnabled(base.isMonitoringEnabled());
            detail.setLastSeenAt(base.getLastSeenAt());
            detail.setLastDataAt(base.getLastDataAt());
            detail.setCreatedAt(base.getCreatedAt());
            detail.setUpdatedAt(base.getUpdatedAt());
            detail.setAlertCount(base.getAlertCount());
            detail.setAcknowledgedAlertCount(base.getAcknowledgedAlertCount());
            detail.setCriticalAlertCount(base.getCriticalAlertCount());
            detail.setWarningAlertCount(base.getWarningAlertCount());
            detail.setCpuUsage(base.getCpuUsage());
            detail.setMemoryUsage(base.getMemoryUsage());
            detail.setDiskUsage(base.getDiskUsage());
            detail.setProviderMappings(base.getProviderMappings());

            // Accumulate capabilities
            Set<String> capabilitySet = new LinkedHashSet<>();
            capabilitySet.add(ProviderCapability.DEVICE_CORE.name());

            // Infer from existing base data
            if (base.getCpuUsage() != null || base.getMemoryUsage() != null || base.getDiskUsage() != null) {
                capabilitySet.add(ProviderCapability.DEVICE_METRICS.name());
            }
            if (base.getAlertCount() > 0) {
                capabilitySet.add(ProviderCapability.DEVICE_ALERTS.name());
            }

            // Enrich from ProviderRawData for each provider mapping
            List<ProviderResourceMapping> mappings =
                    mappingRepository.findByInternalResourceIdAndResourceType(id, ProviderResourceType.DEVICE);

            // Build activity events from mapping metadata
            List<ActivityEvent> activityEvents = new ArrayList<>();
            for (ProviderResourceMapping mapping : mappings) {
                try {
                    com.mspportal.integrationcore.entity.ProviderConnection conn = mapping.getProviderConnection();
                    if (conn == null) continue;

                    // Add activity event for the sync
                    if (mapping.getLastSyncedAt() != null) {
                        ActivityEvent syncEvent = new ActivityEvent();
                        syncEvent.setTimestamp(mapping.getLastSyncedAt());
                        syncEvent.setEventType("SYNC");
                        syncEvent.setActor(conn.getDisplayName() != null ? conn.getDisplayName() : conn.getProviderName());
                        syncEvent.setDescription("Device synchronized from " + conn.getProviderName());
                        activityEvents.add(syncEvent);
                    }

                    // Enrich from latest raw data for this provider resource
                    rawDataRepository.findFirstByProviderConnectionIdAndResourceTypeAndProviderObjectIdOrderByCollectedAtDesc(
                                    conn.getId(), ProviderResourceType.DEVICE.name(), mapping.getExternalResourceId())
                            .ifPresent(rawData -> deviceProviderDataMapper.enrich(
                                    detail, rawData, conn.getCapabilities(), capabilitySet));

                } catch (Exception e) {
                    // Don't fail entire response if one mapping fails to enrich
                }
            }

            if (!activityEvents.isEmpty()) {
                activityEvents.sort(Comparator.comparing(ActivityEvent::getTimestamp).reversed());
                detail.setActivityEvents(activityEvents);
                capabilitySet.add(ProviderCapability.DEVICE_ACTIVITY.name());
            }

            detail.setCapabilities(capabilitySet);
            return detail;
        });
    }

    @Transactional
    public DeviceResponse updateDevice(UUID id, UpdateDeviceRequest request, String requestedTenantId) {
        return helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Device device = deviceRepository.findById(id).orElseThrow(() -> ApiException.notFound("Device not found"));
            
            if (request.isSiteIdSent()) {
                if (request.getSiteId() != null) {
                    siteRepository.findById(request.getSiteId()).orElseThrow(() -> ApiException.notFound("Site not found"));
                }
                device.setSiteId(request.getSiteId());
            }
            if (request.getHostname() != null) {
                if (request.getHostname().isBlank()) throw ApiException.badRequest("Invalid value for 'hostname'"); // as for a site's name
                device.setHostname(request.getHostname());
            }
            if (request.getDisplayName() != null) device.setDisplayName(request.getDisplayName());
            if (request.getIpAddress() != null) device.setIpAddress(request.getIpAddress());
            if (request.getDeviceType() != null) device.setDeviceType(request.getDeviceType());
            if (request.getOperatingSystem() != null) device.setOperatingSystem(request.getOperatingSystem());
            if (request.getStatus() != null) device.setStatus(request.getStatus());
            if (request.getMonitoringEnabled() != null) device.setMonitoringEnabled(request.getMonitoringEnabled());

            Device saved = deviceRepository.save(device);
            return mapToResponse(saved);
        });
    }

    @Transactional
    public void deleteDevice(UUID id, String requestedTenantId) {
        helper.withTenantImpersonationResult(requestedTenantId, () -> {
            Device device = deviceRepository.findById(id).orElseThrow(() -> ApiException.notFound("Device not found"));
            deviceLocks.lockDeviceForDelete(id); // §16: its connections, then the device, before any row hanging off them
            // a sync run of its connection in flight still has the device in its lists and would write for it after the
            // delete (an alert step failed by the foreign key, its mapping saved back); a new run cannot start meanwhile:
            // taking the lease writes the connection row locked above. As Sync Now, ask to try again.
            List<String> running = jdbc.queryForList("SELECT COALESCE(c.display_name, c.provider_name) FROM provider_connections c"
                    + " JOIN provider_resource_mappings m ON m.provider_connection_id = c.id WHERE m.resource_type = 'DEVICE'"
                    + " AND m.internal_resource_id = ? AND c.sync_lease_owner IS NOT NULL AND c.sync_lease_until > CURRENT_TIMESTAMP",
                    String.class, id);
            if (!running.isEmpty()) {
                throw ApiException.conflict("A sync of '" + running.get(0) + "' is running; try again in a few seconds.");
            }
            // shortcut: tickets.device_id has no foreign key, so a ticket raised for the device during its delete is not
            // counted (it keeps a dead device id); upgrade with that key (ON DELETE SET NULL), as V48 gave tickets.site_id
            long unresolved = UnresolvedTickets.of(jdbc, device.getTenantId(), "device_id", id);
            if (unresolved > 0) {
                throw ApiException.conflict("This device still has " + unresolved + " unresolved ticket(s). Resolve or close them, "
                        + "or link them to another device, before deleting it.");
            }
            // its provider links, and its alerts' (which go with it), mean nothing without it, and no foreign key removes them
            jdbc.update("DELETE FROM provider_resource_mappings WHERE tenant_id = ? AND resource_type = 'ALERT'"
                    + " AND internal_resource_id IN (SELECT id FROM alerts WHERE tenant_id = ? AND device_id = ?)",
                    device.getTenantId(), device.getTenantId(), id);
            jdbc.update("DELETE FROM provider_resource_mappings WHERE tenant_id = ? AND resource_type = 'DEVICE' AND internal_resource_id = ?",
                    device.getTenantId(), id);
            deviceRepository.delete(device);
            return null;
        });
    }

    public DeviceResponse mapToResponse(Device d) {
        DeviceResponse r = new DeviceResponse();
        r.setId(d.getId());
        r.setTenantId(d.getTenantId());
        r.setSiteId(d.getSiteId());
        r.setHostname(d.getHostname());
        r.setDisplayName(d.getDisplayName());
        r.setIpAddress(d.getIpAddress());
        r.setDeviceType(d.getDeviceType());
        r.setOperatingSystem(d.getOperatingSystem());
        r.setStatus(d.getStatus());
        r.setMonitoringEnabled(d.isMonitoringEnabled());
        r.setLastSeenAt(d.getLastSeenAt());
        r.setCreatedAt(d.getCreatedAt());
        r.setUpdatedAt(d.getUpdatedAt());
        
        if (d.getSiteId() != null) {
            siteRepository.findById(d.getSiteId()).ifPresent(s -> r.setSiteName(s.getName()));
        }
        
        // as on the dashboard (ActiveAlerts); the device's own mappings say whether its host is missing, no other query
        List<ProviderResourceMapping> mappings = providerResourceMappingService.getMappingsForResource(ProviderResourceType.DEVICE, d.getId());
        java.util.Set<List<UUID>> missing = mappings.stream()
                .filter(m -> m.getSyncStatus() == com.mspportal.integrationcore.enums.MappingSyncStatus.STALE)
                .map(m -> List.of(m.getProviderConnection().getId(), d.getId())).collect(Collectors.toSet());
        List<Alert> active = alertRepository.findByDeviceIdAndStatusIn(d.getId(), ActiveAlerts.NOT_RESOLVED).stream()
                .filter(a -> ActiveAlerts.isActive(missing, a)).toList();
        r.setAlertCount(active.size());
        r.setAcknowledgedAlertCount(active.stream().filter(a -> a.getStatus() == AlertStatus.ACKNOWLEDGED).count());
        r.setCriticalAlertCount(active.stream().filter(a -> a.getSeverity() == AlertSeverity.CRITICAL).count());
        r.setWarningAlertCount(active.stream().filter(a -> a.getSeverity() == AlertSeverity.WARNING).count());
        
        deviceMetricRepository.findFirstByDeviceIdOrderByCollectedAtDesc(d.getId())
                .ifPresent(m -> {
                    r.setCpuUsage(m.getCpuUsage());
                    r.setMemoryUsage(m.getMemoryUsage());
                    r.setDiskUsage(m.getDiskUsage());
                    r.setLastDataAt(m.getCollectedAt());
                });

                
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
            // OK and PARTIAL present values as current, so they are only as fresh as their check: not shown as current
            // when the connection has stopped syncing, or when it syncs but this device was left unchecked. Every other
            // status already says the values are not current or hides them (stale, sync failed, disabled, gone...).
            if ("MONITORING".equals(pms.getProviderType()) && (m.getDataStatus() == com.mspportal.integrationcore.enums.DataStatus.OK
                    || m.getDataStatus() == com.mspportal.integrationcore.enums.DataStatus.PARTIAL)) {
                Instant cutoff = Instant.now().minus(com.mspportal.integrationcore.entity.ProviderConnection.SYNC_OVERDUE_AFTER);
                Instant lastSync = m.getProviderConnection().getLastSyncAt();
                String why = null;
                if (lastSync == null || lastSync.isBefore(cutoff)) {
                    why = lastSync != null ? "No sync since " + lastSync : "Never synced";
                } else if (m.getDataCheckedAt() == null || m.getDataCheckedAt().isBefore(cutoff)) {
                    why = (m.getDataCheckedAt() != null ? "Not checked since " + m.getDataCheckedAt() : "Never checked")
                            + ": the connection syncs, but this device was not checked";
                }
                if (why != null) {
                    // the last status still tells why a value is missing (e.g. "Missing: Disk"), so it stays in the detail
                    String last = pms.getDataStatus() == null ? "" : "; last status: " + pms.getDataStatus()
                            + (pms.getDataDetail() != null ? " (" + pms.getDataDetail() + ")" : "");
                    pms.setDataStatus("NOT_CHECKED");
                    pms.setDataDetail(why + last);
                }
            }
            return pms;
        }).collect(Collectors.toList()));
        
        return r;
    }
}
