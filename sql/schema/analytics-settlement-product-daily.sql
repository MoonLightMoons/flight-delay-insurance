-- 按 UTC 入账日和产品 ID 维护。仅在首次部署时执行，先回填核对，再启用读路径。
CREATE TABLE analytics_settlement_product_daily (
    settled_on DATE NOT NULL,
    product_id BIGINT NOT NULL,
    currency CHAR(3) NOT NULL,
    premium_count BIGINT NOT NULL,
    premium_amount DECIMAL(30,2) NOT NULL,
    payout_count BIGINT NOT NULL,
    payout_amount DECIMAL(30,2) NOT NULL,
    PRIMARY KEY (settled_on,product_id,currency),
    CHECK (premium_count>=0 AND premium_amount>=0 AND payout_count>=0 AND payout_amount>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

-- 流水只追加。使用与该笔流水相同的事务，迟到流水归属其实际发生日。
CREATE TRIGGER ai_fund_product_daily AFTER INSERT ON fund_transaction FOR EACH ROW
INSERT INTO analytics_settlement_product_daily
    (settled_on,product_id,currency,premium_count,premium_amount,payout_count,payout_amount)
VALUES (DATE(NEW.occurred_at),(SELECT product_id FROM insurance_policy WHERE policy_id=NEW.policy_id),
        NEW.currency,NEW.business_type='PREMIUM',IF(NEW.business_type='PREMIUM',NEW.amount,0),
        NEW.business_type='PAYOUT',IF(NEW.business_type='PAYOUT',NEW.amount,0)) AS delta
ON DUPLICATE KEY UPDATE
    premium_count=analytics_settlement_product_daily.premium_count+delta.premium_count,
    premium_amount=analytics_settlement_product_daily.premium_amount+delta.premium_amount,
    payout_count=analytics_settlement_product_daily.payout_count+delta.payout_count,
    payout_amount=analytics_settlement_product_daily.payout_amount+delta.payout_amount;

CREATE SQL SECURITY DEFINER VIEW v_analytics_settlement_product_daily AS
SELECT d.settled_on,d.currency,i.product_code,d.premium_count,d.premium_amount,d.payout_count,d.payout_amount
FROM analytics_settlement_product_daily d JOIN insurance_product i ON i.product_id=d.product_id;
