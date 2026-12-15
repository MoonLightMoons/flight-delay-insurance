"""在演示运行中读取当前库，内容固定，不接收 SQL 入参。"""
from lab import *
file=HOME/"active-demo.txt"
if not file.exists() or not busy(18083): raise SystemExit("请先启动本机投保演示。")
db=file.read_text().strip()
if not valid(db) or not db.startswith("s103_demo_"): raise ValueError("演示库名称异常")
def report(q,db):
    lines=sql(q,db,header=True).replace("\r","").splitlines()
    print("\n".join(s.replace("\t","   |   ") for s in lines))
print("主库演示  ·  "+db)
report("""SELECT p.policy_id,p.status,p.flight_id,p.product_id,p.terms_snapshot->>'$.termsVersion' version,
 p.terms_snapshot->>'$.delayThresholdMinutes' AS minutes,p.premium_amount,f.transaction_id,f.amount
 FROM insurance_policy p LEFT JOIN fund_transaction f ON p.policy_id=f.policy_id AND f.business_type='PREMIUM'
 ORDER BY p.policy_id DESC LIMIT 20;""",db)
report("""SELECT (SELECT COUNT(*) FROM insurance_policy) AS policies,(SELECT COUNT(*) FROM fund_transaction) AS ledger_rows,
 (SELECT balance_amount FROM passenger_wallet WHERE passenger_id=1) AS wallet,
 (SELECT balance_amount FROM insurance_reserve WHERE reserve_id=1) AS reserve,
 (SELECT balance_amount FROM passenger_wallet WHERE passenger_id=1)+(SELECT balance_amount FROM insurance_reserve WHERE reserve_id=1) AS total;""",db)
report("""SELECT COUNT(*) AS duplicate_groups FROM (SELECT passenger_id,flight_id FROM insurance_policy
 GROUP BY passenger_id,flight_id HAVING COUNT(*)>1) x;""",db)
name=sql("SELECT SCHEMA_NAME FROM INFORMATION_SCHEMA.SCHEMATA WHERE SCHEMA_NAME REGEXP '^s103_perf_[0-9]{14}$' ORDER BY SCHEMA_NAME DESC LIMIT 1")
if name and valid(name):
    print("\n独立索引实验 · "+name+"  ·  模拟历史保单")
    report((ROOT/"sql/policy/explain.sql").read_text(encoding="utf8"),name)
