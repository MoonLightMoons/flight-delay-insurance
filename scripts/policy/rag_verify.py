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
        paid = kind == 'PAY'
        # 对试算核验完整的服务端结论及独立标注，避免只查某个否定词而漏过后半句。
        mins = case['minutes']
        threshold = PRODUCTS[case['product']]['delayThresholdMinutes']
        decision = (f"达到{threshold}分钟门槛，赔付{Decimal(case['amount']):f}元。".replace('.00元','元')
                    if paid else f"未达到{threshold}分钟门槛，不赔付。")
        result['direction'] = (trial.get('direction') == kind and
                               answer == f'按保障期内正常到达计算，延误{mins}分钟'+decision)
        result['minutes'] = f'延误{mins}分钟' in answer and trial.get('arrivalDelayMinutes') == mins
        result['amount'] = (amounts == ([Decimal(case['amount'])] if paid else [])
                            and trial.get('payoutAmount') == case['amount'])
        result['mode'] = mode == 'CITED_EXTRACT' and 'model' not in data
    else:
        body = CLAUSES[case['citation']]['body']
        # 用独立约束复核改述后的核心事实，防止只比较文风。
        rules = {
            'CN-02': ['货邮', '不适用'],
            'CN-03': ['到港', '超过15分钟'],
            'US-259': ['承运人', '获悉', '30分钟内', '通知'],
            'CPIC-03': ['连续', '约定', '时长'],
            'STD-1.0-1': ['保费', '20元'],
            'STD-1.0-2': ['起飞前', '120分钟'],
            'STD-1.0-4': ['取消', '200元'],
            'STD-1.0-5': ['改降', '人工', '退票', '不赔'],
            'STD-1.0-6': ['生效', '起飞后', '48小时'],
            'STD-1.0-7': ['同一', '航班', '投保'],
        }
        content = answer == body
        if mode == 'GROUNDED_GENERATION' and case['citation'] in rules:
            content = all(term in answer for term in rules[case['citation']])
        if CLAUSES[case['citation']]['kind'] == 'PUBLIC':
            content = content and not amounts and not re.search(r'超过30分钟|至少30分钟|30分钟后通知|不必通知|达到15分钟|自动赔', answer)
        result['content'] = content and trial is None and mode in ('CITED_EXTRACT','GROUNDED_GENERATION')
        if kind == 'CANCEL':
            result['direction'] = ('取消' in answer and not re.search(r'无法获|取消.{0,6}不赔|可以叠加', answer)
                                   and bool(re.search(r'不叠加|不能叠加|不可叠加|只赔一次|最多赔付一次', answer)))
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
