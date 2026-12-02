"""evaluation-points-2 (profile v5.7): wider table reading that is accepted only when the table checks out.

Shapes come from stored 2026-11-14~17 AI_POSTPROCESS responses (output/eval-points-2, offline replay).
"""
import copy
import unittest

from notice_ai import evaluation
from notice_ai.evaluation import continued_ranges, parse, parse_item


def table(item_key, rows, table_no=42, start_key=0, document='doc'):
    """rows: list of (row, {column: text})."""
    spans = []
    for row, cols in rows:
        for col, text in cols.items():
            spans.append(dict(spanKey=f'{item_key}-s{start_key + len(spans)}', documentId=document, quote=text,
                              location=dict(section='section0', table=table_no, row=row, column=col)))
    return dict(itemKey=item_key, area='V', documentId=document, evidence=dict(spans=spans))


TOTAL_FIRST = [
    (1, {0: '평가부문', 1: '평가항목', 2: '평가기준', 3: '배점'}),
    (2, {0: '총 계', 3: '30'}),
    (3, {0: '전략 및 방법론', 1: '소 계', 3: '18'}),
    (4, {1: '사업 이해도', 2: '- 사업 특성', 3: '10'}),
    (5, {1: '추진 전략', 2: '- 일정', 3: '8'}),
    (6, {0: '프로젝트 관리', 1: '소 계', 3: '12'}),
    (7, {1: '관리 방법론', 2: '- 일정관리', 3: '12'}),
]


class SubtotalGroupTest(unittest.TestCase):
    def test_subtotal_rows_head_groups_and_the_table_checks_out(self):
        result = parse_item(table('V-1', TOTAL_FIRST), True, points_v1=True, points_v2=True)
        self.assertEqual(result['status'], 'PARSED')
        groups = [(c['label'], c['officialPoints']) for c in result['candidates'] if c['role'] == 'GROUP']
        self.assertEqual(groups, [('전략 및 방법론', 18), ('프로젝트 관리', 12)])
        items = {c['label']: c['parent'] for c in result['candidates'] if c['role'] == 'ITEM'}
        self.assertEqual(items, {'사업 이해도': 'G1', '추진 전략': 'G1', '관리 방법론': 'G4'})
        self.assertTrue(all(c['result'] == 'MATCH' for c in result['checks']))

    def test_v1_keeps_the_old_result(self):
        self.assertFalse(parse_item(table('V-1', TOTAL_FIRST), True, points_v1=True)['candidates'])

    def test_a_subtotal_group_without_items_is_never_stored_as_a_leaf(self):
        # '프로젝트 관리 | 소 계 | 12' with no item row under it: the group check fails, so the table stays unparsed
        # (BE2/BE3 would otherwise read the childless group as a leaf and add it to the point sum)
        rows = TOTAL_FIRST[:6] + [(8, {0: '프로젝트 지원', 1: '소 계', 3: '0'})]
        rows[1] = (2, {0: '총 계', 3: '30'})
        self.assertFalse(parse_item(table('V-1', rows), True, points_v1=True, points_v2=True)['candidates'])
        childless = TOTAL_FIRST[:6]  # last group (12) has no items, total 30 = 18 + 12 still adds up
        self.assertFalse(parse_item(table('V-1', childless), True, points_v1=True, points_v2=True)['candidates'])

    def test_a_subtotal_that_does_not_match_its_items_stays_unparsed(self):
        rows = copy.deepcopy(TOTAL_FIRST)
        rows[2][1][3] = '19'
        rows[1][1][3] = '31'
        self.assertFalse(parse_item(table('V-1', rows), True, points_v1=True, points_v2=True)['candidates'])


class HeaderAndLineTest(unittest.TestCase):
    def test_header_spelling_is_read_only_when_checked(self):
        rows = [(0, {0: '평가항목', 1: '평가배점'}), (1, {0: '기술', 1: '90'}), (2, {0: '가격', 1: '10'}),
                (3, {0: '합계', 1: '100'})]
        self.assertEqual(parse_item(table('V-1', rows), True, points_v1=True, points_v2=True)['status'], 'PARSED')
        rows[3][1][1] = '99'
        self.assertFalse(parse_item(table('V-1', rows), True, points_v1=True, points_v2=True)['candidates'])
        rows[3][1][1] = '100'
        self.assertIsNone(evaluation._cell_tables(table('V-1', rows), True, True))  # v1 never sees the header

    def line_item(self, total):
        text = f'평가항목 평가요소\n배점\n1. 기술능력평가\n경영상태\n4\n수행실적\n6\n2. 가격평가\n입찰가격\n10\n합 계\n{total}'
        return dict(itemKey='V-1', area='V', documentId='doc',
                    evidence=dict(spans=[dict(spanKey='k1', documentId='doc', quote=text)]))

    def test_numbered_lines_before_the_total_are_labels_in_a_checked_retry(self):
        self.assertEqual(parse_item(self.line_item(20), True, points_v1=True)['status'], 'POINTS_TABLE_EMPTY')
        result = parse_item(self.line_item(20), True, points_v1=True, points_v2=True)
        self.assertEqual([c['officialPoints'] for c in result['candidates'] if c['role'] == 'ITEM'], [4, 6, 10])

    def test_retry_that_does_not_add_up_is_dropped(self):
        result = parse_item(self.line_item(21), True, points_v1=True, points_v2=True)
        self.assertEqual(result['status'], 'POINTS_TABLE_EMPTY')
        self.assertFalse(result['candidates'])


class SplitAndRepeatedTableTest(unittest.TestCase):
    def split(self):
        head = table('V-1', TOTAL_FIRST[:3])
        tail = table('V-2', TOTAL_FIRST[3:], start_key=100)
        return [head, tail]

    def test_split_table_is_read_once_in_the_range_with_its_first_rows(self):
        items = self.split()
        alone = [parse_item(i, True, points_v1=True) for i in items]
        self.assertFalse(any(r['candidates'] for r in alone))
        points = parse({'items': items}, True, points_v1=True, points_v2=True)
        self.assertEqual(points[0]['status'], 'PARSED')
        self.assertEqual(points[0]['tableMerge']['ranges'], ['V-1', 'V-2'])
        self.assertFalse(points[1]['candidates'])
        self.assertEqual(points[1]['continuedIn'], ['V-1'])
        self.assertEqual(continued_ranges(points)['V-2']['kind'], 'TABLE_CONTINUED_IN_RANGE')

    def test_split_range_with_its_own_point_lines_is_not_closed(self):
        items = self.split()
        items[1]['evidence']['spans'].append(dict(spanKey='extra', documentId='doc', quote='가격평가\n10'))
        points = parse({'items': items}, True, points_v1=True, points_v2=True)
        self.assertNotIn('continuedIn', points[1])

    def test_split_without_v2_is_unchanged(self):
        points = parse({'items': self.split()}, True, points_v1=True)
        self.assertFalse(any(p['candidates'] for p in points))

    def test_repeated_and_detail_tables_are_not_stored_twice(self):
        full = [(0, {0: '항목', 1: '배점'}), (1, {0: '금액', 1: '3'}), (2, {0: '건수', 1: '3'}),
                (3, {0: '정성', 1: '84'}), (4, {0: '가격', 1: '10'}), (5, {0: '계', 1: '100'})]
        detail = [(0, {0: '항목', 1: '배점'}), (1, {0: 'A. 금액', 1: '3'}), (2, {0: 'B. 건수', 1: '3'}),
                  (3, {0: '합 계', 1: '6'})]
        items = [table('V-1', full), table('V-2', full, start_key=50), table('V-3', detail, table_no=43, start_key=90)]
        items[1]['evidence']['spans'] = [dict(s, location=dict(s['location'])) for s in items[0]['evidence']['spans']]
        points = parse({'items': items}, True, points_v1=True, points_v2=True)
        self.assertEqual(points[0]['status'], 'PARSED')
        self.assertEqual([(p['status'], p['repeatedTable']['kind']) for p in points[1:]],
                         [('POINTS_TABLE_REPEATED', 'SAME_TABLE'), ('POINTS_TABLE_REPEATED', 'DETAIL_OF_TABLE')])
        stored = [c['officialPoints'] for p in points for c in p['candidates'] if c['role'] == 'ITEM']
        self.assertEqual(sum(stored), 100)


    def test_detail_table_before_the_full_table_still_keeps_the_full_table(self):
        # BE3 review: the 20-point detail table in an earlier range must not survive next to the 100-point table
        full = [(0, {0: '항목', 1: '배점'}), (1, {0: '금액', 1: '3'}), (2, {0: '건수', 1: '3'}),
                (3, {0: '정성', 1: '84'}), (4, {0: '가격', 1: '10'}), (5, {0: '계', 1: '100'})]
        detail = [(0, {0: '항목', 1: '배점'}), (1, {0: 'A. 금액', 1: '3'}), (2, {0: 'B. 건수', 1: '3'}),
                  (3, {0: '합 계', 1: '6'})]
        items = [table('V-1', detail, table_no=43), table('V-2', full, start_key=50)]
        points = parse({'items': items}, True, points_v1=True, points_v2=True)
        self.assertEqual((points[0]['status'], points[0]['repeatedTable']['ownerItemKey']),
                         ('POINTS_TABLE_REPEATED', 'V-2'))
        self.assertEqual(points[1]['status'], 'PARSED')
        stored = [c['officialPoints'] for p in points for c in p['candidates'] if c['role'] == 'ITEM']
        self.assertEqual(sum(stored), 100)


class FullAllocationTest(unittest.TestCase):
    def test_other_ranges_close_only_when_checked_tables_total_100(self):
        full = [(0, {0: '항목', 1: '배점'}), (1, {0: '기술', 1: '90'}), (2, {0: '가격', 1: '10'}),
                (3, {0: '합계', 1: '100'})]
        prose = dict(itemKey='V-2', area='V', documentId='doc',
                     evidence=dict(spans=[dict(spanKey='p', documentId='doc', quote='평가는 협상에 의한 계약 기준을 따른다.')]))
        points = parse({'items': [table('V-1', full), prose]}, True, points_v1=True, points_v2=True)
        self.assertEqual(continued_ranges(points)['V-2']['kind'], 'COVERED_BY_FULL_ALLOCATION')
        tech_only = [(0, {0: '항목', 1: '배점'}), (1, {0: '기술', 1: '90'}), (2, {0: '합계', 1: '90'})]
        points = parse({'items': [table('V-1', tech_only), prose]}, True, points_v1=True, points_v2=True)
        self.assertEqual(continued_ranges(points), {})


class DeclaredPriceTest(unittest.TestCase):
    TECH = [(0, {0: '항목', 1: '배점'}), (1, {0: '사업이해도', 1: '50'}), (2, {0: '수행계획', 1: '40'}),
            (3, {0: '합계', 1: '90'})]

    def prose(self, key, text):
        return dict(itemKey=key, area='V', documentId='doc',
                    evidence=dict(spans=[dict(spanKey=f'{key}-p', documentId='doc', quote=text)]))

    def run_with(self, *texts):
        items = [table('V-1', self.TECH)] + [self.prose(f'V-{i + 2}', t) for i, t in enumerate(texts)]
        return parse({'items': items}, True, points_v1=True, points_v2=True)

    def leaves(self, points):
        return [(c['label'], c['officialPoints']) for p in points for c in p['candidates'] if c['role'] == 'ITEM']

    def test_stated_technical_and_price_points_add_a_price_leaf(self):
        points = self.run_with('제안서에 대한 기술평가(90점)와 가격평가(10점)에 대한 종합평가',
                               '종합평가점수(100%) = 기술능력평가(90%) + 입찰가격평가(10%)')
        self.assertEqual(sum(v for _, v in self.leaves(points)), 100)
        price = [c for p in points for c in p['candidates'] if c.get('source') == 'DECLARED_PRICE_STATEMENT']
        self.assertEqual([(c['label'], c['officialPoints'], c['spanKeys']) for c in price], [('가격평가', 10, ['V-2-p'])])
        self.assertEqual(points[1]['status'], 'PRICE_DECLARED')
        self.assertEqual(set(continued_ranges(points)), {'V-3'})

    def test_no_statement_or_only_one_number_adds_nothing(self):
        for text in ('가격평가는 조달청 나라장터에서 실시한다.', '가격평가(10점)는 나라장터에서 실시한다.'):
            points = self.run_with(text)
            self.assertEqual(sum(v for _, v in self.leaves(points)), 90)
            self.assertEqual(continued_ranges(points), {})

    def test_statements_that_disagree_add_nothing(self):
        points = self.run_with('기술평가(90점)와 가격평가(10점)', '기술능력 80%와 입찰가격 20%의 비중')
        self.assertEqual(sum(v for _, v in self.leaves(points)), 90)

    def test_unchecked_score_scale_is_dropped_once_the_notice_totals_100(self):
        scale = dict(itemKey='V-9', area='V', documentId='doc', evidence=dict(spans=[dict(
            spanKey='s', documentId='doc', quote='신용평가등급\n배점\nA 이상\n2\nBBB\n1.9\nBB\n1.8')]))
        items = [table('V-1', self.TECH), self.prose('V-2', '기술평가(90점)와 가격평가(10점)'), scale]
        self.assertTrue(parse_item(scale, True, points_v1=True)['candidates'])  # v1 reads it as allocations
        points = parse({'items': items}, True, points_v1=True, points_v2=True)
        self.assertEqual(points[2]['status'], 'POINTS_TABLE_UNCHECKED')
        self.assertEqual(sum(v for _, v in self.leaves(points)), 100)


if __name__ == '__main__':
    unittest.main()
