package com.mspportal.backup.dto;

import com.mspportal.backup.enums.SubclientRunOutcome;
import java.time.Instant;
import java.util.UUID;

public record SubclientHealthResponse(
        String subclientId,
        String subclientName,
        UUID jobId,
        SubclientRunOutcome lastRunOutcome,
        Integer observedConsecutiveFailures,
        Instant lastSuccessfulRunAt,
        boolean finishedAtEstimated,
        boolean finishedAtMissing
) {}
