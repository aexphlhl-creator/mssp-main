package com.mspportal.monitoring.entity;

import com.mspportal.common.entity.BaseTenantEntity;
import com.mspportal.monitoring.enums.AlertSeverity;
import com.mspportal.monitoring.enums.AlertStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Getter
@Setter
@Entity
@Table(name = "alerts")
public class Alert extends BaseTenantEntity {

    @Column(name = "device_id", nullable = false)
    private UUID deviceId;

    @Column(nullable = false)
    private String type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AlertSeverity severity;

    @Column(nullable = false)
    private String title;

    @Column(columnDefinition = "TEXT")
    private String message;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AlertStatus status;

    @Column(name = "acknowledged_at")
    private Instant acknowledgedAt;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @Column(name = "acknowledged_by")
    private String acknowledgedBy;

    // Provenance: all null for alerts created by hand or before V36.
    @Column(name = "provider_connection_id")
    private UUID providerConnectionId;

    @Column(name = "provider_name")
    private String providerName;

    /** The alert's id in the provider, e.g. the Zabbix event id. */
    @Column(name = "provider_object_id")
    private String providerObjectId;

    /** Latest raw payload of this alert in provider_raw_data. */
    @Column(name = "raw_data_reference")
    private UUID rawDataReference;

    /** Sync run that first saw the alert. */
    @Column(name = "sync_run_id")
    private UUID syncRunId;

    /** Severity as the provider sends it, before folding into {@link #severity}. */
    @Column(name = "provider_severity")
    private String providerSeverity;

    @Column(name = "provider_severity_label")
    private String providerSeverityLabel;

    /** PROB-10: the provider hides this problem for now (maintenance, or suppressed by hand); followed on every sync. */
    @Column(name = "provider_suppressed", nullable = false)
    private boolean providerSuppressed;
}
