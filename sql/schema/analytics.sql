-- 在主库部署并复制到从库。专用分析账号仅授予下列四个视图的 SELECT。
CREATE TABLE analytics_watermark (
  id TINYINT PRIMARY KEY,
  as_of DATETIME(3) NOT NULL,
  CHECK (id=1)
) ENGINE=InnoDB;
INSERT INTO analytics_watermark(id,as_of) VALUES (1,UTC_TIMESTAMP(3));
CREATE SQL SECURITY DEFINER VIEW v_analytics_watermark AS SELECT as_of FROM analytics_watermark WHERE id=1;
CREATE SQL SECURITY DEFINER VIEW v_analytics_flights AS
SELECT f.flight_date,f.flight_id,f.origin_airport_id,f.destination_airport_id,f.carrier_id,
       f.status,f.arrival_delay_minutes,i.flight_number,c.bts_carrier_code,a.airport_code AS origin_code,
       b.airport_code AS destination_code
  FROM flight_schedule f JOIN flight_identity i ON i.flight_id=f.flight_id AND i.flight_date=f.flight_date
  JOIN carrier c ON c.carrier_id=f.carrier_id
  JOIN airport a ON a.airport_id=f.origin_airport_id JOIN airport b ON b.airport_id=f.destination_airport_id
 WHERE f.data_source='BTS' AND i.data_source='BTS';
CREATE SQL SECURITY DEFINER VIEW v_analytics_delay_causes AS
SELECT d.flight_id,d.carrier_delay_minutes,d.weather_delay_minutes,d.nas_delay_minutes,
       d.security_delay_minutes,d.late_aircraft_delay_minutes
  FROM flight_delay_cause d JOIN flight_identity i USING(flight_id) WHERE i.data_source='BTS';
CREATE SQL SECURITY DEFINER VIEW v_analytics_settlement_daily AS
SELECT DATE(occurred_at) AS settled_on,currency,
  SUM(business_type='PREMIUM') AS premium_count,SUM(IF(business_type='PREMIUM',amount,0)) AS premium_amount,
  SUM(business_type='PAYOUT') AS payout_count,SUM(IF(business_type='PAYOUT',amount,0)) AS payout_amount
 FROM fund_transaction GROUP BY DATE(occurred_at),currency;
