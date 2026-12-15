-- 只读核验，先确认连接的实例与选定的库。
SELECT DATABASE(),VERSION(),@@transaction_isolation;
SHOW STATUS LIKE 'Ssl_version';
SELECT COUNT(*) AS base_tables FROM information_schema.tables
 WHERE table_schema=DATABASE() AND table_type='BASE TABLE';
SELECT COUNT(*) AS total, SUM(data_source='BTS') AS bts_rows,
       SUM(data_source='SIMULATED') AS simulated_rows FROM flight_schedule;
SELECT COUNT(*) AS policies,COUNT(DISTINCT passenger_id,flight_id) AS distinct_trips FROM insurance_policy;
SHOW CREATE TABLE insurance_policy;
SHOW INDEX FROM insurance_policy;
SELECT p.policy_id,p.passenger_id,i.flight_id,i.flight_date,i.flight_number,s.status AS flight_status,
       p.product_id,p.terms_snapshot->>'$.termsVersion' AS version_at_issue,
       p.terms_snapshot->>'$.delayThresholdMinutes' AS threshold_at_issue,
       p.premium_amount,p.status,f.transaction_id,f.amount,f.business_type
FROM insurance_policy p JOIN flight_identity i ON i.flight_id=p.flight_id
 JOIN flight_schedule s ON s.flight_id=i.flight_id AND s.flight_date=i.flight_date
 LEFT JOIN fund_transaction f ON p.policy_id=f.policy_id AND f.business_type='PREMIUM'
ORDER BY p.policy_id DESC LIMIT 20;
-- 已签发、已过期保单应零异常，测试库的批量索引样本单独隔离。
SELECT p.policy_id,COUNT(f.transaction_id) AS premium_rows
FROM insurance_policy p LEFT JOIN fund_transaction f ON f.policy_id=p.policy_id AND f.business_type='PREMIUM'
 LEFT JOIN passenger_wallet w ON w.wallet_id=f.wallet_id
WHERE p.status IN ('ACTIVE','EXPIRED')
GROUP BY p.policy_id
HAVING COUNT(f.transaction_id)<>1 OR SUM(f.amount<>p.premium_amount OR f.reserve_id<>p.reserve_id
 OR f.currency<>p.currency OR w.passenger_id<>p.passenger_id OR f.claim_id IS NOT NULL OR w.wallet_id IS NULL)>0;
SELECT passenger_id,balance_amount,currency FROM passenger_wallet ORDER BY passenger_id LIMIT 10;
SELECT reserve_id,balance_amount,currency FROM insurance_reserve ORDER BY reserve_id LIMIT 10;
