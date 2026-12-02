-- provider_errors had no foreign key: deleting a connection deleted its runs (ON DELETE CASCADE) but left their errors
-- behind for good, as the 30-day cleanup finds errors through their runs. Errors are part of their run, so they now go
-- with it, as V44 did for the other references to a connection (owned rows CASCADE, data that stays SET NULL).

-- No run may go between the two statements below, or its errors would fail the new constraint. Runs first, as the
-- cascade from a connection delete takes them.
LOCK TABLE provider_sync_runs, provider_errors IN SHARE ROW EXCLUSIVE MODE;

DELETE FROM provider_errors e
WHERE NOT EXISTS (SELECT 1 FROM provider_sync_runs r WHERE r.id = e.sync_run_id);

ALTER TABLE provider_errors
    ADD CONSTRAINT provider_errors_sync_run_id_fkey FOREIGN KEY (sync_run_id) REFERENCES provider_sync_runs(id) ON DELETE CASCADE;
