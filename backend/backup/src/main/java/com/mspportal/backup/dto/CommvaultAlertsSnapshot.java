package com.mspportal.backup.dto;

import java.util.List;

/**
 * Full snapshot of Commvault Console Alerts directly from GET /Alert for synchronization.
 * Includes reported total and complete feeds list (without UI pagination limiting).
 */
public record CommvaultAlertsSnapshot(
        int totalReported,
        int newReported,
        List<CommvaultConsoleAlertItem> allFeeds
) {}
