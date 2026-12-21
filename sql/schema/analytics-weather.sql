-- 非默认阈值只需读取天气延误大于零的有效航班。与 BTS 快照一起刷新。
CREATE TABLE IF NOT EXISTS analytics_weather (
    flight_date DATE NOT NULL,
    flight_id BIGINT NOT NULL,
    origin_airport_id INT UNSIGNED NOT NULL,
    destination_airport_id INT UNSIGNED NOT NULL,
    minutes INT UNSIGNED NOT NULL,
    PRIMARY KEY(flight_date,flight_id),
    CHECK(minutes>0)
) ENGINE=InnoDB;
-- 刷新
DELETE FROM analytics_weather;
INSERT INTO analytics_weather
SELECT f.flight_date,f.flight_id,f.origin_airport_id,f.destination_airport_id,d.weather_delay_minutes
FROM flight_delay_cause d STRAIGHT_JOIN flight_identity i ON i.flight_id=d.flight_id
STRAIGHT_JOIN flight_schedule f ON f.flight_date=i.flight_date AND f.flight_id=i.flight_id
WHERE d.weather_delay_minutes>0 AND i.data_source='BTS' AND f.data_source='BTS'
  AND f.status='ARRIVED' AND f.arrival_delay_minutes>=15
  AND i.flight_date>='2024-01-01' AND i.flight_date<'2026-01-01';
-- 发布
CREATE OR REPLACE SQL SECURITY DEFINER VIEW v_analytics_weather AS
SELECT flight_date,origin_airport_id,destination_airport_id,minutes FROM analytics_weather;
