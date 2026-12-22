"""通过共享实验实例的回环网络检查 Nginx。只使用本地演示账号。"""
import json
import time
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier
from urllib.error import HTTPError
from urllib.request import Request, urlopen

ROOT = 'http://127.0.0.1:18083/api/'


def request(path, data=None, token=None):
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    req = Request(ROOT+path, None if data is None else json.dumps(data).encode(), headers)
    try:
        with urlopen(req, timeout=15) as res:
            return res.status, json.load(res)['data']
    except HTTPError as ex:
        return ex.code, None


def burst(path, data, allowed):
    barrier = Barrier(24)
    def worker(_):
        barrier.wait(timeout=8)
        return request(path, data)[0]
    with ThreadPoolExecutor(24) as pool:
        counts = Counter(pool.map(worker, range(24)))
    print(path, sorted(counts.items()))
    assert counts[429] and len(counts)>1 and set(counts)<=allowed


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('必须启用断言')
    accounts = dict(row.split('\t',1) for row in Path('/tests/课设测试账号.txt')
                    .read_text(encoding='utf-8-sig').splitlines() if '\t' in row)
    assert request('health')[0] == 200
    code, login = request('auth/login', {'username':'admin','password':accounts['admin']})
    assert code == 200
    token = login['accessToken']
    try:
        assert request('auth/me', token=token)[0] == 200
        assert request('analytics/monitor', token=token)[0] == 200
    finally:
        assert request('auth/logout', {}, token)[0] == 200
    time.sleep(1)
    # 无效结构和匿名请求只验证代理限流，不发起业务交易。
    burst('auth/login', {}, {400,401,429})
    burst('analytics/monitor', None, {401,403,429})
    time.sleep(4)
    assert request('analytics/monitor')[0] == 401
    print('GATEWAY PASS')
