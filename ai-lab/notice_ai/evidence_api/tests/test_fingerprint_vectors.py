"""Byte-exact fixtures for the existing Python evidence fingerprint contract."""
import json
import unittest
from pathlib import Path

from notice_ai.envelope import canonical_json
from notice_ai.evidence_api.fingerprint import input_sha256, seal


class FingerprintVectorsTest(unittest.TestCase):
    def test_existing_input_fingerprints(self):
        cases = {
            "base": {"status": "READY", "manifest": "m1", "revision": 1},
            "revision": {"manifest": "m1", "revision": 2, "status": "READY"},
            "manifest": {"manifest": "m2", "revision": 1, "status": "READY"},
            "state": {"manifest": "m1", "revision": 1, "status": "PARTIAL"},
            "omitted": {},
            "null": {"value": None},
            "decimal": {"value": 1.00},
            "integer": {"value": 1},
            "nfc": {"value": "\u00e9"},
            "nfd": {"value": "e\u0301"},
            "sequence": {"value": [1, 2]},
            "reversed": {"value": [2, 1]},
        }
        vectors = json.loads(Path(__file__).with_name("jcs_hash_vectors.json").read_text(encoding="utf-8"))
        for expected in vectors:
            with self.subTest(name=expected["name"]):
                case = cases[expected["name"]]
                canonical = canonical_json(case)
                self.assertEqual(expected["canonical"], canonical)
                self.assertEqual(expected["utf8Hex"], canonical.encode("utf-8").hex())
                self.assertEqual(expected["sha256"], input_sha256({"requestId": "first", **case}))
                self.assertEqual(expected["sha256"], input_sha256({"requestId": "second", **case}))
        first = seal({"requestId": "first", "timing": {"ms": 1}, **cases["base"]})
        second = seal({"requestId": "second", "timing": {"ms": 2}, **cases["base"]})
        self.assertEqual(first["resultContentSha256"], second["resultContentSha256"])
