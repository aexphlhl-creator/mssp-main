package com.mspportal.monitoring.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * docs/THIET_KE_METRIC_1_PHUT.md §16: a transaction that writes several devices, or rows hanging off them (alerts,
 * snapshots), first locks those devices one by one in ascending id, inside its own transaction. Two such transactions
 * then never wait on each other in a circle. Rows are locked one statement each, so the order does not depend on the
 * query plan, and ids are compared as text, which is the order PostgreSQL gives uuids (UUID.compareTo is not).
 */
@Component
public class DeviceLocks {

    private final JdbcTemplate jdbc;

    public DeviceLocks(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void lockInOrder(Collection<UUID> deviceIds) {
        deviceIds.stream().filter(Objects::nonNull).distinct().sorted(Comparator.comparing(UUID::toString))
                .forEach(id -> jdbc.queryForList("SELECT id FROM devices WHERE id = ? FOR UPDATE", id));
    }

    /**
     * Before a site is deleted: the site row first, so no device can join it meanwhile (adding one needs a share lock on
     * it), then its devices in order. The delete that follows sets their site to none (V47); they keep their alerts and snapshots.
     */
    public void lockSiteForDelete(UUID siteId) {
        jdbc.queryForList("SELECT id FROM sites WHERE id = ? FOR UPDATE", siteId);
        lockInOrder(jdbc.queryForList("SELECT id FROM devices WHERE site_id = ?", UUID.class, siteId));
    }

    /**
     * Before a device is deleted with its provider links: the connections that link it first, in order, as their sync and
     * metric slices take them (§9 lease), then the device. A slice locks the mapping before the device, so a delete that
     * took the device first and then the mapping could wait on it in a circle. FOR UPDATE, as an import locks them
     * (HostOwnership): it also waits for the lease's NO KEY UPDATE, and H2 has no other kind.
     */
    public void lockDeviceForDelete(UUID deviceId) {
        jdbc.queryForList("SELECT DISTINCT provider_connection_id FROM provider_resource_mappings WHERE resource_type = 'DEVICE'"
                        + " AND internal_resource_id = ?", UUID.class, deviceId).stream()
                .sorted(Comparator.comparing(UUID::toString))
                .forEach(id -> jdbc.queryForList("SELECT id FROM provider_connections WHERE id = ? FOR UPDATE", id));
        lockInOrder(List.of(deviceId));
    }
}
