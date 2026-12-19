"""32 个同步请求提交同一笔投保，检查一张保单、一笔扣费。"""
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal
from threading import Barrier
from time import perf_counter
import os
import uuid

from verify import BASE, login, call, create, buy, entries


def run():
    login()
    assert call("insurer","/internal/test-context")["isolated"]
    wallet = call("traveller","/auth/me")["walletId"]
    def balance():
        return Decimal(call("traveller","/wallets/"+wallet)["balanceAmount"])

    fid, _, _ = create()
    key = str(uuid.uuid4())
    count = 32
    barrier = Barrier(count)
    initial = balance()

    def request(_):
        barrier.wait(timeout=10)
        start = perf_counter()
        policy = buy(fid,key=key)
        return policy["policyId"],(perf_counter()-start)*1000

    with ThreadPoolExecutor(max_workers=count) as pool:
        results = list(pool.map(request,range(count)))
    ids = {row[0] for row in results}
    assert len(ids)==1 and balance()==initial-20 and len(entries(results[0][0]))==1
    ordered = sorted(row[1] for row in results)
    print("并发",count,"保单",results[0][0],"余额变化",balance()-initial,
          "P50 毫秒",round(ordered[15],2),"P95 毫秒",round(ordered[30],2))


if __name__=="__main__":
    if os.environ.get("BUSINESS_TEST_CONFIRM")!="isolated-backend" or not BASE.startswith(("http://127.0.0.1:","http://localhost:")):
        raise SystemExit("请先指定本机隔离环境")
    run()
