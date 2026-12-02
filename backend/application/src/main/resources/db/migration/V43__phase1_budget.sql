-- The phase 1 budget of each run (docs/THIET_KE_METRIC_1_PHUT.md §9, §13): 0.60·C minus the time the host step took.
-- A run is "slow" when phase1_ms exceeds it; Sync History and the SLO query compare the two.
ALTER TABLE provider_sync_runs ADD COLUMN phase1_budget_ms BIGINT;
