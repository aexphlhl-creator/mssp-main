-- Hosts the provider reported that have no device in the portal yet (they need Import Devices); NULL for older runs
ALTER TABLE provider_sync_runs ADD COLUMN hosts_not_imported INTEGER;
