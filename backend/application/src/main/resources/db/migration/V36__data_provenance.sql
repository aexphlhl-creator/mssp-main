-- P0: where each metric and alert came from, the provider's own alert severity, and why a device lacks data.
-- Only adds nullable columns: rows written before this (or entered manually) keep NULL = origin unknown.
-- ON DELETE SET NULL keeps the data when its connection, sync run or raw record is deleted.

ALTER TABLE device_metrics
    ADD COLUMN provider_connection_id UUID REFERENCES provider_connections(id) ON DELETE SET NULL,
    ADD COLUMN sync_run_id            UUID REFERENCES provider_sync_runs(id) ON DELETE SET NULL;

-- alerts already has provider_connection_id, provider_name, provider_object_id, raw_data_reference (V13).
ALTER TABLE alerts
    ADD COLUMN sync_run_id             UUID REFERENCES provider_sync_runs(id) ON DELETE SET NULL, -- run that first saw it
    ADD COLUMN provider_severity       VARCHAR(50),  -- as the provider sends it, e.g. Zabbix '4'
    ADD COLUMN provider_severity_label VARCHAR(100); -- e.g. 'High'

-- V13 created these without ON DELETE: once filled, deleting a connection or the 30-day raw data cleanup would fail.
ALTER TABLE alerts
    DROP CONSTRAINT alerts_provider_connection_id_fkey,
    DROP CONSTRAINT alerts_raw_data_reference_fkey,
    ADD CONSTRAINT alerts_provider_connection_id_fkey
        FOREIGN KEY (provider_connection_id) REFERENCES provider_connections(id) ON DELETE SET NULL,
    ADD CONSTRAINT alerts_raw_data_reference_fkey
        FOREIGN KEY (raw_data_reference) REFERENCES provider_raw_data(id) ON DELETE SET NULL;

-- Per device and connection: OK, PARTIAL, STALE, NO_DATA, UNSUPPORTED, SYNC_FAILED, NOT_MONITORED
ALTER TABLE provider_resource_mappings
    ADD COLUMN data_status     VARCHAR(30),
    ADD COLUMN data_detail     TEXT,
    ADD COLUMN data_checked_at TIMESTAMP WITH TIME ZONE;
