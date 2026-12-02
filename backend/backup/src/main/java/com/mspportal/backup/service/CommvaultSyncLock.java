package com.mspportal.backup.service;

import com.mspportal.common.exception.ApiException;
import com.mspportal.integrationcore.repository.ProviderConnectionRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Distributed lease-based lock for Commvault sync operations.
 * Protects against overlapping executions across multiple scheduler ticks,
 * concurrent manual sync calls (POST /sync-jobs, POST /sync-storage),
 * and multiple backend instances running against the shared database.
 *
 * <p>Supports automatic periodic lease renewal (heartbeat) so long-running syncs (> 10 minutes)
 * retain their lease without interruption. If lease renewal fails (e.g. token mismatch),
 * the lease is marked as lost and any ongoing import is stopped immediately.
 */
@Component
public class CommvaultSyncLock {
    private static final Logger log = LoggerFactory.getLogger(CommvaultSyncLock.class);
    public static final Duration DEFAULT_LEASE_DURATION = Duration.ofMinutes(10);
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofMinutes(3);

    private final ProviderConnectionRepository connections;
    private final Duration leaseDuration;
    private final Duration heartbeatInterval;
    private final ScheduledExecutorService heartbeatScheduler;

    /** In-memory fast guard for the local JVM */
    private final Set<UUID> localInFlight = ConcurrentHashMap.newKeySet();

    @Autowired
    public CommvaultSyncLock(ProviderConnectionRepository connections) {
        this(connections, DEFAULT_LEASE_DURATION, DEFAULT_HEARTBEAT_INTERVAL);
    }

    public CommvaultSyncLock(ProviderConnectionRepository connections,
                             Duration leaseDuration,
                             Duration heartbeatInterval) {
        this.connections = connections;
        this.leaseDuration = leaseDuration != null ? leaseDuration : DEFAULT_LEASE_DURATION;
        this.heartbeatInterval = heartbeatInterval != null ? heartbeatInterval : DEFAULT_HEARTBEAT_INTERVAL;
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(
                Math.max(4, Runtime.getRuntime().availableProcessors()),
                r -> {
                    Thread t = new Thread(r, "commvault-sync-lease-heartbeat");
                    t.setDaemon(true);
                    return t;
                });
        executor.setRemoveOnCancelPolicy(true);
        this.heartbeatScheduler = executor;
    }

    @PreDestroy
    public void shutdown() {
        heartbeatScheduler.shutdownNow();
    }

    public static final class Lease implements AutoCloseable {
        private final CommvaultSyncLock lock;
        private final UUID connectionId;
        private final UUID token;
        private final ScheduledFuture<?> heartbeatTask;
        private volatile Instant leaseUntil;
        private volatile boolean closed = false;
        private volatile boolean lost = false;

        private Lease(CommvaultSyncLock lock, UUID connectionId, UUID token, Instant initialUntil) {
            this.lock = lock;
            this.connectionId = connectionId;
            this.token = token;
            this.leaseUntil = initialUntil;
            long intervalMillis = lock.heartbeatInterval.toMillis();
            if (intervalMillis > 0) {
                this.heartbeatTask = lock.heartbeatScheduler.scheduleWithFixedDelay(
                        this::autoRenew, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
            } else {
                this.heartbeatTask = null;
            }
        }

        public UUID connectionId() { return connectionId; }
        public UUID token() { return token; }
        public Instant leaseUntil() { return leaseUntil; }
        public boolean isClosed() { return closed; }
        public boolean isLost() { return lost; }

        /**
         * Verifies that the lease is still active and owned by this token.
         * Throws 409 Conflict if the lease was lost, expired, or prematurely closed.
         */
        public void ensureValid() {
            if (closed) {
                throw ApiException.conflict("Sync lease is already closed for connection: " + connectionId);
            }
            Instant now = Instant.now();
            if (lost || now.isAfter(leaseUntil)) {
                lost = true;
                throw ApiException.conflict("Sync lease was lost or expired for connection: " + connectionId
                        + " (expired at " + leaseUntil + ", now " + now + ")");
            }
        }

        /**
         * Ensures lease is valid, and if the remaining lease time is shorter than the given threshold,
         * synchronously triggers a renewal to guard against background scheduler delay under high load.
         */
        public void ensureValidAndRenewIfNeeded(Duration threshold) {
            ensureValid();
            if (Duration.between(Instant.now(), leaseUntil).compareTo(threshold) < 0) {
                renew();
                ensureValid();
            }
        }

        /**
         * Records the sync status strictly requiring that this lease token still owns an active, unexpired lease in DB.
         * Returns the number of updated rows (1 if successful, 0 if lease was lost, stolen, or expired).
         */
        public int recordResult(Instant at, boolean succeeded, String error) {
            if (closed || lost) {
                log.warn("Skipping recording sync result for connection {}: lease was lost or closed", connectionId);
                return 0;
            }
            Instant now = Instant.now();
            if (now.isAfter(leaseUntil)) {
                log.warn("Skipping recording sync result for connection {}: lease already expired locally at {}",
                        connectionId, leaseUntil);
                lost = true;
                return 0;
            }
            int updated = lock.connections.recordSyncResultWithLease(connectionId, token, succeeded, error);
            if (updated <= 0) {
                log.warn("Could not record sync result for connection {}: token {} no longer owns active lease in DB (expired or stolen)",
                        connectionId, token);
                lost = true;
            }
            return updated;
        }

        /**
         * Records successful completion of the job sync phase specifically under the active lease.
         * Updates ONLY last_successful_job_sync_at in provider_connections.
         * If the lease is closed, already lost, locally expired, or the DB update returns <= 0,
         * this lease is marked as lost (lost = true) and 0 is returned so callers halt further phases.
         */
        public int recordJobSyncSuccess() {
            if (closed || lost) {
                log.warn("Skipping recording job sync milestone for connection {}: lease was lost or closed (closed={}, lost={}); marking lost",
                        connectionId, closed, lost);
                lost = true;
                return 0;
            }
            Instant now = Instant.now();
            if (now.isAfter(leaseUntil)) {
                log.warn("Sync lease for connection {} already expired locally at {}; marking lost", connectionId, leaseUntil);
                lost = true;
                return 0;
            }
            int updated = lock.connections.recordSuccessfulJobSyncWithLease(connectionId, token);
            if (updated <= 0) {
                log.warn("Could not record job sync milestone for connection {}: token {} no longer owns active lease in DB; marking lost",
                        connectionId, token);
                lost = true;
            }
            return updated;
        }

        /**
         * Renews the lease in the database using the configured lease duration.
         * Returns true if renewed, false if the lease was lost or token mismatched.
         */
        public synchronized boolean renew() {
            return renew(lock.leaseDuration);
        }

        /**
         * Renews the lease in the database with a custom duration extension.
         * Returns true if renewed, false if the lease was lost, token mismatched, or DB error past expiration.
         */
        public synchronized boolean renew(Duration extension) {
            if (closed || lost) {
                return false;
            }
            Instant now = Instant.now();
            if (now.isAfter(leaseUntil)) {
                log.warn("Sync lease for connection {} already expired at {} (now={}); marking lost",
                        connectionId, leaseUntil, now);
                lost = true;
                return false;
            }
            long durationSeconds = Math.max(1, extension.toSeconds());
            try {
                int updated = lock.connections.renewSyncLease(connectionId, token, durationSeconds);
                if (updated <= 0) {
                    log.warn("Sync lease renewal failed for connection {}: token {} no longer owns active lease in DB",
                            connectionId, token);
                    lost = true;
                    return false;
                }
                this.leaseUntil = now.plus(extension);
                log.debug("Renewed sync lease for connection {} until {}", connectionId, this.leaseUntil);
                return true;
            } catch (Exception e) {
                log.warn("Error renewing sync lease for connection {}: {}", connectionId, e.getMessage());
                if (Instant.now().isAfter(this.leaseUntil)) {
                    log.error("Sync lease for connection {} expired during renewal DB error; marking lost", connectionId);
                    lost = true;
                }
                return false;
            }
        }

        private void autoRenew() {
            try {
                if (!closed && !lost) {
                    renew();
                }
            } catch (Throwable t) {
                log.warn("Exception during periodic lease renewal for connection {}: {}", connectionId, t.getMessage());
            }
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                if (heartbeatTask != null) {
                    heartbeatTask.cancel(true);
                }
                if (!lost) {
                    lock.release(connectionId, token);
                } else {
                    lock.localInFlight.remove(connectionId);
                }
            }
        }
    }

    /**
     * Tries to acquire an exclusive lock for the connection across all backends.
     * Returns empty if another sync holds the lease or is running locally.
     */
    public Optional<Lease> tryAcquire(UUID connectionId) {
        if (!localInFlight.add(connectionId)) {
            log.info("Commvault sync skipped: connection {} is already in-flight locally", connectionId);
            return Optional.empty();
        }
        UUID token = UUID.randomUUID();
        long durationSeconds = Math.max(1, leaseDuration.toSeconds());
        try {
            int updated = connections.tryAcquireSyncLease(connectionId, token, durationSeconds);
            if (updated <= 0) {
                localInFlight.remove(connectionId);
                log.info("Commvault sync skipped: connection {} has an active DB lease held by another process", connectionId);
                return Optional.empty();
            }
            Instant until = Instant.now().plus(leaseDuration);
            return Optional.of(new Lease(this, connectionId, token, until));
        } catch (PessimisticLockingFailureException e) {
            localInFlight.remove(connectionId);
            log.info("Commvault sync skipped: lock contention while acquiring lease for connection {}: {}",
                    connectionId, e.getMessage());
            return Optional.empty();
        } catch (Exception e) {
            localInFlight.remove(connectionId);
            throw e;
        }
    }

    /**
     * Acquires the lock or throws HTTP 409 Conflict if already in-flight.
     * Used by manual sync endpoints.
     */
    public Lease acquireOrConflict(UUID connectionId) {
        return tryAcquire(connectionId).orElseThrow(() ->
                ApiException.conflict("A sync is already in progress for this Commvault connection"));
    }

    private void release(UUID connectionId, UUID token) {
        try {
            connections.releaseSyncLease(connectionId, token);
        } catch (Exception e) {
            log.warn("Failed to release DB sync lease for connection {}: {}", connectionId, e.getMessage());
        } finally {
            localInFlight.remove(connectionId);
        }
    }
}
