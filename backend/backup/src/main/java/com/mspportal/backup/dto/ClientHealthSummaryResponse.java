package com.mspportal.backup.dto;

import com.mspportal.backup.enums.ClientRollupStatus;
import java.time.Instant;
import java.util.List;

public record ClientHealthSummaryResponse(
        String clientId,
        String clientName,
        ClientRollupStatus clientRollupStatus,
        Integer observedConsecutiveFailures,
        Instant lastSuccessfulRunAt,
        boolean finishedAtEstimated,
        boolean finishedAtMissing,
        String protectionStatus,
        List<SubclientHealthResponse> subclients
) {}
