#!/usr/bin/env bash
# 只在本地独立 MySQL 容器内运行。凭据文件必须限定 protocol=socket。
set -euo pipefail
cd /tmp
umask 077
db=(mysql --defaults-file=/tmp/local.cnf --protocol=socket -BN)
sql(){ "${db[@]}" -e "$1"; }
[[ $(sql "SELECT CONCAT(@@server_id,':',@@log_bin,':',@@binlog_format,':',@@gtid_mode)") == 8121:1:ROW:ON ]]
[[ -f /out/source.sha256 && -f /out/before-lab.sha256 ]]
command -v mysqlbinlog >/dev/null
work=$(mktemp -d /tmp/fdi_pitr_XXXXXXXX)
name=${work##*/}
target=${name}_restored
echo "source=$name restored=$target"
# 把三张业务表的结构和单个账户样本复制到新库，不更改原表。
sql "CREATE DATABASE $name; USE $name;
CREATE TABLE passenger_wallet LIKE flight_delay_insurance.passenger_wallet;
CREATE TABLE insurance_reserve LIKE flight_delay_insurance.insurance_reserve;
CREATE TABLE fund_transaction LIKE flight_delay_insurance.fund_transaction;
INSERT INTO passenger_wallet SELECT * FROM flight_delay_insurance.passenger_wallet WHERE wallet_id=1;
INSERT INTO insurance_reserve SELECT * FROM flight_delay_insurance.insurance_reserve WHERE reserve_id=1;"
state(){
 sql "USE $1; SELECT CONCAT_WS(',',w.balance_amount,r.balance_amount,
 (SELECT COUNT(*) FROM fund_transaction),(SELECT COALESCE(SUM(amount),0) FROM fund_transaction))
 FROM passenger_wallet w CROSS JOIN insurance_reserve r WHERE w.wallet_id=1 AND r.reserve_id=1;"
}
before=$(state "$name")
[[ -n $before ]]
# 演练库只有当前脚本写入。读锁外无并发业务，取快照后立即记录下一事件坐标。
mysqldump --defaults-file=/tmp/local.cnf --protocol=socket --single-transaction --no-tablespaces \
 --skip-add-drop-table --set-gtid-purged=OFF "$name" > "$work/base.sql"
sha256sum "$work/base.sql" > "$work/base.sha256"
read -r file start rest <<< "$(sql 'SHOW BINARY LOG STATUS')"
sql "USE $name; START TRANSACTION;
UPDATE insurance_reserve SET balance_amount=balance_amount+20 WHERE reserve_id=1;
UPDATE passenger_wallet SET balance_amount=balance_amount-20 WHERE wallet_id=1;
INSERT INTO fund_transaction(reserve_id,wallet_id,policy_id,claim_id,business_type,currency,amount,occurred_at)
VALUES(1,1,1,NULL,'PREMIUM','CNY',20,UTC_TIMESTAMP(3)); COMMIT;"
expected=$(state "$name")
[[ $expected == *,1,20.00 ]]
read -r last stop rest <<< "$(sql 'SHOW BINARY LOG STATUS')"
[[ $file == "$last" && $start -lt $stop ]]
sql "USE $name; DELETE FROM fund_transaction WHERE policy_id=1 AND business_type='PREMIUM';"
bad=$(state "$name")
[[ $bad == *,0,0.00 ]]
read -r finish end rest <<< "$(sql 'SHOW BINARY LOG STATUS')"
[[ $finish == "$file" && $end -gt $stop ]]
log="$(dirname "$(sql 'SELECT @@log_bin_basename')")/$file"
since=$(date +%s%3N)
mysqlbinlog --verify-binlog-checksum --base64-output=DECODE-ROWS -vv --start-position="$start" \
 --stop-position="$end" "$log" > "$work/decoded.txt"
grep -F '### DELETE FROM' "$work/decoded.txt" | grep -F "$name" | grep -q fund_transaction
grep -q "^# at $stop$" "$work/decoded.txt"
sha256sum --check "$work/base.sha256"
sql "CREATE DATABASE $target"
# 目标为新 schema。回放只在本机恢复会话关闭记录，避免将原 GTID 再写入同一实例。
{ echo 'SET SESSION sql_log_bin=0;'; cat "$work/base.sql"; } | "${db[@]}" "$target"
mysqlbinlog --verify-binlog-checksum --skip-gtids --disable-log-bin --rewrite-db="$name->$target" \
 --database="$target" --start-position="$start" --stop-position="$stop" "$log" > "$work/replay.sql"
"${db[@]}" --binary-mode "$target" < "$work/replay.sql"
actual=$(state "$target")
[[ $expected == "$actual" && $(state "$name") == "$bad" ]]
[[ $(sql "SELECT w.balance_amount+r.balance_amount FROM $target.passenger_wallet w CROSS JOIN $target.insurance_reserve r") == $(sql "SELECT w.balance_amount+r.balance_amount FROM flight_delay_insurance.passenger_wallet w CROSS JOIN flight_delay_insurance.insurance_reserve r WHERE wallet_id=1 AND reserve_id=1") ]]
echo "file=$file A=$start B=$stop end=$end elapsed_ms=$(($(date +%s%3N)-since))"
echo "before=$before A=$expected B=$bad restored=$actual"
echo 'PITR PASS'
