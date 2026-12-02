-- V13 added provider_connection_id and raw_data_reference to these tables without ON DELETE: a raw record or a
-- connection still pointed at could not be deleted, so once anything wrote these columns the 30-day raw data cleanup
-- and connection deletes would fail. As V36 did for alerts: the data stays, only the link is cleared.
-- (docs/HUONG_DAN_CODEBASE.md §11; ProviderReferencesPostgresTest checks that no reference blocks a delete)

ALTER TABLE devices
    DROP CONSTRAINT devices_provider_connection_id_fkey,
    ADD CONSTRAINT devices_provider_connection_id_fkey FOREIGN KEY (provider_connection_id) REFERENCES provider_connections(id) ON DELETE SET NULL,
    DROP CONSTRAINT devices_raw_data_reference_fkey,
    ADD CONSTRAINT devices_raw_data_reference_fkey FOREIGN KEY (raw_data_reference) REFERENCES provider_raw_data(id) ON DELETE SET NULL;

ALTER TABLE backup_jobs
    DROP CONSTRAINT backup_jobs_provider_connection_id_fkey,
    ADD CONSTRAINT backup_jobs_provider_connection_id_fkey FOREIGN KEY (provider_connection_id) REFERENCES provider_connections(id) ON DELETE SET NULL,
    DROP CONSTRAINT backup_jobs_raw_data_reference_fkey,
    ADD CONSTRAINT backup_jobs_raw_data_reference_fkey FOREIGN KEY (raw_data_reference) REFERENCES provider_raw_data(id) ON DELETE SET NULL;

ALTER TABLE backup_executions
    DROP CONSTRAINT backup_executions_provider_connection_id_fkey,
    ADD CONSTRAINT backup_executions_provider_connection_id_fkey FOREIGN KEY (provider_connection_id) REFERENCES provider_connections(id) ON DELETE SET NULL,
    DROP CONSTRAINT backup_executions_raw_data_reference_fkey,
    ADD CONSTRAINT backup_executions_raw_data_reference_fkey FOREIGN KEY (raw_data_reference) REFERENCES provider_raw_data(id) ON DELETE SET NULL;

ALTER TABLE backup_repositories
    DROP CONSTRAINT backup_repositories_provider_connection_id_fkey,
    ADD CONSTRAINT backup_repositories_provider_connection_id_fkey FOREIGN KEY (provider_connection_id) REFERENCES provider_connections(id) ON DELETE SET NULL,
    DROP CONSTRAINT backup_repositories_raw_data_reference_fkey,
    ADD CONSTRAINT backup_repositories_raw_data_reference_fkey FOREIGN KEY (raw_data_reference) REFERENCES provider_raw_data(id) ON DELETE SET NULL;

ALTER TABLE backup_alerts
    DROP CONSTRAINT backup_alerts_provider_connection_id_fkey,
    ADD CONSTRAINT backup_alerts_provider_connection_id_fkey FOREIGN KEY (provider_connection_id) REFERENCES provider_connections(id) ON DELETE SET NULL,
    DROP CONSTRAINT backup_alerts_raw_data_reference_fkey,
    ADD CONSTRAINT backup_alerts_raw_data_reference_fkey FOREIGN KEY (raw_data_reference) REFERENCES provider_raw_data(id) ON DELETE SET NULL;

ALTER TABLE security_events
    DROP CONSTRAINT security_events_provider_connection_id_fkey,
    ADD CONSTRAINT security_events_provider_connection_id_fkey FOREIGN KEY (provider_connection_id) REFERENCES provider_connections(id) ON DELETE SET NULL,
    DROP CONSTRAINT security_events_raw_data_reference_fkey,
    ADD CONSTRAINT security_events_raw_data_reference_fkey FOREIGN KEY (raw_data_reference) REFERENCES provider_raw_data(id) ON DELETE SET NULL;

ALTER TABLE security_endpoints
    DROP CONSTRAINT security_endpoints_provider_connection_id_fkey,
    ADD CONSTRAINT security_endpoints_provider_connection_id_fkey FOREIGN KEY (provider_connection_id) REFERENCES provider_connections(id) ON DELETE SET NULL,
    DROP CONSTRAINT security_endpoints_raw_data_reference_fkey,
    ADD CONSTRAINT security_endpoints_raw_data_reference_fkey FOREIGN KEY (raw_data_reference) REFERENCES provider_raw_data(id) ON DELETE SET NULL;

ALTER TABLE vulnerabilities
    DROP CONSTRAINT vulnerabilities_provider_connection_id_fkey,
    ADD CONSTRAINT vulnerabilities_provider_connection_id_fkey FOREIGN KEY (provider_connection_id) REFERENCES provider_connections(id) ON DELETE SET NULL,
    DROP CONSTRAINT vulnerabilities_raw_data_reference_fkey,
    ADD CONSTRAINT vulnerabilities_raw_data_reference_fkey FOREIGN KEY (raw_data_reference) REFERENCES provider_raw_data(id) ON DELETE SET NULL;
