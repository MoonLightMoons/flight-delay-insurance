-- S1-04 依赖 flight.sql 和 policy.sql。时间均为 UTC。
CREATE TABLE insurance_claim (
    claim_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    policy_id BIGINT NOT NULL,
    event_id BIGINT NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING',
    reason_code VARCHAR(40) NOT NULL,
    payout_amount DECIMAL(19,2) NOT NULL DEFAULT 0,
    reviewer_ref VARCHAR(128),
    review_note VARCHAR(500),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    paid_at DATETIME(3),
    UNIQUE KEY uk_claim_policy (policy_id),
    UNIQUE KEY uk_claim_pair (claim_id, policy_id),
    KEY idx_claim_queue (status, updated_at, claim_id),
    CONSTRAINT fk_claim_policy FOREIGN KEY (policy_id) REFERENCES insurance_policy(policy_id),
    CONSTRAINT fk_claim_event FOREIGN KEY (event_id) REFERENCES flight_operation_log(event_id),
    CONSTRAINT ck_claim_reason CHECK (CHAR_LENGTH(TRIM(reason_code)) > 0),
    CONSTRAINT ck_claim_result CHECK (
        (status IN ('PENDING','REJECTED') AND payout_amount = 0 AND paid_at IS NULL)
        OR (status = 'APPROVED' AND payout_amount > 0 AND paid_at IS NULL)
        OR (status = 'PAID' AND payout_amount > 0 AND paid_at IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE claim_appeal (
    appeal_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    claim_id BIGINT NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reason VARCHAR(500) NOT NULL,
    evidence_ref VARCHAR(256),
    status VARCHAR(12) NOT NULL DEFAULT 'SUBMITTED',
    reviewer_ref VARCHAR(128),
    review_note VARCHAR(500),
    submitted_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    reviewed_at DATETIME(3),
    open_claim_id BIGINT GENERATED ALWAYS AS (
        CASE WHEN status IN ('SUBMITTED','REVIEWING') THEN claim_id END
    ) STORED,
    UNIQUE KEY uk_appeal_request (claim_id, request_id),
    UNIQUE KEY uk_appeal_open (open_claim_id),
    KEY idx_appeal_queue (status, submitted_at, appeal_id),
    CONSTRAINT fk_appeal_claim FOREIGN KEY (claim_id) REFERENCES insurance_claim(claim_id),
    CONSTRAINT ck_appeal_reason CHECK (CHAR_LENGTH(TRIM(reason)) > 0),
    CONSTRAINT ck_appeal_review CHECK (
        (status = 'SUBMITTED' AND reviewer_ref IS NULL AND reviewed_at IS NULL AND review_note IS NULL)
        OR (status = 'REVIEWING' AND reviewer_ref IS NOT NULL AND reviewed_at IS NULL AND review_note IS NULL)
        OR (status IN ('ACCEPTED','REJECTED') AND reviewer_ref IS NOT NULL
            AND review_note IS NOT NULL AND CHAR_LENGTH(TRIM(review_note)) > 0
            AND reviewed_at IS NOT NULL AND reviewed_at >= submitted_at))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;
