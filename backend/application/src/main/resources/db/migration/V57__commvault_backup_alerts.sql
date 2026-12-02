-- V57__commvault_backup_alerts.sql
-- Add provider_severity and external_detected_at to backup_alerts, with idempotency index

ALTER TABLE backup_alerts 
    ADD COLUMN IF NOT EXISTS provider_severity INTEGER,
    ADD COLUMN IF NOT EXISTS external_detected_at TIMESTAMP WITH TIME ZONE;

CREATE UNIQUE INDEX IF NOT EXISTS uq_backup_alerts_provider_object 
    ON backup_alerts (tenant_id, provider_connection_id, provider_object_id)
    WHERE provider_name = 'COMMVAULT' AND provider_connection_id IS NOT NULL AND provider_object_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_backup_alerts_connection 
    ON backup_alerts (provider_connection_id);
