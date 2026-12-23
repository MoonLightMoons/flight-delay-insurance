-- MySQL 8.4。先完成历史迁移及既有快照导入，后启用。由有 TRIGGER 权限的维护账号执行。
-- 仅采集新建账户，不补写或覆盖任一历史时点。与开户事务一起提交或回滚。
CREATE TRIGGER IF NOT EXISTS checkpoint_new_wallet AFTER INSERT ON passenger_wallet
FOR EACH ROW INSERT INTO account_checkpoint(wallet_id,as_of,balance_amount)
VALUES(NEW.wallet_id,UTC_TIMESTAMP(3),NEW.balance_amount);

CREATE TRIGGER IF NOT EXISTS checkpoint_new_reserve AFTER INSERT ON insurance_reserve
FOR EACH ROW INSERT INTO account_checkpoint(reserve_id,as_of,balance_amount)
VALUES(NEW.reserve_id,UTC_TIMESTAMP(3),NEW.balance_amount);
