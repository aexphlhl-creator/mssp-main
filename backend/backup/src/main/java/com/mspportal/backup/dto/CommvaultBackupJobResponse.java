package com.mspportal.backup.dto;

import java.time.Instant;

/** Read-only job summary returned by the selected tenant's Commvault connection. */
public record CommvaultBackupJobResponse(
        String jobId, String clientId, String subclientId, String subclientName,
        String status, String backupLevel, Instant startedAt, Long elapsedSeconds,
        Double percentComplete, Long sourceBytes, Long mediaBytes, Long failedFiles) {}
