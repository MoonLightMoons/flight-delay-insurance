-- MySQL 8.4。导入 2025 年 12 月 BTS 数据后执行，比较同一分区的航线查询。
-- 基线保留相同日期范围以使用相同分区，仅禁用航线索引。
EXPLAIN SELECT COUNT(*), AVG(f.arrival_delay_minutes)
FROM flight_schedule f IGNORE INDEX (idx_flight_schedule_route_date)
WHERE f.origin_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 10397)
  AND f.destination_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 13303)
  AND f.flight_date >= '2025-12-01' AND f.flight_date < '2026-01-01'
  AND f.data_source = 'BTS';

EXPLAIN SELECT COUNT(*), AVG(f.arrival_delay_minutes)
FROM flight_schedule f
WHERE f.origin_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 10397)
  AND f.destination_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 13303)
  AND f.flight_date >= '2025-12-01' AND f.flight_date < '2026-01-01'
  AND f.data_source = 'BTS';

-- 以下两条会实际执行查询并显示扫描行数和耗时。先运行基线，再运行航线索引方案。
EXPLAIN ANALYZE SELECT COUNT(*), AVG(f.arrival_delay_minutes)
FROM flight_schedule f IGNORE INDEX (idx_flight_schedule_route_date)
WHERE f.origin_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 10397)
  AND f.destination_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 13303)
  AND f.flight_date >= '2025-12-01' AND f.flight_date < '2026-01-01'
  AND f.data_source = 'BTS';

EXPLAIN ANALYZE SELECT COUNT(*), AVG(f.arrival_delay_minutes)
FROM flight_schedule f
WHERE f.origin_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 10397)
  AND f.destination_airport_id = (SELECT airport_id FROM airport WHERE bts_airport_id = 13303)
  AND f.flight_date >= '2025-12-01' AND f.flight_date < '2026-01-01'
  AND f.data_source = 'BTS';
