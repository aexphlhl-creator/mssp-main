-- V58__backup_alerts_client_and_actionable.sql
-- Add provider_client_id, client_name, and is_actionable to backup_alerts

ALTER TABLE backup_alerts 
    ADD COLUMN IF NOT EXISTS provider_client_id VARCHAR(100),
    ADD COLUMN IF NOT EXISTS client_name VARCHAR(255),
    ADD COLUMN IF NOT EXISTS is_actionable BOOLEAN NOT NULL DEFAULT true;

CREATE INDEX IF NOT EXISTS idx_backup_alerts_actionable_tenant 
    ON backup_alerts (tenant_id, is_actionable, status);
