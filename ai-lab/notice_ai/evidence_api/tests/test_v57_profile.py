"""v5.7 = v5.6 + eligibility-section source expansion + false-heading filter; synthetic only."""
import copy
import json
import unittest

from notice_ai import context, eligibility_source, stage1
from notice_ai.prompts import profile, V46_ELIGIBILITY_SOURCE
from notice_ai.evidence_api import source
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from . import fixtures as F
from .test_postprocess import run


def major3(name):
    raw = F.secure_request(profile=name)
    raw['postprocessSchemaMajor'] = 3
    raw['extraction']['schemaVersion'] = 'notice-structure-0.2'
    return raw


def smap(*texts):
    return {'blocks': [{'blockId': f'b{i}', 'documentId': 'd', 'text': t} for i, t in enumerate(texts)]}


class V57Profile(unittest.TestCase):
    def test_v56_identity_is_unchanged_and_v57_only_adds_section_expansion(self):
        old, new = profile('v5.6'), profile('v5.7')
        self.assertEqual(old['stage1PromptVersion'], 'v5.6-s1-b8f2f9bc2ff7')
        self.assertEqual(old['stage2PromptVersion'], 'v5.6-s2-1bece98d874a')
        self.assertIsNone(old.get('eligibilitySourceVersion'))
        self.assertEqual(new['stage1Instructions'], old['stage1Instructions'])
        self.assertEqual(new['stage2Instructions'], old['stage2Instructions'] + V46_ELIGIBILITY_SOURCE)
        self.assertEqual((new['eligibilitySourceVersion'], new['headingFilterVersion']),
                         ('eligibility-section-1', 'heading-filter-1'))
        self.assertEqual(new['requiredSchemaMajor'], 3)
        self.assertEqual(new['exclusionClauseVersion'], 'exclusion-clause-4')
        self.assertIsNone(old.get('exclusionClauseVersion'))

    def test_false_headings(self):
        for text in ('Ⅳ 입찰 참가자격 및 제안서 평가 방법 \t32', 'Ⅳ 입찰 참가자격 및 제안서 평가 방법 ··········',
                     '2. 입찰참가자격 ………… 5', '26.11.19.(목) 18:00까지 입찰참가자격등록 및',
                     'Ⅱ 입찰 참가자격 · · · · 32', 'Ⅱ 입찰 참가자격 ⋯⋯⋯ 32', 'Ⅱ 입찰 참가자격 ․․․․ 32', '26. 11. 19. 마감'):
            self.assertTrue(context.false_heading(text), text)
        for text in ('3. 입찰참가자격', '3.\x01 입찰참가자격', 'Ⅳ 입찰 참가자격', '12. 기타 사항', '가. 참가자격',
                     # review A-1: a heading that starts with a number is not a date
                     '1. 2026년 입찰 일정', '2. 2단계 평가 방법', '3. 3개년 사업수행실적', '5. 5년 이내 실적',
                     '1. 1차 평가', 'Ⅳ. 입찰참가자격'):
            self.assertFalse(context.false_heading(text), text)

    def test_numbered_heading_starting_with_a_number_keeps_its_section(self):
        m = smap('1. 사업개요', '본문', '2. 입찰 참가자격', '가. 소프트웨어사업자 등록', '3. 3개년 사업수행실적 평가',
                 '배점 30점', '4. 제출서류')
        filtered, _ = context.index_blocks(m, skip_false_headings=True)
        self.assertEqual(filtered['b4']['headingLevel'], 1)
        self.assertNotEqual(filtered['b5']['context'], context.ELIG)

    def test_toc_before_body_no_longer_hides_the_real_section(self):
        m = smap('Ⅰ 사업 개요 ········ 1', 'Ⅱ 입찰 참가자격 ········ 3', 'Ⅰ 사업 개요', '본문', 'Ⅱ 입찰 참가자격',
                 '소프트웨어사업자로 등록한 자', 'Ⅲ 제안서 평가')
        legacy, _ = context.index_blocks(m)
        filtered, _ = context.index_blocks(m, skip_false_headings=True)
        self.assertIsNone(legacy['b4']['headingLevel'])  # real heading rejected as a numbering restart
        self.assertEqual(filtered['b4']['headingLevel'], 0)
        self.assertIsNone(filtered['b1']['headingLevel'])
        self.assertEqual(filtered['b5']['context'], context.ELIG)

    def test_date_sentence_does_not_split_the_eligibility_section(self):
        m = smap('3. 입찰참가자격', '가. 소프트웨어사업자로 등록한 자', '26.11.19.(목) 18:00까지 입찰참가자격등록 및',
                 '나. 중소기업자일 것', '4. 제안서 제출')
        legacy, _ = context.index_blocks(m)
        filtered, _ = context.index_blocks(m, skip_false_headings=True)
        self.assertEqual(legacy['b2']['headingLevel'], 1)
        self.assertIsNone(filtered['b2']['headingLevel'])
        self.assertEqual(filtered['b3']['context'], context.ELIG)

    def test_v57_expands_the_eligibility_section_for_stage2(self):
        req = PostprocessRequest.model_validate(major3('v5.7'))
        view = source.build(req, source.check_extraction(req))
        restored = stage1.interpret(json.dumps({'items': []}), view['source_map'], view['documents'], ['E'])
        expanded = eligibility_source.expand(restored, view['source_map'], view['documents'], skip_false_headings=True)
        self.assertTrue([i for i in expanded['items'] if i.get('selectionSource') == 'LOCAL_ELIGIBILITY_SECTION'])

    def test_stage1_request_is_shared_and_stage2_request_changes(self):
        old, new = major3('v5.6'), major3('v5.7')
        a, b = run(old), run(new)
        self.assertEqual(a['nextModelRequest']['stage'], 'stage1')
        old['stages']['stage1'] = F.responded(F.STAGE1, a['nextModelRequest']['requestSha256'])
        new['stages']['stage1'] = F.responded(F.STAGE1, b['nextModelRequest']['requestSha256'])
        a, b = run(old), run(new)
        self.assertEqual((a['nextModelRequest']['stage'], b['nextModelRequest']['stage']), ('stage2', 'stage2'))
        self.assertNotEqual(a['nextModelRequest']['requestSha256'], b['nextModelRequest']['requestSha256'])

    def test_v56_output_is_unchanged_by_the_filter(self):
        raw = major3('v5.6')
        first, again = run(copy.deepcopy(raw)), run(copy.deepcopy(raw))
        first.pop('timing', None), again.pop('timing', None)
        self.assertEqual(again, first)
        self.assertNotIn('headingFilterVersion', json.dumps(first['versions']))
        self.assertNotIn('exclusionClauseVersion', json.dumps(first['versions']))


if __name__ == '__main__':
    unittest.main()
