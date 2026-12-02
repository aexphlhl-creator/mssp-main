package com.mspportal.monitoring.entity;

import com.mspportal.common.entity.BaseTenantEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Getter
@Setter
@Entity
@Table(name = "device_metrics", uniqueConstraints = @UniqueConstraint( // same as V40, so tests enforce it too
        name = "uq_device_metrics_device_minute", columnNames = {"device_id", "minute_bucket"}))
public class DeviceMetric extends BaseTenantEntity {

    @Column(name = "device_id", nullable = false)
    private UUID deviceId;

    @Column(name = "collected_at", nullable = false)
    private Instant collectedAt;

    @Column(name = "cpu_usage")
    private Double cpuUsage;

    @Column(name = "memory_usage")
    private Double memoryUsage;

    @Column(name = "disk_usage")
    private Double diskUsage;

    @Column(name = "network_in")
    private Long networkIn;

    @Column(name = "network_out")
    private Long networkOut;

    @Column(name = "uptime_seconds")
    private Long uptimeSeconds;

    // Provenance: null for snapshots stored before V36 or not from a provider sync.
    @Column(name = "provider_connection_id")
    private UUID providerConnectionId;

    @Column(name = "sync_run_id")
    private UUID syncRunId;

    /** Start of the UTC minute of collectedAt: the snapshot's identity, one per device per minute (V40 checks the same rule). */
    @Column(name = "minute_bucket", nullable = false)
    private Instant minuteBucket;

    // Which provider samples the snapshot was built from (docs/THIET_KE_METRIC_1_PHUT.md §4); null for older snapshots
    @Column(name = "sample_count")
    private Integer sampleCount;

    @Column(name = "sample_fingerprint")
    private Long sampleFingerprint;

    @Column(name = "sample_clock_sum")
    private Long sampleClockSum;

    @PrePersist
    @PreUpdate
    void stampMinuteBucket() {
        if (collectedAt != null) {
            minuteBucket = collectedAt.truncatedTo(ChronoUnit.MINUTES);
        }
    }
}
