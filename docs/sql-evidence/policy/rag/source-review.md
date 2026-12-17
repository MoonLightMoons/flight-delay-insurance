# 条款抽检记录

[原文入口和资料登记](../../../ai/rag-sources.md) · [切片](../../../ai/clauses.json)

以 52154 为随机种子，先对公开材料、再对模拟材料按文件顺序各抽 3 条。将摘要和资料正文、种子 SQL、已签发样例逐项核对，再比对本机持久化索引中的正文 SHA-256。下表保留前 12 位便于辨认。

|切片|原文或配置核对点|核对结果|摘要指纹|
|---|---|---|---|
|US-259|14 CFR §259.8(a) 的通知责任|时间为承运人获悉相关变动后 30 分钟内，未用作赔付门槛|92e27b0a267c|
|CN-03|管理规定第三条第（二）项|实际到港挡轮挡晚于计划超过 15 分钟，区分严格大于|b51eb5195c8e|
|CPIC-03|公开条款第 1 页第三条|约定时长以保单载明为准，不从该段推导 120 分钟|b95473f720c7|
|STD-1.0-4|标准版第 4 条|取消金额与快照相同，200.00 元，和延误互斥|a00f5344310b|
|STD-1.0-3|标准版第 3 条|到达延误满 120 分钟，200.00 元|eb090cd18ac1|
|PLUS-1.0-3|优享版第 3 条|到达延误满 60 分钟，300.00 元|22f6cca493cc|

在项目根目录复验样本选择和指纹。

```python
from pathlib import Path
import random, json, hashlib
entries = json.loads(Path("docs/ai/clauses.json").read_text("utf8"))["entries"]
rng = random.Random(52154)
for kind in ("PUBLIC", "SIM"):
    for item in rng.sample([x for x in entries if x["kind"] == kind], 3):
        print(item["id"], hashlib.sha256(item["body"].encode()).hexdigest()[:12])
```
