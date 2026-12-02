"""Versioned recovery requests: retained stage1 identity and complete source coverage."""
import copy
import json
import unittest
from unittest.mock import patch

from notice_ai import adapter
from notice_ai.evidence_api.compact_sources import pack, unpack
from notice_ai.evidence_api.postprocess import postprocess
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from notice_ai.evidence_api.prepare import stage2_request, prompt_spec
from notice_ai.prompts import profile
from . import fixtures as F


def run(raw):
    with patch.object(adapter, "call") as call:
        result = postprocess(PostprocessRequest.model_validate(raw), raw)
        call.assert_not_called()
    return result


class Stage2BudgetTest(unittest.TestCase):
    def test_comparison_limits_profile_preserves_all_rejection_guards(self):
        from .test_contract_v3 import request, payload, condition
        prepared = []
        for name in ('v5.3', 'v5.4'):
            raw = request(); spec = prompt_spec(name)
            raw['extraction'].update({k: spec[k] for k in ('profile', 'schemaVersion', 'segmentationVersion')})
            for stage in ('stage1', 'stage2'):
                raw['extraction'][stage + 'PromptVersion'] = spec[stage]['promptVersion']
            first = run(raw)
            raw['stages']['stage1'] = F.responded(F.STAGE1, first['nextModelRequest']['requestSha256'])
            second = run(raw); prepared.append((first['nextModelRequest'], second['nextModelRequest']))
            unsupported = condition(subject='OTHER', operator='EXISTS', unit=None, referenceTime=None,
                referenceBasis=None, lookback=None, performanceDateBasis=None, vatBasis=None,
                jointPerformance=None, performanceAggregation=None, jointPerformanceCondition=None)
            cases = [(unsupported, None, 'COMPARISON_OPERATOR_UNVERIFIED'),
                     (condition(operator='GT'), '2026-11-01', 'COMPARISON_V3_INVALID'),
                     (condition(referenceBasis='BID_DEADLINE'), 500000000, 'COMPARISON_METADATA_SOURCE_UNVERIFIED')]
            for comparison, value, code in cases:
                data = payload(comparison, value)
                raw['stages']['stage2'] = F.responded(data, second['nextModelRequest']['requestSha256'])
                out = run(raw)
                with self.subTest(profile=name, code=code):
                    self.assertEqual(out['eligibilityTree']['status'], 'INVALID')
                    self.assertIn(code, [e['code'] for e in out['eligibilityTree']['validationErrors']])
                    data['nodes'][0].update(comparison=None, requiredValue=None, reviewRequired=True)
                    raw['stages']['stage2'] = F.responded(data, second['nextModelRequest']['requestSha256'])
                    retained = run(raw)['eligibilityTree']['tree']['nodes'][0]
                    self.assertEqual(retained['condition'], data['nodes'][0]['condition'])
                    self.assertEqual(retained['referenceTime'], data['nodes'][0]['referenceTime'])
                    self.assertTrue(retained['evidenceKeys'])
                    self.assertIsNone(retained['comparison'])
                    self.assertTrue(retained['reviewRequired'])
        self.assertEqual(prepared[0][0], prepared[1][0])
        old, new = [copy.deepcopy(r[1]['request']) for r in prepared]
        self.assertTrue(new['instructions'].startswith(old['instructions']))
        old.pop('instructions'); new.pop('instructions')
        self.assertEqual(old, new)

    def test_source_bound_profile_keeps_guards_and_unstructured_condition(self):
        from .test_contract_v3 import request, payload, condition
        requests = []
        for name in ('v5.2', 'v5.3'):
            raw = request()
            spec = prompt_spec(name)
            raw['extraction'].update({k: spec[k] for k in ('profile', 'schemaVersion', 'segmentationVersion')})
            for stage in ('stage1', 'stage2'):
                raw['extraction'][stage + 'PromptVersion'] = spec[stage]['promptVersion']
            first = run(raw)
            raw['stages']['stage1'] = F.responded(F.STAGE1, first['nextModelRequest']['requestSha256'])
            second = run(raw)
            requests.append((first['nextModelRequest'], second['nextModelRequest']))
            for kind in ('anchored', 'paraphrased', 'unstructured'):
                data = payload(condition())
                node = data['nodes'][0]
                if kind == 'paraphrased':
                    node['comparison']['target'] = '유사 프로젝트 수행 경험'
                elif kind == 'unstructured':
                    node.update(comparison=None, requiredValue=None, reviewRequired=True)
                raw['stages']['stage2'] = F.responded(data, second['nextModelRequest']['requestSha256'])
                out = run(raw)
                with self.subTest(profile=name, kind=kind):
                    if kind == 'paraphrased':
                        self.assertEqual(out['eligibilityTree']['status'], 'INVALID')
                        self.assertTrue(all(not x['outcomeComplete'] for x in out['inputOutcomes']))
                    else:
                        self.assertNotEqual(out['eligibilityTree']['status'], 'INVALID')
                        actual = out['eligibilityTree']['tree']['nodes'][0]
                        self.assertEqual(actual['condition'], node['condition'])
                        self.assertEqual(actual['referenceTime'], node['referenceTime'])
                        self.assertTrue(actual['evidenceKeys'])
                        if kind == 'unstructured':
                            self.assertIsNone(actual['comparison'])
                            self.assertTrue(actual['reviewRequired'])
        self.assertEqual(requests[0][0], requests[1][0])
        old, new = [copy.deepcopy(r[1]['request']) for r in requests]
        self.assertTrue(new['instructions'].startswith(old['instructions']))
        self.assertEqual(new['max_output_tokens'], 24000)
        old.pop('instructions'); new.pop('instructions')
        self.assertEqual(old, new)
        self.assertNotEqual(requests[0][1]['requestSha256'], requests[1][1]['requestSha256'])

    def test_major3_budget_preserves_stage1_and_joint_fallback(self):
        from .test_contract_v3 import request, payload, condition
        from fastapi.testclient import TestClient
        from notice_ai.evidence_api.app import create_app
        prepared = []
        for name in ('v5.1', 'v5.2'):
            raw = request()
            spec = prompt_spec(name)
            for key in ('profile', 'schemaVersion', 'segmentationVersion'):
                raw['extraction'][key] = spec[key]
            for stage in ('stage1', 'stage2'):
                raw['extraction'][stage + 'PromptVersion'] = spec[stage]['promptVersion']
            first = run(raw)
            raw['stages']['stage1'] = F.responded(F.STAGE1, first['nextModelRequest']['requestSha256'])
            second = run(raw)
            raw['stages']['stage2'] = F.responded(payload(condition(jointPerformanceCondition=None)),
                                                second['nextModelRequest']['requestSha256'])
            final = run(raw)
            node = final['eligibilityTree']['tree']['nodes'][0]
            self.assertEqual(node['comparison']['jointPerformance'], 'OTHER')
            self.assertTrue(node['reviewRequired'])
            prepared.append((first['nextModelRequest'], second['nextModelRequest']))
            raw['stages']['stage2']['response'].update(status='incomplete', incomplete_details={'reason':'max_output_tokens'})
            self.assertEqual(run(raw)['stages']['stage2']['reason'], 'INCOMPLETE_RESPONSE')
        self.assertEqual(prepared[0][0], prepared[1][0])
        old, new = [copy.deepcopy(p[1]['request']) for p in prepared]
        self.assertEqual(old.pop('max_output_tokens'), 6000)
        self.assertEqual(new.pop('max_output_tokens'), 24000)
        self.assertEqual(old, new)
        with TestClient(create_app()) as client:
            self.assertEqual(client.get('/internal/v1/structuring/spec').json()['extraction']['profile'], 'v5.7')
            opt = client.get('/internal/v1/structuring/spec?profile=v5.2')
            self.assertEqual(opt.status_code, 200)
            self.assertEqual(opt.json()['extraction']['requiredSchemaMajor'], 3)

    def test_source_sharing_preserves_distinct_quotes_subjects_order_and_repetitions(self):
        a = {"blockId": "doc-p1-b1", "quote": "대표사는 최근 3년 내 완료 실적 5억원 이상"}
        b = {"blockId": "doc-p1-b1", "quote": "공동수급 구성원은 제외"}
        items = [{"itemKey": "x", "area": "E", "sources": [a, b, a]},
                 {"itemKey": "y", "area": "T", "sources": [a]}]
        original = copy.deepcopy(items)
        packet = pack(items)
        self.assertEqual(len(packet["sourceSegments"]), 2)
        self.assertEqual(unpack(packet), original)
        self.assertEqual(items, original)

    def test_large_repeated_source_is_lossless_and_request_is_smaller(self):
        source = {"blockId": "doc-p1-b1", "quote": "공동수급은 가능하나 대표사 실적만 인정한다. " * 40}
        items = [{"itemKey": "item" + str(i), "area": "T", "sources": [source]} for i in range(50)]
        old = stage2_request("시험 공고", [], {}, profile("v4.3"), selected_items=items)[0]
        new = stage2_request("시험 공고", [], {}, profile("v4.4"), selected_items=items)[0]
        self.assertLess(len(new["input"].encode()), len(old["input"].encode()))
        self.assertEqual(new["max_output_tokens"], 16000)
        self.assertEqual(old["max_output_tokens"], 6000)
        self.assertEqual(unpack(pack(items)), items)

    def test_recovery_stage1_bytes_and_hash_match_v43(self):
        old = run(F.secure_request(profile="v4.3"))
        new = run(F.secure_request(profile="v4.4"))
        for key in ("request", "requestSha256", "wireRequestSha256"):
            self.assertEqual(old["nextModelRequest"][key], new["nextModelRequest"][key])

    def test_incomplete_model_response_remains_partial_and_not_ready(self):
        raw = F.secure_request(profile="v4.4")
        first = run(raw)
        raw["stages"]["stage1"] = F.responded(F.STAGE1, first["nextModelRequest"]["requestSha256"])
        second = run(raw)
        raw["stages"]["stage2"] = F.responded(F.STAGE2, second["nextModelRequest"]["requestSha256"])
        raw["stages"]["stage2"]["response"].update(
            status="incomplete", incomplete_details={"reason": "max_output_tokens"})
        result = run(raw)
        self.assertEqual(result["stages"]["stage2"]["reason"], "INCOMPLETE_RESPONSE")
        self.assertTrue(all(not row["outcomeComplete"] for row in result["inputOutcomes"]))

    def test_spec_advertises_new_budget_without_changing_old_budget(self):
        self.assertEqual(prompt_spec("v4.3")["stage2"]["maxOutputTokens"], 6000)
        self.assertEqual(prompt_spec("v4.4")["stage2"]["maxOutputTokens"], 16000)

    def test_compact_sources_still_mask_personal_information(self):
        source = {"blockId": "doc-p1-b1", "quote": "문의 synthetic@example.invalid"}
        request, _ = stage2_request("시험 공고", [], {}, profile("v4.4"),
                                   selected_items=[{"itemKey": "a", "area": "T", "sources": [source]}])
        self.assertNotIn("synthetic@example.invalid", request["input"])
        self.assertIn("[PII:", request["input"])

    def test_opt_in_spec_route_keeps_default_major3(self):
        from fastapi.testclient import TestClient
        from notice_ai.evidence_api.app import create_app
        with TestClient(create_app()) as client:
            new = client.get("/internal/v1/structuring/spec?profile=v4.4")
            default = client.get("/internal/v1/structuring/spec")
        self.assertEqual(new.status_code, 200)
        self.assertEqual(new.json()["extraction"]["requiredSchemaMajor"], 2)
        self.assertEqual(default.json()["extraction"]["profile"], "v5.7")


if __name__ == "__main__":
    unittest.main()
