package com.mspportal.integrationcore.dto;

import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;

import java.time.Instant;
import java.util.UUID;

/**
 * A provider connection as a customer sees it (device filter, ticket form): no base URL, scope, errors, auth type,
 * credential flag or version, which describe the MSP's own setup.
 */
public record ProviderConnectionSummary(UUID id, String displayName, String providerName, ProviderType providerType,
                                        ProviderStatus status, Instant lastSuccessfulSyncAt, boolean syncOverdue) {

    public static ProviderConnectionSummary of(ProviderConnectionResponse r) {
        return new ProviderConnectionSummary(r.getId(), r.getDisplayName(), r.getProviderName(), r.getProviderType(),
                r.getStatus(), r.getLastSuccessfulSyncAt(), r.isSyncOverdue());
    }
}
