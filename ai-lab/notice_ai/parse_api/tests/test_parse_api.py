"""Task 100 document-parsing API tests. Offline: files come from a local http.server on 127.0.0.1 (auto port),
the API runs in TestClient, data folders are temporary. Public notice files are only read.

Run from ai-lab/: .venv-notice-api/Scripts/python.exe -m unittest notice_ai.parse_api.tests.test_parse_api
"""
import functools
import hashlib
import http.server
import json
import os
import shutil
import tempfile
import threading
import time
import unittest
import uuid
import warnings
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest import mock

warnings.filterwarnings("ignore", category=DeprecationWarning)
try:
    from fastapi.testclient import TestClient
except ImportError:  # research venv without fastapi: skip, as notice_ai/tests/test_api.py does
    raise unittest.SkipTest("fastapi not installed (use ai-lab/.venv-notice-api)")

from ...envelope import content_sha256  # noqa: E402
from ...ingest import _blocks_sha, _parse_hwpx, _parse_pdf  # noqa: E402
from .. import policy  # noqa: E402
from ..app import create_app  # noqa: E402
from ..models import JobStatusBody, ParseResultEnvelope  # noqa: E402
from ..service import ParseService, parse_identity  # noqa: E402
from .fixtures import PUBLIC, RAW, make_all  # noqa: E402

BASE = "/internal/v1/document-processes"
HAVE_PUBLIC = all((RAW / n).exists() for n in PUBLIC)
SECRET_MARKERS = ("signature=", "downloadUrl", "Bearer ")


class _Quiet(http.server.SimpleHTTPRequestHandler):
    hits = []

    def log_message(self, *args):
        _Quiet.hits.append(self.path)


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


class Base(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.files = Path(tempfile.mkdtemp(prefix="p100-files-"))
        make_all(cls.files)
        for name in PUBLIC:
            if (RAW / name).exists():
                shutil.copyfile(RAW / name, cls.files / name)  # served copy; originals are never opened for write
        handler = functools.partial(_Quiet, directory=str(cls.files))
        cls.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        cls.port = cls.httpd.server_address[1]
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()
        shutil.rmtree(cls.files, ignore_errors=True)

    def setUp(self):
        self.data = Path(tempfile.mkdtemp(prefix="p100-data-"))
        self.clients = []

    def tearDown(self):
        for c in self.clients:
            c.close()
        shutil.rmtree(self.data, ignore_errors=True)

    def client(self, **kw):
        c = TestClient(create_app(self.data, **kw))
        self.clients.append(c)
        return c

    def req(self, name, fmt, *, domain="NOTICE", attempt=1, doc_id=None, version=1, file_sha=None, size=None,
            expires="2030-01-01T00:00:00Z", outputs=("BLOCKS", "UNITS"), major=0, url_name=None, service_job=None):
        path = self.files / name
        nv = str(uuid.uuid4())
        scope = {"noticeVersionId": nv} if domain == "NOTICE" else {"companyId": str(uuid.uuid4())}
        return {
            "serviceJobId": service_job or str(uuid.uuid4()), "attemptNo": attempt, "documentDomain": domain,
            "documentId": doc_id or str(uuid.uuid4()), "contentVersion": version,
            "noticeVersionId": nv if domain == "NOTICE" else None, "accessScope": scope,
            "file": {"downloadUrl": f"http://127.0.0.1:{self.port}/{url_name or name}?signature=SECRETSIG{uuid.uuid4().hex[:6]}",
                     "expiresAt": expires, "fileFormat": fmt, "fileName": name,
                     "sizeBytes": size or (path.stat().st_size if path.exists() else 1),
                     "sha256": file_sha or (sha(path) if path.exists() else "0" * 64)},
            "requestedOutputs": list(outputs), "parseSchemaMajor": major, "resultDelivery": "POLLING",
        }

    def post(self, c, body, status=202):
        r = c.post(BASE, json=body)
        self.assertEqual(r.status_code, status, r.text)
        return r.json()

    def status(self, c, aj):
        r = c.get(f"{BASE}/{aj}")
        self.assertEqual(r.status_code, 200, r.text)
        JobStatusBody.model_validate(r.json())
        return r.json()

    def wait(self, c, aj, timeout=60):
        end = time.time() + timeout
        while time.time() < end:
            s = self.status(c, aj)
            if s["status"] not in ("QUEUED", "PROCESSING"):
                return s
            time.sleep(0.03)
        self.fail(f"job {aj} not finished")

    def run_job(self, c, body):
        acc = self.post(c, body)
        return acc, self.wait(c, acc["aiJobId"])

    def result(self, c, aj):
        r = c.get(f"{BASE}/{aj}/result")
        self.assertEqual(r.status_code, 200, r.text)
        env = r.json()
        ParseResultEnvelope.model_validate(env)
        self.assertEqual(env["resultContentSha256"], content_sha256(env))
        return env, r.content

    def doc_of(self, c, body):
        acc, st = self.run_job(c, body)
        self.assertEqual(st["status"], "SUCCEEDED", st)
        env, _ = self.result(c, acc["aiJobId"])
        return st, env["parsedDocument"], env

    def check_blocks(self, doc):
        blocks = doc["blocks"]
        if not blocks:
            self.assertIsNone(doc["blocksSha256"])
            return
        bs = _blocks_sha(blocks)
        self.assertEqual(doc["blocksSha256"], bs)
        self.assertEqual([b["order"] for b in blocks], list(range(1, len(blocks) + 1)))
        for b in blocks:
            self.assertEqual(b["spanKey"], f"{b['blockId']}@{bs[:12]}")
            self.assertEqual(b["textSha256"], hashlib.sha256(b["text"].encode("utf-8")).hexdigest())
            self.assertEqual(b["kind"], "TEXT")  # parsers give no heading/cell structure
        seg = doc["extensions"]["parseApi"]["segmentation"]
        if seg["state"] == "DONE":
            self.assertTrue(seg["allSourceBlocksAccountedFor"])
            covered = {i for u in doc["units"] for i in u["blockIds"]}
            covered |= {i for d in seg["duplicatePages"] for i in d["originalBlockIds"]}
            covered |= {e["blockId"] for e in seg["excludedBlocks"]}
            self.assertEqual(covered, {b["blockId"] for b in blocks})
            text = {b["blockId"]: b["text"] for b in blocks}
            for u in doc["units"]:
                self.assertEqual(u["text"], "\n".join(text[i] for i in u["blockIds"]))
                self.assertEqual(u["charCount"], len(u["text"]))


@unittest.skipUnless(HAVE_PUBLIC, "public notice samples missing")
class RealFiles(Base):
    def test_public_pdf_end_to_end_matches_ingest(self):
        c = self.client()
        for name in ("H1.pdf", "J2.pdf"):
            body = self.req(name, "PDF")
            st, doc, env = self.doc_of(c, body)
            self.assertEqual((doc["documentStatus"], doc["coverage"]["state"]), ("PARSED", "COMPLETE"))
            self.assertEqual(st["documentStatus"], "PARSED")
            self.assertEqual(env["file"]["sha256"], sha(RAW / name))
            self.assertEqual(doc["versions"]["parserVersion"], "pymupdf-blocks-1")
            ref = _parse_pdf(self.files / name, body["documentId"])
            self.assertEqual([{k: b[k] for k in ("blockId", "documentId", "location", "text")} for b in doc["blocks"]], ref)
            self.check_blocks(doc)
            self.assertGreater(len(doc["units"]), 0)
            self.assertEqual(env["accessScope"], body["accessScope"])

    def test_public_hwpx(self):
        c = self.client()
        body = self.req("D1.hwpx", "HWPX")
        _, doc, _ = self.doc_of(c, body)
        self.assertEqual(doc["documentStatus"], "PARSED")
        self.assertEqual(doc["versions"]["parserVersion"], "hwpx-xml-1")
        ref = _parse_hwpx(self.files / "D1.hwpx", body["documentId"])
        self.assertEqual([{k: b[k] for k in ("blockId", "documentId", "location", "text")} for b in doc["blocks"]], ref)
        self.assertTrue(all(b["location"]["page"] is None and b["locationKind"] == "HWPX_PARAGRAPH" for b in doc["blocks"]))
        self.assertIn("TABLE_CELL_STRUCTURE_NOT_EXTRACTED", [w["code"] for w in doc["warnings"]])
        self.check_blocks(doc)


class Synthetic(Base):
    def test_company_document(self):
        c = self.client()
        st, doc, env = self.doc_of(c, self.req("company.pdf", "PDF", domain="COMPANY"))
        self.assertEqual(doc["documentDomain"], "COMPANY")
        self.assertIsNone(env["noticeVersionId"])
        self.assertIn("계약금액: 금 삼억원정 (300,000,000원, 부가세 포함)", [b["text"] for b in doc["blocks"]])
        self.check_blocks(doc)

    def test_synthetic_hwpx_table_paragraph_is_not_a_cell(self):
        _, doc, _ = self.doc_of(self.client(), self.req("synthetic.hwpx", "HWPX"))
        self.assertEqual([b["location"]["table"] for b in doc["blocks"]], [None, 1])
        self.assertEqual({b["kind"] for b in doc["blocks"]}, {"TEXT"})

    def test_mixed_pdf_is_partial_with_named_pages(self):
        _, doc, _ = self.doc_of(self.client(), self.req("mixed.pdf", "PDF"))
        cov = doc["coverage"]
        self.assertEqual((doc["documentStatus"], cov["state"]), ("PARTIAL", "PARTIAL"))
        self.assertEqual(cov["missingUnits"], ["page:2"])
        self.assertEqual(cov["processedUnits"], ["page:1", "page:3"])  # page 3: no text, no images, no drawings
        ext = doc["extensions"]["parseApi"]
        self.assertEqual(ext["scan"]["status"], "PARTIAL_SUSPECTED")
        self.assertEqual(ext["scan"]["pagesWithoutText"], ["page:2", "page:3"])
        self.assertEqual([p["status"] for p in ext["processingUnits"]], ["TEXT", "SCAN_OR_IMAGE_SUSPECTED", "EMPTY_PAGE"])

    def test_image_only_pdf_is_no_text_not_success(self):
        st, doc, _ = self.doc_of(self.client(), self.req("scan.pdf", "PDF"))
        self.assertEqual((doc["documentStatus"], doc["coverage"]["state"]), ("NO_TEXT", "NOT_PROCESSED"))
        self.assertEqual(doc["extensions"]["parseApi"]["scan"]["status"], "FULL_SUSPECTED")
        self.assertEqual(doc["blocks"], [])
        self.assertEqual(doc["extensions"]["parseApi"]["segmentation"]["state"], "NO_BLOCKS")

    def test_corrupt_pdf_is_parse_failed(self):
        _, doc, _ = self.doc_of(self.client(), self.req("corrupt.pdf", "PDF"))
        self.assertEqual(doc["documentStatus"], "PARSE_FAILED")
        self.assertEqual(doc["extensions"]["parseApi"]["error"]["code"], "PARSER_ERROR")

    def test_format_mismatch_unsupported_and_jpg_normalised(self):
        c = self.client()
        cases = [("notpdf.pdf", "PDF", "DECLARED_FORMAT_MISMATCH"), ("company.pdf", "HWPX", "DECLARED_FORMAT_MISMATCH"),
                 ("doc.docx", "DOCX", "DOCX_PARSER_NOT_READY"), ("image.png", "PNG", "OCR_NOT_AVAILABLE"),
                 ("photo.jpg", "JPG", "OCR_NOT_AVAILABLE"), ("photo.jpg", "JPEG", "OCR_NOT_AVAILABLE")]
        if (RAW / "J1.hwp").exists():
            shutil.copyfile(RAW / "J1.hwp", self.files / "J1.hwp")
            cases.append(("J1.hwp", "HWP", "LEGACY_HWP_NOT_IN_SERVICE_SCOPE"))
        for name, fmt, reason in cases:
            with self.subTest(name=name, fmt=fmt):
                _, doc, env = self.doc_of(c, self.req(name, fmt))
                self.assertEqual(doc["documentStatus"], "UNSUPPORTED_FORMAT")
                self.assertEqual(doc["coverage"]["reasons"][0]["code"], reason)
                self.assertEqual(doc["coverage"]["state"], "NOT_PROCESSED")
        _, doc, _ = self.doc_of(c, self.req("photo.jpg", "JPG"))
        self.assertEqual(doc["extensions"]["parseApi"]["format"]["declaredNormalized"], "JPEG")

    def test_page_limit_and_time_budget_leave_named_missing_pages(self):
        c = self.client()
        with mock.patch.object(policy, "MAX_PDF_PAGES", 2):
            _, doc, _ = self.doc_of(c, self.req("five.pdf", "PDF"))
        self.assertEqual(doc["documentStatus"], "PARTIAL")
        self.assertEqual(doc["coverage"]["reasons"], [{"code": "PAGE_LIMIT_EXCEEDED", "units": ["page:3", "page:4", "page:5"]}])

        ticks = iter(range(0, 10_000, 50))  # each clock read advances 50 s; budget 120 s
        svc = ParseService(self.data / "budget", clock=lambda: next(ticks))
        c2 = TestClient(create_app(service=svc))
        self.clients.append(c2)
        _, doc, _ = self.doc_of(c2, self.req("five.pdf", "PDF"))
        reasons = {r["code"]: r["units"] for r in doc["coverage"]["reasons"]}
        self.assertIn("TIME_BUDGET_EXCEEDED", reasons)
        self.assertEqual(doc["coverage"]["processedUnits"] + reasons["TIME_BUDGET_EXCEEDED"],
                         [f"page:{i}" for i in range(1, 6)])

    def test_units_not_requested(self):
        _, doc, _ = self.doc_of(self.client(), self.req("company.pdf", "PDF", outputs=("BLOCKS",)))
        self.assertEqual(doc["units"], [])
        self.assertIsNone(doc["versions"]["segmentationVersion"])
        self.assertEqual(doc["extensions"]["parseApi"]["segmentation"]["state"], "NOT_REQUESTED")


class PdfBundle(unittest.TestCase):
    """A notice that attaches every document as one ZIP of PDFs is read as one PDF in member order."""

    def _zip(self, folder, members):
        import zipfile
        path = Path(folder) / "bundle.zip"
        with zipfile.ZipFile(path, "w") as z:
            for name, data in members:
                z.writestr(name, data)
        return path

    def _pdf(self, text):
        import fitz
        with fitz.open() as doc:
            doc.new_page().insert_text((72, 72), text)
            return doc.tobytes()

    def test_zip_of_pdfs_is_detected_as_pdf_and_parsed_in_member_order(self):
        from notice_ai.parse_api.formats import detect
        from notice_ai.parse_api.parser import parse_file
        with tempfile.TemporaryDirectory() as d:
            path = self._zip(d, [("b/2. second.pdf", self._pdf("Second document")), ("b/1. first.pdf", self._pdf("First document"))])
            self.assertEqual("PDF", detect(path))
            kw = dict(parse_result_id="p", document_id="d", content_version=1, document_domain="NOTICE",
                      file_sha256="0" * 64, requested_outputs=["BLOCKS"])
            other = parse_file(path, declared_format="OTHER", **kw)
            self.assertEqual("DECLARED_FORMAT_MISMATCH", other["extensions"]["parseApi"]["error"]["code"])
            self.assertEqual("PDF", other["extensions"]["parseApi"]["format"]["detected"])
            doc = parse_file(path, declared_format="PDF", **kw)
            self.assertEqual("PARSED", doc["documentStatus"])
            texts = [b["text"] for b in doc["blocks"]]
            self.assertEqual(["First document", "Second document"], texts)
            self.assertEqual([1, 2], [b["location"]["page"] for b in doc["blocks"]])
            self.assertEqual(["b/1. first.pdf", "b/2. second.pdf"], doc["extensions"]["parseApi"]["bundle"]["members"])

    def test_zip_with_hwpx_members_reads_hwpx_and_names_the_rest_not_read(self):
        # A notice attached its announcement and RFP as HWPX inside one ZIP together with HWP and XLSX files.
        from notice_ai.parse_api.formats import detect
        from notice_ai.parse_api.parser import parse_file
        from notice_ai.parse_api.tests.fixtures import make_all
        with tempfile.TemporaryDirectory() as d:
            make_all(d)
            hwpx = (Path(d) / "synthetic.hwpx").read_bytes()
            path = self._zip(d, [("2. rfp.hwpx", hwpx), ("1. notice.hwpx", hwpx), ("3. special.hwp", b"\xd0\xcf\x11\xe0HWP"),
                                 ("6. ref.pdf", self._pdf("Reference"))])
            self.assertEqual("HWPX", detect(path))
            kw = dict(parse_result_id="p", document_id="d", content_version=1, document_domain="NOTICE",
                      file_sha256="0" * 64, requested_outputs=["BLOCKS"])
            doc = parse_file(path, declared_format="HWPX", **kw)
            self.assertEqual("PARTIAL", doc["documentStatus"])
            sections = [b["location"]["section"] for b in doc["blocks"]]
            self.assertTrue(sections[0].startswith("1. notice.hwpx!Contents/section"))
            self.assertTrue(sections[-1].startswith("2. rfp.hwpx!Contents/section"))
            self.assertEqual(len(doc["blocks"]), len({b["blockId"] for b in doc["blocks"]}))
            self.assertEqual({"d"}, {b["documentId"] for b in doc["blocks"]})
            reasons = {r["code"]: r["units"] for r in doc["coverage"]["reasons"]}
            self.assertEqual(["member:3. special.hwp", "member:6. ref.pdf"], reasons["BUNDLE_MEMBER_NOT_READ"])

    def test_zip_with_any_non_pdf_member_stays_unsupported(self):
        from notice_ai.parse_api.formats import detect
        with tempfile.TemporaryDirectory() as d:
            path = self._zip(d, [("a.pdf", self._pdf("A")), ("b.hwp", b"HWP Document File")])
            self.assertIsNone(detect(path))


class JobFailures(Base):
    def test_expired_url_is_not_downloaded(self):
        c = self.client()
        _Quiet.hits.clear()
        body = self.req("company.pdf", "PDF", expires="2020-01-01T00:00:00Z")
        acc, st = self.run_job(c, body)
        self.assertEqual((st["status"], st["error"]["code"], st["error"]["retryable"]), ("FAILED", "SIGNED_URL_EXPIRED", True))
        self.assertEqual(_Quiet.hits, [])
        r = c.get(f"{BASE}/{acc['aiJobId']}/result")
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (409, "AI_RESULT_NOT_AVAILABLE"))

    def test_hash_mismatch(self):
        _, st = self.run_job(self.client(), self.req("company.pdf", "PDF", file_sha="a" * 64))
        self.assertEqual((st["status"], st["error"]["code"], st["error"]["retryable"]), ("FAILED", "HASH_MISMATCH", False))
        self.assertIsNone(st["parseResultId"])

    def test_download_404(self):
        _, st = self.run_job(self.client(), self.req("company.pdf", "PDF", url_name="missing.pdf"))
        self.assertEqual((st["error"]["code"], st["error"]["details"]), ("DOWNLOAD_FAILED", {}))
        self.assertEqual(st["error"]["message"], "HTTP 404")

    def test_file_too_large(self):
        c = self.client()
        r = c.post(BASE, json=self.req("company.pdf", "PDF", size=policy.MAX_FILE_BYTES + 1))
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (413, "FILE_TOO_LARGE"))
        with mock.patch.object(policy, "MAX_FILE_BYTES", 100):  # declared small, actual larger than cap
            _, st = self.run_job(c, self.req("company.pdf", "PDF", size=50))
        self.assertEqual((st["error"]["code"], st["error"]["retryable"]), ("FILE_TOO_LARGE", False))


class Requests(Base):
    def test_validation_never_echoes_input(self):
        c = self.client()
        bad = self.req("company.pdf", "PDF")
        bad["file"]["fileFormat"] = "EXE"
        r = c.post(BASE, json=bad)
        self.assertEqual(r.status_code, 422)
        self.assertNotIn("SECRETSIG", r.text)
        self.assertIn("file.fileFormat", r.json()["error"]["details"]["fields"])
        scope = self.req("company.pdf", "PDF")
        scope["accessScope"] = {"companyId": str(uuid.uuid4())}
        self.assertEqual(c.post(BASE, json=scope).status_code, 422)
        r = c.post(BASE, content=b"not json", headers={"Content-Type": "application/json"})
        self.assertEqual(r.status_code, 422)
        r = c.post(BASE, json=self.req("company.pdf", "PDF", major=1))
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (422, "PARSE_SCHEMA_UNSUPPORTED"))

    def test_same_request_new_url_is_existing_job(self):
        c = self.client(start_worker=False)
        body = self.req("company.pdf", "PDF")
        a = self.post(c, body)
        again = json.loads(json.dumps(body))
        again["file"]["downloadUrl"] += "&x=1"
        again["file"]["expiresAt"] = "2031-01-01T00:00:00Z"
        b = self.post(c, again)
        self.assertEqual((b["aiJobId"], b["requestDisposition"], b["requestHash"]),
                         (a["aiJobId"], "EXISTING_JOB", a["requestHash"]))

    def test_same_key_different_body_and_second_attempt_under_one_service_job(self):
        c = self.client(start_worker=False)
        body = self.req("company.pdf", "PDF")
        self.post(c, body)
        other = json.loads(json.dumps(body))
        other["requestedOutputs"] = ["BLOCKS"]
        self.assertEqual(c.post(BASE, json=other).json()["error"]["code"], "IDEMPOTENCY_KEY_REUSED")
        nxt = json.loads(json.dumps(body))
        nxt["attemptNo"] = 2
        self.assertEqual(c.post(BASE, json=nxt).json()["error"]["code"], "IDEMPOTENCY_KEY_REUSED")

    def test_stale_attempt_and_latest_attempt_in_status(self):
        c = self.client(start_worker=False)
        doc = str(uuid.uuid4())
        a2 = self.post(c, self.req("company.pdf", "PDF", doc_id=doc, attempt=2))
        r = c.post(BASE, json=self.req("company.pdf", "PDF", doc_id=doc, attempt=1))
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (409, "STALE_PROCESSING_ATTEMPT"))
        self.assertEqual(r.json()["error"]["details"], {"attemptNo": 1, "latestAttemptNo": 2})
        self.post(c, self.req("company.pdf", "PDF", doc_id=doc, attempt=1, version=2))  # other content version: own scope
        self.post(c, self.req("company.pdf", "PDF", doc_id=doc, attempt=3))
        self.assertEqual(self.status(c, a2["aiJobId"])["latestAttemptNo"], 3)

    def test_concurrent_duplicates_make_one_job(self):
        c = self.client(start_worker=False)
        body = self.req("company.pdf", "PDF")
        out = []

        def go():
            out.append(c.post(BASE, json=body).json())
        ts = [threading.Thread(target=go) for _ in range(8)]
        [t.start() for t in ts]
        [t.join() for t in ts]
        self.assertEqual(len({o["aiJobId"] for o in out}), 1)
        self.assertEqual(sorted(o["requestDisposition"] for o in out).count("CREATED"), 1)

    def test_auth_token(self):
        c = self.client(start_worker=False)
        with mock.patch.dict(os.environ, {policy.AUTH_TOKEN_ENV: "t0k"}):
            self.assertEqual(c.post(BASE, json=self.req("company.pdf", "PDF")).status_code, 401)
            self.assertEqual(c.get(f"{BASE}/x", headers={"Authorization": "Bearer t0k"}).status_code, 404)
            self.assertEqual(c.get("/health/live").status_code, 200)

    def test_unknown_job(self):
        r = self.client(start_worker=False).get(f"{BASE}/apj-nope")
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (404, "RESOURCE_NOT_FOUND"))


class Lifecycle(Base):
    def test_result_is_immutable_and_reparse_makes_a_new_result(self):
        c = self.client()
        body = self.req("company.pdf", "PDF")
        acc, _ = self.run_job(c, body)
        env1, raw1 = self.result(c, acc["aiJobId"])
        _, raw2 = self.result(c, acc["aiJobId"])
        self.assertEqual(raw1, raw2)
        nxt = self.req("company.pdf", "PDF", doc_id=body["documentId"], attempt=2)
        acc2, _ = self.run_job(c, nxt)
        env2, _ = self.result(c, acc2["aiJobId"])
        self.assertNotEqual(env1["parsedDocument"]["parseResultId"], env2["parsedDocument"]["parseResultId"])
        self.assertEqual(env1["parseIdentitySha256"], env2["parseIdentitySha256"])  # same file + same parser
        self.assertEqual(env1["parsedDocument"]["blocksSha256"], env2["parsedDocument"]["blocksSha256"])
        self.assertEqual(c.get(f"{BASE}/{acc['aiJobId']}/result").content, raw1)  # old result untouched
        changed = json.loads(json.dumps(env1["parsedDocument"]))
        changed["extensions"]["parseApi"]["parserLibraries"]["pymupdf"] = "9.9.9"
        self.assertNotEqual(parse_identity(changed), env1["parseIdentitySha256"])

    def test_temp_source_removed_and_no_secrets_stored(self):
        c = self.client()
        for name, fmt, extra in [("company.pdf", "PDF", {}), ("company.pdf", "PDF", {"file_sha": "b" * 64})]:
            self.run_job(c, self.req(name, fmt, **extra))
        self.assertEqual(list((self.data / "work").iterdir()), [])
        blob = (self.data / "jobs.sqlite").read_bytes() + b"".join(p.read_bytes() for p in (self.data / "results").iterdir())
        for m in SECRET_MARKERS + ("SECRETSIG",):
            self.assertNotIn(m.encode(), blob)

    def test_cancel_while_processing_stops_at_page_boundary(self):
        gate, reached, seen = threading.Event(), threading.Event(), []

        def hook(aj, stage, progress):
            seen.append((stage, progress and progress.get("pagesDone")))
            if stage == "PARSING" and progress and progress["pagesDone"] == 1:
                reached.set()
                gate.wait(10)
        c = self.client(hook=hook)
        body = self.req("five.pdf", "PDF")
        acc = self.post(c, body)
        self.assertTrue(reached.wait(10))
        st = c.post(f"{BASE}/{acc['aiJobId']}/cancel",
                    json={"serviceJobId": body["serviceJobId"], "attemptNo": 1, "reasonCode": "USER_CANCELLED"}).json()
        self.assertTrue(st["cancelRequested"])
        self.assertEqual(st["status"], "PROCESSING")
        gate.set()
        st = self.wait(c, acc["aiJobId"])
        self.assertEqual((st["status"], st["stage"], st["parseResultId"]), ("CANCELLED", "PARSING", None))
        self.assertNotIn(("PARSING", 2), seen)  # page 3 (pagesDone=2) never started
        self.assertNotIn("SEGMENTING", [s for s, _ in seen])
        self.assertEqual(list((self.data / "work").iterdir()), [])
        self.assertEqual(list((self.data / "results").iterdir()), [])
        self.assertEqual(c.get(f"{BASE}/{acc['aiJobId']}/result").status_code, 409)

    def test_cancel_queued_and_after_success(self):
        c = self.client(start_worker=False)
        body = self.req("company.pdf", "PDF")
        acc = self.post(c, body)
        bad = c.post(f"{BASE}/{acc['aiJobId']}/cancel", json={"serviceJobId": str(uuid.uuid4()), "attemptNo": 1,
                                                              "reasonCode": "USER_CANCELLED"})
        self.assertEqual(bad.status_code, 422)
        st = c.post(f"{BASE}/{acc['aiJobId']}/cancel",
                    json={"serviceJobId": body["serviceJobId"], "attemptNo": 1, "reasonCode": "USER_CANCELLED"}).json()
        self.assertEqual(st["status"], "CANCELLED")

        c2 = self.client()
        body = self.req("company.pdf", "PDF")
        acc, _ = self.run_job(c2, body)
        _, raw = self.result(c2, acc["aiJobId"])
        st = c2.post(f"{BASE}/{acc['aiJobId']}/cancel",
                     json={"serviceJobId": body["serviceJobId"], "attemptNo": 1, "reasonCode": "USER_CANCELLED"}).json()
        self.assertEqual((st["status"], st["cancelRequested"]), ("SUCCEEDED", False))
        self.assertEqual(c2.get(f"{BASE}/{acc['aiJobId']}/result").content, raw)

    def test_restart_closes_open_jobs_and_cleans_leftovers(self):
        c = self.client()
        done, _ = self.run_job(c, self.req("company.pdf", "PDF"))
        _, raw = self.result(c, done["aiJobId"])
        c.close()
        self.clients.remove(c)
        c = self.client(start_worker=False)  # a process that dies before working
        open_job = self.post(c, self.req("company.pdf", "PDF"))
        (self.data / "work" / open_job["aiJobId"]).mkdir(parents=True)
        (self.data / "work" / open_job["aiJobId"] / "source.bin").write_bytes(b"partial")
        (self.data / "results" / "prs-half.json.tmp").write_bytes(b"{")
        c.close()
        self.clients.remove(c)
        c = self.client()
        svc = c.app.state.service
        self.assertEqual(svc.closed_on_start, [open_job["aiJobId"]])
        st = self.status(c, open_job["aiJobId"])
        self.assertEqual((st["status"], st["error"]["code"], st["error"]["details"]["cause"], st["error"]["retryable"]),
                         ("FAILED", "AI_SERVICE_UNAVAILABLE", "SERVICE_RESTARTED", True))
        self.assertEqual(list((self.data / "work").iterdir()), [])
        self.assertEqual(list((self.data / "results").glob("*.tmp")), [])
        self.assertEqual(c.get(f"{BASE}/{done['aiJobId']}/result").content, raw)

    def test_result_ttl_expiry(self):
        c = self.client()
        acc, _ = self.run_job(c, self.req("company.pdf", "PDF"))
        svc = c.app.state.service
        removed = svc.store.expire_results(now=datetime.now(timezone.utc) + timedelta(seconds=policy.RESULT_TTL_SECONDS + 5))
        self.assertEqual(len(removed), 1)
        r = c.get(f"{BASE}/{acc['aiJobId']}/result")
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (410, "RESULT_EXPIRED"))
        st = self.status(c, acc["aiJobId"])
        self.assertEqual((st["status"], st["resultAvailable"], st["resultExpired"]), ("SUCCEEDED", False, True))
        self.assertIsNotNone(st["resultContentSha256"])

    def test_packaged_openapi_matches_app(self):
        from ..export_contract import HERE, openapi_doc
        packaged = json.loads((HERE / "openapi.json").read_text(encoding="utf-8"))
        self.assertEqual(packaged, json.loads(json.dumps(openapi_doc())))

    def test_health(self):
        c = self.client()
        self.assertEqual(c.get("/health/live").json(), {"status": "UP"})
        body = c.get("/health/ready").json()
        self.assertEqual((body["status"], body["ocr"]), ("UP", "NOT_AVAILABLE"))
        c2 = self.client(start_worker=False)
        self.assertEqual(c2.get("/health/ready").status_code, 503)


if __name__ == "__main__":
    unittest.main()
