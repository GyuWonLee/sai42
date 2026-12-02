"""Required CI contract tests of the integrated app without source documents or model weights.

The integration suite gates its auth/error/readiness tests behind the public sample pack, so a clean checkout skips
them. These run the real ``create_app`` instead. The parser child is the CI interpreter itself
(``sys.executable``): it has PyMuPDF but not python-hwpx/Docling, so PDF goes through the real subprocess path and
the missing HWPX/DOCX libraries must show up as readiness problems, not as success. Files are generated here and
served from 127.0.0.1. No paid/external call, no model download.
"""
import copy
import hashlib
import importlib.util
import json
import os
import sys
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

from notice_ai.evidence_api.tests import fixtures as evidence_fixture
from notice_ai.integration_api import policy
from notice_ai.integration_api.app import create_app
from notice_ai.integration_api.projection import ProjectionError, project_notice
from notice_ai.integration_api.tests import fixtures as fx

BASE = "/internal/v1/document-processes"
NOTICE_VERSION = "00000000-0000-4000-8000-0000000000c1"
INTERNAL_ROUTES = ("/internal/v1/document-processes", "/internal/v1/structuring/source-projection",
                   "/internal/v1/structuring/postprocess", "/internal/v1/rerank",
                   "/internal/v1/company-extractions/prepare", "/internal/v1/company-extractions/postprocess")
HAVE_HWPX = importlib.util.find_spec("hwpx") is not None


def _sha(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _make_files(folder):
    import pymupdf
    pages = {"notice_a.pdf": ["합성 공고 A — 시험용, 실제 공고 아님", "참가자격: 소프트웨어사업자", "제출서류: 사업자등록증"],
             "notice_b.pdf": ["합성 공고 B — 과업 범위", "과업: 문서 검색 기능 구축"]}
    for name, lines in pages.items():
        doc = pymupdf.open()
        page = doc.new_page()
        for i, line in enumerate(lines):
            page.insert_text((60, 80 + 24 * i), line, fontname="korea", fontsize=11)
        doc.save(folder / name)
    pix = pymupdf.Pixmap(pymupdf.csRGB, pymupdf.IRect(0, 0, 32, 32), False)
    pix.clear_with(180)
    (folder / "scan.png").write_bytes(pix.tobytes("png"))
    (folder / "broken.pdf").write_bytes(b"%PDF-1.4\n" + b"\x00garbage" * 50)


class IntegratedAppContract(unittest.TestCase):
    """One app per class with the CI interpreter as parser child."""

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(prefix="ai-ci-contract-")
        cls.root = Path(cls.tmp.name)
        cls.served = cls.root / "served"
        cls.served.mkdir()
        _make_files(cls.served)
        cls.server = fx.FileServer(cls.served)
        cls.app = create_app(cls.root / "data", parser_python=sys.executable, lock_path=cls.root / "res.lock")
        cls.client = TestClient(cls.app)
        cls.client.__enter__()

    @classmethod
    def tearDownClass(cls):
        cls.client.__exit__(None, None, None)
        cls.server.close()
        cls.tmp.cleanup()

    def request_for(self, name, fmt, notice_version=NOTICE_VERSION):
        data = (self.served / name).read_bytes()
        return fx.parse_request(self.server, name, fmt, hashlib.sha256(data).hexdigest(), len(data),
                                notice_version_id=notice_version)

    def parse(self, name, fmt, notice_version=NOTICE_VERSION):
        r = self.client.post(BASE, json=self.request_for(name, fmt, notice_version))
        self.assertEqual(r.status_code, 202, r.text)
        status = fx.wait(self.client, r.json()["aiJobId"], timeout=120)
        self.assertEqual(status["status"], "SUCCEEDED", status)
        r = self.client.get(f"{BASE}/{status['aiJobId']}/result")
        self.assertEqual(r.status_code, 200, r.text)
        return r.json()

    # ---- auth, error envelope, body cap, request id -------------------------------------------------------------
    def test_auth_on_every_internal_route_health_open(self):
        with patch.dict(os.environ, {policy.AUTH_TOKEN_ENV: "ci-synthetic-token"}):
            for path in INTERNAL_ROUTES:
                r = self.client.post(path, json={})
                self.assertEqual((r.status_code, r.json()["error"]["code"]), (401, "AUTHENTICATION_REQUIRED"), path)
                r = self.client.post(path, json={}, headers={"Authorization": "Bearer wrong"})
                self.assertEqual(r.status_code, 401, path)
            self.assertEqual(self.client.get(f"{BASE}/x").status_code, 401)
            self.assertEqual(self.client.get("/health/live").status_code, 200)
            r = self.client.post("/internal/v1/rerank", json={}, headers={"Authorization": "Bearer ci-synthetic-token"})
            self.assertEqual(r.status_code, 422)

    def test_error_classes_share_one_envelope(self):
        r1 = self.client.get(f"{BASE}/apj-unknown")
        body = self.request_for("notice_a.pdf", "PDF")
        body["parseSchemaMajor"] = 9
        r2 = self.client.post(BASE, json=body)
        bad = evidence_fixture.secure_request()
        bad["extraction"]["profile"] = "v9"
        r3 = self.client.post("/internal/v1/structuring/postprocess", json=bad)
        got = [(r.status_code, r.json()["error"]["code"], r.json()["meta"]["apiVersion"]) for r in (r1, r2, r3)]
        self.assertEqual(got, [(404, "RESOURCE_NOT_FOUND", "integration-api-0.1.0"),
                               (422, "PARSE_SCHEMA_UNSUPPORTED", "integration-api-0.1.0"),
                               (422, "SECURE_CONTRACT_REQUIRED", "integration-api-0.1.0")])

    def test_validation_error_does_not_echo_url(self):
        body = self.request_for("notice_a.pdf", "PDF")
        body["file"]["downloadUrl"] = "http://127.0.0.1:1/secret?signature=abc"
        body["file"]["sha256"] = "nothex"
        r = self.client.post(BASE, json=body)
        self.assertEqual(r.status_code, 422)
        self.assertNotIn("signature", r.text)
        self.assertEqual(r.json()["error"]["details"]["fields"], ["file.sha256"])

    def test_body_cap_content_length_and_chunked(self):
        with TestClient(create_app(self.root / "data-cap", parser_python=sys.executable, max_body_bytes=1000,
                                   probe_on_start=False, lock_path=self.root / "res.lock")) as c:
            r = c.post("/internal/v1/rerank", content=b"{" + b" " * 2000 + b"}",
                       headers={"Content-Type": "application/json"})
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (413, "PAYLOAD_TOO_LARGE"))
            r = c.post("/internal/v1/rerank", content=iter([b"{", b" " * 1500, b"}"]),
                       headers={"Content-Type": "application/json"})
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (413, "PAYLOAD_TOO_LARGE"))
            r = c.post("/internal/v1/rerank", content=iter([b"{}"]), headers={"Content-Type": "application/json"})
            self.assertEqual(r.status_code, 422)

    def test_request_id_echo_and_generated(self):
        r = self.client.get("/health/live", headers={"X-Request-Id": "ci-abc-123"})
        self.assertEqual(r.headers["x-request-id"], "ci-abc-123")
        r = self.client.get("/health/live", headers={"X-Request-Id": "bad id with spaces"})
        self.assertTrue(r.headers["x-request-id"].startswith("req_"))

    # ---- readiness: missing pieces are 503, never a silent success ----------------------------------------------
    def test_readiness_reports_parser_libraries_of_the_child(self):
        r = self.client.get("/health/ready")
        if HAVE_HWPX:  # full parser env: HWPX must be READY
            self.assertNotIn("HWPX_PARSER_UNAVAILABLE", json.dumps(r.json()))
            return
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (503, "AI_SERVICE_UNAVAILABLE"))
        details = r.json()["error"]["details"]
        self.assertIn("HWPX_PARSER_UNAVAILABLE", details["problems"])
        self.assertNotIn("PDF_PARSER_UNAVAILABLE", details["problems"])
        self.assertEqual(details["components"]["parsing"]["formats"]["PDF"]["state"], "READY")

    def test_missing_parser_interpreter_is_503_and_job_fails(self):
        with TestClient(create_app(self.root / "data-noparser", parser_python=str(self.root / "none" / "python"),
                                   lock_path=self.root / "res.lock")) as c:
            r = c.get("/health/ready")
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (503, "AI_SERVICE_UNAVAILABLE"))
            self.assertIn("PARSER_PROCESS_PARSER_PYTHON_NOT_FOUND", r.json()["error"]["details"]["problems"])
            r = c.post(BASE, json=self.request_for("notice_a.pdf", "PDF"))
            self.assertEqual(r.status_code, 202, r.text)
            s = fx.wait(c, r.json()["aiJobId"], timeout=60)
            self.assertEqual((s["status"], s["error"]["code"]), ("FAILED", "AI_PARSE_FAILED"))

    def test_required_model_missing_is_503_without_bm25_fallback(self):
        empty = self.root / "no-model"
        empty.mkdir(exist_ok=True)
        with TestClient(create_app(self.root / "data-nomodel", parser_python=sys.executable, model_dir=str(empty),
                                   require_model=True, lock_path=self.root / "res.lock")) as c:
            r = c.get("/health/ready")
            self.assertEqual(r.status_code, 503)
            self.assertIn(r.json()["error"]["code"], ("AI_MODEL_NOT_READY", "AI_SERVICE_UNAVAILABLE"))
            self.assertIn("MODEL", json.dumps(r.json()["error"]))
            req = {"requestId": "r", "rerankSchemaMajor": 0, "purpose": "TASK_EVIDENCE",
                   "accessScope": {"companyId": "c1", "dataBasis": "COMPANY_SHARED"},
                   "queries": [{"queryId": "q", "text": "문서 검색", "textSha256": _sha("문서 검색")}],
                   "candidates": [{"candidateId": "x", "kind": "COMPANY_DOCUMENT_UNIT", "text": "문서 검색 구축 실적",
                                   "textSha256": _sha("문서 검색 구축 실적"), "scope": {"companyId": "c1"}}],
                   "options": {"scorer": "CROSS_ENCODER"}}
            r = c.post("/internal/v1/rerank", json=req)
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (503, "AI_MODEL_NOT_READY"))
            req["options"] = {"scorer": "BM25_ONLY"}
            r = c.post("/internal/v1/rerank", json=req)
            self.assertEqual((r.status_code, r.json()["scorer"]["name"]), (200, "BM25_ONLY"))
            other = copy.deepcopy(req)
            other["candidates"][0]["scope"] = {"companyId": "c2"}  # another company's candidate: whole request refused
            self.assertEqual(c.post("/internal/v1/rerank", json=other).status_code, 422)

    # ---- real parser child → projection → stage-one preparation -------------------------------------------------
    def test_real_pdf_child_projection_and_stage_one(self):
        envs = [self.parse("notice_a.pdf", "PDF"), self.parse("notice_b.pdf", "PDF")]
        for env in envs:
            doc = env["parsedDocument"]
            self.assertEqual(doc["documentStatus"], "PARSED")
            self.assertGreater(len(doc["blocks"]), 0)
            for b in doc["blocks"]:
                self.assertEqual(b["textSha256"], _sha(b["text"]))
        text = "\n".join(b["text"] for b in envs[0]["parsedDocument"]["blocks"])
        self.assertIn("참가자격", text)

        r = self.client.post("/internal/v1/structuring/source-projection",
                             json={"title": "합성 CI 공고", "noticeVersionId": NOTICE_VERSION, "parseResults": envs})
        self.assertEqual(r.status_code, 200, r.text)
        proj = r.json()
        self.assertEqual([d["documentId"] for d in proj["sourceManifest"]["documents"]],
                         [e["documentId"] for e in envs])
        for d in proj["sourceManifest"]["documents"]:
            orders = [b["order"] for b in proj["blocks"] if b["documentId"] == d["documentId"]]
            self.assertEqual(orders, sorted(orders))
            self.assertEqual(d["blockCount"], len(orders))

        r = self.client.post("/internal/v1/structuring/postprocess", json=evidence_fixture.secure_request())
        self.assertEqual(r.status_code, 200, r.text)
        self.assertEqual(r.json()["nextModelRequest"]["stage"], "stage1")

        bare = copy.deepcopy(envs[0]["parsedDocument"])
        bare["blocks"][0]["text"] += "x"
        cases = [(lambda: project_notice("t", [bare]), "BLOCK_TEXT_HASH_MISMATCH"),
                 (lambda: project_notice("t", [envs[0], envs[0]]), "DUPLICATE_DOCUMENT_ID"),
                 (lambda: project_notice("t", [envs[0]], str(uuid.uuid4())), "NOTICE_VERSION_MISMATCH"),
                 (lambda: project_notice("t", []), "NO_DOCUMENTS")]
        for fn, code in cases:
            with self.assertRaises(ProjectionError) as cm:
                fn()
            self.assertEqual(cm.exception.code, code)
        r = self.client.post("/internal/v1/structuring/source-projection",
                             json={"title": "t", "noticeVersionId": str(uuid.uuid4()), "parseResults": envs})
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (422, "NOTICE_VERSION_MISMATCH"))

    def test_document_problems_are_states_not_job_failures(self):
        png = self.parse("scan.png", "PNG")["parsedDocument"]
        self.assertEqual(png["documentStatus"], "UNSUPPORTED_FORMAT")
        self.assertEqual(png["coverage"]["reasons"][0]["code"], "OCR_NOT_ENABLED")
        broken = self.parse("broken.pdf", "PDF")["parsedDocument"]
        self.assertEqual(broken["documentStatus"], "PARSE_FAILED")
        mismatch = self.parse("notice_a.pdf", "HWPX")["parsedDocument"]
        self.assertEqual(mismatch["documentStatus"], "UNSUPPORTED_FORMAT")
        self.assertEqual(mismatch["coverage"]["reasons"][0]["code"], "DECLARED_FORMAT_MISMATCH")


if __name__ == "__main__":
    unittest.main()
