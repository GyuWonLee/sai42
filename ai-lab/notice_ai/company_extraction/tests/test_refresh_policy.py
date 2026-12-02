"""Company extraction follow-up: synthetic contract regressions; no provider, DB or model calls."""
import copy
import os
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient

from notice_ai.company_extraction import BE1_PROFILE_FIELDS_VERSIONS, PROMPT_VERSION, samples as S
from notice_ai.company_extraction.app import create_app
from notice_ai.company_extraction.models import CompanyPostprocessRequest
from notice_ai.company_extraction.prompt import CALL_POLICY
from notice_ai.company_extraction.security import PROMPT as SECURE_PROMPT
from notice_ai.company_extraction.service import postprocess
from notice_ai.company_extraction.tests.secure_samples import request as secure_request
from notice_ai.company_extraction.tests.test_company_extraction import mini, prep, rejected
from notice_ai.evidence_api.errors import ApiError


class RefreshPolicy(unittest.TestCase):
    # Existing backend 5cca06ab secure fixture: preserve the deployed request bytes and secure prompt.
    SECURE_SHA = "e8ebdfe67f2d7035703ee519c9f3ef3af5b80c7a6a4ccac8951f1cddddbac2c4"

    def overflow(self):
        doc = mini(["합성 인증서 본문 " * 200, "인증번호: SYN-1"], key="ZERO")
        return S.request("C3", doc=doc,
                         options={"maxInputChars": 1000, "onOverflow": "TRUNCATE_AT_BLOCK"})

    def test_legacy_json_hint_is_in_final_input_and_counted_in_cap(self):
        body = prep(S.request("C3"))
        request = body["modelRequest"]["request"]
        self.assertTrue(request["input"].startswith("출력 형식: JSON\n"))
        self.assertEqual(body["input"]["inputChars"], len(request["input"]))
        self.assertEqual(request["text"]["format"]["type"], "json_object")
        self.assertEqual(PROMPT_VERSION, "company-extract-ko-0.2")

    def test_zero_sent_blocks_do_not_build_a_model_request(self):
        with patch("notice_ai.company_extraction.service.build_request") as build:
            body = prep(self.overflow())
        build.assert_not_called()
        self.assertEqual((body["status"], body["reason"]), ("NOT_EXECUTED", "NO_USABLE_TEXT"))
        self.assertIsNone(body["modelRequest"])
        self.assertEqual(body["input"]["blocksSent"], 0)
        self.assertEqual(body["input"]["inputCoverage"], "NOT_AVAILABLE")
        self.assertIn("INPUT_TRUNCATED", body["input"]["coverageReasons"])

    def test_response_for_zero_sent_blocks_is_rejected(self):
        body = self.overflow()
        body["stage"] = S.responded(S.model_output("C3"), "a" * 64)
        rejected(self, body, "NO_USABLE_SOURCE")

    def test_secure_http_zero_sent_blocks_and_legacy_route_boundary(self):
        # A valid preserved date value, not a masked long name, so it still exceeds the cap after projection.
        body = secure_request(["계약기간: 2025. 1. 2." + " " * 2000 + "~2025. 8. 31."], certificate=True)
        body["options"] = {"maxInputChars": 1000, "onOverflow": "TRUNCATE_AT_BLOCK"}
        with patch.dict(os.environ, {"NOTICE_AI_INTERNAL_TOKEN": "synthetic-refresh349"}):
            with TestClient(create_app()) as client:
                headers = {"Authorization": "Bearer synthetic-refresh349"}
                response = client.post("/internal/v1/company-extractions/prepare", json=body, headers=headers)
                legacy = client.post("/internal/v1/company-extractions/prepare", json=S.request("C3"), headers=headers)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()["reason"], "NO_USABLE_TEXT")
        self.assertIsNone(response.json()["modelRequest"])
        self.assertEqual(legacy.status_code, 422)
        self.assertEqual(legacy.json()["error"]["code"], "SECURE_CONTRACT_REQUIRED")

    def test_secure_wire_stays_identical_for_v3_through_v6(self):
        for version in BE1_PROFILE_FIELDS_VERSIONS:
            with self.subTest(version=version):
                body = secure_request()
                body["versions"]["profileFieldsVersion"] = version
                result = prep(body)
                self.assertEqual(result["modelRequest"]["requestSha256"], self.SECURE_SHA)
                self.assertEqual(result["modelRequest"]["wireRequestSha256"], self.SECURE_SHA)
                self.assertEqual(result["versions"]["promptVersion"], SECURE_PROMPT)
                self.assertFalse(result["modelRequest"]["request"]["store"])

    def test_secure_postprocess_accepts_each_pinned_profile_version(self):
        for version in BE1_PROFILE_FIELDS_VERSIONS:
            body = secure_request()
            body["versions"]["profileFieldsVersion"] = version
            prepared = prep(body)
            output = {"documentKind": None, "candidates": [{"type": "PROJECT", "fields": {
                "projectName": {"src": 1, "text": "[PII:TEXT_1]"},
                "totalAmount": {"src": 10, "text": "300,000,000원"}}}], "notFound": [], "review": []}
            body["stage"] = S.responded(output, prepared["modelRequest"]["requestSha256"])
            result = postprocess(CompanyPostprocessRequest.model_validate(body), body)
            self.assertEqual(result["stage"]["requestIdentity"], "VERIFIED")
            self.assertEqual(result["versions"]["profileFieldsVersion"], version)
            self.assertFalse(result["automaticProfileAdoptionAllowed"])

    def test_spec_and_rejection_lists_match_the_secure_contract(self):
        with patch.dict(os.environ, {"NOTICE_AI_INTERNAL_TOKEN": "synthetic-refresh349"}), TestClient(create_app()) as client:
            spec = client.get("/internal/v1/company-extractions/spec",
                              headers={"Authorization": "Bearer synthetic-refresh349"}).json()
        expected = list(BE1_PROFILE_FIELDS_VERSIONS)
        self.assertEqual(expected[0], "2026-11-05.v6")
        self.assertEqual(spec["secureProfileFieldsVersions"], expected)
        self.assertEqual([row["version"] for row in spec["profileFieldsVersions"]], expected)
        self.assertEqual(len(expected), len(set(expected)))
        for field, value, supported in (("promptVersion", "invalid", [SECURE_PROMPT]),
                                        ("profileFieldsVersion", "unsupported", expected)):
            body = copy.deepcopy(secure_request())
            body["versions"][field] = value
            with self.assertRaises(ApiError) as error:
                prep(body)
            self.assertEqual(error.exception.details["fields"][field]["supported"], supported)

    def test_policy_matches_existing_be_retry_boundaries(self):
        self.assertIn("최대 3회", CALL_POLICY)
        self.assertIn("30초 × 누적 호출 수", CALL_POLICY)
        self.assertIn("DOCUMENT_EXTRACTION_ENABLED", CALL_POLICY)
        self.assertIn("자동 재시도하지 않는다", CALL_POLICY)
