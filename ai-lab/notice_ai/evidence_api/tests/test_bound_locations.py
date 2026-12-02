"""Source-bound PDF geometry remains exact; arbitrary numeric data still fails closed."""
import copy
import hashlib
import unittest

from notice_ai.secure_boundary import display
from notice_ai.transmission_security import SecurityError

DOC = "00000000-0000-4000-8000-000000000406"
BID = DOC + "-p1-b1"
BBOX = [72.05000305175781, 101.4000015258789, 411.6999816894531, 130.0]


class BoundLocationTest(unittest.TestCase):
    def body(self):
        return {"evidence": {"e1": {"documentId": DOC, "blockId": BID,
            "quote": "합성 자격 원문", "quoteSha256": hashlib.sha256("합성 자격 원문".encode()).hexdigest(),
            "location": {"page": 1, "bbox": copy.deepcopy(BBOX)}}}}

    def test_exact_source_geometry_and_quote_hash_are_preserved_without_mutation(self):
        body = self.body(); original = copy.deepcopy(body)
        result = display(body, {(DOC, BID): copy.deepcopy(body["evidence"]["e1"]["location"])})
        self.assertEqual(result["evidence"]["e1"]["location"], original["evidence"]["e1"]["location"])
        self.assertEqual(result["evidence"]["e1"]["quoteSha256"], original["evidence"]["e1"]["quoteSha256"])
        self.assertNotIn("quote", result["evidence"]["e1"])
        self.assertEqual(body, original)

    def test_unbound_or_changed_source_geometry_is_rejected(self):
        with self.assertRaisesRegex(SecurityError, "SECURITY_NUMERIC"):
            display(self.body())
        with self.assertRaisesRegex(SecurityError, "SECURITY_SOURCE_LOCATION_MISMATCH"):
            display(self.body(), {(DOC, BID): {"page": 2, "bbox": BBOX}})

    def test_invalid_geometry_and_unrelated_numeric_values_are_not_exempt(self):
        for bbox in ([1, 2, 3], [True, 2, 3, 4], [1, 2, 3, float("inf")], [1, 2, 3, 10**1000]):
            with self.subTest(bbox=bbox):
                body=self.body();body["evidence"]["e1"]["location"]["bbox"]=bbox
                with self.assertRaisesRegex(SecurityError, "SECURITY_SOURCE_LOCATION_INVALID"):
                    display(body, {(DOC, BID): copy.deepcopy(body["evidence"]["e1"]["location"])})
        body=self.body();body["unrelatedValue"]=BBOX[0]
        with self.assertRaisesRegex(SecurityError, "SECURITY_NUMERIC"):
            display(body, {(DOC, BID): body["evidence"]["e1"]["location"]})
