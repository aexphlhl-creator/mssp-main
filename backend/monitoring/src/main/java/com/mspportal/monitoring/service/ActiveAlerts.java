package com.mspportal.monitoring.service;

import com.mspportal.monitoring.entity.Alert;
import com.mspportal.monitoring.enums.AlertStatus;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The one rule behind every alert count (dashboard, sites, device rows), so they always agree: an alert is active while
 * it is open or acknowledged (an acknowledged problem still goes on) and the last host step still found its host.
 * Alerts of a missing host are counted apart as unverified ({@link MissingHosts}).
 */
public final class ActiveAlerts {

    /** The statuses to read: resolved alerts pile up and are never counted. */
    public static final List<AlertStatus> NOT_RESOLVED = List.of(AlertStatus.OPEN, AlertStatus.ACKNOWLEDGED);

    private ActiveAlerts() {
    }

    public static boolean isActive(Set<List<UUID>> missing, Alert alert) {
        return NOT_RESOLVED.contains(alert.getStatus()) && !MissingHosts.covers(missing, alert);
    }
}
