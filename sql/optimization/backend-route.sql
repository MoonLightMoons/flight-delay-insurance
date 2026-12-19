-- 只读，主库与只读副本均可执行。机场编号来自团队 BTS 码表。
SELECT airport_id,airport_code FROM airport WHERE bts_airport_id IN (10397,13303);
SELECT COUNT(*) AS bts_flights FROM flight_schedule WHERE data_source='BTS';
SELECT COUNT(*) AS partition_count FROM information_schema.partitions
 WHERE table_schema=DATABASE() AND table_name='flight_schedule';

-- 下列样例采用上一步返回的 ATL=12、MIA=16。
EXPLAIN SELECT COUNT(*),AVG(arrival_delay_minutes) FROM flight_schedule
 WHERE origin_airport_id=12 AND destination_airport_id=16 AND data_source='BTS'
   AND DATE_FORMAT(flight_date,'%Y-%m')='2025-12';

EXPLAIN SELECT COUNT(*),AVG(arrival_delay_minutes) FROM flight_schedule IGNORE INDEX (idx_flight_schedule_route_date)
 WHERE origin_airport_id=12 AND destination_airport_id=16 AND data_source='BTS'
   AND flight_date>='2025-12-01' AND flight_date<'2026-01-01';
EXPLAIN SELECT COUNT(*),AVG(arrival_delay_minutes) FROM flight_schedule
 WHERE origin_airport_id=12 AND destination_airport_id=16 AND data_source='BTS'
   AND flight_date>='2025-12-01' AND flight_date<'2026-01-01';

EXPLAIN ANALYZE SELECT COUNT(*),AVG(arrival_delay_minutes) FROM flight_schedule IGNORE INDEX (idx_flight_schedule_route_date)
 WHERE origin_airport_id=12 AND destination_airport_id=16 AND data_source='BTS'
   AND flight_date>='2025-12-01' AND flight_date<'2026-01-01';
EXPLAIN ANALYZE SELECT COUNT(*),AVG(arrival_delay_minutes) FROM flight_schedule
 WHERE origin_airport_id=12 AND destination_airport_id=16 AND data_source='BTS'
   AND flight_date>='2025-12-01' AND flight_date<'2026-01-01';
