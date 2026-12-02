import copy
import unittest
import uuid
from unittest.mock import patch

from notice_ai.evidence_api.postprocess import postprocess
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from notice_ai.evidence_api.contract_v1 import validate_outcomes, validate_final
from notice_ai.evidence_api.fingerprint import jcs_sha256
from notice_ai.evidence_api.errors import ApiError
from . import fixtures as F


def run(raw):
    return postprocess(PostprocessRequest.model_validate(raw), raw)


def request():
    raw = F.request(profile="v4")
    raw["postprocessSchemaMajor"] = 1
    raw["requestedInputs"] = [
        {"inputKey": "PARSE:" + d["parseResultId"], "inputKind": "DOCUMENT", "documentId": d["documentId"],
         "contentVersion": d["contentVersion"], "parseResultId": d["parseResultId"],
         "contentFingerprint": d["fileSha256"], "requiredAreas": raw["requestedAreas"],
         "scopeVersion": "ALL_PARSED_BLOCKS/v1"} for d in raw["sourceManifest"]["documents"]]
    return raw


def through_stage1(raw=None):
    raw = raw or request()
    prep = run(raw)
    raw["stages"]["stage1"] = F.responded(F.STAGE1, prep["nextModelRequest"]["requestSha256"])
    return raw, run(raw)


def final(payload=None, raw=None):
    raw, mid = through_stage1(raw)
    raw["stages"]["stage2"] = F.responded(payload or F.STAGE2, mid["nextModelRequest"]["requestSha256"])
    return raw, run(raw)


class ContractV1Test(unittest.TestCase):
    def test_metadata_uses_requested_keys_after_local_replacement(self):
        from notice_ai import context
        original_classify = context.classify

        def replace_first(*args, **kwargs):
            items, corrections = original_classify(*args, **kwargs)
            item = items[0]
            item["derivedFrom"] = item["itemKey"]
            item["itemKey"] = "O-from-" + item["itemKey"]
            item["areaSource"] = "LOCAL_CONTEXT_RULE"
            return items, corrections

        payload = copy.deepcopy(F.STAGE2)
        payload["itemMetadata"] = [{"itemKey": "O-0", "requiredness": "MANDATORY",
            "sourceBlockIds": ["SYNA-p1-b2"], "sourceQuote": F.PDF_PAGES[0][1]}]
        with patch.object(context, "classify", side_effect=replace_first):
            raw, out = final(payload)
            derived = next(i for i in out["items"] if i["itemKey"] == "O-from-O-0")
            # An original item's requirement must not automatically transfer to a derived scope.
            self.assertEqual(derived["requiredness"], "UNKNOWN")
            self.assertTrue(derived["reviewRequired"])
            for unrequested in ("invented-item", "O-from-O-0"):
                payload["itemMetadata"][0]["itemKey"] = unrequested
                raw["stages"]["stage2"] = F.responded(payload, raw["stages"]["stage2"]["requestSha256"])
                with self.subTest(key=unrequested), self.assertRaises(ApiError) as error:
                    run(raw)
                self.assertEqual(error.exception.code, "UNREQUESTED_ITEM_METADATA")

    def test_preparing_has_no_result_id(self):
        out = run(request())
        self.assertEqual(out["responsePhase"], "PREPARING")
        self.assertNotIn("resultId", out)
        self.assertTrue(all(o["outcomeStatus"] == "NOT_PROCESSED" for o in out["inputOutcomes"]))

    def test_final_stable_identity_and_seal(self):
        raw, a = final()
        raw["requestId"] = "retry-transport-only"
        b = run(raw)
        uuid.UUID(a["resultId"])
        self.assertEqual(a["resultId"], b["resultId"])
        self.assertEqual(a["resultContentSha256"], b["resultContentSha256"])
        self.assertEqual(a["resultContentSha256"], jcs_sha256({k: v for k, v in a.items()
                         if k not in ("timing", "requestId", "resultContentSha256")}))
        raw["structuringAttemptId"] = "new-attempt"
        self.assertNotEqual(a["resultId"], run(raw)["resultId"])

    def test_duplicate_ri_rejected(self):
        raw = request()
        raw["requestedInputs"].append(copy.deepcopy(raw["requestedInputs"][0]))
        with self.assertRaises(ApiError):
            run(raw)

    def test_wrong_source_identity_rejected(self):
        for field, value in (("parseResultId", "wrong"), ("contentVersion", 2), ("contentFingerprint", "0"*64)):
            raw = request()
            raw["requestedInputs"][0][field] = value
            with self.subTest(field=field), self.assertRaises(ApiError):
                run(raw)

    def test_unrequested_document_rejected(self):
        raw = request()
        raw["requestedInputs"].pop()
        with self.assertRaises(ApiError):
            run(raw)

    def test_unsupported_input_cannot_prove_complete(self):
        raw = request()
        raw["requestedInputs"].append({"inputKey": "BODY", "inputKind": "BODY", "contentFingerprint": "0"*64,
                                       "requiredAreas": ["T"], "scopeVersion": "ALL_PARSED_BLOCKS/v1"})
        _, out = final(raw=raw)
        self.assertFalse(out["inputOutcomes"][-1]["outcomeComplete"])
        self.assertEqual(out["areas"]["TASK"]["inputReadiness"]["status"], "NOT_READY")

    def test_optional_unprocessed_input_does_not_block_required_ones(self):
        raw = request()
        for i in raw["requestedInputs"]:
            i["requiredAreas"] = ["T"]
        raw["requestedInputs"].append({"inputKey": "BODY", "inputKind": "BODY", "contentFingerprint": "0"*64,
                                       "requiredAreas": [], "scopeVersion": "ALL_PARSED_BLOCKS/v1"})
        _, out = final(raw=raw)
        self.assertFalse(out["inputOutcomes"][-1]["outcomeComplete"])
        self.assertEqual(out["areas"]["TASK"]["inputReadiness"]["status"], "READY")

    def test_partial_source_not_complete(self):
        raw = request()
        raw["sourceManifest"]["documents"][0]["documentStatus"] = "PARTIAL"
        _, out = final(raw=raw)
        self.assertFalse(out["inputOutcomes"][0]["outcomeComplete"])

    def test_terminal_failure_has_id_and_no_next_call(self):
        for reason in ("BUDGET_BLOCKED", "CANCELLED"):
            raw = request()
            raw["stages"]["stage1"]["reason"] = reason
            out = run(raw)
            self.assertEqual(out["responsePhase"], "FINAL")
            self.assertIn("resultId", out)
            self.assertIsNone(out["nextModelRequest"])
            self.assertTrue(all(not o["outcomeComplete"] for o in out["inputOutcomes"]))

    def test_final_consumer_validates_identity_conflict_and_missing_id(self):
        _, out = final()
        keys = [i["inputKey"] for i in out["inputOutcomes"]]
        self.assertFalse(validate_final(out, keys)["duplicate"])
        self.assertTrue(validate_final(out, keys, out["resultContentSha256"])["duplicate"])
        with self.assertRaisesRegex(ValueError, "RESULT_ID_CONFLICT"):
            validate_final(out, keys, "0"*64)
        broken = copy.deepcopy(out)
        del broken["resultId"]
        with self.assertRaisesRegex(ValueError, "FINAL_RESULT_ID"):
            validate_final(broken, keys)
        broken = copy.deepcopy(out)
        broken["overallStatus"] = "FAKE"
        with self.assertRaisesRegex(ValueError, "FINGERPRINT"):
            validate_final(broken, keys)

    def test_submission_requiredness_missing_and_conditional(self):
        raw, mid = through_stage1()
        group = mid["submissionDocuments"]["lists"][0]
        item = group["items"][0]
        payload = copy.deepcopy(F.STAGE2)
        payload["submissionMetadata"] = [{"itemId": f"{group['headingBlockId']}#{item['no']}",
            "requiredness": "OPTIONAL", "requiredCondition": None, "sourceQuote": item["text"]}]
        raw["stages"]["stage2"] = F.responded(payload, mid["nextModelRequest"]["requestSha256"])
        out = run(raw)
        self.assertEqual(out["submissionDocuments"]["lists"][0]["items"][0]["requiredness"], "OPTIONAL")
        self.assertEqual(out["submissionDocuments"]["lists"][0]["items"][1]["requiredness"], "UNKNOWN")

    def test_missing_requiredness_unknown(self):
        _, out = final()
        self.assertTrue(all(i["requiredness"] == "UNKNOWN" and i["reviewRequired"] for i in out["items"]))

    def test_requiredness_requires_exact_source(self):
        raw, mid = through_stage1()
        item = mid["items"][0]
        ev = mid["evidence"][item["evidenceKeys"][0]]
        payload = copy.deepcopy(F.STAGE2)
        payload["itemMetadata"] = [{"itemKey": item["itemKey"], "requiredness": "CONDITIONAL",
                                    "requiredCondition": " ", "sourceBlockIds": [ev["blockId"]],
                                    "sourceQuote": ev["quote"]}]
        raw["stages"]["stage2"] = F.responded(payload, mid["nextModelRequest"]["requestSha256"])
        self.assertEqual(run(raw)["items"][0]["requiredness"], "UNKNOWN")
        payload["itemMetadata"][0].update(requiredness="OPTIONAL", requiredCondition=None)
        raw["stages"]["stage2"] = F.responded(payload, mid["nextModelRequest"]["requestSha256"])
        self.assertEqual(run(raw)["items"][0]["requiredness"], "OPTIONAL")

    def test_comparison_preserves_rule_and_time(self):
        p = copy.deepcopy(F.STAGE2)
        quote = F.PDF_PAGES[1][2]
        p["nodes"][3].update(comparison={"subject": "PERFORMANCE", "operator": "GTE", "unit": "COUNT",
            "referenceTime": "공고일 기준 최근 3년", "target": "유사 사업 실적", "sourceQuote": quote}, requiredValue=1)
        _, out = final(p)
        n = next(n for n in out["eligibilityTree"]["tree"]["nodes"] if n["id"] == "n4")
        self.assertEqual(n["comparison"]["subject"], "PERFORMANCE")
        self.assertEqual(n["requiredValue"], 1)
        self.assertEqual(n["modelRuleType"], "PARTICIPATION_ELIGIBILITY")
        self.assertEqual(n["referenceTime"], n["comparison"]["referenceTime"])

    def test_bad_comparison_value_downgraded(self):
        p = copy.deepcopy(F.STAGE2)
        p["nodes"][3].update(comparison={"subject": "PERFORMANCE", "operator": "GTE", "unit": "COUNT",
            "referenceTime": "공고일 기준 최근 3년", "target": "유사 사업 실적", "sourceQuote": F.PDF_PAGES[1][2]}, requiredValue=100)
        _, out = final(p)
        n = next(n for n in out["eligibilityTree"]["tree"]["nodes"] if n["id"] == "n4")
        self.assertIsNone(n["comparison"])
        self.assertTrue(n["reviewRequired"])

    def test_missing_and_unknown_outcome_keys(self):
        out = validate_outcomes(["a", "b"], [])
        self.assertTrue(all(o["outcomeStatus"] == "NOT_PROCESSED" for o in out))
        for rows in ([{"inputKey": "x"}], [out[0], out[0]]):
            with self.assertRaises(ValueError):
                validate_outcomes(["a", "b"], rows)

    def test_v0_compatibility(self):
        out = run(F.request())
        self.assertEqual(out["postprocessSchemaVersion"], "postprocess-local-0.1")
        self.assertNotIn("inputOutcomes", out)


if __name__ == "__main__":
    unittest.main()
