-- 由 S1-05 在全新隔离库内执行。航班数据使用 S1-02 的 sql/seed/flight-policy-fixtures.sql。
-- 演示钱包的表注释供启动器核验，正式资金表不应带此标志。
CREATE TABLE passenger_wallet (
    wallet_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    passenger_id BIGINT NOT NULL UNIQUE, currency CHAR(3) NOT NULL,
    balance_amount DECIMAL(19,2) NOT NULL CHECK(balance_amount>=0),
    FOREIGN KEY (passenger_id) REFERENCES passenger(passenger_id)
) ENGINE=InnoDB COMMENT='S1-03_ISOLATED';
CREATE TABLE fund_transaction (
    transaction_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    reserve_id BIGINT NOT NULL, wallet_id BIGINT NOT NULL, policy_id BIGINT NOT NULL,
    claim_id BIGINT NULL, business_type VARCHAR(12) NOT NULL, currency CHAR(3) NOT NULL,
    amount DECIMAL(19,2) NOT NULL CHECK(amount>0), occurred_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_fund_once (business_type,policy_id),
    FOREIGN KEY (wallet_id) REFERENCES passenger_wallet(wallet_id),
    FOREIGN KEY (reserve_id) REFERENCES insurance_reserve(reserve_id),
    FOREIGN KEY (policy_id) REFERENCES insurance_policy(policy_id),
    CHECK (business_type='PREMIUM' AND claim_id IS NULL)
) ENGINE=InnoDB;
INSERT INTO passenger(account_ref,display_name) VALUES('demo-01','陈晓'),('demo-02','林晨');
INSERT INTO passenger_wallet(passenger_id,currency,balance_amount) VALUES(1,'CNY',500.00),(2,'CNY',0.00);
SET @excluded='改降或到达数据缺失转人工核验；旅客主动退票不赔。';
INSERT INTO insurance_product(reserve_id,product_code,product_name,terms_version,premium_amount,
    cutoff_minutes,delay_threshold_minutes,payout_amount,cancellation_amount,exclusion_text,status)
VALUES
(1,'BASIC','轻享版','1.0',10,120,180,100,100,@excluded,'ACTIVE'),
(1,'STD','标准版','1.0',20,120,120,200,200,@excluded,'ACTIVE'),
(1,'PLUS','优享版','1.0',35,120,60,300,300,@excluded,'ACTIVE'),
(1,'STD','标准版','0.9',18,120,150,180,180,@excluded,'INACTIVE');
