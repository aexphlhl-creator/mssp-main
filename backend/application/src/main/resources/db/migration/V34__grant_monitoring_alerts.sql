-- AlertController requires MONITORING_ALERTS but V3 never seeded it, so every customer got 403 on /monitoring/alerts.
-- Alert lifecycle is core monitoring (SRS FR-MON-004): grant it to every plan that has MONITORING_BASIC.
-- V34, not V32: V32/V33 are taken by pending provider-connection migrations.
INSERT INTO plan_features (plan_id, feature_key)
SELECT plan_id, 'MONITORING_ALERTS'
FROM plan_features
WHERE feature_key = 'MONITORING_BASIC'
ON CONFLICT DO NOTHING;
