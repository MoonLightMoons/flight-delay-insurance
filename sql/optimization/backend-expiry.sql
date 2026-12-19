-- 在获准的隔离库对照，先检查同列索引。启用后台到期扫描前由数据库负责人按计划应用。
EXPLAIN SELECT policy_id FROM insurance_policy
 WHERE status='ACTIVE' AND expires_at<=UTC_TIMESTAMP(3) ORDER BY expires_at,policy_id LIMIT 200;
CREATE INDEX idx_policy_expiry ON insurance_policy(status,expires_at,policy_id);
EXPLAIN SELECT policy_id FROM insurance_policy
 WHERE status='ACTIVE' AND expires_at<=UTC_TIMESTAMP(3) ORDER BY expires_at,policy_id LIMIT 200;
