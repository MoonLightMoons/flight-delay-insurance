-- S1-03，在已选定的库执行，依赖 flight_identity 和 insurance_reserve，按表分段可由 S1-05 编排。
-- 通用业务时间为 UTC。保单引用未分区的航班标识表。
CREATE TABLE passenger (
    passenger_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_ref VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    display_name VARCHAR(60) NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_passenger_account (account_ref),
    CONSTRAINT ck_passenger_status CHECK (status IN ('ACTIVE','INACTIVE')),
    CONSTRAINT ck_passenger_name CHECK (CHAR_LENGTH(TRIM(display_name)) > 0 AND CHAR_LENGTH(TRIM(account_ref)) > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE insurance_product (
    product_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    reserve_id BIGINT NOT NULL,
    product_code VARCHAR(20) NOT NULL,
    product_name VARCHAR(40) NOT NULL,
    terms_version VARCHAR(20) NOT NULL,
    premium_amount DECIMAL(19,2) NOT NULL,
    currency CHAR(3) NOT NULL DEFAULT 'CNY',
    cutoff_minutes INT NOT NULL,
    delay_threshold_minutes INT NOT NULL,
    payout_amount DECIMAL(19,2) NOT NULL,
    cancellation_amount DECIMAL(19,2) NOT NULL,
    coverage_hours INT NOT NULL DEFAULT 48,
    exclusion_text VARCHAR(300) NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'DRAFT',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_product_terms (product_code,terms_version),
    CONSTRAINT fk_product_reserve FOREIGN KEY (reserve_id) REFERENCES insurance_reserve(reserve_id),
    CONSTRAINT ck_product_status CHECK (status IN ('DRAFT','ACTIVE','INACTIVE')),
    CONSTRAINT ck_product_money CHECK (premium_amount > 0 AND payout_amount > 0 AND cancellation_amount >= 0 AND currency='CNY'),
    CONSTRAINT ck_product_window CHECK (cutoff_minutes BETWEEN 1 AND 10080 AND delay_threshold_minutes BETWEEN 1 AND 1440
        AND coverage_hours BETWEEN 1 AND 336 AND CHAR_LENGTH(TRIM(exclusion_text))>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE insurance_policy (
    policy_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    passenger_id BIGINT NOT NULL,
    flight_id BIGINT NOT NULL,
    product_id BIGINT NOT NULL,
    reserve_id BIGINT NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    premium_amount DECIMAL(19,2) NOT NULL,
    currency CHAR(3) NOT NULL,
    terms_snapshot JSON NOT NULL,
    created_at DATETIME(3) NOT NULL,
    effective_at DATETIME(3) NULL,
    expires_at DATETIME(3) NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING',
    UNIQUE KEY uk_policy_trip (passenger_id,flight_id),
    UNIQUE KEY uk_policy_request (passenger_id,request_id),
    KEY idx_policy_created (created_at,policy_id),
    KEY idx_policy_status_created (status,created_at,policy_id),
    KEY idx_policy_history (passenger_id,created_at DESC,policy_id DESC,flight_id,product_id,status,premium_amount),
    CONSTRAINT fk_policy_passenger FOREIGN KEY (passenger_id) REFERENCES passenger(passenger_id),
    CONSTRAINT fk_policy_flight FOREIGN KEY (flight_id) REFERENCES flight_identity(flight_id),
    CONSTRAINT fk_policy_product FOREIGN KEY (product_id) REFERENCES insurance_product(product_id),
    CONSTRAINT fk_policy_reserve FOREIGN KEY (reserve_id) REFERENCES insurance_reserve(reserve_id),
    CONSTRAINT ck_policy_money CHECK (premium_amount>0 AND currency='CNY'),
    CONSTRAINT ck_policy_dates CHECK (expires_at>created_at AND
        ((status='PENDING' AND effective_at IS NULL) OR
        (status IN ('ACTIVE','EXPIRED','CANCELLED') AND effective_at IS NOT NULL
          AND effective_at>=created_at AND effective_at<expires_at))),
    CONSTRAINT ck_policy_snapshot CHECK (JSON_TYPE(terms_snapshot)='OBJECT' AND
       JSON_CONTAINS_PATH(terms_snapshot,'all','$.productId','$.reserveId','$.termsVersion','$.premiumAmount',
       '$.currency','$.delayThresholdMinutes','$.payoutAmount','$.cancellationAmount','$.exclusionText',
       '$.cutoffMinutes','$.coverageHours','$.metric','$.scheduledDepartureUtc')=1 AND
       (terms_snapshot->>'$.premiumAmount')=CAST(premium_amount AS CHAR) AND
       (terms_snapshot->>'$.currency')=currency AND (terms_snapshot->>'$.productId')=CAST(product_id AS CHAR)
       AND (terms_snapshot->>'$.reserveId')=CAST(reserve_id AS CHAR))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

DELIMITER $$
CREATE TRIGGER bu_policy_guard BEFORE UPDATE ON insurance_policy FOR EACH ROW
BEGIN
    IF NOT (OLD.terms_snapshot <=> NEW.terms_snapshot) OR OLD.policy_id<>NEW.policy_id
      OR OLD.passenger_id<>NEW.passenger_id OR OLD.flight_id<>NEW.flight_id
      OR OLD.product_id<>NEW.product_id OR OLD.reserve_id<>NEW.reserve_id
      OR OLD.premium_amount<>NEW.premium_amount OR OLD.currency<>NEW.currency
      OR OLD.request_id<>NEW.request_id OR OLD.request_hash<>NEW.request_hash
      OR OLD.created_at<>NEW.created_at OR OLD.expires_at<>NEW.expires_at
      OR (OLD.status<>'PENDING' AND NOT (OLD.effective_at <=> NEW.effective_at)) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='已签发要素不可修改';
    END IF;
    IF NEW.status<>OLD.status AND NOT ((OLD.status='PENDING' AND NEW.status='ACTIVE')
        OR (OLD.status='ACTIVE' AND NEW.status IN ('EXPIRED','CANCELLED'))) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='保单状态流转非法';
    END IF;
END$$
DELIMITER ;
