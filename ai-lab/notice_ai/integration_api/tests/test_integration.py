"""Integrated API tests. Run from ai-lab with the task-101 interpreter (parsing uses the task-102 interpreter):

  .venv-task101-evidence/Scripts/python.exe -m unittest discover -s notice_ai/integration_api/tests -t .

Skipped when the parser interpreter (NOTICE_AI_PARSER_PYTHON or the task-102 venv) is missing. No paid/external call.
"""
import json
import os
import shutil
import tempfile
import threading
import time
import unicodedata
import unittest
import uuid
import zipfile
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

from notice_ai.integration_api import policy
from notice_ai.integration_api.app import create_app
from notice_ai.integration_api.models import validate_document
from notice_ai.integration_api.parsing.document import Coverage, char_warnings
from notice_ai.integration_api.projection import ProjectionError, project_notice
from notice_ai.integration_api.subprocess_parser import SubprocessParser
from notice_ai.integration_api.textnorm import normalize, projection_text
from notice_ai.parse_api.models import ParsedDocument
from notice_ai.integration_api.tests import fixtures as fx

PARSER_OK = Path(policy.default_parser_python()).is_file()
PUBLIC_OK = PARSER_OK and all(p.is_file() for p, _, _ in fx.PUBLIC.values())
S = {}


def setUpModule():
    if not PUBLIC_OK:
        return
    S["tmp"] = Path(tempfile.mkdtemp(prefix="p105-test-"))
    S["files"] = fx.stage_files(S["tmp"] / "served", fx.make_synthetic(S["tmp"] / "syn") and S["tmp"] / "syn")
    S["srv"] = fx.FileServer(S["tmp"] / "served")
    S["parser"] = SubprocessParser()
    S["client"] = TestClient(create_app(S["tmp"] / "data", parser=S["parser"]))
    S["client"].__enter__()
    S["nv"] = str(uuid.uuid4())
    S["env"] = {}
    for name in ("J2.pdf", "H1.pdf", "E1.hwpx", "L4.hwpx", "list_numbering.docx", "S08_mixed.pdf"):
        S["env"][name] = parse(S["client"], name, nv=S["nv"])


def tearDownModule():
    if "client" in S:
        S["client"].__exit__(None, None, None)
        S["srv"].close()
        shutil.rmtree(S["tmp"], ignore_errors=True)


def body_for(name, nv=None, domain="NOTICE", **kw):
    p, fmt, _, sha = S["files"][name]
    return fx.parse_request(S["srv"], name, fmt, sha, p.stat().st_size, domain=domain,
                            notice_version_id=nv or str(uuid.uuid4()), company_id=str(uuid.uuid4()), **kw)


def parse(client, name, nv=None, headers=None):
    r = client.post("/internal/v1/document-processes", json=body_for(name, nv), headers=headers or {})
    assert r.status_code == 202, r.text
    s = fx.wait(client, r.json()["aiJobId"], headers=headers)
    out = client.get(f"/internal/v1/document-processes/{s['aiJobId']}/result", headers=headers or {}).json()
    assert "parsedDocument" in out, (name, s, out)
    return out


def nonspace(text):
    return "".join(unicodedata.normalize("NFKC", text).split())


def hwpx_reference(path):
    """Per paragraph (section, n): XML text of its own hp:t with tails (full) and t.text only (old parser)."""
    full, old = {}, {}
    with zipfile.ZipFile(path) as z:
        for sec in sorted(n for n in z.namelist() if n.startswith("Contents/section") and n.endswith(".xml")):
            root = ET.fromstring(z.read(sec))
            parent = {c: p for p in root.iter() for c in p}
            paras = [e for e in root.iter() if e.tag.rsplit("}", 1)[-1] == "p"]
            index = {id(p): i for i, p in enumerate(paras, 1)}
            for t in (e for e in root.iter() if e.tag.rsplit("}", 1)[-1] == "t"):
                node = parent.get(t)
                while node is not None and node.tag.rsplit("}", 1)[-1] != "p":
                    node = parent.get(node)
                key = (sec, index[id(node)])
                full[key] = full.get(key, "") + "".join(t.itertext())
                old[key] = old.get(key, "") + (t.text or "")
    return full, old


@unittest.skipUnless(PUBLIC_OK, "optional public regressions need parser and local sample pack; see ai-lab/README.md")
class Parsers(unittest.TestCase):
    def doc(self, name):
        return S["env"][name]["parsedDocument"]

    def test_results_validate_as_task100_and_integrated_models(self):
        for name in S["env"]:
            d = self.doc(name)
            ParsedDocument.model_validate(d)
            validate_document(d)

    def test_hwpx_characters_dropped_by_old_parser_are_read(self):
        for name, lost in (("E1.hwpx", 213), ("L4.hwpx", 220)):
            full, old = hwpx_reference(fx.PUBLIC[name][0])
            self.assertEqual(sum(len(nonspace(v)) for v in full.values()) - sum(len(nonspace(v)) for v in old.values()),
                             lost, name)
            got = {}
            for b in self.doc(name)["blocks"]:
                got[(b["location"]["section"], b["location"]["paragraph"])] = nonspace(b["text"])
            want = {k: nonspace(v) for k, v in full.items() if nonspace(v)}
            self.assertEqual(got, want, name)

    def test_hwpx_cells_and_merges(self):
        d = self.doc("L4.hwpx")
        ann = d["extensions"]["integration"]["blocks"]
        cells = [b for b in d["blocks"] if b["kind"] == "TABLE_CELL"]
        self.assertEqual(len(cells), 1212)
        self.assertTrue(any(ann[b["blockId"]]["table"]["rowSpan"] > 1 or ann[b["blockId"]]["table"]["columnSpan"] > 1
                            for b in cells))
        for b in cells:
            t = ann[b["blockId"]]["table"]
            self.assertEqual((t["row"], t["column"]), (b["location"]["row"], b["location"]["column"]))
            self.assertIsNone(b["location"]["page"])

    def test_pdf_control_characters_kept_reported_not_partial(self):
        d = self.doc("H1.pdf")
        raw = sum(b["text"].count("\x01") for b in d["blocks"])
        self.assertEqual(raw, 2925)
        self.assertFalse(any("\x01" in b["normalizedText"] for b in d["blocks"]))
        self.assertIn("CONTROL_CHARACTERS_IN_TEXT", [w["code"] for w in d["warnings"]])
        self.assertEqual(d["documentStatus"], "PARSED")

    def test_replacement_character_marks_unit_partial(self):
        rows = [{"text": "가�나", "location": {"page": 1}}, {"text": "정상", "location": {"page": 2}}]
        cov = Coverage()
        cov.ok("page:1")
        cov.ok("page:2")
        warnings, report = char_warnings(rows, lambda r: f"page:{r['location']['page']}", cov)
        self.assertEqual(cov.common()["missingUnits"], ["page:1"])
        self.assertEqual(cov.common()["state"], "PARTIAL")
        self.assertEqual(report["totals"], {"replacementChars": 1})
        self.assertIn("�", normalize("가�나"))  # not guessed, not removed
        self.assertEqual(projection_text("a\x01b"), "a b")

    def test_mixed_pdf_partial_with_reasons(self):
        d = self.doc("S08_mixed.pdf")
        self.assertEqual(d["documentStatus"], "PARTIAL")
        self.assertEqual(sorted(d["coverage"]["missingUnits"]), ["page:2", "page:4", "page:5", "page:6"])
        detail = d["extensions"]["integration"]["coverageDetail"]
        self.assertEqual([x["units"] for x in detail["partial"] if x["code"] == "LARGE_IMAGE_NOT_READ"], [["page:6"]])
        self.assertIn("page:6", d["coverage"]["processedUnits"])  # read, but known incomplete
        self.assertIn("page:6", d["extensions"]["parseApi"]["ocr"]["unitsThatMayNeedOcr"])

    def test_docx_list_markers(self):
        d = self.doc("list_numbering.docx")
        texts = [b["text"] for b in d["blocks"]]
        self.assertTrue(any(t.startswith("1. 직접 입력한") for t in texts))
        self.assertTrue(any(t.startswith("3) 괄호 번호") for t in texts))
        unit_text = "\n".join(u["text"] for u in d["units"])
        self.assertIn("1. 직접 입력한", unit_text)
        self.assertIn("3) 괄호 번호", unit_text)
        auto = [a["listMarker"] for a in d["extensions"]["integration"]["blocks"].values() if a.get("listMarker")
                and a["listMarker"]["enumerated"]]
        self.assertEqual([m["marker"] for m in auto], ["1.", "2."])
        self.assertFalse(any(m["inText"] for m in auto))
        self.assertFalse(any(t.startswith("1. 자동") for t in texts))  # no number written into text
        self.assertTrue(all(b["location"]["page"] is None for b in d["blocks"]))
        merged = [a["table"] for a in d["extensions"]["integration"]["blocks"].values() if a.get("table")
                  and a["table"]["rowSpan"] == 2]
        self.assertEqual(len(merged), 1)

    def test_invalid_location_is_rejected_by_typed_model(self):
        d = json.loads(json.dumps(self.doc("E1.hwpx")))
        d["blocks"][0]["location"]["page"] = 3
        with self.assertRaises(Exception):
            validate_document(d)
        ParsedDocument.model_validate(d)  # the task-100 model alone does not see it


@unittest.skipUnless(PUBLIC_OK, "optional public regressions need parser and local sample pack; see ai-lab/README.md")
class Projection(unittest.TestCase):
    def test_order_versions_and_hashes(self):
        envs = [S["env"][n] for n in ("J2.pdf", "E1.hwpx", "list_numbering.docx")]
        p = project_notice("t", envs, S["nv"])
        self.assertEqual([d["documentId"] for d in p["sourceManifest"]["documents"]],
                         [e["documentId"] for e in envs])
        seen = []
        for b in p["blocks"]:
            if not seen or seen[-1][0] != b["documentId"]:
                seen.append((b["documentId"], []))
            seen[-1][1].append(b["order"])
        self.assertEqual([s[0] for s in seen], [e["documentId"] for e in envs])
        self.assertTrue(all(o == sorted(o) for _, o in seen))
        self.assertEqual([d["parserVersion"] for d in p["sourceManifest"]["documents"]],
                         ["pymupdf-blocks-1", "python-hwpx-6.8.0-textextractor-1", "docling-2.140.0-docx-1"])

    def test_refusals(self):
        env = S["env"]["J2.pdf"]
        bare = json.loads(json.dumps(env["parsedDocument"]))
        bare["blocks"][3]["text"] += "x"
        cases = [(lambda: project_notice("t", [bare]), "BLOCK_TEXT_HASH_MISMATCH"),
                 (lambda: project_notice("t", [env, env]), "DUPLICATE_DOCUMENT_ID"),
                 (lambda: project_notice("t", [env], str(uuid.uuid4())), "NOTICE_VERSION_MISMATCH"),
                 (lambda: project_notice("t", []), "NO_DOCUMENTS")]
        for fn, code in cases:
            with self.assertRaises(ProjectionError) as cm:
                fn()
            self.assertEqual(cm.exception.code, code)


@unittest.skipUnless(PUBLIC_OK, "optional public regressions need parser and local sample pack; see ai-lab/README.md")
class CommonApp(unittest.TestCase):
    c = property(lambda self: S["client"])

    def test_auth_on_every_internal_route_health_open(self):
        with patch.dict(os.environ, {policy.AUTH_TOKEN_ENV: "t0k"}):
            for path in ("/internal/v1/document-processes", "/internal/v1/structuring/source-projection",
                         "/internal/v1/structuring/postprocess", "/internal/v1/rerank"):
                r = self.c.post(path, json={})
                self.assertEqual((r.status_code, r.json()["error"]["code"]), (401, "AUTHENTICATION_REQUIRED"), path)
            self.assertEqual(self.c.get("/internal/v1/document-processes/x").status_code, 401)
            self.assertEqual(self.c.get("/health/live").status_code, 200)
            r = self.c.post("/internal/v1/rerank", json={}, headers={"Authorization": "Bearer t0k"})
            self.assertEqual(r.status_code, 422)
            self.assertEqual(self.c.get("/health/ready").json()["auth"], "BEARER")

    def test_both_error_classes_one_body(self):
        r1 = self.c.get("/internal/v1/document-processes/apj-unknown")  # task 100 ApiError
        body = body_for("J2.pdf")
        body["parseSchemaMajor"] = 9
        r2 = self.c.post("/internal/v1/document-processes", json=body)  # task 100 ApiError 422
        r3 = self.c.post("/internal/v1/structuring/postprocess", json={  # task 101 ApiError 422
            "requestId": "x", "postprocessSchemaMajor": 0, "extraction": {
                "profile": "v9", "schemaVersion": "s", "segmentationVersion": "s", "stage1PromptVersion": "s",
                "stage2PromptVersion": "s"}, "requestedAreas": ["O"], "sourceScope": "FULL",
            "sourceManifest": {"title": "t", "documents": [{"documentId": "d", "contentVersion": 1,
                                                            "parseResultId": "p", "format": "PDF",
                                                            "documentStatus": "NO_TEXT", "blockCount": 0}]}})
        got = [(r.status_code, r.json()["error"]["code"], r.json()["meta"]["apiVersion"]) for r in (r1, r2, r3)]
        self.assertEqual(got, [(404, "RESOURCE_NOT_FOUND", "integration-api-0.1.0"),
                               (422, "PARSE_SCHEMA_UNSUPPORTED", "integration-api-0.1.0"),
                               (422, "PROMPT_PROFILE_UNSUPPORTED", "integration-api-0.1.0")])

    def test_validation_error_does_not_echo_url_or_text(self):
        body = body_for("J2.pdf")
        body["file"]["downloadUrl"] = "http://127.0.0.1:1/secret?signature=abc"
        body["file"]["sha256"] = "nothex"
        r = self.c.post("/internal/v1/document-processes", json=body)
        self.assertEqual(r.status_code, 422)
        self.assertNotIn("signature", r.text)
        self.assertEqual(r.json()["error"]["details"]["fields"], ["file.sha256"])

    def test_body_cap_content_length_and_chunked(self):
        with TestClient(create_app(S["tmp"] / "data-cap", parser=SubprocessParser(), max_body_bytes=1000,
                                   probe_on_start=False)) as c:
            r = c.post("/internal/v1/rerank", content=b"{" + b" " * 2000 + b"}",
                       headers={"Content-Type": "application/json"})
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (413, "PAYLOAD_TOO_LARGE"))
            r = c.post("/internal/v1/rerank", content=iter([b"{", b" " * 1500, b"}"]),
                       headers={"Content-Type": "application/json"})
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (413, "PAYLOAD_TOO_LARGE"))
            r = c.post("/internal/v1/rerank", content=iter([b"{}"]), headers={"Content-Type": "application/json"})
            self.assertEqual(r.status_code, 422)  # small chunked body is replayed to the route

    def test_request_id_echo_and_generated(self):
        r = self.c.get("/health/live", headers={"X-Request-Id": "abc-123"})
        self.assertEqual(r.headers["x-request-id"], "abc-123")
        r = self.c.get("/health/live", headers={"X-Request-Id": "bad id with spaces"})
        self.assertTrue(r.headers["x-request-id"].startswith("req_"))

    def test_status_kinds(self):
        nv = str(uuid.uuid4())
        got = {n: parse(self.c, n, nv)["parsedDocument"] for n in
               ("S07_scan_from_S01.pdf", "empty.docx", "S09_certificate.png", "J1.hwp")}
        self.assertEqual((got["S07_scan_from_S01.pdf"]["documentStatus"],
                          got["S07_scan_from_S01.pdf"]["coverage"]["state"]), ("NO_TEXT", "NOT_PROCESSED"))
        self.assertEqual((got["empty.docx"]["documentStatus"], got["empty.docx"]["coverage"]["state"]),
                         ("NO_TEXT", "COMPLETE"))
        self.assertEqual(got["S09_certificate.png"]["coverage"]["reasons"][0]["code"], "OCR_NOT_ENABLED")
        self.assertEqual(got["J1.hwp"]["coverage"]["reasons"][0]["code"], "LEGACY_HWP_NOT_IN_SERVICE_SCOPE")
        # a corrupt PDF is a document state, not a job failure
        (S["tmp"] / "served" / "broken.pdf").write_bytes(b"%PDF-1.4\n" + b"\x00garbage" * 50)
        S["files"]["broken.pdf"] = (S["tmp"] / "served" / "broken.pdf", "PDF", "SYNTHETIC",
                                    __import__("hashlib").sha256((S["tmp"] / "served" / "broken.pdf").read_bytes()).hexdigest())
        d = parse(self.c, "broken.pdf")["parsedDocument"]
        self.assertEqual(d["documentStatus"], "PARSE_FAILED")

    def test_new_attempt_new_result_old_bytes_unchanged(self):
        nv = str(uuid.uuid4())
        b1 = body_for("E1.hwpx", nv)
        r = self.c.post("/internal/v1/document-processes", json=b1)
        j1 = fx.wait(self.c, r.json()["aiJobId"])["aiJobId"]
        first = self.c.get(f"/internal/v1/document-processes/{j1}/result").content
        b2 = dict(b1, attemptNo=2, serviceJobId=str(uuid.uuid4()))  # a new attempt is a new serviceJobId
        j2 = fx.wait(self.c, self.c.post("/internal/v1/document-processes", json=b2).json()["aiJobId"])["aiJobId"]
        e1 = json.loads(first)
        e2 = self.c.get(f"/internal/v1/document-processes/{j2}/result").json()
        self.assertNotEqual(e1["parsedDocument"]["parseResultId"], e2["parsedDocument"]["parseResultId"])
        self.assertEqual(e1["parseIdentitySha256"], e2["parseIdentitySha256"])
        self.assertEqual(e1["parsedDocument"]["blocksSha256"], e2["parsedDocument"]["blocksSha256"])
        self.assertEqual(self.c.get(f"/internal/v1/document-processes/{j1}/result").content, first)


@unittest.skipUnless(PUBLIC_OK, "optional public regressions need parser and local sample pack; see ai-lab/README.md")
class Lifecycle(unittest.TestCase):
    def test_cancel_kills_running_child(self):
        held, release, seen = threading.Event(), threading.Event(), {}
        parser = SubprocessParser()

        def hook(ai_job_id, stage, progress):
            if stage == "PARSING" and not held.is_set() and parser.active():
                seen["active"] = parser.active()
                held.set()
                release.wait(30)

        data = S["tmp"] / "data-cancel"
        with TestClient(create_app(data, parser=parser, hook=hook)) as c:
            b = body_for("list_numbering.docx")
            job = c.post("/internal/v1/document-processes", json=b).json()["aiJobId"]
            self.assertTrue(held.wait(60))
            r = c.post(f"/internal/v1/document-processes/{job}/cancel",
                       json={"serviceJobId": b["serviceJobId"], "attemptNo": 1, "reasonCode": "USER_CANCELLED"})
            self.assertEqual(r.status_code, 200)
            release.set()
            s = fx.wait(c, job)
            self.assertEqual(s["status"], "CANCELLED")
            self.assertEqual(seen["active"], 1)
            self.assertEqual(parser.active(), 0)
            self.assertEqual(c.get(f"/internal/v1/document-processes/{job}/result").json()["error"]["code"],
                             "AI_RESULT_NOT_AVAILABLE")
            self.assertEqual(list((data / "work").iterdir()), [])

    def test_hard_timeout_is_parse_failed_not_partial(self):
        parser = SubprocessParser(timeout=1.0)
        with TestClient(create_app(S["tmp"] / "data-timeout", parser=parser)) as c:
            env = parse(c, "list_numbering.docx")
            d = env["parsedDocument"]
            self.assertEqual((d["documentStatus"], d["coverage"]["reasons"][0]["code"], d["blocks"]),
                             ("PARSE_FAILED", "PARSER_TIMEOUT", []))
            self.assertEqual(parser.active(), 0)

    def test_restart_closes_open_jobs_and_keeps_results(self):
        data = S["tmp"] / "data-restart"
        with TestClient(create_app(data, parser=SubprocessParser(), start_worker=False)) as c:
            job = c.post("/internal/v1/document-processes", json=body_for("J2.pdf")).json()["aiJobId"]
            (data / "work" / "leftover").mkdir(parents=True, exist_ok=True)
        with TestClient(create_app(data, parser=SubprocessParser())) as c:
            s = c.get(f"/internal/v1/document-processes/{job}").json()
            self.assertEqual((s["status"], s["error"]["details"]["cause"]), ("FAILED", "SERVICE_RESTARTED"))
            self.assertEqual(list((data / "work").iterdir()), [])

    def test_shutdown_closes_parser(self):
        parser = SubprocessParser()
        with TestClient(create_app(S["tmp"] / "data-close", parser=parser)):
            self.assertFalse(parser.closed)
        self.assertTrue(parser.closed)
        self.assertEqual(parser.active(), 0)

    def test_temp_dir_copy_removed(self):
        tmp = S["tmp"] / "ascii-temp"
        parser = SubprocessParser(temp_dir=str(tmp))
        with TestClient(create_app(S["tmp"] / "data-tempdir", parser=parser)) as c:
            self.assertEqual(parse(c, "E1.hwpx")["parsedDocument"]["documentStatus"], "PARSED")
        self.assertEqual(list(tmp.iterdir()), [])


@unittest.skipUnless(PUBLIC_OK, "optional public regressions need parser and local sample pack; see ai-lab/README.md")
class Readiness(unittest.TestCase):
    def test_missing_parser_interpreter_is_503_and_job_fails(self):
        with TestClient(create_app(S["tmp"] / "data-noparser", parser_python=str(S["tmp"] / "none.exe"))) as c:
            r = c.get("/health/ready")
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (503, "AI_SERVICE_UNAVAILABLE"))
            self.assertIn("PARSER_PROCESS_PARSER_PYTHON_NOT_FOUND", r.json()["error"]["details"]["problems"])
            job = c.post("/internal/v1/document-processes", json=body_for("J2.pdf")).json()["aiJobId"]
            s = fx.wait(c, job)
            self.assertEqual((s["status"], s["error"]["code"]), ("FAILED", "AI_PARSE_FAILED"))

    def test_docx_unavailable_only_affects_docx(self):
        parser = SubprocessParser()
        probe = json.loads(json.dumps(parser.probe()))
        probe["formats"]["DOCX"] = {"state": "UNAVAILABLE", "parserVersion": None, "reason": "ImportError"}
        parser._probe = probe
        with TestClient(create_app(S["tmp"] / "data-nodocx", parser=parser, probe_on_start=False)) as c:
            self.assertEqual(c.get("/health/ready").status_code, 200)
            d = parse(c, "list_numbering.docx")["parsedDocument"]
            self.assertEqual((d["documentStatus"], d["coverage"]["reasons"][0]["code"]),
                             ("UNSUPPORTED_FORMAT", "DOCX_PARSER_NOT_READY"))
            self.assertEqual(parse(c, "J2.pdf")["parsedDocument"]["documentStatus"], "PARSED")

    def test_required_model_missing_is_503_without_bm25_fallback(self):
        empty = S["tmp"] / "no-model"
        empty.mkdir(exist_ok=True)
        with TestClient(create_app(S["tmp"] / "data-nomodel", parser=SubprocessParser(), model_dir=str(empty),
                                   require_model=True)) as c:
            r = c.get("/health/ready")
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (503, "AI_MODEL_NOT_READY"), r.text)
            req = {"requestId": "r", "rerankSchemaMajor": 0, "purpose": "TASK_EVIDENCE",
                   "accessScope": {"companyId": "c1", "dataBasis": "COMPANY_SHARED"},
                   "queries": [{"queryId": "q", "text": "가", "textSha256": __import__("hashlib").sha256(
                       "가".encode()).hexdigest()}],
                   "candidates": [{"candidateId": "x", "kind": "COMPANY_DOCUMENT_UNIT", "text": "가",
                                   "textSha256": __import__("hashlib").sha256("가".encode()).hexdigest(),
                                   "scope": {"companyId": "c1"}}],
                   "options": {"scorer": "CROSS_ENCODER"}}
            r = c.post("/internal/v1/rerank", json=req)
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (503, "AI_MODEL_NOT_READY"))
            req["options"] = {"scorer": "BM25_ONLY"}
            r = c.post("/internal/v1/rerank", json=req)
            self.assertEqual((r.status_code, r.json()["scorer"]["name"]), (200, "BM25_ONLY"))


class OpenApi(unittest.TestCase):
    def test_package_openapi_is_generated_value(self):
        from notice_ai.integration_api.export import PACKAGE_OPENAPI, openapi
        self.assertEqual(json.loads(PACKAGE_OPENAPI.read_text(encoding="utf-8")), openapi())


if __name__ == "__main__":
    unittest.main()
