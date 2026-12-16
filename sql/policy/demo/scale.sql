-- 仅供空白性能测试库使用。合成历史查询负载，不进入演示库账本及 BTS 统计。
INSERT INTO passenger(account_ref,display_name)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<198)
SELECT CONCAT('bench-',n),CONCAT('样本',n) FROM seq;
-- 独立压力样本使用 UTC 测试机场，避免依赖公共航班的自增 ID 或固定时差。
INSERT INTO carrier(bts_carrier_code,carrier_name) VALUES ('TST','性能样本航司');
SET @carrier=LAST_INSERT_ID();
INSERT INTO airport(airport_code,airport_name,time_zone) VALUES ('TSO','性能出发点','UTC');
SET @origin=LAST_INSERT_ID();
INSERT INTO airport(airport_code,airport_name,time_zone) VALUES ('TSD','性能到达点','UTC');
SET @destination=LAST_INSERT_ID();
INSERT INTO flight_identity(flight_date,data_source,carrier_id,flight_number,origin_airport_id,destination_airport_id,scheduled_departure_local)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<150)
SELECT DATE_ADD('2025-01-01',INTERVAL n DAY),'SIMULATED',@carrier,'9821',@origin,@destination,
       DATE_ADD('2025-01-01 09:30:00',INTERVAL n DAY) FROM seq;
INSERT INTO flight_schedule(flight_date,flight_id,data_source,carrier_id,origin_airport_id,destination_airport_id,
 scheduled_departure_local,scheduled_departure_hhmm,scheduled_arrival_hhmm,status,delay_status,arrival_delay_minutes)
SELECT flight_date,flight_id,data_source,carrier_id,origin_airport_id,destination_airport_id,
 scheduled_departure_local,930,1200,'ARRIVED','ON_TIME',0 FROM flight_identity WHERE carrier_id=@carrier AND flight_number='9821';
INSERT INTO insurance_policy(passenger_id,flight_id,product_id,reserve_id,request_id,request_hash,
 premium_amount,currency,terms_snapshot,created_at,effective_at,expires_at,status)
SELECT p.passenger_id,f.flight_id,2,1,UUID(),SHA2(CONCAT(f.flight_id,'|2'),256),20.00,'CNY',
 JSON_OBJECT('productId','2','reserveId','1','termsVersion','1.0','productCode','STD','productName','标准版',
 'premiumAmount','20.00','currency','CNY','delayThresholdMinutes',120,'payoutAmount','200.00',
 'cancellationAmount','200.00','cutoffMinutes',120,'coverageHours',48,'metric','ARRIVAL_DELAY_MINUTES_GTE',
 'exclusionText',x.exclusion_text,'scheduledDepartureUtc',DATE_FORMAT(f.scheduled_departure_local,'%Y-%m-%dT%H:%i:%sZ')),
 f.scheduled_departure_local-INTERVAL 36 HOUR,f.scheduled_departure_local-INTERVAL 36 HOUR,
 f.scheduled_departure_local+INTERVAL 48 HOUR,'EXPIRED'
FROM flight_identity f CROSS JOIN passenger p JOIN insurance_product x ON x.product_id=2
WHERE f.carrier_id=@carrier AND f.flight_number='9821' ORDER BY f.flight_id,p.passenger_id;
ANALYZE TABLE insurance_policy;
