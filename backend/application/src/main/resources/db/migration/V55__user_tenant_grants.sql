-- V55__user_tenant_grants.sql
-- Add is_super_admin column to users table and create user_tenant_grants table for tenant scoped authorization

CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

ALTER TABLE users ADD COLUMN IF NOT EXISTS is_super_admin BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS user_tenant_grants (
    id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    tenant_identifier VARCHAR(255) NOT NULL REFERENCES tenants(tenant_identifier) ON DELETE CASCADE,
    created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
    created_by VARCHAR(255),
    CONSTRAINT uq_user_tenant UNIQUE (user_id, tenant_identifier)
);

CREATE INDEX IF NOT EXISTS idx_user_tenant_grants_user_id ON user_tenant_grants(user_id);
CREATE INDEX IF NOT EXISTS idx_user_tenant_grants_tenant_id ON user_tenant_grants(tenant_identifier);

DO $$
DECLARE
    v_count INTEGER;
BEGIN
    UPDATE users SET is_super_admin = TRUE WHERE email = 'admin@mspportal.local';
    GET DIAGNOSTICS v_count = ROW_COUNT;
    IF v_count != 1 THEN
        RAISE EXCEPTION 'Bootstrap failed: Exactly one Super Admin account (admin@mspportal.local) must be present, found %', v_count;
    END IF;
END $$;
