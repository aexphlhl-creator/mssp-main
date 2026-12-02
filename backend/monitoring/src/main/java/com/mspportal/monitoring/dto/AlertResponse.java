package com.mspportal.monitoring.dto;

import com.mspportal.monitoring.enums.AlertSeverity;
import com.mspportal.monitoring.enums.AlertStatus;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

@Data
public class AlertResponse {
    private UUID id;
    private String tenantId;
    private UUID deviceId;
    private String deviceName; // set by the alert list only
    private String type;
    private AlertSeverity severity;
    private String title;
    private String message;
    private AlertStatus status;
    private Instant acknowledgedAt;
    private Instant resolvedAt;
    private String acknowledgedBy;
    private Instant createdAt;
    private Instant updatedAt;

    // Provenance; null for alerts created by hand or before V36.
    private UUID providerConnectionId;
    private String providerName;
    private String providerObjectId;
    private String providerSeverity;
    private String providerSeverityLabel;
    private UUID syncRunId;
    /** Not resolved, but its host was not found by the last host step: nothing can confirm or end it until the host is back. */
    private boolean hostMissing;
    /** SD-11: not resolved, and its connection has had no successful sync for 15 minutes; it still counts as open. */
    private boolean notVerified;
    /** The connection's last successful sync when notVerified (null: never). */
    private java.time.Instant lastVerifiedAt;
    /** PROB-10: Zabbix hides this problem (maintenance or manual suppression); false when resolved or its host is missing. */
    private boolean suppressed;
}
