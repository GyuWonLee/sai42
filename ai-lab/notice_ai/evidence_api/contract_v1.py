"""postprocess/v1: deterministic identity, explicit RI coverage and source-bound AI draft metadata.

No DB writes, decisions, model calls or retry state. The BE must validate the original RI set again.
"""
import json
import math
import re
import uuid

from .errors import reject
from .fingerprint import jcs_sha256, seal
from . import local_comparison
from ..cache import response_text
from ..status import AREA_NAMES

SCHEMA = "postprocess/v1"
NAMESPACE = uuid.UUID("07ca556b-f9da-53d3-b481-02456159be91")
SUBJECTS = {"PERFORMANCE", "CERTIFICATION", "INDUSTRY_LICENSE", "REGION", "SANCTION", "OTHER"}
OPS = {"GTE", "LTE", "EQ", "IN", "EXISTS", "NOT_EXISTS", "BETWEEN", "GT", "LT"}
UNITS = {None, "KRW", "COUNT", "YEAR", "PERSON"}


def validate_inputs(req):
    if not req.requestedInputs or not req.noticeVersionId or not req.structuringAttemptId:
        raise reject("INPUT_CONTRACT_REQUIRED", "major 1은 공고 버전·처리 시도·RI 입력 목록이 필요합니다.", "VALIDATION")
    docs = {d.documentId: d for d in req.sourceManifest.documents}
    keys, mapped = set(), set()
    for i in req.requestedInputs:
        if i.inputKey in keys or len(set(i.requiredAreas)) != len(i.requiredAreas):
            raise reject("DUPLICATE_INPUT_KEY_OR_AREA", "RI 키·필수 영역이 중복됩니다.", "VALIDATION")
        keys.add(i.inputKey)
        if i.inputKind != "DOCUMENT":
            if any(v is not None for v in (i.documentId, i.contentVersion, i.parseResultId)):
                raise reject("INPUT_SOURCE_MISMATCH", "문서 외 RI에 문서 식별값을 보내지 않습니다.", "SOURCE")
            continue
        d = docs.get(i.documentId)
        if (d is None or i.documentId in mapped or i.contentVersion != d.contentVersion
                or i.parseResultId != d.parseResultId or i.contentFingerprint != (d.fileSha256 or d.blocksSha256)):
            raise reject("INPUT_SOURCE_MISMATCH", "RI와 문서 manifest의 버전·P·원본 지문이 다릅니다.", "SOURCE")
        mapped.add(i.documentId)
    if mapped != set(docs):
        raise reject("UNREQUESTED_SOURCE", "요청 RI에 없는 문서가 manifest에 있습니다.", "SOURCE")


def _review(obj, reason):
    obj["reviewRequired"] = True
    reasons = obj.setdefault("reviewReasons", [])
    if reason not in reasons:
        reasons.append(reason)


def _metadata(req):
    s = req.stages.stage2
    if s.status != "RESPONDED" or s.response.get("status") != "completed":
        return {}
    try:
        obj = json.loads(response_text(s.response))
        if req.extraction.profile in ("v4.2", "v4.3", "v4.4", "v4.5", "v4.6", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7") and isinstance(obj, dict):
            from .. import secure_boundary as security
            view=security.view_for([{"blockId":b.blockId,"text":b.text} for b in req.blocks])
            for row in obj.get("itemMetadata", []) if isinstance(obj.get("itemMetadata"),list) else []:
                if not isinstance(row,dict):continue
                quote=row.get("sourceQuote")
                restored=[]
                for bid in row.get("sourceBlockIds",[]) if isinstance(row.get("sourceBlockIds"),list) else []:
                    try:restored.append(security.unique_restore(view,bid,quote,'internal_evidence')["quote"])
                    except security.SecurityError:pass
                # Exactly one verified source, otherwise the existing anchoring downgrades to UNKNOWN.
                row["sourceQuote"]=restored[0] if len(restored)==1 else None
            for node in obj.get('nodes',[]) if isinstance(obj.get('nodes'),list) else []:
                if not isinstance(node,dict) or not isinstance(node.get('comparison'),dict):continue
                c=node['comparison']; restored=[]
                for bid in node.get('sourceBlockIds',[]) if isinstance(node.get('sourceBlockIds'),list) else []:
                    try:restored.append(security.unique_restore(view,bid,c.get('sourceQuote'),'internal_evidence')['quote'])
                    except security.SecurityError:pass
                c['sourceQuote']=restored[0] if len(restored)==1 else None
        return obj if isinstance(obj, dict) else {}
    except (ValueError, TypeError):
        return {}


def _source(body, keys):
    return {body["evidence"][k]["blockId"]: body["evidence"][k]["quote"]
            for k in keys if k in body["evidence"]}


def _anchored(row, sources):
    ids, quote = row.get("sourceBlockIds"), row.get("sourceQuote")
    return (isinstance(ids, list) and bool(ids) and all(isinstance(i, str) and i in sources for i in ids)
            and isinstance(quote, str) and bool(quote.strip()) and any(quote in sources[i] for i in ids))


def _number(v):
    return (type(v) is int and abs(v) <= 2**53 - 1
            or type(v) is float and math.isfinite(v) and abs(v) <= 2**53 - 1)


def _value_ok(op, v):
    scalar = lambda x: (isinstance(x, str) and bool(x.strip())) or _number(x)
    if op in ("EXISTS", "NOT_EXISTS"):
        return v is None
    if op in ("GT", "LT", "GTE", "LTE"):
        return _number(v)
    if op == "EQ":
        return scalar(v)
    if op == "IN":
        return (isinstance(v, list) and bool(v) and all(scalar(x) for x in v)
                and (all(isinstance(x, str) for x in v) or all(_number(x) for x in v)))
    if op == "BETWEEN":
        return (isinstance(v, dict) and set(v) == {"from", "to"} and all(_number(x) for x in v.values())
                and v["from"] <= v["to"])
    return False


def _quote_missing_is_absent(req):
    from ..prompts import PROFILES
    return PROFILES.get(req.extraction.profile, {}).get("comparisonQuoteVersion") == "comparison-quote-1"


def _comparison(raw, node, body):
    c, value = raw.get("comparison"), raw.get("requiredValue")
    if not isinstance(c, dict):
        return None, None, "COMPARISON_MISSING"
    if (set(c) - {"subject", "operator", "unit", "referenceTime", "target", "sourceQuote"}
            or not isinstance(c.get("subject"), str) or c["subject"] not in SUBJECTS
            or not isinstance(c.get("operator"), str) or c["operator"] not in OPS
            or not (c.get("unit") is None or isinstance(c.get("unit"), str)) or c.get("unit") not in UNITS
            or not _value_ok(c["operator"], value)):
        return None, None, "COMPARISON_INVALID"
    sources = _source(body, node["evidenceKeys"])
    quote, target, ref = c.get("sourceQuote"), c.get("target"), c.get("referenceTime")
    if (not isinstance(quote, str) or not quote.strip() or not any(quote in s for s in sources.values())
            or not isinstance(target, str) or not target.strip() or target not in quote
            or ref is not None and (not isinstance(ref, str) or not ref.strip() or ref not in quote)):
        return None, None, "COMPARISON_SOURCE_UNVERIFIED"
    # One canonical reference time, preserving the complete source phrase without conversion.
    if ref != node.get("referenceTime"):
        return None, None, "COMPARISON_REFERENCE_TIME_CONFLICT"
    markers = {"GTE": ("이상",), "LTE": ("이하", "이내"), "GT": ("초과",), "LT": ("미만",),
               "EXISTS": ("보유", "등록", "갖추", "인증"), "NOT_EXISTS": ("없", "미보유", "미등록", "아니")}
    if c["operator"] in markers and not any(m in quote for m in markers[c["operator"]]):
        return None, None, "COMPARISON_OPERATOR_UNVERIFIED"
    if c.get("unit") == "KRW" and ("원" not in quote or re.search(r"\d\s*(?:억|만|천)", quote)):
        return None, None, "COMPARISON_CURRENCY_SCALE_UNSUPPORTED"
    vals = list(value.values()) if isinstance(value, dict) else value if isinstance(value, list) else [value]
    normalized = quote.replace(",", "")
    for v in vals:
        if v is None:
            continue
        if isinstance(v, str) and v not in quote:
            return None, None, "COMPARISON_VALUE_NOT_IN_SOURCE"
        numeric_text = str(int(v)) if _number(v) and int(v) == v else str(v)
        if _number(v) and numeric_text not in re.findall(r"\d+(?:\.\d+)?", normalized):
            return None, None, "COMPARISON_VALUE_NOT_IN_SOURCE"
    reason = ("COMPARISON_OTHER" if c["subject"] == "OTHER" else
              "STRUCTURED_SOURCE_ONLY" if c["subject"] in ("INDUSTRY_LICENSE", "REGION") else None)
    # Source anchoring is not proof of semantic interpretation or eligibility.
    return c, value, reason


def enrich(req, body, *, requested_item_keys):
    if req.postprocessSchemaMajor in (2, 3):
        from .evidence_eligibility import apply
        apply(req, body)
    from .evaluation_stage import enrich as enrich_evaluation_stage
    enrich_evaluation_stage(body)
    if req.extraction.profile in ("v4.1", "v4.2", "v4.3", "v4.4", "v4.5", "v4.6", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7"):
        body["versions"]["evaluationEvidenceVersion"] = "evaluation-evidence-labels-1"
    if req.postprocessSchemaMajor == 3 and req.extraction.profile in local_comparison.PROFILES:
        body["versions"]["localComparisonVersion"] = local_comparison.VERSION
    body["postprocessSchemaVersion"] = SCHEMA
    next_stage = body.get("nextModelRequest")
    pending_input = getattr(req.stages, next_stage["stage"]) if next_stage else None
    waiting = bool(pending_input and pending_input.status == "NOT_EXECUTED"
                   and pending_input.reason == "NOT_CALLED_YET")
    body["responsePhase"] = "PREPARING" if waiting else "FINAL"
    # Cancellation/budget/call failure are terminal for this attempt, never an instruction to call.
    if not waiting:
        body["nextModelRequest"] = None
    metadata = _metadata(req) if body["stages"]["stage2"]["status"] == "COMPLETED" else {}
    rows = metadata.get("itemMetadata", [])
    # Stage2 sees the restored selection, before local context splitting or
    # deduplication. Validate against that exact request, not the final items.
    allowed = set(requested_item_keys)
    rowmap, invalid = {}, set()
    if not isinstance(rows, list):
        rows = []
    for row in rows:
        if not isinstance(row, dict) or not isinstance(row.get("itemKey"), str):
            continue
        key = row["itemKey"]
        if key not in allowed:
            raise reject("UNREQUESTED_ITEM_METADATA", "필수성 메타데이터가 선택 항목 밖을 참조합니다.", "STAGE2")
        if key in rowmap:
            invalid.add(key)
        rowmap[key] = row
    for item in body["items"]:
        row = rowmap.get(item["itemKey"], {})
        value, condition = row.get("requiredness", "UNKNOWN"), row.get("requiredCondition")
        if (value not in ("MANDATORY", "OPTIONAL", "CONDITIONAL", "UNKNOWN")
                or item["itemKey"] in invalid or not _anchored(row, _source(body, item["evidenceKeys"]))
                or value == "CONDITIONAL" and (not isinstance(condition, str) or not condition.strip()
                                                or condition not in row.get("sourceQuote", ""))):
            value, condition = "UNKNOWN", None
        item["requiredness"] = value
        item["requiredCondition"] = condition if value == "CONDITIONAL" else None
        if value == "UNKNOWN":
            _review(item, "REQUIREDNESS_UNKNOWN")
    submission_rows = metadata.get("submissionMetadata", [])
    submission_rows = submission_rows if isinstance(submission_rows, list) else []
    submap, duplicates = {}, set()
    for row in submission_rows:
        if isinstance(row, dict) and isinstance(row.get("itemId"), str):
            if row["itemId"] in submap:
                duplicates.add(row["itemId"])
            submap[row["itemId"]] = row
    seen = set()
    for group in body.get("submissionDocuments", {}).get("lists", []) or []:
        for item in group["items"]:
            key = f"{group['headingBlockId']}#{item['no']}"
            seen.add(key)
            row = submap.get(key, {})
            value, condition, quote = row.get("requiredness", "UNKNOWN"), row.get("requiredCondition"), row.get("sourceQuote")
            if (key in duplicates or value not in ("MANDATORY", "OPTIONAL", "CONDITIONAL", "UNKNOWN")
                    or not isinstance(quote, str) or not quote.strip() or quote not in item["text"]
                    or value == "CONDITIONAL" and (not isinstance(condition, str) or not condition.strip() or condition not in quote)):
                value, condition = "UNKNOWN", None
            item["requiredness"] = value
            item["requiredCondition"] = condition if value == "CONDITIONAL" else None
            if value == "UNKNOWN":
                _review(item, "REQUIREDNESS_UNKNOWN")
    if set(submap) - seen:
        raise reject("UNREQUESTED_SUBMISSION_METADATA", "제출서류 메타데이터가 원문 목록 밖을 참조합니다.", "STAGE2")
    raw_nodes = metadata.get("nodes", [])
    rawmap, duplicate = {}, set()
    for n in raw_nodes if isinstance(raw_nodes, list) else []:
        if isinstance(n, dict) and isinstance(n.get("id"), str):
            if n["id"] in rawmap:
                duplicate.add(n["id"])
            rawmap[n["id"]] = n
    tree = (body.get("eligibilityTree") or {}).get("tree")
    for node in (tree or {}).get("nodes", []):
        if node["kind"] != "CONDITION":
            continue
        if req.postprocessSchemaMajor == 3:
            from .contract_v3 import comparison
            c, value, reason = comparison(rawmap.get(node["id"], {}), node, body,
                                          joint_failure_to_other=req.extraction.profile in ('v5.1', 'v5.2', 'v5.3', 'v5.4', 'v5.5', 'v5.6', 'v5.7'),
                                          require_reference_basis=req.extraction.profile in ('v5.6', 'v5.7'))
            raw_c = rawmap.get(node["id"], {}).get("comparison")
            if (reason == "COMPARISON_V3_INVALID" and _quote_missing_is_absent(req)
                    and isinstance(raw_c, dict) and not (isinstance(raw_c.get("sourceQuote"), str) and raw_c["sourceQuote"].strip())):
                # comparison-quote-1: a quote not restored to exactly one source block is null; that comparison cannot be
                # checked against the source, so it is dropped like a missing one (the condition text stays, review required) instead of invalidating the tree.
                c, value, reason = None, None, "COMPARISON_MISSING"
                _review(node, "SOURCE_QUOTE_MISSING_COMPARISON_DROPPED")
            if (reason == "COMPARISON_MISSING" and req.extraction.profile in local_comparison.PROFILES
                    and node["id"] not in duplicate):
                draft = local_comparison.derive(node, body)
                checked = draft and comparison(draft, node, body, joint_failure_to_other=True,
                                               require_reference_basis=True, local_draft=True)
                # Only a draft the unchanged validator accepts as judgeable replaces the missing comparison.
                if checked and checked[2] == "STRUCTURED_SOURCE_ONLY":
                    c, value, reason = checked
                    _review(node, local_comparison.REASON)
        else:
            c, value, reason = _comparison(rawmap.get(node["id"], {}), node, body)
        if node["id"] in duplicate:
            c, value, reason = None, None, "DUPLICATE_COMPARISON_NODE"
        node["comparison"], node["requiredValue"] = c, value
        if reason:
            _review(node, reason)
    if req.postprocessSchemaMajor == 3:
        from .contract_v3 import invalidate_tree
        invalidate_tree(body)
        tree = (body.get("eligibilityTree") or {}).get("tree")
    docs = {d.documentId: d for d in req.sourceManifest.documents}
    outcomes = []
    for i in req.requestedInputs:
        d = docs.get(i.documentId) if i.inputKind == "DOCUMENT" else None
        stage1 = body["stages"]["stage1"]
        processed = bool(d and req.sourceScope == "FULL" and stage1["status"] == "COMPLETED")
        complete = bool(processed and d.documentStatus == "PARSED" and not body["rejectedSelections"]
                        and not body["unassignedValidationErrors"])
        if "E" in i.requiredAreas:
            complete = bool(complete and body["stages"]["stage2"]["status"] == "COMPLETED"
                            and tree and (body.get("eligibilityTree") or {}).get("status") != "INVALID")
        status = "PROCESSED" if complete else "PARTIAL" if processed else "NOT_PROCESSED"
        outcomes.append({"inputKey": i.inputKey, "outcomeStatus": status, "outcomeComplete": complete,
                         "processedScope": {"scopeVersion": i.scopeVersion, "documentId": i.documentId,
                                            "contentVersion": i.contentVersion, "parseResultId": i.parseResultId,
                                            "contentFingerprint": i.contentFingerprint,
                                            "blockIds": [b.blockId for b in req.blocks if processed and b.documentId == i.documentId],
                                            "requiredAreas": i.requiredAreas,
                                            "reason": None if complete else "REQUIRED_SCOPE_NOT_COMPLETE"}})
    body["inputOutcomes"] = outcomes
    for code, name in AREA_NAMES.items():
        required = [o for i, o in zip(req.requestedInputs, outcomes) if code in i.requiredAreas]
        body["areas"][name]["inputReadiness"] = {
            "status": "READY" if required and all(o["outcomeComplete"] for o in required) else "NOT_READY",
            "proof": "REQUIRED_INPUTS_COMPLETE" if required and all(o["outcomeComplete"] for o in required) else None,
            "requiredInputKeys": [o["inputKey"] for o in required]}
    if body["responsePhase"] == "FINAL":
        # ID is derived before adding itself; content seal then includes the ID. No self-reference.
        seed = {k: v for k, v in body.items() if k not in ("requestId", "timing", "resultId", "resultContentSha256")}
        body["resultId"] = str(uuid.uuid5(NAMESPACE, jcs_sha256(seed)))
    if req.postprocessSchemaMajor in (2, 3):
        from .. import secure_boundary as security
        body["postprocessSchemaVersion"] = f"postprocess/v{req.postprocessSchemaMajor}"
        body["versions"]["transmissionPolicyVersion"] = security.POLICY_VERSION
        for stage in ('stage1','stage2'):
            body['stages'][stage]['providerUsage']=security.usage(getattr(req.stages,stage).response)
        # Only geometry already bound to checked source blocks may bypass free-text number masking.
        locations = {(block.documentId, block.blockId): block.location for block in req.blocks}
        safe = security.display(body, source_locations=locations)
        body.clear(); body.update(safe)
        if body.get("nextModelRequest"):
            body["nextModelRequest"]["wireRequestSha256"] = security.wire_sha(body["nextModelRequest"]["request"])
        if body["responsePhase"] == "FINAL":
            seed = {k:v for k,v in body.items() if k not in ("requestId","timing","resultId","resultContentSha256")}
            body["resultId"] = str(uuid.uuid5(NAMESPACE, jcs_sha256(seed)))
    seal(body)


def validate_outcomes(expected_keys, outcomes):
    """Consumer helper: unknown/duplicate keys reject; omitted requested keys remain unprocessed."""
    keys = list(expected_keys)
    if len(set(keys)) != len(keys):
        raise ValueError("DUPLICATE_REQUESTED_INPUT")
    rows = {}
    for o in outcomes:
        k = o.get("inputKey")
        if k not in keys or k in rows:
            raise ValueError("UNEXPECTED_OR_DUPLICATE_INPUT_OUTCOME")
        if (o.get("outcomeStatus") not in ("PROCESSED", "PARTIAL", "NOT_PROCESSED")
                or type(o.get("outcomeComplete")) is not bool or not isinstance(o.get("processedScope"), dict)
                or o["outcomeComplete"] != (o["outcomeStatus"] == "PROCESSED")):
            raise ValueError("INPUT_OUTCOME_INVALID")
        rows[k] = o
    return [rows.get(k, {"inputKey": k, "outcomeStatus": "NOT_PROCESSED", "outcomeComplete": False,
                         "processedScope": {"reason": "OUTCOME_MISSING"}}) for k in keys]


def validate_final(body, expected_keys, existing_fingerprint=None):
    """BE reference validator. Does not seal/store R. Call before any writes, inside the BE's own lock boundary."""
    if body.get("postprocessSchemaVersion") != SCHEMA or body.get("responsePhase") != "FINAL":
        raise ValueError("FINAL_RESULT_REQUIRED")
    try:
        uuid.UUID(body["resultId"])
    except (ValueError, TypeError, KeyError, AttributeError):
        raise ValueError("FINAL_RESULT_ID_MISSING_OR_INVALID") from None
    fingerprint = jcs_sha256({k: v for k, v in body.items() if k not in ("timing", "requestId", "resultContentSha256")})
    if body.get("resultContentSha256") != fingerprint:
        raise ValueError("RESULT_FINGERPRINT_MISMATCH")
    if existing_fingerprint is not None and existing_fingerprint != fingerprint:
        raise ValueError("RESULT_ID_CONFLICT")
    return {"duplicate": existing_fingerprint == fingerprint,
            "inputOutcomes": validate_outcomes(expected_keys, body.get("inputOutcomes", []))}
