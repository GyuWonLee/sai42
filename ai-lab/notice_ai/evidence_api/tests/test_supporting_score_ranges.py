import copy
import unittest
from notice_ai.evaluation_ranges import resolve


class SupportingScoreRangeTest(unittest.TestCase):
    def fixture(self):
        spans = []

        def source(text, paragraph, table=None, row=None, column=None):
            s = dict(spanKey=f's{len(spans)}', blockId=f'b{len(spans)}', documentId='doc', quote=text,
                     location=dict(section='s', paragraph=paragraph, table=table, row=row, column=column))
            spans.append(s)
            return s

        source('공식 배점표', 1, 1, 0, 0)
        allocation = dict(itemKey='main', evidence=dict(spans=spans[:]))
        candidates = [dict(role='GROUP', label='기술능력평가', officialPoints=90, parent=None, spanKeys=['s0']),
                      dict(role='GROUP', label='입찰가격평가', officialPoints=10, parent=None, spanKeys=['s0']),
                      dict(role='ITEM', label='수행실적', officialPoints=20, parent='tech', spanKeys=['s0']),
                      dict(role='TOTAL', label='합계', officialPoints=100, parent=None, spanKeys=['s0'])]
        main = dict(itemKey='main', candidates=candidates, checks=[dict(result='MATCH')])
        start = len(spans)
        source('수행실적(20점): 최근 3년간 완료 실적의 증빙으로 평가', 10)
        source('구분', 11, 2, 0, 0)
        source('1건 이하', 12, 2, 0, 1)
        source('15건 이상', 13, 2, 0, 2)
        source('평점', 14, 2, 1, 0)
        source('14점', 15, 2, 1, 1)
        source('20점', 16, 2, 1, 2)
        source('증빙 없는 실적은 인정하지 않음', 17, 2, 2, 0)
        lookup = dict(itemKey='lookup', evidence=dict(spans=spans[start:]))
        point = dict(itemKey='lookup', candidates=[], checks=[], sourcePolicy=dict(kind='UNRESOLVED', rules=[]))
        return [allocation, lookup], [main, point]

    def test_rating_table_is_policy_and_never_adds_allocation_or_company_score(self):
        items, points = self.fixture()
        before_items, before_candidates = copy.deepcopy(items), copy.deepcopy(points[0])
        self.assertEqual(resolve(items, points), {'lookup'})
        self.assertEqual(items, before_items)
        self.assertEqual(points[0], before_candidates)
        self.assertFalse(points[1]['candidates'])
        policy = points[1]['sourcePolicy']
        self.assertFalse(policy['officialPointsInferred'])
        self.assertTrue(policy['reviewRequired'])
        self.assertEqual(policy['rules'][0]['cap'], 20)

    def test_wrong_cap_excess_score_unknown_score_and_missing_header_remain_unresolved(self):
        for index, text in ((0, '수행실적(30점)'), (6, '21점'), (5, '미정'), (4, '알 수 없는 점수')):
            items, points = self.fixture()
            items[1]['evidence']['spans'][index]['quote'] = text
            self.assertNotIn('lookup', resolve(items, points))

    def test_conflicting_allocations_or_failed_main_total_cannot_resolve_policy(self):
        for conflict in (True, False):
            items, points = self.fixture()
            if conflict:
                points[0]['candidates'].append(dict(points[0]['candidates'][0], officialPoints=80))
            else:
                points[0]['checks'][0]['result'] = 'MISMATCH'
            self.assertFalse(resolve(items, points))

    def test_unknown_positive_point_statement_is_retained_even_next_to_valid_lookup(self):
        items, points = self.fixture()
        extra = copy.deepcopy(items[1]['evidence']['spans'][-1])
        extra.update(spanKey='extra', blockId='extra', quote='추가 평가항목 5점')
        extra['location'].update(table=None, row=None, column=None, paragraph=18)
        items[1]['evidence']['spans'].append(extra)
        self.assertNotIn('lookup', resolve(items, points))

    def test_threshold_arithmetic_and_stage_cap_must_both_match(self):
        for cap, result, accepted in ((90, 76.5, True), (90, 76.6, False), (80, 68, False)):
            items, points = self.fixture()
            span = copy.deepcopy(items[1]['evidence']['spans'][0])
            span['quote'] = f'기술능력평가 점수가 기술능력평가분야 배점한도({cap}점)의 85%({result}점) 이상인 자'
            items[1]['evidence']['spans'] = [span]
            self.assertEqual('lookup' in resolve(items, points), accepted)

    def test_summary_totals_are_checked_against_main_table_without_duplicate_points(self):
        for value, accepted in (('90점', True), ('80점', False)):
            items, points = self.fixture()
            template = items[1]['evidence']['spans'][0]
            values = [(0, 0, '구분'), (0, 1, '배점'), (1, 0, '기술능력평가'), (1, 1, value),
                      (2, 0, '입찰가격평가'), (2, 1, '10점'), (3, 0, '합계'), (3, 1, '100점')]
            spans = []
            for index, (row, col, text) in enumerate(values):
                s = copy.deepcopy(template)
                s.update(spanKey=f't{index}', blockId=f't{index}', quote=text)
                s['location'].update(table=3, row=row, column=col, paragraph=20+index)
                spans.append(s)
            items[1]['evidence']['spans'] = spans
            self.assertEqual('lookup' in resolve(items, points), accepted)
            self.assertFalse(points[1]['candidates'])

    def test_document_boundary_prevents_linking_unrelated_table_to_cap(self):
        items, points = self.fixture()
        items[1]['evidence']['spans'][0]['documentId'] = 'other'
        self.assertNotIn('lookup', resolve(items, points))

    def test_bare_numbers_in_unsupported_score_table_are_not_silently_resolved(self):
        items, points = self.fixture()
        spans = items[1]['evidence']['spans']
        spans[0]['quote'] = '수행실적 증빙으로 평가'
        spans[5]['quote'], spans[6]['quote'] = '14', '20'
        self.assertNotIn('lookup', resolve(items, points))

    def test_vertical_rating_column_keeps_administrative_deduction_row_separate(self):
        items, points = self.fixture()
        source = copy.deepcopy(items[1]['evidence']['spans'][0])
        spans = [source]
        values = [(0, 0, '등급'), (0, 1, '평점(점)'), (1, 0, 'A'), (1, 1, '20.0'),
                  (2, 0, 'B'), (2, 1, '14.0'), (3, 0, '행정처분'), (3, 1, '-')]
        for index, (row, col, text) in enumerate(values):
            span = copy.deepcopy(source)
            span.update(spanKey=f'v{index}', blockId=f'v{index}', quote=text)
            span['location'].update(table=4, row=row, column=col, paragraph=20+index)
            spans.append(span)
        items[1]['evidence']['spans'] = spans
        self.assertIn('lookup', resolve(items, points))
        self.assertFalse(points[1]['candidates'])
        self.assertFalse(points[1]['sourcePolicy']['officialPointsInferred'])

    def test_allocation_without_explicit_total_cannot_resolve_supporting_table(self):
        items, points = self.fixture()
        points[0]['candidates'].pop()
        self.assertNotIn('lookup', resolve(items, points))
