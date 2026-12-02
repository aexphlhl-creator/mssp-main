package com.mspportal.application;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Nothing may block deleting a raw record or a connection. V13 added provider_connection_id and raw_data_reference to
 * devices and the backup and security tables without ON DELETE: once anything wrote them, the 30-day raw data cleanup
 * and connection deletes would fail. V44 makes them SET NULL, as V36 did for alerts: the data stays, the link goes.
 */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class ProviderReferencesPostgresTest extends SliceWriterPostgresFixture {

    @Test
    void noForeignKeyBlocksDeletingARawRecordARunOrAConnection() {
        List<String> blocking = jdbc.queryForList("""
                SELECT conrelid::regclass || '.' || conname FROM pg_constraint
                WHERE contype = 'f'
                  AND confrelid IN ('provider_raw_data'::regclass, 'provider_sync_runs'::regclass, 'provider_connections'::regclass)
                  AND confdeltype NOT IN ('c', 'n')
                ORDER BY 1""", String.class);

        assertEquals(List.of(), blocking, "every reference is CASCADE (owned rows) or SET NULL (data that stays)");
    }

    /**
     * Sync errors belong to their run. Deleting a connection deletes its runs, and their errors used to stay behind for good:
     * the 30-day cleanup finds errors through their runs, so it never reached them. Since V45 they go with the run.
     */
    @Test
    void theSyncErrorsOfADeletedConnectionGoWithIt() {
        jdbc.update("INSERT INTO provider_errors (sync_run_id, provider_connection_id, error_type, error_message) "
                + "VALUES (?, ?, 'HOSTS', 'host.get failed')", run, connection);

        jdbc.update("DELETE FROM provider_connections WHERE id = ?", connection);

        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM provider_errors WHERE sync_run_id = ?", Integer.class, run));
    }

    @Test
    void aDeviceStillPointingAtARawRecordAndAConnectionKeepsItsDataWhenTheyGo() {
        UUID raw = UUID.randomUUID();
        jdbc.update("INSERT INTO provider_raw_data (id, tenant_id, provider_connection_id, provider_type, provider_name, resource_type, "
                + "provider_object_id, collected_at) VALUES (?, ?, ?, 'MONITORING', 'ZABBIX', 'DEVICE', 'h1', ?)",
                raw, TENANT, connection, Timestamp.from(Instant.now()));
        UUID other = UUID.randomUUID();
        insertConnection(other, TENANT);
        jdbc.update("UPDATE devices SET raw_data_reference = ?, provider_connection_id = ? WHERE id = ?", raw, other, device);

        jdbc.update("DELETE FROM provider_raw_data WHERE id = ?", raw); // as the 30-day cleanup does
        jdbc.update("DELETE FROM provider_connections WHERE id = ?", other);

        Map<String, Object> row = jdbc.queryForMap("SELECT raw_data_reference, provider_connection_id, hostname FROM devices WHERE id = ?", device);
        assertNull(row.get("raw_data_reference"));
        assertNull(row.get("provider_connection_id"));
        assertEquals("pg-test", row.get("hostname"), "the device itself stays");
    }
}
