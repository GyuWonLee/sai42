import unittest

from notice_ai import tree_checks


def doc(condition, quotes=()):
    node = {"id": "n1", "kind": "CONDITION", "condition": condition, "modelRuleType": "PARTICIPATION_ELIGIBILITY",
            "issues": [], "modelReviewRequired": False, "children": [], "evidence": [{"quote": q} for q in quotes]}
    return {"tree": {"rootId": "n1", "nodes": [node]}}, node


class ForeignScriptTest(unittest.TestCase):
    SOURCE = "관련 규정에 따라 발급된 중·소기업·소상공인 확인서(용도 : 공공기관 입찰용) 소지"

    def test_kana_or_han_not_in_source_marks_review(self):
        # 2026-11-14 강남 공고: 모델이 "규정에"를 "規定に"로 바꿔 씀
        tree_doc, node = doc("規定に 따라 발급된 중·소기업·소상공인 확인서(용도 : 공공기관 입찰용) 소지")
        issues = tree_checks.apply(tree_doc, self.SOURCE)
        self.assertIn("FOREIGN_SCRIPT_NOT_IN_SOURCE", node["issues"])
        self.assertTrue(node["reviewRequired"])
        found = [i for i in issues if i["code"] == "FOREIGN_SCRIPT_NOT_IN_SOURCE"]
        self.assertEqual(found[0]["nodeIds"], ["n1"])
        self.assertEqual(set(found[0]["characters"]), set("規定に"))
        self.assertFalse(found[0]["conditionReplaced"])  # 근거 없음: 지어내지 않고 그대로 두고 검토 표시
        self.assertEqual(node["condition"], "規定に 따라 발급된 중·소기업·소상공인 확인서(용도 : 공공기관 입찰용) 소지")

    def test_condition_is_replaced_by_its_source_quote(self):
        model = "規定に 따라 발급된 중·소기업·소상공인 확인서(용도 : 공공기관 입찰용) 소지"
        tree_doc, node = doc(model, [self.SOURCE])
        issues = tree_checks.apply(tree_doc, self.SOURCE)
        self.assertEqual(node["condition"], self.SOURCE)
        self.assertEqual(node["modelCondition"], model)
        self.assertEqual(node["conditionSource"], "EVIDENCE_QUOTE")
        self.assertTrue(node["reviewRequired"])
        self.assertTrue([i for i in issues if i["code"] == "FOREIGN_SCRIPT_NOT_IN_SOURCE"][0]["conditionReplaced"])
        self.assertFalse(tree_checks.foreign_script(node["condition"], self.SOURCE))

    def test_quote_with_invented_script_is_not_used(self):
        tree_doc, node = doc("規定に 따라 소지", ["規定に 따라 소지"])
        tree_checks.apply(tree_doc, self.SOURCE)
        self.assertNotIn("conditionSource", node)

    def test_han_used_by_the_source_is_not_flagged(self):
        tree_doc, node = doc("계약상대자(乙)는 소프트웨어사업자로 등록")
        tree_checks.apply(tree_doc, "계약상대자(乙)는 소프트웨어사업자로 신고한 자")
        self.assertNotIn("FOREIGN_SCRIPT_NOT_IN_SOURCE", node["issues"])

    def test_plain_korean_condition_is_not_flagged(self):
        tree_doc, node = doc("중소기업 확인서 소지")
        tree_checks.apply(tree_doc, self.SOURCE)
        self.assertNotIn("FOREIGN_SCRIPT_NOT_IN_SOURCE", node["issues"])
        self.assertIn("FOREIGN_SCRIPT", tree_doc["issueCheck"]["checksRun"])


if __name__ == "__main__":
    unittest.main()
