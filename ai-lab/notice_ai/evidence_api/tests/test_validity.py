"""Top-level `validity` of the notice post-processing result (task 114). Synthetic fixtures only, no model or GMS.

overallStatus is processing completeness and must not change; validity summarises derivedStatuses (the source of
truth) so a consumer reading only the top level still sees an INVALID tree or summary. Cases follow task 111's
reproduction (output/ai-company-extraction-20261102/status-repro): valid tree, missing root, NOT with two children.
"""
import unittest

from notice_ai.evidence_api.postprocess import postprocess
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from notice_ai.evidence_api.tests import fixtures as F


def run(body):
    return postprocess(PostprocessRequest.model_validate(body), body)


class Validity(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.s1 = run(F.request())["nextModelRequest"]["requestSha256"]
        cls.after1 = run(F.request(stage1=F.responded(F.STAGE1, cls.s1)))
        cls.s2 = cls.after1["nextModelRequest"]["requestSha256"]

    def final(self, stage2_payload, **kw):
        return run(F.request(stage1=F.responded(F.STAGE1, self.s1), stage2=F.responded(stage2_payload, self.s2, **kw)))

    def assert_summary_matches_derived(self, r):
        invalid = {p for p, d in r["derivedStatuses"].items() if d["status"] == "INVALID"}
        self.assertEqual({p["part"] for p in r["validity"]["invalidParts"]}, invalid)
        self.assertEqual(r["validity"]["status"], "HAS_INVALID_PARTS" if invalid else "NO_INVALID_PARTS")
        self.assertEqual(r["validity"]["basis"], "derivedStatuses")

    def test_valid_tree(self):
        r = self.final(F.STAGE2)
        self.assertEqual((r["overallStatus"], r["validity"]["status"]), ("COMPLETE", "NO_INVALID_PARTS"))
        self.assertEqual((r["validity"]["invalidParts"], r["validity"]["notValidatedParts"]), ([], []))
        self.assertIsNotNone(r["eligibilityTree"]["tree"])
        # NO_INVALID_PARTS is not a review result or permission to decide eligibility.
        self.assertEqual((r["humanReview"], r["automaticEligibilityDecisionAllowed"]), ("PENDING", False))
        self.assert_summary_matches_derived(r)

    def invalid_tree_case(self, tree, error_prefix):
        r = self.final(tree)
        # Completeness axis unchanged: both stages ran, nothing pending.
        self.assertEqual((r["overallStatus"], r["pendingParts"]), ("COMPLETE", []))
        self.assertEqual(r["stages"]["stage2"]["status"], "COMPLETED")
        self.assertEqual(r["areas"]["ELIGIBILITY"]["status"], "SUCCEEDED")
        # Validity axis: the invalid tree surfaces at the top level with its errors.
        self.assertEqual(r["validity"]["status"], "HAS_INVALID_PARTS")
        part = r["validity"]["invalidParts"][0]
        self.assertEqual((part["part"], part["status"]), ("ELIGIBILITY_TREE", "INVALID"))
        self.assertEqual(part["errors"], r["derivedStatuses"]["ELIGIBILITY_TREE"]["validationErrors"])
        self.assertTrue(any(e.startswith(error_prefix) for e in part["errors"]), part["errors"])
        # Existing protection kept: no tree to decide on, rejected tree kept for review, no automatic decision.
        tree_out = r["eligibilityTree"]
        self.assertEqual(tree_out["status"], "INVALID")
        self.assertIsNone(tree_out["tree"])
        self.assertIsNotNone(tree_out["rejectedTree"])
        self.assertFalse(tree_out["automaticEligibilityDecisionAllowed"])
        self.assertFalse(r["automaticEligibilityDecisionAllowed"])
        self.assert_summary_matches_derived(r)

    def test_missing_root(self):
        tree = F.clone(F.STAGE2)
        tree["rootId"] = "n-missing"
        self.invalid_tree_case(tree, "MISSING_ROOT")

    def test_not_with_two_children(self):
        tree = F.clone(F.STAGE2)
        for n in tree["nodes"]:
            if n["id"] == "n7":
                n["children"] = ["n9", "n2"]
        self.invalid_tree_case(tree, "NOT_ARITY:n7")

    def test_invalid_summary_is_listed(self):
        out = F.clone(F.STAGE2)
        out["summary"]["text"] = "합성 데이터 플랫폼 구축 사업 공고, 사업비 9,999,999원"  # number not in the overview
        r = self.final(out)
        self.assertEqual(r["overallStatus"], "COMPLETE")
        self.assertEqual([p["part"] for p in r["validity"]["invalidParts"]], ["SUMMARY"])
        self.assertTrue(any(e.startswith("NUMBER_NOT_IN_OVERVIEW") for e in r["validity"]["invalidParts"][0]["errors"]))
        self.assert_summary_matches_derived(r)

    def test_not_run_and_failed_are_not_invalid(self):
        # Stage 2 not called yet: pending, not invalid.
        r = self.after1
        self.assertEqual(r["overallStatus"], "PARTIAL")
        self.assertEqual(r["validity"]["status"], "NO_INVALID_PARTS")
        self.assertEqual({(p["part"], p["status"]) for p in r["validity"]["notValidatedParts"]},
                         {("ELIGIBILITY_TREE", "NOT_EXECUTED"), ("SUMMARY", "NOT_EXECUTED")})
        # Stage 2 response incomplete: failed, still not invalid.
        r = self.final(F.STAGE2, status="incomplete")
        self.assertEqual(r["overallStatus"], "PARTIAL")
        self.assertEqual(r["validity"]["status"], "NO_INVALID_PARTS")
        self.assertIn(("ELIGIBILITY_TREE", "FAILED"),
                      {(p["part"], p["status"]) for p in r["validity"]["notValidatedParts"]})
        # Nothing ran at all.
        r = run(F.request())
        self.assertEqual((r["overallStatus"], r["validity"]["status"]), ("NOT_EXECUTED", "NO_INVALID_PARTS"))
        self.assertEqual(r["validity"]["invalidParts"], [])

    def test_result_hash_covers_validity(self):
        tree = F.clone(F.STAGE2)
        tree["rootId"] = "n-missing"
        a, b = self.final(tree), self.final(tree)
        self.assertEqual(a["resultContentSha256"], b["resultContentSha256"])
        self.assertNotEqual(a["resultContentSha256"], self.final(F.STAGE2)["resultContentSha256"])


if __name__ == "__main__":
    unittest.main()
