"""检查隔离库样本、游标、工具边界及统计分母。复用 verify 的认证和调用。"""
from verify import call, login, BASE
import os


def check():
    login()
    assert call("insurer","/internal/test-context")["isolated"]
    q = "dateFrom=2025-01-01&dateTo=2025-02-01"
    base = "/flights?" + q + "&dataSource=BTS&pageSize=2&cursor="
    first = call("ops",base)
    second = call("ops",base+first["nextCursor"])
    assert [row["flightId"] for row in first["items"]+second["items"]] == ["10001","10002","10003","10004"]
    call("ops",base+first["nextCursor"]+"a",expected=400)
    call("ops",base+first["nextCursor"]+"&carrierId=1",expected=400)
    call("ops",base+"&page=1",expected=400)
    call("ops","/flights/10004/operations",{"version":0,"status":"ARRIVED",
         "occurredAt":"2025-01-04T13:10:00Z","correctionReason":"测试历史航班只读"},"PATCH",expected=403)
    print("历史数据只读，游标翻页、改签名与改条件校验通过")
    params = {"dateFrom":"2025-01-01","dateTo":"2025-02-01"}
    analytics = "/analytics/"
    risks = call("traveller",analytics+"route-risk?"+q+"&originAirportId=12&destinationAirportId=16")
    row = risks["items"][0]
    expected = {"totalFlights":8, "eligibleFlights":5, "delayedFlights":3, "onTimeRate":0.4,
                "delayRate":0.6, "cancellationRate":0.125, "divertedFlights":1, "excludedOtherFlights":1,
                "averageArrivalDelayMinutes":47.8, "averageDelayedFlightMinutes":75.0,
                "weatherCoverageRate":0.8, "weatherDelayRate":0.5, "severeWeatherDelayRate":0.25, "lowSample":True}
    for k, v in expected.items():
        assert row[k] == v, (k, row[k], v)
    def op(tool, **kw):
        return {"tool":tool,"parameters":{**params,**kw}}
    path = analytics+"agent/tools"
    group = [op("search_flights",limit=2),op("get_on_time_rates",groupBy="CARRIER"),
             op("get_route_delay_rates",minSampleCount=1)]
    one, two, three = call("insurer",path,{"calls":group})
    assert one["truncated"] and one["rowCount"]==2 and two["rows"][0]["onTimeRate"]==0.4
    assert three["rows"][0]["delayRate"]==0.6
    import datetime as dt
    today = dt.datetime.now(dt.timezone.utc).date()
    recent = call("insurer",analytics+f"settlement-ratios?dateFrom={today-dt.timedelta(days=1)}&dateTo={today+dt.timedelta(days=1)}&currency=CNY")
    for row in recent["items"]:
        assert isinstance(row["premiumAmount"],str) and isinstance(row["payoutAmount"],str)
    causes, severe, cash = call("insurer",path,{"calls":[op("get_delay_causes"),
        op("get_severe_weather_routes",minSampleCount=1,weatherThresholdMinutes=130),
        op("get_settlement_ratios",currency="CNY",groupBy="MONTH")]})
    assert causes["causeKnownFlights"]==2 and causes["totalCauseMinutes"]==165
    assert causes["rows"][1]["causeShare"]==0.8182 and severe["rows"][0]["severeWeatherFlights"]==0
    assert cash["dataSource"]=="SIMULATED" and cash["rows"]==[]
    call("traveller",path,{"calls":group},expected=403)
    call("insurer",path,{"calls":group+[group[0]]},expected=400)
    call("insurer",path,{"calls":[op("get_on_time_rates",sql="SELECT 1")]},expected=400)
    call("insurer",path,{"calls":[op("search_flights",limit=101)]},expected=400)
    call("insurer",path,{"calls":[op("custom_sql")]},expected=403)
    print("6 个工具及授权、日期、分母、缺失值、阈值、行数与调用次数校验通过")


if __name__=="__main__":
    if os.environ.get("BUSINESS_TEST_CONFIRM")!="isolated-backend" or not BASE.startswith(("http://127.0.0.1:","http://localhost:")):
        raise SystemExit("请先指定本机隔离环境")
    check()
