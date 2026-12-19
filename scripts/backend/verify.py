"""仅对指定隔离环境运行。需先准备 README 中的账号、模拟产品和资金池。"""
import concurrent.futures as futures
import datetime as dt
import json
import os
import secrets
import urllib.error
import urllib.request
import uuid

if not __debug__:
    raise SystemExit("请启用 Python 断言后再执行回归测试")

BASE = os.environ.get("BUSINESS_TEST_BASE", "http://127.0.0.1:8080/api")
tokens = {}
users = ["traveller", "another", "ops", "insurer"]


def call(user, path, data=None, method=None, key=None, expected=200):
    headers = {"Content-Type": "application/json"}
    if user:
        headers["Authorization"] = "Bearer " + tokens[user]
    if key:
        headers["Idempotency-Key"] = key
    body = json.dumps(data).encode() if data is not None else None
    request = urllib.request.Request(BASE + path, data=body, headers=headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=18) as r:
            status, reply = r.status, json.load(r)
    except urllib.error.HTTPError as e:
        status, reply = e.code, json.load(e)
    assert status == expected and reply["code"] == (0 if expected == 200 else expected), (
        path, status, reply.get("message"))
    if expected != 200:
        assert reply["data"] is None
    return reply["data"]


def login():
    for name in users:
        data = call(None, "/auth/login", {"username": name, "password": os.environ["TEST_" + name.upper()]})
        tokens[name] = data["accessToken"]
        assert data["user"] == call(name, "/auth/me")


def stamp(instant):
    return instant.strftime("%Y-%m-%dT%H:%M:%SZ")


def create():
    dep = dt.datetime.now(dt.timezone.utc).replace(second=0, microsecond=0) + dt.timedelta(days=2)
    arr = dep + dt.timedelta(hours=2)
    plan = {"flightNumber": secrets.token_hex(4).upper(), "originAirportId": "12",
            "destinationAirportId": "16", "carrierId": "1", "scheduledDepartureAt": stamp(dep),
            "scheduledArrivalAt": stamp(arr)}
    flight = call("ops", "/flights", plan)
    return flight["flightId"], dep, arr


def buy(fid, product="1", user="traveller", key=None, expected=200):
    return call(user, "/policies", {"flightId": fid, "productId": product},
                key=key or str(uuid.uuid4()), expected=expected)


def operate(fid, version, state, time, expected=200, **extra):
    return call("ops", "/flights/" + fid + "/operations", {
        "version": version, "status": state, "occurredAt": stamp(time), **extra}, "PATCH", expected=expected)


def claim(pid):
    items = call("traveller", "/claims?policyId=" + pid)["items"]
    assert len(items) == 1
    return call("traveller", "/claims/" + items[0]["claimId"])


def entries(pid):
    now = dt.datetime.now(dt.timezone.utc)
    wallet = call("traveller", "/auth/me")["walletId"]
    url = "/fund-transactions?walletId=" + wallet + "&policyId=" + pid
    return call("traveller", url + "&from=" + stamp(now-dt.timedelta(days=1))
                + "&to=" + stamp(now+dt.timedelta(days=1)))["items"]


def verify():
    call(None, "/policies", expected=401)
    login()
    ctx = call("insurer", "/internal/test-context")
    if ctx != {"isolated": True}:
        raise SystemExit("目标服务未确认隔离测试环境")
    call("traveller", "/reserves", expected=403)
    call("ops", "/policies", expected=403)
    call("traveller", "/policies?pageSize=101", expected=400)
    me = call("traveller", "/auth/me")
    wallet = "/wallets/" + me["walletId"]
    call("another", wallet, expected=403)
    assert call("insurer", "/insurance-products")["total"] >= 2
    print("角色、分页和身份隔离通过", flush=True)
    fid, dep, arr = create()
    amount = lambda: call("traveller", wallet)["balanceAmount"]
    reserve = lambda: call("insurer", "/reserves")["items"][0]["balanceAmount"]
    opening, pool = amount(), reserve()
    buy(fid, user="another", expected=409)
    assert reserve() == pool
    request = str(uuid.uuid4())
    with futures.ThreadPoolExecutor(max_workers=6) as executor:
        results = list(executor.map(lambda _: buy(fid, key=request), range(6)))
    pid = results[0]["policyId"]
    assert all(p["policyId"] == pid and p["status"] == "ACTIVE" for p in results)
    assert results[0]["termsSnapshot"]["delayThresholdMinutes"] == 120
    buy(fid, expected=409)
    buy(fid, product="2", key=request, expected=409)
    call("another", "/policies/" + pid, expected=404)
    call("another", "/policy-questions", {"question":"能赔吗","policyId":pid}, expected=404)
    print("六路并发投保、重复提交、越权问答及余额不足回滚通过，保单", pid, flush=True)
    operate(fid, 0, "DEPARTED", dep)
    operate(fid, 0, "CANCELLED", dep, expected=409)
    operate(fid, 1, "ARRIVED", arr, arrivalDelayMinutes=120, expected=400)
    result = operate(fid, 1, "ARRIVED", arr + dt.timedelta(minutes=120))
    notify = {"eventId":result["event"]["eventId"]}
    with futures.ThreadPoolExecutor(max_workers=6) as executor:
        list(executor.map(lambda _: call("ops", "/internal/claim-events", notify), range(6)))
    c = claim(pid)
    assert c["status"] == "PAID" and c["payoutAmount"] == "200.00", c["status"]
    rows = entries(pid)
    assert [(r["businessType"], r["direction"], r["amount"]) for r in rows] == [
        ("PAYOUT", "IN", "200.00"), ("PREMIUM", "OUT", "20.00")]
    from decimal import Decimal
    assert Decimal(amount()) - Decimal(opening) == Decimal(pool) - Decimal(reserve()) == 180
    print("事件",notify["eventId"],"重放六次，案件",c["claimId"],"一次赔付。钱包",opening,"→",amount(),"准备金",pool,"→",reserve(),flush=True)
    fid, dep, arr = create()
    pid = buy(fid)["policyId"]
    operate(fid, 0, "DEPARTED", dep)
    operate(fid, 1, "ARRIVED", arr + dt.timedelta(minutes=119))
    c = claim(pid)
    assert c["status"] == "REJECTED" and c["reasonCode"] == "BELOW_THRESHOLD"
    path = "/claims/" + c["claimId"]
    key = str(uuid.uuid4())
    reason = {"reason":"到达时刻有误","evidenceRef":"E9"}
    a = call("traveller",path+"/appeals",reason,key=key)
    assert a == call("traveller",path+"/appeals",reason,key=key)
    call("traveller",path+"/appeals",{"reason":"其他理由"},key=key,expected=409)
    call("traveller",path+"/appeals",reason,key=str(uuid.uuid4()),expected=409)
    ap = "/appeals/" + a["appealId"]
    call("insurer",ap,{"status":"REVIEWING"},"PATCH")
    newer = operate(fid, 2, "ARRIVED", arr + dt.timedelta(minutes=121),correctionReason="航司记录 E9")
    call("insurer",ap,{"status":"ACCEPTED","reviewNote":"核对航司更正记录"},"PATCH")
    assert claim(pid)["status"]=="PENDING" and len(entries(pid))==1
    review = {"decision":"APPROVED","reviewNote":"已更正","eventId":newer["event"]["eventId"]}
    call("insurer",path,{**review,"eventId":c["eventId"]},"PATCH",expected=409)
    call("insurer",path,review,"PATCH")
    assert claim(pid)["status"]=="PAID" and len(entries(pid))==2
    print("119 分钟拒赔、更正为 121 分钟、申诉认领、重开、复核和入账通过，保单",pid,flush=True)
    fid, dep, arr = create()
    pid = buy(fid,product="2")["policyId"]
    operate(fid,0,"CANCELLED",dep,cancellationCode="A")
    c = claim(pid)
    assert c["status"]=="APPROVED" and len(entries(pid))==1
    call("insurer","/claims/"+c["claimId"]+"/settlements",{},expected=409)
    assert len(entries(pid))==1
    print("准备金不足保留核准状态，未产生赔付流水，保单",pid,flush=True)
    call("traveller","/auth/logout",{})
    call("traveller","/auth/me",expected=401)
    print("退出登录后令牌失效",flush=True)


if __name__=="__main__":
    if os.environ.get("BUSINESS_TEST_CONFIRM")!="isolated-backend" or not BASE.startswith(("http://127.0.0.1:","http://localhost:")):
        raise SystemExit("只对接入隔离库的本机服务运行，请确认 BUSINESS_TEST_CONFIRM")
    verify()
