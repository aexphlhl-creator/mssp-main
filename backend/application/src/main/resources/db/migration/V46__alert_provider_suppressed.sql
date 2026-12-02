-- PROB-10: Zabbix suppresses a problem during maintenance, or an operator does it by hand (6.2+, possibly without end).
-- The alert says so and keeps counting as before. A constant default is a catalog change on PostgreSQL 11+: no rewrite.
ALTER TABLE alerts ADD COLUMN provider_suppressed BOOLEAN NOT NULL DEFAULT FALSE;
