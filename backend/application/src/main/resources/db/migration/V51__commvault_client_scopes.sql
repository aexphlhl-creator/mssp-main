CREATE TABLE commvault_client_scopes (
    id UUID PRIMARY KEY,
    tenant_id VARCHAR(255) NOT NULL,
    provider_connection_id UUID NOT NULL REFERENCES provider_connections(id) ON DELETE CASCADE,
    client_id VARCHAR(32) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    CONSTRAINT uq_commvault_client_scope UNIQUE (tenant_id, provider_connection_id, client_id)
);

CREATE INDEX idx_commvault_client_scopes_connection
    ON commvault_client_scopes (tenant_id, provider_connection_id);
