"""只读核对已获准的隔离演示库，禁止自动选库。"""
from lab import Remote, authorize_test, sql
from dataclasses import replace

db=replace(authorize_test(Remote.from_env()), isolated=False)
def report(q,db):
    lines=sql(q,db,header=True).replace("\r","").splitlines()
    print("\n".join(s.replace("\t","   |   ") for s in lines))
print("隔离演示库 · 只读核对")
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
