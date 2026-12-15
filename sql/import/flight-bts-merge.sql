-- 前置条件：本会话已核对 flight_bts_stage 的单月行数与清洗报告。
-- 单批导入使用一个会话。此脚本返回核对指标，调用方核对后 COMMIT 或 ROLLBACK。
START TRANSACTION;

INSERT INTO carrier (bts_dot_id, bts_carrier_code)
SELECT s.bts_dot_id, MIN(s.reporting_carrier_code)
FROM flight_bts_stage s LEFT JOIN carrier c ON c.bts_dot_id = s.bts_dot_id
WHERE c.carrier_id IS NULL GROUP BY s.bts_dot_id;

INSERT INTO airport (bts_airport_id, airport_code)
SELECT s.bts_origin_id, MIN(s.origin_code)
FROM flight_bts_stage s LEFT JOIN airport a ON a.bts_airport_id = s.bts_origin_id
WHERE a.airport_id IS NULL GROUP BY s.bts_origin_id;

INSERT INTO airport (bts_airport_id, airport_code)
SELECT s.bts_destination_id, MIN(s.destination_code)
FROM flight_bts_stage s LEFT JOIN airport a ON a.bts_airport_id = s.bts_destination_id
WHERE a.airport_id IS NULL GROUP BY s.bts_destination_id;

INSERT INTO aircraft (tail_number)
SELECT DISTINCT s.tail_number
FROM flight_bts_stage s LEFT JOIN aircraft a ON a.tail_number = s.tail_number
WHERE s.tail_number IS NOT NULL AND a.aircraft_id IS NULL;

-- DATETIME 由出发地当地日期与时钟组成，24:00 进到次日，事实路由仍用源日期。
CREATE TEMPORARY TABLE flight_bts_resolved ENGINE=InnoDB AS
SELECT s.*, c.carrier_id, o.airport_id AS origin_airport_id,
    d.airport_id AS destination_airport_id, a.aircraft_id,
    TIMESTAMP(s.flight_date, MAKETIME(s.scheduled_departure_hhmm DIV 100,
        MOD(s.scheduled_departure_hhmm, 100), 0)) AS scheduled_departure_local,
    CASE WHEN s.is_cancelled = 1 THEN 'CANCELLED' WHEN s.is_diverted = 1 THEN 'DIVERTED'
         WHEN s.actual_arrival_hhmm IS NOT NULL OR s.arrival_delay_minutes IS NOT NULL THEN 'ARRIVED'
         WHEN s.actual_departure_hhmm IS NOT NULL THEN 'DEPARTED' ELSE 'SCHEDULED' END AS source_status,
    CASE WHEN s.is_cancelled = 1 OR s.is_diverted = 1 OR s.arrival_delay_minutes IS NULL THEN 'UNKNOWN'
         WHEN s.arrival_delay_minutes >= 15 THEN 'DELAYED' ELSE 'ON_TIME' END AS source_delay_status,
    CASE WHEN s.is_cancelled = 1 THEN s.cancellation_code END AS source_cancellation_code
FROM flight_bts_stage s
JOIN carrier c ON c.bts_dot_id = s.bts_dot_id
JOIN airport o ON o.bts_airport_id = s.bts_origin_id
JOIN airport d ON d.bts_airport_id = s.bts_destination_id
LEFT JOIN aircraft a ON a.tail_number = s.tail_number;

INSERT INTO flight_identity (flight_date, data_source, carrier_id, flight_number,
    origin_airport_id, destination_airport_id, scheduled_departure_local)
SELECT r.flight_date, 'BTS', r.carrier_id, r.flight_number,
    r.origin_airport_id, r.destination_airport_id, r.scheduled_departure_local
FROM flight_bts_resolved r LEFT JOIN flight_identity i ON i.data_source = 'BTS'
    AND (i.flight_date, i.carrier_id, i.flight_number, i.origin_airport_id,
         i.destination_airport_id, i.scheduled_departure_local) =
        (r.flight_date, r.carrier_id, r.flight_number, r.origin_airport_id,
         r.destination_airport_id, r.scheduled_departure_local)
WHERE i.flight_id IS NULL;

CREATE TEMPORARY TABLE flight_bts_identified ENGINE=InnoDB AS
SELECT r.*, i.flight_id, f.flight_id IS NULL AS new_fact
FROM flight_bts_resolved r JOIN flight_identity i ON i.data_source = 'BTS'
    AND (i.flight_date, i.carrier_id, i.flight_number, i.origin_airport_id,
         i.destination_airport_id, i.scheduled_departure_local) =
        (r.flight_date, r.carrier_id, r.flight_number, r.origin_airport_id,
         r.destination_airport_id, r.scheduled_departure_local)
LEFT JOIN flight_schedule f ON f.flight_date = r.flight_date AND f.flight_id = i.flight_id;

INSERT INTO flight_schedule (flight_date, flight_id, data_source, carrier_id, origin_airport_id,
    destination_airport_id, aircraft_id, scheduled_departure_local, scheduled_departure_hhmm,
    scheduled_arrival_hhmm, actual_departure_hhmm, actual_arrival_hhmm,
    departure_delay_minutes, arrival_delay_minutes, status, delay_status, cancellation_code)
SELECT r.flight_date, r.flight_id, 'BTS', r.carrier_id, r.origin_airport_id, r.destination_airport_id,
    r.aircraft_id, r.scheduled_departure_local, r.scheduled_departure_hhmm, r.scheduled_arrival_hhmm,
    r.actual_departure_hhmm, r.actual_arrival_hhmm, r.departure_delay_minutes, r.arrival_delay_minutes,
    r.source_status, r.source_delay_status, r.source_cancellation_code
FROM flight_bts_identified r
WHERE r.new_fact;

INSERT INTO flight_delay_cause (flight_id, carrier_delay_minutes, weather_delay_minutes, nas_delay_minutes,
    security_delay_minutes, late_aircraft_delay_minutes)
SELECT r.flight_id, r.carrier_delay_minutes, r.weather_delay_minutes, r.nas_delay_minutes,
    r.security_delay_minutes, r.late_aircraft_delay_minutes
FROM flight_bts_identified r
WHERE r.new_fact AND COALESCE(r.carrier_delay_minutes, r.weather_delay_minutes,
    r.nas_delay_minutes, r.security_delay_minutes, r.late_aircraft_delay_minutes) IS NOT NULL;

-- 对已有记录只报告差异。空值和零值分开比较，已运控的记录单独计数。
WITH comparison AS (
    SELECT f.flight_id, f.version,
        f.data_source <> 'BTS' OR f.carrier_id <> r.carrier_id
            OR f.origin_airport_id <> r.origin_airport_id OR f.destination_airport_id <> r.destination_airport_id
            OR f.scheduled_departure_local <> r.scheduled_departure_local AS identity_diff,
        NOT (f.actual_departure_hhmm <=> r.actual_departure_hhmm)
            OR NOT (f.actual_arrival_hhmm <=> r.actual_arrival_hhmm) AS times_diff,
        NOT (f.departure_delay_minutes <=> r.departure_delay_minutes)
            OR NOT (f.arrival_delay_minutes <=> r.arrival_delay_minutes) AS delays_diff,
        f.status <> r.source_status OR f.delay_status <> r.source_delay_status
            OR NOT (f.cancellation_code <=> r.source_cancellation_code) AS status_diff,
        NOT (d.carrier_delay_minutes <=> r.carrier_delay_minutes)
            OR NOT (d.weather_delay_minutes <=> r.weather_delay_minutes)
            OR NOT (d.nas_delay_minutes <=> r.nas_delay_minutes)
            OR NOT (d.security_delay_minutes <=> r.security_delay_minutes)
            OR NOT (d.late_aircraft_delay_minutes <=> r.late_aircraft_delay_minutes) AS causes_diff
    FROM flight_bts_identified r LEFT JOIN flight_schedule f
        ON f.flight_date = r.flight_date AND f.flight_id = r.flight_id
    LEFT JOIN flight_delay_cause d ON d.flight_id = f.flight_id
)
SELECT COUNT(*) AS identified, COUNT(flight_id) AS facts,
    COALESCE(SUM(identity_diff), 0) AS inconsistent_facts,
    COALESCE(SUM(flight_id IS NOT NULL AND times_diff), 0) AS changed_actual_times,
    COALESCE(SUM(flight_id IS NOT NULL AND delays_diff), 0) AS changed_delay_minutes,
    COALESCE(SUM(flight_id IS NOT NULL AND status_diff), 0) AS changed_status,
    COALESCE(SUM(flight_id IS NOT NULL AND causes_diff), 0) AS changed_delay_causes,
    COALESCE(SUM(version = 0 AND (times_diff OR delays_diff OR status_diff OR causes_diff)), 0) AS source_drift_unedited,
    COALESCE(SUM(version > 0 AND (times_diff OR delays_diff OR status_diff OR causes_diff)), 0) AS source_drift_operated
FROM comparison;

DROP TEMPORARY TABLE flight_bts_identified, flight_bts_resolved;
