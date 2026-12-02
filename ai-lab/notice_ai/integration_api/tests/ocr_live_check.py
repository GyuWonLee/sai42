"""Optional real-OCR connection check (task 117). Not collected by CI discovery (file name is not test*.py).

Runs only when the operator variables point at the OCR environment and the task-108 model folder, and the sample
folder holds the three synthetic task-102 samples with their manifest SHA256:

  NOTICE_AI_OCR_PYTHON=<task-108 venv python>  NOTICE_AI_OCR_MODEL_DIR=<output/paddle-ocr-retry-results-20261102/models/rapidocr>
  NOTICE_AI_OCR_LIVE_SAMPLES=<output/ai-parser-comparison-20261102/samples/files>  [NOTICE_AI_OCR_LIVE_OUT=<new folder>]
  python -B -m unittest notice_ai.integration_api.tests.ocr_live_check

It checks the mechanical path - API request -> OCR child with the real RapidOCR/ONNX models -> status -> result ->
source-projection -> notice / company prepare - and that the classifier stays unloaded. It does not measure OCR
quality and asserts nothing about recognised text beyond provenance and flags.
"""
import hashlib
import json
import os
import sys
import tempfile
import time
import unittest
from pathlib import Path

from notice_ai.integration_api import policy

SAMPLES = {  # task-102 manifest task102-samples-1, all SYNTHETIC
    "S08_mixed.pdf": ("PDF", "NOTICE", "da0e4b4e3b04c21281c1591b7e5f2c02a369ae3c5ca943c720eb3e2d221459a1"),
    "S09_certificate.png": ("PNG", "COMPANY", "c34f7564a7c97775f50bd8369f425fe9af6dd347cc04e9df56c08991e2200d4a"),
    "S10_performance.jpg": ("JPEG", "COMPANY", "c9d632be01cff4fdd5a1d997234cc3ae2e3b82010ef28d9c3cbfc912de73fe03"),
}
SAMPLE_DIR = os.environ.get("NOTICE_AI_OCR_LIVE_SAMPLES")
LIVE = bool(os.environ.get(policy.OCR_PYTHON_ENV) and os.environ.get(policy.OCR_MODEL_DIR_ENV) and SAMPLE_DIR)
NV = "00000000-0000-4000-8000-0000000117a1"
COMPANY = "00000000-0000-4000-8000-0000000117c1"


@unittest.skipUnless(LIVE, "set NOTICE_AI_OCR_PYTHON, NOTICE_AI_OCR_MODEL_DIR and NOTICE_AI_OCR_LIVE_SAMPLES")
class LiveOcr(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from fastapi.testclient import TestClient
        from notice_ai.integration_api.app import create_app
        from notice_ai.integration_api.ocr.runner import OcrRunner
        from notice_ai.integration_api.tests import fixtures as fx
        for name, (_, _, sha) in SAMPLES.items():
            got = hashlib.sha256((Path(SAMPLE_DIR) / name).read_bytes()).hexdigest()
            if got != sha:
                raise AssertionError(f"sample {name} differs from the task-102 manifest")
        out = os.environ.get("NOTICE_AI_OCR_LIVE_OUT")
        cls.out = Path(out) if out else None
        if cls.out:
            cls.out.mkdir(parents=True, exist_ok=False)
        cls.tmp = tempfile.TemporaryDirectory(prefix="p117-live-")
        root = Path(cls.tmp.name)
        cls.server = fx.FileServer(Path(SAMPLE_DIR))
        cls.fx = fx
        cls.ocr = OcrRunner("LOCAL_OPT_IN")
        cls.app = create_app(root / "data", parser_python=os.environ.get(policy.PARSER_PYTHON_ENV) or sys.executable,
                             lock_path=root / "res.lock", ocr=cls.ocr)
        cls.client = TestClient(cls.app)
        cls.client.__enter__()
        cls.record = {"samples": {k: v[2] for k, v in SAMPLES.items()}, "documents": {}}

    @classmethod
    def tearDownClass(cls):
        cls.client.__exit__(None, None, None)
        cls.server.close()
        cls.record["activeOcrChildrenAfterClose"] = cls.ocr.active()
        if cls.out:
            (cls.out / "live-summary.json").write_text(json.dumps(cls.record, ensure_ascii=False, indent=1) + "\n",
                                                       encoding="utf-8")
        cls.tmp.cleanup()

    def _dump(self, name, obj):
        if self.out:
            (self.out / name).write_text(json.dumps(obj, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")

    def parse(self, name):
        fmt, domain, sha = SAMPLES[name]
        size = (Path(SAMPLE_DIR) / name).stat().st_size
        body = self.fx.parse_request(self.server, name, fmt, sha, size, domain=domain, notice_version_id=NV,
                                     company_id=COMPANY)
        t0 = time.monotonic()
        r = self.client.post("/internal/v1/document-processes", json=body)
        self.assertEqual(r.status_code, 202, r.text)
        stages = []
        end = time.monotonic() + 600
        while time.monotonic() < end:
            st = self.client.get(f"/internal/v1/document-processes/{r.json()['aiJobId']}").json()
            if (st.get("progress") or {}).get("step") == "OCR":
                stages.append(st["progress"].get("pagesDone"))
            if st["status"] not in ("QUEUED", "PROCESSING"):
                break
            time.sleep(0.2)
        self.assertEqual(st["status"], "SUCCEEDED", st)
        env = self.client.get(f"/internal/v1/document-processes/{st['aiJobId']}/result").json()
        doc = env["parsedDocument"]
        pa = doc["extensions"]["parseApi"]["ocr"]
        self.record["documents"][name] = {
            "documentStatus": doc["documentStatus"], "coverage": doc["coverage"], "ocrStatus": pa["status"],
            "ocrReason": pa["reason"], "units": pa["units"], "ocrBlockCount": pa.get("ocrBlockCount"),
            "engineVersion": doc["versions"]["ocrEngineVersion"],
            "engineStateAfterRun": doc["extensions"]["integration"].get("ocr", {}).get("run", {}).get("engineState"),
            "reviewReasonCounts": doc["extensions"]["integration"].get("ocr", {}).get("reviewReasonCounts"),
            "ocrProgressSeen": bool(stages), "wallSeconds": round(time.monotonic() - t0, 2)}
        self._dump(f"result-{name}.json", env)
        return env

    def test_1_probe_real_engine(self):
        p = self.ocr.probe()
        self.record["probe"] = {k: p.get(k) for k in ("state", "reason", "libraries", "engine", "childPython", "probeMs")}
        self.assertEqual(p["state"], "READY", p)
        self.assertEqual((p["libraries"]["rapidocr"], p["libraries"]["onnxruntime"]), ("3.10.0", "1.31.1"))
        self.assertEqual(p["engine"], {"detLoaded": True, "recLoaded": True, "clsLoaded": False, "useCls": False})
        self.assertTrue(p["config"]["Rec.model_path"].endswith("korean_PP-OCRv5_rec_mobile.onnx"))
        self.assertFalse(p["config"]["Global.use_cls"])

    def test_2_round_trip(self):
        from notice_ai.company_extraction import samples as CS
        from notice_ai.integration_api.models import IntegratedParseResultEnvelope
        from notice_ai.integration_api.projection import postprocess_request
        envs = {name: self.parse(name) for name in SAMPLES}
        for name, env in envs.items():
            IntegratedParseResultEnvelope.model_validate(env)
            doc = env["parsedDocument"]
            ocr_blocks = [b for b in doc["blocks"] if b["location"].get("source") == "OCR"]
            self.assertTrue(ocr_blocks, name)
            self.assertNotEqual(doc["coverage"]["state"], "COMPLETE", name)  # OCR never completes a document
            ann = doc["extensions"]["integration"]["blocks"]
            self.assertTrue(all(ann[b["blockId"]]["ocr"]["reviewRequired"] for b in ocr_blocks))
            self.assertFalse(doc["extensions"]["integration"]["ocr"]["run"]["engineState"]["clsLoaded"])
        s08 = envs["S08_mixed.pdf"]["parsedDocument"]
        layer = [b for b in s08["blocks"] if b["locationKind"] == "PDF_BLOCK"]
        self.assertTrue(layer)  # the text pages keep their text-layer blocks
        proj = self.client.post("/internal/v1/structuring/source-projection",
                                json={"title": "합성 혼합 공고(S08)", "noticeVersionId": NV,
                                      "parseResults": [envs["S08_mixed.pdf"]]})
        self.assertEqual(proj.status_code, 200, proj.text)
        proj = proj.json()
        prep = self.client.post("/internal/v1/structuring/postprocess",
                                json=postprocess_request(proj, request_id="p117-live", notice_version_id=NV))
        self.assertEqual(prep.status_code, 200, prep.text)
        prep = prep.json()
        self.assertEqual(set(prep["ocrSources"]["inputBlocks"]), set(proj["documents"][0]["ocr"]["blocks"]))
        self.assertEqual(prep["overallStatus"], "NOT_EXECUTED")
        self._dump("projection-S08.json", proj)
        self._dump("notice-prepare-S08.json", prep)
        company = {}
        from notice_ai.company_extraction.security import PROMPT
        for name in ("S09_certificate.png", "S10_performance.jpg"):
            doc = envs[name]["parsedDocument"]
            body = CS.request("C3", doc=doc)
            body["target"]["companyId"] = COMPANY
            body["target"]["documentType"] = "CERTIFICATE" if name.startswith("S09") else "PROJECT_EVIDENCE"
            body["requestedCandidateTypes"] = ["CERTIFICATION"] if name.startswith("S09") else ["PROJECT"]
            # HTTP major 0 was retired; exercise the current secure contract, keeping original OCR locations.
            body["extractionSchemaMajor"] = 1
            body["versions"]["promptVersion"] = PROMPT
            body["versions"]["profileFieldsVersion"] = "2026-11-05.v6"
            r = self.client.post("/internal/v1/company-extractions/prepare", json=body)
            self.assertEqual(r.status_code, 200, r.text)
            r = r.json()
            if r["status"] == "NOT_EXECUTED":
                # OCR lines can be outside structured masking's supported forms. Never bypass the send gate.
                self.assertEqual(r["reason"], "MASKING_UNSUPPORTED")
                self.assertIsNone(r["modelRequest"])
                self.assertFalse(r.get("ocrSources", {}).get("sentBlockIds"))
            else:
                self.assertEqual(r["status"], "READY")
                self.assertTrue(r["ocrSources"]["sentBlockIds"])
                self.assertIn("SOURCE_PARTIALLY_PARSED", r["input"]["coverageReasons"])
            company[name] = {"status": r["status"], "inputCoverage": r["input"]["inputCoverage"],
                             "ocrSentBlocks": len(r.get("ocrSources", {}).get("sentBlockIds", [])),
                             "reason": r.get("reason")}
            self._dump(f"company-prepare-{name}.json", r)
        self.record["projection"] = {"ocrBlocks": len(proj["documents"][0]["ocr"]["blocks"]),
                                     "projectionSha256": proj["projectionSha256"]}
        self.record["noticePrepare"] = {"ocrInputBlocks": len(prep["ocrSources"]["inputBlocks"]),
                                        "status": prep["overallStatus"]}
        self.record["companyPrepare"] = company


if __name__ == "__main__":
    unittest.main()
