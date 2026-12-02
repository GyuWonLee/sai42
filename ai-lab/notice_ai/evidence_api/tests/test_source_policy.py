import copy
import unittest

from notice_ai import context
from notice_ai.evaluation_policy import analyze, point_table_scan
from . import fixtures as F
from .test_postprocess import run


def item(text):
    return {"text": text, "evidence": {"spans": [{"quote": text, "spanKey": "source-1"}]}}


class SourcePolicyTest(unittest.TestCase):
    def test_procurement_total_threshold_is_not_criterion_allocation(self):
        text = "적격심사 종합평점이 95점 이상인 자를 낙찰자로 결정한다."
        out = analyze(item(text), procurement=True)
        self.assertEqual(out['rules'][0]['kind'], 'QUALIFYING_TOTAL_THRESHOLD')
        self.assertEqual(out['rules'][0]['value'], 95)
        self.assertEqual(out['rules'][0]['spanKeys'], ['source-1'])
        self.assertNotIn('officialPoints', out['rules'][0])
        blocks = [{'blockId': 'b', 'text': text}]
        self.assertEqual(point_table_scan(blocks, procurement=True)['status'], 'NO_POINT_TABLE_SIGNAL')
        self.assertEqual(point_table_scan(blocks)['status'], 'POTENTIAL_POINT_TABLE_OR_STATEMENT')

    def test_procurement_policy_never_hides_real_or_unknown_allocations(self):
        for suffix in (' 기술능력 90점', '\n배점\n90', ' 사업이해도 20점', ' 종합평점 95점 미만'):
            blocks = [{'blockId': 'b', 'text': '종합평점 95점 이상' + suffix}]
            self.assertEqual(point_table_scan(blocks, procurement=True)['status'], 'POTENTIAL_POINT_TABLE_OR_STATEMENT')
        self.assertEqual(analyze(item('적격심사'), procurement=True)['kind'], 'UNRESOLVED')
        self.assertEqual(analyze(item('적격심사 대상이며 평가기준을 적용한다.'), procurement=True)['kind'], 'EVALUATION_PROCEDURE')

    def test_procurement_profile_preserves_both_model_requests(self):
        from .test_contract_v3 import request
        from notice_ai.evidence_api.prepare import prompt_spec
        requests = []
        for name in ('v5.4', 'v5.5'):
            raw = request(); spec = prompt_spec(name)
            raw['extraction'].update({k: spec[k] for k in ('profile', 'schemaVersion', 'segmentationVersion')})
            for stage in ('stage1', 'stage2'):
                raw['extraction'][stage + 'PromptVersion'] = spec[stage]['promptVersion']
            first = run(raw)
            raw['stages']['stage1'] = F.responded(F.STAGE1, first['nextModelRequest']['requestSha256'])
            second = run(raw)
            requests.append((first['nextModelRequest']['request'], second['nextModelRequest']['request']))
        self.assertEqual(requests[0], requests[1])

    def test_final_absence_requires_full_source_and_preserves_threshold_evidence(self):
        from .test_contract_v3 import payload
        for extra, expected in (('', 'NOT_FOUND_IN_DOCUMENT'), ('기술능력 20점', 'POINTS_NOT_PARSED')):
            docs = F.parsed_documents()
            for block in docs[0]['blocks']:
                if block['location']['page'] == 3:
                    block['text'] = '적격심사 대상이며 종합평점 95점 이상인 자를 낙찰자로 결정한다.'
            # An unselected allocation anywhere in the source must still block absence.
            docs[1]['blocks'][-1]['text'] += extra
            for doc in docs:
                F._finish(doc)
            raw = F.as_secure(F.request(profile='v5.5', docs=docs))
            raw['postprocessSchemaMajor'] = 3
            raw['extraction']['schemaVersion'] = 'notice-structure-0.2'
            first = run(raw)
            raw['stages']['stage1'] = F.responded(F.STAGE1, first['nextModelRequest']['requestSha256'])
            second = run(raw)
            data = payload(); data['nodes'][0].update(comparison=None, requiredValue=None, reviewRequired=True)
            raw['stages']['stage2'] = F.responded(data, second['nextModelRequest']['requestSha256'])
            result = run(raw)
            self.assertEqual(result['derivedStatuses']['EVALUATION_POINTS']['status'], expected)
            point = next(p for p in result['evaluationPoints'] if p.get('sourcePolicy', {}).get('rules'))
            rule = point['sourcePolicy']['rules'][0]
            self.assertEqual(rule['value'], 95)
            self.assertTrue(rule['evidenceKeys'])
            self.assertTrue(all(k in result['evidence'] for k in rule['evidenceKeys']))
            self.assertFalse(point['candidates'])

    def test_weights_are_percent_policies_and_not_official_points(self):
        result = analyze(item("기술능력평가\x01 90% / 입찰가격평가\x01 10%를 종합평가한다."))
        self.assertEqual([(r["stage"], r["value"]) for r in result["rules"]], [("TECHNICAL", 90), ("PRICE", 10)])
        self.assertTrue(all("officialPoints" not in r for r in result["rules"]))

    def test_deduction_keeps_conditions_in_source(self):
        result = analyze(item("과반수가 비방이 있다고 평가한 경우 점수에서 0.1점 감점한다."))
        self.assertEqual(result["rules"][0]["kind"], "CONDITIONAL_DEDUCTION")
        self.assertEqual(result["rules"][0]["spanKeys"], ["source-1"])

    def test_threshold_and_price_formula_are_not_table_scores(self):
        threshold = analyze(item("배점한도의\x01 85%이상인 자 중 선정한다."))
        self.assertEqual(threshold["rules"][0]["unit"], "PERCENT_OF_ALLOCATION")
        price = analyze(item("입찰가격이 예정가격의 100분의 80미만인 경우 가격점수 배점한도의 30%를 부여한다."))
        self.assertEqual(price["rules"][0]["kind"], "CONDITIONAL_PRICE_SCORE_RULE")

    def test_procedure_and_unrecognized_points_stay_distinct(self):
        self.assertEqual(analyze(item("온라인으로 기술평가를 실시하며 별도 발표는 없다."))["kind"], "EVALUATION_PROCEDURE")
        self.assertEqual(analyze(item("사업 이해도 20점, 수행계획 30점"))["kind"], "UNRESOLVED")

    def test_absence_scan_never_discards_unrecognized_point_allocations(self):
        scan = point_table_scan([{"blockId": "b", "text": "기술능력 90점, 입찰가격 10점"}])
        self.assertEqual(scan["status"], "POTENTIAL_POINT_TABLE_OR_STATEMENT")

    def test_deduction_only_does_not_invent_a_score_table(self):
        scan = point_table_scan([{"blockId": "b", "text": "해당하는 경우 0.1점\x01 감점한다."}])
        self.assertEqual(scan["status"], "NO_POINT_TABLE_SIGNAL")

    def test_deduction_from_full_score_basis_is_not_an_allocation(self):
        # 조달청 공고 문구: 만점 기준과 감점은 배점표가 아니다. 다른 점수 진술이 붙으면 여전히 막는다.
        text = "평가 종합점수(기술점수와 가격점수를 합산한 총점 100점 만점 기준)에서 5점을 감점한다."
        self.assertEqual(point_table_scan([{"blockId": "b", "text": text}])["status"], "NO_POINT_TABLE_SIGNAL")
        rule = analyze(item(text))["rules"][0]
        self.assertEqual((rule["kind"], rule["value"]), ("CONDITIONAL_DEDUCTION", 5))
        for extra in (" 기술능력 90점", " 총점 100점 중 기술 90점"):
            scan = point_table_scan([{"blockId": "b", "text": text + extra}])
            self.assertEqual(scan["status"], "POTENTIAL_POINT_TABLE_OR_STATEMENT")

    def test_price_allocation_share_is_a_conditional_rule_not_a_score(self):
        out = analyze(item("◇이 입찰은 SW사업으로 입찰가격이 사업금액의 100분의 80미만인 경우에는 가격점수 배점한도의 30%에 해당하는"))
        self.assertEqual(out["kind"], "SCORING_POLICY")
        self.assertEqual([(r["kind"], r["value"], r["unit"]) for r in out["rules"]],
                         [("CONDITIONAL_PRICE_SCORE_RULE", 30, "PERCENT_OF_ALLOCATION")])
        self.assertTrue(all("officialPoints" not in r for r in out["rules"]))

    def test_unclassified_range_is_absent_only_without_any_point_signal(self):
        from .test_contract_v3 import payload
        cases = (("제안서 평가는 수요기관이 별도로 안내한다.", "", "NOT_FOUND_IN_DOCUMENT"),
                 ("평가항목별 배점은 제안요청서에 따른다.", "", "POINTS_NOT_PARSED"),
                 ("제안서 평가는 수요기관이 별도로 안내한다.\n20", "", "POINTS_NOT_PARSED"),
                 ("제안서 평가는 수요기관이 별도로 안내한다.", "사업이해도 20점", "POINTS_NOT_PARSED"))
        for text, extra, expected in cases:
            docs = F.parsed_documents()
            for block in docs[0]['blocks']:
                if block['location']['page'] == 3:
                    block['text'] = text
            docs[1]['blocks'][-1]['text'] += extra
            for doc in docs:
                F._finish(doc)
            raw = F.as_secure(F.request(profile='v5.5', docs=docs))
            raw['postprocessSchemaMajor'] = 3
            raw['extraction']['schemaVersion'] = 'notice-structure-0.2'
            first = run(raw)
            raw['stages']['stage1'] = F.responded(F.STAGE1, first['nextModelRequest']['requestSha256'])
            second = run(raw)
            data = payload(); data['nodes'][0].update(comparison=None, requiredValue=None, reviewRequired=True)
            raw['stages']['stage2'] = F.responded(data, second['nextModelRequest']['requestSha256'])
            result = run(raw)
            with self.subTest(text=text, extra=extra):
                self.assertEqual(result['derivedStatuses']['EVALUATION_POINTS']['status'], expected)
                self.assertTrue(all(not p['candidates'] for p in result['evaluationPoints']))

    def test_table_header_with_bare_numbers_remains_a_blocking_signal(self):
        scan = point_table_scan([{"blockId": "b", "text": "평가항목\n기술능력\n배점(점)\n90\n가격\n10"}])
        self.assertEqual(scan["status"], "POTENTIAL_POINT_TABLE_OR_STATEMENT")

    def test_overview_false_hint_is_removed_but_real_eligibility_hint_remains(self):
        blocks = [{"documentId": "doc", "blockId": str(i), "text": text, "location": {}, "kind": "PARAGRAPH"}
                  for i, text in enumerate(["1.\x01 입찰개요", "공고명: 합성 공고", "2. 입찰참가자격", "자료가 확인되지 않으면 참가자격이 없다."])]
        source = {"blocks": blocks}
        old = context.coverage([], source)[1]
        new = context.coverage([], source, overview_is_not_submission=True)[1]
        self.assertEqual([h["area"] for h in old], ["S", "E"])
        self.assertEqual([h["area"] for h in new], ["E"])

    def test_profile_does_not_change_retained_model_request_bytes(self):
        old = F.secure_request(profile="v4.4")
        new = F.secure_request(profile="v4.5")
        for stage in ("stage1", "stage2"):
            a, b = run(old), run(new)
            self.assertEqual(a["nextModelRequest"]["request"], b["nextModelRequest"]["request"])
            self.assertEqual(a["nextModelRequest"]["requestSha256"], b["nextModelRequest"]["requestSha256"])
            if stage == "stage1":
                old["stages"][stage] = F.responded(F.STAGE1, a["nextModelRequest"]["requestSha256"])
                new["stages"][stage] = copy.deepcopy(old["stages"][stage])


if __name__ == "__main__":
    unittest.main()
