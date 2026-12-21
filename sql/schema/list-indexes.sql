-- 既有库升级，逐条检查索引是否已存在。新库的 flight.sql 与 policy.sql 已含相同定义。
SET SESSION lock_wait_timeout=6;
ALTER TABLE flight_identity ADD INDEX idx_flight_number_date (flight_number,flight_date,flight_id), ALGORITHM=INPLACE, LOCK=NONE;
ALTER TABLE insurance_policy
  ADD INDEX idx_policy_created (created_at,policy_id),
  ADD INDEX idx_policy_status_created (status,created_at,policy_id), ALGORITHM=INPLACE, LOCK=NONE;
