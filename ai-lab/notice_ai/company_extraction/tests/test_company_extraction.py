"""Company extraction: synthetic documents and hand-built responses only. No sample files, model, GPU or GMS.

These tests check the mechanical path (request identity, pointers, restored quotes, value parsing, checks, statuses,
API rules). They do not measure extraction quality: every response here is written by hand from the gold spec.
"""
import json
import os
import unittest
from pathlib import Path

from fastapi.testclient import TestClient

from notice_ai.company_extraction import BE1_PROFILE_FIELDS_VERSIONS, COMPANY_EXTRACTION_API_VERSION
from notice_ai.company_extraction import samples as S
from notice_ai.company_extraction.app import create_app
from notice_ai.company_extraction.fields import (CANDIDATE_TYPES, FIELDS, NOT_PRODUCED_BE1_KEYS,
                                                 PROFILE_FIELDS_VERSIONS, be1_mapping)
from notice_ai.company_extraction.models import CompanyPostprocessRequest, CompanyPostprocessResult
from notice_ai.company_extraction.service import postprocess, prepare
from notice_ai.evidence_api.errors import ApiError
from notice_ai.util import sha256_text


def run(body):
    out = postprocess(CompanyPostprocessRequest.model_validate(body), body)
    CompanyPostprocessResult.model_validate(out)  # the documented result model stays in step with the output
    return out


def prep(body):
    return prepare(CompanyPostprocessRequest.model_validate(body), body)


def doc_for(key):
    return S.c2_thousand_won() if key == "C2K" else S.documents()[key]


def respond(key, output=None, doc=None, **kw):
    """Postprocess body for ``key`` with a synthetic response (default: the gold-built output)."""
    doc = doc or doc_for(key)
    base = S.request(key, doc=doc, **{k: v for k, v in kw.items() if k in ("types", "options")})
    sha = prep(base)["modelRequest"]["requestSha256"]
    out = S.model_output(key, doc) if output is None else output
    rkw = {k: v for k, v in kw.items() if k in ("status", "incomplete")}
    return S.request(key, doc=doc, stage=S.responded(out, sha, **rkw),
                     **{k: v for k, v in kw.items() if k in ("types", "options")})


def field(result, i, name):
    return result["candidates"][i]["fields"][name]


def rejected(test, body, code):
    with test.assertRaises(ApiError) as cm:
        run(body)
    test.assertEqual((cm.exception.status, cm.exception.code), (422, code))
    return cm.exception


def mini(rows, key="M1"):
    """One-off PDF-like document from (text,) rows on page 1."""
    return S._document(key, "PDF", [(f"{key}-b{i}", "PDF_BLOCK", "TEXT", {"page": 1, "block": i,
                                                                          "bbox": [0.0, 0.0, 1.0, 1.0]}, t)
                                    for i, t in enumerate(rows, 1)], "synthetic")


def mini_body(doc, candidates, types=("PROJECT",)):
    key = "C3" if "CERTIFICATION" in types else "C1"
    body = S.request(key, doc=doc, types=list(types))
    sha = prep(body)["modelRequest"]["requestSha256"]
    out = {"documentKind": None, "candidates": candidates, "notFound": [], "review": []}
    return S.request(key, doc=doc, types=list(types), stage=S.responded(out, sha))


class GoldPath(unittest.TestCase):
    def test_gold_values_and_restored_quotes(self):
        for key in ("C1", "C2", "C3", "C2K"):
            with self.subTest(key=key):
                doc = doc_for(key)
                r = run(respond(key, doc=doc))
                self.assertEqual((r["overallStatus"], r["contentCheck"]["status"]), ("COMPLETE", "NO_REJECTIONS"))
                blocks = {b["blockId"]: b for b in doc["blocks"]}
                gold = S.GOLD[key]["candidates"]
                self.assertEqual(len(r["candidates"]), len(gold))
                for c, g in zip(r["candidates"], gold):
                    self.assertEqual((c["status"], c["reviewRequired"], c["userConfirmation"], c["confidence"]),
                                     ("AI_DRAFT", True, "PENDING", None))
                    for name, (value, bid, _) in g["fields"].items():
                        f = c["fields"][name]
                        self.assertEqual(f["value"], value, name)
                        self.assertEqual(f["status"], "EXTRACTED" if value is not None else "UNRESOLVED", name)
                        ev = f["evidence"]
                        self.assertEqual((ev["blockId"], ev["spanKey"], ev["quote"], ev["quoteSha256"]),
                                         (bid, blocks[bid]["spanKey"], blocks[bid]["text"], blocks[bid]["textSha256"]))
                    for name, f in c["fields"].items():
                        if name not in g["fields"]:
                            self.assertEqual((f["status"], f["value"]), ("NOT_IN_RESPONSE", None))
                self.assertIs(r["automaticProfileAdoptionAllowed"], False)

    def test_thousand_won_table_is_not_scaled(self):
        r = run(respond("C2K"))
        f = field(r, 0, "totalAmount")
        self.assertEqual((f["status"], f["value"], f["sourceText"]), ("UNRESOLVED", None, "250,000"))
        self.assertIn("AMOUNT_UNIT_SCALE_IN_CONTEXT", f["reviewReasons"])
        self.assertEqual(r["contentCheck"]["unresolvedFields"], 6)

    def test_value_read_from_source_not_model_text(self):
        out = S.model_output("C1")
        out["candidates"][0]["fields"]["periodStart"]["text"] = "2025.1.2."  # spacing differs from the source
        f = field(run(respond("C1", out)), 0, "periodStart")
        self.assertEqual((f["status"], f["value"], f["sourceText"]), ("EXTRACTED", "2025-01-02", "2025. 1. 2."))

    def test_ids_and_result_are_repeatable(self):
        a, b = run(respond("C3")), run(respond("C3"))
        self.assertEqual(a["resultContentSha256"], b["resultContentSha256"])
        body = respond("C3")
        body["requestId"] = "another-request-id"
        c = run(body)
        self.assertEqual((c["inputSha256"], c["resultContentSha256"]), (a["inputSha256"], a["resultContentSha256"]))
        self.assertEqual([x["candidateId"] for x in c["candidates"]], [x["candidateId"] for x in a["candidates"]])
        self.assertTrue(all(f["fieldCandidateId"].startswith(c["candidates"][0]["candidateId"] + ".")
                            for f in c["candidates"][0]["fields"].values()))


class Counterexamples(unittest.TestCase):
    def test_contract_reported_as_completed(self):
        out = S.model_output("C1")
        out["candidates"][0]["fields"]["performanceStatus"]["value"] = "COMPLETED"
        r = run(respond("C1", out))
        f = field(r, 0, "performanceStatus")
        self.assertEqual((f["status"], f["rejectedReason"], f["value"]), ("REJECTED", "ENUM_CUE_MISMATCH", None))
        self.assertEqual(r["contentCheck"]["status"], "HAS_REJECTIONS")
        self.assertEqual(r["overallStatus"], "COMPLETE")  # processing finished; validity is contentCheck's axis

    def test_planned_completion_is_not_completion(self):
        doc = mini(["사업명: 합성 시스템 구축", "준공예정일: 2025. 8. 31."])
        r = run(mini_body(doc, [{"type": "PROJECT", "fields": {
            "projectName": {"text": "합성 시스템 구축", "src": 0},
            "performanceStatus": {"value": "COMPLETED", "text": "준공예정일", "src": 1}}}]))
        self.assertEqual(field(r, 0, "performanceStatus")["rejectedReason"], "STATUS_CUE_NEGATED")

    def test_issue_date_as_valid_until(self):
        out = S.model_output("C3")
        idx = S.block_index(doc_for("C3"))
        out["candidates"][0]["fields"]["validUntil"] = {"text": "2024. 3. 4.", "src": idx["C3-p1-b6"]}
        f = field(run(respond("C3", out)), 0, "validUntil")
        self.assertEqual((f["status"], f["rejectedReason"]), ("REJECTED", "LABEL_CONFLICT"))
        out["candidates"][0]["fields"]["validUntil"] = {"text": "2024. 3. 4.", "src": idx["C3-p1-b7"]}
        f = field(run(respond("C3", out)), 0, "validUntil")
        self.assertEqual((f["status"], f["rejectedReason"]), ("REJECTED", "RANGE_START_USED_AS_END"))

    def test_validity_of_another_certificate(self):
        out = S.model_output("C3")
        idx = S.block_index(doc_for("C3"))
        out["candidates"][0]["fields"]["validUntil"] = {"text": "2028. 6. 9.", "src": idx["C3-p2-b6"]}
        f = field(run(respond("C3", out)), 0, "validUntil")
        self.assertEqual(f["status"], "EXTRACTED")  # the source does say so; the link to this certificate does not
        for reason in ("FIELD_ACROSS_OTHER_RECORD", "FIELD_ACROSS_OTHER_CANDIDATE", "FIELD_ON_OTHER_PAGE",
                       "FIELD_IN_OTHER_CANDIDATE_SPAN"):
            self.assertIn(reason, f["reviewReasons"])
        # Backwards: the second certificate cites the first one's expiry (before its own title).
        out = S.model_output("C3")
        out["candidates"][1]["fields"]["validUntil"] = {"text": "2027. 3. 3.", "src": idx["C3-p1-b7"]}
        f = field(run(respond("C3", out)), 1, "validUntil")
        self.assertIn("FIELD_IN_OTHER_CANDIDATE_SPAN", f["reviewReasons"])
        self.assertIn("FIELD_ON_OTHER_PAGE", f["reviewReasons"])

    def test_amount_of_another_project(self):
        out = S.model_output("C1")
        idx = S.block_index(doc_for("C1"))
        out["candidates"][0]["fields"]["totalAmount"] = {"text": "150,000,000원", "src": idx["C1-s0-P006-T2R1C1"]}
        f = field(run(respond("C1", out)), 0, "totalAmount")
        self.assertIn("FIELD_FROM_DIFFERENT_TABLE", f["reviewReasons"])
        self.assertIn("FIELD_ACROSS_OTHER_RECORD", f["reviewReasons"])
        out = S.model_output("C2")
        idx = S.block_index(doc_for("C2"))
        out["candidates"][0]["fields"]["totalAmount"] = {"text": "500,000,000", "src": idx["C2-T1R2C4"]}
        r = run(respond("C2", out))
        f = field(r, 0, "totalAmount")
        self.assertEqual((f["status"], f["rejectedReason"]), ("REJECTED", "FIELD_ROW_MISMATCH"))
        # Same amount block cited by two text-layout candidates (no table rows to decide) is a review reason.
        doc = mini(["사업명: 합성 시스템 구축", "사업명: 합성 포털 구축", "계약금액: 300,000,000원"])
        r = run(mini_body(doc, [{"type": "PROJECT", "fields": {
            "projectName": {"text": "합성 시스템 구축", "src": 0}, "totalAmount": {"text": "300,000,000원", "src": 2}}},
            {"type": "PROJECT", "fields": {"projectName": {"text": "합성 포털 구축", "src": 1},
                                           "totalAmount": {"text": "300,000,000원", "src": 2}}}]))
        self.assertIn("AMOUNT_SOURCE_SHARED_ACROSS_CANDIDATES", field(r, 0, "totalAmount")["reviewReasons"])
        self.assertIn("FIELD_ACROSS_OTHER_CANDIDATE", field(r, 0, "totalAmount")["reviewReasons"])
        self.assertIn("FIELD_ACROSS_OTHER_RECORD", field(r, 0, "totalAmount")["reviewReasons"])

    def test_ambiguous_dates(self):
        out = S.model_output("C2")
        out["candidates"][0]["fields"]["periodStart"]["text"] = "2023.03.02~2023.11.30"
        f = field(run(respond("C2", out)), 0, "periodStart")
        self.assertEqual((f["status"], f["value"]), ("UNRESOLVED", None))
        self.assertIn("DATE_RANGE_IN_ONE_VALUE", f["reviewReasons"])
        doc = mini(["사업명: 합성 시스템 구축", "계약기간: 계약일로부터 6개월", "착수: '25. 3. 2.", "완료: 2025년 9월"])
        r = run(mini_body(doc, [{"type": "PROJECT", "fields": {
            "projectName": {"text": "합성 시스템 구축", "src": 0},
            "periodEnd": {"text": "계약일로부터 6개월", "src": 1},
            "periodStart": {"text": "'25. 3. 2.", "src": 2}}},
            {"type": "PROJECT", "fields": {"projectName": {"text": "합성 시스템 구축", "src": 0},
                                           "periodEnd": {"text": "2025년 9월", "src": 3}}}]))
        self.assertIn("DATE_RELATIVE", field(r, 0, "periodEnd")["reviewReasons"])
        self.assertIn("DATE_TWO_DIGIT_YEAR", field(r, 0, "periodStart")["reviewReasons"])
        self.assertIn("DATE_PARTIAL", field(r, 1, "periodEnd")["reviewReasons"])
        self.assertIn("DUPLICATE_CANDIDATE", r["candidates"][1]["reviewReasons"])

    def test_table_labels_and_values_mixed(self):
        out = S.model_output("C1")
        idx = S.block_index(doc_for("C1"))
        out["candidates"][0]["fields"]["client"] = {"text": "계약상대자", "src": idx["C1-s0-P003-T1R2C0"]}
        f = field(run(respond("C1", out)), 0, "client")
        self.assertEqual(f["rejectedReason"], "VALUE_IS_LABEL")
        out["candidates"][0]["fields"]["client"] = {"text": S.COMPANY_NAME, "src": idx["C1-s0-P003-T1R2C1"]}
        f = field(run(respond("C1", out)), 0, "client")
        self.assertEqual(f["rejectedReason"], "LABEL_CONFLICT")
        out = S.model_output("C2")
        idx = S.block_index(doc_for("C2"))
        out["candidates"][1]["fields"]["projectName"] = {"text": "사업명", "src": idx["C2-T1R0C1"]}
        r = run(respond("C2", out))
        self.assertEqual((r["candidates"][1]["status"], field(r, 1, "projectName")["rejectedReason"]),
                         ("REJECTED", "VALUE_IS_LABEL"))
        self.assertEqual((r["typeStatuses"]["PROJECT"]["status"], r["typeStatuses"]["PROJECT"]["candidateCount"]),
                         ("PARTIAL", 2))

    def test_share_amount_not_estimated(self):
        out = S.model_output("C1")
        idx = S.block_index(doc_for("C1"))
        fields = out["candidates"][0]["fields"]
        fields["shareAmount"] = {"text": "1억2천만원", "src": idx["C1-s0-P003-T1R3C1"]}  # computed by the model
        f = field(run(respond("C1", out)), 0, "shareAmount")
        self.assertEqual((f["status"], f["rejectedReason"]), ("REJECTED", "QUOTE_NOT_IN_CITED_SOURCE"))
        fields["shareAmount"] = {"text": "₩300,000,000", "src": idx["C1-s0-P003-T1R3C1"]}  # whole contract as share
        f = field(run(respond("C1", out)), 0, "shareAmount")
        self.assertEqual((f["status"], f["rejectedReason"]), ("REJECTED", "LABEL_CONFLICT"))
        fields["shareAmount"] = None
        r = run(respond("C1", out))
        self.assertIn("COMPANY_SHARE_AMOUNT_NOT_STATED", r["candidates"][0]["reviewReasons"])
        self.assertIsNone(field(r, 0, "shareAmount")["value"])
        doc = mini(["사업명: 합성 시스템 구축", "계약금액: 300,000,000원", "지분율: 40%", "당사 지분 금액: 100,000,000원",
                    "계약금액: 금 삼억원정(₩200,000,000)"])
        r = run(mini_body(doc, [{"type": "PROJECT", "fields": {
            "projectName": {"text": "합성 시스템 구축", "src": 0}, "totalAmount": {"text": "300,000,000원", "src": 1},
            "shareRate": {"text": "40%", "src": 2}, "shareAmount": {"text": "100,000,000원", "src": 3}}},
            {"type": "PROJECT", "fields": {"projectName": {"text": "합성 시스템 구축", "src": 0},
                                           "totalAmount": {"text": "금 삼억원정(₩200,000,000)", "src": 4}}}]))
        self.assertIn("SHARE_AMOUNT_INCONSISTENT", r["candidates"][0]["reviewReasons"])
        self.assertEqual(field(r, 0, "shareAmount")["value"], 100000000)  # stated value kept, never recomputed
        self.assertIn("AMOUNT_TEXT_INCONSISTENT", field(r, 1, "totalAmount")["reviewReasons"])

    def test_hangul_amount(self):
        doc = mini(["사업명: 합성 시스템 구축", "계약금액: 금 삼억오천만원정", "사업비: 3억 5,000만원"])
        r = run(mini_body(doc, [{"type": "PROJECT", "fields": {
            "projectName": {"text": "합성 시스템 구축", "src": 0}, "totalAmount": {"text": "금 삼억오천만원정", "src": 1}}},
            {"type": "PROJECT", "fields": {"projectName": {"text": "합성 시스템 구축", "src": 0},
                                           "totalAmount": {"text": "3억 5,000만원", "src": 2}}}]))
        self.assertEqual([field(r, i, "totalAmount")["value"] for i in (0, 1)], [350000000, 350000000])

    def test_personal_data_rejected(self):
        doc = mini(["품질경영시스템 인증서", "인증번호: QMS-SYN-1", "연락처: 02-123-4567"], key="M2")
        r = run(mini_body(doc, [{"type": "CERTIFICATION", "fields": {
            "certificationName": {"text": "품질경영시스템 인증서", "src": 0},
            "certificationNo": {"text": "02-123-4567", "src": 2}}}], types=("CERTIFICATION",)))
        self.assertEqual(field(r, 0, "certificationNo")["rejectedReason"], "PERSONAL_DATA_PATTERN")

    def test_pointer_errors(self):
        out = S.model_output("C1")
        out["candidates"][0]["fields"]["client"] = {"text": "합성시 정보화담당관", "src": 999}
        out["candidates"][0]["fields"]["contractorName"] = {"text": S.COMPANY_NAME, "src": 0}
        r = run(respond("C1", out))
        self.assertEqual(field(r, 0, "client")["rejectedReason"], "FIELD_SOURCE_OUT_OF_RANGE")
        f = field(r, 0, "contractorName")
        self.assertEqual(f["rejectedReason"], "QUOTE_NOT_IN_CITED_SOURCE")
        self.assertEqual(f["foundInOtherBlocks"], [S.block_index(doc_for("C1"))["C1-s0-P003-T1R2C1"]])
        out["candidates"][0]["fields"]["shareRate"] = {"text": "40%", "src": "7"}
        self.assertEqual(field(run(respond("C1", out)), 0, "shareRate")["rejectedReason"], "FIELD_SHAPE_INVALID")

    def test_truncated_input(self):
        doc = doc_for("C3")
        opts = {"maxInputChars": 1000, "onOverflow": "TRUNCATE_AT_BLOCK"}
        long_doc = mini(["품질경영시스템 인증서", "인증번호: QMS-SYN-1"] + ["합성 본문 " * 40] * 6 + ["유효기간: 2025. 1. 1. ~ 2027. 12. 31."],
                        key="M3")
        body = S.request("C3", doc=long_doc, options=opts)
        p = prep(body)
        self.assertTrue(p["input"]["truncated"])
        self.assertEqual(p["input"]["inputCoverage"], "PARTIAL")
        sent = p["input"]["blocksSent"]
        out = {"documentKind": None, "notFound": [], "review": [], "candidates": [{"type": "CERTIFICATION", "fields": {
            "certificationName": {"text": "품질경영시스템 인증서", "src": 0},
            "validUntil": {"text": "2027. 12. 31.", "src": 8}}}]}
        r = run(S.request("C3", doc=long_doc, options=opts,
                          stage=S.responded(out, p["modelRequest"]["requestSha256"])))
        self.assertLess(sent, 9)
        self.assertEqual(field(r, 0, "validUntil")["rejectedReason"], "FIELD_SOURCE_NOT_SENT")
        self.assertEqual((r["overallStatus"], r["overallReason"]), ("PARTIAL", "INPUT_TRUNCATED"))
        with self.assertRaises(ApiError) as cm:
            prep(S.request("C3", doc=long_doc, options={"maxInputChars": 1000}))
        self.assertEqual(cm.exception.code, "INPUT_TOO_LONG")
        self.assertEqual(prep(S.request("C3", doc=doc))["input"]["truncated"], False)

    def test_nothing_found_vs_failed(self):
        r = run(respond("C3", {"documentKind": None, "candidates": [], "notFound": ["CERTIFICATION"], "review": []}))
        t = r["typeStatuses"]["CERTIFICATION"]
        self.assertEqual((r["overallStatus"], t["status"], t["candidateCount"]),
                         ("COMPLETE", "NOT_FOUND_IN_PROCESSED_INPUT", 0))
        out = {"documentKind": None, "notFound": [], "review": [], "candidates": [{"type": "CERTIFICATION", "fields": {
            "certificationName": {"text": "환경경영시스템 인증서", "src": 0}}}]}
        r = run(respond("C3", out))
        t = r["typeStatuses"]["CERTIFICATION"]
        self.assertEqual((r["overallStatus"], t["status"], t["candidateCount"], t["rejectedCount"]),
                         ("FAILED", "FAILED", None, 1))
        out["candidates"] = [{"type": "PROJECT", "fields": {}}, "not-a-row"]
        r = run(respond("C3", out))
        self.assertEqual([x["reason"] for x in r["rejectedOutputs"]], ["TYPE_NOT_REQUESTED", "ROW_INVALID"])

    def test_partial_parse(self):
        doc = S.documents()["C3"]
        doc = S._document("C3", "PDF", [(b["blockId"], b["locationKind"], b["kind"], b["location"], b["text"])
                                        for b in doc["blocks"]], "pymupdf-synthetic", status="PARTIAL",
                          coverage="PARTIAL", missing=("page:3",))
        r = run(respond("C3", doc=doc))
        self.assertEqual((r["overallStatus"], r["overallReason"]), ("PARTIAL", "SOURCE_PARTIALLY_PARSED"))
        self.assertEqual(r["input"]["parseMissingUnits"], ["page:3"])
        empty = S._document("C3", "PDF", [], "pymupdf-synthetic", status="NO_TEXT", coverage="NOT_PROCESSED",
                            missing=("page:1",))
        p = prep(S.request("C3", doc=empty))
        self.assertEqual((p["status"], p["reason"], p["modelRequest"]), ("NOT_EXECUTED", "NO_USABLE_TEXT", None))
        sha = "0" * 64
        rejected(self, S.request("C3", doc=empty, stage=S.responded({"candidates": []}, sha)), "NO_USABLE_SOURCE")

    def test_response_cut_or_malformed(self):
        r = run(respond("C1", status="incomplete", incomplete="max_output_tokens"))
        self.assertEqual((r["overallStatus"], r["stage"]["reason"], r["stage"]["responseIncompleteReason"]),
                         ("FAILED", "INCOMPLETE_RESPONSE", "max_output_tokens"))
        self.assertIsNone(r["typeStatuses"]["PROJECT"]["candidateCount"])
        self.assertEqual(r["contentCheck"]["status"], "NOT_EVALUATED")
        text = json.dumps(S.model_output("C1"), ensure_ascii=False)
        self.assertEqual(run(respond("C1", text[: len(text) // 2]))["stage"]["reason"], "INVALID_JSON")
        self.assertEqual(run(respond("C1", {"items": []}))["stage"]["reason"], "INVALID_MODEL_OUTPUT_SHAPE")

    def test_not_executed_and_call_failed(self):
        body = S.request("C1")
        r = run(body)
        self.assertEqual((r["overallStatus"], r["typeStatuses"]["PROJECT"]["status"]), ("NOT_EXECUTED", "NOT_EXECUTED"))
        self.assertEqual(r["nextModelRequest"]["requestSha256"], prep(body)["modelRequest"]["requestSha256"])
        body["stage"] = {"status": "FAILED", "reason": "TIMEOUT"}
        r = run(body)
        self.assertEqual((r["overallStatus"], r["typeStatuses"]["PROJECT"]["candidateCount"]), ("FAILED", None))
        body["stage"] = {"status": "FAILED", "reason": "NOT_CALLED_YET"}
        rejected(self, body, "STAGE_INPUT_INVALID")


class SourceAndVersionRejects(unittest.TestCase):
    def test_versions(self):
        for path, value in ((("versions", "promptVersion"), "company-extract-ko-0.0"),
                            (("versions", "profileFieldsVersion"), "2026-10-30.v2"),
                            (("versions", "fieldSetVersion"), "company-fields-local-9"),
                            (("extractionSchemaMajor",), 2)):
            body = respond("C1")
            node = body
            for k in path[:-1]:
                node = node[k]
            node[path[-1]] = value
            code = "EXTRACTION_SCHEMA_UNSUPPORTED" if path == ("extractionSchemaMajor",) else "EXTRACTION_VERSION_UNSUPPORTED"
            with self.subTest(path=path):
                rejected(self, body, code)

    def test_correlation_and_hashes(self):
        cases = [("parseResultId", "prs-" + "f" * 32, "SOURCE_VERSION_MISMATCH"),
                 ("contentVersion", 2, "SOURCE_VERSION_MISMATCH"),
                 ("fileSha256", "a" * 64, "FILE_HASH_MISMATCH"), ("documentId", "doc-other", "DOCUMENT_ID_MISMATCH")]
        for k, v, code in cases:
            body = respond("C1")
            body["target"][k] = v
            with self.subTest(field=k):
                rejected(self, body, code)
        body = respond("C1")
        body["parsedDocument"]["blocks"][3]["text"] = "변조된 원문"
        rejected(self, body, "BLOCK_TEXT_HASH_MISMATCH")
        body = respond("C1")
        b = body["parsedDocument"]["blocks"][3]
        b["text"] = "변조된 원문"
        b["textSha256"] = sha256_text(b["text"])
        rejected(self, body, "BLOCKS_HASH_MISMATCH")
        body = respond("C1")
        body["parsedDocument"]["documentDomain"] = "NOTICE"
        rejected(self, body, "DOCUMENT_DOMAIN_MISMATCH")
        body = respond("C1")
        body["target"]["documentType"] = "FINANCIAL"
        rejected(self, body, "DOCUMENT_TYPE_UNSUPPORTED")
        body = respond("C1")
        body["requestedCandidateTypes"] = ["CERTIFICATION"]
        rejected(self, body, "CANDIDATE_TYPE_NOT_FOR_DOCUMENT")

    def test_request_identity(self):
        body = respond("C1")
        body["stage"]["requestSha256"] = "1" * 64
        e = rejected(self, body, "MODEL_REQUEST_MISMATCH")
        self.assertEqual(e.details["expectedRequestSha256"], prep(S.request("C1"))["modelRequest"]["requestSha256"])
        # A response produced for another document's request does not fit this one.
        other = prep(S.request("C2"))["modelRequest"]["requestSha256"]
        rejected(self, S.request("C1", stage=S.responded(S.model_output("C1"), other)), "MODEL_REQUEST_MISMATCH")
        # Truncation options change the input text, hence the request.
        opts = {"maxInputChars": 1000, "onOverflow": "TRUNCATE_AT_BLOCK"}
        long_doc = mini(["사업명: 합성"] + ["합성 본문 " * 40] * 6, key="M4")
        full = S.request("C1", doc=long_doc, options={"maxInputChars": 30000})
        cut = S.request("C1", doc=long_doc, options=opts)
        self.assertNotEqual(prep(full)["modelRequest"]["requestSha256"], prep(cut)["modelRequest"]["requestSha256"])


def with_version(body, version):
    body["versions"]["profileFieldsVersion"] = version
    return body


def version_free(result):
    """Result without the parts that echo the pinned BE1 version (inputSha256, versions, seal) or per-call timing."""
    out = {k: v for k, v in result.items() if k not in ("inputSha256", "resultContentSha256", "timing")}
    out["versions"] = {k: v for k, v in result["versions"].items() if k != "profileFieldsVersion"}
    return out


class ProfileFieldsV4(unittest.TestCase):
    """Task 130: BE1 ProfileFields 2026-11-02.v4 (backend fd2fefb) accepted next to v3. v4 only splits patents."""
    V4, V3 = "2026-11-02.v4", "2026-11-01.v3"

    def test_version_table(self):
        self.assertEqual(BE1_PROFILE_FIELDS_VERSIONS, ("2026-11-05.v6", "2026-11-04.v5", self.V4, self.V3))
        self.assertEqual(tuple(r["version"] for r in PROFILE_FIELDS_VERSIONS), BE1_PROFILE_FIELDS_VERSIONS)
        self.assertEqual([r["status"] for r in PROFILE_FIELDS_VERSIONS],
                         ["CURRENT", "ACCEPTED_PREVIOUS", "ACCEPTED_PREVIOUS", "ACCEPTED_PREVIOUS"])
        self.assertEqual(S.request("C1")["versions"]["profileFieldsVersion"], "2026-11-05.v6")  # examples pin the current one

    def test_v3_and_v4_give_the_same_request_and_candidates(self):
        for key in ("C1", "C2", "C3", "C2K"):
            with self.subTest(key=key):
                v4, v3 = with_version(respond(key), self.V4), with_version(respond(key), self.V3)
                self.assertEqual(prep(v4)["modelRequest"], prep(v3)["modelRequest"])
                a, b = run(v4), run(v3)
                self.assertEqual((a["versions"]["profileFieldsVersion"], b["versions"]["profileFieldsVersion"]),
                                 (self.V4, self.V3))
                self.assertEqual(version_free(a), version_free(b))
                self.assertNotEqual(a["resultContentSha256"], b["resultContentSha256"])

    def test_other_versions_rejected_with_supported_list(self):
        for value in ("2026-10-30.v2", "2026-11-03.v5", "2026-11-02.V4", "v4", ""):
            with self.subTest(value=value):
                e = rejected(self, with_version(respond("C3"), value), "EXTRACTION_VERSION_UNSUPPORTED")
                self.assertEqual(e.details["fields"]["profileFieldsVersion"],
                                 {"requested": value, "supported": list(BE1_PROFILE_FIELDS_VERSIONS)})

    def test_statuses_and_rejections_unchanged_under_v3(self):
        cases = {}
        out = S.model_output("C1")
        out["candidates"][0]["fields"]["performanceStatus"]["value"] = "COMPLETED"  # contract-only document
        cases["contract-as-completed"] = respond("C1", out)
        cases["found-nothing"] = respond("C3", {"documentKind": None, "candidates": [], "notFound": ["CERTIFICATION"],
                                               "review": []})
        cases["quote-not-in-source"] = respond("C3", {"documentKind": None, "notFound": [], "review": [], "candidates": [
            {"type": "CERTIFICATION", "fields": {"certificationName": {"text": "환경경영시스템 인증서", "src": 0}}}]})
        cases["not-executed"] = S.request("C1")
        cases["call-failed"] = S.request("C1", stage={"status": "FAILED", "reason": "TIMEOUT"})
        cases["cut-response"] = respond("C1", status="incomplete", incomplete="max_output_tokens")
        for name, body in cases.items():
            with self.subTest(case=name):
                a = run(body)
                b = run(with_version(json.loads(json.dumps(body)), self.V3))
                self.assertEqual(version_free(a), version_free(b))
        r = run(cases["contract-as-completed"])
        f = field(r, 0, "performanceStatus")
        self.assertEqual((f["status"], f["rejectedReason"], f["value"]), ("REJECTED", "ENUM_CUE_MISMATCH", None))
        r = run(cases["found-nothing"])
        self.assertEqual(r["typeStatuses"]["CERTIFICATION"]["candidateCount"], 0)
        r = run(cases["quote-not-in-source"])
        self.assertEqual((r["typeStatuses"]["CERTIFICATION"]["status"],
                          r["typeStatuses"]["CERTIFICATION"]["candidateCount"]), ("FAILED", None))
        self.assertEqual(run(cases["not-executed"])["typeStatuses"]["PROJECT"]["candidateCount"], None)

    def test_no_cert_type_or_patent_output(self):
        self.assertEqual(CANDIDATE_TYPES, ("PROJECT", "CERTIFICATION"))
        names = {n for spec in FIELDS.values() for n in spec}
        self.assertFalse({"certType", "patents", "patentCandidates", "completionStatus"} & names)
        for key in ("C1", "C2", "C3"):
            for c in run(respond(key))["candidates"]:
                self.assertNotIn("certType", c["fields"])
                self.assertTrue(set(c["fields"]) <= set(FIELDS[c["type"]]))
        self.assertIn("certifications scope.certType", [r["be1Key"] for r in NOT_PRODUCED_BE1_KEYS])
        status = {(r["candidateType"], r["field"]): r["be1Status"] for r in be1_mapping()}
        # Meanings still open in v4 stay open; they are not turned into agreed targets by the version bump.
        for k in (("PROJECT", "shareAmount"), ("CERTIFICATION", "certificationName"),
                  ("CERTIFICATION", "issuer"), ("CERTIFICATION", "issueDate")):
            self.assertEqual(status[k], "NEEDS_BE1_DECISION", k)
        self.assertEqual(status[("PROJECT", "performanceStatus")], "CONFIRMED_TARGET")


class Api(unittest.TestCase):
    TOKEN = "synthetic-test-token"

    def setUp(self):
        self.old = os.environ.get("NOTICE_AI_INTERNAL_TOKEN")
        os.environ["NOTICE_AI_INTERNAL_TOKEN"] = self.TOKEN
        self.client = TestClient(create_app())
        self.auth = {"Authorization": f"Bearer {self.TOKEN}"}

    def tearDown(self):
        if self.old is None:
            os.environ.pop("NOTICE_AI_INTERNAL_TOKEN", None)
        else:
            os.environ["NOTICE_AI_INTERNAL_TOKEN"] = self.old

    def test_auth(self):
        body = S.request("C1")
        r = self.client.post("/internal/v1/company-extractions/prepare", json=body, headers={"X-Request-Id": "rid-1"})
        self.assertEqual((r.status_code, r.json()["error"]["code"], r.json()["meta"]["requestId"]),
                         (401, "AUTHENTICATION_REQUIRED", "rid-1"))
        # Standalone app: errors name this API (in the common app they name integration-api, task 114).
        self.assertEqual(r.json()["meta"]["apiVersion"], COMPANY_EXTRACTION_API_VERSION)
        self.assertEqual(self.client.get("/internal/v1/company-extractions/spec").status_code, 401)
        self.assertEqual(self.client.get("/health/live").status_code, 200)

    def test_prepare_postprocess_round_trip(self):
        from .secure_samples import request
        body = request()
        p = self.client.post("/internal/v1/company-extractions/prepare", json=body, headers=self.auth)
        self.assertEqual(p.status_code, 200)
        body['stage'] = S.responded({'documentKind':None,'candidates':[], 'notFound':['PROJECT'],'review':[]},
                                    p.json()['modelRequest']['requestSha256'])
        r = self.client.post("/internal/v1/company-extractions/postprocess", json=body, headers=self.auth)
        self.assertEqual((r.status_code,r.json()['overallStatus']), (200,'COMPLETE'))
        self.assertEqual(r.json()['resultContentSha256'],run(body)['resultContentSha256'])

    def test_422_does_not_echo_input(self):
        body = S.request("C1")
        secret = "비공개-원문-문장-XYZ"
        body["parsedDocument"]["blocks"][0]["text"] = secret
        del body["target"]["fileSha256"]
        r = self.client.post("/internal/v1/company-extractions/prepare", json=body,
                             headers=dict(self.auth, **{"X-Request-Id": "rid-422"}))
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (422, "VALIDATION_ERROR"))
        self.assertNotIn(secret, r.text)
        self.assertIn("target.fileSha256", r.json()["error"]["details"]["fields"])
        self.assertEqual(r.json()["meta"]["requestId"], "rid-422")
        from .secure_samples import request
        body = request()
        body["parsedDocument"]["blocks"][0]["text"] = secret  # well-formed, hash no longer matches
        r = self.client.post("/internal/v1/company-extractions/prepare", json=body, headers=self.auth)
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (422, "BLOCK_TEXT_HASH_MISMATCH"))
        self.assertNotIn(secret, r.text)

    def test_openapi_paths(self):
        paths = self.client.app.openapi()["paths"]
        for p in ("/internal/v1/company-extractions/prepare", "/internal/v1/company-extractions/postprocess",
                  "/internal/v1/company-extractions/spec"):
            self.assertIn(p, paths)

    def test_package_openapi_is_generated_value(self):
        packaged = Path(__file__).resolve().parents[1] / "openapi.json"
        self.assertEqual(json.loads(packaged.read_text(encoding="utf-8")), create_app().openapi())

    def test_spec_lists_versions_and_unproduced_keys(self):
        spec = self.client.get("/internal/v1/company-extractions/spec", headers=self.auth).json()
        self.assertEqual([r["version"] for r in spec["profileFieldsVersions"]], list(BE1_PROFILE_FIELDS_VERSIONS))
        self.assertEqual(spec["notProducedBe1Keys"], list(NOT_PRODUCED_BE1_KEYS))
        self.assertEqual(spec["be1Mapping"], be1_mapping())


if __name__ == "__main__":
    unittest.main()
