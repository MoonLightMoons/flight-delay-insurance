-- 独立预演用最小资金接口。共享环境由 S1-05 提供。
CREATE TABLE insurance_reserve (
    reserve_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    currency CHAR(3) NOT NULL, balance_amount DECIMAL(19,2) NOT NULL CHECK(balance_amount>=0)
) ENGINE=InnoDB;
INSERT INTO insurance_reserve VALUES(1,'CNY',100000.00);
