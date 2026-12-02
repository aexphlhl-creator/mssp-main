-- One snapshot per device per minute (docs/THIET_KE_METRIC_1_PHUT.md §4, §12).
-- The old sync could store several snapshots in one minute when syncs ran seconds apart. Approved cleanup:
-- keep the latest collected_at of each device minute (ties: latest created_at, then id) and report what was removed.
DO $$
DECLARE removed integer;
BEGIN
    WITH ranked AS (
        SELECT id, row_number() OVER (
                   PARTITION BY device_id, to_timestamp(floor(extract(epoch FROM collected_at) / 60) * 60)
                   ORDER BY collected_at DESC, created_at DESC NULLS LAST, id DESC) AS rn
        FROM device_metrics)
    DELETE FROM device_metrics m USING ranked r WHERE m.id = r.id AND r.rn > 1;
    GET DIAGNOSTICS removed = ROW_COUNT;
    RAISE NOTICE 'V39: removed % duplicate same-minute metric snapshots', removed;
END $$;
