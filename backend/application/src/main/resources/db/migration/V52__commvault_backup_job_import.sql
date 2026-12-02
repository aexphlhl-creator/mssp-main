ALTER TABLE backup_jobs ALTER COLUMN repository_id DROP NOT NULL;

CREATE UNIQUE INDEX uq_backup_jobs_provider_object
    ON backup_jobs (tenant_id, provider_connection_id, provider_object_id)
    WHERE provider_name = 'COMMVAULT' AND provider_connection_id IS NOT NULL AND provider_object_id IS NOT NULL;

CREATE UNIQUE INDEX uq_backup_executions_provider_object
    ON backup_executions (tenant_id, provider_connection_id, provider_object_id)
    WHERE provider_name = 'COMMVAULT' AND provider_connection_id IS NOT NULL AND provider_object_id IS NOT NULL;
