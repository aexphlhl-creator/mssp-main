-- Sync history page: latest runs of one connection
CREATE INDEX idx_provider_sync_runs_connection_started ON provider_sync_runs(provider_connection_id, started_at DESC);

-- Deleting an old run sets these to NULL (V36 FKs); without an index each deleted run scans the whole table
CREATE INDEX idx_alerts_sync_run_id ON alerts(sync_run_id);
CREATE INDEX idx_device_metrics_sync_run_id ON device_metrics(sync_run_id);
