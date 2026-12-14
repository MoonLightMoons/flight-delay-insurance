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
        MOD(s.scheduled_departure_hhmm, 100), 0)) AS scheduled_departure_local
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
SELECT r.*, i.flight_id
FROM flight_bts_resolved r JOIN flight_identity i ON i.data_source = 'BTS'
    AND (i.flight_date, i.carrier_id, i.flight_number, i.origin_airport_id,
         i.destination_airport_id, i.scheduled_departure_local) =
        (r.flight_date, r.carrier_id, r.flight_number, r.origin_airport_id,
         r.destination_airport_id, r.scheduled_departure_local);

INSERT INTO flight_schedule (flight_date, flight_id, data_source, carrier_id, origin_airport_id,
    destination_airport_id, aircraft_id, scheduled_departure_local, scheduled_departure_hhmm,
    scheduled_arrival_hhmm, actual_departure_hhmm, actual_arrival_hhmm,
    departure_delay_minutes, arrival_delay_minutes, status, delay_status, cancellation_code)
SELECT r.flight_date, r.flight_id, 'BTS', r.carrier_id, r.origin_airport_id, r.destination_airport_id,
    r.aircraft_id, r.scheduled_departure_local, r.scheduled_departure_hhmm, r.scheduled_arrival_hhmm,
    r.actual_departure_hhmm, r.actual_arrival_hhmm, r.departure_delay_minutes, r.arrival_delay_minutes,
    CASE WHEN r.is_cancelled = 1 THEN 'CANCELLED' WHEN r.is_diverted = 1 THEN 'DIVERTED'
         WHEN r.actual_arrival_hhmm IS NOT NULL OR r.arrival_delay_minutes IS NOT NULL THEN 'ARRIVED'
         WHEN r.actual_departure_hhmm IS NOT NULL THEN 'DEPARTED' ELSE 'SCHEDULED' END,
    CASE WHEN r.is_cancelled = 1 OR r.is_diverted = 1 OR r.arrival_delay_minutes IS NULL THEN 'UNKNOWN'
         WHEN r.arrival_delay_minutes >= 15 THEN 'DELAYED' ELSE 'ON_TIME' END,
    CASE WHEN r.is_cancelled = 1 THEN r.cancellation_code END
FROM flight_bts_identified r LEFT JOIN flight_schedule f
    ON f.flight_date = r.flight_date AND f.flight_id = r.flight_id
WHERE f.flight_id IS NULL;

INSERT INTO flight_delay_cause (flight_id, carrier_delay_minutes, weather_delay_minutes, nas_delay_minutes,
    security_delay_minutes, late_aircraft_delay_minutes)
SELECT r.flight_id, r.carrier_delay_minutes, r.weather_delay_minutes, r.nas_delay_minutes,
    r.security_delay_minutes, r.late_aircraft_delay_minutes
FROM flight_bts_identified r LEFT JOIN flight_delay_cause d ON d.flight_id = r.flight_id
WHERE d.flight_id IS NULL AND COALESCE(r.carrier_delay_minutes, r.weather_delay_minutes,
    r.nas_delay_minutes, r.security_delay_minutes, r.late_aircraft_delay_minutes) IS NOT NULL;

SELECT COUNT(*) AS identified, COUNT(f.flight_id) AS facts, COALESCE(SUM(
    f.flight_id IS NOT NULL AND (f.data_source <> 'BTS' OR f.carrier_id <> r.carrier_id
        OR f.origin_airport_id <> r.origin_airport_id OR f.destination_airport_id <> r.destination_airport_id
        OR f.scheduled_departure_local <> r.scheduled_departure_local)), 0) AS inconsistent_facts
FROM flight_bts_identified r LEFT JOIN flight_schedule f
    ON f.flight_date = r.flight_date AND f.flight_id = r.flight_id;

DROP TEMPORARY TABLE flight_bts_identified, flight_bts_resolved;
