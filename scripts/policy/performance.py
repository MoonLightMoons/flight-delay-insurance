"""在 lab.database() 创建的独立实例中运行，采集实际计划与计时。"""
from lab import *
from statistics import median
import re
OUT=ROOT/"docs/sql-evidence/policy"
def measure():
    db=fresh("perf")
    OUT.mkdir(exist_ok=True,parents=True)
    def q(cmd,h=False): return sql(cmd,db,header=h).replace("\r","")
    q((ROOT/"sql/policy/demo/scale.sql").read_text("utf8"))
    src=(ROOT/"sql/policy/explain.sql").read_text("utf8")
    baseline,optimized=[s.strip().removeprefix("EXPLAIN ") for s in src.split(";")[1:3]]
    assert q(baseline)==q(optimized)
    assert q("SELECT COUNT(*) FROM insurance_policy")=="30000"
    (OUT/"explain.txt").write_text(q("SELECT VERSION(),@@server_id;"+src,True)+"\n",encoding="utf8")
    queries=[baseline,optimized]
    # 交替次序，服务端执行时长，单位 ms；各预热 2 次。
    seq=([0,1,1,0]*8)
    result=q(";\n".join("EXPLAIN ANALYZE "+queries[i] for i in seq))
    plans=[x.strip() for x in result.splitlines() if x.startswith("-> Limit:")]
    assert len(plans)==len(seq),(len(plans),result[:100])
    samples=[[],[]]
    for idx,line in zip(seq[4:],plans[4:]):
        samples[idx].append(float(re.search(r"actual time=[\d.]+\.\.([\d.]+)",line).group(1)))
    evidence={"server":q("SELECT VERSION()"),"source":"独立预演库，200 名模拟旅客 × 150 架次",
        "rows":30000,"same20":True,"warmup_each":2,"samples_ms":samples,
        "median_ms":[median(x) for x in samples]}
    (OUT/"timings.json").write_text(json.dumps(evidence,ensure_ascii=False,indent=2),encoding="utf8")
    (OUT/"analyze.txt").write_text(result+"\n",encoding="utf8")
    print("medians",evidence["median_ms"])
    return db
if __name__=="__main__":
    with database(): measure()
