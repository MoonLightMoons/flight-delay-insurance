-- 同库、同一批数据、同一筛选、同一排序，仅屏蔽或放开候选索引。
SELECT COUNT(*) AS rows_actual,COUNT(DISTINCT passenger_id) AS passengers FROM insurance_policy;
EXPLAIN SELECT policy_id,flight_id,product_id,status,premium_amount,created_at
FROM insurance_policy IGNORE INDEX (idx_policy_history)
WHERE passenger_id=1 ORDER BY created_at DESC,policy_id DESC LIMIT 20;
EXPLAIN SELECT policy_id,flight_id,product_id,status,premium_amount,created_at
FROM insurance_policy
WHERE passenger_id=1 ORDER BY created_at DESC,policy_id DESC LIMIT 20;
-- 同一旅客的日期过滤。比较实际用到的联合键长度及读取行数。
EXPLAIN ANALYZE SELECT policy_id FROM insurance_policy
 WHERE passenger_id=1 AND DATE(created_at)='2025-03-09';
EXPLAIN ANALYZE SELECT policy_id FROM insurance_policy
 WHERE passenger_id=1 AND created_at>='2025-03-09' AND created_at<'2025-03-10';
