package com.mspportal.backup.dto;

import java.util.List;

/**
 * First page summary of Commvault Console Alerts for a provider connection.
 */
public record CommvaultConsoleAlertsResponse(
        int totalAlerts,
        int newAlerts,
        List<CommvaultConsoleAlertItem> alerts
) {}
