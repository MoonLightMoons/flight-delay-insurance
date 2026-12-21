-- @batch 从 0 开始。每批抽取一个独立日期区间，每班 10 人。
DELETE FROM sample_flight;
INSERT INTO sample_flight (slot, flight_id, zone, departure, terminal, delay_minutes, event_time)
WITH candidates AS (
    SELECT flight_id, origin_airport_id, destination_airport_id, scheduled_departure_local,
           scheduled_arrival_hhmm AS hhmm, status, arrival_delay_minutes,
           CRC32(CONCAT('BTS-V1/',flight_id)) AS draw
    FROM flight_schedule FORCE INDEX (PRIMARY)
    WHERE flight_date >= @start AND flight_date < @end AND data_source='BTS'
      AND (status='CANCELLED' OR (status='ARRIVED' AND arrival_delay_minutes IS NOT NULL))
    ORDER BY draw,flight_id LIMIT 1200
), times AS (
    SELECT c.*, a.time_zone AS zone, b.time_zone AS destination_zone,
           CONVERT_TZ(scheduled_departure_local,a.time_zone,'+00:00') AS departure
    FROM candidates c JOIN airport a ON c.origin_airport_id=a.airport_id
    JOIN airport b ON c.destination_airport_id=b.airport_id
), arrivals AS (
    SELECT times.*,CONVERT_TZ(departure,'+00:00',destination_zone) AS local_start
    FROM times
), slots AS (
    SELECT arrivals.*,TIMESTAMP(DATE(local_start),MAKETIME(MOD(hhmm DIV 100,24),MOD(hhmm,100),0)) AS local_end
    FROM arrivals
), events AS (
    SELECT slots.*,IF(status='CANCELLED',departure,
      TIMESTAMPADD(MINUTE,arrival_delay_minutes,CONVERT_TZ(
        TIMESTAMPADD(DAY,IF(local_end<=local_start,1,0),local_end),destination_zone,'+00:00'))) AS event_time
    FROM slots
)
SELECT ROW_NUMBER() OVER (ORDER BY draw,flight_id)-1, flight_id, zone, departure, status,
       arrival_delay_minutes,event_time FROM events
WHERE event_time BETWEEN departure AND departure + INTERVAL 48 HOUR
ORDER BY draw,flight_id LIMIT 1000;

INSERT INTO sim_flight_operation_log(event_id,flight_id,version,operator_ref,previous_status,status,change_detail,occurred_at)
SELECT @batch*1000+slot+1,flight_id,1,'BTS-SIM-500K-V1',IF(terminal='CANCELLED','SCHEDULED','DEPARTED'),terminal,
       JSON_OBJECT('source','BTS','arrivalDelayMinutes',delay_minutes,'estimatedTime',TRUE),event_time
FROM sample_flight ORDER BY slot;

DELETE FROM sample_order;
INSERT INTO sample_order (id, passenger_id, slot, product_id)
WITH seats AS (SELECT * FROM (VALUES ROW(0),ROW(1),ROW(2),ROW(3),ROW(4),ROW(5),ROW(6),ROW(7),ROW(8),ROW(9)) AS digits(slot)),
orders AS (SELECT f.slot,f.slot*10+s.slot AS seq FROM sample_flight f CROSS JOIN seats s)
SELECT @base+seq+1,MOD(@batch,5)*10000+MOD(seq+(@batch DIV 5)*3791,10000)+1,slot,
       ELT(1+MOD(CRC32(CONCAT('product/',@base+seq)),3),@basic,@std,@plus)
FROM orders ORDER BY seq;

INSERT INTO sim_passenger(passenger_id,account_ref,display_name,created_at)
SELECT passenger_id,CONCAT('BTS-SIM-500K-V1-',passenger_id),CONCAT('仿真旅客',passenger_id),'2023-12-01'
FROM sample_order WHERE @batch<5 ORDER BY passenger_id;
INSERT INTO sim_passenger_wallet(wallet_id,passenger_id,balance_amount)
SELECT passenger_id,passenger_id,5000 FROM sample_order WHERE @batch<5 ORDER BY passenger_id;
INSERT INTO sim_account_checkpoint(wallet_id,as_of,balance_amount)
SELECT passenger_id,'2023-12-01',5000 FROM sample_order WHERE @batch<5;

INSERT INTO sim_insurance_policy(policy_id,passenger_id,flight_id,product_id,reserve_id,request_id,request_hash,
    premium_amount,currency,terms_snapshot,created_at,effective_at,expires_at,status)
SELECT o.id,o.passenger_id,f.flight_id,p.product_id,p.reserve_id,
    CONCAT('b7500001-0000-4000-8000-',LPAD(o.id,12,'0')), SHA2(CONCAT(f.flight_id,'|',p.product_id),256),
    p.premium_amount,p.currency,JSON_OBJECT('source','BTS-SIM-500K-V1','productId',CAST(p.product_id AS CHAR),
    'productCode',p.product_code,'productName',p.product_name,'reserveId',CAST(p.reserve_id AS CHAR),
    'termsVersion',p.terms_version,'premiumAmount',CAST(p.premium_amount AS CHAR),'currency',p.currency,
    'delayThresholdMinutes',p.delay_threshold_minutes,'payoutAmount',CAST(p.payout_amount AS CHAR),
    'cancellationAmount',CAST(p.cancellation_amount AS CHAR),'exclusionText',p.exclusion_text,
    'cutoffMinutes',p.cutoff_minutes,'coverageHours',p.coverage_hours,'metric','ARRIVAL_DELAY_MINUTES_GTE',
    'scheduledDepartureUtc',DATE_FORMAT(f.departure,'%Y-%m-%dT%H:%i:%sZ'),'originTimeZone',f.zone,
    'combination','ONE_PAYOUT_PER_POLICY','cancelRule','CANCELLED','reviewRule','DIVERTED_OR_MISSING_ARRIVAL'),
    f.departure-INTERVAL 1 DAY,f.departure-INTERVAL 1 DAY,TIMESTAMPADD(HOUR,p.coverage_hours,f.departure),'EXPIRED'
FROM sample_order o JOIN sample_flight f USING(slot) JOIN sim_insurance_product p USING(product_id)
ORDER BY o.id;

INSERT INTO sim_insurance_claim(claim_id,policy_id,event_id,status,reason_code,payout_amount,created_at,updated_at,paid_at)
WITH decisions AS (
    SELECT id,@batch*1000+slot+1 AS event_id,event_time,
           CASE WHEN event_time>=TIMESTAMPADD(HOUR,coverage_hours,departure) THEN 'OUT_OF_WINDOW'
                WHEN terminal='CANCELLED' THEN IF(cancellation_amount>0,'CANCELLATION','NO_CANCELLATION_COVER')
                WHEN delay_minutes>=delay_threshold_minutes THEN 'DELAY' ELSE 'BELOW_THRESHOLD' END AS reason,
           payout_amount,cancellation_amount
    FROM sample_order JOIN sample_flight USING(slot) JOIN sim_insurance_product USING(product_id)
), payouts AS (
    SELECT decisions.*,CASE reason WHEN 'CANCELLATION' THEN cancellation_amount WHEN 'DELAY' THEN payout_amount ELSE 0 END AS amount
    FROM decisions
)
SELECT id,id,event_id,IF(amount>0,'PAID','REJECTED'),reason,amount,event_time,event_time,IF(amount>0,event_time,NULL)
FROM payouts ORDER BY id;

INSERT INTO sim_claim_dispatch(event_id,after_policy_id,completed,next_attempt)
SELECT @batch*1000+slot+1,@base+(slot+1)*10,TRUE,event_time FROM sample_flight;
INSERT INTO sim_claim_appeal(claim_id,request_id,request_hash,reason,status,reviewer_ref,review_note,submitted_at,reviewed_at)
SELECT c.claim_id,CONCAT('b7500002-0000-4000-8000-',LPAD(c.claim_id,12,'0')),SHA2(CONCAT('appeal/',c.claim_id),256),
       '仿真申请复核到达延误','REJECTED','BTS-SIM-500K-V1','复核 BTS 到达延误后仍未达赔付门槛',
       c.created_at+INTERVAL 1 HOUR,c.created_at+INTERVAL 1 DAY
FROM sim_insurance_claim c JOIN sample_order o ON o.id=c.policy_id JOIN sample_flight f USING(slot)
WHERE c.reason_code='BELOW_THRESHOLD' AND f.delay_minutes>=15 AND MOD(CRC32(CONCAT('appeal/',o.id)),20)=0;

INSERT INTO sim_fund_transaction(reserve_id,wallet_id,policy_id,business_type,currency,amount,occurred_at)
SELECT reserve_id,passenger_id,policy_id,'PREMIUM',currency,premium_amount,created_at
FROM sim_insurance_policy WHERE policy_id BETWEEN @base+1 AND @base+10000;
INSERT INTO sim_fund_transaction(reserve_id,wallet_id,policy_id,claim_id,business_type,currency,amount,occurred_at)
SELECT 1,o.passenger_id,o.id,c.claim_id,'PAYOUT','CNY',c.payout_amount,c.paid_at
FROM sample_order o JOIN sim_insurance_claim c ON c.policy_id=o.id WHERE c.status='PAID';
UPDATE sim_passenger_wallet w JOIN sample_order o USING(passenger_id)
JOIN sim_insurance_product p USING(product_id) JOIN sim_insurance_claim c ON c.policy_id=o.id
SET w.balance_amount=w.balance_amount-p.premium_amount+c.payout_amount;
UPDATE sim_insurance_reserve SET balance_amount=balance_amount+(
    SELECT SUM(p.premium_amount-c.payout_amount) FROM sample_order o
    JOIN sim_insurance_product p USING(product_id) JOIN sim_insurance_claim c ON c.policy_id=o.id
) WHERE reserve_id=1;
INSERT INTO sim_account_checkpoint(wallet_id,as_of,balance_amount)
SELECT wallet_id,'2026-02-01',balance_amount FROM sim_passenger_wallet JOIN sample_order USING(passenger_id) WHERE @batch>=45;
INSERT INTO sim_account_checkpoint(reserve_id,as_of,balance_amount)
SELECT reserve_id,'2026-02-01',balance_amount FROM sim_insurance_reserve WHERE @batch=49;
