"""Clean-checkout smoke tests using generated documents only. No samples, model, GPU or GMS required."""
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest

from fastapi.testclient import TestClient

from notice_ai.integration_api import policy
from notice_ai.integration_api.app import create_app
from notice_ai.integration_api.projection import project_notice
from notice_ai.integration_api.subprocess_parser import SubprocessParser
from notice_ai.integration_api.tests import fixtures as fx
from notice_ai.evidence_api.tests import fixtures as evidence_fixture


@unittest.skipUnless(Path(policy.default_parser_python()).is_file(), "set NOTICE_AI_PARSER_PYTHON to run parser smoke")
class PortableParsing(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(prefix="ai-portable-")
        cls.root = Path(cls.tmp.name)
        cls.token = "synthetic-test-token"
        cls.old_token = os.environ.get("NOTICE_AI_INTERNAL_TOKEN")
        os.environ["NOTICE_AI_INTERNAL_TOKEN"] = cls.token
        try:
            fx.make_synthetic(cls.root / "synthetic")
            cls.files = fx.stage_files(cls.root / "served", cls.root / "synthetic")
            cls.server = fx.FileServer(cls.root / "served")
            cls.client = TestClient(create_app(cls.root / "data", parser=SubprocessParser()))
            cls.client.__enter__()
            cls.headers = {"Authorization": "Bearer " + cls.token}
            cls.envelopes = {}
            for name in ("company_contract.pdf", "list_numbering.docx", "empty.docx", "tail.hwpx"):
                path, fmt, _, sha = cls.files[name]
                request = fx.parse_request(cls.server, name, fmt, sha, path.stat().st_size,
                                           domain="NOTICE", notice_version_id="portable-notice")
                # API IDs are UUIDs, not document text.
                request["noticeVersionId"] = "00000000-0000-4000-8000-000000000001"
                request["accessScope"]["noticeVersionId"] = request["noticeVersionId"]
                r = cls.client.post("/internal/v1/document-processes", json=request, headers=cls.headers)
                assert r.status_code == 202, r.text
                status = fx.wait(cls.client, r.json()["aiJobId"], headers=cls.headers)
                r = cls.client.get(f"/internal/v1/document-processes/{status['aiJobId']}/result", headers=cls.headers)
                assert r.status_code == 200, r.text
                cls.envelopes[name] = r.json()
        except BaseException:
            cls.cleanup()
            raise

    @classmethod
    def cleanup(cls):
        if hasattr(cls, "client"):
            cls.client.__exit__(None, None, None)
        if hasattr(cls, "server"):
            cls.server.close()
        if cls.old_token is None:
            os.environ.pop("NOTICE_AI_INTERNAL_TOKEN", None)
        else:
            os.environ["NOTICE_AI_INTERNAL_TOKEN"] = cls.old_token
        cls.tmp.cleanup()

    @classmethod
    def tearDownClass(cls):
        cls.cleanup()

    def test_pdf_and_docx_real_subprocess(self):
        for name in ("company_contract.pdf", "list_numbering.docx"):
            doc = self.envelopes[name]["parsedDocument"]
            self.assertEqual(doc["documentStatus"], "PARSED")
            self.assertGreater(len(doc["blocks"]), 0)
            for block in doc["blocks"]:
                self.assertEqual(block["textSha256"], hashlib.sha256(block["text"].encode()).hexdigest())
        text = "\n".join(b["text"] for b in self.envelopes["list_numbering.docx"]["parsedDocument"]["blocks"])
        self.assertIn("1. 직접 입력한 번호", text)
        self.assertIn("3) 괄호 번호", text)

    def test_projection_and_stage_one_preparation(self):
        envelopes = [self.envelopes[n] for n in ("company_contract.pdf", "list_numbering.docx")]
        projection = project_notice("합성 연결 시험", envelopes, envelopes[0]["noticeVersionId"])
        self.assertEqual(len(projection["sourceManifest"]["documents"]), 2)
        # Existing synthetic extraction fixture checks API route/auth without any live call.
        response = self.client.post("/internal/v1/structuring/postprocess", json=evidence_fixture.secure_request(),
                                    headers=self.headers)
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(response.json()["nextModelRequest"]["stage"], "stage1")

    def test_hwpx_child_element_tail_is_preserved(self):
        doc = self.envelopes["tail.hwpx"]["parsedDocument"]
        self.assertEqual(doc["documentStatus"], "PARSED")
        text = "".join("".join(b["text"].split()) for b in doc["blocks"])
        self.assertIn("합성원문앞", text)
        self.assertIn("원문뒤누락금지", text)

    def test_auth_and_empty_document(self):
        response = self.client.post("/internal/v1/structuring/postprocess", json=evidence_fixture.secure_request())
        self.assertEqual(response.status_code, 401)
        doc = self.envelopes["empty.docx"]["parsedDocument"]
        self.assertEqual(doc["documentStatus"], "NO_TEXT")
        self.assertEqual(doc["blocks"], [])

    def test_result_bytes_immutable(self):
        env = self.envelopes["company_contract.pdf"]
        route = f"/internal/v1/document-processes/{env['aiJobId']}/result"
        first = self.client.get(route, headers=self.headers)
        second = self.client.get(route, headers=self.headers)
        self.assertEqual(first.content, second.content)
        self.assertEqual(json.loads(first.content)["parsedDocument"]["parseResultId"], env["parsedDocument"]["parseResultId"])
