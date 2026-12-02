package com.mspportal.monitoring.dto;

import lombok.Data;

@Data
public class MonitoringSummaryResponse {
    private long totalSites;
    private long totalDevices;
    private long onlineDevices;
    private long offlineDevices;
    private long warningDevices;
    private long criticalDevices;
    private long activeAlerts; // open or acknowledged, of hosts still found (ActiveAlerts)
    private long openAlerts; // the active ones nobody acknowledged yet
    private long criticalAlerts;
    /** Open alerts of missing hosts (AlertResponse.hostMissing), left out of the two counts above. */
    private long unverifiedAlerts;
}
