import copy
import unittest

from notice_ai.evidence_api.evaluation_stage import classify, enrich, spec, VERSION
from notice_ai.evidence_api.fingerprint import jcs_sha256
from .test_contract_v1 import final, run
from . import fixtures as F


class EvaluationStage(unittest.TestCase):
    def test_explicit_labels_and_nulls(self):
        for label in ('기술평가', '기술 능력 평가', '기술제안서평가'):
            self.assertEqual(classify(label), 'TECHNICAL')
        for label in ('입찰가격', '가격 평가', '가격점수'):
            self.assertEqual(classify(label), 'PRICE')
        for label in (None, '', '기술·가격 종합', '정성평가', '사업수행능력', '합계', '가격 적정성 설명'):
            self.assertIsNone(classify(label))

    def test_total_and_child_do_not_inherit_stage(self):
        body = {'versions': {}, 'evaluationPoints': [{'candidates': [
            {'key': 'g', 'role': 'GROUP', 'label': '기술평가'},
            {'key': 'i', 'role': 'ITEM', 'label': '수행계획', 'parent': 'g'},
            {'key': 't', 'role': 'TOTAL', 'label': '기술평가'},
        ]}]}
        original = copy.deepcopy(body)
        enrich(body)
        self.assertEqual([r['evaluationStage'] for r in body['evaluationPoints'][0]['candidates']],
                         ['TECHNICAL', None, None])
        for before, after in zip(original['evaluationPoints'][0]['candidates'], body['evaluationPoints'][0]['candidates']):
            self.assertEqual(before, {k: v for k, v in after.items() if k != 'evaluationStage'})

    def test_v1_final_stages_are_sealed_and_retries_stable(self):
        raw, out = final()
        candidates = [c for p in out['evaluationPoints'] for c in p['candidates']]
        self.assertTrue(candidates)
        self.assertIn('PRICE', [c['evaluationStage'] for c in candidates])
        self.assertTrue(all('evaluationStage' in c for c in candidates))
        self.assertEqual(out['versions']['evaluationStageVersion'], VERSION)
        self.assertEqual(out['resultContentSha256'], jcs_sha256({k:v for k,v in out.items()
                         if k not in ('timing', 'requestId', 'resultContentSha256')}))
        raw['requestId'] = 'resend306'
        self.assertEqual(run(raw)['resultId'], out['resultId'])

    def test_major0_payload_stays_unchanged(self):
        from notice_ai.evidence_api.tests.test_postprocess import run as legacy_run
        # Major zero does not opt into the release additions.
        out = legacy_run(F.request())
        self.assertNotIn('evaluationStageVersion', out['versions'])
        self.assertNotIn('evaluationStage', str(out['evaluationPoints']))

    def test_spec_values_match_mapping(self):
        self.assertEqual(set(spec()['values']), {'TECHNICAL', 'PRICE'})
        self.assertFalse(spec()['recommendationWeightsApplied'])
