"""Company extraction and notice validity through the common app (task 114). No sample pack, parser child, model or GMS.

The parse routes are not exercised: the app is built with a parser that is never started (start_worker=False,
probe_on_start=False). Every model response is synthetic (company_extraction.samples / evidence_api fixtures),
so these tests cover routing, the shared auth/cap/error rules and the result contract, not extraction quality.
"""
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

from notice_ai.company_extraction import COMPANY_EXTRACTION_API_VERSION
from notice_ai.company_extraction import samples as S
from notice_ai.company_extraction.tests.secure_samples import request as secure_request
from notice_ai.company_extraction.models import CompanyPostprocessRequest
from notice_ai.company_extraction.service import postprocess as company_postprocess
from notice_ai.evidence_api.tests import fixtures as F
from notice_ai.integration_api import INTEGRATION_API_VERSION, policy
from notice_ai.integration_api.app import CommonMiddleware, create_app
from notice_ai.integration_api.subprocess_parser import SubprocessParser

CE = "/internal/v1/company-extractions"
TOKEN = "synthetic-common-token"


def make_app(root, **kw):
    return create_app(root / "data", parser=SubprocessParser(python=str(root / "no-parser" / "python")),
                      start_worker=False, probe_on_start=False, lock_path=root / "res.lock", **kw)


class CompanyRoutes(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(prefix="p114-common-")
        cls.root = Path(cls.tmp.name)
        cls.app = make_app(cls.root)
        cls.client = TestClient(cls.app)
        cls.client.__enter__()

    @classmethod
    def tearDownClass(cls):
        cls.client.__exit__(None, None, None)
        cls.tmp.cleanup()

    def prepare(self, body):
        r = self.client.post(f"{CE}/prepare", json=body)
        self.assertEqual(r.status_code, 200, r.text)
        return r.json()

    def responded(self, key, output=None, doc=None):
        body=secure_request(certificate=key=='C3')
        if doc is not None:
            body['parsedDocument']['documentStatus']=doc['documentStatus']
            body['parsedDocument']['coverage']=doc['coverage']
        p=self.prepare(body)
        output=output or {'documentKind':None,'candidates':[], 'notFound':body['requestedCandidateTypes'],'review':[]}
        body['stage']=S.responded(output,p['modelRequest']['requestSha256'])
        return body

    def postprocess(self, body, status=200):
        r = self.client.post(f"{CE}/postprocess", json=body, headers={"X-Request-Id": "p114-rid"})
        self.assertEqual(r.status_code, status, r.text)
        self.assertEqual(r.headers["x-request-id"], "p114-rid")
        return r.json()

    def error(self, body, path="postprocess"):
        r = self.client.post(f"{CE}/{path}", json=body, headers={"X-Request-Id": "p114-err"})
        e = r.json()
        self.assertEqual((e["success"], e["meta"]["requestId"], e["meta"]["apiVersion"]),
                         (False, "p114-err", INTEGRATION_API_VERSION))
        self.assertEqual(r.headers["x-request-id"], "p114-err")
        return r.status_code, e["error"]["code"], r.text

    # ---- prepare -> synthetic raw response -> postprocess -----------------------------------------------------------
    def test_round_trip_candidates(self):
        output={'documentKind':None,'candidates':[{'type':'PROJECT','fields':{
            'projectName':{'text':'[PII:TEXT_1]','src':1},'totalAmount':{'text':'300,000,000원','src':10}}}],
            'notFound':[],'review':[]}
        body=self.responded('C1',output)
        r=self.postprocess(body)
        self.assertEqual(r['stage']['requestIdentity'],'VERIFIED')
        self.assertEqual(r['candidates'][0]['fields']['projectName']['value'],'가상기업 문서관리 구축')
        self.assertEqual(r['candidates'][0]['fields']['totalAmount']['value'],300000000)
        self.assertEqual((r['humanReview'],r['automaticProfileAdoptionAllowed']),('PENDING',False))
        direct=company_postprocess(CompanyPostprocessRequest.model_validate(body),body)
        self.assertEqual(r['resultContentSha256'],direct['resultContentSha256'])

    def test_zero_found_is_not_failure(self):
        r = self.postprocess(self.responded("C3", {"documentKind": None, "candidates": [],
                                                   "notFound": ["CERTIFICATION"], "review": []}))
        t = r["typeStatuses"]["CERTIFICATION"]
        self.assertEqual((r["overallStatus"], t["status"], t["candidateCount"]),
                         ("COMPLETE", "NOT_FOUND_IN_PROCESSED_INPUT", 0))

    def test_not_called_yet_is_not_executed(self):
        r = self.postprocess(secure_request())
        self.assertEqual((r["overallStatus"], r["typeStatuses"]["PROJECT"]["candidateCount"]), ("NOT_EXECUTED", None))
        self.assertIsNotNone(r["nextModelRequest"])

    def test_partial_input(self):
        base = S.documents()["C3"]
        doc = S._document("C3", "PDF", [(b["blockId"], b["locationKind"], b["kind"], b["location"], b["text"])
                                        for b in base["blocks"]], "pymupdf-synthetic", status="PARTIAL",
                          coverage="PARTIAL", missing=("page:3",))
        r = self.postprocess(self.responded("C3", doc=doc))
        self.assertEqual((r["overallStatus"], r["overallReason"]), ("PARTIAL", "SOURCE_PARTIALLY_PARSED"))

    def test_quote_not_in_cited_source_is_rejected_value_not_request(self):
        out={'documentKind':None,'candidates':[{'type':'PROJECT','fields':{
            'projectName':{'text':'[PII:TEXT_1]','src':1},'contractorName':{'text':'가상기업 주식회사','src':0}}}],
            'notFound':[],'review':[]}
        r=self.postprocess(self.responded('C1',out))
        f=r['candidates'][0]['fields']['contractorName']
        self.assertEqual((f['status'],f['rejectedReason'],f['value']),('REJECTED','SECURITY_QUOTE_MISMATCH',None))

    def test_hash_version_and_identity_refusals_use_common_envelope(self):
        secret = "비공개-원문-문장-P114"
        body = self.responded("C1")
        body["parsedDocument"]["blocks"][0]["text"] = secret
        status, code, text = self.error(body)
        self.assertEqual((status, code), (422, "BLOCK_TEXT_HASH_MISMATCH"))
        self.assertNotIn(secret, text)

        body = self.responded("C1")
        body["versions"]["promptVersion"] = "company-extract-ko-9.9"
        self.assertEqual(self.error(body)[:2], (422, "EXTRACTION_VERSION_UNSUPPORTED"))

        body = self.responded("C1")
        body["stage"]["requestSha256"] = "1" * 64
        self.assertEqual(self.error(body)[:2], (422, "MODEL_REQUEST_MISMATCH"))

        body = S.request("C1")
        body["parsedDocument"]["blocks"][0]["text"] = secret
        del body["target"]["fileSha256"]
        status, code, text = self.error(body, "prepare")
        self.assertEqual((status, code), (422, "VALIDATION_ERROR"))
        self.assertNotIn(secret, text)

    def test_auth_on_company_routes(self):
        with patch.dict(os.environ, {policy.AUTH_TOKEN_ENV: TOKEN}):
            for method, path in (("get", f"{CE}/spec"), ("post", f"{CE}/prepare"), ("post", f"{CE}/postprocess")):
                for headers in ({}, {"Authorization": "Bearer wrong"}):
                    r = getattr(self.client, method)(path, headers=headers, **({"json": {}} if method == "post" else {}))
                    self.assertEqual((r.status_code, r.json()["error"]["code"], r.json()["meta"]["apiVersion"]),
                                     (401, "AUTHENTICATION_REQUIRED", INTEGRATION_API_VERSION), (path, headers))
            ok = {"Authorization": f"Bearer {TOKEN}"}
            self.assertEqual(self.client.get(f"{CE}/spec", headers=ok).status_code, 200)
            self.assertEqual(self.client.post(f"{CE}/prepare", json=secure_request(), headers=ok).status_code, 200)
            self.assertEqual(self.client.get("/health/live").status_code, 200)

    def test_body_cap_applies(self):
        with TestClient(make_app(self.root / "cap", max_body_bytes=1000)) as c:
            r = c.post(f"{CE}/prepare", json=S.request("C1"))
            self.assertEqual((r.status_code, r.json()["error"]["code"]), (413, "PAYLOAD_TOO_LARGE"))

    # ---- wiring --------------------------------------------------------------------------------------------------
    def test_one_middleware_and_existing_routes_kept(self):
        self.assertEqual([m.cls for m in self.app.user_middleware], [CommonMiddleware])
        paths = self.app.openapi()["paths"]
        for p in ("/internal/v1/document-processes", "/internal/v1/structuring/source-projection",
                  "/internal/v1/structuring/postprocess", "/internal/v1/rerank", "/health/live", "/health/ready",
                  f"{CE}/spec", f"{CE}/prepare", f"{CE}/postprocess"):
            self.assertIn(p, paths)
        # Company models must not rename the notice/rerank/parse components (class-name collision).
        schemas = self.app.openapi()["components"]["schemas"]
        for name in ("PostprocessRequest", "StageInput", "Options", "Candidate", "Versions", "RerankRequest",
                     "CompanyPrepareRequest", "CompanyPostprocessRequest", "CompanyPostprocessResult"):
            self.assertIn(name, schemas)

    def test_readiness_lists_company_versions(self):
        r = self.client.get("/health/ready")  # parser child missing here: 503 with the component body
        body = r.json() if r.status_code == 200 else r.json()["error"]["details"]["components"]
        self.assertEqual(body["versions"]["companyExtractionApi"], COMPANY_EXTRACTION_API_VERSION)
        spec = self.client.get(f"{CE}/spec")
        self.assertEqual(spec.status_code, 200)
        schema = spec.json()["extractionSchemaVersion"]
        self.assertEqual(schema, "company-extraction/v1")
        self.assertEqual(body["versions"]["companyExtractionSchema"], schema)
        self.assertEqual(body["companyExtraction"]["modelCalls"], "NONE_BE_CALLS_GMS")


class NoticeValidityThroughCommonApp(unittest.TestCase):
    def test_transmission_rejection_is_422_and_never_echoes_input(self):
        from notice_ai.transmission_security import SecurityError
        with tempfile.TemporaryDirectory(prefix="p406-security-") as d, TestClient(make_app(Path(d))) as c:
            with patch("notice_ai.evidence_api.app.postprocess", side_effect=SecurityError("SECURITY_NUMERIC")):
                response = c.post("/internal/v1/structuring/postprocess", json=F.secure_request(),
                                  headers={"X-Request-Id": "p406-security"})
            self.assertEqual(response.status_code, 422)
            body = response.json()
            self.assertEqual(body["error"]["code"], "SECURITY_NUMERIC")
            self.assertFalse(body["error"]["retryable"])
            self.assertEqual(body["meta"]["requestId"], "p406-security")
            self.assertEqual(body["meta"]["apiVersion"], INTEGRATION_API_VERSION)
            self.assertNotIn("Traceback", response.text)

    def test_invalid_tree_complete_run(self):
        with tempfile.TemporaryDirectory(prefix="p114-validity-") as d, TestClient(make_app(Path(d))) as c:
            url = "/internal/v1/structuring/postprocess"
            s1 = c.post(url, json=F.secure_request()).json()["nextModelRequest"]["requestSha256"]
            s2 = c.post(url, json=F.secure_request(stage1=F.responded(F.STAGE1, s1))).json()["nextModelRequest"]["requestSha256"]
            tree = F.clone(F.STAGE2)
            tree["rootId"] = "n-missing"
            r = c.post(url, json=F.secure_request(stage1=F.responded(F.STAGE1, s1), stage2=F.responded(tree, s2)))
            self.assertEqual(r.status_code, 200, r.text)
            body = r.json()
            self.assertEqual((body["overallStatus"], body["validity"]["status"]), ("COMPLETE", "HAS_INVALID_PARTS"))
            self.assertEqual(body["validity"]["invalidParts"][0]["part"], "ELIGIBILITY_TREE")
            self.assertFalse(body["automaticEligibilityDecisionAllowed"])


if __name__ == "__main__":
    unittest.main()
