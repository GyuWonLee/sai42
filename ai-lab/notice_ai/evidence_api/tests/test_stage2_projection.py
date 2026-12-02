"""Synthetic regression for PDF coordinates in the stage-2 prompt projection; no model calls."""
import copy
import unittest

from notice_ai.evidence_api.prepare import stage2_request
from notice_ai.prompts import profile
from notice_ai import secure_boundary as security
from notice_ai.transmission_security import SecurityError

BID = "00000000-0000-4000-8000-000000000406-p1-b1"


class Stage2ProjectionTest(unittest.TestCase):
    def test_coordinates_and_aliases_stay_local_and_prompt_hash_is_unchanged(self):
        blocks = {BID: {"quote": "소프트웨어사업자로 등록한 자", "location": {
            "page": 1, "bbox": [72.05000305175781, 101.4000015258789, 411.6999816894531, 130.0]},
            "alsoAppearsAt": [{"location": {"bbox": [72.05000305175781, 101.4000015258789]}}]}}
        overview = [{"n": 1, "text": "사업기간은 계약일로부터 6개월", "location": blocks[BID]["location"]}]
        original = copy.deepcopy((overview, blocks))
        with self.assertRaisesRegex(SecurityError, "SECURITY_NUMERIC"):
            security.tree(blocks)
        for name in ("v4.2", "v4.3", "v5"):
            with self.subTest(profile=name):
                actual = stage2_request("합성 사업", overview, blocks, profile(name))
                expected = stage2_request("합성 사업", [{"n": 1, "text": overview[0]["text"]}],
                                          {BID: {"quote": blocks[BID]["quote"]}}, profile(name))
                self.assertEqual(actual, expected)
                self.assertNotIn("72.05000305175781", actual[0]["input"])
        self.assertEqual((overview, blocks), original)

    def test_transmitted_quote_is_still_masked(self):
        request, _ = stage2_request("합성 사업", [], {BID: {"quote": "문의 test@example.com"}}, profile("v4.3"))
        self.assertNotIn("test@example.com", request["input"])
        self.assertIn("[PII:", request["input"])

    def test_secret_in_transmitted_quote_is_still_rejected(self):
        with self.assertRaisesRegex(SecurityError, "SECURITY_SECRET"):
            stage2_request("합성 사업", [], {BID: {"quote": "api_key: SYNTHETIC_ONLY_SECRET"}}, profile("v4.3"))


if __name__ == "__main__":
    unittest.main()
