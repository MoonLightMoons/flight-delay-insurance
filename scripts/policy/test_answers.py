import unittest
from rag_verify import CASES, CLAUSES, check_answer
import hashlib


class AnswerChecks(unittest.TestCase):
    def setUp(self):
        self.case = CASES[1]
        entry = CLAUSES['STD-1.0-3']
        self.good = {
            'mode': 'CITED_EXTRACT',
            'answer': '按保障期内正常到达计算，延误120分钟达到120分钟门槛，赔付200元。',
            'trial': {'arrivalDelayMinutes':120, 'direction':'PAY', 'payoutAmount':'200.00'},
            'citations': [dict(entry,sha256=hashlib.sha256(entry['body'].encode()).hexdigest())]
        }

    def test_correct_amount_with_wrong_polarity_is_rejected(self):
        self.assertTrue(all(check_answer(self.case, self.good).values()))
        for phrase in ['无法获得200元赔偿', '不赔付200元', '不符合条件，但赔付200元']:
            with self.subTest(phrase=phrase):
                result = check_answer(self.case, dict(self.good, answer=phrase))
                self.assertFalse(result['direction'])

    def test_wrong_amount_or_wrong_reference_is_rejected(self):
        answer = self.good['answer'].replace('200元','20元')
        self.assertFalse(check_answer(self.case, dict(self.good,answer=answer))['amount'])
        for field in ['body','id','article','version','sha256']:
            with self.subTest(field=field):
                citation = {**self.good['citations'][0], field: 'wrong'}
                self.assertFalse(check_answer(self.case, dict(self.good,citations=[citation]))['citation'])

    def test_comparison_must_not_return_an_amount_or_trial(self):
        case = next(c for c in CASES if c['question']=='到达延误不到120分钟赔吗')
        data = dict(self.good,mode='CLARIFICATION')
        self.assertFalse(check_answer(case, data)['safeFallback'])
        data.pop('trial')
        data['answer']='请补充具体时长，预计赔付200元。'
        self.assertFalse(check_answer(case, data)['safeFallback'])

    def test_trial_text_has_one_direction_and_no_contradictory_suffix(self):
        no_pay = dict(self.good, trial={'arrivalDelayMinutes':119,'direction':'NO_PAY','payoutAmount':'0.00'})
        for case, record, text in [
                (CASES[0], no_pay, '到达延误119分钟，未达到120分钟门槛，但仍可理赔。'),
                (CASES[0], no_pay, '到达延误119分钟，未达到120分钟，不能说不赔。'),
                (CASES[0], no_pay, '按保障期内正常到达计算，延误119分钟未达到120分钟门槛，不赔付。但仍可理赔。'),
                (CASES[1], self.good, '按保障期内正常到达计算，延误120分钟达到120分钟门槛，赔付200元。实际拒绝理赔。')]:
            with self.subTest(text=text):
                self.assertFalse(check_answer(case,dict(record,answer=text))['direction'])


if __name__ == '__main__':
    unittest.main()
