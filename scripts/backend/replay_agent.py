"""复测真实模型。输出仅在本机测试目录，文件不含身份、口令、会话令牌和原始工具参数。"""
import argparse
from collections import Counter
import csv
from itertools import groupby
import json
from pathlib import Path
from time import strftime
from urllib.error import HTTPError

from verify_ai import ROOT, login


def replay(group):
    cases = json.loads(Path(__file__).with_name('agent_cases.json').read_text('utf8'))
    cases = [case for case in cases if group == 'all' or case[0] == group]
    users = ROOT / '课设测试账号.txt'
    if not users.exists():
        users = ROOT / '测试账号.txt'
    accounts = dict(row.split('\t', 1) for row in users.read_text(encoding='utf-8-sig').splitlines() if '\t' in row)
    with (ROOT / '典型旅客账号.csv').open(encoding='utf-8-sig') as f:
        people = list(csv.DictReader(f))[:5]
    output = ROOT / ('agent-' + group + strftime('-%Y%m%d-%H%M%S.jsonl'))
    statuses = Counter()
    with output.open('x', encoding='utf8') as f:
        for who, batch in groupby(cases, key=lambda case: case[1]):
            person = people[int(who)] if who.isdigit() else None
            creds = (person['用户名'], person['密码']) if person else (who, accounts[who])
            with login(*creds) as api:
                ids = {p['productCode']: p['productId'] for p in api('insurance-products')['items']} if who == 'passenger' else {}
                claim = api('claims/' + person['理赔号']) if person else None
                prev = last = None
                for section, _, context, tag, question in batch:
                    body = dict(question=question, topic='analytics' if context == 'analytics' else 'policy')
                    if context in ('mine', 'other'):
                        owner = person if context == 'mine' else people[(int(who)+1) % len(people)]
                        body['policyId'] = owner['示例保单号']
                    elif context != 'analytics':
                        body['productId'] = ids.get(context, '2')
                    if last == tag and tag.startswith(('追问', '本人')):
                        body['previous'] = prev
                    last, prev = tag, None
                    row = dict(section=section, tag=tag, question=question)
                    try:
                        events = api('ai/chat', body)
                        result = events[-1].get('result', {})
                        prev = events[-1].get('previous')
                        answer = result.get('answer', '')
                        row.update(status=result.get('mode') or result.get('status') or events[-1].get('status'),
                                   tools=[e['tool'] for e in events if 'tool' in e],
                                   citations=[c['id'] for c in result.get('citations', [])],
                                   trial=result.get('trial', {}).get('payoutAmount'),
                                   charts=[c['type'] for c in result.get('charts', [])])
                        if tag.startswith('本人'):
                            record = result.get('claimRecord', '')
                            row['matches'] = (claim['payoutAmount'] in record and '入账流水' in record
                                              if claim['status'] == 'PAID' else '拒赔' in record)
                        if person is None:
                            row['answer'] = answer
                    except HTTPError as e:
                        row['status'] = e.code
                    except (TimeoutError, OSError, ValueError, IndexError) as e:
                        row['status'] = type(e).__name__
                    statuses[str(row['status'])] += 1
                    print(json.dumps(row, ensure_ascii=False), file=f, flush=True)
    print(output.name, sum(statuses.values()), dict(statuses))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('group', choices=['p','h','x','a','z','sum','all'])
    replay(parser.parse_args().group)
