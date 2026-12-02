import copy
import unittest

from notice_ai.evaluation import parse_item
from notice_ai.evaluation_policy import analyze, resolved_policy_range


class CellPointTableTest(unittest.TestCase):
    def fixture(self):
        spans = []

        def cell(row, column, text, table=8, document='doc'):
            spans.append(dict(spanKey=f's{len(spans)}', documentId=document, quote=text,
                              location=dict(section='section0', table=table, row=row, column=column)))

        cell(0, 0, '평가항목')
        cell(0, 5, '배　점')
        cell(1, 0, '기술능력\n평가\n(80점)')
        cell(1, 1, 'Ⅰ. 일반부문\n(10점)')
        cell(1, 2, '1. 일반현황\n- 조직 및 인원')
        cell(1, 5, '2')
        cell(2, 2, '2. 재무구조 및 신용도')
        cell(2, 5, '3')
        cell(1, 3, '2.8', table=9)  # Nested credit-rating bands are not allocations.
        cell(3, 2, '3. 수행실적')
        cell(3, 5, '5')
        cell(4, 1, 'Ⅱ. 제안내용\n(70)')
        cell(4, 2, '기획 및 운영')
        cell(4, 5, '70')
        cell(5, 0, '입찰가격\n평가\n(20점)')
        cell(5, 2, '제안금액')
        cell(5, 5, '20')
        cell(6, 0, '합   계')
        cell(6, 5, '100')
        return dict(itemKey='V-1', documentId='doc', evidence=dict(spans=spans))

    def test_numbered_criteria_and_nested_groups_preserve_official_allocations(self):
        result = parse_item(self.fixture(), True)
        self.assertEqual(result['status'], 'PARSED')
        self.assertEqual([c['officialPoints'] for c in result['candidates'] if c['role'] == 'ITEM'],
                         [2, 3, 5, 70, 20])
        self.assertEqual([c['officialPoints'] for c in result['candidates'] if c['role'] == 'GROUP'],
                         [80, 10, 70, 20])
        self.assertTrue(all(c['result'] == 'MATCH' for c in result['checks']))
        self.assertEqual(result['checks'][-1]['sum'], 100)

    def test_inner_rating_table_is_never_an_official_allocation_or_its_evidence(self):
        item = self.fixture()
        nested = {s['spanKey'] for s in item['evidence']['spans'] if s['location']['table'] == 9}
        result = parse_item(item, True)
        self.assertFalse(nested & {s for c in result['candidates'] for s in c['spanKeys']})
        self.assertNotIn(2.8, [c['officialPoints'] for c in result['candidates']])

    def test_mismatching_group_or_total_stays_unparsed(self):
        for text in ('기술능력\n평가\n(81점)', '기술능력\n평가\n(80점)'):
            item = self.fixture()
            item['evidence']['spans'][2]['quote'] = text
            if text.endswith('(80점)'):
                item['evidence']['spans'][-1]['quote'] = '101'
            self.assertFalse(parse_item(item, True)['candidates'])

    def test_missing_total_or_ambiguous_allocation_is_not_guessed(self):
        item = self.fixture()
        item['evidence']['spans'].pop()
        self.assertFalse(parse_item(item, True)['candidates'])
        item = self.fixture()
        item['evidence']['spans'][5]['quote'] = '2~3'
        self.assertFalse(parse_item(item, True)['candidates'])

    def test_table_identity_includes_document_and_section(self):
        item = self.fixture()
        other = copy.deepcopy(item['evidence']['spans'][5])
        other.update(documentId='other', spanKey='other', quote='999')
        item['evidence']['spans'].append(other)
        self.assertEqual(parse_item(item, True)['checks'][-1]['sum'], 100)

    def test_does_not_mutate_selected_source_and_keeps_review_required(self):
        item = self.fixture()
        before = copy.deepcopy(item)
        self.assertTrue(parse_item(item, True)['reviewRequired'])
        self.assertEqual(item, before)

    def test_legacy_text_only_ranges_keep_existing_parser(self):
        item = dict(itemKey='v', evidence=dict(spans=[dict(spanKey='s', quote='배점\n과업\n30')]))
        self.assertEqual(parse_item(item, True)['candidates'][0]['officialPoints'], 30)


class ParsedTablePolicyTest(unittest.TestCase):
    def policy(self, *texts):
        item = dict(text='\n'.join(texts), evidence=dict(spans=[
            dict(spanKey=f's{i}', blockId=f'b{i}', quote=text) for i, text in enumerate(texts)]))
        return item, dict(candidates=[], sourcePolicy=analyze(item))

    def test_inline_totals_must_match_explicit_parsed_stage_totals(self):
        item, point = self.policy('기술능력평가 점수 80점과 입찰가격평가 점수 20점으로 한다.')
        self.assertTrue(resolved_policy_range(item, point, {('TECHNICAL', 80), ('PRICE', 20)}))
        self.assertFalse(resolved_policy_range(item, point, {('TECHNICAL', 90), ('PRICE', 10)}))
        self.assertFalse(resolved_policy_range(item, point, set()))

    def test_selected_pdf_line_wraps_keep_literal_stage_identity(self):
        item, point = self.policy('온라인 평가: 기술평가 80점, 입찰가격평', '가 20점으로 평가한다.')
        self.assertTrue(resolved_policy_range(item, point, {('TECHNICAL', 80), ('PRICE', 20)}))

    def test_conditional_zero_remains_policy_not_company_score(self):
        item, point = self.policy('배점한도의 85% 이상인 자 중 그 미만인 자는 입찰가격평가 점수를 0점으로 처리한다.')
        self.assertTrue(resolved_policy_range(item, point, {('TECHNICAL', 80)}))
        rule = next(r for r in point['sourcePolicy']['rules'] if r['kind'] == 'CONDITIONAL_ZERO_SCORE')
        self.assertTrue(rule['conditionsPreservedInSource'])
        self.assertFalse(point['candidates'])
        self.assertFalse(point['sourcePolicy']['officialPointsInferred'])

    def test_unresolved_positive_allocation_and_table_header_still_block(self):
        for text in ('온라인 평가: 기술능력 20점', '온라인 평가\n배　점',
                     '온라인 평가: 미제출 추가항목 5점은 제외하고 0점을 부여한다.'):
            item, point = self.policy(text)
            self.assertFalse(resolved_policy_range(item, point, {('TECHNICAL', 80), ('PRICE', 20)}))
