"""Synthetic fixtures in the common ParsedDocument shape (parse-local-0.1). No real notice or company text.

Notice SYN: a PDF (4 pages: overview, eligibility, evaluation, submission + contract) and an HWPX task
order (page null). The stage responses below are hand-written synthetic model outputs, not GMS results.
"""
import copy
import json

from notice_ai.ingest import _blocks_sha
from notice_ai.prompts import profile as load_profile
from notice_ai.util import sha256_text

PDF_PAGES = [
    ["1. 사업개요", "가. 사업명: 합성 데이터 플랫폼 구축", "나. 사업기간: 계약일로부터 6개월", "- 1 -"],
    ["2. 입찰 참가자격",
     "가. 「소프트웨어 진흥법」에 따른 소프트웨어사업자로 등록한 자",
     "나. 공고일 기준 최근 3년 이내 유사 사업 실적이 1건 이상 있거나, 정보보호 관리체계 인증을 보유한 자",
     "다. 공동수급 시 구성원 모두 위 가목 자격을 갖추어야 함(공동이행방식, 2개사 이내 허용)",
     "라. 부정당업자 제재 기간 중인 자는 참가할 수 없음", "- 2 -"],
    ["3. 평가 방법", "배점", "기술평가", "(70)", "사업 이해도", "30", "수행 방법론", "40", "가격평가", "(30)",
     "입찰가격", "30", "합계", "100", "- 3 -"],
    ["4. 제출서류", "1) 입찰참가신청서 1부", "2) 공동수급협정서 1부(공동수급 시)", "5. 계약조건",
     "가. 계약 체결 후 7일 이내 착수계를 제출하여야 함", "나. 과업 완료 시 결과보고서를 제출하여야 함", "- 4 -"],
]
HWPX_PARAS = ["1. 과업 내용", "가. 공공 데이터 수집 기능 구축", "나. 의미 기반 검색 기능 구축",
              "2. 산출물", "가. 착수보고서", "나. 완료보고서"]
TITLE = "합성 데이터 플랫폼 구축(합성 예시)"


def _finish(doc):
    sha = _blocks_sha(doc["blocks"])
    doc["blocksSha256"] = sha
    for b in doc["blocks"]:
        b["textSha256"] = sha256_text(b["text"])
        b["spanKey"] = f"{b['blockId']}@{sha[:12]}"
    return doc


def _parsed(document_id, fmt, rows, location_kind, parser):
    blocks = [{"blockId": bid, "documentId": document_id, "order": i, "kind": "TEXT", "locationKind": location_kind,
               "location": loc, "text": text} for i, (bid, loc, text) in enumerate(rows, 1)]
    return _finish({
        "parseSchemaVersion": "parse-local-0.1", "parseResultId": f"prs-{document_id}-1", "documentId": document_id,
        "contentVersion": 1, "documentDomain": "NOTICE", "fileSha256": sha256_text(f"synthetic-file-{document_id}"),
        "documentStatus": "PARSED",
        "versions": {"pipelineVersion": "synthetic", "parserVersion": parser, "segmentationVersion": "seg-v2",
                     "ocrEngineVersion": None},
        "coverage": {"state": "COMPLETE", "processedUnits": [], "missingUnits": [], "reasons": []},
        "blocks": blocks, "units": [], "warnings": [], "format": fmt,
    })


def parsed_documents():
    pdf = [(f"SYNA-p{p}-b{b}", {"page": p, "block": b, "bbox": [0, 0, 1, 1]}, t)
           for p, page in enumerate(PDF_PAGES, 1) for b, t in enumerate(page, 1)]
    hwpx = [(f"SYNB-section0-P{i:04d}", {"section": "Contents/section0.xml", "paragraph": i, "table": None,
                                          "page": None}, t) for i, t in enumerate(HWPX_PARAS, 1)]
    return [_parsed("SYNA", "PDF", pdf, "PDF_PAGE_BLOCK", "pymupdf-blocks-1"),
            _parsed("SYNB", "HWPX", hwpx, "HWPX_PARAGRAPH", "hwpx-xml-1")]


def manifest_doc(d):
    return {"documentId": d["documentId"], "contentVersion": d["contentVersion"], "parseResultId": d["parseResultId"],
            "format": d["format"], "fileSha256": d["fileSha256"], "parserVersion": d["versions"]["parserVersion"],
            "documentStatus": d["documentStatus"], "blocksSha256": d["blocksSha256"], "blockCount": len(d["blocks"])}


def model_response(payload, rid="resp_synthetic", status="completed"):
    text = payload if isinstance(payload, str) else json.dumps(payload, ensure_ascii=False)
    return {"id": rid, "object": "response", "status": status, "model": "gpt-6.1-sol",
            "output": [{"type": "message", "content": [{"type": "output_text", "text": text}]}],
            "usage": {"input_tokens": 0, "output_tokens": 0, "_synthetic": True}}


# Units (seg-v2): 0 = PDF p1, 1 = PDF p2, 2 = PDF p3, 3 = PDF p4, 4 = HWPX (one page-null unit).
STAGE1 = {"items": [["O", 0, 0], ["E", 1, 1], ["V", 2, 2], ["S", 3, 3], ["D", 3, 3], ["T", 4, 4], ["D", 4, 4]],
          "review": [1]}
E = "SYNA-p2-b"
STAGE2 = {
    "nodes": [
        {"id": "n1", "kind": "LOGICAL", "op": "AND", "children": ["n2", "n3", "n6", "n7"], "appliesWhen": None,
         "subjectRole": "ANY", "ruleType": None, "condition": None, "referenceTime": None, "sourceBlockIds": [],
         "reviewRequired": False},
        {"id": "n2", "kind": "CONDITION", "op": None, "children": [], "appliesWhen": None, "subjectRole": "ANY",
         "ruleType": "PARTICIPATION_ELIGIBILITY", "condition": "소프트웨어사업자 등록", "referenceTime": None,
         "sourceBlockIds": [E + "2"], "reviewRequired": False},
        {"id": "n3", "kind": "LOGICAL", "op": "OR", "children": ["n4", "n5"], "appliesWhen": None, "subjectRole": "ANY",
         "ruleType": None, "condition": None, "referenceTime": None, "sourceBlockIds": [E + "3"],
         "reviewRequired": False},
        {"id": "n4", "kind": "CONDITION", "op": None, "children": [], "appliesWhen": None, "subjectRole": "ANY",
         "ruleType": "PARTICIPATION_ELIGIBILITY", "condition": "최근 3년 이내 유사 사업 실적 1건 이상",
         "referenceTime": "공고일 기준 최근 3년", "sourceBlockIds": [E + "3"], "reviewRequired": False},
        {"id": "n5", "kind": "CONDITION", "op": None, "children": [], "appliesWhen": None, "subjectRole": "ANY",
         "ruleType": "PARTICIPATION_ELIGIBILITY", "condition": "정보보호 관리체계 인증 보유", "referenceTime": None,
         "sourceBlockIds": [E + "3"], "reviewRequired": False},
        {"id": "n6", "kind": "LOGICAL", "op": "AND", "children": ["n8"], "appliesWhen": "공동수급 시",
         "subjectRole": "CONSORTIUM", "ruleType": None, "condition": None, "referenceTime": None,
         "sourceBlockIds": [E + "4"], "reviewRequired": False},
        {"id": "n8", "kind": "CONDITION", "op": None, "children": [], "appliesWhen": None,
         "subjectRole": "PARTICIPANT_ORGANIZATION", "ruleType": "CONSORTIUM_CONDITION",
         "condition": "구성원 모두 소프트웨어사업자 자격 보유", "referenceTime": None, "sourceBlockIds": [E + "4"],
         "reviewRequired": False},
        {"id": "n7", "kind": "LOGICAL", "op": "NOT", "children": ["n9"], "appliesWhen": None, "subjectRole": "ANY",
         "ruleType": None, "condition": None, "referenceTime": None, "sourceBlockIds": [E + "5"],
         "reviewRequired": False},
        {"id": "n9", "kind": "CONDITION", "op": None, "children": [], "appliesWhen": None, "subjectRole": "ANY",
         "ruleType": "PARTICIPATION_ELIGIBILITY", "condition": "부정당업자 제재 기간 중", "referenceTime": None,
         "sourceBlockIds": [E + "5"], "reviewRequired": False},
    ],
    "rootId": "n1",
    "summary": {"text": "합성 데이터 플랫폼 구축 사업 공고", "sourceUnitIds": [0]},
    "issues": [],
}


def request(scope="FULL", stage1=None, stage2=None, profile="v3", docs=None, request_id="pp-syn-1"):
    docs = docs or parsed_documents()
    prof = load_profile(profile)
    blocks = [{k: b[k] for k in ("blockId", "documentId", "order", "kind", "location", "text", "textSha256",
                                  "spanKey")} for d in docs for b in d["blocks"]]
    return {
        "requestId": request_id, "postprocessSchemaMajor": 0, "noticeVersionId": "nv-synthetic",
        "structuringAttemptId": "attempt-synthetic-1",
        "extraction": {"profile": profile, "schemaVersion": "notice-structure-0.1",
                       "segmentationVersion": prof["segmentation"], "stage1PromptVersion": prof["stage1PromptVersion"],
                       "stage2PromptVersion": prof["stage2PromptVersion"]},
        "requestedAreas": prof["stage1Areas"], "sourceScope": scope,
        "sourceManifest": {"title": TITLE, "documents": [manifest_doc(d) for d in docs]},
        "blocks": blocks,
        "stages": {"stage1": stage1 or {"status": "NOT_EXECUTED", "reason": "NOT_CALLED_YET"},
                   "stage2": stage2 or {"status": "NOT_EXECUTED", "reason": "NOT_CALLED_YET"}},
    }


def responded(payload, request_sha, **kw):
    return {"status": "RESPONDED", "requestSha256": request_sha, "response": model_response(payload, **kw)}


def clone(obj):
    return copy.deepcopy(obj)


def as_secure(raw):
    """Upgrade a synthetic request to the deployed major2 RI contract; original fixture defaults stay unchanged."""
    raw["postprocessSchemaMajor"] = 2
    raw["requestedInputs"] = [dict(inputKey="PARSE:" + d["parseResultId"], inputKind="DOCUMENT",
        documentId=d["documentId"], contentVersion=d["contentVersion"], parseResultId=d["parseResultId"],
        contentFingerprint=d["fileSha256"], requiredAreas=raw["requestedAreas"], scopeVersion="ALL_PARSED_BLOCKS/v1")
        for d in raw["sourceManifest"]["documents"]]
    return raw


def secure_request(**kwargs):
    kwargs.setdefault("profile", "v4.2")
    return as_secure(request(**kwargs))


def mixed_notice():
    docs = parsed_documents()
    pii = "전화: 010-0000-0000 이메일: synthetic.person@example.invalid 주민번호: 900101-1234567"
    for doc in docs:
        for block in doc["blocks"]:
            if block["blockId"] in ("SYNA-p1-b2", "SYNA-p2-b3", "SYNA-p3-b5", "SYNA-p4-b2", "SYNB-section0-P0002"):
                block["text"] += " " + pii
        _finish(doc)
    return secure_request(docs=docs)
