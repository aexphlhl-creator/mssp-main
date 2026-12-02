package com.mspportal.monitoring.controller;

import com.mspportal.monitoring.dto.DeviceMetricResponse;
import com.mspportal.monitoring.service.MetricService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/monitoring/devices/{deviceId}/metrics")
@PreAuthorize("@entitlement.has('MONITORING_BASIC')")
public class MetricController {

    private final MetricService metricService;

    public MetricController(MetricService metricService) {
        this.metricService = metricService;
    }

    @GetMapping
    public List<DeviceMetricResponse> getDeviceMetrics(@PathVariable UUID deviceId,
                                                       @RequestParam(required = false) String tenantId,
                                                       @RequestParam(required = false) java.time.Instant since) {
        if (since != null) { // a value that is not a time is a 400 naming 'since' (GlobalExceptionHandler)
            return metricService.getDeviceMetricsSince(deviceId, since, tenantId);
        }
        return metricService.getDeviceMetrics(deviceId, tenantId);
    }

    @GetMapping("/latest")
    public DeviceMetricResponse getLatestMetric(@PathVariable UUID deviceId,
                                                @RequestParam(required = false) String tenantId) {
        return metricService.getLatestMetric(deviceId, tenantId);
    }
}
