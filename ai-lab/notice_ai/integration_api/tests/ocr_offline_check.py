"""Optional OCR (task 117) without OCR libraries or model weights.

The OCR child is the real worker module started with the test interpreter; RapidOCR is replaced by the stand-in
engines of ``ocr_fakes`` (test-only ``engine_factory``) and the two model files by small synthetic files whose
SHA256 the runner is given. So these tests cover the switch, the child protocol and process handling, limits,
coordinates, merging, provenance and review flags - not OCR quality. The real-engine check is test_ocr_live.py.
"""
import copy
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from notice_ai.integration_api import policy
from notice_ai.integration_api.models import validate_document
from notice_ai.integration_api.ocr import merge, review, trace, worker
from notice_ai.integration_api.ocr.imageinfo import image_size
from notice_ai.integration_api.ocr.runner import (BUSY, CRASHED, DONE, MODEL_PROBLEM, OFF, READY, TIMEOUT,
                                                   UNAVAILABLE, OcrRunner)
from notice_ai.integration_api.ocr.step import OcrParseStep
from notice_ai.integration_api.projection import project_notice, relink_evidence
from notice_ai.integration_api.subprocess_parser import SubprocessParser
from notice_ai.parse_api.parser import Cancelled

FAKES = "notice_ai.integration_api.tests.ocr_fakes"
OCR_ENV = (policy.OCR_MODE_ENV, policy.OCR_PYTHON_ENV, policy.OCR_MODEL_DIR_ENV)


def _clean_env():
    return {k: v for k, v in os.environ.items() if k not in OCR_ENV}


def fake_models(folder):
    """Two stand-in model files and the {role: (name, sha256)} table naming them."""
    folder.mkdir(parents=True, exist_ok=True)
    files = {}
    for role in ("det", "rec"):
        data = f"synthetic-{role}-model".encode()
        (folder / f"{role}.onnx").write_bytes(data)
        files[role] = (f"{role}.onnx", hashlib.sha256(data).hexdigest())
    return files


def runner(root, behavior="text", factory="factory", **kw):
    files = fake_models(root / "models")
    settings = dict({"testBehavior": behavior}, **kw.pop("settings", {}))
    return OcrRunner("LOCAL_OPT_IN", sys.executable, str(root / "models"), model_files=files, expected_versions={},
                     engine_factory=f"{FAKES}:{factory}", settings=settings, **kw)


def _png(path, w=40, h=20):
    import pymupdf
    pix = pymupdf.Pixmap(pymupdf.csRGB, pymupdf.IRect(0, 0, w, h), False)
    pix.clear_with(255)
    path.write_bytes(pix.tobytes("png"))
    return path


def _image_pdf(path, pages, rotation=0):
    """pages: list of ('text', [lines]) | ('scan', rect) | ('text+image', [lines]). A 'scan' page is an image-only
    page whose black box sits at rect (unrotated points) on a white 200x100 pt page."""
    import pymupdf
    doc = pymupdf.open()
    for kind, arg in pages:
        page = doc.new_page(width=200, height=100) if kind == "scan" else doc.new_page()
        if kind in ("text", "text+image"):
            for i, line in enumerate(arg):
                page.insert_text((60, 80 + 24 * i), line, fontname="korea", fontsize=11)
        if kind == "scan":
            pix = pymupdf.Pixmap(pymupdf.csRGB, pymupdf.IRect(0, 0, 200, 100), False)
            pix.clear_with(255)
            x0, y0, x1, y1 = arg
            pix.set_rect(pymupdf.IRect(x0, y0, x1, y1), (0, 0, 0))
            page.insert_image(page.rect, pixmap=pix)
        if kind == "text+image":
            pix = pymupdf.Pixmap(pymupdf.csRGB, pymupdf.IRect(0, 0, 100, 100), False)
            pix.clear_with(200)
            page.insert_image(pymupdf.Rect(50, 300, 550, 700), pixmap=pix)
        if rotation:
            page.set_rotation(rotation)
    doc.save(path)
    return path


def _parse_kw(path, fmt, domain="NOTICE"):
    data = Path(path).read_bytes()
    return dict(parse_result_id="prs-" + "a" * 32, document_id="00000000-0000-4000-8000-0000000000d1",
                content_version=1, document_domain=domain, file_sha256=hashlib.sha256(data).hexdigest(),
                declared_format=fmt, requested_outputs=["BLOCKS", "UNITS"])


class Tmp(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(prefix="p117-ocr-")
        self.root = Path(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()

    def work(self, name="work"):
        w = self.root / name
        w.mkdir(exist_ok=True)
        return w


# ---- the switch ------------------------------------------------------------------------------------------------
class OffByDefault(Tmp):
    def test_runner_off_without_operator_env(self):
        with patch.dict(os.environ, _clean_env(), clear=True):
            r = OcrRunner()
            self.assertFalse(r.enabled)
            self.assertEqual(r.probe()["state"], OFF)
            self.assertEqual(r.probe()["reason"], "OCR_NOT_ENABLED")

    def test_unknown_mode_value_stays_off(self):
        with patch.dict(os.environ, dict(_clean_env(), **{policy.OCR_MODE_ENV: "ON"}), clear=True):
            r = OcrRunner()
            self.assertFalse(r.enabled)
            self.assertEqual(r.probe()["reason"], "OCR_MODE_INVALID")

    def test_app_off_uses_the_parser_directly_and_reports_images_unsupported(self):
        from fastapi.testclient import TestClient
        from notice_ai.integration_api.app import create_app
        with patch.dict(os.environ, _clean_env(), clear=True):
            app = create_app(self.root / "data", parser=SubprocessParser(python=str(self.root / "no-python")),
                             start_worker=False, probe_on_start=False, lock_path=self.root / "res.lock")
            self.assertIsInstance(app.state.service.parse_fn, SubprocessParser)
            with TestClient(app) as c:
                body = c.get("/health/ready").json()["error"]["details"]["components"]
        parsing = body["parsing"]
        self.assertEqual(parsing["ocr"], "OFF")
        self.assertEqual(parsing["formats"]["PNG"], {"state": "NOT_SUPPORTED", "reason": "OCR_NOT_ENABLED"})
        self.assertEqual(parsing["ocrEngine"]["state"], OFF)

    def test_app_import_loads_no_ocr_library(self):
        code = ("import sys, notice_ai.integration_api.app as a; "
                "print([m for m in sys.modules if m.split('.')[0] in ('rapidocr','onnxruntime','cv2')])")
        out = subprocess.run([sys.executable, "-B", "-c", code], capture_output=True, text=True, timeout=120,
                             cwd=str(policy.AI_LAB), env=dict(_clean_env(), PYTHONPATH=str(policy.AI_LAB)))
        self.assertEqual(out.returncode, 0, out.stderr[-2000:])
        self.assertEqual(out.stdout.strip(), "[]")

    def test_request_cannot_switch_ocr_on(self):
        from notice_ai.parse_api.models import DocumentProcessRequest
        base = {"serviceJobId": "00000000-0000-4000-8000-000000000001", "attemptNo": 1, "documentDomain": "COMPANY",
                "documentId": "00000000-0000-4000-8000-000000000002", "contentVersion": 1, "noticeVersionId": None,
                "accessScope": {"companyId": "00000000-0000-4000-8000-000000000003"},
                "file": {"downloadUrl": "http://127.0.0.1/x", "expiresAt": "2099-01-01T00:00:00Z", "fileFormat": "PNG",
                         "fileName": "x.png", "sizeBytes": 1, "sha256": "0" * 64},
                "requestedOutputs": ["BLOCKS"], "parseSchemaMajor": 0, "resultDelivery": "POLLING"}
        DocumentProcessRequest.model_validate(base)
        for extra in ({"ocr": True}, {"ocrMode": "LOCAL_OPT_IN"}, {"options": {"ocr": True}}):
            with self.assertRaises(Exception):
                DocumentProcessRequest.model_validate(dict(base, **extra))
        with self.assertRaises(Exception):
            DocumentProcessRequest.model_validate(dict(base, file=dict(base["file"], ocr=True)))

    def test_app_on_wraps_parser_with_ocr_step(self):
        from notice_ai.integration_api.app import create_app
        app = create_app(self.root / "data", parser=SubprocessParser(python=str(self.root / "no-python")),
                         start_worker=False, probe_on_start=False, lock_path=self.root / "res.lock",
                         ocr=runner(self.root))
        self.assertIsInstance(app.state.service.parse_fn, OcrParseStep)


# ---- configuration and models (no child) -----------------------------------------------------------------------
class Configuration(Tmp):
    def test_unusable_configuration_is_reported_not_downloaded(self):
        files = fake_models(self.root / "m")
        cases = [(OcrRunner("LOCAL_OPT_IN", "", str(self.root / "m"), model_files=files), "OCR_PYTHON_NOT_SET"),
                 (OcrRunner("LOCAL_OPT_IN", str(self.root / "nope.exe"), str(self.root / "m"), model_files=files),
                  "OCR_PYTHON_NOT_FOUND"),
                 (OcrRunner("LOCAL_OPT_IN", sys.executable, "", model_files=files), "OCR_MODEL_DIR_NOT_SET"),
                 (OcrRunner("LOCAL_OPT_IN", sys.executable, str(self.root / "empty"), model_files=files),
                  "OCR_MODEL_MISSING:det")]
        for r, reason in cases:
            p = r.probe()
            self.assertEqual((p["state"], p["reason"]), (UNAVAILABLE, reason))
        (self.root / "m" / "rec.onnx").write_bytes(b"tampered")
        p = OcrRunner("LOCAL_OPT_IN", sys.executable, str(self.root / "m"), model_files=files).probe()
        self.assertEqual((p["state"], p["reason"]), (UNAVAILABLE, "OCR_MODEL_HASH_MISMATCH:rec"))

    def test_default_model_table_is_the_task108_pair(self):
        self.assertEqual({r: n for r, (n, _) in policy.OCR_MODEL_FILES.items()},
                         {"det": "ch_PP-OCRv5_det_mobile.onnx", "rec": "korean_PP-OCRv5_rec_mobile.onnx"})
        self.assertFalse(policy.OCR_USE_CLS)
        self.assertEqual(policy.OCR_ENGINE_PINS, {"rapidocr": "3.10.0", "onnxruntime": "1.31.1"})

    def test_image_header_sizes(self):
        import pymupdf
        png = _png(self.root / "a.png", 37, 11)
        self.assertEqual(image_size(png, "PNG"), (37, 11))
        pix = pymupdf.Pixmap(pymupdf.csRGB, pymupdf.IRect(0, 0, 23, 9), False)
        pix.clear_with(255)
        jpg = self.root / "a.jpg"
        jpg.write_bytes(pix.tobytes("jpg"))
        self.assertEqual(image_size(jpg, "JPEG"), (23, 9))
        (self.root / "bad.png").write_bytes(b"\x89PNG\r\n\x1a\n" + b"\x00" * 4)
        self.assertIsNone(image_size(self.root / "bad.png", "PNG"))
        (self.root / "bad.jpg").write_bytes(b"\xff\xd8\xff\xe0\x00\x10JFIF")
        self.assertIsNone(image_size(self.root / "bad.jpg", "JPEG"))


# ---- review reasons --------------------------------------------------------------------------------------------
class Review(unittest.TestCase):
    def test_reasons_flag_without_rewriting(self):
        text = "입찰 보증금 W1,000,000원"
        got = review.reasons(text)
        self.assertEqual(got[0], "OCR_TEXT_UNVERIFIED")
        self.assertIn("AMOUNT", got)
        self.assertIn("CURRENCY_W_UNCERTAIN", got)
        self.assertEqual(text, "입찰 보증금 W1,000,000원")  # input untouched (str is immutable; no ₩ anywhere)
        self.assertIn("DATE_OR_PERIOD", review.reasons("제출 기한 2026.11.30 까지"))
        self.assertIn("NEGATION", review.reasons("실적 인정 대상 아님"))
        self.assertIn("CERTIFICATE_OR_ID_NUMBER", review.reasons("인증번호 제2026-0417호"))
        self.assertIn("PERCENT", review.reasons("지분율 60%"))
        self.assertEqual(review.reasons("@ #"), ["OCR_TEXT_UNVERIFIED", "SYMBOLS_ONLY"])
        self.assertEqual(review.reasons("WORD Wide"), ["OCR_TEXT_UNVERIFIED"])


# ---- geometry and the worker's page loop, in process -------------------------------------------------------------
class WorkerInProcess(Tmp):
    def settings(self, **kw):
        return dict({"useCls": False, "threads": 1, "dpi": 200, "minRegionRatio": 0.05,
                     "maxRenderPixels": 20_000_000, "maxImagePixels": 40_000_000, "timeBudgetSeconds": 60}, **kw)

    def test_px_to_pt(self):
        z = 200 / 72
        self.assertEqual(worker.px_to_pt([0, 0, 200 * z, 100 * z], z), [0.0, 0.0, 200.0, 100.0])
        self.assertEqual(worker.px_to_pt([0, 0, 10 * z, 10 * z], z, (50, 300)), [50.0, 300.0, 60.0, 310.0])
        # 90 degrees: displayed (x, y) -> unrotated (y, W - x) for a page whose displayed width is W
        derot = (0, -1, 1, 0, 0, 800)  # PyMuPDF derotation matrix of a 600x800 page rotated by 90
        self.assertEqual(worker.px_to_pt([700, 102, 714, 164], 1.0, derotation=derot), [102.0, 86.0, 164.0, 100.0])

    def test_fit_zoom_caps_render_pixels(self):
        z, scaled = worker.fit_zoom(600, 800, 200 / 72, 1_000_000)
        self.assertTrue(scaled)
        self.assertLessEqual(600 * z * 800 * z, 1_000_000)
        self.assertEqual(worker.fit_zoom(200, 100, 200 / 72, 1_000_000), (200 / 72, False))

    def _run(self, pdf, targets, behavior="ink", **settings):
        from notice_ai.integration_api.tests.ocr_fakes import FakeEngine
        job = {"kind": "PDF", "path": str(pdf), "targets": targets, "settings": self.settings(**settings)}
        out = self.work("pages")
        worker.run_targets(job, FakeEngine({}, dict(job["settings"], testBehavior=behavior)), out)
        return {int(p.stem.split("-")[1]): json.loads(p.read_text(encoding="utf-8")) for p in out.glob("page-*.json")}

    def test_render_pixels_back_to_page_points(self):
        pdf = _image_pdf(self.root / "s.pdf", [("scan", (20, 30, 120, 50))])
        line = self._run(pdf, [{"page": 1, "mode": "FULL_PAGE"}])[1]["lines"][0]
        for got, want in zip(line["bbox"], (20, 30, 120, 50)):
            self.assertAlmostEqual(got, want, delta=1.0)
        self.assertGreater(line["bboxPx"][2], line["bbox"][2])  # pixels are 200/72 larger

    def test_rotated_page_points_match_the_text_layer_system(self):
        pdf = _image_pdf(self.root / "r.pdf", [("scan", (20, 30, 120, 50))], rotation=90)
        page = self._run(pdf, [{"page": 1, "mode": "FULL_PAGE"}])[1]
        self.assertEqual(page["rotation"], 90)
        for got, want in zip(page["lines"][0]["bbox"], (20, 30, 120, 50)):
            self.assertAlmostEqual(got, want, delta=1.0)

    def test_render_scaled_down_above_pixel_cap(self):
        pdf = _image_pdf(self.root / "c.pdf", [("scan", (20, 30, 120, 50))])
        page = self._run(pdf, [{"page": 1, "mode": "FULL_PAGE"}], maxRenderPixels=20_000)[1]
        reg = page["regions"][0]
        self.assertTrue(reg["scaledDown"])
        self.assertLessEqual(reg["renderPx"][0] * reg["renderPx"][1], 20_000)
        for got, want in zip(page["lines"][0]["bbox"], (20, 30, 120, 50)):
            self.assertAlmostEqual(got, want, delta=3.0)

    def test_image_regions_only_and_text_layer_duplicates_dropped(self):
        pdf = _image_pdf(self.root / "t.pdf", [("text+image", ["합성 본문 한 줄"])])
        kept = self._run(pdf, [{"page": 1, "mode": "IMAGE_REGIONS", "textBoxes": []}], behavior="text")[1]
        self.assertEqual(len(kept["regions"]), 1)
        self.assertEqual(kept["regions"][0]["clipDisplayedPt"], [50.0, 300.0, 550.0, 700.0])
        self.assertTrue(all(300 <= ln["bbox"][1] <= 700 for ln in kept["lines"]))
        dropped = self._run(pdf, [{"page": 1, "mode": "IMAGE_REGIONS", "textBoxes": [[0, 0, 600, 900]]}],
                            behavior="text")[1]
        self.assertEqual(dropped["lines"], [])
        self.assertEqual({d["reason"] for d in dropped["droppedOverlap"]}, {"CENTER_INSIDE_TEXT_LAYER_BLOCK"})

    def test_page_failure_and_soft_budget(self):
        pdf = _image_pdf(self.root / "m.pdf", [("scan", (1, 1, 5, 5))] * 3)
        targets = [{"page": p, "mode": "FULL_PAGE"} for p in (1, 2, 3)]
        got = self._run(pdf, targets, behavior="crash-2")
        self.assertEqual([got[p]["outcome"] for p in (1, 2, 3)], ["DONE", "FAILED", "DONE"])
        self.assertEqual(got[2]["reason"], "OCR_PAGE_FAILED")
        got = self._run(pdf, targets, behavior="slow", timeBudgetSeconds=0.3, testSleep=0.5)
        self.assertEqual([got[p]["outcome"] for p in (1, 2, 3)], ["DONE", "NOT_PROCESSED", "NOT_PROCESSED"])
        self.assertEqual(got[3]["reason"], "OCR_TIME_BUDGET_EXCEEDED")

    def test_image_pixel_limit_inside_child(self):
        png = _png(self.root / "big.png", 100, 100)
        with self.assertRaises(ValueError):
            worker.decode_image(png, 5000)
        raster, _, _ = worker.decode_image(png, 20000)
        self.assertEqual((raster["width"], raster["height"], len(raster["samples"])), (100, 100, 30000))


# ---- the child process -----------------------------------------------------------------------------------------
class Child(Tmp):
    def scan_pdf(self, n=1):
        return _image_pdf(self.root / f"scan{n}.pdf", [("scan", (20, 30, 120, 50))] * n)

    def test_probe_ready_with_classifier_unloaded(self):
        r = runner(self.root)
        p = r.probe()
        self.assertEqual((p["state"], p["engine"]["clsLoaded"]), (READY, False), p)
        self.assertIn("/cls:off/", r.engine_version())
        p = runner(self.root, factory="cls_factory").probe()
        self.assertEqual((p["state"], p["reason"]), (UNAVAILABLE, "OCR_CLASSIFIER_LOADED"))
        files = fake_models(self.root / "m2")
        p = OcrRunner("LOCAL_OPT_IN", sys.executable, str(self.root / "m2"), model_files=files,
                      engine_factory=f"{FAKES}:factory").probe()  # default pins: rapidocr is not installed here
        self.assertEqual((p["state"], p["reason"]), (UNAVAILABLE, "OCR_ENGINE_VERSION_MISMATCH"))

    def test_child_checks_model_hash_itself(self):
        r = runner(self.root)
        (self.root / "models" / "det.onnx").write_bytes(b"changed after the probe")
        res = r.run("PDF", self.scan_pdf(), [{"page": 1, "mode": "FULL_PAGE"}], self.work())
        self.assertEqual((res.status, res.code), (MODEL_PROBLEM, "OCR_MODEL_HASH_MISMATCH:det"))

    def test_library_stdout_does_not_reach_the_protocol(self):
        r = runner(self.root, "noisy")
        res = r.run("PDF", self.scan_pdf(), [{"page": 1, "mode": "FULL_PAGE"}], self.work())
        self.assertEqual(res.status, DONE)
        self.assertNotIn("forged", res.engine_state)
        self.assertEqual(len(res.pages[1]["lines"]), 4)

    def test_hard_timeout_kills_child_and_removes_temp_files(self):
        r = runner(self.root, "sleep", timeout=3)
        work = self.work()
        t0 = time.monotonic()
        res = r.run("PDF", self.scan_pdf(), [{"page": 1, "mode": "FULL_PAGE"}], work)
        self.assertEqual((res.status, res.code), (TIMEOUT, "OCR_TIMEOUT"))
        self.assertLess(time.monotonic() - t0, 30)
        self.assertEqual(r.active(), 0)
        self.assertEqual(list(work.iterdir()), [])

    def test_timeout_keeps_finished_pages(self):
        r = runner(self.root, "slow", timeout=3.5, settings={"testSleep": 1.0})
        res = r.run("PDF", self.scan_pdf(6), [{"page": p, "mode": "FULL_PAGE"} for p in range(1, 7)], self.work())
        self.assertEqual(res.status, TIMEOUT)
        self.assertTrue(1 <= len(res.pages) < 6, res.pages.keys())
        self.assertTrue(all(b["outcome"] == "DONE" for b in res.pages.values()))

    def test_cancel_kills_child(self):
        r = runner(self.root, "slow", settings={"testSleep": 1.0})
        work = self.work()
        seen = []

        def checkpoint(stage, progress):
            seen.append(progress)
            if (progress or {}).get("pagesDone"):
                raise Cancelled(stage)

        with self.assertRaises(Cancelled):
            r.run("PDF", self.scan_pdf(5), [{"page": p, "mode": "FULL_PAGE"} for p in range(1, 6)], work, checkpoint)
        self.assertEqual(r.active(), 0)
        self.assertEqual(list(work.iterdir()), [])
        self.assertEqual(seen[0]["step"], "OCR")

    def test_one_child_at_a_time(self):
        r = runner(self.root, "slow", settings={"testSleep": 0.5})
        pdf = self.scan_pdf()
        peak, results = [0], []

        def watch():
            while len(results) < 2:
                peak[0] = max(peak[0], r.active())
                time.sleep(0.01)

        def go(i):
            results.append(r.run("PDF", pdf, [{"page": 1, "mode": "FULL_PAGE"}], self.work(f"w{i}")).status)

        threads = [threading.Thread(target=go, args=(i,)) for i in range(2)] + [threading.Thread(target=watch)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(120)
        self.assertEqual((results, peak[0]), ([DONE, DONE], 1))
        r2 = runner(self.root, "slow", busy_wait=0.0, settings={"testSleep": 2.0})
        first = threading.Thread(target=lambda: results.append(
            r2.run("PDF", pdf, [{"page": 1, "mode": "FULL_PAGE"}], self.work("b1")).status))
        first.start()
        time.sleep(0.3)
        self.assertEqual(r2.run("PDF", pdf, [{"page": 1, "mode": "FULL_PAGE"}], self.work("b2")).status, BUSY)
        first.join(60)

    def test_child_exits_when_parent_is_gone(self):
        parent = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(1.5)"])
        files = fake_models(self.root / "models")
        job = self.work() / "job.json"
        job.write_text(json.dumps({"kind": "PDF", "path": str(self.scan_pdf()), "targets": [{"page": 1, "mode": "FULL_PAGE"}],
                                   "models": {"dir": str(self.root / "models"), "files": files},
                                   "settings": {"testBehavior": "sleep", "useCls": False, "dpi": 72, "minRegionRatio": 0.05,
                                                "maxRenderPixels": 10 ** 6, "maxImagePixels": 10 ** 6,
                                                "timeBudgetSeconds": 60, "threads": 1}}), encoding="utf-8")
        child = subprocess.Popen([sys.executable, "-B", "-m", "notice_ai.integration_api.ocr.worker", "run", "--job", str(job),
                                  "--out-dir", str(self.work("o")), "--parent-pid", str(parent.pid),
                                  "--engine-factory", f"{FAKES}:factory"], cwd=str(policy.AI_LAB),
                                 env=dict(os.environ, PYTHONPATH=str(policy.AI_LAB)), stdout=subprocess.DEVNULL,
                                 stderr=subprocess.DEVNULL)
        parent.wait(30)
        self.assertEqual(child.wait(30), 3)


# ---- parse step: merge into the ParsedDocument -------------------------------------------------------------------
class ParseStep(Tmp):
    def setUp(self):
        super().setUp()
        self.parser = SubprocessParser(python=sys.executable)

    def step(self, behavior="text", **kw):
        return OcrParseStep(self.parser, runner(self.root, behavior, **kw.pop("runner_kw", {})), **kw)

    def parse(self, step, path, fmt="PDF"):
        work = self.work(f"job-{Path(path).stem}")
        src = work / "source.bin"
        src.write_bytes(Path(path).read_bytes())
        return step(src, **_parse_kw(path, fmt))

    def test_text_pdf_is_not_ocrd(self):
        pdf = _image_pdf(self.root / "t.pdf", [("text", ["합성 공고 — 시험용", "참가자격: 소프트웨어사업자"])])
        r = runner(self.root)
        with patch.object(OcrRunner, "run", side_effect=AssertionError("OCR must not run")):
            doc = OcrParseStep(self.parser, r)(self.copy(pdf), **_parse_kw(pdf, "PDF"))
        plain = self.parser(self.copy(pdf), **_parse_kw(pdf, "PDF"))
        self.assertEqual((doc["blocks"], doc["blocksSha256"], doc["documentStatus"], doc["versions"]),
                         (plain["blocks"], plain["blocksSha256"], plain["documentStatus"], plain["versions"]))
        self.assertEqual(doc["extensions"]["parseApi"]["ocr"]["reason"], "NO_UNITS_NEED_OCR")

    def copy(self, path):
        w = self.work(f"c-{time.monotonic_ns()}")
        dst = w / "source.bin"
        dst.write_bytes(Path(path).read_bytes())
        return dst

    def test_scan_page_gets_ocr_blocks_and_text_layer_is_untouched(self):
        pdf = _image_pdf(self.root / "mix.pdf", [("text", ["합성 공고 — 시험용"]), ("scan", (20, 30, 120, 50)),
                                                 ("text", ["끝 쪽 본문"])])
        plain = self.parser(self.copy(pdf), **_parse_kw(pdf, "PDF"))
        doc = self.parse(self.step(), pdf)
        validate_document(doc)
        layer = [b for b in doc["blocks"] if b["locationKind"] == "PDF_BLOCK"]
        ocr = [b for b in doc["blocks"] if b["locationKind"] == "PDF_OCR_LINE"]
        self.assertEqual([(b["blockId"], b["location"], b["text"]) for b in layer],
                         [(b["blockId"], b["location"], b["text"]) for b in plain["blocks"]])
        self.assertEqual([b["location"]["page"] for b in doc["blocks"]], [1, 2, 2, 2, 2, 3])
        self.assertEqual(ocr[0]["text"], "입찰 보증금 W1,000,000원")  # verbatim, no ₩
        self.assertTrue(all(b["location"]["source"] == "OCR" and b["location"]["bboxUnit"] == "pt" for b in ocr))
        ann = doc["extensions"]["integration"]["blocks"][ocr[0]["blockId"]]["ocr"]
        self.assertTrue(ann["reviewRequired"])
        self.assertIn("CURRENCY_W_UNCERTAIN", ann["reviewReasons"])
        self.assertEqual(doc["documentStatus"], "PARTIAL")
        self.assertEqual(doc["coverage"]["state"], "PARTIAL")
        self.assertIn("page:2", doc["coverage"]["missingUnits"])
        reasons = {r["code"]: r["units"] for r in doc["coverage"]["reasons"]}
        self.assertEqual(reasons.get("OCR_TEXT_UNVERIFIED"), ["page:2"])
        self.assertNotIn("SCAN_OR_IMAGE_SUSPECTED", reasons)
        pa = doc["extensions"]["parseApi"]["ocr"]
        self.assertEqual((pa["status"], pa["mode"], pa["units"][0]["outcome"]), ("SUCCEEDED", "LOCAL_OPT_IN", "TEXT"))
        self.assertTrue(doc["versions"]["ocrEngineVersion"].startswith("rapidocr-None/onnxruntime-None/"))
        unit_blocks = [b for u in doc["units"] for b in u["blockIds"]]
        self.assertEqual(sorted(unit_blocks), sorted(b["blockId"] for b in doc["blocks"]))
        self.assertTrue(all(b["spanKey"].endswith("@" + doc["blocksSha256"][:12]) for b in doc["blocks"]))

    def test_fully_scanned_pdf_becomes_partial_not_complete(self):
        pdf = _image_pdf(self.root / "full.pdf", [("scan", (20, 30, 120, 50))] * 2)
        self.assertEqual(self.parser(self.copy(pdf), **_parse_kw(pdf, "PDF"))["documentStatus"], "NO_TEXT")
        doc = self.parse(self.step(), pdf)
        self.assertEqual((doc["documentStatus"], doc["coverage"]["state"]), ("PARTIAL", "PARTIAL"))
        self.assertEqual(doc["coverage"]["missingUnits"], ["page:1", "page:2"])

    def test_symbols_only_and_empty_are_not_success_of_reading(self):
        pdf = _image_pdf(self.root / "photo.pdf", [("scan", (20, 30, 120, 50))])
        sym = self.parse(self.step("symbols"), pdf)
        self.assertEqual(sym["extensions"]["parseApi"]["ocr"]["units"][0]["outcome"], "SYMBOLS_ONLY")
        self.assertEqual([b["text"] for b in sym["blocks"]], ["@ #"])  # kept, not deleted
        codes = {r["code"] for r in sym["coverage"]["reasons"]}
        self.assertTrue({"SCAN_OR_IMAGE_SUSPECTED", "OCR_SYMBOLS_ONLY"} <= codes)
        empty = self.parse(self.step("empty"), pdf)
        self.assertEqual((empty["documentStatus"], empty["blocks"]), ("NO_TEXT", []))
        self.assertEqual(empty["extensions"]["parseApi"]["ocr"]["units"][0]["outcome"], "EMPTY")
        self.assertIn("OCR_EMPTY_RESULT", {w["code"] for w in empty["warnings"]})

    def test_page_limit_failure_and_timeout_are_partial(self):
        pdf = _image_pdf(self.root / "three.pdf", [("scan", (20, 30, 120, 50))] * 3)
        doc = self.parse(self.step(max_pages=2), pdf)
        units = doc["extensions"]["parseApi"]["ocr"]["units"]
        self.assertEqual([(u["unit"], u["outcome"]) for u in units],
                         [("page:1", "TEXT"), ("page:2", "TEXT"), ("page:3", "NOT_PROCESSED")])
        self.assertEqual(units[2]["reason"], "OCR_PAGE_LIMIT_EXCEEDED")
        self.assertEqual(doc["extensions"]["parseApi"]["ocr"]["status"], "PARTIAL")
        doc = self.parse(self.step("crash-2"), pdf)
        self.assertEqual([u["outcome"] for u in doc["extensions"]["parseApi"]["ocr"]["units"]], ["TEXT", "FAILED", "TEXT"])
        doc = self.parse(self.step("sleep", runner_kw={"timeout": 3}), pdf)
        pa = doc["extensions"]["parseApi"]["ocr"]
        self.assertEqual((pa["status"], pa["reason"]), ("FAILED", "OCR_TIMEOUT"))
        self.assertEqual(doc["documentStatus"], "NO_TEXT")

    def test_not_ready_keeps_text_layer_result(self):
        pdf = _image_pdf(self.root / "nr.pdf", [("text", ["본문"]), ("scan", (20, 30, 120, 50))])
        files = fake_models(self.root / "m")
        r = OcrRunner("LOCAL_OPT_IN", sys.executable, str(self.root / "missing"), model_files=files)
        doc = OcrParseStep(self.parser, r)(self.copy(pdf), **_parse_kw(pdf, "PDF"))
        pa = doc["extensions"]["parseApi"]["ocr"]
        self.assertEqual((pa["status"], pa["reason"], pa["detail"]["probeReason"]),
                         ("NOT_ATTEMPTED", "OCR_NOT_READY", "OCR_MODEL_MISSING:det"))
        self.assertIsNone(doc["versions"]["ocrEngineVersion"])

    def test_png_and_jpeg(self):
        import pymupdf
        png = _png(self.root / "c.png", 60, 30)
        doc = self.parse(self.step(), png, "PNG")
        validate_document(doc)
        self.assertEqual((doc["documentStatus"], doc["extensions"]["integration"]["textSource"]), ("PARTIAL", "IMAGE_OCR"))
        self.assertTrue(all(b["locationKind"] == "IMAGE_OCR_LINE" and b["location"]["bboxUnit"] == "px"
                            for b in doc["blocks"]))
        self.assertEqual(doc["versions"]["parserVersion"], "ocr-adapter-0.1.0")
        self.assertEqual(doc["extensions"]["parseApi"]["format"]["detected"], "PNG")
        pix = pymupdf.Pixmap(pymupdf.csRGB, pymupdf.IRect(0, 0, 30, 20), False)
        pix.clear_with(255)
        (self.root / "c.jpg").write_bytes(pix.tobytes("jpg"))
        doc = self.parse(self.step(), self.root / "c.jpg", "JPG")
        self.assertEqual((doc["documentStatus"], doc["extensions"]["parseApi"]["format"]["detected"]), ("PARTIAL", "JPEG"))
        mismatch = self.parse(self.step(), png, "JPEG")
        self.assertEqual((mismatch["documentStatus"], mismatch["coverage"]["reasons"][0]["code"]),
                         ("UNSUPPORTED_FORMAT", "DECLARED_FORMAT_MISMATCH"))

    def test_image_limits_refused_before_decoding(self):
        png = _png(self.root / "big.png", 300, 200)
        with patch.object(OcrRunner, "run", side_effect=AssertionError("child must not start")):
            doc = self.parse(self.step(runner_kw={"settings": {"maxImagePixels": 50_000}}), png, "PNG")
        self.assertEqual((doc["documentStatus"], doc["coverage"]["reasons"][0]["code"]),
                         ("PARSE_FAILED", "IMAGE_PIXEL_LIMIT_EXCEEDED"))
        self.assertEqual(doc["extensions"]["parseApi"]["ocr"]["status"], "NOT_ATTEMPTED")
        bad = self.root / "bad.png"
        bad.write_bytes(b"\x89PNG\r\n\x1a\n" + b"\x00" * 40)
        doc = self.parse(self.step(), bad, "PNG")
        self.assertEqual(doc["coverage"]["reasons"][0]["code"], "IMAGE_HEADER_UNREADABLE")

    def test_image_when_ocr_on_but_not_ready(self):
        files = fake_models(self.root / "m")
        r = OcrRunner("LOCAL_OPT_IN", sys.executable, str(self.root / "m"),
                      model_files=dict(files, det=("det.onnx", "0" * 64)))
        doc = OcrParseStep(self.parser, r)(self.copy(_png(self.root / "n.png")), **_parse_kw(self.root / "n.png", "PNG"))
        self.assertEqual((doc["documentStatus"], doc["coverage"]["reasons"][0]["code"]),
                         ("UNSUPPORTED_FORMAT", "OCR_NOT_READY"))
        self.assertEqual(doc["extensions"]["parseApi"]["ocr"]["detail"]["probeReason"], "OCR_MODEL_HASH_MISMATCH:det")


# ---- projection, notice post-processing, company prepare/post-processing -------------------------------------------
def _as_parsed(d, ocr_status=None):
    """Evidence fixture document -> parse-local-0.1 ParsedDocument (normalizedText, extensions, no 'format')."""
    from notice_ai.integration_api.textnorm import normalize
    fmt = d.pop("format")
    d["parseResultId"] = "prs-" + hashlib.sha256(d["documentId"].encode()).hexdigest()[:32]
    for b in d["blocks"]:
        b.pop("parseResultId", None)
    for b in d["blocks"]:
        b["normalizedText"] = normalize(b["text"])
    pa = {"format": {"detected": fmt}}
    if ocr_status:
        pa["ocr"] = {"status": ocr_status}
    d["extensions"] = {"parseApi": pa}
    return d


def _ocr_notice_docs(parsed=False):
    """Evidence fixtures with page 2 of the PDF turned into OCR lines (same text, OCR location)."""
    from notice_ai.evidence_api.tests import fixtures as F
    docs = F.parsed_documents()
    for i, b in enumerate([b for b in docs[0]["blocks"] if b["location"].get("page") == 2], 1):
        b["locationKind"] = "PDF_OCR_LINE"
        b["location"] = {"page": 2, "line": i, "bbox": [10.0, 10.0 * i, 300.0, 10.0 * i + 8], "bboxUnit": "pt",
                         "origin": "TOP_LEFT", "source": "OCR"}
    F._finish(docs[0])
    return [_as_parsed(d, "SUCCEEDED") for d in docs] if parsed else docs


class Provenance(unittest.TestCase):
    def test_projection_keeps_ocr_source_and_plain_documents_unchanged(self):
        from notice_ai.evidence_api.tests import fixtures as F
        plain = [_as_parsed(d) for d in F.parsed_documents()]
        before = project_notice(F.TITLE, copy.deepcopy(plain))
        self.assertTrue(all("ocr" not in d for d in before["documents"]))
        out = project_notice(F.TITLE, _ocr_notice_docs(parsed=True))
        ocr_blocks = [b for b in out["blocks"] if b["location"].get("source") == "OCR"]
        self.assertEqual(len(ocr_blocks), 6)
        info = out["documents"][0]["ocr"]
        self.assertEqual(set(info["blocks"]), {b["blockId"] for b in ocr_blocks})
        self.assertIn("NEGATION", info["blocks"]["SYNA-p2-b5"])
        self.assertNotIn("ocr", out["documents"][1])
        self.assertEqual(len({b["blockId"] for b in out["blocks"]}), len(out["blocks"]))

    def test_notice_postprocess_traces_ocr_evidence(self):
        from notice_ai.evidence_api.postprocess import postprocess
        from notice_ai.evidence_api.postprocess_models import PostprocessRequest
        from notice_ai.evidence_api.tests import fixtures as F

        def run(raw):
            return postprocess(PostprocessRequest.model_validate(raw), raw)

        docs = _ocr_notice_docs()
        prep = run(F.request(docs=docs))
        self.assertEqual(set(prep["ocrSources"]["inputBlocks"]), {f"SYNA-p2-b{i}" for i in range(1, 7)})
        self.assertEqual(prep["ocrSources"]["referencedBy"], [])
        sha1 = prep["nextModelRequest"]["requestSha256"]
        r1 = run(F.request(docs=docs, stage1=F.responded(F.STAGE1, sha1)))
        sha2 = r1["nextModelRequest"]["requestSha256"]
        r2 = run(F.request(docs=docs, stage1=F.responded(F.STAGE1, sha1), stage2=F.responded(F.STAGE2, sha2)))
        tr = r2["ocrSources"]
        self.assertTrue(tr["evidence"])
        self.assertTrue(all(r2["evidence"][k]["location"]["source"] == "OCR" for k in tr["evidence"]))
        owners = {r["path"].split(".")[0].split("[")[0] for r in tr["referencedBy"]}
        self.assertIn("items", owners)
        self.assertIn("eligibilityTree", owners)
        # same values as without the trace: nothing rejected or confirmed because of OCR
        self.assertEqual(r2["automaticEligibilityDecisionAllowed"], False)
        p_sha1 = run(F.request())["nextModelRequest"]["requestSha256"]
        p_sha2 = run(F.request(stage1=F.responded(F.STAGE1, p_sha1)))["nextModelRequest"]["requestSha256"]
        plain = run(F.request(stage1=F.responded(F.STAGE1, p_sha1), stage2=F.responded(F.STAGE2, p_sha2)))
        self.assertNotIn("ocrSources", plain)
        view = lambda r: [(i["text"], i["status"], i["reviewRequired"], i["reviewReasons"]) for i in r["items"]]
        self.assertEqual(view(r2), view(plain))
        self.assertEqual(r2["overallStatus"], plain["overallStatus"])

    def test_relink_evidence_carries_ocr_annotation(self):
        docs = _ocr_notice_docs(parsed=True)
        bid = "SYNA-p2-b2"
        docs[0]["extensions"]["integration"] = {"blocks": {bid: {"ocr": {"reviewRequired": True,
                                                                         "reviewReasons": ["OCR_TEXT_UNVERIFIED"]}}}}
        ev = {"evidence": {"k": {"documentId": "SYNA", "blockId": bid, "parseResultId": docs[0]["parseResultId"],
                                 "quote": docs[0]["blocks"][4]["text"], "quoteSha256": "x"}}}
        got = relink_evidence(ev, docs)["k"]
        self.assertEqual(got["ocr"]["reviewReasons"], ["OCR_TEXT_UNVERIFIED"])
        self.assertNotIn("ocr", relink_evidence({"evidence": {"k": dict(ev["evidence"]["k"], blockId="SYNA-p1-b1")}},
                                                docs)["k"])

    def test_company_prepare_and_postprocess_trace_ocr_fields(self):
        from notice_ai.company_extraction import samples as S
        from notice_ai.company_extraction.models import CompanyPostprocessRequest, CompanyPrepareRequest
        from notice_ai.company_extraction.service import postprocess, prepare
        from notice_ai.ingest import _blocks_sha
        doc = S.documents()["C3"]
        for b in doc["blocks"]:
            if b["location"]["page"] == 1:
                b["locationKind"] = "PDF_OCR_LINE"
                b["location"] = {"page": 1, "line": b["location"]["block"], "bbox": b["location"]["bbox"],
                                 "bboxUnit": "pt", "origin": "TOP_LEFT", "source": "OCR"}
        sha = _blocks_sha(doc["blocks"])
        doc["blocksSha256"] = sha
        for b in doc["blocks"]:
            b["spanKey"] = f"{b['blockId']}@{sha[:12]}"
        body = S.request("C3", doc=doc)
        p = prepare(CompanyPrepareRequest.model_validate(body), body)
        self.assertEqual(len(p["ocrSources"]["sentBlockIds"]), 9)
        plain_body = S.request("C3")
        plain = prepare(CompanyPrepareRequest.model_validate(plain_body), plain_body)
        self.assertNotIn("ocrSources", plain)
        self.assertEqual(p["modelRequest"]["requestSha256"], plain["modelRequest"]["requestSha256"])  # prompt unchanged
        body = S.request("C3", doc=doc, stage=S.responded(S.model_output("C3", doc), p["modelRequest"]["requestSha256"]))
        r = postprocess(CompanyPostprocessRequest.model_validate(body), body)
        refs = r["ocrSources"]["referencedBy"]
        self.assertTrue(refs)
        self.assertTrue(all(x["path"].startswith("candidates[") or x["path"].startswith("documentKind") for x in refs))
        page2 = {b["blockId"] for b in doc["blocks"] if b["location"]["page"] == 2}
        self.assertFalse({ref for x in refs for ref in x["refs"]} & page2)

    def test_http_round_trip_with_ocr_on(self):
        """Parse request -> OCR child (stand-in engine) -> status/result -> source-projection -> postprocess."""
        from fastapi.testclient import TestClient
        from notice_ai.integration_api.app import create_app
        from notice_ai.integration_api.models import IntegratedParseResultEnvelope
        from notice_ai.integration_api.tests import fixtures as fx
        with tempfile.TemporaryDirectory(prefix="p117-http-") as tmp:
            root = Path(tmp)
            served = root / "served"
            served.mkdir()
            _image_pdf(served / "mixed.pdf", [("text", ["합성 공고 — 시험용", "참가자격: 소프트웨어사업자"]),
                                              ("scan", (20, 30, 120, 50))])
            _png(served / "evidence.png", 80, 40)
            server = fx.FileServer(served)
            nv = "00000000-0000-4000-8000-0000000000c9"
            app = create_app(root / "data", parser_python=sys.executable, lock_path=root / "res.lock",
                             ocr=runner(root))
            try:
                with TestClient(app) as c:
                    ready = c.get("/health/ready").json()
                    ready = ready.get("error", {}).get("details", {}).get("components", ready)
                    self.assertEqual(ready["parsing"]["formats"]["PNG"]["state"], "READY")
                    self.assertEqual((ready["parsing"]["ocr"], ready["parsing"]["ocrEngine"]["state"]),
                                     ("LOCAL_OPT_IN", "READY"))
                    envs = {}
                    for name, fmt, domain in (("mixed.pdf", "PDF", "NOTICE"), ("evidence.png", "PNG", "COMPANY")):
                        data = (served / name).read_bytes()
                        body = fx.parse_request(server, name, fmt, hashlib.sha256(data).hexdigest(), len(data),
                                                domain=domain, notice_version_id=nv,
                                                document_id="3d7ad963-3493-5d4c-9226-4263686360fc" if domain == "NOTICE" else None,
                                                company_id="00000000-0000-4000-8000-0000000000e1")
                        r = c.post("/internal/v1/document-processes", json=body)
                        self.assertEqual(r.status_code, 202, r.text)
                        st = fx.wait(c, r.json()["aiJobId"], timeout=120)
                        self.assertEqual((st["status"], st["documentStatus"]), ("SUCCEEDED", "PARTIAL"), st)
                        env = c.get(f"/internal/v1/document-processes/{st['aiJobId']}/result").json()
                        IntegratedParseResultEnvelope.model_validate(env)
                        envs[name] = env
                    png_doc = envs["evidence.png"]["parsedDocument"]
                    self.assertEqual(envs["evidence.png"]["file"]["detectedFormat"], "PNG")
                    self.assertTrue(all(b["location"]["source"] == "OCR" for b in png_doc["blocks"]))
                    proj = c.post("/internal/v1/structuring/source-projection",
                                  json={"title": "합성 OCR 공고", "noticeVersionId": nv,
                                        "parseResults": [envs["mixed.pdf"]]})
                    self.assertEqual(proj.status_code, 200, proj.text)
                    proj = proj.json()
                    ocr_ids = set(proj["documents"][0]["ocr"]["blocks"])
                    self.assertEqual(ocr_ids, {b["blockId"] for b in proj["blocks"] if b["location"].get("source") == "OCR"})
                    from notice_ai.integration_api.projection import postprocess_request
                    from notice_ai.evidence_api.tests.fixtures import as_secure
                    pp = c.post("/internal/v1/structuring/postprocess",
                                json=as_secure(postprocess_request(proj, request_id="p117-pp", notice_version_id=nv, attempt_id="synthetic-ocr-attempt-368", profile="v4.2")))
                    self.assertEqual(pp.status_code, 200, pp.text)
                    self.assertEqual(set(pp.json()["ocrSources"]["inputBlocks"]), ocr_ids)
            finally:
                server.close()

    def test_trace_is_absent_without_ocr(self):
        self.assertIsNone(trace.notice_trace([{"blockId": "a", "location": {"page": 1}, "text": "x"}], {}))
        self.assertIsNone(trace.company_trace([], [{"blockId": "a", "location": {}, "text": "x"}]))


if __name__ == "__main__":
    unittest.main()
