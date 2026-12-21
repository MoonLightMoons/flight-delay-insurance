-- S1-02 航班运控。先由客户端选定团队指定的隔离测试库。
-- MySQL 8.0.16+，基础资料与标识表使用外键，按月分区的事实表由事务导入保证关联一致。

CREATE TABLE carrier (
    carrier_id BIGINT NOT NULL AUTO_INCREMENT,
    bts_dot_id INT UNSIGNED NULL,
    bts_carrier_code VARCHAR(12) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    carrier_name VARCHAR(200) NULL,
    PRIMARY KEY (carrier_id),
    UNIQUE KEY uk_carrier_bts_dot (bts_dot_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE airport (
    airport_id BIGINT NOT NULL AUTO_INCREMENT,
    bts_airport_id INT UNSIGNED NULL,
    airport_code VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    airport_name VARCHAR(200) NULL,
    time_zone VARCHAR(64) NULL COMMENT '确认过的 IANA 时区',
    PRIMARY KEY (airport_id),
    UNIQUE KEY uk_airport_bts_id (bts_airport_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE aircraft (
    aircraft_id BIGINT NOT NULL AUTO_INCREMENT,
    tail_number VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    aircraft_type VARCHAR(64) NULL,
    PRIMARY KEY (aircraft_id),
    UNIQUE KEY uk_aircraft_tail_number (tail_number)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE flight_identity (
    flight_id BIGINT NOT NULL AUTO_INCREMENT,
    flight_date DATE NOT NULL COMMENT '出发机场当地计划日期，也是事实表路由键',
    data_source VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    carrier_id BIGINT NOT NULL,
    flight_number VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    origin_airport_id BIGINT NOT NULL,
    destination_airport_id BIGINT NOT NULL,
    scheduled_departure_local DATETIME(3) NOT NULL,
    PRIMARY KEY (flight_id),
    KEY idx_flight_number_date (flight_number,flight_date,flight_id),
    UNIQUE KEY uk_flight_identity_natural (data_source, flight_date, carrier_id, flight_number,
        origin_airport_id, destination_airport_id, scheduled_departure_local),
    CONSTRAINT fk_flight_identity_carrier FOREIGN KEY (carrier_id) REFERENCES carrier (carrier_id),
    CONSTRAINT fk_flight_identity_origin FOREIGN KEY (origin_airport_id) REFERENCES airport (airport_id),
    CONSTRAINT fk_flight_identity_destination FOREIGN KEY (destination_airport_id) REFERENCES airport (airport_id),
    CONSTRAINT ck_flight_identity_source CHECK (data_source IN ('BTS', 'SIMULATED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE flight_schedule (
    flight_date DATE NOT NULL,
    flight_id BIGINT NOT NULL,
    data_source VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    carrier_id BIGINT NOT NULL,
    origin_airport_id BIGINT NOT NULL,
    destination_airport_id BIGINT NOT NULL,
    aircraft_id BIGINT NULL,
    scheduled_departure_local DATETIME(3) NOT NULL,
    scheduled_departure_hhmm SMALLINT UNSIGNED NOT NULL,
    scheduled_arrival_hhmm SMALLINT UNSIGNED NOT NULL,
    actual_departure_hhmm SMALLINT UNSIGNED NULL,
    actual_arrival_hhmm SMALLINT UNSIGNED NULL,
    actual_departure_at_utc DATETIME(3) NULL,
    actual_arrival_at_utc DATETIME(3) NULL,
    departure_delay_minutes INT NULL,
    arrival_delay_minutes INT NULL,
    status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    delay_status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    cancellation_code CHAR(1) CHARACTER SET ascii COLLATE ascii_bin NULL,
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (flight_date, flight_id),
    KEY idx_flight_schedule_carrier_date (carrier_id, flight_date, flight_id),
    KEY idx_flight_schedule_route_date (origin_airport_id, destination_airport_id, flight_date),
    CONSTRAINT ck_flight_schedule_source CHECK (data_source IN ('BTS', 'SIMULATED')),
    CONSTRAINT ck_flight_schedule_departure CHECK (scheduled_departure_hhmm = 2400 OR
        (scheduled_departure_hhmm < 2400 AND MOD(scheduled_departure_hhmm, 100) < 60)),
    CONSTRAINT ck_flight_schedule_arrival CHECK (scheduled_arrival_hhmm = 2400 OR
        (scheduled_arrival_hhmm < 2400 AND MOD(scheduled_arrival_hhmm, 100) < 60)),
    CONSTRAINT ck_flight_schedule_actual_departure CHECK (actual_departure_hhmm = 2400 OR
        (actual_departure_hhmm < 2400 AND MOD(actual_departure_hhmm, 100) < 60)),
    CONSTRAINT ck_flight_schedule_actual_arrival CHECK (actual_arrival_hhmm = 2400 OR
        (actual_arrival_hhmm < 2400 AND MOD(actual_arrival_hhmm, 100) < 60)),
    CONSTRAINT ck_flight_schedule_status CHECK (status IN ('SCHEDULED', 'DEPARTED', 'ARRIVED', 'CANCELLED', 'DIVERTED')),
    CONSTRAINT ck_flight_schedule_delay_status CHECK (
        (status = 'ARRIVED' AND arrival_delay_minutes IS NOT NULL AND
            ((arrival_delay_minutes < 15 AND delay_status = 'ON_TIME') OR
             (arrival_delay_minutes >= 15 AND delay_status = 'DELAYED')))
        OR ((status <> 'ARRIVED' OR arrival_delay_minutes IS NULL) AND delay_status = 'UNKNOWN')),
    CONSTRAINT ck_flight_schedule_cancel CHECK (
        cancellation_code IS NULL OR (status = 'CANCELLED' AND cancellation_code IN ('A', 'B', 'C', 'D'))),
    CONSTRAINT ck_flight_schedule_version CHECK (version >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
PARTITION BY RANGE COLUMNS (flight_date) (
    PARTITION p_before_2024 VALUES LESS THAN ('2024-01-01'),
    PARTITION p202401 VALUES LESS THAN ('2024-02-01'),
    PARTITION p202402 VALUES LESS THAN ('2024-03-01'),
    PARTITION p202403 VALUES LESS THAN ('2024-04-01'),
    PARTITION p202404 VALUES LESS THAN ('2024-05-01'),
    PARTITION p202405 VALUES LESS THAN ('2024-06-01'),
    PARTITION p202406 VALUES LESS THAN ('2024-07-01'),
    PARTITION p202407 VALUES LESS THAN ('2024-08-01'),
    PARTITION p202408 VALUES LESS THAN ('2024-09-01'),
    PARTITION p202409 VALUES LESS THAN ('2024-10-01'),
    PARTITION p202410 VALUES LESS THAN ('2024-11-01'),
    PARTITION p202411 VALUES LESS THAN ('2024-12-01'),
    PARTITION p202412 VALUES LESS THAN ('2025-01-01'),
    PARTITION p202501 VALUES LESS THAN ('2025-02-01'),
    PARTITION p202502 VALUES LESS THAN ('2025-03-01'),
    PARTITION p202503 VALUES LESS THAN ('2025-04-01'),
    PARTITION p202504 VALUES LESS THAN ('2025-05-01'),
    PARTITION p202505 VALUES LESS THAN ('2025-06-01'),
    PARTITION p202506 VALUES LESS THAN ('2025-07-01'),
    PARTITION p202507 VALUES LESS THAN ('2025-08-01'),
    PARTITION p202508 VALUES LESS THAN ('2025-09-01'),
    PARTITION p202509 VALUES LESS THAN ('2025-10-01'),
    PARTITION p202510 VALUES LESS THAN ('2025-11-01'),
    PARTITION p202511 VALUES LESS THAN ('2025-12-01'),
    PARTITION p202512 VALUES LESS THAN ('2026-01-01'),
    PARTITION p_future VALUES LESS THAN (MAXVALUE)
);

CREATE TABLE flight_delay_cause (
    flight_id BIGINT NOT NULL,
    carrier_delay_minutes INT NULL,
    weather_delay_minutes INT NULL,
    nas_delay_minutes INT NULL,
    security_delay_minutes INT NULL,
    late_aircraft_delay_minutes INT NULL,
    PRIMARY KEY (flight_id),
    CONSTRAINT fk_flight_delay_cause_identity FOREIGN KEY (flight_id) REFERENCES flight_identity (flight_id),
    CONSTRAINT ck_flight_delay_cause_minutes CHECK (
        carrier_delay_minutes >= 0 AND weather_delay_minutes >= 0 AND nas_delay_minutes >= 0
        AND security_delay_minutes >= 0 AND late_aircraft_delay_minutes >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE flight_operation_log (
    event_id BIGINT NOT NULL AUTO_INCREMENT,
    flight_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    operator_ref VARCHAR(128) NOT NULL COMMENT '公共用户模型确认前使用调用端操作者标识',
    previous_status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    change_detail JSON NOT NULL,
    occurred_at DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (event_id),
    UNIQUE KEY uk_flight_operation_version (flight_id, version),
    CONSTRAINT fk_flight_operation_identity FOREIGN KEY (flight_id) REFERENCES flight_identity (flight_id),
    CONSTRAINT ck_flight_operation_version CHECK (version > 0),
    CONSTRAINT ck_flight_operation_status CHECK (
        previous_status IN ('SCHEDULED', 'DEPARTED', 'ARRIVED', 'CANCELLED', 'DIVERTED') AND
        status IN ('SCHEDULED', 'DEPARTED', 'ARRIVED', 'CANCELLED', 'DIVERTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
