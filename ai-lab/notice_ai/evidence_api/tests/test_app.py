"""HTTP layer through TestClient: routes, auth, error bodies, readiness. No server process, no model load."""
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi import FastAPI
from fastapi.testclient import TestClient

from notice_ai.evidence_api.app import (AUTH_TOKEN_ENV, build_postprocess_router, build_rerank_router, create_app,
                                        install_error_handlers)
from notice_ai.evidence_api.rerank import RerankEngine

from . import fixtures as F
from .test_rerank import request as rerank_request
from .test_s2_signals import request as v2_request

PP = "/internal/v1/structuring/postprocess"
RR = "/internal/v1/rerank"


class App(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.env = patch.dict(os.environ, {}, clear=False)
        self.env.start()
        os.environ.pop(AUTH_TOKEN_ENV, None)
        self.client = TestClient(create_app(model_dir=Path(self.tmp.name) / "none",
                                             lock_path=Path(self.tmp.name) / "l.lock"))

    def tearDown(self):
        self.env.stop()
        self.tmp.cleanup()

    def test_postprocess_route_and_hash(self):
        r = self.client.post(PP, json=v2_request())
        self.assertEqual(r.status_code, 200)
        body = r.json()
        self.assertEqual(body["postprocessSchemaVersion"], "postprocess/v2")
        self.assertEqual(len(body["inputSha256"]), 64)

    def test_semantic_rejection_body(self):
        raw = v2_request()
        raw["blocks"][0]["text"] += "x"
        r = self.client.post(PP, json=raw, headers={"X-Request-Id": "req-abc"})
        self.assertEqual(r.status_code, 422)
        body = r.json()
        self.assertEqual((body["success"], body["error"]["code"], body["meta"]["requestId"]),
                         (False, "BLOCK_TEXT_HASH_MISMATCH", "req-abc"))
        self.assertNotIn("사업개요", r.text)

    def test_validation_error_lists_fields_only(self):
        raw = F.request()
        raw["sourceScope"] = "SOME"
        raw["sourceManifest"]["title"] = "비공개 제목 문자열"
        r = self.client.post(PP, json=raw)
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (422, "VALIDATION_ERROR"))
        self.assertIn("sourceScope", r.json()["error"]["details"]["fields"])
        self.assertNotIn("비공개 제목 문자열", r.text)

    def test_rerank_routes(self):
        self.assertEqual(self.client.post(RR, json=rerank_request()).status_code, 200)
        r = self.client.post(RR, json=rerank_request("CROSS_ENCODER"))
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (503, "AI_MODEL_NOT_READY"))

    def test_health(self):
        self.assertEqual(self.client.get("/health/live").json()["status"], "UP")
        ready = self.client.get("/health/ready").json()
        self.assertEqual(ready["modes"]["CROSS_ENCODER"]["state"], "UNAVAILABLE")
        self.assertEqual(ready["modes"]["BM25_ONLY"]["state"], "READY")
        self.assertEqual(ready["auth"], "LOCAL_TEST_MODE_NO_TOKEN")
        strict = TestClient(create_app(model_dir=Path(self.tmp.name) / "none", require_model=True))
        r = strict.get("/health/ready")
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (503, "AI_MODEL_NOT_READY"))

    def test_token_auth(self):
        os.environ[AUTH_TOKEN_ENV] = "local-test-token"
        r = self.client.post(RR, json=rerank_request())
        self.assertEqual((r.status_code, r.json()["error"]["code"]), (401, "AUTHENTICATION_REQUIRED"))
        self.assertNotIn("local-test-token", r.text)
        ok = self.client.post(RR, json=rerank_request(), headers={"Authorization": "Bearer local-test-token"})
        self.assertEqual(ok.status_code, 200)
        self.assertEqual(self.client.get("/health/live").status_code, 200)

    def test_routers_mount_in_another_app(self):
        app = FastAPI()
        install_error_handlers(app)
        app.include_router(build_postprocess_router())
        app.include_router(build_rerank_router(RerankEngine(Path(self.tmp.name) / "none")))
        c = TestClient(app)
        self.assertEqual(c.post(PP, json=v2_request()).status_code, 200)
        self.assertEqual(c.post(RR, json=rerank_request()).status_code, 200)

    def test_openapi_has_request_schemas(self):
        spec = self.client.get("/openapi.json").json()
        self.assertIn(PP, spec["paths"])
        self.assertIn(RR, spec["paths"])
        self.assertIn("PostprocessRequest", spec["components"]["schemas"])
        self.assertIn("RerankRequest", spec["components"]["schemas"])

    def test_legacy_generation_still_rejected(self):
        response = self.client.post(PP, json=F.request())
        self.assertEqual(response.status_code, 422)
        self.assertEqual(response.json()["error"]["code"], "SECURE_CONTRACT_REQUIRED")


if __name__ == "__main__":
    unittest.main()
