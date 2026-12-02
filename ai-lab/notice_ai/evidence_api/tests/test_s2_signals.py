"""BE2 S2 input signals produced by v2 using synthetic stored responses, never a model call."""
import copy
import re
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient
from notice_ai import adapter, pipeline
from notice_ai.evidence_api.app import create_app
from notice_ai.evidence_api.derived_contract import description
from notice_ai.evidence_api.fingerprint import jcs_sha256
from notice_ai.evidence_api.postprocess import postprocess
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from . import fixtures as F


def request(docs=None):
    raw = F.request(profile="v4.2", docs=docs)
    raw["postprocessSchemaMajor"] = 2
    raw["requestedInputs"] = [dict(inputKey="PARSE:" + d["parseResultId"], inputKind="DOCUMENT",
        documentId=d["documentId"], contentVersion=d["contentVersion"], parseResultId=d["parseResultId"],
        contentFingerprint=d["fileSha256"], requiredAreas=raw["requestedAreas"], scopeVersion="ALL_PARSED_BLOCKS/v1")
        for d in raw["sourceManifest"]["documents"]]
    return raw


def run(raw):
    with patch.object(adapter, "call") as call:
        result = postprocess(PostprocessRequest.model_validate(raw), raw)
    call.assert_not_called()
    return result


def finish(raw=None, first=None, second=None, incomplete=False):
    raw = copy.deepcopy(raw or request())
    prepared = run(raw)
    raw["stages"]["stage1"] = F.responded(first if first is not None else F.STAGE1,
                                             prepared["nextModelRequest"]["requestSha256"])
    middle = run(raw)
    if middle.get("nextModelRequest"):
        raw["stages"]["stage2"] = F.responded(second if second is not None else F.STAGE2,
            middle["nextModelRequest"]["requestSha256"], status="incomplete" if incomplete else "completed")
    return raw, run(raw)


def cases():
    tree = copy.deepcopy(F.STAGE2); tree["rootId"] = "n-missing"
    docs = F.parsed_documents()
    for b in docs[0]["blocks"]:
        if b["blockId"].startswith("SYNA-p3-"):
            b["text"] = re.sub(r"\d+(?:,\d+)*(?:\.\d+)?", "미기재", b["text"])
    F._finish(docs[0])
    results = {
        "normal": finish(), "zero": finish(first={"items": [], "review": []}),
        "partial_rows": finish(first={"items": [["O", 0, 0], ["E", 1, 99]], "review": []}),
        "stage2_failed": finish(incomplete=True), "invalid_tree": finish(second=tree),
        "points_unparsed": finish(raw=request(docs)),
    }
    original = pipeline._derived
    def unknown(*args, **kw):
        value = original(*args, **kw)
        value["ELIGIBILITY_TREE"]["status"] = "UNKNOWN_NEW_STATUS"
        return value
    with patch.object(pipeline, "_derived", side_effect=unknown):
        results["unsupported_status"] = finish()
    return results


class S2Signals(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cases = cases()

    def test_final_input_scope_and_identity(self):
        for name, (raw, result) in self.cases.items():
            with self.subTest(case=name):
                self.assertEqual(result["postprocessSchemaVersion"], "postprocess/v2")
                self.assertEqual(result["responsePhase"], "FINAL")
                self.assertEqual(result["structuringAttemptId"], raw["structuringAttemptId"])
                self.assertEqual(result["humanReview"], "PENDING")
                self.assertFalse(result["automaticEligibilityDecisionAllowed"])
                self.assertEqual(result["resultContentSha256"], jcs_sha256({k:v for k,v in result.items()
                    if k not in ("requestId", "timing", "resultContentSha256")}))
                expected = {i["inputKey"]: i for i in raw["requestedInputs"]}
                self.assertEqual({o["inputKey"] for o in result["inputOutcomes"]}, set(expected))
                for outcome in result["inputOutcomes"]:
                    item = expected[outcome["inputKey"]]
                    scope = outcome["processedScope"]
                    if scope is not None:
                        for field in ("parseResultId", "contentFingerprint", "requiredAreas"):
                            self.assertEqual(scope[field], item[field])

    def test_failure_zero_and_unparsed_remain_distinct(self):
        get = lambda name: self.cases[name][1]
        self.assertEqual(get("unsupported_status")["validity"]["status"], "HAS_INVALID_PARTS")
        self.assertEqual(get("invalid_tree")["validity"]["status"], "HAS_INVALID_PARTS")
        self.assertEqual(get("stage2_failed")["derivedStatuses"]["ELIGIBILITY_TREE"]["status"], "FAILED")
        self.assertEqual(get("zero")["areas"]["TASK"]["itemCount"], 0)
        self.assertEqual(get("zero")["areas"]["TASK"]["status"], "NOT_FOUND_IN_PROCESSED_INPUT")
        self.assertEqual(get("partial_rows")["areas"]["ELIGIBILITY"]["status"], "FAILED")
        self.assertEqual(get("points_unparsed")["derivedStatuses"]["EVALUATION_POINTS"]["status"], "POINTS_NOT_PARSED")

    def test_spec_exposes_status_vocabulary(self):
        with TestClient(create_app()) as client:
            response = client.get("/internal/v1/structuring/spec")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()["derivedStatuses"], description())
