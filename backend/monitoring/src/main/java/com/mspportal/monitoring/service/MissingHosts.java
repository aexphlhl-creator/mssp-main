package com.mspportal.monitoring.service;

import com.mspportal.integrationcore.enums.MappingSyncStatus;
import com.mspportal.integrationcore.enums.ProviderResourceType;
import com.mspportal.integrationcore.repository.ProviderResourceMappingRepository;
import com.mspportal.monitoring.entity.Alert;
import com.mspportal.monitoring.enums.AlertStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Hosts the last host step did not find (STALE device mapping): deleted, out of scope, or no longer readable, which
 * Zabbix answers alike. Their open alerts are kept (nothing proves they ended) but cannot be confirmed either, so the
 * open-alert counts leave them out and the alert says so. Current tenant only (the mappings are tenant-scoped).
 */
@Component
public class MissingHosts {

    private final ProviderResourceMappingRepository mappings;

    public MissingHosts(ProviderResourceMappingRepository mappings) {
        this.mappings = mappings;
    }

    /** Connection and device of every missing host, to test alerts against with {@link #covers}. */
    public Set<List<UUID>> now() {
        return mappings.findByResourceTypeAndSyncStatus(ProviderResourceType.DEVICE, MappingSyncStatus.STALE).stream()
                .map(m -> List.of(m.getProviderConnection().getId(), m.getInternalResourceId()))
                .collect(Collectors.toSet());
    }

    /** A not resolved alert of a missing host, raised by the connection that lost it (a manual alert never is). */
    public static boolean covers(Set<List<UUID>> missing, Alert alert) {
        return alert.getStatus() != AlertStatus.RESOLVED && alert.getProviderConnectionId() != null
                && missing.contains(List.of(alert.getProviderConnectionId(), alert.getDeviceId()));
    }
}
