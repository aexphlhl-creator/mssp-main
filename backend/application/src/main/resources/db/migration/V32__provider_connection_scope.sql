-- Optional discovery scope of a connection: comma-separated provider group IDs (Zabbix host groups).
-- Empty means everything the credential can see; used when one Zabbix serves several customers.
ALTER TABLE provider_connections ADD COLUMN scope_group_ids TEXT;
