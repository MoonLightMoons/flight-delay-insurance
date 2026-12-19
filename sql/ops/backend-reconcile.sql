-- 仅执行查询。用已登录旅客的保单编号替换 2，适用于本机独立环境与团队授权库。
SET @policy_id = 2;
SELECT p.policy_id, p.flight_id,p.status AS policy_status,p.premium_amount,
       p.terms_snapshot->>'$.termsVersion' AS terms_version,
       p.terms_snapshot->>'$.delayThresholdMinutes' AS threshold_minutes,
       l.event_id,l.version,l.status AS flight_status,
       l.change_detail->>'$.arrivalDelayMinutes' AS delay_minutes,
       c.claim_id,c.reason_code,c.status AS claim_status,c.payout_amount
FROM insurance_policy p LEFT JOIN insurance_claim c USING(policy_id)
LEFT JOIN flight_operation_log l ON l.event_id=c.event_id
WHERE p.policy_id=@policy_id;

SELECT transaction_id,policy_id,claim_id,business_type,amount,occurred_at
FROM fund_transaction WHERE policy_id=@policy_id ORDER BY transaction_id;

-- 下列查询按单检查四类异常。正常时无记录。
SELECT p.policy_id,c.claim_id,c.status,a.transaction_id AS premium_id,b.transaction_id AS payout_id
FROM insurance_policy p
LEFT JOIN passenger_wallet w ON w.passenger_id=p.passenger_id
LEFT JOIN insurance_claim c ON c.policy_id=p.policy_id
LEFT JOIN fund_transaction a ON a.policy_id=p.policy_id AND a.business_type='PREMIUM'
LEFT JOIN fund_transaction b ON b.policy_id=p.policy_id AND b.business_type='PAYOUT'
WHERE (p.effective_at IS NOT NULL)<>(a.transaction_id IS NOT NULL)
 OR (COALESCE(c.status='PAID',0)<>(b.transaction_id IS NOT NULL))
 OR (a.transaction_id IS NOT NULL AND
     (w.wallet_id IS NULL OR w.wallet_id<>a.wallet_id OR p.reserve_id<>a.reserve_id OR p.premium_amount<>a.amount))
 OR (b.transaction_id IS NOT NULL AND
     (w.wallet_id IS NULL OR w.wallet_id<>b.wallet_id OR p.reserve_id<>b.reserve_id
        OR c.claim_id<>b.claim_id OR c.payout_amount<>b.amount OR c.paid_at<>b.occurred_at));
