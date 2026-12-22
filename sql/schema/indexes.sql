-- 用途：索引汇总脚本。集中列出项目显式设计的全部二级索引（含业务唯一索引），并幂等补齐缺失索引。
-- 适用版本：MySQL 8.4.13（8.0.16+）。
-- 前置依赖：已执行建表脚本。新库建表语句已包含全部索引，本脚本为空操作；既有库执行本脚本可补齐缺失索引。
-- 执行方式：在仓库根目录执行：
--   mysql --host=<主机> --port=<端口> --user=<账号> --password --database=flight_delay_insurance -e "SOURCE sql/schema/indexes.sql"
-- 说明：主键由表定义创建，不在此重复；InnoDB 为外键自动生成的支撑索引不在本脚本显式命名。
-- 索引设计依据见 docs/sql-evidence/four-query-optimizations.md、flight-import-and-query.md 与 backend.md。

-- ============ 航班运控 ============
-- 航司 DOT 编号、BTS 机场编号、飞机尾号全局唯一，作为导入幂等键。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `carrier` ADD UNIQUE INDEX `uk_carrier_bts_dot` (`bts_dot_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'carrier' AND index_name = 'uk_carrier_bts_dot');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `airport` ADD UNIQUE INDEX `uk_airport_bts_id` (`bts_airport_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'airport' AND index_name = 'uk_airport_bts_id');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `aircraft` ADD UNIQUE INDEX `uk_aircraft_tail_number` (`tail_number`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'aircraft' AND index_name = 'uk_aircraft_tail_number');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 航班号 + 日期 + 编号：支持航班号跨月检索，先等值定位航班号再按日期有序取键。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `flight_identity` ADD INDEX `idx_flight_number_date` (`flight_number`,`flight_date`,`flight_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'flight_identity' AND index_name = 'idx_flight_number_date');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 航班自然键唯一：防止重复入库。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `flight_identity` ADD UNIQUE INDEX `uk_flight_identity_natural` (`data_source`,`flight_date`,`carrier_id`,`flight_number`,`origin_airport_id`,`destination_airport_id`,`scheduled_departure_local`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'flight_identity' AND index_name = 'uk_flight_identity_natural');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 航司 + 日期 + 编号：航司维度日期范围检索，配合 flight_schedule 分区裁剪。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `flight_schedule` ADD INDEX `idx_flight_schedule_carrier_date` (`carrier_id`,`flight_date`,`flight_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'flight_schedule' AND index_name = 'idx_flight_schedule_carrier_date');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 航线 + 日期：有向航线准点率与延误统计核心索引，避免全分区扫描。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `flight_schedule` ADD INDEX `idx_flight_schedule_route_date` (`origin_airport_id`,`destination_airport_id`,`flight_date`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'flight_schedule' AND index_name = 'idx_flight_schedule_route_date');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 航班 + 版本唯一：运控日志按版本幂等追加。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `flight_operation_log` ADD UNIQUE INDEX `uk_flight_operation_version` (`flight_id`,`version`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'flight_operation_log' AND index_name = 'uk_flight_operation_version');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============ 保险投保 ============
-- 旅客账号唯一。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `passenger` ADD UNIQUE INDEX `uk_passenger_account` (`account_ref`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'passenger' AND index_name = 'uk_passenger_account');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 产品代码 + 条款版本唯一。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `insurance_product` ADD UNIQUE INDEX `uk_product_terms` (`product_code`,`terms_version`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'insurance_product' AND index_name = 'uk_product_terms');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 同一旅客对同一航班最多一份保单。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `insurance_policy` ADD UNIQUE INDEX `uk_policy_trip` (`passenger_id`,`flight_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'insurance_policy' AND index_name = 'uk_policy_trip');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 同一旅客的请求号唯一，支持请求幂等。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `insurance_policy` ADD UNIQUE INDEX `uk_policy_request` (`passenger_id`,`request_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'insurance_policy' AND index_name = 'uk_policy_request');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 管理员保单首页按创建时间倒序分页。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `insurance_policy` ADD INDEX `idx_policy_created` (`created_at`,`policy_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'insurance_policy' AND index_name = 'idx_policy_created');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 按状态过滤的保单首页。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `insurance_policy` ADD INDEX `idx_policy_status_created` (`status`,`created_at`,`policy_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'insurance_policy' AND index_name = 'idx_policy_status_created');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 旅客个人保单历史覆盖索引，避免回表。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `insurance_policy` ADD INDEX `idx_policy_history` (`passenger_id`,`created_at` DESC,`policy_id` DESC,`flight_id`,`product_id`,`status`,`premium_amount`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'insurance_policy' AND index_name = 'idx_policy_history');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============ 自动理赔与申诉 ============
-- 一份保单最多一条理赔记录。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `insurance_claim` ADD UNIQUE INDEX `uk_claim_policy` (`policy_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'insurance_claim' AND index_name = 'uk_claim_policy');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- (claim_id, policy_id) 唯一，作为资金流水复合外键的被引用键。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `insurance_claim` ADD UNIQUE INDEX `uk_claim_pair` (`claim_id`,`policy_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'insurance_claim' AND index_name = 'uk_claim_pair');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 理赔审核队列。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `insurance_claim` ADD INDEX `idx_claim_queue` (`status`,`updated_at`,`claim_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'insurance_claim' AND index_name = 'idx_claim_queue');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 同一理赔的申诉请求号唯一。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `claim_appeal` ADD UNIQUE INDEX `uk_appeal_request` (`claim_id`,`request_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'claim_appeal' AND index_name = 'uk_appeal_request');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 同一理赔同时只允许一条待处理申诉。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `claim_appeal` ADD UNIQUE INDEX `uk_appeal_open` (`open_claim_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'claim_appeal' AND index_name = 'uk_appeal_open');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 申诉审核队列。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `claim_appeal` ADD INDEX `idx_appeal_queue` (`status`,`submitted_at`,`appeal_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'claim_appeal' AND index_name = 'idx_appeal_queue');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============ 资金清算 ============
-- 一名旅客一个钱包。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `passenger_wallet` ADD UNIQUE INDEX `uk_wallet_passenger` (`passenger_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'passenger_wallet' AND index_name = 'uk_wallet_passenger');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 每份保单每种业务最多一笔流水。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `fund_transaction` ADD UNIQUE INDEX `uk_fund_once` (`business_type`,`policy_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'fund_transaction' AND index_name = 'uk_fund_once');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 每条理赔单最多一笔赔款流水。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `fund_transaction` ADD UNIQUE INDEX `uk_fund_claim` (`claim_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'fund_transaction' AND index_name = 'uk_fund_claim');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 钱包流水按时间与编号取页。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `fund_transaction` ADD INDEX `idx_fund_wallet` (`wallet_id`,`occurred_at`,`transaction_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'fund_transaction' AND index_name = 'idx_fund_wallet');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 准备金流水按时间与编号取页。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `fund_transaction` ADD INDEX `idx_fund_reserve` (`reserve_id`,`occurred_at`,`transaction_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'fund_transaction' AND index_name = 'idx_fund_reserve');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 按 UTC 入账日结算与期间汇总。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `fund_transaction` ADD INDEX `idx_fund_period` (`occurred_at`,`transaction_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'fund_transaction' AND index_name = 'idx_fund_period');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============ 后端与运维扩展 ============
-- app_user 内联 UNIQUE 约束的索引名与列名相同：用户名唯一、旅客绑定唯一。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `app_user` ADD UNIQUE INDEX `username` (`username`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'app_user' AND index_name = 'username');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `app_user` ADD UNIQUE INDEX `passenger_id` (`passenger_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'app_user' AND index_name = 'passenger_id');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 会话过期清理扫描。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `app_session` ADD INDEX `idx_expiry` (`expires_at`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'app_session' AND index_name = 'idx_expiry');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 待处理理赔事件调度扫描。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `claim_dispatch` ADD INDEX `idx_dispatch_pending` (`completed`,`next_attempt`,`event_id`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'claim_dispatch' AND index_name = 'idx_dispatch_pending');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 账户盘点快照按钱包或准备金与时间点唯一。
SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `account_checkpoint` ADD UNIQUE INDEX `uk_wallet_asof` (`wallet_id`,`as_of`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'account_checkpoint' AND index_name = 'uk_wallet_asof');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @ddl = (SELECT IF(COUNT(*) = 0, 'ALTER TABLE `account_checkpoint` ADD UNIQUE INDEX `uk_reserve_asof` (`reserve_id`,`as_of`)', 'DO 0') FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'account_checkpoint' AND index_name = 'uk_reserve_asof');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- ============ 可选优化候选索引 ============
-- 保单到期扫描（status, expires_at, policy_id），小样本验证见 sql/optimization/backend-expiry.sql；
-- 团队共享库尚未部署，默认不创建：
-- ALTER TABLE `insurance_policy` ADD INDEX `idx_policy_expiry` (`status`,`expires_at`,`policy_id`);

-- ============ 索引清单核验 ============
SELECT table_name, index_name,
       GROUP_CONCAT(CONCAT(column_name, IFNULL(CONCAT('(', NULLIF(sub_part, ''), ')'), ''))
                    ORDER BY seq_in_index SEPARATOR ',') AS index_columns,
       IF(non_unique = 0, 'UNIQUE/PK', 'INDEX') AS index_kind
FROM information_schema.statistics
WHERE table_schema = DATABASE()
GROUP BY table_name, index_name, non_unique
ORDER BY table_name, index_name;
