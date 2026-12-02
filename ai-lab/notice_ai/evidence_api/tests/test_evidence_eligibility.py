import copy
import json
import unittest
from types import SimpleNamespace

from notice_ai.evidence_api.evidence_eligibility import VERSION, apply, is_storable
from notice_ai.evidence_api.errors import ApiError
from notice_ai.evidence_api.fingerprint import jcs_sha256
from notice_ai.evidence_api.prepare import prompt_spec
from notice_ai.secure_contract import validate_final
from notice_ai.util import sha256_text
from .fixtures import mixed_notice as notice
from . import fixtures as F
from .test_contract_v1 import run


def request_with(text, all_blank=False, ocr=False):
    docs = F.parsed_documents()
    docs[1]["blocks"][1]["text"] = text
    if all_blank:
        for block in docs[1]["blocks"]:
            block["text"] = "   "
    if ocr:
        docs[1]["blocks"][1]["location"]["source"] = "OCR"
    F._finish(docs[1])
    raw = F.request(profile="v4.2", docs=docs)
    raw["postprocessSchemaMajor"] = 2
    raw["requestedInputs"] = [dict(inputKey="PARSE:" + d["parseResultId"], inputKind="DOCUMENT",
        documentId=d["documentId"], contentVersion=d["contentVersion"], parseResultId=d["parseResultId"],
        contentFingerprint=d["fileSha256"], requiredAreas=raw["requestedAreas"], scopeVersion="ALL_PARSED_BLOCKS/v1")
        for d in raw["sourceManifest"]["documents"]]
    return raw


def through(raw):
    prep = run(raw)
    raw["stages"]["stage1"] = F.responded(F.STAGE1, prep["nextModelRequest"]["requestSha256"])
    stage1 = run(raw)
    raw["stages"]["stage2"] = F.responded(F.STAGE2, stage1["nextModelRequest"]["requestSha256"])
    return run(raw)


class StorageEligibility(unittest.TestCase):
    def test_postgresql_u0020_boundary(self):
        for value in (None, "", " ", "    "):
            with self.subTest(excluded=repr(value)):
                self.assertFalse(is_storable(value))
        for value in ("\t", "\n", "\r\n", "\u3000", "\u00a0", " \t ", " \u3000 ", " x "):
            with self.subTest(kept=repr(value)):
                self.assertTrue(is_storable(value))

    def test_no_coercion_of_invalid_text(self):
        for value in (0, False, [], {}):
            with self.subTest(value=repr(value)):
                with self.assertRaises(TypeError):
                    is_storable(value)

    def test_reference_graph_and_aliases(self):
        req = SimpleNamespace(blocks=[SimpleNamespace(blockId="empty", text="  "),
                                      SimpleNamespace(blockId="kept", text="\t")])
        body = dict(versions={}, evidence={
            "E0": dict(blockId="empty", quote="canonical alias text", alsoAppearsAt=[]),
            "E1": dict(blockId="kept", quote="\t", alsoAppearsAt=["E0"])},
            items=[dict(itemKey="T1", evidenceKeys=["E0", "E1"])],
            eligibilityTree={"tree":{"nodes":[dict(evidenceKeys=["E0", "E1"], equivalentEvidenceKeys=["E0"])]}},
            evaluationPoints=[dict(candidates=[dict(spanKeys=["E0", "E1"])],
                                   declaredPoints=[dict(spanKey="E0"),dict(spanKey="E1")])],
            submissionDocuments=dict(lists=[dict(documentId="D",items=[dict(blockIds=["empty", "kept"])])]))
        before = copy.deepcopy(req)
        apply(req, body)
        self.assertEqual(req, before)
        self.assertEqual(set(body["evidence"]), {"E1"})
        self.assertEqual(body["evidence"]["E1"]["alsoAppearsAt"], [])
        self.assertEqual(body["items"][0]["evidenceKeys"], ["E1"])
        node = body["eligibilityTree"]["tree"]["nodes"][0]
        self.assertEqual(node["equivalentEvidenceKeys"], [])
        self.assertEqual(body["evaluationPoints"][0]["candidates"][0]["spanKeys"], ["E1"])
        self.assertEqual(body["evaluationPoints"][0]["declaredPoints"], [dict(spanKey="E1")])
        self.assertEqual(body["submissionDocuments"]["lists"][0]["items"][0]["blockIds"], ["kept"])

    def test_all_empty_evidence_is_failure_not_empty_success(self):
        req = SimpleNamespace(blocks=[SimpleNamespace(blockId="b",text=" ")])
        body = dict(versions={},evidence={"k":dict(blockId="b")},items=[dict(itemKey="T1",evidenceKeys=["k"])])
        with self.assertRaises(ApiError) as caught:
            apply(req,body)
        self.assertEqual(caught.exception.code,"EVIDENCE_MISSING")
        self.assertEqual(caught.exception.status,422)
        self.assertFalse(caught.exception.retryable)

    def test_absent_source_is_not_silently_dropped(self):
        req = SimpleNamespace(blocks=[])
        body = dict(versions={},evidence={"k":dict(blockId="missing")},items=[dict(itemKey="T1",evidenceKeys=["k"])])
        apply(req,body)
        self.assertIn("k",body["evidence"])

    def test_selected_whole_space_only_unit_is_rejected(self):
        raw=request_with(" ",all_blank=True)
        before=copy.deepcopy(raw)
        prep=run(raw)
        raw["stages"]["stage1"]=F.responded({"items":[["T",4,4]],"review":[]},prep["nextModelRequest"]["requestSha256"])
        with self.assertRaises(ApiError) as caught:
            run(raw)
        self.assertEqual(caught.exception.code,"EVIDENCE_MISSING")
        self.assertEqual(caught.exception.status,422)
        self.assertEqual(raw["blocks"],before["blocks"])
        self.assertEqual(raw["sourceManifest"],before["sourceManifest"])

    def test_mixed_range_preserves_source_and_source_hashes(self):
        raw = request_with("   ")
        before = copy.deepcopy(raw)
        body = through(raw)
        bid = "SYNB-section0-P0002"
        self.assertNotIn(bid,{e["blockId"] for e in body["evidence"].values()})
        self.assertEqual(raw["blocks"],before["blocks"])
        self.assertEqual(raw["sourceManifest"],before["sourceManifest"])
        self.assertEqual(body["source"]["blocksReceived"],len(before["blocks"]))
        self.assertEqual(body["versions"]["evidenceEligibilityVersion"],VERSION)
        original={(d["parseResultId"],b["blockId"]):dict(documentId=b["documentId"],quoteSha256=sha256_text(b["text"]))
                  for d in raw["sourceManifest"]["documents"] for b in raw["blocks"] if b["documentId"]==d["documentId"]}
        validate_final(body,raw["requestedInputs"],original)
        self.assertEqual(body["resultContentSha256"],jcs_sha256({k:v for k,v in body.items() if k not in ("requestId","timing","resultContentSha256")}))
        self.assertTrue(any(i["area"]=="TASK" and i["evidenceKeys"] for i in body["items"]))

    def test_non_u0020_whitespace_kept_with_exact_hash(self):
        for value in ("\t", "\n", "\r\n", "\u3000", "\u00a0", " \t ", " \u00a0 "):
            with self.subTest(value=repr(value)):
                raw=request_with(value)
                body=through(raw)
                evidence=[e for e in body["evidence"].values() if e["blockId"]=="SYNB-section0-P0002"]
                self.assertEqual(len(evidence),1)
                self.assertEqual(evidence[0]["quoteSha256"],sha256_text(value))
                self.assertEqual(evidence[0]["displayQuote"],value)

    def test_normal_leading_trailing_whitespace_never_normalised(self):
        value="  안전 원문\r\n\u00a0 "
        raw=request_with(value);body=through(raw)
        evidence=next(e for e in body["evidence"].values() if e["blockId"]=="SYNB-section0-P0002")
        self.assertEqual(evidence["quoteSha256"],sha256_text(value))
        self.assertEqual(evidence["displayQuote"],value)

    def test_spec_and_output_version_and_replay_are_deterministic(self):
        self.assertEqual(prompt_spec("v4.2")["evidenceEligibilityVersion"],VERSION)
        self.assertNotIn("evidenceEligibilityVersion",prompt_spec("v4"))
        raw=request_with(" ");a=through(raw);b=run(raw)
        self.assertEqual(a["resultId"],b["resultId"])
        self.assertEqual(a["resultContentSha256"],b["resultContentSha256"])

    def test_referenced_only_output_uses_same_rule(self):
        raw=request_with(" ");prep=run(raw)
        raw["promptUnits"]=prep["nextModelRequest"]["promptUnits"]
        selected={bid for unit in raw["promptUnits"] for bid in unit["blockIds"]}
        raw["blocks"]=[block for block in raw["blocks"] if block["blockId"] in selected]
        raw["sourceScope"]="REFERENCED_ONLY"
        raw["stages"]["stage1"]=F.responded(F.STAGE1,prep["nextModelRequest"]["requestSha256"])
        body=run(raw)
        self.assertNotIn("SYNB-section0-P0002",{e["blockId"] for e in body["evidence"].values()})

    def test_ocr_trace_keeps_input_without_stale_evidence(self):
        raw=request_with(" ",ocr=True)
        body=through(raw)
        trace=body["ocrSources"]
        self.assertIn("SYNB-section0-P0002",trace["inputBlocks"])
        self.assertIn("SYNB-section0-P0002",trace["inputBlocksWithoutEvidence"])
        self.assertEqual(trace["evidence"],{})
        self.assertEqual(trace["referencedBy"],[])


if __name__ == "__main__":
    unittest.main()
