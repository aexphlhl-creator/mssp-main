package com.mspportal.integrationcore.entity;

import com.mspportal.common.entity.BaseTenantEntity;
import com.mspportal.integrationcore.enums.DataStatus;
import com.mspportal.integrationcore.enums.MappingSyncStatus;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(
    name = "provider_resource_mappings",
    uniqueConstraints = {
        @UniqueConstraint(
            name = "uq_provider_resource_mapping",
            columnNames = {"tenant_id", "provider_connection_id", "resource_type", "external_resource_id"}
        )
    }
)
@Getter
@Setter
public class ProviderResourceMapping extends BaseTenantEntity {

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "provider_connection_id", nullable = false)
    private ProviderConnection providerConnection;

    @Enumerated(EnumType.STRING)
    @Column(name = "resource_type", nullable = false)
    private ProviderResourceType resourceType;

    @Column(name = "external_resource_id", nullable = false)
    private String externalResourceId;

    @Column(name = "external_parent_id")
    private String externalParentId;

    @Column(name = "internal_resource_id", nullable = false)
    private UUID internalResourceId;

    @Enumerated(EnumType.STRING)
    @Column(name = "sync_status", nullable = false)
    private MappingSyncStatus syncStatus = MappingSyncStatus.PENDING;

    @Column(name = "last_synced_at")
    private Instant lastSyncedAt;

    /** Set by the monitoring sync for devices; null until the first sync after V36. */
    @Enumerated(EnumType.STRING)
    @Column(name = "data_status")
    private DataStatus dataStatus;

    @Column(name = "data_detail")
    private String dataDetail;

    @Column(name = "data_checked_at")
    private Instant dataCheckedAt;

    // Metric history (docs/THIET_KE_METRIC_1_PHUT.md §7): processed up to here, retry back-off, item set last seen.
    // updatable = false: MetricSliceWriter moves them in SQL; saving a mapping loaded earlier must not put them back.
    @Column(name = "metrics_synced_until", updatable = false)
    private Instant metricsSyncedUntil;

    @Column(name = "metrics_retry_after", updatable = false)
    private Instant metricsRetryAfter;

    @Column(name = "metrics_retry_minutes", nullable = false, updatable = false)
    private int metricsRetryMinutes; // back-off level: 0, 5, 10, 20, 40 or 60 (V41 checks it)

    @Column(name = "metrics_items_fingerprint", updatable = false)
    private Long metricsItemsFingerprint;
}
