package com.mspportal.common.tenant;

/**
 * Common contract for checking if a tenant has a specific feature entitlement.
 * Adheres to module boundary guidelines: implemented by subscription module,
 * consumed by domain modules (such as backup) via common without direct dependencies.
 */
public interface TenantEntitlementChecker {
    boolean hasEntitlement(String tenantId, String featureKey);
}
