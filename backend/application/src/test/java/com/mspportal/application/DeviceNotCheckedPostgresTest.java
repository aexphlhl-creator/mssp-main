package com.mspportal.application;

import com.mspportal.common.tenant.TenantContext;
import com.mspportal.monitoring.dto.ProviderMappingSummary;
import com.mspportal.monitoring.repository.DeviceRepository;
import com.mspportal.monitoring.service.DeviceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SYNC-29 on real PostgreSQL: H2 shifts the times it reads back, so the age of the last run is checked here. */
@EnabledIfEnvironmentVariable(named = "MSP_PG_TEST_URL", matches = ".+")
class DeviceNotCheckedPostgresTest extends SliceWriterPostgresFixture {

    @Autowired
    DeviceService devices;
    @Autowired
    DeviceRepository deviceRepository;
    @Autowired
    PlatformTransactionManager txm;

    private ProviderMappingSummary mapping() {
        TenantContext.setCurrentTenant(TENANT);
        try {
            return new TransactionTemplate(txm).execute(s ->
                    devices.mapToResponse(deviceRepository.findById(device).orElseThrow()).getProviderMappings().get(0));
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    void withoutARunForFiveMinutesTheLastStatusIsNotShownAsCurrent() {
        jdbc.update("UPDATE provider_connections SET status = 'CONNECTED' WHERE id = ?", connection); // the fixture's 'ACTIVE' is no JPA status
        jdbc.update("UPDATE provider_resource_mappings SET data_status = 'OK', data_checked_at = now() WHERE internal_resource_id = ?", device);
        jdbc.update("UPDATE provider_connections SET last_sync_at = now() - interval '4 minutes' WHERE id = ?", connection);
        assertEquals("OK", mapping().getDataStatus());

        jdbc.update("UPDATE provider_connections SET last_sync_at = now() - interval '6 minutes' WHERE id = ?", connection);
        ProviderMappingSummary stale = mapping();
        assertEquals("NOT_CHECKED", stale.getDataStatus());
        assertTrue(stale.getDataDetail().startsWith("No sync since "), stale.getDataDetail());
        assertEquals("OK", jdbc.queryForObject("SELECT data_status FROM provider_resource_mappings WHERE internal_resource_id = ?",
                String.class, device), "nothing stored changes");

        jdbc.update("UPDATE provider_connections SET last_sync_at = NULL WHERE id = ?", connection);
        assertEquals("Never synced; last status: OK", mapping().getDataDetail());
    }

    @Test
    void aDeviceLeftUncheckedWhileItsConnectionSyncsIsNotCheckedButOthersKeepTheirStatus() {
        jdbc.update("UPDATE provider_connections SET status = 'CONNECTED', last_sync_at = now() WHERE id = ?", connection);
        jdbc.update("UPDATE provider_resource_mappings SET sync_status = 'SYNCED', data_status = 'OK', data_checked_at = now() - interval '1 minute' "
                + "WHERE internal_resource_id = ?", device);
        assertEquals("OK", mapping().getDataStatus(), "checked a minute ago");

        // deferred run after run: the connection syncs, this device is not checked
        jdbc.update("UPDATE provider_resource_mappings SET data_checked_at = now() - interval '6 minutes' WHERE internal_resource_id = ?", device);
        ProviderMappingSummary unchecked = mapping();
        assertEquals("NOT_CHECKED", unchecked.getDataStatus());
        assertTrue(unchecked.getDataDetail().contains("the connection syncs, but this device was not checked; last status: OK"),
                unchecked.getDataDetail());

        // why a value is missing stays visible
        jdbc.update("UPDATE provider_resource_mappings SET data_status = 'PARTIAL', data_detail = 'Missing: Disk' WHERE internal_resource_id = ?", device);
        assertTrue(mapping().getDataDetail().endsWith("; last status: PARTIAL (Missing: Disk)"), mapping().getDataDetail());

        // statuses that already say the values are not current, or hide them, keep their own label, even when the
        // connection has stopped too: stale metrics, failed sync, disabled host, host gone from the provider
        for (String status : new String[] {"STALE", "SYNC_FAILED", "NOT_MONITORED", "NO_DATA", "UNSUPPORTED"}) {
            jdbc.update("UPDATE provider_resource_mappings SET data_status = ? WHERE internal_resource_id = ?", status, device);
            assertEquals(status, mapping().getDataStatus(), status);
            jdbc.update("UPDATE provider_connections SET last_sync_at = now() - interval '6 minutes' WHERE id = ?", connection);
            assertEquals(status, mapping().getDataStatus(), status + " with the connection stopped");
            jdbc.update("UPDATE provider_connections SET last_sync_at = now() WHERE id = ?", connection);
        }
    }
}
