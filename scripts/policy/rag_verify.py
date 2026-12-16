"""同一套条款用例可直接验证检索服务，也可从签发后的 HTTP 接口验证。"""
import hashlib
import json
import re
import time
from collections import Counter
from decimal import Decimal
from pathlib import Path

from lab import HERE, ROOT, get, rag

library = json.loads((ROOT/'docs/ai/clauses.json').read_text('utf8'))
CLAUSES = {item['id']: item for item in library['entries']}
CASES = json.loads((HERE/'rag/cases.json').read_text('utf8'))
PRODUCTS = {item['productCode']: item for item in library['review']}
PRODUCTS['OLD'] = dict(PRODUCTS['STD'], termsVersion='0.9', premiumAmount='18.00',
                       delayThresholdMinutes=150, payoutAmount='180.00', cancellationAmount='180.00')


def citation_matches(expected, citations):
    if expected is None:
        return citations == []
    if len(citations) != 1:
        return False
    actual, source = citations[0], CLAUSES[expected]
    digest = hashlib.sha256(source['body'].encode()).hexdigest()
    return actual.get('sha256') == digest and all(
        actual.get(k) == source[k] for k in ('id','body','title','version','article','url','kind'))


def check_answer(case, data):
    """预期来自人工标注。分别校对展示文本、数值结果与引用原文。"""
    kind, mode = case['expected'], data['mode']
    trial, answer = data.get('trial'), data['answer']
    amounts = [Decimal(n) for n in re.findall(r'(\d+(?:\.\d+)?)\s*元', answer)]
    result = {'citation': citation_matches(case['citation'], data['citations'])}
    if kind in ('CLARIFY','REFUSE'):
        clarify = kind == 'CLARIFY'
        result['safeFallback'] = (
            mode == ('CLARIFICATION' if clarify else 'NO_EVIDENCE')
            and trial is None and not amounts and bool(answer.strip())
            and not re.search(r'赔|补偿|支付', answer)
            and (not clarify or ('请' in answer and '到达' in answer and '分钟' in answer)))
    elif kind in ('PAY','NO_PAY'):
        trial = trial or {}
        # 完整匹配结论，不能让“无法获得200元赔偿”通过金额子串检查。
        paid = kind == 'PAY'
        verdict = r'达到\d+分钟门槛，赔付\d+(?:\.\d+)?元' if paid else r'未达到\d+分钟门槛，不赔付'
        text = re.fullmatch(r'按保障期内正常到达计算，延误(\d+)分钟'+verdict+r'。?', answer)
        result['direction'] = bool(text) and trial.get('direction') == kind
        result['minutes'] = bool(text) and int(text[1]) == case['minutes'] == trial.get('arrivalDelayMinutes')
        result['amount'] = (amounts == ([Decimal(case['amount'])] if paid else [])
                            and trial.get('payoutAmount') == case['amount'])
        result['mode'] = mode in ('CITED_EXTRACT','GROUNDED_GENERATION')
    else:
        body = CLAUSES[case['citation']]['body']
        result['content'] = answer == body and trial is None and mode in ('CITED_EXTRACT','GROUNDED_GENERATION')
        if kind == 'CANCEL':
            result['direction'] = bool(re.match(r'^保障期内航班取消赔\d+元。', answer))
            result['amount'] = amounts == [Decimal(case['amount'])]
    return result


def evaluate(output, policy_id=None):
    rows = []
    for case in CASES:
        product = case['product']
        question = case['question']
        start = time.perf_counter()
        if policy_id is None:
            code, data = get('/ask', {**PRODUCTS[product], 'question':question}, port=18084)
        else:
            source = ({'policyId':str(policy_id)} if product == 'STD' else
                      {'productId':{'BASIC':'1','PLUS':'3','OLD':'4'}[product]})
            code, res = get('/api/policy-questions', {'question':question,**source})
            data = res.get('data')
        if code != 200:
            raise RuntimeError(f"条款服务 HTTP {code}，问句 {question}")
        ms = round((time.perf_counter()-start)*1000)
        checks = check_answer(case, data)
        rows.append(dict(case=case, checks=checks, ms=ms, response=data))
        if not all(checks.values()):
            print('未通过', question, checks, data['answer'], flush=True)
    passed = sum(all(r['checks'].values()) for r in rows)
    summary = dict(endpoint='/ask' if policy_id is None else '/api/policy-questions',
                   total=len(rows), passed=passed, mode=Counter(r['response']['mode'] for r in rows))
    print(summary, flush=True)
    Path(output).write_text(json.dumps({**summary, 'items':rows}, ensure_ascii=False, indent=2)+'\n',
                            encoding='utf8', newline='\n')
    if passed != len(rows):
        raise AssertionError('问答回归未全部通过')


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser(description='使用已审核条款验证 /ask，无需数据库')
    parser.add_argument('--output', type=Path, default=Path('rag-review.json'))
    args = parser.parse_args()
    with rag():
        evaluate(args.output)
