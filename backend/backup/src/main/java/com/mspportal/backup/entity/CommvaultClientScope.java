package com.mspportal.backup.entity;

import com.mspportal.common.entity.BaseTenantEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.util.UUID;

@Getter
@Setter
@Entity
@Table(name = "commvault_client_scopes")
public class CommvaultClientScope extends BaseTenantEntity {
    @Column(name = "provider_connection_id", nullable = false)
    private UUID providerConnectionId;

    @Column(name = "client_id", nullable = false, length = 32)
    private String clientId;
}
