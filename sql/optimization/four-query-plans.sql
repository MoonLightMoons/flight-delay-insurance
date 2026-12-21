-- 仅查询。主库开发账号执行，EXPLAIN ANALYZE 会实际运行查询，请在低峰期逐条执行。
-- 计时去掉 EXPLAIN ANALYZE 前缀，使用同一 JDBC 连接读取完整结果。
-- 结算两条也可用从库分析账号直接 SELECT，视图执行计划由主库开发账号采集。

-- 管理员理赔计数基线
EXPLAIN ANALYZE
select count(*) from insurance_claim c join insurance_policy p on p.policy_id=c.policy_id;

-- 管理员理赔计数优化
EXPLAIN ANALYZE
select count(*) from insurance_claim;

-- 保单基线，建索引后忽略新索引复现
EXPLAIN ANALYZE
select cast(policy_id as char) policyId,cast(flight_id as char) flightId,cast(product_id as char) productId,
       status,cast(premium_amount as char) premiumAmount,date_format(created_at,'%Y-%m-%dT%H:%i:%s.%fZ') createdAt
FROM insurance_policy IGNORE INDEX (idx_policy_created,idx_policy_status_created)
ORDER BY created_at desc,policy_id desc limit 20;

-- 保单首页
EXPLAIN ANALYZE
select cast(policy_id as char) policyId,cast(flight_id as char) flightId,cast(product_id as char) productId,
       status,cast(premium_amount as char) premiumAmount,date_format(created_at,'%Y-%m-%dT%H:%i:%s.%fZ') createdAt
FROM insurance_policy
ORDER BY created_at desc,policy_id desc limit 20;

-- 生效中保单
EXPLAIN ANALYZE
select cast(policy_id as char) policyId,cast(flight_id as char) flightId,cast(product_id as char) productId,
       status,cast(premium_amount as char) premiumAmount,date_format(created_at,'%Y-%m-%dT%H:%i:%s.%fZ') createdAt
FROM insurance_policy
WHERE status='ACTIVE'
ORDER BY created_at desc,policy_id desc limit 20;

-- 已过期保单
EXPLAIN ANALYZE
select cast(policy_id as char) policyId,cast(flight_id as char) flightId,cast(product_id as char) productId,
       status,cast(premium_amount as char) premiumAmount,date_format(created_at,'%Y-%m-%dT%H:%i:%s.%fZ') createdAt
FROM insurance_policy
WHERE status='EXPIRED'
ORDER BY created_at desc,policy_id desc limit 20;

-- 产品明细视图
EXPLAIN ANALYZE
SELECT product_code productCode,currency,SUM(premium_count) premiumCount,SUM(payout_count) payoutCount,
       CAST(SUM(premium_amount) AS CHAR) premiumAmount,CAST(SUM(payout_amount) AS CHAR) payoutAmount,
       ROUND(SUM(payout_amount)/NULLIF(SUM(premium_amount),0),4) cashPayoutRatio
FROM v_analytics_settlement_product
WHERE settled_on>='2024-01-01' AND settled_on<'2026-01-01' AND currency='CNY'
GROUP BY productCode,currency
ORDER BY productCode LIMIT 101;

-- 产品日汇总
EXPLAIN ANALYZE
SELECT product_code productCode,currency,SUM(premium_count) premiumCount,SUM(payout_count) payoutCount,
       CAST(SUM(premium_amount) AS CHAR) premiumAmount,CAST(SUM(payout_amount) AS CHAR) payoutAmount,
       ROUND(SUM(payout_amount)/NULLIF(SUM(premium_amount),0),4) cashPayoutRatio
FROM v_analytics_settlement_product_daily
WHERE settled_on>='2024-01-01' AND settled_on<'2026-01-01' AND currency='CNY'
GROUP BY productCode,currency
ORDER BY productCode LIMIT 101;

-- 航班号旧驱动顺序
EXPLAIN ANALYZE
SELECT STRAIGHT_JOIN f.flight_date,f.flight_id
FROM flight_schedule f JOIN flight_identity i ON i.flight_id=f.flight_id AND i.flight_date=f.flight_date
WHERE f.flight_date>='2025-12-01' AND f.flight_date<'2026-01-01' AND i.flight_number='1234'
ORDER BY f.flight_date,f.flight_id LIMIT 13;

-- 航班号新驱动顺序
EXPLAIN ANALYZE
SELECT i.flight_date,i.flight_id
FROM flight_identity i STRAIGHT_JOIN flight_schedule f ON i.flight_id=f.flight_id AND i.flight_date=f.flight_date
WHERE i.flight_date>='2025-12-01' AND i.flight_date<'2026-01-01' AND i.flight_number='1234'
ORDER BY i.flight_date,i.flight_id LIMIT 13;

-- 全日期逐日对账，期望 0。
SELECT COUNT(*) AS mismatches FROM (
    SELECT settled_on,currency,product_code FROM (
        SELECT * FROM v_analytics_settlement_product
        UNION ALL
        SELECT settled_on,currency,product_code,-SUM(premium_count),-SUM(premium_amount),-SUM(payout_count),-SUM(payout_amount)
        FROM v_analytics_settlement_product_daily GROUP BY settled_on,currency,product_code
    ) z GROUP BY settled_on,currency,product_code
    HAVING SUM(premium_count)<>0 OR SUM(premium_amount)<>0 OR SUM(payout_count)<>0 OR SUM(payout_amount)<>0 OR COUNT(*)<>2
) diff;
