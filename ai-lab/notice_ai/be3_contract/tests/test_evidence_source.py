import copy
import hashlib
import json
import os
import unittest
from unittest.mock import patch

from fastapi import FastAPI
from fastapi.testclient import TestClient
from pydantic import ValidationError

from notice_ai.be3_contract.app import build_taskmatch_router
from notice_ai.be3_contract.taskmatch import Request, prepare, finish
from notice_ai.be3_contract.tests.test_contract import request as old_request, uid, match
from notice_ai.evidence_api.errors import ApiError
from notice_ai.integration_api.app import install_error_handlers, CommonMiddleware
from notice_ai.transmission_security import wire_bytes


def request(source="ADOPTED_013"):
    raw = old_request()
    raw.update(schemaVersion="task-match-1.2", requestId="synthetic-evidence-323")
    fixed = raw["fixedInput"]
    fixed["tasks"][0]["evidenceSource"] = source
    fixed["tasks"].append(dict(id=uid(8), text="합성 데이터 검증 과업", noticeEvidenceIds=[uid(9)], evidenceSource=source))
    fixed["evidenceFallbackReason"] = "ADOPTION_HAS_NO_013" if source == "EXTRACTION_CITATION" else None
    return raw


def completed(source="ADOPTED_013", rows=None):
    raw = request(source)
    raw["modelRequestSha256"] = prepare(Request.model_validate(raw))["modelRequestSha256"]
    rows = [match(), dict(match(), taskId=uid(8), noticeEvidenceIds=[uid(9)])] if rows is None else rows
    raw["modelResponse"] = dict(model=raw["model"], choices=[dict(finish_reason="stop", message=dict(
        content=json.dumps(dict(matches=rows), ensure_ascii=False, separators=(",", ":"))))])
    return raw


class EvidencePolicy(unittest.TestCase):
    def rejected(self, raw, code):
        with self.assertRaises(ValidationError) as ctx:
            Request.model_validate(raw)
        self.assertIn(code, str(ctx.exception))

    def test_both_sources_prepare_finish_and_wire_hash(self):
        for source in ("ADOPTED_013", "EXTRACTION_CITATION"):
            with self.subTest(source=source):
                raw = completed(source)
                req = Request.model_validate(raw)
                prep = prepare(req)
                out = finish(req, raw)
                self.assertEqual(prep["wireRequestSha256"], hashlib.sha256(wire_bytes(prep["modelRequest"])).hexdigest())
                self.assertEqual(out["wireRequestSha256"], prep["wireRequestSha256"])
                self.assertEqual(out["schemaVersion"], "task-match-1.2")
                self.assertEqual(out["promptVersion"], "task-match-prompt-1.2-secure2")
                self.assertEqual(out["modelCalls"], 0)
                self.assertEqual([r["relevance"] for r in out["matches"]], ["DIRECT", "DIRECT"])
                self.assertFalse(prep["modelRequest"]["store"])
                fixed = json.loads(prep["modelRequest"]["messages"][1]["content"])
                self.assertTrue(all(t["evidenceSource"] == source for t in fixed["tasks"]))

    def test_source_required_non_null_and_enum(self):
        for value in (None, "UNKNOWN"):
            raw = request(); raw["fixedInput"]["tasks"][0]["evidenceSource"] = value
            with self.assertRaises(ValidationError): Request.model_validate(raw)
        raw = request(); del raw["fixedInput"]["tasks"][0]["evidenceSource"]
        self.rejected(raw, "EVIDENCE_SOURCE_REQUIRED")

    def test_mixed_sources_rejected_in_both_orders(self):
        for source in ("ADOPTED_013", "EXTRACTION_CITATION"):
            raw = request(source)
            raw["fixedInput"]["tasks"][0]["evidenceSource"] = "EXTRACTION_CITATION" if source == "ADOPTED_013" else "ADOPTED_013"
            self.rejected(raw, "MIXED_EVIDENCE_SOURCES")

    def test_any_or_all_empty_tasks_reject_before_prepare(self):
        for source in ("ADOPTED_013", "EXTRACTION_CITATION"):
            for count in (1, 2):
                raw = request(source)
                for task in raw["fixedInput"]["tasks"][:count]: task["noticeEvidenceIds"] = []
                self.rejected(raw, "TASK_EVIDENCE_EMPTY")

    def test_fallback_reason_required_and_consistent(self):
        for source in ("ADOPTED_013", "EXTRACTION_CITATION"):
            raw = request(source); del raw["fixedInput"]["evidenceFallbackReason"]
            self.rejected(raw, "EVIDENCE_FALLBACK_REASON_REQUIRED")
            raw = request(source)
            raw["fixedInput"]["evidenceFallbackReason"] = "ADOPTION_HAS_NO_013" if source == "ADOPTED_013" else None
            self.rejected(raw, "EVIDENCE_FALLBACK_REASON_MISMATCH")

    def test_other_tasks_evidence_rejects_whole_response(self):
        for source in ("ADOPTED_013", "EXTRACTION_CITATION"):
            raw = completed(source, [dict(match(), noticeEvidenceIds=[uid(9)]), dict(match(), taskId=uid(8), noticeEvidenceIds=[uid(9)])])
            with self.assertRaises(ApiError) as ctx: finish(Request.model_validate(raw), raw)
            self.assertEqual(ctx.exception.code, "EVIDENCE_NOT_ALLOWED")

    def test_changed_source_cannot_reuse_prepared_hash(self):
        raw = completed()
        for t in raw["fixedInput"]["tasks"]: t["evidenceSource"] = "EXTRACTION_CITATION"
        raw["fixedInput"]["evidenceFallbackReason"] = "ADOPTION_HAS_NO_013"
        with self.assertRaises(ApiError) as ctx: finish(Request.model_validate(raw), raw)
        self.assertEqual(ctx.exception.code, "MODEL_REQUEST_MISMATCH")

    def test_old_versions_do_not_accept_new_fields_even_null(self):
        for version in ("task-match-1.0", "task-match-1.1"):
            raw = request(); raw["schemaVersion"] = version
            self.rejected(raw, "EVIDENCE_CONTRACT_REQUIRED")

    def test_security_projection_and_original_not_mutated(self):
        raw = request("EXTRACTION_CITATION")
        raw["fixedInput"]["tasks"][0]["text"] += " 연락처 010-0000-0000"
        before = copy.deepcopy(raw)
        prep = prepare(Request.model_validate(raw))
        self.assertNotIn("010-0000-0000", wire_bytes(prep["modelRequest"]).decode())
        self.assertEqual(raw, before)

    def test_legacy_preparation_unchanged(self):
        raw = old_request(); raw["schemaVersion"] = "task-match-1.1"
        fixed = json.loads(prepare(Request.model_validate(raw))["modelRequest"]["messages"][1]["content"])
        self.assertNotIn("evidenceFallbackReason", fixed)
        self.assertNotIn("evidenceSource", fixed["tasks"][0])

    def test_http_auth_valid_and_rejected_evidence(self):
        app = FastAPI(); install_error_handlers(app)
        app.include_router(build_taskmatch_router())
        app.add_middleware(CommonMiddleware, max_body_bytes=1024 * 1024)
        with patch.dict(os.environ, {"NOTICE_AI_INTERNAL_TOKEN": "synthetic-323"}), TestClient(app) as client:
            auth = {"Authorization": "Bearer synthetic-323"}
            self.assertEqual(client.post("/internal/v1/task-matches/prepare", json=request()).status_code, 401)
            for source in ("ADOPTED_013", "EXTRACTION_CITATION"):
                prep = client.post("/internal/v1/task-matches/prepare", json=request(source), headers=auth)
                self.assertEqual(prep.status_code, 200, prep.text)
                result = client.post("/internal/v1/task-matches", json=completed(source), headers=auth)
                self.assertEqual(result.status_code, 200, result.text)
                self.assertEqual(result.json()["wireRequestSha256"], prep.json()["wireRequestSha256"])
            bad = request(); bad["fixedInput"]["tasks"][0]["noticeEvidenceIds"] = []
            self.assertEqual(client.post("/internal/v1/task-matches/prepare", json=bad, headers=auth).status_code, 422)
            bad = request(); bad["fixedInput"]["tasks"][0]["evidenceSource"] = "EXTRACTION_CITATION"
            self.assertEqual(client.post("/internal/v1/task-matches/prepare", json=bad, headers=auth).status_code, 422)


class TaskComparisonPromptTests(unittest.TestCase):
    def test_prompt_says_task_project_comparison_is_the_models_job(self):
        # 2026-11-17 prod: every task came back noncomparable because the model read "adopted DIRECT/EQUIVALENT
        # references" as a missing task-to-project link, although six projects with evidence were supplied.
        from notice_ai.be3_contract.taskmatch import prepare, Request, EVIDENCE_PROMPT
        import uuid
        task = dict(id=str(uuid.uuid4()), text="LLM API", noticeEvidenceIds=[str(uuid.uuid4())], evidenceSource="ADOPTED_013")
        fixed = dict(companyId=str(uuid.uuid4()), dataBasis="COMPANY_SHARED", profileRevisionId=str(uuid.uuid4()),
                     companyProfileVersion=1, noticeVersionId=str(uuid.uuid4()), tasks=[task], projects=[],
                     companyComparisonCompleted=True, evidenceFallbackReason=None)
        out = prepare(Request.model_validate(dict(requestId="r1", schemaVersion="task-match-1.2", fixedInput=fixed, model="gpt-5-mini")))
        system = out["modelRequest"]["messages"][0]["content"]
        self.assertEqual("task-match-prompt-1.2-secure2", out["promptVersion"])
        self.assertEqual(EVIDENCE_PROMPT, out["promptVersion"])
        for rule in ("There is no pre-made link between tasks and company projects", "notice side",
                     "a missing exact deliverable lowers relevance", "COMPANY_INFORMATION_INSUFFICIENT only when"):
            self.assertIn(rule, system)
