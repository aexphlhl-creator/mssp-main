package com.mspportal.monitoring.dto;

import lombok.Data;

import java.time.Instant;
import java.util.UUID;

@Data
public class DeviceMetricResponse {
    private UUID id;
    private String tenantId;
    private UUID deviceId;
    private Instant collectedAt;
    private Double cpuUsage;
    private Double memoryUsage;
    private Double diskUsage;
    private Long networkIn;
    private Long networkOut;
    private Long uptimeSeconds;
    /** Lowest and highest value inside the time bucket when history is aggregated; equal to the value for one snapshot. */
    private Double cpuMin;
    private Double cpuMax;
    private Double memoryMin;
    private Double memoryMax;
    private Double diskMin;
    private Double diskMax;
    /** Where the snapshot came from; null when unknown (stored before V36 or not synced). */
    private UUID providerConnectionId;
    private UUID syncRunId;
}
