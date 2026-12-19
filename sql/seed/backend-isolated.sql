-- 仅供空的后端隔离测试库使用。来源为设计文档第 5.1 节的人工样本。
-- 数据类型 BTS 在此只模拟历史查询分支，不进入正式库和真实航班行数核验。
CREATE TABLE backend_isolated_marker (purpose VARCHAR(40) PRIMARY KEY) ENGINE=InnoDB;
START TRANSACTION;
INSERT INTO backend_isolated_marker VALUES ('business-api-tests');
INSERT INTO airport(airport_id,bts_airport_id,airport_code,time_zone)
VALUES(12,10397,'ATL','America/New_York'),(16,13303,'MIA','America/New_York');
INSERT INTO carrier(carrier_id,bts_dot_id,bts_carrier_code) VALUES(1,99999,'QA');
INSERT INTO passenger(passenger_id,account_ref,display_name) VALUES (1,'test-1','旅客甲'),(2,'test-2','旅客乙');
INSERT INTO passenger_wallet(passenger_id,balance_amount) VALUES(1,5000),(2,5);
INSERT INTO insurance_reserve(balance_amount) VALUES(50000),(0);
INSERT INTO insurance_product(reserve_id,product_code,product_name,terms_version,premium_amount,cutoff_minutes,
    delay_threshold_minutes,payout_amount,cancellation_amount,exclusion_text,status)
VALUES(1,'STD','标准版','1.0',20,120,120,200,200,'主动退票除外','ACTIVE'),
      (2,'QA','余额不足测试','1.0',20,120,120,999999,999999,'主动退票除外','ACTIVE');

-- 统计样本。将设计样例的机场映射为 12、16，航司映射为 1。
INSERT INTO flight_identity(flight_id,flight_date,data_source,carrier_id,flight_number,
    origin_airport_id,destination_airport_id,scheduled_departure_local)
SELECT 10000+n,DATE_ADD('2025-01-01',INTERVAL n-1 DAY),'BTS',1,CONCAT('T',n),12,16,
       DATE_ADD('2025-01-01 10:00:00',INTERVAL n-1 DAY)
FROM (SELECT 1 n UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4
      UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8) sample;
INSERT INTO flight_schedule(flight_id,flight_date,data_source,carrier_id,origin_airport_id,destination_airport_id,
    scheduled_departure_local,scheduled_departure_hhmm,scheduled_arrival_hhmm,status,delay_status,arrival_delay_minutes)
SELECT flight_id,flight_date,data_source,carrier_id,origin_airport_id,destination_airport_id,
    scheduled_departure_local,1000,1200,
    CASE flight_id WHEN 10005 THEN 'CANCELLED' WHEN 10006 THEN 'DIVERTED' ELSE 'ARRIVED' END,
    CASE WHEN flight_id IN (10001,10002) THEN 'ON_TIME'
         WHEN flight_id IN (10003,10004,10008) THEN 'DELAYED' ELSE 'UNKNOWN' END,
    CASE flight_id WHEN 10001 THEN -5 WHEN 10002 THEN 14 WHEN 10003 THEN 15 WHEN 10004 THEN 150 WHEN 10008 THEN 60 END
FROM flight_identity WHERE flight_id BETWEEN 10001 AND 10008;
INSERT INTO flight_delay_cause VALUES (10003,10,5,0,0,0),(10004,10,130,10,0,0);
COMMIT;
