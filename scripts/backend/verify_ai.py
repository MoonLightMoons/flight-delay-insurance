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
            if path == 'ai/chat':
                assert response.headers.get_content_type() == 'text/event-stream'
                return [json.loads(line[5:]) for line in response if line.startswith(b'data:')]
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
    for question, mode in [('保费多少钱？','GROUNDED_GENERATION'), ('北京明天天气怎么样？','DIRECT')]:
        r = api('policy-questions', {'question': question,'productId': item['productId']})
        if mode == 'GROUNDED_GENERATION':
            assert r['mode'] == 'GROUNDED_GENERATION' and r['citations'], question
            assert f"{Decimal(item['premiumAmount']):g}".split('.')[0] + '元' in r['answer'].replace(' ', '').replace('**',''), question
        else:
            assert r['mode'] == mode and not r['citations'], question
        print('通过', r['mode'])


def history(people):
    cancellations = 0
    for i, person in enumerate(people):
        with login(person['用户名'], person['密码']) as api:
            claim = api('claims/' + person['理赔号'])
            q = {'policyId': person['示例保单号'], 'question': '这张保单已经赔付了吗？'}
            reply = api('policy-questions', q)
            assert reply['citations'] and 'trial' not in reply
            amount = api('ai/chat', dict(q, topic='policy', question='我的理赔金额是多少？'))[-1]['result']['claimRecord']
            if claim['status'] == 'PAID':
                assert claim['payoutAmount'] in amount and '入账流水' in amount
            elif claim['status'] == 'REJECTED':
                assert '拒赔' in amount
            if claim['status'] == 'PAID':
                assert '已赔付' in reply['claimRecord'] and claim['payoutAmount'] in reply['claimRecord'] and '入账流水' in reply['claimRecord']
                cancellations += int(claim['reasonCode'] == 'CANCELLATION')
            elif claim['status'] == 'REJECTED':
                assert '拒赔' in reply['claimRecord']
            if i == 0:
                try:
                    api('policy-questions', dict(q, policyId=people[1]['示例保单号']))
                except HTTPError as ex:
                    assert ex.code in (403, 404)
                else:
                    raise AssertionError('其他旅客保单未被拦截')
            print('通过', claim['reasonCode'], claim['status'])
    assert cancellations, '样本需包含一份已赔付的取消保单'


def casual_turn(api, topic, **scope):
    events = api('ai/chat', dict(topic=topic, question='你好', **scope))
    reply = events[-1]['result']
    assert not any(e.get('tool') for e in events), topic
    assert not reply.get('citations') and not reply.get('warnings'), topic
    assert reply.get('mode', reply.get('status')) in ('DIRECT', 'SUCCESS'), topic
    assert reply['answer'].strip() and '资料不足' not in reply['answer'], topic
    assert ''.join(e.get('delta','') for e in events) == reply['answer'], topic
    print('通过普通对话和流式正文', topic)


def chat_regression(accounts):
    with login('admin', accounts['admin']) as api:
        casual_turn(api, 'analytics')
        previous = None
        for question, expected in [
            ('2025年12月一共有多少班航班？不要分组，给出总数', 582304),
            ('2025年12月延误率恰好100%的航线一共有多少条？有效样本至少1班。', 38),
            ('2025年12月有没有延误率超过100%的航线？', 0),
        ]:
            events = api('ai/chat', dict(topic='analytics', question=question))
            result = events[-1]['result']
            # SQL 别名、执行顺序由模型决定。分别核验数据库结果和最终回答。
            values = [value for report in result['results'] for row in report['rows']
                      for value in row.values() if type(value) in (int, float)]
            answer = result['answer'].replace(',', '').replace(' ', '').replace('**','')
            if expected:
                assert expected in values and str(expected) in answer, question
            else:
                # 可以查询超过上限的条数，或直接查询最高延误率。
                proof = any(
                    (value == 0 and (len(row) == 1 or 'count' in key.lower() or 'over' in key.lower()))
                    or (value in (1, 100) and 'max' in key.lower() and 'rate' in key.lower())
                    for report in result['results'] for row in report['rows'] for key, value in row.items()
                    if type(value) in (int, float))
                assert proof and any(w in answer for w in ('没有','不存在','0条','无航线')), question
        print('通过 BTS 总数及航线延误率边界')
        for question, month in [('2025年12月各航司单日最多取消多少班？请使用execute_sql并画柱状图', '2025-12-01'),
                                ('那上个月呢？', '2025-11-01')]:
            events = api('ai/chat', dict(topic='analytics', question=question, previous=previous))
            assert any(e.get('delta') for e in events), '未收到 DeepSeek 文本增量'
            assert any(e.get('tool') == 'execute_sql' and month in e.get('parameters', {}).get('dateLiterals', '').split(',') for e in events)
            assert events[-1]['result']['chart']['type'] == 'BAR'
            previous = events[-1]['previous']
            print('通过航司日统计', month)
    with login('passenger', accounts['passenger']) as api:
        items = api('insurance-products')['items']
        product = next(p for p in items if p['productCode'] == 'STD')
        previous = None
        casual_turn(api, 'policy', productId=product['productId'])
        for question, amount in [('你好，到达延误119分钟赔吗', 0), ('那2小时呢？', 200), ('为什么？', 200)]:
            body = dict(topic='policy', productId=product['productId'], question=question, previous=previous)
            events = api('ai/chat', body)
            reply = events[-1]['result']
            if 'trial' in reply:
                assert Decimal(reply['trial']['payoutAmount']) == amount
            else:
                text = ''.join(reply['answer'].split()).replace('**', '')
                assert question == '为什么？' and '200元' in text and '120分钟' in text, question
                assert 'STD-1.0-3' in {c['id'] for c in reply['citations']}
            previous = events[-1]['previous']
        other = next(p for p in items if p['productCode'] != 'STD')
        for invalid, status in [(dict(body, productId=other['productId']), 400),
                                (dict(topic='analytics', question='航班统计'), 403)]:
            try:
                api('ai/chat', invalid)
            except HTTPError as error:
                assert error.code == status
            else:
                raise AssertionError('未拒绝跨范围对话')
        print('通过旅客追问和权限隔离')


if __name__ == '__main__':
    if not __debug__:
        raise SystemExit('请勿使用 -O 关闭断言')
    credentials = ROOT/'课设测试账号.txt'
    if not credentials.is_file():
        credentials = ROOT/'测试账号.txt'
    chat_only = os.getenv('FDI_CHAT_ONLY') == '1'
    if not credentials.is_file() or (not chat_only and not (ROOT/'典型旅客账号.csv').is_file()):
        raise SystemExit('请设置 FDI_TEST_DIR 指向测试账号目录，格式见 docs/design/analytics.md')
    lines = credentials.read_text(encoding='utf-8-sig').splitlines()
    accounts = dict(line.split('\t',1) for line in lines if '\t' in line)
    if chat_only:
        chat_regression(accounts)
        raise SystemExit(0)
    with login('admin', accounts['admin']) as admin:
        analytics(admin)
    with login('passenger', accounts['passenger']) as passenger:
        products(passenger)
    with (ROOT/'典型旅客账号.csv').open(encoding='utf-8-sig') as f:
        history(list(csv.DictReader(f))[:5])
    print('AI 回归通过')
