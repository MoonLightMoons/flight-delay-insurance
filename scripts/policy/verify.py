"""隔离库集成测试，HTTP 走真实 Spring 事务，独立 CLI 读回提交结果。python -O 禁用断言，请用普通模式。"""
import argparse
import json
import re
import secrets
from lab import ROOT, Remote, app, authorize_test, check_remote, get, rag, rag_configured, sql
import uuid
from rag_verify import evaluate
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from performance import OUT, measure
if not __debug__: raise RuntimeError("请开启断言")
def save(name,obj):
    (OUT/name).write_text(json.dumps(obj,ensure_ascii=False,indent=2)+"\n",encoding="utf8")
def key(): return str(uuid.uuid4())
def buy(f,p,k):
    return get("/api/policies",dict(flightId=str(f),productId=str(p)),headers={"Idempotency-Key":k})


def fixture_days(rows):
    """按 #1 航线、当地起飞时刻和状态核对同一天的整组种子。"""
    expected = {
        '9901': ('ATL', 'MIA', '09:00:00', 'SCHEDULED'),
        '9902': ('MIA', 'ATL', '14:00:00', 'SCHEDULED'),
        '9903': ('ATL', 'MIA', '18:00:00', 'CANCELLED'),
    }
    by_day = {}
    for date, number, fid, origin, dest, zone, local, status in rows:
        if zone != 'America/New_York' or not local.startswith(date+' '):
            continue
        if (origin, dest, local[11:19], status) != expected.get(number):
            continue
        group = by_day.setdefault(date,{})
        if number in group:
            raise ValueError('同一天匹配到多个航班实例，请先核对 #1 的联调种子')
        group[number] = int(fid)
    days = [group for _,group in sorted(by_day.items()) if expected.keys() <= group.keys()]
    if not days:
        raise ValueError('未找到同一天完整的 AA9901、AA9902 和 AA9903，请核对 #1 的联调种子')
    return days


def fixture_ids(rows):
    """用两天的公共种子取得四班计划航班和一班已取消航班。"""
    days = fixture_days(rows)
    if len(days) < 2:
        raise ValueError('完整回归需要 #1 的两个不同未来出发日，每日 9901、9902、9903 各一班')
    a,b = days[:2]
    return a['9901'],a['9902'],b['9901'],b['9902'],a['9903']


def suite(db, flights, admin_key):
    if not db.isolated:
        raise PermissionError('写入测试仅限指定隔离库')
    first,second,third,fourth,cancelled = flights
    log=[]
    def q(cmd): return sql(cmd,db).replace("\r","")
    def record(name,passed,proof):
        assert passed,(name,proof)
        log.append({"case":name,"actual":proof})
    def balance():
        return q("""SELECT (SELECT COUNT(*) FROM insurance_policy),(SELECT COUNT(*) FROM fund_transaction),
          (SELECT balance_amount FROM passenger_wallet WHERE passenger_id=1),
          (SELECT balance_amount FROM insurance_reserve WHERE reserve_id=1);""").split("\t")
    def failcase(label,cmd,errno):
        err=sql(cmd,db,fail=True)
        record(label,"ERROR "+str(errno) in err,err.splitlines()[0])
    ddl=q("SELECT VERSION(),@@transaction_isolation; SHOW STATUS LIKE 'Ssl_version';"+
        "".join("SHOW CREATE TABLE "+t+";" for t in ("passenger","insurance_product","insurance_policy","fund_transaction"))+
        "SHOW CREATE TRIGGER bu_policy_guard;")
    (OUT/"show-create.txt").write_text(re.sub(r"DEFINER=\x60[^\x60]*\x60@\x60[^\x60]*\x60","DEFINER=<redacted>",ddl),encoding="utf8")
    initial=balance()
    k=key()
    code,response=buy(first,2,k)
    assert code==200,response
    data=response["data"];pid=data["policyId"]
    after=balance()
    record("正常投保，列顺序为保单数、保费流水数、钱包、准备金",initial==["0","0","500.00","100000.00"] and
        after==["1","1","480.00","100020.00"] and data["status"]=="ACTIVE",[initial,after])
    save("example.json",{"method":"POST /api/policies","headers":{"Idempotency-Key":k},
        "body":{"flightId":str(first),"productId":"2"},"response":response})
    record("同键重放",buy(first,2,k)==(200,response) and balance()==after,pid)
    for title,f,p,req,expected in [("同键改参",first,1,k,409),("跨产品重复",first,3,key(),409),
            ("失效产品",second,4,key(),409),("缺失航班",9223372036854775807,2,key(),404),("缺失产品",second,9999,key(),404),("无效请求键",third,2,"bad",400)]:
        code,res=buy(f,p,req)
        record(title,code==expected and balance()==after,[code,res["message"]])
    for field in ("passengerId","premiumAmount"):
        c,_=get("/api/policies",{"flightId":str(second),"productId":"2",field:"2"},headers={"Idempotency-Key":key()})
        record("拒绝客户端覆盖 "+field,c==400 and balance()==after,c)
    failcase("负保费", "UPDATE insurance_product SET premium_amount=-1 WHERE product_id=1",3819)
    failcase("试图改写条款","UPDATE insurance_policy SET terms_snapshot=JSON_SET(terms_snapshot,'$.payoutAmount','9999.00') WHERE passenger_id=1",1644)
    failcase("非法状态回退","UPDATE insurance_policy SET status='PENDING',effective_at=NULL WHERE passenger_id=1",1644)
    failcase("无效准备金外键","UPDATE insurance_product SET reserve_id=987654 WHERE product_id=1",1452)
    failcase("必填姓名","INSERT INTO passenger(account_ref,display_name) VALUES('bad',NULL)",1048)
    failcase("业务唯一键","""INSERT INTO insurance_policy(passenger_id,flight_id,product_id,reserve_id,
     request_id,request_hash,premium_amount,currency,terms_snapshot,created_at,expires_at)
     SELECT passenger_id,flight_id,product_id,reserve_id,UUID(),request_hash,premium_amount,currency,
     terms_snapshot,created_at,expires_at FROM insurance_policy""",1062)
    failcase("保费流水唯一","""INSERT INTO fund_transaction(reserve_id,wallet_id,policy_id,claim_id,business_type,currency,amount,occurred_at)
     SELECT reserve_id,wallet_id,policy_id,NULL,business_type,currency,amount,occurred_at FROM fund_transaction""",1062)
    q("UPDATE passenger_wallet SET balance_amount=1 WHERE passenger_id=1")
    before=balance()
    c,r=buy(second,2,key())
    record("准备金更新后钱包不足，事务回滚",c==409 and before==balance(),[before,balance(),r["message"]])
    q("UPDATE passenger_wallet SET balance_amount=480 WHERE passenger_id=1")
    # DDL 在交易外预置故障，随后仅在本隔离测试库中卸载自建测试触发器。
    before=balance()
    q("CREATE TRIGGER qa_break BEFORE INSERT ON fund_transaction FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='QA_LEDGER_DOWN'")
    try:
        c,r=buy(second,2,key())
        record("扣款后模拟流水写入失败，整单回滚",c==500 and before==balance(),[before,balance(),c])
    finally: q("DROP TRIGGER qa_break")
    draft=dict(productCode="STD",productName="标准版",termsVersion="2.0",reserveId="1",premiumAmount="25.00",payoutAmount="250.00",
       cancellationAmount="250.00",cutoffMinutes=120,delayThresholdMinutes=90,coverageHours=48,exclusionText="改降转人工")
    path="/api/insurance-products"
    admin={"X-Demo-Admin":admin_key}
    record("拒绝非管理员新增产品",get(path,draft)[0]==403,403)
    record("拒绝超精度报价",get(path,{**draft,"premiumAmount":"0.005"},headers=admin)[0]==400,400)
    c,r=get(path,draft,headers=admin)
    assert c==200,r
    new=r["data"]["productId"]
    for product,status in [(new,"ACTIVE"),("2","INACTIVE")]:
        c,r=get(path+"/"+product,{"status":status},headers=admin,method="PATCH")
        record("版本状态 "+product,c==200 and r["data"]["status"]==status,status)
    record("旧版下架保单快照不变",get("/api/policies/"+pid)==(200,response) and buy(first,2,k)==(200,response)
            and buy(second,2,key())[0]==409,data["termsSnapshot"])
    record("分页和时间边界",get("/api/policies?pageSize=101")[0]==400 and get("/api/policies?dateFrom=2026-01-02&dateTo=2026-01-01")[0]==400
        and get("/api/policies?pageSize=1&sortOrder=asc")[1]["data"]["items"][0]["policyId"]==pid,"400 / 400 / 首张保单")
    record("9903 已取消，拒绝投保",buy(cancelled,1,key())[0]==409,409)
    history=q("SELECT flight_id FROM flight_identity WHERE data_source='BTS' LIMIT 1")
    if history:
        record("历史数据隔离",buy(int(history),1,key())[0]==404,404)
    # 通过另一位旅客的未支付记录，核验保单详情数据隔离。
    q(f"""INSERT INTO insurance_policy(passenger_id,flight_id,product_id,reserve_id,request_id,request_hash,premium_amount,
        currency,terms_snapshot,created_at,expires_at) SELECT 2,flight_id,product_id,reserve_id,UUID(),request_hash,
        premium_amount,currency,terms_snapshot,created_at,expires_at FROM insurance_policy WHERE policy_id={int(pid)}""")
    foreign=q("SELECT policy_id FROM insurance_policy WHERE passenger_id=2")
    record("不可读取他人保单",get("/api/policies/"+foreign)[0]==404,404)
    for f,same in [(third,False),(fourth,True)]:
        n=20
        b=Barrier(n)
        single=key()
        def race(_):
            b.wait(timeout=15)
            return buy(f,1,single if same else key())
        with ThreadPoolExecutor(n) as pool: replies=list(pool.map(race,range(n)))
        codes=Counter(c for c,r in replies)
        ids={r["data"]["policyId"] for c,r in replies if c==200}
        a=q(f"""SELECT COUNT(*),COUNT(t.transaction_id),SUM(t.amount) FROM insurance_policy p
         LEFT JOIN fund_transaction t ON p.policy_id=t.policy_id WHERE p.passenger_id=1 AND p.flight_id={f}""")
        record("20并发"+("同键重放" if same else "不同键抢投"),len(ids)==1 and codes==({200:n} if same else {200:1,409:n-1})
            and a=="1\t1\t10.00",dict(http=codes,policyIds=list(ids),policy_ledger_amount=a))
    dest=balance()
    record("两轮并发后余额守恒，含他人一条未支付样本",dest==["4","3","460.00","100040.00"],dest)
    details=sql((ROOT/"sql/policy/check.sql").read_text("utf8"),db,header=True).replace("\r","")
    (OUT/"check.txt").write_text(details,encoding="utf8")
    save("transactions.json",dict(environment="团队远端隔离库 MySQL "+q("SELECT VERSION()"),passed=len(log),cases=log))
    print("SQL/HTTP PASS",len(log),flush=True)
    if rag_configured():
        evaluate(OUT/'rag-integration.json',pid)
    else:
        print('未配置检索服务，本轮未执行保单问答联调。')
def main():
    parser = argparse.ArgumentParser(description="默认只核对 TLS 连接和公共种子")
    group = parser.add_mutually_exclusive_group()
    group.add_argument('--integration',action='store_true',help='在指定隔离库运行投保、并发和回滚验证')
    group.add_argument('--performance',action='store_true',help='在另一套空白隔离数据上运行索引实验')
    args = parser.parse_args()
    db = Remote.from_env()
    rows = check_remote(db)
    if not (args.integration or args.performance):
        fixture_days(rows)
        print('远端只读核对完成。')
        return
    db = authorize_test(db)
    if sql("""SELECT (SELECT COUNT(*) FROM insurance_policy),(SELECT COUNT(*) FROM fund_transaction),
        (SELECT COUNT(*) FROM passenger),(SELECT COUNT(*) FROM insurance_product),
        (SELECT balance_amount FROM passenger_wallet WHERE passenger_id=1),
        (SELECT balance_amount FROM insurance_reserve WHERE reserve_id=1)""", db) != "0\t0\t2\t4\t500.00\t100000.00":
        raise RuntimeError('需由 S1-05 准备全新的隔离测试数据。已有保单、流水或钱包余额异常时停止。')
    OUT.mkdir(parents=True,exist_ok=True)
    if args.performance:
        measure(db)
        return
    flights = fixture_ids(rows)
    from locks import observe
    observe(db)
    admin_key = secrets.token_hex(24)
    from contextlib import ExitStack
    with ExitStack() as stack:
        if rag_configured():
            stack.enter_context(rag())
        stack.enter_context(app(db,admin=admin_key))
        suite(db,flights,admin_key)


if __name__=="__main__":
    main()
