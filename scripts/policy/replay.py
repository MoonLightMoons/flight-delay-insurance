"""将 2024 年 1 月 BTS 官方 Reporting Carrier CSV 中的 6 条选定记录投影为前端试算输入。"""
import sys,csv,json
from pathlib import Path
if len(sys.argv)!=2: raise SystemExit('python scripts/policy/replay.py <2024-01.csv>')
requested=[("11","4802","LGA","MCI"),("29","4978","ECP","ATL"),("19","4918","EYW","ATL"),
           ("09","4912","DHN","ATL"),("16","4828","LGA","RDU"),("16","4801","LGA","OMA")]
found={}
with Path(sys.argv[1]).open(encoding="utf-8-sig",newline="") as handle:
    for r in csv.DictReader(handle):
        if not r["FlightDate"].startswith("2024-01-") or r["Reporting_Airline"]!="9E": continue
        k=(r["FlightDate"][-2:],r["Flight_Number_Reporting_Airline"],r["Origin"],r["Dest"])
        if k not in requested: continue
        if k in found: raise ValueError("同日同航线存在歧义，请按计划起飞时间复核")
        found[k]=dict(date=r["FlightDate"],flight=r["Reporting_Airline"]+r["Flight_Number_Reporting_Airline"],
            route=r["Origin"]+" → "+r["Dest"],minutes=int(float(r["ArrDelay"])) if r["ArrDelay"] else None,
            cancelled=float(r["Cancelled"])==1)
if len(found)!=len(requested): raise ValueError("输入文件未找到所需六条记录")
out=Path(__file__).resolve().parents[2]/"frontend/src/features/policy/replay.json"
out.write_text(json.dumps([found[k] for k in requested],ensure_ascii=False,indent=2),encoding="utf8")
