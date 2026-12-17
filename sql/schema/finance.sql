-- S1-05 依赖 reserve.sql、policy.sql 及 claim.sql。
CREATE TABLE passenger_wallet (
    wallet_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    passenger_id BIGINT NOT NULL,
    currency CHAR(3) NOT NULL DEFAULT 'CNY',
    balance_amount DECIMAL(19,2) NOT NULL DEFAULT 0,
    UNIQUE KEY uk_wallet_passenger (passenger_id),
    CONSTRAINT fk_wallet_passenger FOREIGN KEY (passenger_id) REFERENCES passenger(passenger_id),
    CONSTRAINT ck_wallet_balance CHECK (balance_amount >= 0 AND currency = 'CNY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE fund_transaction (
    transaction_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    reserve_id BIGINT NOT NULL,
    wallet_id BIGINT NOT NULL,
    policy_id BIGINT NOT NULL,
    claim_id BIGINT,
    business_type VARCHAR(12) NOT NULL,
    currency CHAR(3) NOT NULL,
    amount DECIMAL(19,2) NOT NULL,
    occurred_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_fund_once (business_type, policy_id),
    UNIQUE KEY uk_fund_claim (claim_id),
    KEY idx_fund_wallet (wallet_id, occurred_at, transaction_id),
    KEY idx_fund_reserve (reserve_id, occurred_at, transaction_id),
    KEY idx_fund_period (occurred_at, transaction_id),
    CONSTRAINT fk_fund_reserve FOREIGN KEY (reserve_id) REFERENCES insurance_reserve(reserve_id),
    CONSTRAINT fk_fund_wallet FOREIGN KEY (wallet_id) REFERENCES passenger_wallet(wallet_id),
    CONSTRAINT fk_fund_policy FOREIGN KEY (policy_id) REFERENCES insurance_policy(policy_id),
    CONSTRAINT fk_fund_claim FOREIGN KEY (claim_id, policy_id) REFERENCES insurance_claim(claim_id, policy_id),
    CONSTRAINT ck_fund_amount CHECK (amount > 0 AND currency = 'CNY'),
    CONSTRAINT ck_fund_type CHECK (
        (business_type = 'PREMIUM' AND claim_id IS NULL)
        OR (business_type = 'PAYOUT' AND claim_id IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
