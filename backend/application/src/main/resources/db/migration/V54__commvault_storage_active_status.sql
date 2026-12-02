ALTER TABLE backup_repositories ADD COLUMN is_active BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE commvault_storage_policy_copies ADD COLUMN is_active BOOLEAN NOT NULL DEFAULT TRUE;

CREATE INDEX idx_backup_repositories_tenant_active ON backup_repositories(tenant_id, is_active);
CREATE INDEX idx_commvault_policy_copies_tenant_active ON commvault_storage_policy_copies(tenant_id, provider_connection_id, is_active);
