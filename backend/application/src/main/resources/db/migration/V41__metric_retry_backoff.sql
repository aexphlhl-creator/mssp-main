-- Back-off level of a device whose history holds a minute too large to read (docs/THIET_KE_METRIC_1_PHUT.md §7).
-- metrics_retry_after (V40) keeps when the device may be tried again; this column keeps the level that produced it.
ALTER TABLE provider_resource_mappings
    ADD COLUMN metrics_retry_minutes INTEGER NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_mappings_metrics_retry_minutes CHECK (metrics_retry_minutes IN (0, 5, 10, 20, 40, 60));
