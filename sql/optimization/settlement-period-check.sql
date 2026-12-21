-- 分析从库只读核对。预期 24 个月、731 天，差异均为 0。
WITH both_sources AS (
    SELECT DATE_FORMAT(settled_on,'%Y-%m') period_key,
           SUM(premium_count) premiums,SUM(payout_count) payouts,
           SUM(premium_amount) income,SUM(payout_amount) expense
    FROM v_analytics_settlement_daily
    WHERE settled_on>='2024-01-01' AND settled_on<'2026-01-01' AND currency='CNY'
    GROUP BY period_key
    UNION ALL
    SELECT DATE_FORMAT(settled_on,'%Y-%m') period_key,
           SUM(premium_count) premiums,SUM(payout_count) payouts,
           SUM(premium_amount) income,SUM(payout_amount) expense
    FROM v_analytics_settlement_product_daily
    WHERE settled_on>='2024-01-01' AND settled_on<'2026-01-01' AND currency='CNY'
    GROUP BY period_key
), checks_by_period AS (
    SELECT period_key, COUNT(*)<>2 OR MIN(premiums)<>MAX(premiums) OR MIN(payouts)<>MAX(payouts)
           OR MIN(income)<>MAX(income) OR MIN(expense)<>MAX(expense) AS mismatch
    FROM both_sources GROUP BY period_key
)
SELECT COUNT(*) periods,SUM(mismatch) mismatches FROM checks_by_period;

WITH both_sources AS (
    SELECT DATE_FORMAT(settled_on,'%Y-%m-%d') period_key,
           SUM(premium_count) premiums,SUM(payout_count) payouts,
           SUM(premium_amount) income,SUM(payout_amount) expense
    FROM v_analytics_settlement_daily
    WHERE settled_on>='2024-01-01' AND settled_on<'2026-01-01' AND currency='CNY'
    GROUP BY period_key
    UNION ALL
    SELECT DATE_FORMAT(settled_on,'%Y-%m-%d') period_key,
           SUM(premium_count) premiums,SUM(payout_count) payouts,
           SUM(premium_amount) income,SUM(payout_amount) expense
    FROM v_analytics_settlement_product_daily
    WHERE settled_on>='2024-01-01' AND settled_on<'2026-01-01' AND currency='CNY'
    GROUP BY period_key
), checks_by_period AS (
    SELECT period_key, COUNT(*)<>2 OR MIN(premiums)<>MAX(premiums) OR MIN(payouts)<>MAX(payouts)
           OR MIN(income)<>MAX(income) OR MIN(expense)<>MAX(expense) AS mismatch
    FROM both_sources GROUP BY period_key
)
SELECT COUNT(*) periods,SUM(mismatch) mismatches FROM checks_by_period;
