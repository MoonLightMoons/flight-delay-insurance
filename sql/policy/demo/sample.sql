-- 仅在一次性隔离演示库中使用；表与账号均为模拟。资金接口由 S1-05 在集成时替换。
CREATE TABLE passenger_wallet (
    wallet_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    passenger_id BIGINT NOT NULL UNIQUE, currency CHAR(3) NOT NULL,
    balance_amount DECIMAL(19,2) NOT NULL CHECK(balance_amount>=0),
    FOREIGN KEY (passenger_id) REFERENCES passenger(passenger_id)
) ENGINE=InnoDB;
CREATE TABLE fund_transaction (
    transaction_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    reserve_id BIGINT NOT NULL, wallet_id BIGINT NOT NULL, policy_id BIGINT NOT NULL,
    claim_id BIGINT NULL, business_type VARCHAR(12) NOT NULL, currency CHAR(3) NOT NULL,
    amount DECIMAL(19,2) NOT NULL CHECK(amount>0), occurred_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_fund_once (business_type,policy_id),
    FOREIGN KEY (wallet_id) REFERENCES passenger_wallet(wallet_id),
    FOREIGN KEY (reserve_id) REFERENCES insurance_reserve(reserve_id),
    FOREIGN KEY (policy_id) REFERENCES insurance_policy(policy_id),
    CHECK (business_type='PREMIUM' AND claim_id IS NULL)
) ENGINE=InnoDB;
INSERT INTO passenger(account_ref,display_name) VALUES('demo-01','陈晓'),('demo-02','林晨');
INSERT INTO passenger_wallet(passenger_id,currency,balance_amount) VALUES(1,'CNY',500.00),(2,'CNY',0.00);
SET @excluded='改降或到达数据缺失转人工核验；旅客主动退票不赔。';
INSERT INTO insurance_product(reserve_id,product_code,product_name,terms_version,premium_amount,
    cutoff_minutes,delay_threshold_minutes,payout_amount,cancellation_amount,exclusion_text,status)
VALUES
(1,'BASIC','轻享版','1.0',10,120,180,100,100,@excluded,'ACTIVE'),
(1,'STD','标准版','1.0',20,120,120,200,200,@excluded,'ACTIVE'),
(1,'PLUS','优享版','1.0',35,120,60,300,300,@excluded,'ACTIVE'),
(1,'STD','标准版','0.9',18,120,150,180,180,@excluded,'INACTIVE');
INSERT INTO carrier(bts_carrier_code,carrier_name) VALUES ('FD','模拟航空');
INSERT INTO airport(airport_code,airport_name,time_zone) VALUES
('SHA','上海虹桥','Asia/Shanghai'),('CAN','广州白云','Asia/Shanghai'),
('PEK','北京首都','Asia/Shanghai'),('CTU','成都双流','Asia/Shanghai');
SET @day=DATE(UTC_TIMESTAMP()+INTERVAL 8 HOUR)+INTERVAL 2 DAY;
INSERT INTO flight_identity(flight_date,data_source,carrier_id,flight_number,origin_airport_id,destination_airport_id,scheduled_departure_local)
WITH RECURSIVE n(i) AS (SELECT 0 UNION ALL SELECT i+1 FROM n WHERE i<17)
SELECT DATE_ADD(@day,INTERVAL FLOOR(i/3) DAY),'SIMULATED',1,CAST(6102+i AS CHAR),1,2+MOD(i,3),
       TIMESTAMP(DATE_ADD(@day,INTERVAL FLOOR(i/3) DAY),ELT(MOD(i,3)+1,'09:30:00','13:15:00','17:40:00')) FROM n;
INSERT INTO flight_schedule(flight_date,flight_id,data_source,carrier_id,origin_airport_id,destination_airport_id,
 scheduled_departure_local,scheduled_departure_hhmm,scheduled_arrival_hhmm,status,delay_status)
SELECT flight_date,flight_id,data_source,carrier_id,origin_airport_id,destination_airport_id,scheduled_departure_local,
       HOUR(scheduled_departure_local)*100+MINUTE(scheduled_departure_local),
       ELT(destination_airport_id-1,1200,1530,2050),'SCHEDULED','UNKNOWN' FROM flight_identity;
