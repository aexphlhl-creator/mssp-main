CREATE UNIQUE INDEX uq_backup_repositories_provider_object
    ON backup_repositories (tenant_id, provider_connection_id, provider_object_id)
    WHERE provider_name = 'COMMVAULT' AND provider_connection_id IS NOT NULL AND provider_object_id IS NOT NULL;

CREATE TABLE commvault_storage_policy_copies (
    id UUID PRIMARY KEY,
    tenant_id VARCHAR(255) NOT NULL,
    provider_connection_id UUID NOT NULL REFERENCES provider_connections(id) ON DELETE CASCADE,
    policy_id VARCHAR(64) NOT NULL,
    policy_name VARCHAR(255) NOT NULL,
    copy_id VARCHAR(64) NOT NULL,
    copy_name VARCHAR(255),
    library_id VARCHAR(64),
    library_name VARCHAR(255),
    media_agent_name VARCHAR(255),
    retention_days INTEGER,
    last_synced_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    UNIQUE (tenant_id, provider_connection_id, policy_id, copy_id)
);
CREATE INDEX idx_commvault_policy_copies_tenant ON commvault_storage_policy_copies (tenant_id, provider_connection_id);
