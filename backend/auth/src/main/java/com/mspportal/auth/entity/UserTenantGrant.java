package com.mspportal.auth.entity;

import com.mspportal.common.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.util.UUID;

@Entity
@Table(name = "user_tenant_grants", uniqueConstraints = {
        @UniqueConstraint(name = "uq_user_tenant", columnNames = {"user_id", "tenant_identifier"})
})
@Getter
@Setter
public class UserTenantGrant extends BaseEntity {

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "tenant_identifier", nullable = false)
    private String tenantIdentifier;
}
