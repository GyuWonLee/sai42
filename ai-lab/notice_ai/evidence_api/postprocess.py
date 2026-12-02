"""Deterministic post-processing of stage responses the BE already holds. No model call, no retry, no ledger.

Order and functions are the ones notice_ai.pipeline.run uses after each stage, so a stored response
gives the same restored items, area corrections, points, tree checks and statuses as a replay run:
  stage1.interpret -> evaluation.parse -> context.classify/coverage/submission lists (FULL only)
  -> stage2 input (eligibility blocks, merge, overview) -> stage2.interpret -> tree_checks.apply
  -> status.area_statuses / overall, pipeline._mark_local_review/_derived/_pending.

Quotes always come from the source blocks the request carries; condition text in the tree is the
model's paraphrase and is labelled so. Model rows that point outside the input are rejected row by
row (rejectedSelections, tree validationErrors); request data that does not fit the manifest is
rejected as a whole (422, see source.py).
"""
import json
import re
import time

from .. import secure_boundary as security
from .. import MODEL, PIPELINE_VERSION, SCHEMA_VERSION, context, evaluation, pipeline, stage1, stage2, tree_checks
from ..cache import response_text
from ..envelope import AREA_STATUS
from ..integration_api.ocr.trace import notice_trace
from ..prompts import OVERVIEW_MAX_CHARS
from ..status import AREA_NAMES, FAILED, NOT_EXECUTED, area_statuses, overall
from ..util import sha256_json
from . import EVIDENCE_API_VERSION, POSTPROCESS_SCHEMA_VERSION, source
from .errors import ids, reject
from .derived_contract import contract_errors
from .fingerprint import input_sha256, seal
from .postprocess_models import USABLE_STATUSES
from .prepare import next_request, stage1_request, stage2_request

REQUIRES_FULL = "NOT_EXECUTED_REQUIRES_FULL_SOURCE"


def _check_stage_inputs(stages):
    for name in ("stage1", "stage2"):
        s = getattr(stages, name)
        if s.status == "RESPONDED" and (s.response is None or s.requestSha256 is None):
            raise reject("STAGE_INPUT_INVALID", "RESPONDED 단계에는 response와 requestSha256이 필요합니다.", "VALIDATION",
                         modelStage=name)
        if s.status != "RESPONDED" and (s.response is not None or not s.reason):
            raise reject("STAGE_INPUT_INVALID", "응답이 없는 단계는 reason만 보내고 response를 보내지 않습니다.", "VALIDATION",
                         modelStage=name)
        if s.status == "NOT_EXECUTED" and s.reason not in ("NOT_CALLED_YET", "BUDGET_BLOCKED", "CANCELLED"):
            raise reject("STAGE_INPUT_INVALID", "NOT_EXECUTED reason이 맞지 않습니다.", "VALIDATION", modelStage=name)
        if s.status == "FAILED" and s.reason not in ("CALL_FAILED", "TIMEOUT", "HTTP_ERROR"):
            raise reject("STAGE_INPUT_INVALID", "FAILED reason이 맞지 않습니다.", "VALIDATION", modelStage=name)
    if stages.stage1.status != "RESPONDED" and stages.stage2.status != "NOT_EXECUTED":
        raise reject("STAGE_ORDER_INVALID", "1단계 응답 없이 2단계를 처리할 수 없습니다.", "VALIDATION")


def _parsed_object(text):
    try:
        data = json.loads(text)
    except json.JSONDecodeError:
        return None
    return data if isinstance(data, dict) else None


def _require_referenced_blocks(text, source_map, areas):
    """REFERENCED_ONLY: every unit a usable stage-1 row selects must arrive with all its blocks. No guessing."""
    data = _parsed_object(text)
    rows = data.get("items") if data else None
    if not isinstance(rows, list):
        return
    units, have = source_map["units"], {b["blockId"] for b in source_map["blocks"]}
    missing = []
    for row in rows:
        if not (isinstance(row, list) and len(row) == 3 and row[0] in areas and type(row[1]) is int
                and type(row[2]) is int and 0 <= row[1] <= row[2] < len(units)):
            continue  # interpret() rejects these rows itself
        chosen = units[row[1]:row[2] + 1]
        if len({u["documentId"] for u in chosen}) != 1:
            continue
        missing += [b for u in chosen for b in u["blockIds"] if b not in have and b not in missing]
    if missing:
        raise reject("REFERENCED_BLOCKS_MISSING", "1단계 응답이 고른 구간의 원문 블록이 요청에 없습니다. 추정 복원하지 않습니다.",
                     "SOURCE", **ids(missing, 50))


def _stage_meta(s, identity, request_sha):
    resp = s.response or {}
    return {"inputStatus": s.status, "inputReason": s.reason, "requestIdentity": identity,
            "requestSha256": request_sha, "responseId": resp.get("id"), "responseModel": resp.get("model"),
            "responseStatus": resp.get("status")}


class Evidence:
    """Evidence pool keyed by spanKey (= v1.2 evidenceKey). Quotes are the source block text."""

    def __init__(self, sources, doc_sha):
        self.sources, self.doc_sha, self.pool = sources, doc_sha, {}

    def add(self, s):
        k = s["spanKey"]
        if k not in self.pool:
            also = []
            for a in s.get("alsoAppearsAt") or []:
                ak = f"{a['blockId']}@{(self.doc_sha.get(a['documentId']) or '')[:12]}"
                also.append(ak)
                self.add({"spanKey": ak, "blockId": a["blockId"], "documentId": a["documentId"],
                          "location": a.get("location"), "quote": s["quote"], "quoteSha256": s["quoteSha256"]})
            src = self.sources[s["documentId"]]
            self.pool[k] = {"evidenceKey": k, "spanKey": k, "documentId": s["documentId"],
                            "contentVersion": src["contentVersion"], "parseResultId": src["parseResultId"],
                            "blockId": s["blockId"], "location": s.get("location"), "quote": s["quote"],
                            "quoteSha256": s["quoteSha256"], "quoteSource": "SOURCE_BLOCK", "alsoAppearsAt": also}
        return k


def _items(items, evidence, corrected):
    out = []
    for it in items:
        reasons = []
        if it.get("_modelFlagged"):
            reasons.append("MODEL_FLAGGED_SCOPE_UNCLEAR")
        if it["itemKey"] in corrected or it.get("areaSource", "MODEL") != "MODEL":
            reasons.append("LOCAL_CONTEXT_CORRECTION")
        out.append({"itemKey": it["itemKey"], "area": AREA_NAMES[it["area"]],
                    "modelArea": AREA_NAMES[it.get("modelArea", it["area"])],
                    **({"selectionSource": it["selectionSource"]} if it.get("selectionSource") else {}),
                    "areaSource": it.get("areaSource", "MODEL"), "derivedFrom": it.get("derivedFrom"),
                    "selectionIndex": it["selectionIndex"], "unitRange": it["unitRange"], "unitKeys": it["unitKeys"],
                    "documentId": it["documentId"], "evidenceKind": it["evidence"]["kind"],
                    "evidenceKeys": [evidence.add(s) for s in it["evidence"]["spans"]],
                    "text": it["text"], "textSource": "SOURCE_BLOCKS", "status": it["status"],
                    "reviewRequired": bool(it["reviewRequired"]), "reviewReasons": reasons,
                    "overlaps": it.get("overlaps", [])})
    return out


def _tree(tree_doc, evidence):
    if tree_doc is None:
        return None
    out = {k: v for k, v in tree_doc.items() if k not in ("tree", "rejectedTree")}
    for key in ("tree", "rejectedTree"):
        t = tree_doc.get(key)
        if not t:
            out[key] = None
            continue
        nodes = []
        for n in t["nodes"]:
            node = {k: v for k, v in n.items() if k not in ("evidence", "equivalentSources")}
            node["conditionSource"] = "MODEL_PARAPHRASE" if n.get("condition") is not None else None
            node["evidenceKeys"] = [evidence.add(e) for e in n.get("evidence", [])]
            node["equivalentEvidenceKeys"] = [evidence.add(e) for e in n.get("equivalentSources", [])]
            nodes.append(node)
        out[key] = {"rootId": t["rootId"], "nodes": nodes}
    return out


def _areas(requested, stage1_state, restored):
    if stage1_state["status"] == NOT_EXECUTED:
        out = {}
        for code, name in AREA_NAMES.items():
            out[name] = ({"status": NOT_EXECUTED, "reason": stage1_state["reason"], "itemCount": None,
                          "reviewRequired": False} if code in requested else
                         {"status": "NOT_REQUESTED", "itemCount": None, "reviewRequired": False})
        return out, []
    return area_statuses(requested, stage1_state, restored)


def _validity(derived):
    """Top-level summary of derivedStatuses (which stays the source of truth), so a consumer reading overallStatus
    does not miss a structurally invalid part. overallStatus is processing completeness and is not changed here.
    NO_INVALID_PARTS only says no derived part was rejected: parts that did not run are listed separately, and
    nothing becomes checked or usable by it (humanReview stays PENDING)."""
    # Unknown/missing states describe a broken output contract, not a successful check.
    # Keep derivedStatuses unchanged so the original signal remains inspectable.
    problems = contract_errors(derived)
    invalid = [{"part": part, "status": "INVALID", "errors": [code]} for part, code in problems]
    broken = {part for part, _ in problems}
    not_validated = []
    for part, d in (derived.items() if isinstance(derived, dict) else []):
        if part in broken:
            continue
        if d["status"] == "INVALID":
            errors = d.get("validationErrors", d.get("reason"))
            invalid.append({"part": part, "status": d["status"],
                            "errors": errors if isinstance(errors, list) else [errors] if errors else []})
        elif d["status"] in (NOT_EXECUTED, FAILED):
            not_validated.append({"part": part, "status": d["status"], "reason": d.get("reason")})
    return {"status": "HAS_INVALID_PARTS" if invalid else "NO_INVALID_PARTS", "basis": "derivedStatuses",
            "invalidParts": invalid, "notValidatedParts": not_validated}


def _completeness(full, executed):
    local = "EXECUTED" if full and executed else (REQUIRES_FULL if not full else "NOT_EXECUTED_NO_STAGE1_RESULT")
    return {"localSectionCheck": local, "omissionHintCheck": local, "noOmissionConfirmed": False}


@security.scoped
def postprocess(req, raw):
    started = time.perf_counter()
    if req.postprocessSchemaMajor in (2, 3):
        security.identifiers(req.requestId,req.noticeVersionId,req.structuringAttemptId)
        for d in req.sourceManifest.documents:security.identifiers(d.documentId,d.parseResultId)
    prof = source.check_extraction(req)
    _check_stage_inputs(req.stages)
    src = source.build(req, prof)
    full, source_map, docs = src["full"], src["source_map"], src["documents"]
    areas_req = prof["stage1Areas"]
    s1in, s2in = req.stages.stage1, req.stages.stage2
    if not src["usable"] and s1in.status == "RESPONDED":
        raise reject("NO_USABLE_SOURCE", "사용 가능한 파싱 문서가 없는데 1단계 응답이 있습니다.", "SOURCE")

    nxt = None
    s1_identity, s1_sha = "NOT_APPLICABLE", None
    if source_map is not None and full:
        req1, s1_sha = stage1_request(source_map, prof, src["source_context"])
        s1_identity = "VERIFIED" if s1in.status == "RESPONDED" else "REBUILT"
        if s1in.status == "RESPONDED" and s1in.requestSha256 != s1_sha:
            raise reject("MODEL_REQUEST_MISMATCH", "1단계 응답의 요청 본문이 이 원문·프롬프트로 만든 요청과 다릅니다.", "STAGE1",
                         expectedRequestSha256=s1_sha)
        if s1in.status != "RESPONDED":
            nxt = next_request("stage1", req1, s1_sha, promptUnits=source.unit_index(source_map))
    elif source_map is not None:
        s1_identity = "NOT_VERIFIABLE_WITHOUT_FULL_SOURCE"

    restored = None
    if s1in.status == "RESPONDED":
        resp = s1in.response
        if resp.get("status") != "completed":
            stage1_state = {"status": "FAILED", "reason": "INCOMPLETE_RESPONSE"}
        else:
            text = response_text(resp)
            if not full:
                _require_referenced_blocks(text, source_map, areas_req)
            if _parsed_object(text) is None:
                stage1_state = {"status": "FAILED", "reason": "INVALID_JSON"}
            else:
                try:
                    restored = stage1.interpret(text, source_map, docs, areas_req)
                    stage1_state = {"status": "COMPLETED", "source": "BE_STORED_RESPONSE"}
                except stage1.SelectionError as ex:
                    stage1_state = {"status": "FAILED", "reason": str(ex).split(":")[0]}
                except (TypeError, AttributeError, KeyError):
                    stage1_state = {"status": "FAILED", "reason": "INVALID_MODEL_OUTPUT_SHAPE"}
    else:
        stage1_state = {"status": s1in.status, "reason": s1in.reason}
    if restored is not None and full and prof.get("eligibilitySourceVersion"):
        from ..eligibility_source import expand
        restored = expand(restored, source_map, docs, skip_false_headings=bool(prof.get("headingFilterVersion")))
    if restored is not None:
        model_flagged = {i["itemKey"] for i in restored["items"] if i["reviewRequired"] and not i.get("selectionSource")}
        if not full:
            restored["possibleOmissions"] = []  # keyword hints need every unit's text

    points, classified, corrections, coverage_report, coverage_hints = None, None, [], None, []
    sub_lists, source_issues = None, []
    if restored is not None:
        points = evaluation.parse(restored, include_label_spans=prof.get("evaluationEvidenceVersion") is not None,
                                  analyze_policies=bool(prof.get("sourcePolicyVersion")),
                                  procurement=bool(prof.get("procurementPolicy")),
                                  points_v1=bool(prof.get("evaluationPointsVersion")),
                                  points_v2=prof.get("evaluationPointsVersion") == "evaluation-points-2")
        if full:
            classified, corrections = context.classify(restored, source_map,
                                                       skip_false_headings=bool(prof.get("headingFilterVersion")))
            coverage_report, coverage_hints = context.coverage(classified, source_map,
                overview_is_not_submission=bool(prof.get("sourcePolicyVersion")),
                skip_false_headings=bool(prof.get("headingFilterVersion")))
            sub_lists = context.submission_lists(source_map)
            source_issues = context.compare_submission_lists(sub_lists) + context.subcontract_conflicts(source_map, sub_lists)

    stage2_state = {"status": "NOT_EXECUTED", "reason": "STAGE1_NOT_AVAILABLE"}
    s2_identity, s2_sha, tree_doc, summary, merges = "NOT_APPLICABLE", None, None, None, []
    if restored is not None:
        restored_sha = sha256_json([[i["itemKey"], i["unitKeys"]] for i in restored["items"]])
        all_blocks = stage2.eligibility_blocks(restored)
        blocks, merges = (stage2.merge_equivalent(all_blocks) if prof.get("stage2MergeEquivalent") else (all_blocks, []))
        overview, truncated = stage1.overview_units(restored, source_map, prof["name"], OVERVIEW_MAX_CHARS)
        if not blocks and not overview and not (prof["name"] in ("v4", "v4.1", "v4.2", "v4.3", "v4.4", "v4.5", "v4.6", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7") and restored["items"]):
            stage2_state = {"status": "NOT_EXECUTED", "reason": "NO_ELIGIBILITY_OR_OVERVIEW_SELECTED"}
            if s2in.status == "RESPONDED":
                raise reject("STAGE2_NOT_EXPECTED", "1단계 결과에 자격·개요가 없어 2단계 요청이 만들어지지 않습니다.", "STAGE2")
        else:
            context_ids = [s['blockId'] for item in restored['items'] if item['area'] in ('E','O')
                           for s in item['evidence']['spans']]
            if prof["name"] in ("v4", "v4.1", "v4.2", "v4.3", "v4.4", "v4.5", "v4.6", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7"):
                context_ids = [s['blockId'] for item in restored['items'] for s in item['evidence']['spans']]
            req2, s2_sha = stage2_request(source_map["title"], overview, blocks, prof,
                                         src["source_context"], context_ids,
                                         selected_items=[{"itemKey": i["itemKey"], "area": i["area"],
                                                          **({"selectionSource": i["selectionSource"]} if i.get("selectionSource") else {}),
                                                          "sources": [{"blockId": s["blockId"], "quote": s["quote"]}
                                                                      for s in i["evidence"]["spans"]]}
                                                         for i in restored["items"]], submission_lists=sub_lists)
            if s2in.status == "RESPONDED":
                if s2in.requestSha256 != s2_sha:
                    raise reject("MODEL_REQUEST_MISMATCH", "2단계 응답의 요청 본문이 이 1단계 결과로 만든 요청과 다릅니다.", "STAGE2",
                                 expectedRequestSha256=s2_sha)
                s2_identity = "VERIFIED"
                resp = s2in.response
                text = response_text(resp) if resp.get("status") == "completed" else None
                if text is None:
                    stage2_state = {"status": "FAILED", "reason": "INCOMPLETE_RESPONSE"}
                elif _parsed_object(text) is None:
                    stage2_state = {"status": "FAILED", "reason": "INVALID_STAGE2_OUTPUT: JSONDecodeError"}
                else:
                    try:
                        refined = stage2.interpret(text, blocks, overview)
                    except (ValueError, TypeError, AttributeError, KeyError) as ex:
                        stage2_state = {"status": "FAILED", "reason": f"INVALID_STAGE2_OUTPUT: {type(ex).__name__}"}
                    else:
                        stage2_state = {"status": "COMPLETED", "source": "BE_STORED_RESPONSE"}
                        based_on = {"inputManifestSha256": src["manifest"]["sha256"],
                                    "stage1RestoredSha256": restored_sha,
                                    "overviewUnitKeys": [u["unitKey"] for u in overview]}
                        tree_doc = dict(refined["eligibilityTree"], basedOn=based_on)
                        stage2.attach_equivalent_sources(tree_doc, all_blocks, merges)
                        tree_checks.apply(tree_doc, "\n".join(b["quote"] for b in all_blocks.values()), source_issues,
                                          sub_lists or [])
                        if not full and tree_doc.get("tree"):
                            _drop_full_source_checks(tree_doc)
                        if prof.get("eligibilitySourceVersion"):
                            from ..eligibility_source import check_exclusion_evidence
                            check_exclusion_evidence(tree_doc, all_blocks, source_map,
                                                     circled_markers=bool(prof.get("exclusionClauseVersion")),
                                                     lead_in_and_tail=prof.get("exclusionClauseVersion") in (
                                                         "exclusion-clause-3", "exclusion-clause-4"),
                                                     as_open_issue=prof.get("exclusionClauseVersion") == "exclusion-clause-4")
                        summary = dict(refined["summary"], basedOn=based_on)
                        if prof["name"] in ("v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7") and summary.get("reason") == "EMPTY_MODEL_SUMMARY":
                            summary.update(status="INVALID", reason=["EMPTY_MODEL_SUMMARY"], text=None)
            else:
                s2_identity = "REBUILT"
                stage2_state = {"status": s2in.status, "reason": s2in.reason}
                nxt = next_request("stage2", req2, s2_sha, overviewTruncated=truncated, eligibilityBlocksSent=len(blocks),
                                   eligibilityBlocksSelected=len(all_blocks), inputMerge=merges)

    areas, unassigned = _areas(areas_req, stage1_state, restored)
    pipeline._mark_local_review(areas, corrections, coverage_hints)
    overall_docs = [dict(d, status="PARSED" if d["status"] in USABLE_STATUSES else d["status"]) for d in docs]
    status, reason = overall(overall_docs, areas)
    pending = pipeline._pending(areas, stage2_state)
    if status == "COMPLETE" and pending:
        status, reason = "PARTIAL", "STAGE2_NOT_COMPLETED"
    if status == "COMPLETE" and any(d["status"] == "PARTIAL" for d in docs):
        status, reason = "PARTIAL", "SOME_DOCUMENTS_PARTIALLY_PARSED"
    derived = pipeline._derived(areas, stage2_state, tree_doc, summary, points)

    evidence = Evidence(src["sources"], {d["documentId"]: d["blocksSha256"] for d in docs})
    if restored is not None:
        for it in restored["items"]:
            it["_modelFlagged"] = it["itemKey"] in model_flagged
        base = classified if classified is not None else restored["items"]
        for it in base:
            it["_modelFlagged"] = it.get("derivedFrom", it["itemKey"]) in model_flagged
        items = _items(base, evidence, {c["itemKey"] for c in corrections})
    else:
        items = []
    executed = restored is not None
    area_out = {}
    for name, a in areas.items():
        a = dict(a, status=AREA_STATUS.get(a["status"], a["status"]))
        if "localCorrections" in a:
            a["localCorrections"] = list(dict.fromkeys(a["localCorrections"]))
        a["completeness"] = _completeness(full, executed)
        if not full and a["status"] not in ("NOT_REQUESTED", NOT_EXECUTED, "FAILED"):
            # Section context and omission checks did not run; the area cannot pass as checked.
            a["reviewRequired"] = True
            a["completeness"]["reviewReason"] = "LOCAL_CHECKS_NOT_RUN_REFERENCED_ONLY"
        area_out[name] = a

    body = {
        "postprocessSchemaVersion": POSTPROCESS_SCHEMA_VERSION,
        "requestId": req.requestId,
        "noticeVersionId": req.noticeVersionId, "structuringAttemptId": req.structuringAttemptId,
        "inputSha256": input_sha256(raw),
        "versions": {"evidenceApiVersion": EVIDENCE_API_VERSION, "noticeAiPipelineVersion": PIPELINE_VERSION,
                     "schemaVersion": prof.get("schemaVersion", SCHEMA_VERSION), "profile": prof["name"], "model": MODEL,
                     "segmentationVersion": prof["segmentation"], "stage1PromptVersion": prof["stage1PromptVersion"],
                     "stage2PromptVersion": prof["stage2PromptVersion"], "contextVersion": context.CONTEXT_VERSION,
                     "treeChecksVersion": tree_checks.TREE_CHECKS_VERSION},
        "source": {"scope": req.sourceScope, "inputManifestSha256": src["manifest"]["sha256"],
                   "documents": [{"documentId": d["documentId"], **src["sources"][d["documentId"]],
                                  "documentStatus": d["status"], "blocksSha256": d["blocksSha256"],
                                  "blockCount": d["blockCount"]} for d in docs],
                   "blocksReceived": len(src["notice_input"]["blocks"]),
                   "trustBoundary": "BE_SOURCE_MANIFEST_NOT_REVERIFIED_AGAINST_DB",
                   "checks": {"blockTextHash": "VERIFIED", "documentBlocksHash": "VERIFIED" if full else REQUIRES_FULL,
                              "promptUnits": "REBUILT_FROM_SOURCE" if full else "AS_SENT_KEYED_TO_MANIFEST",
                              "blockAliases": "REBUILT_FROM_SOURCE" if full else REQUIRES_FULL}},
        "stages": {"stage1": dict(_stage_meta(s1in, s1_identity, s1_sha), **stage1_state),
                   "stage2": dict(_stage_meta(s2in, s2_identity, s2_sha), **stage2_state)},
        "overallStatus": status, "overallReason": reason,
        "areas": area_out,
        "items": items,
        "rejectedSelections": (restored or {}).get("validationErrors", []),
        "unassignedValidationErrors": unassigned,
        "duplicateSelections": (restored or {}).get("duplicateSelections", []),
        "areaCorrections": corrections if full else None,
        "eligibilityTree": _tree(tree_doc, evidence),
        "summary": summary,
        "evaluationPoints": points,
        "submissionDocuments": {"version": context.CONTEXT_VERSION, "lists": sub_lists, "issues": source_issues}
        if full and executed else {"status": REQUIRES_FULL if not full else "NOT_EXECUTED_NO_STAGE1_RESULT"},
        "sectionCoverage": {"version": context.CONTEXT_VERSION, "sections": coverage_report, "hints": coverage_hints}
        if full and executed else {"status": REQUIRES_FULL if not full else "NOT_EXECUTED_NO_STAGE1_RESULT"},
        "derivedStatuses": derived,
        "validity": _validity(derived),
        "pendingParts": pending,
        "evidence": evidence.pool,
        "nextModelRequest": nxt,
        "humanReview": "PENDING",
        "automaticEligibilityDecisionAllowed": False,
        "notes": ["인용문(quote)은 요청의 원문 블록에서 복원했고 모델 출력 문장을 근거로 쓰지 않았다.",
                  "자격 트리 condition은 모델이 줄여 쓴 문장이며 근거는 evidenceKeys의 원문이다.",
                  "source manifest는 BE 신뢰 경계다. AI는 DB로 원본을 재검증하지 않았다.",
                  "itemCount 0은 처리한 입력에서 모델이 고르지 않았다는 뜻이며 누락 없음의 증거가 아니다.",
                  "overallStatus는 처리 완전성이다. 구조 유효성은 validity(derivedStatuses 요약)로 따로 본다. "
                  "NO_INVALID_PARTS는 검증 완료나 사용 허가가 아니다."],
        "timing": {"totalMs": None},
    }
    if prof.get("sourcePolicyVersion"):
        body["versions"]["sourcePolicyVersion"] = prof["sourcePolicyVersion"]
        body["sectionCoverage"]["version"] = prof["sourcePolicyVersion"]
        points_v1 = bool(prof.get("evaluationPointsVersion"))
        if points_v1:
            body["versions"]["evaluationPointsVersion"] = prof["evaluationPointsVersion"]
        if prof.get("exclusionClauseVersion"):
            body["versions"]["exclusionClauseVersion"] = prof["exclusionClauseVersion"]
        if prof.get("comparisonQuoteVersion"):
            body["versions"]["comparisonQuoteVersion"] = prof["comparisonQuoteVersion"]
        closed = {}  # evaluation-points-1: itemKey -> why the range no longer counts as unparsed
        if prof.get("evaluationPointsVersion") == "evaluation-points-2":
            # split/repeated tables read in another range, and ranges left over once checked tables total 100
            closed.update(evaluation.continued_ranges(points or []))
            body['derivedStatuses']['EVALUATION_POINTS']['unparsedRanges'] = [
                key for key in body['derivedStatuses']['EVALUATION_POINTS'].get('unparsedRanges', [])
                if key not in closed]
        from ..evaluation_ranges import resolve as resolve_supporting_ranges
        resolved_supporting = (resolve_supporting_ranges((restored or {}).get('items', []), points or [], relaxed=points_v1)
                               if prof.get('procurementPolicy') else set())
        body['derivedStatuses']['EVALUATION_POINTS']['unparsedRanges'] = [
            key for key in body['derivedStatuses']['EVALUATION_POINTS'].get('unparsedRanges', [])
            if key not in resolved_supporting]
        if points_v1:
            from ..evaluation_resolution import source_rules_reason
            closed.update({point["itemKey"]: source_rules_reason(point) for point in points or []
                           if point["itemKey"] in resolved_supporting})
        spans = {s["spanKey"]: s for item in (restored or {}).get("items", []) for s in item["evidence"]["spans"]}
        for point in points or []:
            for rule in point.get("sourcePolicy", {}).get("rules", []):
                rule["evidenceKeys"] = [evidence.add(spans[key]) for key in rule.pop("spanKeys")]
        body["derivedStatuses"]["EVALUATION_POINTS"]["policyRanges"] = [
            {"itemKey": point["itemKey"], "kind": point["sourcePolicy"]["kind"]}
            for point in points or [] if "sourcePolicy" in point]
        # A policy range is not a failed second copy of a successfully parsed score table.
        # Positive inline totals must match that table; unsupported point statements remain held.
        from ..evaluation_policy import resolved_policy_range
        from .evaluation_stage import classify as classify_stage
        table_totals = {(classify_stage(c['label']), float(c['officialPoints']))
                        for point in points or [] for c in point['candidates']
                        if c['role'] == 'GROUP' and c.get('parent') is None
                        and classify_stage(c['label']) is not None}
        if table_totals:
            selected = {item['itemKey']: item for item in (restored or {}).get('items', [])}
            resolved = {point['itemKey'] for point in points or []
                        if point['itemKey'] in selected and resolved_policy_range(
                            selected[point['itemKey']], point, table_totals,
                            procurement=bool(prof.get('procurementPolicy')))}
            derived_points = body['derivedStatuses']['EVALUATION_POINTS']
            derived_points['unparsedRanges'] = [key for key in derived_points.get('unparsedRanges', []) if key not in resolved]
            closed.update({key: {"kind": "POLICY_RANGE_CONFIRMED_BY_TABLE", "reason": "STAGE_TOTALS_MATCH_PARSED_TABLE"}
                           for key in resolved if key not in closed})
        from ..evaluation_policy import point_table_scan
        scan = point_table_scan(source_map["blocks"], procurement=bool(prof.get("procurementPolicy"))) if full and source_map is not None else None
        # A range the policy reader could not classify is still no allocation when the whole source has
        # no point header or point statement and the range itself carries no '배점' or bare-number line.
        selected_ranges = {item['itemKey']: item for item in (restored or {}).get('items', [])}
        def _absent(point):
            kind = point.get("sourcePolicy", {}).get("kind")
            if point["candidates"]:
                return False
            if kind in ("SCORING_POLICY", "EVALUATION_PROCEDURE"):
                return True
            source = selected_ranges.get(point["itemKey"])
            if kind != "UNRESOLVED" or source is None or not source["evidence"]["spans"]:
                return False
            text = "\n".join(span["quote"] for span in source["evidence"]["spans"])
            return "배점" not in re.sub(r"\s", "", text) and not any(
                re.fullmatch(r"\d+(?:\.\d+)?", line.strip()) for line in text.splitlines())
        if (scan and scan["status"] == "NO_POINT_TABLE_SIGNAL" and points
                and all(_absent(point) for point in points)):
            body["derivedStatuses"]["EVALUATION_POINTS"].update(
                status="NOT_FOUND_IN_DOCUMENT", unparsedRanges=[],
                reason="NO_OFFICIAL_POINT_TABLE_IN_FULL_SOURCE", sourceScan=scan)
        if points_v1 and points:
            from ..evaluation_resolution import finalize_points
            finalize_points(body["derivedStatuses"]["EVALUATION_POINTS"], points, selected_ranges,
                            source_map["blocks"] if full and source_map is not None else None, closed,
                            procurement=bool(prof.get("procurementPolicy")))
    ocr = notice_trace(src["notice_input"]["blocks"], body)
    if ocr:  # only when the request has OCR blocks (task 117); other results keep their keys and hashes
        body["ocrSources"] = ocr
    if src["source_context"] is not None:
        from ..integration_api.source_context import quality
        body["sourceQuality"] = quality(src["source_context"])
    if req.postprocessSchemaMajor in (1, 2, 3):
        from .contract_v1 import enrich
        enrich(req, body, requested_item_keys=[i["itemKey"] for i in restored["items"]]
               if restored is not None else [])
    else:
        seal(body)
    body["timing"]["totalMs"] = round((time.perf_counter() - started) * 1000, 1)
    return body


def _drop_full_source_checks(tree_doc):
    """Submission-list links need every bid-submission list in the notice; with part of the source they would
    report false NOT_IN_SUBMISSION_LIST. Their results are withheld and the check is reported as not run."""
    tree_doc["submissionLinks"] = None
    tree_doc["localIssues"] = [i for i in tree_doc.get("localIssues", []) if i["code"] != "SUBMISSION_DUTY_NOT_LISTED"]
    check = tree_doc["issueCheck"]
    check["checksRun"] = [c for c in check["checksRun"] if c not in ("SUBMISSION_LINK", "SOURCE_DIFFERENCE",
                                                                      "SOURCE_CONFLICT")]
    check["checksNotRun"] = {"SUBMISSION_LINK": REQUIRES_FULL, "SOURCE_DIFFERENCE": REQUIRES_FULL,
                             "SOURCE_CONFLICT": REQUIRES_FULL}
    check["localOpenIssues"] = len(tree_doc["localIssues"])
