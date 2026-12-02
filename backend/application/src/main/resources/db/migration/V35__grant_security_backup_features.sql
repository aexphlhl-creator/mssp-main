-- Security/backup controllers check SECURITY_BASIC/ALERTS/ENDPOINT and BACKUP_BASIC/JOBS/ALERTS, but V3 only seeded
-- the older *_OVERVIEW/SECURITY_EDR keys, so every customer got 403 on /security and /backup.
-- Map old keys to new on every plan that has them (Silver/Gold); Bronze has none, so it stays without security/backup.
-- V35, not V32: V32/V33 are pending provider-connection migrations and V34 is the MONITORING_ALERTS grant.
INSERT INTO plan_features (plan_id, feature_key)
SELECT pf.plan_id, m.new_key
FROM plan_features pf
JOIN (VALUES
    ('SECURITY_OVERVIEW', 'SECURITY_BASIC'),
    ('SECURITY_OVERVIEW', 'SECURITY_ALERTS'),
    ('SECURITY_EDR',      'SECURITY_ENDPOINT'),
    ('BACKUP_OVERVIEW',   'BACKUP_BASIC'),
    ('BACKUP_OVERVIEW',   'BACKUP_JOBS'),
    ('BACKUP_OVERVIEW',   'BACKUP_ALERTS')
) AS m(old_key, new_key) ON pf.feature_key = m.old_key
ON CONFLICT DO NOTHING;
