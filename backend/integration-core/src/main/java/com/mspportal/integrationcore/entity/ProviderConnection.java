package com.mspportal.integrationcore.entity;

import com.mspportal.common.entity.BaseTenantEntity;
import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "provider_connections")
@Getter
@Setter
public class ProviderConnection extends BaseTenantEntity {

    @Enumerated(EnumType.STRING)
    @Column(name = "provider_type", nullable = false)
    private ProviderType providerType;

    @Column(name = "provider_name", nullable = false)
    private String providerName;

    @Column(name = "display_name")
    private String displayName;

    @Column(name = "base_url")
    private String baseUrl;

    /** Optional per-connection IP for a private CommCell; HTTPS still uses the base URL hostname. */
    @Column(name = "commvault_connect_ip", length = 45)
    private String commvaultConnectIp;

    /** Public CA/server certificates in PEM format, trusted only by this Commvault connection. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "commvault_trusted_cert_pem", columnDefinition = "TEXT")
    private String commvaultTrustedCertPem;

    @Column(name = "authentication_type")
    private String authenticationType;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private ProviderStatus status = ProviderStatus.NOT_CONFIGURED;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    /** Monitoring syncs every minute: no run for this long means nothing of this connection is being checked. */
    public static final java.time.Duration SYNC_OVERDUE_AFTER = java.time.Duration.ofMinutes(5);

    @Column(name = "last_sync_at")
    private Instant lastSyncAt;

    @Column(name = "last_successful_sync_at")
    private Instant lastSuccessfulSyncAt;

    @Column(name = "last_successful_job_sync_at")
    private Instant lastSuccessfulJobSyncAt;

    @Column(name = "last_error", columnDefinition = "TEXT") // TEXT in the migrations; tests build H2 from this
    private String lastError;

    /** Comma-separated provider group IDs that limit discovery; without any, {@link #allGroups} says what the scope is. */
    @Column(name = "scope_group_ids")
    private String scopeGroupIds;

    /**
     * Without groups listed: false reads no host; true reads every group the credential can see, the meaning an empty scope
     * had before groups had to be ticked, kept until the connection's groups are saved. Listed groups are the scope whatever
     * this says.
     */
    @Column(name = "all_groups", nullable = false)
    @org.hibernate.annotations.ColumnDefault("true")
    private boolean allGroups = true;

    /** The host group IDs of a stored scope. */
    public static java.util.Set<String> groupsOf(String scope) {
        return scope == null ? java.util.Set.of() : java.util.Arrays.stream(scope.split(",")).map(String::trim)
                .filter(id -> !id.isEmpty()).collect(java.util.stream.Collectors.toSet());
    }

    public java.util.Set<String> scopeGroups() {
        return groupsOf(scopeGroupIds);
    }

    /** No group listed and every group: the connection reads all the credential can see. */
    public boolean readsEveryGroup() {
        return allGroups && scopeGroups().isEmpty();
    }

    /** No group listed and not every group: the connection reads no host. */
    public boolean readsNoHost() {
        return !allGroups && scopeGroups().isEmpty();
    }

    /**
     * SQL naming the server a base URL reaches, for a column or parameter put in %s: URLs that differ only by case, trailing
     * slashes or "/api_jsonrpc.php" are one Zabbix server.
     */
    // shortcut: the same server under another URL (IP instead of name, another port mapping) is not recognised;
    // upgrade when connections record a server identity
    public static final String SERVER_SQL = "lower(regexp_replace(%s, '(/api_jsonrpc\\.php)?/*$', ''))";

    /** Version the provider API reported at the last successful test; written only by recordProviderVersion. */
    @Column(name = "provider_version", insertable = false, updatable = false)
    private String providerVersion;

    // Lease and cycle counters (docs/THIET_KE_METRIC_1_PHUT.md §9, V42): written only by SyncCycleStore in SQL,
    // so saving a connection loaded earlier must not put old values back
    @Column(name = "sync_lease_owner", updatable = false)
    private java.util.UUID syncLeaseOwner;

    @Column(name = "sync_lease_until", updatable = false)
    private Instant syncLeaseUntil;

    @Column(name = "hosts_synced_at", updatable = false)
    private Instant hostsSyncedAt;

    @Column(name = "last_scheduled_minute", updatable = false)
    private Instant lastScheduledMinute;

    @Column(name = "cycles_missed", nullable = false, updatable = false)
    private int cyclesMissed;

    @Column(name = "cycles_skipped_busy", nullable = false, updatable = false)
    private int cyclesSkippedBusy;

    @Column(name = "cycles_abandoned", nullable = false, updatable = false)
    private int cyclesAbandoned;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "provider_capabilities", joinColumns = @JoinColumn(name = "provider_connection_id"))
    @Enumerated(EnumType.STRING)
    @Column(name = "capability")
    private java.util.Set<com.mspportal.integrationcore.enums.ProviderCapability> capabilities = new java.util.HashSet<>();
}
