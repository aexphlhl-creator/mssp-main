package com.mspportal.backup.dto;

public record CommvaultAlertSyncResponse(
        int totalReported,
        int feedsReceived,
        int alertsImported,
        int alertsUpdated,
        int alertsSkipped
) {}
