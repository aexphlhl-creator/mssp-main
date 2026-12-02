-- Per-minute metric snapshots (docs/THIET_KE_METRIC_1_PHUT.md §4, §7, §8, §10, §12).
-- Checks first and stops with a clear error; it never deletes or fixes data itself (V39 did the approved cleanup).
DO $$
DECLARE n integer;
BEGIN
    SELECT count(*) INTO n FROM device_metrics m JOIN devices d ON d.id = m.device_id
    WHERE m.tenant_id IS DISTINCT FROM d.tenant_id;
    IF n > 0 THEN RAISE EXCEPTION 'V40: % metric snapshots have a tenant different from their device', n; END IF;

    SELECT count(*) INTO n FROM (
        SELECT 1 FROM device_metrics
        GROUP BY device_id, to_timestamp(floor(extract(epoch FROM collected_at) / 60) * 60)
        HAVING count(*) > 1) g;
    IF n > 0 THEN RAISE EXCEPTION 'V40: % device minutes still have more than one snapshot', n; END IF;

    SELECT count(*) INTO n FROM device_metrics m
    WHERE m.device_id IS NULL OR m.tenant_id IS NULL
       OR NOT EXISTS (SELECT 1 FROM devices d WHERE d.id = m.device_id);
    IF n > 0 THEN RAISE EXCEPTION 'V40: % metric snapshots have a missing device or tenant', n; END IF;
END $$;

-- Snapshot identity: start of the UTC minute, computed from epoch seconds so the session time zone never matters
ALTER TABLE device_metrics
    ADD COLUMN minute_bucket      TIMESTAMP WITH TIME ZONE,
    ADD COLUMN sample_count       INTEGER,
    ADD COLUMN sample_fingerprint BIGINT,
    ADD COLUMN sample_clock_sum   BIGINT;
UPDATE device_metrics SET minute_bucket = to_timestamp(floor(extract(epoch FROM collected_at) / 60) * 60);
ALTER TABLE device_metrics
    ALTER COLUMN minute_bucket SET NOT NULL,
    ADD CONSTRAINT chk_device_metrics_minute_bucket
        CHECK (minute_bucket = to_timestamp(floor(extract(epoch FROM collected_at) / 60) * 60)),
    ADD CONSTRAINT uq_device_metrics_device_minute UNIQUE (device_id, minute_bucket);

-- A snapshot can only carry the tenant of its device
ALTER TABLE devices ADD CONSTRAINT uq_devices_id_tenant UNIQUE (id, tenant_id);
ALTER TABLE device_metrics ADD CONSTRAINT fk_device_metrics_device_tenant
    FOREIGN KEY (device_id, tenant_id) REFERENCES devices (id, tenant_id) ON DELETE CASCADE;

-- History cursor and retry back-off per device mapping
ALTER TABLE provider_resource_mappings
    ADD COLUMN metrics_synced_until      TIMESTAMP WITH TIME ZONE,
    ADD COLUMN metrics_retry_after       TIMESTAMP WITH TIME ZONE,
    ADD COLUMN metrics_items_fingerprint BIGINT;

-- Per-run counters (§8); devices_updated keeps using objects_updated
ALTER TABLE provider_sync_runs
    ADD COLUMN devices_deferred           INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN devices_failed             INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN backfill_pending           INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN oldest_gap_at              TIMESTAMP WITH TIME ZONE,
    ADD COLUMN history_rows_read          BIGINT  NOT NULL DEFAULT 0,
    ADD COLUMN anomalies                  INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN phase1_ms                  BIGINT,
    ADD COLUMN max_lag_seconds            INTEGER,
    ADD COLUMN snapshots_inserted         INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN snapshots_updated          INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN snapshots_unchanged        INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN snapshots_rejected_older   INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN recomputed_minutes_changed INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN lock_retries               INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN lock_failures              INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN timeout_retries            INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN timeout_failures           INTEGER NOT NULL DEFAULT 0;
