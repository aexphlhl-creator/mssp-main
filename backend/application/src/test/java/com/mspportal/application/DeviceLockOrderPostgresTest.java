package com.mspportal.application;

import com.mspportal.common.tenant.TenantContext;
import com.mspportal.monitoring.service.DeviceLocks;
import com.mspportal.monitoring.service.SiteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §16 on real PostgreSQL: a sync write group and a site delete both lock devices in ascending id, so they wait for each
 * other but never in a circle. The control case locks out of order and shows the deadlock the rule prevents.
 */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class DeviceLockOrderPostgresTest extends SliceWriterPostgresFixture {

    @Autowired
    DeviceLocks deviceLocks;
    @Autowired
    SiteService sites;
    @Autowired
    PlatformTransactionManager txm;
    @Autowired
    com.mspportal.monitoring.controller.SiteController siteController;
    @Autowired
    com.mspportal.monitoring.service.DeviceService deviceService;

    private final UUID site = UUID.randomUUID();
    private UUID lo, mid, hi; // the site's devices, in the order PostgreSQL sorts their ids

    @BeforeEach
    void siteWithThreeDevices() {
        jdbc.update("INSERT INTO sites (id, tenant_id, name, status) VALUES (?, ?, 'pg-test site', 'ACTIVE')", site, TENANT);
        List<UUID> ids = Stream.generate(UUID::randomUUID).limit(3).sorted(Comparator.comparing(UUID::toString)).toList();
        lo = ids.get(0);
        mid = ids.get(1);
        hi = ids.get(2);
        for (UUID id : ids) {
            insertDevice(id, TENANT);
            jdbc.update("UPDATE devices SET site_id = ? WHERE id = ?", site, id);
        }
    }

    @AfterEach
    void dropSite() {
        jdbc.update("DELETE FROM sites WHERE id = ?", site);
    }

    /** A sync write group: its devices locked as the code does, given in {@code input} order, held until released. */
    private CompletableFuture<Void> syncGroup(List<UUID> input, CountDownLatch locked, CountDownLatch release) {
        return CompletableFuture.runAsync(() -> new TransactionTemplate(txm).executeWithoutResult(tx -> {
            deviceLocks.lockInOrder(input);
            input.forEach(id -> jdbc.update("UPDATE devices SET hostname = 'synced' WHERE id = ?", id));
            locked.countDown();
            await(release);
        }), SESSIONS);
    }

    private CompletableFuture<Void> deleteSite() {
        return CompletableFuture.runAsync(() -> {
            TenantContext.setCurrentTenant(TENANT);
            try {
                sites.deleteSite(site, null);
            } finally {
                TenantContext.clear();
            }
        }, SESSIONS);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Devices still on the site: none once its delete went through (they stay, with no site). */
    private int siteDevices() {
        return jdbc.queryForObject("SELECT count(*) FROM devices WHERE site_id = ?", Integer.class, site);
    }

    @Test
    void deletingASiteKeepsItsDevicesWithTheirAlertsAndMetricsAndNoSite() throws Exception {
        jdbc.update("INSERT INTO alerts (tenant_id, device_id, type, severity, title, status) VALUES (?, ?, 'TEST', 'WARNING', 'pg-test', 'OPEN')", TENANT, lo);
        jdbc.update("INSERT INTO device_metrics (tenant_id, device_id, collected_at, minute_bucket) VALUES (?, ?, now(), date_trunc('minute', now()))", TENANT, lo);

        deleteSite().get(10, TimeUnit.SECONDS);

        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM sites WHERE id = ?", Integer.class, site));
        assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM devices WHERE id IN (?, ?, ?) AND site_id IS NULL", Integer.class, lo, mid, hi));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM alerts WHERE device_id = ?", Integer.class, lo));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM device_metrics WHERE device_id = ?", Integer.class, lo));
    }

    @Test
    void aSiteDeleteWaitsForASyncHoldingItsDevicesThenBothFinish() throws Exception {
        CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1);
        CompletableFuture<Void> sync = syncGroup(List.of(hi, lo, mid), locked, release); // given out of order
        await(locked);

        CompletableFuture<Void> delete = deleteSite();
        waitingOn("SELECT id FROM devices WHERE id"); // the delete waits on a device the sync holds
        assertFalse(delete.isDone());

        release.countDown();
        sync.get(10, TimeUnit.SECONDS);
        delete.get(10, TimeUnit.SECONDS);
        assertEquals(0, siteDevices(), "the delete went through after the sync committed");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM sites WHERE id = ?", Integer.class, site));
    }

    /** A metric slice of the fixture's connection, as the writer takes its locks: the connection, its mapping, later its device. */
    private CompletableFuture<Void> sliceHoldingTheMapping(CountDownLatch mappingHeld, CountDownLatch release) {
        return CompletableFuture.runAsync(() -> new TransactionTemplate(txm).executeWithoutResult(tx -> {
            jdbc.queryForList("SELECT id FROM provider_connections WHERE id = ? FOR NO KEY UPDATE", connection);
            jdbc.queryForList("SELECT id FROM provider_resource_mappings WHERE internal_resource_id = ? FOR UPDATE", device);
            mappingHeld.countDown();
            await(release);
            jdbc.queryForList("SELECT id FROM devices WHERE id = ? FOR UPDATE", device);
        }), SESSIONS);
    }

    /**
     * Devices D5: deleting a device also deletes its mapping, which a metric slice locks before the device. The delete takes
     * the connection first, as the slice does, so it waits for the slice and the two never wait on each other in a circle.
     */
    @Test
    void aDeviceDeleteWaitsForAMetricSliceOfItsConnectionThenBothFinish() throws Exception {
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        CompletableFuture<Void> slice = sliceHoldingTheMapping(held, release);
        await(held);

        CompletableFuture<Void> delete = CompletableFuture.runAsync(() -> {
            TenantContext.setCurrentTenant(TENANT);
            try {
                deviceService.deleteDevice(device, null);
            } finally {
                TenantContext.clear();
            }
        }, SESSIONS);
        waitingOn("SELECT id FROM provider_connections WHERE id"); // the delete waits on the connection the slice holds
        assertFalse(delete.isDone());

        release.countDown();
        slice.get(10, TimeUnit.SECONDS);
        delete.get(10, TimeUnit.SECONDS);
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM devices WHERE id = ?", Integer.class, device));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM provider_resource_mappings WHERE internal_resource_id = ?", Integer.class, device));
    }

    @Test
    void aSyncAndASiteDeleteOverSeveralDevicesInAnotherOrderDoNotDeadlock() throws Exception {
        // the sync is handed [hi, mid] and holds both; the delete takes lo, then waits for mid
        CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1);
        CompletableFuture<Void> sync = syncGroup(List.of(hi, mid), locked, release);
        await(locked);
        CompletableFuture<Void> delete = deleteSite();
        waitingOn("SELECT id FROM devices WHERE id");

        release.countDown();
        sync.get(10, TimeUnit.SECONDS); // no deadlock: neither side failed
        delete.get(10, TimeUnit.SECONDS);
        assertEquals(0, siteDevices());
    }

    /**
     * Why locking the site row first is enough: adding a device to a site, by insert or by moving it from another site,
     * checks the foreign key with a share lock on the site row, and that waits for the delete's FOR UPDATE.
     */
    @Test
    void whileASiteIsLockedForDeleteNoDeviceCanJoinIt() throws Exception {
        UUID otherSite = UUID.randomUUID();
        UUID moved = UUID.randomUUID();
        jdbc.update("INSERT INTO sites (id, tenant_id, name, status) VALUES (?, ?, 'pg-test other', 'ACTIVE')", otherSite, TENANT);
        insertDevice(moved, TENANT);
        jdbc.update("UPDATE devices SET site_id = ? WHERE id = ?", otherSite, moved);
        UUID added = UUID.randomUUID();
        try {
            CompletableFuture<Void> deleting = holding("SELECT id FROM sites WHERE id = ? FOR UPDATE", site, 2_000, false);

            CompletableFuture<Void> insert = CompletableFuture.runAsync(() -> jdbc.update(
                    "INSERT INTO devices (id, tenant_id, hostname, device_type, status, site_id) VALUES (?, ?, 'joins', 'SERVER', 'ONLINE', ?)",
                    added, TENANT, site), SESSIONS);
            waitingOn("INSERT INTO devices");
            CompletableFuture<Void> move = CompletableFuture.runAsync(() -> jdbc.update("UPDATE devices SET site_id = ? WHERE id = ?", site, moved), SESSIONS);
            waitingOn("UPDATE devices SET site_id");
            assertFalse(insert.isDone());
            assertFalse(move.isDone());

            deleting.get(10, TimeUnit.SECONDS); // the holder rolls back: both go on
            insert.get(10, TimeUnit.SECONDS);
            move.get(10, TimeUnit.SECONDS);
        } finally {
            jdbc.update("DELETE FROM devices WHERE id IN (?, ?)", added, moved);
            jdbc.update("DELETE FROM sites WHERE id = ?", otherSite);
        }
    }

    @Test
    void repeatedNullAndDeletedIdsAreSkippedAndTheRestLocked() throws Exception {
        UUID deleted = UUID.randomUUID(); // a mapping can still point at a device someone deleted
        CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1);
        CompletableFuture<Void> sync = CompletableFuture.runAsync(() -> new TransactionTemplate(txm).executeWithoutResult(tx -> {
            deviceLocks.lockInOrder(java.util.Arrays.asList(hi, null, deleted, hi, lo));
            locked.countDown();
            await(release);
        }), SESSIONS);
        await(locked);

        CompletableFuture<Void> edit = CompletableFuture.runAsync(() -> jdbc.update("UPDATE devices SET hostname = 'edited' WHERE id = ?", hi), SESSIONS);
        waitingOn("UPDATE devices SET hostname"); // hi really is locked, once, despite being listed twice
        release.countDown();
        sync.get(10, TimeUnit.SECONDS);
        edit.get(10, TimeUnit.SECONDS);
        assertEquals("edited", jdbc.queryForObject("SELECT hostname FROM devices WHERE id = ?", String.class, hi));
    }

    private long deadlocks() {
        return jdbc.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()", Long.class);
    }

    private void awaitDeadlocks(long expected) throws InterruptedException {
        for (int i = 0; i < 40 && deadlocks() < expected; i++) {
            Thread.sleep(100); // the statistics are flushed a moment later
        }
        assertEquals(expected, deadlocks(), "exactly one deadlock happened");
    }

    /**
     * Another session that holds {@code hi} and, once told, asks for {@code lo}: against a site delete that holds lo and
     * waits for hi, a circle. It waits 10 s before looking for deadlocks and the delete 1 s, so the delete is the side
     * PostgreSQL ends. It keeps its locks half a second more, then commits.
     */
    private CompletableFuture<Void> holdHiThenAskForLo(CountDownLatch hiHeld, CountDownLatch askForLo) {
        return CompletableFuture.runAsync(() -> {
            try (java.sql.Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                c.createStatement().execute("SET LOCAL deadlock_timeout = '10s'");
                for (UUID id : List.of(hi, lo)) {
                    if (id == lo) await(askForLo);
                    try (java.sql.PreparedStatement st = c.prepareStatement("SELECT id FROM devices WHERE id = ? FOR UPDATE")) {
                        st.setObject(1, id);
                        st.execute();
                    }
                    if (id == hi) hiHeld.countDown();
                }
                Thread.sleep(500);
                c.commit();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, SESSIONS);
    }

    @Test
    void aSiteDeleteEndedByADeadlockFailsWith40P01AndItsRetryRunsInANewTransaction() throws Exception {
        long before = deadlocks();
        CountDownLatch hiHeld = new CountDownLatch(1), askForLo = new CountDownLatch(1);
        CompletableFuture<Void> other = holdHiThenAskForLo(hiHeld, askForLo);
        await(hiHeld);

        List<Long> transactionIds = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();
        CompletableFuture<Void> delete = CompletableFuture.runAsync(() -> {
            TenantContext.setCurrentTenant(TENANT);
            try {
                com.mspportal.common.db.DeadlockRetry.once("test delete", () -> {
                    try {
                        new TransactionTemplate(txm).executeWithoutResult(tx -> {
                            transactionIds.add(jdbc.queryForObject("SELECT txid_current()", Long.class));
                            sites.deleteSite(site, null); // joins this transaction, so its id is the one recorded
                        });
                    } catch (RuntimeException e) {
                        failures.add(e);
                        throw e;
                    }
                });
            } finally {
                TenantContext.clear();
            }
        }, SESSIONS);
        waitingOn("SELECT id FROM devices WHERE id"); // the delete holds the site and lo, and waits for hi
        askForLo.countDown();

        other.get(20, TimeUnit.SECONDS); // the other side was not the one ended
        delete.get(20, TimeUnit.SECONDS);
        assertEquals(1, failures.size());
        assertEquals("40P01", com.mspportal.common.db.DeadlockRetry.sqlState(failures.get(0)), "the first call was ended by the deadlock");
        assertEquals(2, transactionIds.size());
        assertTrue(!transactionIds.get(0).equals(transactionIds.get(1)), "the retry ran in a new transaction: " + transactionIds);
        assertEquals(0, siteDevices());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM sites WHERE id = ?", Integer.class, site));
        awaitDeadlocks(before + 1);
    }

    @Test
    void theSiteEndpointRetriesADeadlockedDelete() throws Exception {
        long before = deadlocks();
        CountDownLatch hiHeld = new CountDownLatch(1), askForLo = new CountDownLatch(1);
        CompletableFuture<Void> other = holdHiThenAskForLo(hiHeld, askForLo);
        await(hiHeld);

        CompletableFuture<Void> delete = CompletableFuture.runAsync(() -> {
            TenantContext.setCurrentTenant(TENANT);
            org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("admin@test", null,
                            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_PLATFORM_ADMIN"))));
            try {
                siteController.deleteSite(site, null);
            } finally {
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
                TenantContext.clear();
            }
        }, SESSIONS);
        waitingOn("SELECT id FROM devices WHERE id");
        askForLo.countDown();

        other.get(20, TimeUnit.SECONDS);
        delete.get(20, TimeUnit.SECONDS); // no error reaches the caller
        assertEquals(0, siteDevices());
        awaitDeadlocks(before + 1);
    }

    /** Control: the same two sides, but the sync locks hi before mid. PostgreSQL then has to kill one of them. */
    @Test
    void withoutTheOrderTheSameContentionDeadlocks() throws Exception {
        CountDownLatch hiLocked = new CountDownLatch(1), goOn = new CountDownLatch(1);
        CompletableFuture<Void> unorderedSync = CompletableFuture.runAsync(() -> new TransactionTemplate(txm).executeWithoutResult(tx -> {
            jdbc.queryForList("SELECT id FROM devices WHERE id = ? FOR UPDATE", hi);
            hiLocked.countDown();
            await(goOn);
            jdbc.queryForList("SELECT id FROM devices WHERE id = ? FOR UPDATE", mid);
        }), SESSIONS);
        await(hiLocked);
        CompletableFuture<Void> delete = deleteSite(); // takes lo and mid, then waits for hi
        waitingOn("SELECT id FROM devices WHERE id");
        goOn.countDown(); // the sync now wants mid: a circle

        int deadlocked = 0;
        for (CompletableFuture<Void> side : List.of(unorderedSync, delete)) {
            try {
                side.get(15, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                assertTrue(String.valueOf(e.getCause().getMessage()).contains("deadlock"), e.getCause().toString());
                deadlocked++;
            }
        }
        assertEquals(1, deadlocked, "PostgreSQL broke the circle by failing one side");
    }
}
