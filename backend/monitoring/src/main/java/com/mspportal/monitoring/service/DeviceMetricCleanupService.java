package com.mspportal.monitoring.service;

import com.mspportal.common.db.DeadlockRetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

@Service
public class DeviceMetricCleanupService {

    private static final Logger log = LoggerFactory.getLogger(DeviceMetricCleanupService.class);

    private final JdbcTemplate jdbc;
    private final DeviceLocks deviceLocks;
    private final TransactionTemplate transactions;

    public DeviceMetricCleanupService(JdbcTemplate jdbc, DeviceLocks deviceLocks, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.deviceLocks = deviceLocks;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * Keeps 30 days of metric snapshots; charts look back 7 days at most, the rest is room for investigations.
     * §16: one short transaction per device, the device locked first, so this never holds the snapshots of many devices
     * at once and cannot deadlock with a site or device delete. All tenants: the job runs without a tenant context.
     */
    @Scheduled(cron = "0 15 2 * * ?") // 2:15 AM, before the sync history cleanup: it would otherwise NULL sync_run_id on snapshots deleted here
    public void cleanupOldMetrics() {
        OffsetDateTime cutoff = Instant.now().minus(30, ChronoUnit.DAYS).atOffset(ZoneOffset.UTC); // once for the whole run
        List<UUID> devices = jdbc.queryForList("""
                SELECT d.id FROM devices d
                WHERE EXISTS (SELECT 1 FROM device_metrics m WHERE m.device_id = d.id AND m.minute_bucket < ?)""", UUID.class, cutoff)
                .stream().sorted(Comparator.comparing(UUID::toString)).toList();
        int deleted = 0;
        List<UUID> left = new ArrayList<>();
        for (UUID device : devices) {
            try {
                deleted += DeadlockRetry.once("Metric cleanup of device " + device, () -> transactions.execute(tx -> {
                    deviceLocks.lockInOrder(List.of(device)); // gone meanwhile: nothing locked, nothing to delete
                    // minute_bucket for the (device_id, minute_bucket) index; collected_at keeps the retention rule exact
                    return jdbc.update("DELETE FROM device_metrics WHERE device_id = ? AND minute_bucket < ? AND collected_at < ?",
                            device, cutoff, cutoff);
                }));
            } catch (RuntimeException e) {
                left.add(device);
                log.warn("Metric cleanup of device {} failed (SQLSTATE {}): {}", device, DeadlockRetry.sqlState(e), e.getMessage());
            }
        }
        if (left.isEmpty()) {
            log.info("Metric cleanup: deleted {} snapshots older than {} from {} devices", deleted, cutoff, devices.size());
        } else {
            log.warn("Metric cleanup INCOMPLETE: deleted {} snapshots older than {}; {} of {} devices still hold old snapshots and are "
                    + "retried next run: {}", deleted, cutoff, left.size(), devices.size(), left);
        }
    }
}
