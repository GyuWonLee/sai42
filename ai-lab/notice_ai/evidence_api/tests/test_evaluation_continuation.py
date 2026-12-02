import copy
import unittest
from notice_ai import context


class EvaluationContinuationTest(unittest.TestCase):
    def fixture(self):
        texts = ['5. 낙찰자 결정방법', '정정개찰 또는 입찰', '취소 할 수 있습니다.',
                 '낙찰예정자가 없으면 재입찰합니다.', '6. 참가자격', '허가를 받아야 합니다.']
        blocks = [dict(blockId=str(i), documentId='doc', text=t) for i, t in enumerate(texts)]
        def item(key, area, ids):
            return dict(itemKey=key, area=area, modelArea=area, unitRange=[0, 1], unitKeys=['u'],
                        documentId='doc', evidence={'spans': [dict(blockId=str(i), quote=texts[i]) for i in ids]},
                        text='\n'.join(texts[i] for i in ids))
        return {'blocks': blocks}, [item('V-1', 'V', [1]), item('E-1', 'E', [2, 3, 5])]

    def test_selected_continuation_is_linked_without_mutating_original(self):
        source, items = self.fixture()
        original = copy.deepcopy(items)
        result, corrections = context.complete_evaluation_continuations(items, source, [])
        self.assertEqual(items, original)
        self.assertEqual([s['blockId'] for s in result[-1]['evidence']['spans']], ['2', '3'])
        self.assertTrue(result[-1]['reviewRequired'])
        self.assertEqual(context.coverage(result, source)[1], [])
        self.assertEqual(len(corrections), 1)

    def test_unselected_source_still_blocks_coverage(self):
        source, items = self.fixture()
        items[1]['evidence']['spans'] = items[1]['evidence']['spans'][1:]
        result, _ = context.complete_evaluation_continuations(items, source, [])
        self.assertEqual(context.coverage(result, source)[1][0]['uncoveredBlocks'], 1)

    def test_no_evaluation_anchor_does_not_invent_selection(self):
        source, items = self.fixture()
        result, corrections = context.complete_evaluation_continuations(items[1:], source, [])
        self.assertEqual(len(result), 1)
        self.assertEqual(corrections, [])

    def test_mismatched_quote_not_linked(self):
        source, items = self.fixture()
        items[1]['evidence']['spans'][0]['quote'] = '변경된 원문'
        result, _ = context.complete_evaluation_continuations(items, source, [])
        self.assertEqual(context.coverage(result, source)[1][0]['uncoveredBlocks'], 1)

    def test_idempotent(self):
        source, items = self.fixture()
        first, changes = context.complete_evaluation_continuations(items, source, [])
        second, again = context.complete_evaluation_continuations(first, source, changes)
        self.assertEqual(first, second)
        self.assertEqual(changes, again)
