"""Synthetic contract faults cannot become NO_INVALID_PARTS. No model or service calls."""
import copy
import unittest
from unittest.mock import patch

from notice_ai import adapter, pipeline
from notice_ai.evidence_api.derived_contract import DERIVED_STATUSES, contract_errors
from notice_ai.evidence_api.postprocess import _validity, postprocess
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from . import fixtures as F


def healthy():
    return {"ELIGIBILITY_TREE": {"status": "REVIEW_REQUIRED", "validationErrors": []},
            "SUMMARY": {"status": "AI_DRAFT"},
            "EVALUATION_POINTS": {"status": "PARSED", "unparsedRanges": []}}


class DerivedContract(unittest.TestCase):
    def test_known_statuses_are_not_contract_errors(self):
        for part, allowed in DERIVED_STATUSES.items():
            for status in allowed:
                with self.subTest(part=part, status=status):
                    value = healthy(); value[part]["status"] = status
                    self.assertEqual(contract_errors(value), [])

    def test_unknown_and_wrong_shape_are_invalid_without_mutation(self):
        for part in DERIVED_STATUSES:
            for status in ("UNKNOWN_NEW_STATUS", "", None, [], {}, True, 1):
                with self.subTest(part=part, status=status):
                    value = healthy(); value[part]["status"] = status
                    before = copy.deepcopy(value)
                    summary = _validity(value)
                    self.assertEqual(summary["status"], "HAS_INVALID_PARTS")
                    self.assertEqual(summary["invalidParts"], [{"part": part, "status": "INVALID",
                                                              "errors": ["DERIVED_STATUS_UNSUPPORTED"]}])
                    self.assertEqual(value, before)

    def test_missing_part_and_unknown_part_are_invalid(self):
        for part in DERIVED_STATUSES:
            value = healthy(); del value[part]
            self.assertEqual(_validity(value)["status"], "HAS_INVALID_PARTS")
        value = healthy(); value["UNSUPPORTED_PART"] = {"status": "AI_DRAFT"}
        self.assertIn({"part": "UNSUPPORTED_PART", "status": "INVALID", "errors": ["DERIVED_PART_UNSUPPORTED"]},
                      _validity(value)["invalidParts"])
        for value in (None, [], "bad", 1):
            self.assertEqual(_validity(value)["status"], "HAS_INVALID_PARTS")

    def test_not_run_failed_and_normal_zero_remain_separate(self):
        value = healthy()
        value["ELIGIBILITY_TREE"]["status"] = "NOT_EXECUTED"
        value["SUMMARY"]["status"] = "FAILED"
        value["EVALUATION_POINTS"]["status"] = "NOT_FOUND_IN_DOCUMENT"
        summary = _validity(value)
        self.assertEqual(summary["status"], "NO_INVALID_PARTS")
        self.assertEqual({p["status"] for p in summary["notValidatedParts"]}, {"NOT_EXECUTED", "FAILED"})

    def test_generated_contract_fault_reaches_sealed_response_without_model_call(self):
        raw = F.request()
        value = healthy(); value["ELIGIBILITY_TREE"]["status"] = "UNKNOWN_NEW_STATUS"
        with patch.object(pipeline, "_derived", return_value=value), patch.object(adapter, "call") as call:
            result = postprocess(PostprocessRequest.model_validate(raw), raw)
        call.assert_not_called()
        self.assertEqual(result["validity"]["status"], "HAS_INVALID_PARTS")
        self.assertEqual(result["derivedStatuses"]["ELIGIBILITY_TREE"]["status"], "UNKNOWN_NEW_STATUS")
        self.assertEqual(result["humanReview"], "PENDING")
        self.assertFalse(result["automaticEligibilityDecisionAllowed"])
        self.assertIsNotNone(result["resultContentSha256"])


if __name__ == "__main__":
    unittest.main()
