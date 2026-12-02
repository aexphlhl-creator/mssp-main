package com.mspportal.integrationcore.dto;

import com.mspportal.integrationcore.enums.ProviderStatus;
import com.mspportal.integrationcore.enums.ProviderType;
import lombok.Data;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Data
public class ProviderConnectionResponse {
    private UUID id;
    private String tenantId;
    private ProviderType providerType;
    private String providerName;
    private String displayName;
    private String baseUrl;
    private String commvaultConnectIp;
    private boolean commvaultTrustedCertConfigured;
    private String authenticationType;
    private ProviderStatus status;
    private boolean enabled;
    /** An enabled monitoring connection without any sync run for {@code ProviderConnection.SYNC_OVERDUE_AFTER}, by the server's clock. */
    private boolean syncOverdue;
    private Instant lastSyncAt;
    private Instant lastSuccessfulSyncAt;
    private String lastError;
    /** The latest run that did not complete, kept after a recovery clears lastError (LS-09); MSP staff only. */
    private LastFailure lastFailure;
    private List<String> capabilities;
    private List<String> scopeGroupIds;
    private boolean allGroups; // no group listed and every group read; false with no group listed: the connection reads no host
    private String providerVersion;
    private boolean credentialConfigured;
    private Instant createdAt;

    /** When the run ended (or started, for one abandoned by a stopped backend), how, and why. */
    public record LastFailure(Instant at, String status, String message) {
    }
}
