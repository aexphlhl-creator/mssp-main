package com.mspportal.monitoring.dto;

import com.mspportal.monitoring.enums.DeviceStatus;
import com.mspportal.monitoring.enums.DeviceType;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.util.UUID;

@Data
public class UpdateDeviceRequest {
    private UUID siteId;
    @JsonIgnore
    private boolean siteIdSent; // "siteId": null means no site; leaving the key out leaves the site as it is

    public void setSiteId(UUID siteId) {
        this.siteId = siteId;
        this.siteIdSent = true;
    }
    private String hostname;
    private String displayName;
    private String ipAddress;
    private DeviceType deviceType;
    private String operatingSystem;
    private DeviceStatus status;
    private Boolean monitoringEnabled; // null: leave as it is
}
