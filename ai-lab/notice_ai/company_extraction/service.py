"""prepare / postprocess: the two route bodies as pure functions (request model + raw JSON -> result dict).

Statuses (same meaning as the notice post-processing):
  candidateCount null = not run / failed / not requested, 0 = processed input and nothing found.
  overallStatus = processing completeness only. Whether values were rejected is ``contentCheck`` - a COMPLETE
  run can carry rejected values, and nothing here is adopted automatically either way.
"""
import json
import time
from collections import Counter

from .. import MODEL
from ..cache import response_text
from ..evidence_api.errors import reject
from ..evidence_api.fingerprint import input_sha256, seal
from . import (CHECKS_VERSION, COMPANY_EXTRACTION_API_VERSION, EXTRACTION_SCHEMA_VERSION, FIELD_SET_VERSION,
               PROMPT_VERSION)
from .checks import Context, OutputShapeError, interpret
from .fields import FIELDS, EXTENDED_FIELD_SET, EXTENDED_PROMPT, EXTENDED_POLICY, EXTENDED_CHECKS
from .prompt import CALL_POLICY, INSTRUCTIONS_SHA256, MAX_INPUT_CHARS, build_request, input_text
from ..integration_api.ocr.trace import company_trace
from .source import USABLE, check_document, check_versions, numbered_blocks
from . import security
from ..transmission_security import SecurityError

NOTES = ["인용문(quote)은 저장된 파싱 결과 블록 원문이며 모델 출력 문장이 아니다. 값은 복원한 원문 부분 문자열에서 읽었다.",
         "모든 후보는 AI_DRAFT이며 사용자 확인(6.13) 전에는 프로필에 반영하지 않는다.",
         "confidence는 만들지 않는다. 검증 규칙은 원문 위치·라벨 문맥·형식만 확인하며 의미상 사실을 증명하지 않는다.",
         "candidateCount 0은 처리한 입력에서 찾지 못했다는 뜻이며 문서에 없다는 증명이 아니다.",
         "overallStatus는 처리 완전성이다. 거절된 값이 있는지는 contentCheck로 본다."]


def _check_stage(s):
    if s.status == "RESPONDED" and (s.response is None or s.requestSha256 is None):
        raise reject("STAGE_INPUT_INVALID", "RESPONDED에는 response와 requestSha256이 필요합니다.", "VALIDATION")
    if s.status != "RESPONDED" and (s.response is not None or not s.reason):
        raise reject("STAGE_INPUT_INVALID", "응답이 없는 단계는 reason만 보내고 response를 보내지 않습니다.", "VALIDATION")
    if s.status == "NOT_EXECUTED" and s.reason not in ("NOT_CALLED_YET", "BUDGET_BLOCKED", "CANCELLED"):
        raise reject("STAGE_INPUT_INVALID", "NOT_EXECUTED reason이 맞지 않습니다.", "VALIDATION")
    if s.status == "FAILED" and s.reason not in ("CALL_FAILED", "TIMEOUT", "HTTP_ERROR"):
        raise reject("STAGE_INPUT_INVALID", "FAILED reason이 맞지 않습니다.", "VALIDATION")


def _build(req, doc, types):
    extended = req.versions.fieldSetVersion == EXTENDED_FIELD_SET
    blocks = numbered_blocks(doc)
    cap = min(MAX_INPUT_CHARS, req.options.maxInputChars or MAX_INPUT_CHARS)
    reasons = []
    if doc["documentStatus"] == "PARTIAL" or doc["coverage"]["state"] != "COMPLETE":
        reasons.append("SOURCE_PARTIALLY_PARSED")
    base = {"documentStatus": doc["documentStatus"], "parseCoverageState": doc["coverage"]["state"],
            "parseMissingUnits": doc["coverage"]["missingUnits"][:50],
            "blocksSkippedEmpty": len(doc["blocks"]) - len(blocks)}
    if doc["documentStatus"] not in USABLE or not blocks:
        return None, dict(base, inputCoverage="NOT_AVAILABLE", coverageReasons=["NO_USABLE_TEXT"])
    if req.extractionSchemaMajor == 1:
        try:
            blocks = security.project(blocks, extended=extended)
        except SecurityError as error:
            if str(error) in security.UNSUPPORTED:
                return None, dict(base, inputCoverage="NOT_AVAILABLE", coverageReasons=["MASKING_UNSUPPORTED"])
            raise reject('TRANSMISSION_SECURITY_REJECTED', "안전한 전송을 확인하지 못해 자동 처리를 중단했습니다.", "VALIDATION") from None
    try:
        text, sent, meta = input_text(blocks, req.target.documentType, types, cap, req.options.onOverflow,
                                      json_hint=req.extractionSchemaMajor == 0)
    except ValueError:
        raise reject("INPUT_TOO_LONG", "입력이 상한을 넘습니다. onOverflow=TRUNCATE_AT_BLOCK이면 블록 단위로 잘라 부분 처리합니다.",
                     "VALIDATION", maxInputChars=cap, blocksTotal=len(blocks))
    if meta["truncated"]:
        reasons.append("INPUT_TRUNCATED")
    info = dict(base, **meta, inputCoverage="PARTIAL" if reasons else "COMPLETE", coverageReasons=reasons)
    if not sent:
        return None, dict(info, inputCoverage="NOT_AVAILABLE",
                          coverageReasons=list(dict.fromkeys(["NO_USABLE_TEXT", *reasons])))
    request, sha = build_request(text, extended=extended)
    if req.extractionSchemaMajor == 1:
        request['instructions'] += security.SUFFIX
        request['input'] = '출력 형식: JSON\n' + request['input']
        request['store'] = False
        from ..util import sha256_json
        sha = sha256_json(request)
    return {"request": request, "requestSha256": sha, "sent": sent, "blocks": blocks, "extended": extended}, info


def _target(req, doc):
    return dict(req.target.model_dump(), blocksSha256=doc["blocksSha256"])


def _versions(req):
    result = {"companyExtractionApiVersion": COMPANY_EXTRACTION_API_VERSION, "extractionSchemaVersion": security.SCHEMA if req.extractionSchemaMajor == 1 else EXTRACTION_SCHEMA_VERSION,
            "fieldSetVersion": req.versions.fieldSetVersion, "promptVersion": req.versions.promptVersion, "checksVersion": CHECKS_VERSION,
            "profileFieldsVersion": req.versions.profileFieldsVersion, "model": MODEL,
            "instructionsSha256": INSTRUCTIONS_SHA256, "be1Mapping": "LOCAL_DRAFT_NOT_TEAM_AGREED"}
    if req.extractionSchemaMajor == 1:
        from ..util import sha256_text
        from .prompt import INSTRUCTIONS
        result.update(transmissionPolicyVersion=security.POLICY, instructionsSha256=sha256_text(INSTRUCTIONS+security.SUFFIX),
                      checksVersion='company-checks-structured1', modelContractVersion=security.MODEL_CONTRACT)
    if req.versions.fieldSetVersion == EXTENDED_FIELD_SET:
        from .prompt import instructions
        from ..util import sha256_text
        result.update(transmissionPolicyVersion=EXTENDED_POLICY, checksVersion=EXTENDED_CHECKS,
                      instructionsSha256=sha256_text(instructions(True)+security.SUFFIX))
    return result


def _next(built):
    result = {"request": built["request"], "requestSha256": built["requestSha256"], "callPolicy": CALL_POLICY}
    if built['blocks'] and '_secureOriginal' in built['blocks'][0]:
        try:
            result.update(security.envelope(built['request'], EXTENDED_POLICY if built.get('extended') else security.POLICY))
        except SecurityError:
            raise reject('TRANSMISSION_SECURITY_REJECTED', '모델 요청 계약이 일치하지 않아 송신을 차단했습니다.', 'VALIDATION') from None
    return result


def prepare(req, raw):
    started = time.perf_counter()
    types = check_versions(req)
    doc = check_document(req)
    built, info = _build(req, doc, types)
    body = {"extractionSchemaVersion": EXTRACTION_SCHEMA_VERSION, "requestId": req.requestId,
            "inputSha256": input_sha256(raw), "target": _target(req, doc), "versions": _versions(req),
            "requestedCandidateTypes": types, "input": info,
            "status": "READY" if built else "NOT_EXECUTED", "reason": None if built else info['coverageReasons'][0],
            "modelRequest": _next(built) if built else None, "timing": {}}
    ocr = company_trace(built["sent"] if built else [], numbered_blocks(doc))
    if ocr:  # only when the document has OCR blocks (task 117); other results keep their keys and hashes
        body["ocrSources"] = ocr
    if req.extractionSchemaMajor == 1:
        body['extractionSchemaVersion'] = security.SCHEMA
    seal(body)
    body["timing"] = {"totalMs": round((time.perf_counter() - started) * 1000, 1)}
    return body


def _type_statuses(types, stage_state, result):
    out = {}
    for t in FIELDS:
        if t not in types:
            out[t] = {"status": "NOT_REQUESTED", "reason": None, "candidateCount": None, "rejectedCount": None}
        elif stage_state["status"] != "COMPLETED":
            st = "NOT_EXECUTED" if stage_state["status"] == "NOT_EXECUTED" else "FAILED"
            out[t] = {"status": st, "reason": stage_state.get("reason"), "candidateCount": None, "rejectedCount": None}
        else:
            ok = [c for c in result["candidates"] if c["type"] == t and c["status"] == "AI_DRAFT"]
            bad = [c for c in result["candidates"] if c["type"] == t and c["status"] == "REJECTED"]
            rows = [r for r in result["rejectedOutputs"] if r.get("type") == t]
            nbad = len(bad) + len(rows)
            if ok:
                st, reason = ("PARTIAL", "SOME_CANDIDATES_REJECTED") if nbad else ("SUCCEEDED", None)
            elif nbad:
                st, reason = "FAILED", "ALL_CANDIDATES_REJECTED"
            else:
                st, reason = "NOT_FOUND_IN_PROCESSED_INPUT", None
            if ok and t in result["notFound"]:
                reason = "MODEL_NOT_FOUND_CONFLICT"
            out[t] = {"status": st, "reason": reason, "candidateCount": len(ok) if st != "FAILED" else None,
                      "rejectedCount": nbad}
    return out


def _overall(stage_state, statuses, info):
    states = [s["status"] for s in statuses.values() if s["status"] != "NOT_REQUESTED"]
    if stage_state["status"] == "NOT_EXECUTED":
        return "NOT_EXECUTED", stage_state.get("reason")
    if stage_state["status"] != "COMPLETED":
        return "FAILED", stage_state.get("reason")
    if all(s in ("SUCCEEDED", "NOT_FOUND_IN_PROCESSED_INPUT") for s in states):
        if info["inputCoverage"] != "COMPLETE":
            return "PARTIAL", info["coverageReasons"][0]
        return "COMPLETE", None
    if any(s in ("SUCCEEDED", "NOT_FOUND_IN_PROCESSED_INPUT", "PARTIAL") for s in states):
        return "PARTIAL", "SOME_TYPES_NOT_COMPLETED"
    return "FAILED", "NO_TYPE_COMPLETED"


def _coverage(result):
    out = {}
    for t, spec in FIELDS.items():
        rows = [c for c in result["candidates"] if c["type"] == t]
        if not rows:
            continue
        out[t] = {name: dict(Counter(c["fields"][name]["status"] for c in rows)) for name in spec}
    return out


def _content(result):
    if result is None:
        return {"status": "NOT_EVALUATED"}
    fields = [f for c in result["candidates"] for f in c["fields"].values()]
    reasons = Counter(r for c in result["candidates"] for r in c["reviewReasons"])
    reasons.update(r for f in fields for r in f["reviewReasons"])
    rejected = Counter(f["rejectedReason"] for f in fields if f["status"] == "REJECTED")
    n_rej_c = sum(c["status"] == "REJECTED" for c in result["candidates"])
    any_rej = bool(rejected or n_rej_c or result["rejectedOutputs"])
    return {"status": "HAS_REJECTIONS" if any_rej else "NO_REJECTIONS", "rejectedCandidates": n_rej_c,
            "rejectedOutputs": len(result["rejectedOutputs"]), "rejectedFields": sum(rejected.values()),
            "rejectedFieldReasons": dict(sorted(rejected.items())),
            "unresolvedFields": sum(f["status"] == "UNRESOLVED" for f in fields),
            "reviewReasonCounts": dict(sorted(reasons.items()))}


def postprocess(req, raw):
    started = time.perf_counter()
    types = check_versions(req)
    s = req.stage
    _check_stage(s)
    doc = check_document(req)
    built, info = _build(req, doc, types)
    if built is None and s.status == "RESPONDED":
        raise reject("NO_USABLE_SOURCE", "사용 가능한 원문이 없는데 모델 응답이 있습니다.", "SOURCE",
                     documentStatus=doc["documentStatus"])
    identity = "NOT_APPLICABLE"
    if built is not None:
        identity = "VERIFIED" if s.status == "RESPONDED" else "REBUILT"
        if s.status == "RESPONDED" and s.requestSha256 != built["requestSha256"]:
            raise reject("MODEL_REQUEST_MISMATCH", "응답의 요청 본문이 이 원문·버전·옵션으로 만든 요청과 다릅니다.", "EXTRACTION",
                         expectedRequestSha256=built["requestSha256"])
    result = None
    if s.status == "RESPONDED":
        resp = s.response
        if resp.get("status") != "completed":
            stage_state = {"status": "FAILED", "reason": "INCOMPLETE_RESPONSE",
                           "responseIncompleteReason": (resp.get("incomplete_details") or {}).get("reason")}
        else:
            try:
                result = interpret(response_text(resp), Context(built["sent"], len(built["blocks"])), types, extended=built.get("extended", False))
                stage_state = {"status": "COMPLETED", "source": "BE_STORED_RESPONSE"}
            except json.JSONDecodeError:
                stage_state = {"status": "FAILED", "reason": "INVALID_JSON"}
            except (OutputShapeError, TypeError, AttributeError, KeyError):
                stage_state = {"status": "FAILED", "reason": "INVALID_MODEL_OUTPUT_SHAPE"}
    else:
        stage_state = {"status": s.status, "reason": s.reason}
    statuses = _type_statuses(types, stage_state, result)
    status, reason = _overall(stage_state, statuses, info)
    body = {
        "extractionSchemaVersion": EXTRACTION_SCHEMA_VERSION, "requestId": req.requestId,
        "inputSha256": input_sha256(raw), "target": _target(req, doc), "versions": _versions(req),
        "requestedCandidateTypes": types, "input": info,
        "stage": dict({"inputStatus": s.status, "inputReason": s.reason, "requestIdentity": identity,
                       "requestSha256": built["requestSha256"] if built else None,
                       "responseId": (s.response or {}).get("id"), "responseStatus": (s.response or {}).get("status")},
                      **stage_state),
        "overallStatus": status, "overallReason": reason,
        "contentCheck": _content(result),
        "typeStatuses": statuses,
        "fieldCoverage": _coverage(result) if result else None,
        "documentKind": result["documentKind"] if result else None,
        "candidates": result["candidates"] if result else [],
        "rejectedOutputs": result["rejectedOutputs"] if result else [],
        "modelNotFound": result["notFound"] if result else None,
        "modelReview": result["modelReview"] if result else None,
        "nextModelRequest": _next(built) if built and s.status != "RESPONDED" else None,
        "humanReview": "PENDING", "automaticProfileAdoptionAllowed": False,
        "notes": NOTES, "timing": {},
    }
    ocr = company_trace(built["sent"] if built else [], numbered_blocks(doc), body)
    if ocr:  # only when the document has OCR blocks (task 117); other results keep their keys and hashes
        body["ocrSources"] = ocr
    if req.extractionSchemaMajor == 1:
        body['extractionSchemaVersion'] = security.SCHEMA
    seal(body)
    body["timing"] = {"totalMs": round((time.perf_counter() - started) * 1000, 1)}
    return body
