-- S1-03 共享库小样本复核。只读，依次核对表标记、触发器数、各表行数、逐单保费和账户余额。
SELECT TABLE_NAME,TABLE_COMMENT FROM information_schema.tables
 WHERE table_schema=DATABASE() AND LEFT(table_name,10)='s103_test_' ORDER BY TABLE_NAME;

SELECT COUNT(*) AS trigger_count FROM information_schema.triggers
 WHERE trigger_schema=DATABASE() AND LEFT(event_object_table,10)='s103_test_';

SELECT (SELECT COUNT(*) FROM s103_test_passenger) AS passengers,
       (SELECT COUNT(*) FROM s103_test_insurance_product) AS products,
       (SELECT COUNT(*) FROM s103_test_insurance_policy) AS policies,
       (SELECT COUNT(*) FROM s103_test_insurance_reserve) AS reserves,
       (SELECT COUNT(*) FROM s103_test_passenger_wallet) AS wallets,
       (SELECT COUNT(*) FROM s103_test_fund_transaction) AS fund_entries;

SELECT p.policy_id, p.flight_id, p.passenger_id, p.status,
       p.terms_snapshot->>'$.termsVersion' AS terms_version, p.premium_amount, p.currency,
       COUNT(f.transaction_id) AS premium_entries, SUM(f.amount) AS premium_paid, MAX(f.currency) AS fund_currency,
       p.terms_snapshot->>'$.delayThresholdMinutes' AS threshold_minutes,
       p.terms_snapshot->>'$.payoutAmount' AS trial_amount
  FROM s103_test_insurance_policy p
  LEFT JOIN s103_test_fund_transaction f
    ON f.policy_id=p.policy_id AND f.reserve_id=p.reserve_id AND f.business_type='PREMIUM'
   AND CAST(f.currency AS BINARY)=CAST(p.currency AS BINARY)
 WHERE p.passenger_id=1
 GROUP BY p.policy_id ORDER BY p.policy_id;

SELECT (SELECT COUNT(*) FROM s103_test_insurance_policy) AS policies,
       (SELECT COUNT(*) FROM s103_test_fund_transaction) AS fund_entries,
       (SELECT COUNT(*) FROM s103_test_insurance_policy WHERE status='PENDING') AS pending,
       (SELECT balance_amount FROM s103_test_passenger_wallet WHERE passenger_id=1) AS wallet_1,
       (SELECT balance_amount FROM s103_test_passenger_wallet WHERE passenger_id=2) AS wallet_2,
       (SELECT balance_amount FROM s103_test_insurance_reserve WHERE reserve_id=1) AS reserve_balance;
