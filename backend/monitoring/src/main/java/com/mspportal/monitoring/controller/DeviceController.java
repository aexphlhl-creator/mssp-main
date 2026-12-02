package com.mspportal.monitoring.controller;

import com.mspportal.monitoring.dto.CreateDeviceRequest;
import com.mspportal.monitoring.dto.DeviceDetailResponse;
import com.mspportal.monitoring.dto.DeviceResponse;
import com.mspportal.monitoring.dto.UpdateDeviceRequest;
import com.mspportal.monitoring.service.DeviceService;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/monitoring/devices")
@PreAuthorize("@entitlement.has('MONITORING_BASIC')")
public class DeviceController {

    // Devices and sites come from provider imports and are kept current by sync, so only the MSP edits them
    private static final String MSP_WRITE = "hasAnyRole('PLATFORM_ADMIN', 'PLATFORM_TECH') and @entitlement.has('MONITORING_BASIC')";

    private final DeviceService deviceService;

    public DeviceController(DeviceService deviceService) {
        this.deviceService = deviceService;
    }

    @PostMapping("/import")
    @PreAuthorize(MSP_WRITE) // importing provider hosts is MSP work, and only for a plan with monitoring
    public com.mspportal.monitoring.dto.ImportDeviceResult importDevices(
            @RequestBody com.mspportal.monitoring.dto.ImportDeviceRequest request,
            @RequestParam(required = false) String tenantId) {
        return deviceService.importDevices(request, tenantId);
    }

    @GetMapping("/import-candidates")
    @PreAuthorize(MSP_WRITE) // the hosts Import Devices offers, with what importing each would do
    public List<com.mspportal.monitoring.dto.ImportCandidate> importCandidates(@RequestParam UUID providerConnectionId,
                                                                               @RequestParam(required = false) String tenantId) {
        return deviceService.importCandidates(providerConnectionId, tenantId);
    }

    @PreAuthorize(MSP_WRITE)
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public DeviceResponse createDevice(@RequestBody CreateDeviceRequest request,
                                       @RequestParam(required = false) String tenantId) {
        return deviceService.createDevice(request, tenantId);
    }

    @GetMapping
    public List<DeviceResponse> listDevices(@RequestParam(required = false) String tenantId,
                                            @RequestParam(required = false) UUID siteId) {
        return deviceService.listDevices(tenantId, siteId);
    }

    @GetMapping("/{id}")
    public DeviceResponse getDevice(@PathVariable UUID id,
                                    @RequestParam(required = false) String tenantId) {
        return deviceService.getDevice(id, tenantId);
    }

    @GetMapping("/{id}/detail")
    public DeviceDetailResponse getDeviceDetail(@PathVariable UUID id,
                                                @RequestParam(required = false) String tenantId) {
        return deviceService.getDeviceDetail(id, tenantId);
    }

    @PreAuthorize(MSP_WRITE)
    @PatchMapping("/{id}")
    public DeviceResponse updateDevice(@PathVariable UUID id,
                                       @RequestBody UpdateDeviceRequest request,
                                       @RequestParam(required = false) String tenantId) {
        return deviceService.updateDevice(id, request, tenantId);
    }

    @PreAuthorize(MSP_WRITE)
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteDevice(@PathVariable UUID id,
                             @RequestParam(required = false) String tenantId) {
        // §16: the delete's transaction may be the one PostgreSQL ends to break a deadlock; run it once more, anew
        com.mspportal.common.db.DeadlockRetry.once("Deleting device " + id, () -> deviceService.deleteDevice(id, tenantId));
    }
}
