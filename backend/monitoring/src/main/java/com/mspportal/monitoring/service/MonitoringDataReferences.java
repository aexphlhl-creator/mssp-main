package com.mspportal.monitoring.service;

import com.mspportal.common.db.DeadlockRetry;
import com.mspportal.integrationcore.cleanup.ProviderDataReferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Alerts and snapshots point at raw data, sync runs and connections. §16: they are only updated by a transaction that
 * holds their device, so references are cleared one device per transaction, the device locked first, and only on the
 * devices that really hold such references. All tenants: the cleanup jobs run without a tenant context.
 */
@Component
public class MonitoringDataReferences implements ProviderDataReferences {

    private static final Logger log = LoggerFactory.getLogger(MonitoringDataReferences.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final DeviceLocks deviceLocks;
    private final TransactionTemplate transactions;

    public MonitoringDataReferences(NamedParameterJdbcTemplate jdbc, DeviceLocks deviceLocks, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.deviceLocks = deviceLocks;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Override
    public boolean detachRawDataCollectedBefore(Instant cutoff) {
        String old = "SELECT id FROM provider_raw_data WHERE collected_at < :cutoff";
        return detachByDevice("raw data references", cutoff,
                "SELECT a.device_id FROM alerts a WHERE a.raw_data_reference IN (" + old + ")",
                List.of("UPDATE alerts SET raw_data_reference = NULL WHERE device_id = :device AND raw_data_reference IN (" + old + ")"));
    }

    @Override
    public boolean detachSyncRunsStartedBefore(Instant cutoff) {
        String old = "SELECT id FROM provider_sync_runs WHERE started_at < :cutoff";
        return detachByDevice("sync run references", cutoff,
                "SELECT a.device_id FROM alerts a WHERE a.sync_run_id IN (" + old + ")"
                        + " UNION SELECT m.device_id FROM device_metrics m WHERE m.sync_run_id IN (" + old + ")",
                List.of("UPDATE alerts SET sync_run_id = NULL WHERE device_id = :device AND sync_run_id IN (" + old + ")",
                        "UPDATE device_metrics SET sync_run_id = NULL WHERE device_id = :device AND sync_run_id IN (" + old + ")"));
    }

    @Override
    public void lockBeforeConnectionDelete(UUID connectionId) {
        // the delete sets provider_connection_id NULL on these devices' alerts and snapshots: hold the devices first, in order
        deviceLocks.lockInOrder(jdbc.queryForList("""
                SELECT device_id FROM alerts WHERE provider_connection_id = :id
                UNION SELECT device_id FROM device_metrics
                WHERE tenant_id = (SELECT tenant_id FROM provider_connections WHERE id = :id) AND provider_connection_id = :id""",
                new MapSqlParameterSource("id", connectionId), UUID.class));
    }

    /** One transaction per device: lock it, run the updates for it. Returns false when some device could not be done. */
    private boolean detachByDevice(String what, Instant cutoff, String devicesSql, List<String> updates) {
        MapSqlParameterSource params = new MapSqlParameterSource("cutoff", cutoff.atOffset(ZoneOffset.UTC));
        List<UUID> devices = jdbc.queryForList(devicesSql, params, UUID.class).stream().distinct()
                .sorted(java.util.Comparator.comparing(UUID::toString)).toList();
        List<UUID> left = new ArrayList<>();
        for (UUID device : devices) {
            MapSqlParameterSource p = new MapSqlParameterSource("cutoff", cutoff.atOffset(ZoneOffset.UTC)).addValue("device", device);
            try {
                DeadlockRetry.once("Clearing " + what + " of device " + device, () -> transactions.executeWithoutResult(tx -> {
                    deviceLocks.lockInOrder(List.of(device));
                    updates.forEach(sql -> jdbc.update(sql, p));
                }));
            } catch (RuntimeException e) {
                left.add(device);
                log.warn("Clearing {} of device {} failed (SQLSTATE {}): {}", what, device, DeadlockRetry.sqlState(e), e.getMessage());
            }
        }
        if (!left.isEmpty()) {
            log.warn("Clearing {} older than {} INCOMPLETE: {} of {} devices left: {}", what, cutoff, left.size(), devices.size(), left);
        }
        return left.isEmpty();
    }
}
