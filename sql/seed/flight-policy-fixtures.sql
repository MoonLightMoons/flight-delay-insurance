-- 投保联调种子。先创建 sql/schema/flight.sql 中的表，使用获准的联调库与独立会话。
-- 默认以 UTC 当日加 14 天作为出发日期。固定 @s102_fixture_date 可复用同一组航班 ID。
SET @s102_fixture_date = COALESCE(@s102_fixture_date, DATE_ADD(UTC_DATE(), INTERVAL 14 DAY));

CREATE TEMPORARY TABLE s102_policy_fixture (
    flight_number VARCHAR(8) NOT NULL PRIMARY KEY,
    origin_bts_id INT UNSIGNED NOT NULL,
    destination_bts_id INT UNSIGNED NOT NULL,
    departure_hhmm SMALLINT UNSIGNED NOT NULL,
    arrival_hhmm SMALLINT UNSIGNED NOT NULL,
    status VARCHAR(32) NOT NULL,
    cancellation_code CHAR(1) NULL
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

INSERT INTO s102_policy_fixture VALUES
    ('9901', 10397, 13303,  900, 1100, 'SCHEDULED', NULL),
    ('9902', 13303, 10397, 1400, 1600, 'SCHEDULED', NULL),
    ('9903', 10397, 13303, 1800, 2000, 'CANCELLED', 'A');

START TRANSACTION;

INSERT INTO carrier (bts_dot_id, bts_carrier_code, carrier_name)
SELECT 19805, 'AA', 'American Airlines Inc.'
WHERE NOT EXISTS (SELECT 1 FROM carrier WHERE bts_dot_id = 19805);

-- BTS 导入可能已建立机场记录。仅补齐缺失的名称和时区，保留已确认值和机场 ID。
INSERT INTO airport (bts_airport_id, airport_code, airport_name, time_zone) VALUES
    (10397, 'ATL', 'Hartsfield-Jackson Atlanta International', 'America/New_York'),
    (13303, 'MIA', 'Miami International', 'America/New_York') AS fixture
ON DUPLICATE KEY UPDATE
    airport_name = CASE WHEN NULLIF(TRIM(airport.airport_name), '') IS NULL
        THEN fixture.airport_name ELSE airport.airport_name END,
    time_zone = CASE WHEN NULLIF(TRIM(airport.time_zone), '') IS NULL
        THEN fixture.time_zone ELSE airport.time_zone END;

CREATE TEMPORARY TABLE s102_policy_resolved ENGINE=InnoDB AS
SELECT r.*, c.carrier_id, o.airport_id AS origin_airport_id,
    d.airport_id AS destination_airport_id,
    TIMESTAMP(@s102_fixture_date, MAKETIME(r.departure_hhmm DIV 100, MOD(r.departure_hhmm, 100), 0)) AS departure_local
FROM s102_policy_fixture r
JOIN carrier c ON c.bts_dot_id = 19805
JOIN airport o ON o.bts_airport_id = r.origin_bts_id
JOIN airport d ON d.bts_airport_id = r.destination_bts_id;

INSERT INTO flight_identity (flight_date, data_source, carrier_id, flight_number,
    origin_airport_id, destination_airport_id, scheduled_departure_local)
SELECT @s102_fixture_date, 'SIMULATED', r.carrier_id, r.flight_number,
    r.origin_airport_id, r.destination_airport_id, r.departure_local
FROM s102_policy_resolved r LEFT JOIN flight_identity i
    ON i.flight_date = @s102_fixture_date AND i.data_source = 'SIMULATED'
    AND i.carrier_id = r.carrier_id AND i.flight_number = r.flight_number
    AND i.origin_airport_id = r.origin_airport_id AND i.destination_airport_id = r.destination_airport_id
    AND i.scheduled_departure_local = r.departure_local
WHERE i.flight_id IS NULL;

CREATE TEMPORARY TABLE s102_policy_identified ENGINE=InnoDB AS
SELECT r.*, i.flight_id, i.flight_date
FROM s102_policy_resolved r JOIN flight_identity i
    ON i.flight_date = @s102_fixture_date AND i.data_source = 'SIMULATED'
    AND i.carrier_id = r.carrier_id AND i.flight_number = r.flight_number
    AND i.origin_airport_id = r.origin_airport_id AND i.destination_airport_id = r.destination_airport_id
    AND i.scheduled_departure_local = r.departure_local;

INSERT INTO flight_schedule (flight_date, flight_id, data_source, carrier_id, origin_airport_id,
    destination_airport_id, scheduled_departure_local, scheduled_departure_hhmm, scheduled_arrival_hhmm,
    status, delay_status, cancellation_code)
SELECT i.flight_date, i.flight_id, 'SIMULATED', i.carrier_id, i.origin_airport_id,
    i.destination_airport_id, i.departure_local, i.departure_hhmm, i.arrival_hhmm,
    i.status, 'UNKNOWN', i.cancellation_code
FROM s102_policy_identified i LEFT JOIN flight_schedule f
    ON f.flight_date = i.flight_date AND f.flight_id = i.flight_id
WHERE f.flight_id IS NULL;

COMMIT;

SELECT CAST(i.flight_id AS CHAR) AS flight_id, i.flight_number, i.flight_date, f.status
FROM s102_policy_identified i JOIN flight_schedule f
    ON f.flight_date = i.flight_date AND f.flight_id = i.flight_id
ORDER BY i.flight_number;

DROP TEMPORARY TABLE s102_policy_identified, s102_policy_resolved, s102_policy_fixture;
