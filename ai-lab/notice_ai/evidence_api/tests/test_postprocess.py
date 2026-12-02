"""Post-processing on synthetic ParsedDocuments and on the stored public J responses. No network, no model call."""
import json
import unittest
from unittest.mock import patch

from notice_ai import adapter
from notice_ai.evidence_api import j_replay
from notice_ai.evidence_api.errors import ApiError
from notice_ai.evidence_api.postprocess import postprocess
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from notice_ai.util import sha256_text

from . import fixtures as F


def run(raw):
    with patch.object(adapter, "call") as call:
        out = postprocess(PostprocessRequest.model_validate(raw), raw)
        call.assert_not_called()
    return out


def rejected(test, raw, code):
    with test.assertRaises(ApiError) as ctx:
        run(raw)
    test.assertEqual((ctx.exception.status, ctx.exception.code), (422, code))
    return ctx.exception


class Flow(unittest.TestCase):
    """BE flow: prepare stage 1 -> stage-1 response -> prepare stage 2 -> final."""

    @classmethod
    def setUpClass(cls):
        cls.r0 = run(F.request())
        cls.sha1 = cls.r0["nextModelRequest"]["requestSha256"]
        cls.s1 = F.responded(F.STAGE1, cls.sha1, rid="resp_s1")
        cls.r1 = run(F.request(stage1=cls.s1))
        cls.sha2 = cls.r1["nextModelRequest"]["requestSha256"]
        cls.s2 = F.responded(F.STAGE2, cls.sha2, rid="resp_s2")
        cls.r2 = run(F.request(stage1=cls.s1, stage2=cls.s2))

    def test_not_executed_areas_are_not_zero(self):
        for a in self.r0["areas"].values():
            self.assertEqual((a["status"], a["itemCount"]), ("NOT_EXECUTED", None))
        self.assertEqual(self.r0["overallStatus"], "NOT_EXECUTED")
        self.assertEqual(self.r0["items"], [])

    def test_stage1_request_is_prepared_not_sent(self):
        nxt = self.r0["nextModelRequest"]
        self.assertEqual(nxt["stage"], "stage1")
        self.assertTrue(nxt["request"]["input"].startswith(F.TITLE + "\n[0] 1. 사업개요"))
        self.assertEqual(nxt["request"]["store"], False)
        self.assertEqual([u["n"] for u in nxt["promptUnits"]], [0, 1, 2, 3, 4])
        self.assertIn("호출하지 않았다", nxt["callPolicy"])

    def test_stage1_only_leaves_stage2_pending(self):
        self.assertEqual((self.r1["overallStatus"], self.r1["overallReason"]), ("PARTIAL", "STAGE2_NOT_COMPLETED"))
        self.assertEqual(self.r1["derivedStatuses"]["ELIGIBILITY_TREE"]["status"], "NOT_EXECUTED")
        self.assertEqual(self.r1["nextModelRequest"]["stage"], "stage2")
        self.assertIn("[SYNA-p2-b3]", self.r1["nextModelRequest"]["request"]["input"])
        self.assertEqual(self.r1["stages"]["stage1"]["requestIdentity"], "VERIFIED")

    def test_quotes_are_restored_from_source_blocks(self):
        docs = {b["spanKey"]: b for d in F.parsed_documents() for b in d["blocks"]}
        for k, ev in self.r2["evidence"].items():
            self.assertEqual(ev["quote"], docs[k]["text"])
            self.assertEqual(ev["quoteSha256"], docs[k]["textSha256"])
            self.assertEqual((ev["contentVersion"], ev["parseResultId"]), (1, f"prs-{ev['documentId']}-1"))
        e_item = next(i for i in self.r2["items"] if i["area"] == "ELIGIBILITY")
        self.assertEqual(e_item["text"], "\n".join(F.PDF_PAGES[1][:5]))
        self.assertIn("MODEL_FLAGGED_SCOPE_UNCLEAR", e_item["reviewReasons"])  # review: [1]

    def test_tree_keeps_and_or_not_scope_and_reference_time(self):
        nodes = {n["id"]: n for n in self.r2["eligibilityTree"]["tree"]["nodes"]}
        self.assertEqual([nodes[i]["op"] for i in ("n1", "n3", "n7")], ["AND", "OR", "NOT"])
        self.assertEqual(nodes["n8"]["effectiveAppliesWhen"], "공동수급 시")
        self.assertEqual(nodes["n8"]["applicationScope"], "CONSORTIUM")
        self.assertEqual(nodes["n2"]["applicationScope"], "ALL")
        self.assertEqual(nodes["n4"]["referenceTime"], "공고일 기준 최근 3년")
        self.assertEqual(nodes["n4"]["conditionSource"], "MODEL_PARAPHRASE")
        self.assertEqual(nodes["n4"]["evidenceKeys"], [k for k in self.r2["evidence"] if k.startswith("SYNA-p2-b3@")])
        self.assertFalse(self.r2["eligibilityTree"]["automaticEligibilityDecisionAllowed"])
        self.assertFalse(self.r2["automaticEligibilityDecisionAllowed"])

    def test_context_split_and_points(self):
        s = next(i for i in self.r2["items"] if i["itemKey"] == "S-3")
        self.assertEqual(s["areaSource"], "LOCAL_CONTEXT_RULE_TRIMMED")
        self.assertEqual([self.r2["evidence"][k]["blockId"] for k in s["evidenceKeys"]],
                         ["SYNA-p4-b1", "SYNA-p4-b2", "SYNA-p4-b3"])
        pts = self.r2["evaluationPoints"][0]
        self.assertEqual([c["officialPoints"] for c in pts["candidates"] if c["role"] == "ITEM"], [30, 40, 30])
        self.assertTrue(all(c["result"] == "MATCH" for c in pts["checks"]))

    def test_final_status_and_fingerprint(self):
        self.assertEqual(self.r2["overallStatus"], "COMPLETE")
        self.assertEqual(self.r2["stages"]["stage2"]["requestIdentity"], "VERIFIED")
        self.assertIsNone(self.r2["nextModelRequest"])
        again = run(F.request(stage1=self.s1, stage2=self.s2, request_id="pp-syn-other"))
        self.assertEqual(again["resultContentSha256"], self.r2["resultContentSha256"])
        self.assertEqual(again["inputSha256"], self.r2["inputSha256"])
        self.assertFalse(self.r2["areas"]["TASK"]["completeness"]["noOmissionConfirmed"])


class ModelOutputProblems(unittest.TestCase):
    """Bad model rows are rejected row by row and reported; nothing is guessed."""

    def setUp(self):
        self.sha1 = run(F.request())["nextModelRequest"]["requestSha256"]

    def test_area_not_selected_is_zero_not_missing(self):
        out = run(F.request(stage1=F.responded({"items": [["O", 0, 0], ["E", 1, 1]], "review": []}, self.sha1)))
        self.assertEqual((out["areas"]["DELIVERABLE"]["status"], out["areas"]["DELIVERABLE"]["itemCount"]),
                         ("NOT_FOUND_IN_PROCESSED_INPUT", 0))
        self.assertEqual(out["areas"]["DELIVERABLE"]["completeness"]["noOmissionConfirmed"], False)

    def test_out_of_range_and_cross_document_rows(self):
        stage1 = {"items": [["O", 0, 0], ["E", 1, 99], ["T", 3, 4], ["Q", 0, 0], "bad"], "review": []}
        out = run(F.request(stage1=F.responded(stage1, self.sha1)))
        self.assertEqual([e["error"] for e in out["rejectedSelections"]],
                         ["INVALID_RANGE", "CROSS_DOCUMENT_RANGE", "UNKNOWN_AREA", "INVALID_ROW"])
        self.assertEqual((out["areas"]["ELIGIBILITY"]["status"], out["areas"]["ELIGIBILITY"]["itemCount"]),
                         ("FAILED", None))
        self.assertEqual(len(out["items"]), 1)

    def test_invalid_json_and_incomplete_response(self):
        bad = run(F.request(stage1=F.responded("not json", self.sha1)))
        self.assertEqual((bad["stages"]["stage1"]["status"], bad["stages"]["stage1"]["reason"]), ("FAILED", "INVALID_JSON"))
        self.assertEqual(bad["areas"]["TASK"]["status"], "FAILED")
        cut = run(F.request(stage1=F.responded(F.STAGE1, self.sha1, status="incomplete")))
        self.assertEqual(cut["stages"]["stage1"]["reason"], "INCOMPLETE_RESPONSE")
        self.assertEqual(cut["overallStatus"], "FAILED")

    def test_stage2_numbers_and_sources_not_in_input(self):
        r1 = run(F.request(stage1=F.responded(F.STAGE1, self.sha1)))
        sha2 = r1["nextModelRequest"]["requestSha256"]
        s2 = F.clone(F.STAGE2)
        s2["nodes"][4]["condition"] = "정보보호 인증 5년 이상 보유"       # 5 is not in the cited source
        s2["nodes"][3]["referenceTime"] = "2026. 1. 1. 기준"             # date not in the source
        out = run(F.request(stage1=F.responded(F.STAGE1, self.sha1), stage2=F.responded(s2, sha2)))
        nodes = {n["id"]: n for n in out["eligibilityTree"]["tree"]["nodes"]}
        self.assertIn("NUMBER_NOT_IN_SOURCE:['5']", nodes["n5"]["issues"])
        self.assertTrue(nodes["n5"]["reviewRequired"])
        self.assertIsNone(nodes["n4"]["referenceTime"])
        self.assertEqual(nodes["n4"]["rejectedReferenceTime"], "2026. 1. 1. 기준")
        s2["nodes"][1]["sourceBlockIds"] = ["SYNA-p3-b2"]  # a block that was not in the stage-2 input
        out = run(F.request(stage1=F.responded(F.STAGE1, self.sha1), stage2=F.responded(s2, sha2)))
        self.assertEqual(out["eligibilityTree"]["status"], "INVALID")
        self.assertIsNone(out["eligibilityTree"]["tree"])
        self.assertTrue(any(e.startswith("SOURCE_NOT_SENT:n2") for e in out["eligibilityTree"]["validationErrors"]))


class Rejections(unittest.TestCase):
    """Request data that does not match the manifest is refused as a whole (422)."""

    def setUp(self):
        self.r0 = run(F.request())
        self.sha1 = self.r0["nextModelRequest"]["requestSha256"]
        self.raw = F.request(stage1=F.responded(F.STAGE1, self.sha1))

    def test_block_text_hash_mismatch(self):
        self.raw["blocks"][5]["text"] += " (수정)"
        rejected(self, self.raw, "BLOCK_TEXT_HASH_MISMATCH")

    def test_blocks_hash_mismatch_when_text_and_hash_both_changed(self):
        b = self.raw["blocks"][5]
        b["text"] += " (수정)"
        b["textSha256"] = sha256_text(b["text"])
        b.pop("spanKey")
        rejected(self, self.raw, "BLOCKS_HASH_MISMATCH")

    def test_full_scope_with_missing_block(self):
        del self.raw["blocks"][7]
        rejected(self, self.raw, "SOURCE_INCOMPLETE")

    def test_other_content_version_mixed_in(self):
        self.raw["blocks"][3]["contentVersion"] = 2
        rejected(self, self.raw, "SOURCE_VERSION_MISMATCH")

    def test_block_of_unknown_document(self):
        self.raw["blocks"][3]["documentId"] = "OTHER"
        rejected(self, self.raw, "BLOCK_DOCUMENT_NOT_IN_MANIFEST")

    def test_duplicate_block_id(self):
        self.raw["blocks"].insert(1, dict(self.raw["blocks"][0]))
        rejected(self, self.raw, "DUPLICATE_BLOCK_ID")

    def test_span_key_of_other_parse_result(self):
        self.raw["blocks"][2]["spanKey"] = self.raw["blocks"][2]["blockId"] + "@000000000000"
        rejected(self, self.raw, "SPAN_KEY_MISMATCH")

    def test_manifest_hash(self):
        self.raw["sourceManifest"]["inputManifestSha256"] = "0" * 64
        rejected(self, self.raw, "MANIFEST_HASH_MISMATCH")

    def test_response_for_another_request(self):
        self.raw["stages"]["stage1"]["requestSha256"] = "a" * 64
        err = rejected(self, self.raw, "MODEL_REQUEST_MISMATCH")
        self.assertEqual(err.details["expectedRequestSha256"], self.sha1)

    def test_unsupported_profile_and_prompt_version(self):
        raw = F.clone(self.raw)
        raw["extraction"]["profile"] = "legacy-080"
        rejected(self, raw, "PROMPT_PROFILE_UNSUPPORTED")
        raw = F.clone(self.raw)
        raw["extraction"]["stage1PromptVersion"] = "v3-s1-000000000000"
        rejected(self, raw, "EXTRACTION_VERSION_UNSUPPORTED")
        raw = F.clone(self.raw)
        raw["postprocessSchemaMajor"] = 4
        rejected(self, raw, "POSTPROCESS_SCHEMA_UNSUPPORTED")
        raw = F.clone(self.raw)
        raw["requestedAreas"] = ["E"]
        rejected(self, raw, "AREA_SUBSET_UNSUPPORTED")

    def test_stage_inputs(self):
        raw = F.request(stage2=F.responded(F.STAGE2, "b" * 64))
        rejected(self, raw, "STAGE_ORDER_INVALID")
        raw = F.clone(self.raw)
        raw["stages"]["stage1"] = {"status": "FAILED", "reason": "BUDGET_BLOCKED"}
        rejected(self, raw, "STAGE_INPUT_INVALID")

    def test_prompt_units_must_match_rebuilt_units(self):
        units = F.clone(self.r0["nextModelRequest"]["promptUnits"])
        units[1]["blockIds"] = units[1]["blockIds"][:-1]
        self.raw["promptUnits"] = units
        rejected(self, self.raw, "PROMPT_UNITS_MISMATCH")

    def test_schema_error_does_not_echo_input(self):
        from pydantic import ValidationError
        raw = F.clone(self.raw)
        raw["unexpected"] = "비공개 원문"
        with self.assertRaises(ValidationError):
            PostprocessRequest.model_validate(raw)


class ReferencedOnly(unittest.TestCase):
    def setUp(self):
        r0 = run(F.request())
        self.units = r0["nextModelRequest"]["promptUnits"]
        self.sha1 = r0["nextModelRequest"]["requestSha256"]
        self.sha2 = run(F.request(stage1=F.responded(F.STAGE1, self.sha1)))["nextModelRequest"]["requestSha256"]

    def raw(self, keep_units, stage1=None):
        raw = F.request(scope="REFERENCED_ONLY", stage1=F.responded(stage1 or F.STAGE1, self.sha1),
                        stage2=F.responded(F.STAGE2, self.sha2))
        want = {b for u in self.units if u["n"] in keep_units for b in u["blockIds"]}
        raw["blocks"] = [b for b in raw["blocks"] if b["blockId"] in want]
        raw["promptUnits"] = F.clone(self.units)
        return raw

    def test_referenced_blocks_only(self):
        full = run(F.request(stage1=F.responded(F.STAGE1, self.sha1), stage2=F.responded(F.STAGE2, self.sha2)))
        out = run(self.raw({0, 1, 2, 3, 4}))
        self.assertEqual(out["stages"]["stage1"]["requestIdentity"], "NOT_VERIFIABLE_WITHOUT_FULL_SOURCE")
        self.assertEqual(out["stages"]["stage2"]["requestIdentity"], "VERIFIED")
        self.assertEqual(out["eligibilityTree"]["tree"], full["eligibilityTree"]["tree"])
        self.assertEqual(out["summary"], full["summary"])
        self.assertEqual(out["sectionCoverage"], {"status": "NOT_EXECUTED_REQUIRES_FULL_SOURCE"})
        self.assertIsNone(out["eligibilityTree"]["submissionLinks"])
        self.assertIn("SUBMISSION_LINK", out["eligibilityTree"]["issueCheck"]["checksNotRun"])
        for a in out["areas"].values():
            self.assertEqual(a["completeness"]["localSectionCheck"], "NOT_EXECUTED_REQUIRES_FULL_SOURCE")
            self.assertTrue(a["reviewRequired"])
        # model items, no local area correction
        self.assertTrue(all(i["areaSource"] == "MODEL" for i in out["items"]))

    def test_missing_referenced_block_is_refused(self):
        raw = self.raw({0, 1, 2, 3, 4})
        raw["blocks"] = [b for b in raw["blocks"] if b["blockId"] != "SYNA-p2-b4"]
        err = rejected(self, raw, "REFERENCED_BLOCKS_MISSING")
        self.assertEqual(err.details["ids"], ["SYNA-p2-b4"])
        self.assertNotIn("text", json.dumps(err.details))

    def test_unreferenced_unit_may_be_absent(self):
        stage1 = {"items": [["O", 0, 0], ["E", 1, 1]], "review": []}
        raw = self.raw({0, 1}, stage1)
        raw["stages"]["stage2"] = {"status": "NOT_EXECUTED", "reason": "NOT_CALLED_YET"}
        out = run(raw)
        self.assertEqual(out["nextModelRequest"]["requestSha256"], self.sha2)
        self.assertEqual(out["areas"]["TASK"]["status"], "NOT_FOUND_IN_PROCESSED_INPUT")

    def test_prompt_units_required_and_keyed_to_manifest(self):
        raw = self.raw({0, 1, 2, 3, 4})
        raw.pop("promptUnits")
        rejected(self, raw, "PROMPT_UNITS_REQUIRED")
        raw = self.raw({0, 1, 2, 3, 4})
        raw["promptUnits"][2]["unitKey"] = "seg-v2:000000000000:2"
        rejected(self, raw, "PROMPT_UNITS_MISMATCH")
        raw = self.raw({0, 1})
        raw["blocks"].append(F.request()["blocks"][-1])
        raw["promptUnits"][4]["blockIds"] = raw["promptUnits"][4]["blockIds"][:-1]
        rejected(self, raw, "BLOCK_NOT_IN_PROMPT_UNITS")


class DocumentStates(unittest.TestCase):
    def test_partial_document_never_complete(self):
        docs = F.parsed_documents()
        docs[1]["documentStatus"] = "PARTIAL"
        sha1 = run(F.request(docs=docs))["nextModelRequest"]["requestSha256"]
        sha2 = run(F.request(docs=docs, stage1=F.responded(F.STAGE1, sha1)))["nextModelRequest"]["requestSha256"]
        out = run(F.request(docs=docs, stage1=F.responded(F.STAGE1, sha1), stage2=F.responded(F.STAGE2, sha2)))
        self.assertEqual((out["overallStatus"], out["overallReason"]), ("PARTIAL", "SOME_DOCUMENTS_PARTIALLY_PARSED"))

    def test_no_text_document_with_stage1_response_is_refused(self):
        docs = F.parsed_documents()[:1]
        docs[0]["documentStatus"], docs[0]["blocks"] = "NO_TEXT", []
        raw = F.request(docs=docs, stage1=F.responded(F.STAGE1, "c" * 64))
        raw["sourceManifest"]["documents"][0].update(blocksSha256=None, blockCount=0)
        rejected(self, raw, "NO_USABLE_SOURCE")


@unittest.skipUnless(j_replay.available("v3") and j_replay.available("v2"), "J stored responses not on this machine")
class JStoredReplay(unittest.TestCase):
    """Stored public J responses: the API must give what notice_ai.pipeline replay gives."""

    def check(self, profile):
        raw = j_replay.build_request(profile)
        out = run(raw)
        tmp, run_dir, ref = j_replay.reference_run(profile)
        try:
            cmp = j_replay.compare(out, run_dir, ref)
        finally:
            tmp.cleanup()
        diffs = {k: v for k, v in cmp.items() if k != "excluded" and v != "MATCH"}
        self.assertEqual(diffs, {})
        return raw, out

    def test_v3_matches_pipeline_replay(self):
        raw, out = self.check("v3")
        self.assertEqual(out["stages"]["stage1"]["requestIdentity"], "VERIFIED")
        ro = run(j_replay.referenced_only(raw, out))
        self.assertEqual(ro["eligibilityTree"]["tree"], out["eligibilityTree"]["tree"])
        self.assertEqual(ro["evaluationPoints"], out["evaluationPoints"])

    def test_v2_matches_pipeline_replay(self):
        self.check("v2")


if __name__ == "__main__":
    unittest.main()
