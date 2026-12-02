-- Step C of docs/THIET_KE_METRIC_1_PHUT.md §9: one run per connection per minute under a lease, and the cycle counters.
ALTER TABLE provider_connections
    ADD COLUMN sync_lease_owner      UUID,
    ADD COLUMN sync_lease_until      TIMESTAMP WITH TIME ZONE,
    ADD COLUMN hosts_synced_at       TIMESTAMP WITH TIME ZONE,
    ADD COLUMN last_scheduled_minute TIMESTAMP WITH TIME ZONE,
    ADD COLUMN cycles_missed         INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN cycles_skipped_busy   INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN cycles_abandoned      INTEGER NOT NULL DEFAULT 0;

-- The lease token of the run that owns the row, and whether the run had a host step
ALTER TABLE provider_sync_runs
    ADD COLUMN lease_token UUID,
    ADD COLUMN run_kind    VARCHAR(10),
    ADD CONSTRAINT chk_provider_sync_runs_run_kind CHECK (run_kind IN ('FULL', 'FAST'));
