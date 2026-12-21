"""真实模型与从库回归。仅登录、查询、退出，不创建业务数据。"""
import csv
import json
import os
import time
from contextlib import contextmanager
from decimal import Decimal
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

ROOT = Path(os.getenv('FDI_TEST_DIR', Path(__file__).resolve().parents[2] / 'local-docs'))
BASE = 'http://127.0.0.1:' + str(int(os.getenv('FDI_TEST_PORT', '18080'))) + '/api/'
DEC = {'dateFrom': '2025-12-01', 'dateTo': '2026-01-01'}


@contextmanager
def login(user, password):
    headers = {'Content-Type': 'application/json'}

    def api(path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        with urlopen(Request(BASE + path, data, headers), timeout=60) as response:
            return json.load(response)['data']

    auth = api('auth/login', {'username': user, 'password': password})
    headers['Authorization'] = 'Bearer ' + auth['accessToken']
    try:
        yield api
    finally:
        api('auth/logout', {})


def analytics(api):
    status = api('policy-questions/status?refresh=true')
    assert status['ready'] and status['chatConfigured'] and status['chunksComplete']
    print('知识库就绪，片段数', status['pointsCount'])
    cases = [
        ('哪些航线延误率最高？', 'delayRate', 'BAR', '2025-12-02', '2026-01-01'),
        ('2025年12月延误原因占比，用饼图', 'causeShare', 'PIE', '2025-12-01', '2026-01-01'),
        ('2025年12月1日至7日每天的准点率，用折线图', 'onTimeRate', 'LINE', '2025-12-01', '2025-12-08'),
        ('2025年12月天气延误分钟数最多的五条航线', 'weatherMinutes', 'BAR', '2025-12-01', '2026-01-01'),
        ('2025年12月严重天气延误占比最高的航线', 'severeWeatherDelayRate', 'BAR', '2025-12-01', '2026-01-01'),
        ('2025年12月按产品展示保险赔付比', 'cashPayoutRatio', 'BAR', '2025-12-01', '2026-01-01'),
        ('请用一张图对比2024年和2025年各航司全年准点率', 'onTimeRate', 'BAR', None, None),
    ]
    for question, metric, kind, start, end in cases:
        t = time.monotonic()
        reply = api('analytics/agent/queries', {'question': question, 'chartPreference': 'AUTO'})
        assert reply['status'] == 'SUCCESS' and reply['results'], question
        charts, results = reply['charts'], reply['results']
        assert len(charts) == len(results), question
        if start:
            assert (results[-1]['parameters']['dateFrom'], results[-1]['parameters']['dateTo']) == (start, end), question
        else:
            assert {(r['parameters']['dateFrom'], r['parameters']['dateTo']) for r in results} == {
                ('2024-01-01', '2025-01-01'), ('2025-01-01', '2026-01-01')}, question
        for chart, result in zip(charts, results):
            rows = result['rows']
            assert chart['type'] == kind and chart['valueKey'] == metric, question
            assert chart['series'] == [{'label': r[chart['categoryKey']], 'value': r[metric]}
                                       for r in rows if r[metric] is not None], question
            if metric in ('weatherMinutes', 'severeWeatherDelayRate'):
                assert [r[metric] for r in rows] == sorted((r[metric] for r in rows), reverse=True)
            if metric == 'cashPayoutRatio':
                assert {'STD','PLUS','BASIC'} <= {r['productCode'] for r in rows}
                params = dict(DEC, currency='CNY', groupBy='MONTH')
                monthly = api('analytics/agent/tools', {'calls': [{'tool': result['tool'], 'parameters': params}]})[0]['rows'][0]
                for key in ('premiumAmount', 'payoutAmount'):
                    assert sum(Decimal(r[key]) for r in rows) == Decimal(monthly[key]), key
        print('通过', question, [len(r['rows']) for r in results], round(time.monotonic()-t, 2), 's', flush=True)


def products(api):
    tested = set()
    for item in api('insurance-products')['items']:
        tested.add(item['productCode'])
        threshold = item['delayThresholdMinutes']
        for delta in (-1, 0, 1):
            q = f'航班到达延误{threshold+delta}分钟能赔吗？'
            reply = api('policy-questions', {'question': q, 'productId': item['productId']})
            expected = Decimal(item['payoutAmount']) if delta >= 0 else Decimal(0)
            assert reply['citations'] and Decimal(reply['trial']['payoutAmount']) == expected, q
        print('通过', item['productCode'], '三项边界')
    assert {'BASIC','STD','PLUS'} <= tested
    for question, mode in [('保费多少钱？','GROUNDED_GENERATION'), ('北京明天天气怎么样？','NO_EVIDENCE')]:
        r = api('policy-questions', {'question': question,'productId': item['productId']})
        assert r['mode'] == mode and bool(r['citations']) == (mode == 'GROUNDED_GENERATION'), question
        print('通过', mode)


def history(people):
    cancellations = 0
    for i, person in enumerate(people):
        with login(person['用户名'], person['密码']) as api:
            claim = api('claims/' + person['理赔号'])
            q = {'policyId': person['示例保单号'], 'question': '这张保单已经赔付了吗？'}
            reply = api('policy-questions', q)
            assert reply['citations'] and 'trial' not in reply
            if claim['status'] == 'PAID':
                assert '已赔付' in reply['answer'] and claim['payoutAmount'] in reply['answer'] and '入账流水' in reply['answer']
                cancellations += int(claim['reasonCode'] == 'CANCELLATION')
            elif claim['status'] == 'REJECTED':
                assert '拒赔' in reply['answer']
            if i == 0:
                try:
                    api('policy-questions', dict(q, policyId=people[1]['示例保单号']))
                except HTTPError as ex:
                    assert ex.code in (403, 404)
                else:
                    raise AssertionError('其他旅客保单未被拦截')
            print('通过', claim['reasonCode'], claim['status'])
    assert cancellations, '样本需包含一份已赔付的取消保单'


if __name__ == '__main__':
    if not __debug__:
        raise SystemExit('请勿使用 -O 关闭断言')
    if not (ROOT/'课设测试账号.txt').is_file() or not (ROOT/'典型旅客账号.csv').is_file():
        raise SystemExit('请设置 FDI_TEST_DIR 指向测试账号目录，格式见 docs/design/analytics.md')
    lines = (ROOT/'课设测试账号.txt').read_text(encoding='utf-8-sig').splitlines()
    accounts = dict(line.split('\t',1) for line in lines if '\t' in line)
    with login('admin', accounts['admin']) as admin:
        analytics(admin)
    with login('passenger', accounts['passenger']) as passenger:
        products(passenger)
    with (ROOT/'典型旅客账号.csv').open(encoding='utf-8-sig') as f:
        history(list(csv.DictReader(f))[:5])
    print('AI 回归通过')
