-- V56__user_tenant_grants_updated_at.sql
-- Add missing updated_at column to user_tenant_grants table to match BaseEntity

ALTER TABLE user_tenant_grants ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP;
