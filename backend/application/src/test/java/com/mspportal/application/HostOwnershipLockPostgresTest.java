package com.mspportal.application;

import com.mspportal.monitoring.service.HostOwnership;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The import lock on real PostgreSQL: while one import holds the connections to a Zabbix server, an import of another
 * tenant to the same server waits, so both cannot pass the ownership check at once. Another server is not locked.
 */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class HostOwnershipLockPostgresTest extends SliceWriterPostgresFixture {

    private static final String HOLD_CONNECTION = "SELECT id FROM provider_connections WHERE id = ? FOR UPDATE";

    @Autowired
    HostOwnership ownership;
    @Autowired
    PlatformTransactionManager txm;

    private final UUID other = UUID.randomUUID();

    /** The import's lock, taken as DeviceService does: inside its own transaction. */
    private CompletableFuture<Void> importLock() {
        return CompletableFuture.runAsync(() -> new TransactionTemplate(txm).executeWithoutResult(s -> ownership.lockServer(connection)), SESSIONS);
    }

    private void urls(String ours, String theirs) {
        insertConnection(other, "PG_TEST_B");
        jdbc.update("UPDATE provider_connections SET base_url = ? WHERE id = ?", ours, connection);
        jdbc.update("UPDATE provider_connections SET base_url = ? WHERE id = ?", theirs, other);
    }

    @Test
    void anImportWaitsWhileAnotherTenantHoldsAConnectionToTheSameServer() throws Exception {
        urls("http://zbx.test", "HTTP://ZBX.test/api_jsonrpc.php"); // the same server, written differently
        CompletableFuture<Void> otherImport = holding(HOLD_CONNECTION, other, 2_000, false);

        CompletableFuture<Void> ours = importLock();
        waitingOn("SELECT id FROM provider_connections"); // our lockServer statement waits for the other tenant's row
        assertFalse(ours.isDone());

        otherImport.get(10, TimeUnit.SECONDS);
        ours.get(10, TimeUnit.SECONDS); // and goes on once that transaction ends
    }

    @Test
    void anImportDoesNotWaitForAConnectionToAnotherServer() throws Exception {
        urls("http://zbx.test", "http://other.test");
        CompletableFuture<Void> otherImport = holding(HOLD_CONNECTION, other, 3_000, false);

        importLock().get(2, TimeUnit.SECONDS); // done long before the other transaction ends

        otherImport.get(10, TimeUnit.SECONDS);
    }
}
