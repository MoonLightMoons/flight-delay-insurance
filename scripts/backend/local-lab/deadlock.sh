#!/usr/bin/env bash
# 使用独立 schema 构造两种资金转账锁顺序，无需接触业务余额。
set -euo pipefail
umask 077
db=(mysql --defaults-file=/tmp/local.cnf --protocol=socket --raw -BN)
sql(){ "${db[@]}" -e "$1"; }
[[ $(sql "SELECT CONCAT(@@server_id,':',@@innodb_deadlock_detect)") == 8121:1 ]]
[[ -f /out/source.sha256 && -f /out/before-lab.sha256 ]]
work=$(mktemp -d /tmp/fdi_locks_XXXXXXXX)
name=${work##*/}
echo "schema=$name"
sql "CREATE DATABASE $name; USE $name;
CREATE TABLE balances(id INT PRIMARY KEY, amount DECIMAL(15,2) NOT NULL CHECK (amount>=0)) ENGINE=InnoDB;
INSERT INTO balances VALUES (1,10000),(2,10000);"
# 1 表示准备金，2 表示钱包。两笔相同方向的转账各 20 元。
one="UPDATE balances SET amount=amount+20 WHERE id=1;"
two="UPDATE balances SET amount=amount-20 WHERE id=2;"
run(){
 local order=$1 first=$one second=$two
 if [[ $order == reverse ]]; then first=$two; second=$one; fi
 sql "USE $name; SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED;
 SET SESSION innodb_lock_wait_timeout=5; START TRANSACTION;
 $first SELECT SLEEP(0.5); $second COMMIT;"
}
race(){
 local a b x=0 y=0
 run forward >"$work/a" 2>"$work/ea" & a=$!
 run "$1" >"$work/b" 2>"$work/eb" & b=$!
 wait "$a" || x=$?
 wait "$b" || y=$?
 if [[ $1 == reverse ]]; then
   [[ $((x+y)) -eq 1 ]]
   grep -h 'ERROR 1213' "$work/ea" "$work/eb"
   sql 'SHOW ENGINE INNODB STATUS' | awk '/LATEST DETECTED DEADLOCK/{p=1} p{print} /WE ROLL BACK TRANSACTION/{exit}' > "$work/deadlock.txt"
   grep -q "$name" "$work/deadlock.txt"
 else
   [[ $x -eq 0 && $y -eq 0 ]]
 fi
}
state(){ sql "SELECT GROUP_CONCAT(amount ORDER BY id), SUM(amount) FROM $name.balances"; }
race reverse
[[ $(state) == $'10020.00,9980.00\t20000.00' ]]
echo "reverse $(state)"
sql "UPDATE $name.balances SET amount=10000 WHERE id IN (1,2)"
for i in 1 2 3; do race forward; done
[[ $(state) == $'10120.00,9880.00\t20000.00' ]]
echo "ordered $(state)"
echo 'DEADLOCK PASS'
