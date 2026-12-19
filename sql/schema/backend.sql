-- 依赖 flight / reserve / policy / claim / finance。仅在已选定的库执行一次。
CREATE TABLE app_user (
    user_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(64) NOT NULL UNIQUE,
    password_hash CHAR(97) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    role_code VARCHAR(16) NOT NULL,
    passenger_id BIGINT UNIQUE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    FOREIGN KEY (passenger_id) REFERENCES passenger(passenger_id),
    CHECK (role_code IN ('PASSENGER','OPERATIONS','INSURER')),
    CHECK ((role_code='PASSENGER')=(passenger_id IS NOT NULL)),
    CHECK (CHAR_LENGTH(TRIM(username)) > 0)
) ENGINE=InnoDB CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE app_session (
    token_hash BINARY(32) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    FOREIGN KEY (user_id) REFERENCES app_user(user_id),
    INDEX idx_expiry (expires_at)
) ENGINE=InnoDB;

CREATE TABLE flight_plan_utc (
    flight_id BIGINT PRIMARY KEY,
    departure_at DATETIME(3) NOT NULL,
    arrival_at DATETIME(3) NOT NULL,
    created_by BIGINT NOT NULL,
    FOREIGN KEY (flight_id) REFERENCES flight_identity(flight_id),
    FOREIGN KEY (created_by) REFERENCES app_user(user_id),
    CHECK (departure_at < arrival_at)
) ENGINE=InnoDB;

CREATE TABLE claim_dispatch (
    event_id BIGINT PRIMARY KEY,
    after_policy_id BIGINT NOT NULL DEFAULT 0,
    completed BOOLEAN NOT NULL DEFAULT FALSE,
    next_attempt DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    FOREIGN KEY (event_id) REFERENCES flight_operation_log(event_id),
    KEY idx_dispatch_pending (completed,next_attempt,event_id)
) ENGINE=InnoDB;

-- 日终核对采用独立盘点快照，缺任一端时返回净变动。
CREATE TABLE account_checkpoint (
    checkpoint_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    wallet_id BIGINT,
    reserve_id BIGINT,
    as_of DATETIME(3) NOT NULL,
    balance_amount DECIMAL(19,2) NOT NULL,
    FOREIGN KEY (wallet_id) REFERENCES passenger_wallet(wallet_id),
    FOREIGN KEY (reserve_id) REFERENCES insurance_reserve(reserve_id),
    UNIQUE KEY uk_wallet_asof (wallet_id,as_of),
    UNIQUE KEY uk_reserve_asof (reserve_id,as_of),
    CHECK ((wallet_id IS NULL) <> (reserve_id IS NULL)),
    CHECK (balance_amount>=0)
) ENGINE=InnoDB;
