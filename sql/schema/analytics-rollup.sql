-- MySQL 8.4，BTS 静态历史汇总。按月刷新见 scripts/backend/RefreshRollup.java。
-- C 航司日，D 航线日，M 航线月。无关维度为 0。
CREATE TABLE IF NOT EXISTS analytics_rollup (
    grain CHAR(1) CHARACTER SET ascii NOT NULL,
    flight_date DATE NOT NULL,
    carrier_id SMALLINT UNSIGNED NOT NULL,
    origin_airport_id INT UNSIGNED NOT NULL,
    destination_airport_id INT UNSIGNED NOT NULL,
    total INT UNSIGNED NOT NULL,
    eligible INT UNSIGNED NOT NULL,
    delay_count INT UNSIGNED NOT NULL,
    cancelled INT UNSIGNED NOT NULL,
    diverted INT UNSIGNED NOT NULL,
    positive_minutes BIGINT UNSIGNED NOT NULL,
    delayed_minutes BIGINT UNSIGNED NOT NULL,
    weather_known INT UNSIGNED NOT NULL,
    weather_events INT UNSIGNED NOT NULL,
    severe INT UNSIGNED NOT NULL,
    cause_known INT UNSIGNED NOT NULL,
    carrier_minutes BIGINT UNSIGNED NOT NULL,
    weather_minutes BIGINT UNSIGNED NOT NULL,
    nas_minutes BIGINT UNSIGNED NOT NULL,
    security_minutes BIGINT UNSIGNED NOT NULL,
    late_minutes BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY(grain,flight_date,carrier_id,origin_airport_id,destination_airport_id),
    CHECK (grain IN ('C','D','M') AND delay_count<=eligible AND eligible<=total AND severe<=weather_known)
) ENGINE=InnoDB;
-- 每月
CREATE TEMPORARY TABLE rollup_source AS
SELECT f.flight_date,f.carrier_id,f.origin_airport_id,f.destination_airport_id,f.status,
       IF(f.status='ARRIVED',f.arrival_delay_minutes,NULL) AS m,
       IF(f.status='ARRIVED',IF(f.arrival_delay_minutes<15,0,d.weather_delay_minutes),NULL) AS w,
       (f.status='ARRIVED' AND f.arrival_delay_minutes>=15 AND d.carrier_delay_minutes IS NOT NULL
        AND d.weather_delay_minutes IS NOT NULL AND d.nas_delay_minutes IS NOT NULL
        AND d.security_delay_minutes IS NOT NULL AND d.late_aircraft_delay_minutes IS NOT NULL) AS known,
       d.carrier_delay_minutes,d.weather_delay_minutes,d.nas_delay_minutes,d.security_delay_minutes,d.late_aircraft_delay_minutes
FROM flight_schedule f LEFT JOIN flight_delay_cause d USING(flight_id)
WHERE f.flight_date>=@start AND f.flight_date<@end AND f.data_source='BTS';
DELETE FROM analytics_rollup WHERE flight_date>=@start AND flight_date<@end;
INSERT INTO analytics_rollup
SELECT g.grain,flight_date,IF(g.grain='C',carrier_id,0) AS cid,
       IF(g.grain='D',origin_airport_id,0) AS oid,IF(g.grain='D',destination_airport_id,0) AS did,
       COUNT(*),COUNT(m),COUNT(IF(m>=15,1,NULL)),SUM(status='CANCELLED'),SUM(status='DIVERTED'),
       SUM(IF(m>0,m,0)),SUM(IF(m>=15,m,0)),COUNT(w),COUNT(IF(w>0,1,NULL)),COUNT(IF(w>120,1,NULL)),
       COUNT(IF(known,1,NULL)),SUM(IF(known,carrier_delay_minutes,0)),SUM(IF(known,weather_delay_minutes,0)),
       SUM(IF(known,nas_delay_minutes,0)),SUM(IF(known,security_delay_minutes,0)),SUM(IF(known,late_aircraft_delay_minutes,0))
FROM rollup_source CROSS JOIN (SELECT 'C' grain UNION ALL SELECT 'D') g
GROUP BY g.grain,flight_date,cid,oid,did;
INSERT INTO analytics_rollup
SELECT 'M',@start,0,origin_airport_id,destination_airport_id,
       SUM(total),SUM(eligible),SUM(delay_count),SUM(cancelled),SUM(diverted),SUM(positive_minutes),SUM(delayed_minutes),
       SUM(weather_known),SUM(weather_events),SUM(severe),SUM(cause_known),SUM(carrier_minutes),SUM(weather_minutes),
       SUM(nas_minutes),SUM(security_minutes),SUM(late_minutes)
FROM analytics_rollup WHERE grain='D' AND flight_date>=@start AND flight_date<@end
GROUP BY origin_airport_id,destination_airport_id;
DROP TEMPORARY TABLE rollup_source;
-- 发布
CREATE OR REPLACE SQL SECURITY DEFINER VIEW v_analytics_rollup_routes AS
SELECT grain,flight_date,origin_airport_id,destination_airport_id,total,eligible,delay_count,
       cancelled,diverted,positive_minutes,delayed_minutes,weather_known,weather_events,severe
FROM analytics_rollup WHERE grain IN ('M','D');
CREATE OR REPLACE SQL SECURITY DEFINER VIEW v_analytics_airports AS
SELECT airport_id,airport_code FROM airport;
CREATE OR REPLACE SQL SECURITY DEFINER VIEW v_analytics_rollup AS
SELECT r.*,c.bts_carrier_code,a.airport_code AS origin_code,b.airport_code AS destination_code
FROM analytics_rollup r LEFT JOIN carrier c ON c.carrier_id=r.carrier_id
LEFT JOIN airport a ON a.airport_id=r.origin_airport_id LEFT JOIN airport b ON b.airport_id=r.destination_airport_id;
