"""用不同保单复查产品版本、截止、改降、已付更正和并发理赔。"""
import datetime as dt
import os
import secrets
from concurrent.futures import ThreadPoolExecutor
from verify import BASE, call, login, create, buy, operate, entries, claim, stamp


def test():
    login()
    assert call("insurer","/internal/test-context")["isolated"]
    now=dt.datetime.now(dt.timezone.utc).replace(second=0,microsecond=0)
    plan={"flightNumber":secrets.token_hex(4).upper(),"carrierId":"1","originAirportId":"12",
          "destinationAirportId":"16","scheduledDepartureAt":stamp(now+dt.timedelta(minutes=120)),
          "scheduledArrivalAt":stamp(now+dt.timedelta(minutes=240))}
    fid=call("ops","/flights",plan)["flightId"]
    buy(fid,expected=409)
    print("到达投保截止时间后拒绝签发")
    draft={"productCode":"V"+secrets.token_hex(4).upper(),"productName":"版本测试",
           "termsVersion":"1.0","reserveId":"1","premiumAmount":"20.00","payoutAmount":"200.00",
           "cancellationAmount":"150.00","cutoffMinutes":120,"delayThresholdMinutes":120,
           "coverageHours":48,"exclusionText":"主动退票除外"}
    products="/insurance-products"
    call("traveller",products,draft,expected=403)
    product=call("insurer",products,draft)["productId"]
    call("insurer",products,draft,expected=409)
    version=products+"/"+product
    fid,dep,arr=create()
    buy(fid,product=product,expected=409)
    call("insurer",version,{"status":"ACTIVE"},"PATCH")
    pid=buy(fid,product=product)["policyId"]
    call("insurer",version,{"status":"INACTIVE"},"PATCH")
    next_product=call("insurer",products,{**draft,"termsVersion":"2.0","cancellationAmount":"50.00"})["productId"]
    call("insurer",products+"/"+next_product,{"status":"ACTIVE"},"PATCH")
    notify=operate(fid,0,"CANCELLED",dep,cancellationCode="B")
    assert claim(pid)["payoutAmount"]=="150.00" and claim(pid)["status"]=="PAID"
    operate(fid,1,"ARRIVED",arr,correctionReason="更正记录")
    call("ops","/internal/claim-events",{"eventId":notify["event"]["eventId"]})
    assert claim(pid)["payoutAmount"]=="150.00" and len(entries(pid))==2
    assert call("insurer","/claims?policyId="+pid+"&changedOnly=true")["total"]==1
    print("新版本不改旧单，取消按旧版赔 150 元，更正及旧事件重放无第二笔赔款")
    fid,dep,arr=create()
    pid=buy(fid)["policyId"]
    operate(fid,0,"DEPARTED",dep)
    operate(fid,1,"DIVERTED",arr)
    assert claim(pid)["status"]=="PENDING" and len(entries(pid))==1
    print("改降进入人工核验")
    fid,dep,arr=create()
    pid=buy(fid)["policyId"]
    operate(fid,0,"DEPARTED",dep)
    operate(fid,1,"ARRIVED",dep+dt.timedelta(hours=48))
    assert claim(pid)["reasonCode"]=="OUT_OF_WINDOW"
    assert len(entries(pid))==1
    print("保障到期时刻按右开区间排除")
    fid,dep,arr=create()
    pid=buy(fid)["policyId"]
    def cancel(_):
        try:
            operate(fid,0,"CANCELLED",dep)
            return 200
        except AssertionError as err:
            if err.args[0][1]!=409:
                raise
            return 409
    with ThreadPoolExecutor(max_workers=4) as pool:
        status=list(pool.map(cancel,range(4)))
    assert sorted(status)==[200,409,409,409]
    assert call("ops",f"/flights/{fid}/operations")["total"]==1
    assert claim(pid)["status"]=="PAID" and len(entries(pid))==2
    print("四路同时运控，只有一个版本提交、一条运控日志、一次付款")


if __name__=="__main__":
    if os.environ.get("BUSINESS_TEST_CONFIRM")!="isolated-backend" or not BASE.startswith(("http://127.0.0.1:","http://localhost:")):
        raise SystemExit("请先指定本机隔离环境")
    test()
