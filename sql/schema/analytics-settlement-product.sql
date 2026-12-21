-- 在主库部署，复制到从库后仅向分析账号授予本视图 SELECT。按产品代码合并条款版本。
CREATE SQL SECURITY DEFINER VIEW v_analytics_settlement_product AS
SELECT DATE(t.occurred_at) AS settled_on, t.currency, i.product_code,
       SUM(t.business_type='PREMIUM') AS premium_count,
       SUM(IF(t.business_type='PREMIUM',t.amount,0)) AS premium_amount,
       SUM(t.business_type='PAYOUT') AS payout_count,
       SUM(IF(t.business_type='PAYOUT',t.amount,0)) AS payout_amount
FROM fund_transaction t
JOIN insurance_policy p ON p.policy_id=t.policy_id
JOIN insurance_product i ON i.product_id=p.product_id
GROUP BY DATE(t.occurred_at), t.currency, i.product_code;
