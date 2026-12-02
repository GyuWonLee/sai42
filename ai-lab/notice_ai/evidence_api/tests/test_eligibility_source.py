import copy
import unittest

from notice_ai import eligibility_source, stage1, stage2
from notice_ai.evidence_api import source
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from . import fixtures as F
from .test_postprocess import run


class EligibilitySourceTest(unittest.TestCase):
    def test_partial_selection_expands_section_without_mutating_retained_response(self):
        req = PostprocessRequest.model_validate(F.secure_request(profile='v4.6'))
        view = source.build(req, source.check_extraction(req))
        import json
        restored = stage1.interpret(json.dumps({'items': []}), view['source_map'], view['documents'], ['E'])
        before = copy.deepcopy(restored)
        expanded = eligibility_source.expand(restored, view['source_map'], view['documents'])
        self.assertEqual(restored, before)
        supplementary = [i for i in expanded['items'] if i.get('selectionSource')]
        self.assertTrue(supplementary)
        quotes = {b['blockId']: b['text'] for b in view['source_map']['blocks']}
        for i in supplementary:
            self.assertTrue(i['reviewRequired'])
            for span in i['evidence']['spans']:
                self.assertEqual(span['quote'], quotes[span['blockId']])
                self.assertNotIn('계약 체결 후', span['quote'])

    def test_exclusion_split_across_blocks_requires_all_clause_evidence(self):
        blocks = {'a': {'documentId': 'd', 'quote': '○ 시스템 자료를 확인한다.'},
                  'b': {'documentId': 'd', 'quote': '다만 확인되지 않을 경우 참가자격이 없습니다.'}}
        partial = {'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['a']}]}}
        self.assertEqual(eligibility_source.check_exclusion_evidence(partial, blocks), ['b'])
        self.assertEqual(partial['status'], 'INVALID')
        complete = {'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['a', 'b']}]}}
        self.assertEqual(eligibility_source.check_exclusion_evidence(complete, blocks), [])

    def test_control_prefixed_markers_do_not_attach_headings_to_exclusions(self):
        blocks = {'heading': {'documentId': 'd', 'quote': '※\x01 안내'},
                  'subheading': {'documentId': 'd', 'quote': '◐\x01 등록 조건'},
                  'a': {'documentId': 'd', 'quote': '\x01 - 시스템 자료를 확인한다.'},
                  'b': {'documentId': 'd', 'quote': '확인되지 않으면 참가자격이 없습니다.'}}
        tree = {'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['a', 'b']}]}}
        before = copy.deepcopy(blocks)
        self.assertEqual(eligibility_source.check_exclusion_evidence(tree, blocks), [])
        self.assertEqual(blocks, before)
        tree['tree']['nodes'][0]['sourceBlockIds'] = ['a']
        self.assertEqual(eligibility_source.check_exclusion_evidence(tree, blocks), ['b'])

    def test_circled_items_are_separate_clauses_only_with_exclusion_clause_2(self):
        # Paid v5.7 sample 2026-11-15: ⑤ was cited, but ④⑥⑦ were merged into the same clause and blocked the tree.
        blocks = {'b1': {'documentId': 'd', 'quote': '④ 이 제안과 관련된 모든 비용은 제안업체가 부담하여야 하며, 평가 결과는'},
                  'b2': {'documentId': 'd', 'quote': '공개하지 않음'},
                  'b3': {'documentId': 'd', 'quote': '⑤ 입찰공고일 기준으로 부도 또는 파산상태이거나 부정당업체로'},
                  'b4': {'documentId': 'd', 'quote': '제재를 받은 업체는 이 건 입찰에 참가할 수 없음'},
                  'b5': {'documentId': 'd', 'quote': '⑥ 비리·불공정행위가 있는 경우 신고할 수'},
                  'b6': {'documentId': 'd', 'quote': '있음'}}
        cited = {'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['b3', 'b4']}]}}
        legacy = copy.deepcopy(cited)
        self.assertEqual(eligibility_source.check_exclusion_evidence(legacy, blocks), ['b1', 'b2', 'b5', 'b6'])
        self.assertEqual(eligibility_source.check_exclusion_evidence(cited, blocks, circled_markers=True), [])
        self.assertNotIn('status', cited)
        missing = {'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['b3']}]}}
        self.assertEqual(eligibility_source.check_exclusion_evidence(missing, blocks, circled_markers=True), ['b4'])
        self.assertEqual(missing['status'], 'INVALID')

    def test_parenthesised_markers_split_clauses_with_exclusion_clause_2(self):
        for marker in ('(1)', '( 2 )', '(가)', '나)', '㉠'):
            blocks = {'a': {'documentId': 'd', 'quote': marker + ' 제안서는 한글로 작성한다.'},
                      'b': {'documentId': 'd', 'quote': marker + ' 부정당업자는 참가할 수 없음'}}
            tree = {'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['b']}]}}
            self.assertEqual(eligibility_source.check_exclusion_evidence(tree, blocks, circled_markers=True), [], marker)

    def test_lead_in_is_represented_by_its_cited_items_with_exclusion_clause_3(self):
        # Paid v5.7 retry 2026-11-15 (01a1db38-288e): items cited, only the lead-in line was flagged.
        blocks = {'h': {'documentId': 'd', 'quote': '◐ 다음 중 어느 하나에 해당하는 자는 입찰참가자격이 없음'},
                  'a': {'documentId': 'd', 'quote': '- 부정당업자로 입찰참가자격 제한을 받고 있는 자'},
                  'b': {'documentId': 'd', 'quote': '- 국세 체납자'}}
        tree = {'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['a']}, {'kind': 'CONDITION', 'sourceBlockIds': ['b']}]}}
        self.assertEqual(eligibility_source.check_exclusion_evidence(copy.deepcopy(tree), blocks, circled_markers=True), ['h'])
        self.assertEqual(eligibility_source.check_exclusion_evidence(tree, blocks, circled_markers=True,
                                                                     lead_in_and_tail=True), [])
        empty = {'tree': {'nodes': []}}  # no items cited: the lead-in still fails
        self.assertEqual(eligibility_source.check_exclusion_evidence(empty, blocks, circled_markers=True,
                                                                     lead_in_and_tail=True), ['h'])

    def test_trailing_pledge_sentence_is_not_required_with_exclusion_clause_3(self):
        # Paid v5.7 retry 2026-11-15 (01a1d94a-d9e3): ③ cited up to "참여할 수 없습니다", pledge lines after it flagged.
        blocks = {'c1': {'documentId': 'd', 'quote': '③「국가계약법」제27조의5에 따라 조세포탈 등을 한 자로서 유죄판결이'},
                  'c2': {'documentId': 'd', 'quote': '확정된 날부터 2년이 지나지 아니한 자는 입찰에 참여할 수 없습니다. 입찰자는'},
                  'c3': {'documentId': 'd', 'quote': '서약서를 입찰 시 제출하여야 합니다.'}}
        cited = {'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['c1', 'c2']}]}}
        self.assertEqual(eligibility_source.check_exclusion_evidence(copy.deepcopy(cited), blocks, circled_markers=True), ['c3'])
        self.assertEqual(eligibility_source.check_exclusion_evidence(cited, blocks, circled_markers=True,
                                                                     lead_in_and_tail=True), [])
        partial = {'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['c1']}]}}
        self.assertEqual(eligibility_source.check_exclusion_evidence(partial, blocks, circled_markers=True,
                                                                     lead_in_and_tail=True), ['c2'])

    def test_uncited_exclusion_is_an_open_issue_with_exclusion_clause_4(self):
        # 2026-11-17: 45 of 57 unadopted notices were held only by this check; the tree itself was usable.
        blocks = {'a': {'documentId': 'd', 'quote': '○ 소프트웨어사업자로 등록한 자'},
                  'x': {'documentId': 'd', 'quote': '○ 부정당업자로 입찰참가자격 제한을 받고 있는 자는 참가할 수 없음'}}
        tree = {'status': 'REVIEW_REQUIRED', 'localIssues': [], 'issueCheck': {'localOpenIssues': 0},
                'tree': {'nodes': [{'kind': 'CONDITION', 'sourceBlockIds': ['a']}]}}
        legacy = copy.deepcopy(tree)
        self.assertEqual(eligibility_source.check_exclusion_evidence(legacy, blocks, circled_markers=True,
                                                                     lead_in_and_tail=True), ['x'])
        self.assertEqual((legacy['status'], legacy['validationErrors'][0]['code']), ('INVALID', 'EXCLUSION_CLAUSE_NOT_REPRESENTED'))
        self.assertEqual(eligibility_source.check_exclusion_evidence(tree, blocks, circled_markers=True,
                                                                     lead_in_and_tail=True, as_open_issue=True), ['x'])
        self.assertEqual(tree['status'], 'REVIEW_REQUIRED')
        self.assertNotIn('validationErrors', tree)
        self.assertEqual([(i['code'], i['status'], i['blockIds']) for i in tree['localIssues']],
                         [('EXCLUSION_CLAUSE_NOT_REPRESENTED', 'OPEN', ['x'])])
        self.assertEqual(tree['issueCheck']['localOpenIssues'], 1)

    def test_tree_without_cited_conditions_still_fails_with_exclusion_clause_4(self):
        blocks = {'x': {'documentId': 'd', 'quote': '○ 부정당업자는 입찰에 참가할 수 없음'}}
        empty = {'status': 'REVIEW_REQUIRED', 'tree': {'nodes': []}}
        eligibility_source.check_exclusion_evidence(empty, blocks, circled_markers=True, lead_in_and_tail=True,
                                                    as_open_issue=True)
        self.assertEqual(empty['status'], 'INVALID')
        self.assertEqual(empty['validationErrors'][0]['code'], 'EXCLUSION_CLAUSE_NOT_REPRESENTED')

    def test_stage1_reusable_stage2_changes_with_versioned_source_expansion(self):
        old, new = F.secure_request(profile='v4.4'), F.secure_request(profile='v4.6')
        a, b = run(old), run(new)
        self.assertEqual(a['nextModelRequest']['requestSha256'], b['nextModelRequest']['requestSha256'])
        old['stages']['stage1'] = F.responded(F.STAGE1, a['nextModelRequest']['requestSha256'])
        new['stages']['stage1'] = copy.deepcopy(old['stages']['stage1'])
        a, b = run(old), run(new)
        self.assertNotEqual(a['nextModelRequest']['requestSha256'], b['nextModelRequest']['requestSha256'])
        self.assertEqual(b['nextModelRequest']['stage'], 'stage2')

    def test_fully_selected_sections_do_not_add_duplicate_items(self):
        req = PostprocessRequest.model_validate(F.secure_request(profile='v4.6'))
        view = source.build(req, source.check_extraction(req))
        import json
        restored = stage1.interpret(json.dumps(F.STAGE1), view['source_map'], view['documents'], req.requestedAreas)
        expanded = eligibility_source.expand(restored, view['source_map'], view['documents'])
        twice = eligibility_source.expand(expanded, view['source_map'], view['documents'])
        self.assertEqual(expanded, twice)
