#!/usr/bin/env bash
# 使用单月明细的副本验证分区交换与 p_future 拆分。
set -euo pipefail
db=(mysql --defaults-file=/tmp/local.cnf --protocol=socket -BN)
sql(){ "${db[@]}" -e "$1"; }
[[ $(sql 'SELECT @@server_id') == 8121 && -f /out/before-lab.sha256 ]]
name=fdi_archive_$(date +%s)
echo "schema=$name"
sql "CREATE DATABASE $name; USE $name;
CREATE TABLE live LIKE flight_delay_insurance.flight_schedule;
CREATE TABLE cold LIKE live;
ALTER TABLE cold REMOVE PARTITIONING;
INSERT INTO live SELECT * FROM flight_delay_insurance.flight_schedule PARTITION(p202401);
ALTER TABLE live REORGANIZE PARTITION p_future INTO (
  PARTITION p202601 VALUES LESS THAN ('2026-02-01'),
  PARTITION p_future VALUES LESS THAN (MAXVALUE));"
summary(){
 sql "SELECT CONCAT_WS(',',COUNT(*),MIN(flight_date),MAX(flight_date),SUM(flight_id),SUM(COALESCE(arrival_delay_minutes,0))) FROM $name.$1"
}
before=$(summary live)
[[ $before == *,2024-01-01,2024-01-31,* ]]
exchange(){ sql "ALTER TABLE $name.live EXCHANGE PARTITION p202401 WITH TABLE $name.cold WITH VALIDATION"; }
start=$(date +%s%3N)
exchange
echo "archive_ms=$(($(date +%s%3N)-start))"
[[ $(summary cold) == "$before" && $(summary live) == 0 ]]
start=$(date +%s%3N)
exchange
echo "restore_ms=$(($(date +%s%3N)-start))"
[[ $(summary live) == "$before" && $(summary cold) == 0 ]]
echo "PARTITION PASS $before"
