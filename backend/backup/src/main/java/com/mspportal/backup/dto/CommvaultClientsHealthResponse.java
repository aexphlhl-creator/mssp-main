package com.mspportal.backup.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record CommvaultClientsHealthResponse(
        UUID connectionId,
        boolean connectionEnabled,
        String connectionStatus,
        String connectionLastError,
        Instant lastSuccessfulSyncAt,
        Instant syncReferenceAt,
        Instant lastSuccessfulJobSyncAt,
        String dataFreshnessStatus,
        String jobDataFreshnessStatus,
        Boolean isStale,
        List<ClientHealthSummaryResponse> clients
) {}
