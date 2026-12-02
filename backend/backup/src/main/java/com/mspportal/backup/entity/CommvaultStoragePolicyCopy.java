package com.mspportal.backup.entity;

import com.mspportal.common.entity.BaseTenantEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Getter
@Setter
@Entity
@Table(name = "commvault_storage_policy_copies")
public class CommvaultStoragePolicyCopy extends BaseTenantEntity {
    @Column(name = "provider_connection_id", nullable = false)
    private UUID providerConnectionId;
    @Column(name = "policy_id", nullable = false)
    private String policyId;
    @Column(name = "policy_name", nullable = false)
    private String policyName;
    @Column(name = "copy_id", nullable = false)
    private String copyId;
    @Column(name = "copy_name")
    private String copyName;
    @Column(name = "library_id")
    private String libraryId;
    @Column(name = "library_name")
    private String libraryName;
    @Column(name = "media_agent_name")
    private String mediaAgentName;
    @Column(name = "retention_days")
    private Integer retentionDays;
    @Column(name = "last_synced_at", nullable = false)
    private Instant lastSyncedAt;
    @Column(name = "is_active", nullable = false)
    private boolean active = true;
}
