-- S1-05 先建准备金，再执行 policy.sql、claim.sql、finance.sql。
CREATE TABLE insurance_reserve (
    reserve_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    currency CHAR(3) NOT NULL DEFAULT 'CNY',
    balance_amount DECIMAL(19,2) NOT NULL DEFAULT 0,
    CONSTRAINT ck_reserve_balance CHECK (balance_amount >= 0 AND currency = 'CNY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
