"""Task404: lossless tree retention, bounded fallback, immutable legacy profile."""
import copy
import unittest
from fastapi.testclient import TestClient
from notice_ai.evidence_api.app import create_app
from .test_contract_v3 import condition, request, payload, run, BID
from . import fixtures as F
from notice_ai.evidence_api.prepare import prompt_spec
from notice_ai.evidence_api.fingerprint import jcs_sha256
from notice_ai.evidence_api.errors import ApiError


def complete_new(c=None, value=500000000, nodes=None):
    raw = request()
    spec = prompt_spec('v5.1')
    for key in ('profile', 'schemaVersion', 'segmentationVersion'):
        raw['extraction'][key] = spec[key]
    for stage in ('stage1', 'stage2'):
        raw['extraction'][stage + 'PromptVersion'] = spec[stage]['promptVersion']
    first = run(raw)
    raw['stages']['stage1'] = F.responded(F.STAGE1, first['nextModelRequest']['requestSha256'])
    second = run(raw)
    data = payload(c, value)
    if nodes:
        data['nodes'] = nodes
        data['rootId'] = 'root'
    raw['stages']['stage2'] = F.responded(data, second['nextModelRequest']['requestSha256'])
    before = copy.deepcopy(raw)
    result = run(raw)
    assert raw == before
    return raw, result, first, second


class JointOther(unittest.TestCase):
    def test_default_spec_and_http_final(self):
        with TestClient(create_app()) as client:
            spec=client.get('/internal/v1/structuring/spec').json()
            self.assertEqual(spec['recommendedMajor'],3)
            self.assertEqual(spec['extraction']['profile'],'v5.7')
            self.assertEqual(spec['extraction']['requiredSchemaMajor'],3)
            self.assertEqual(spec['extraction']['jointConditionFailurePolicy'],'OTHER_REVIEW')
            self.assertEqual(spec['secureContract']['structuring']['major'],3)
            raw,expected,_,_=complete_new(condition(jointPerformanceCondition=None))
            response=client.post('/internal/v1/structuring/postprocess',json=raw)
            self.assertEqual(response.status_code,200)
            self.assertEqual(response.json()['resultContentSha256'],expected['resultContentSha256'])
            legacy=client.get('/internal/v1/structuring/spec?profile=v4.3').json()
            self.assertEqual(legacy['extraction']['requiredSchemaMajor'],2)

    def test_fallback_cases_preserve_source_tree_review_and_seal(self):
        cases = [None, {}, {'text':' ', 'evidenceKeys':[BID]},
                 {'text':42, 'evidenceKeys':[BID]},
                 {'text':'원문', 'evidenceKeys':[]},
                 {'text':'원문', 'evidenceKeys':['outside']},
                 {'text':'원문', 'evidenceKeys':[BID, BID]},
                 {'text':'공동실적 전액 인정', 'evidenceKeys':[BID]},
                 dict(condition()['jointPerformanceCondition'], unexpected=True)]
        for joint in cases:
            with self.subTest(joint=joint):
                raw, out, _, _ = complete_new(condition(jointPerformanceCondition=joint))
                doc = out['eligibilityTree']
                self.assertNotEqual(doc['status'], 'INVALID')
                node = doc['tree']['nodes'][0]
                self.assertEqual(node['comparison']['jointPerformance'], 'OTHER')
                self.assertIsNone(node['comparison']['jointPerformanceCondition'])
                self.assertEqual(node['comparison']['sourceQuote'], condition()['sourceQuote'])
                self.assertEqual(node['requiredValue'],500000000)
                self.assertTrue(node['reviewRequired'])
                self.assertIn('COMPARISON_OTHER', node['reviewReasons'])
                self.assertTrue(any(r.startswith('JOINT_PERFORMANCE_CONDITION_DOWNGRADED_') for r in node['reviewReasons']))
                self.assertEqual(out['humanReview'], 'PENDING')
                self.assertFalse(out['automaticEligibilityDecisionAllowed'])
                self.assertEqual(out['resultContentSha256'],jcs_sha256({k:v for k,v in out.items() if k not in ('timing','requestId','resultContentSha256')}))
                self.assertEqual(run(raw)['resultId'],out['resultId'])

    def test_other_does_not_mask_money_or_source_or_metadata_errors(self):
        for c, value in [(condition(jointPerformanceCondition=None), 7),
                         (condition(jointPerformanceCondition=None,vatBasis='EXCLUDED'),500000000),
                         (condition(jointPerformanceCondition=None,sourceQuote='원문 없는 금액'),500000000)]:
            _,out,_,_=complete_new(c,value)
            self.assertEqual(out['eligibilityTree']['status'],'INVALID')
            self.assertIsNone(out['eligibilityTree']['tree'])
            self.assertIsNotNone(out['eligibilityTree']['rejectedTree'])

    def test_valid_condition_remains_conditional(self):
        _,out,_,_=complete_new()
        node=out['eligibilityTree']['tree']['nodes'][0]
        self.assertEqual(node['comparison']['jointPerformance'],'CONDITIONAL')
        self.assertEqual(node['comparison']['jointPerformanceCondition']['evidenceKeys'],node['evidenceKeys'])
        self.assertFalse(any('DOWNGRADED' in r for r in node['reviewReasons']))

    def test_and_or_structure_is_retained(self):
        for op in ('AND','OR'):
            a=payload(condition(jointPerformanceCondition=None))['nodes'][0]
            b=payload()['nodes'][0];b['id']='n2'
            root=dict(id='root',kind='LOGICAL',op=op,children=['n1','n2'],appliesWhen=None,
                      subjectRole='ANY',ruleType=None,condition=None,referenceTime=None,
                      sourceBlockIds=[],reviewRequired=False)
            _,out,_,_=complete_new(nodes=[root,a,b])
            tree=out['eligibilityTree']['tree']
            self.assertIsNotNone(tree)
            by_id={n['id']:n for n in tree['nodes']}
            self.assertEqual(by_id['root']['op'],op)
            self.assertEqual(by_id['root']['children'],['n1','n2'])
            self.assertEqual(len(by_id),3)

    def test_major_mismatch_rejected(self):
        raw,_,_,_=complete_new();raw['postprocessSchemaMajor']=2
        with self.assertRaises(ApiError):run(raw)

    def test_parser_projection_uses_matching_new_profile(self):
        from notice_ai.integration_api.projection import postprocess_request
        raw=request();docs={d['documentId']:d for d in raw['sourceManifest']['documents']}
        projection=dict(sourceManifest=raw['sourceManifest'],blocks=[dict(b,
            contentVersion=docs[b['documentId']]['contentVersion'],
            parseResultId=docs[b['documentId']]['parseResultId']) for b in raw['blocks']])
        built=postprocess_request(projection,request_id=raw['requestId'],profile='v5.1',
            notice_version_id=raw['noticeVersionId'],attempt_id=raw['structuringAttemptId'])
        self.assertEqual(built['postprocessSchemaMajor'],3)
        self.assertEqual(run(built)['postprocessSchemaVersion'],'postprocess/v3')
