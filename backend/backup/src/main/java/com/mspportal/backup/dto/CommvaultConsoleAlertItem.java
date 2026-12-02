package com.mspportal.backup.dto;

import java.time.Instant;

/**
 * Read-only representation of a single Commvault Console Alert (Live Feed) entry.
 * <p>
 * Severity represents the raw numerical level from Commvault:
 * 0 = Auto Pick, 1 = Critical, 2 = Warning, 3 = Information.
 * <p>
 * IMPORTANT: Commvault's {@code status} field (e.g. 8 for unread, 4 for read) reflects
 * whether the alert was viewed in the Commvault Console and is NOT equivalent to
 * the MSP Portal's acknowledged or resolved alert lifecycle states.
 */
public record CommvaultConsoleAlertItem(
        String liveFeedId,
        String alertName,
        String alertType,
        String alertCriteria,
        Integer severity,
        Integer status,
        Long jobId,
        String clientId,
        String clientName,
        String clientDisplayName,
        Instant detectedTime,
        String timeValue,
        Integer escalationLevel,
        Long notificationId
) {}
