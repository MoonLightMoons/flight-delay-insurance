-- MySQL 8.4。完成航班数据导入后，在团队主库通过 SSL 执行全量核验。
SELECT DATE_FORMAT(flight_date, '%Y-%m') AS month, COUNT(*) AS actual_flights
FROM flight_schedule
WHERE data_source = 'BTS'
GROUP BY DATE_FORMAT(flight_date, '%Y-%m')
ORDER BY month;

SELECT COUNT(*) AS total_flights
FROM flight_schedule
WHERE data_source = 'BTS';

SELECT COUNT(*) AS total_identities
FROM flight_identity
WHERE data_source = 'BTS';

-- 事实主键为 (flight_date, flight_id)，标识主键为 flight_id。
-- 标识和事实数量相等，且每条事实有一个同源同日期标识，即可核对反向覆盖。
SELECT COUNT(*) AS total_facts,
    COUNT(i.flight_id) AS matched_identities,
    COUNT(*) - COUNT(i.flight_id) AS facts_without_identity,
    COALESCE(SUM(i.flight_id IS NOT NULL AND (
        f.carrier_id <> i.carrier_id
        OR f.origin_airport_id <> i.origin_airport_id
        OR f.destination_airport_id <> i.destination_airport_id
        OR f.scheduled_departure_local <> i.scheduled_departure_local
    )), 0) AS inconsistent_links
FROM flight_schedule f
LEFT JOIN flight_identity i
    ON i.flight_id = f.flight_id AND i.flight_date = f.flight_date
    AND i.data_source = 'BTS'
WHERE f.data_source = 'BTS';

SET SESSION information_schema_stats_expiry = 0;
SELECT table_name, data_length, index_length
FROM information_schema.tables
WHERE table_schema = DATABASE()
  AND table_name IN ('flight_identity', 'flight_schedule', 'flight_delay_cause')
ORDER BY table_name;
