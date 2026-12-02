"""Synthetic company documents with a gold spec fixed first, and synthetic model responses built from it.

SYNTHETIC ONLY: no real contract, certificate or company. The company '주식회사 가나소프트' and every agency, number
and date are invented. Responses are hand-built JSON in the Responses API shape, not GMS output, so tests on them
check the mechanical path (pointers, parsing, checks), never extraction quality.

Documents (one per first-scope type; denominators and source positions are fixed by GOLD):
  C1 contract (HWPX, key-value table + a second reference table)      PROJECT x1
  C2 performance certificate (DOCX, one project per table row)        PROJECT x3
  C3 certificates (PDF, two certificates on two pages)                CERTIFICATION x2
"""
import copy
import hashlib
import json

from ..ingest import _blocks_sha
from ..util import sha256_text
from . import BE1_PROFILE_FIELDS_VERSIONS, EXTRACTION_SCHEMA_MAJOR, FIELD_SET_VERSION, PROMPT_VERSION

COMPANY_ID = "company-synthetic-001"
COMPANY_NAME = "주식회사 가나소프트"


def _hex(seed):
    return hashlib.sha256(seed.encode()).hexdigest()


# ---- documents ------------------------------------------------------------------------------------------------
def _hwpx_rows():
    p = lambda i, t: (f"C1-s0-P{i:03d}", "HWPX_PARAGRAPH", "TEXT",  # noqa: E731
                      {"section": "Contents/section0.xml", "paragraph": i, "page": None, "table": None, "row": None,
                       "column": None}, t)

    def cell(i, table, r, c, t):
        return (f"C1-s0-P{i:03d}-T{table}R{r}C{c}", "HWPX_PARAGRAPH", "TABLE_CELL",
                {"section": "Contents/section0.xml", "paragraph": i, "page": None, "table": table, "row": r, "column": c},
                t)
    kv = [("계약건명", "합성 공공데이터 검색 시스템 구축 용역"), ("발주기관", "합성시 정보화담당관"),
          ("계약상대자", COMPANY_NAME), ("계약금액", "금 삼억원정(₩300,000,000, 부가가치세 포함)"),
          ("계약기간", "2025. 1. 2. ~ 2025. 8. 31."), ("계약일", "2024년 12월 27일"),
          ("참여형태", "공동수급(공동이행방식) 구성원, 지분율 40%"), ("당사 지분 금액", "120,000,000원")]
    rows = [p(1, "용역 계약서"), p(2, "(합성 예시 — 실제 계약 아님)")]
    i = 3
    for r, (k, v) in enumerate(kv):
        rows += [cell(i, 1, r, 0, k), cell(i, 1, r, 1, v)]
    rows.append(p(4, "위 계약을 체결하고 계약서 2통을 작성하여 각 1통씩 보관한다."))
    rows.append(p(5, "붙임 1. 선행 사업 현황(참고)"))
    for r, (k, v) in enumerate([("사업명", "합성시 데이터 포털 1차 구축"), ("계약금액", "150,000,000원")]):
        rows += [cell(6, 2, r, 0, k), cell(6, 2, r, 1, v)]
    rows += [p(7, "2024. 12. 27."), p(8, "발주기관 합성시장 (직인 생략)")]
    return rows


def _docx_rows(unit_caption="(단위: 원)", scale=1):
    def para(i, t):
        return (f"C2-P{i:03d}", "DOCX_PARAGRAPH", "TEXT",
                {"paragraph": i, "table": None, "row": None, "column": None, "page": None}, t)

    def cell(r, c, t):
        return (f"C2-T1R{r}C{c}", "DOCX_TABLE_CELL", "TABLE_CELL",
                {"paragraph": None, "table": 1, "row": r, "column": c, "page": None}, t)
    header = ["번호", "사업명", "발주기관", "계약기간", "계약금액", "지분율", "실적인정금액", "수행상태"]
    data = [["1", "합성 민원 챗봇 고도화", "합성청", "2023.03.02~2023.11.30", 250000000, "100%", 250000000, "준공"],
            ["2", "합성 통계 분석 플랫폼 구축", "합성공단", "2024.02.01~2024.12.20", 500000000, "30%", 150000000, "수행중"],
            ["3", "합성 문서관리 유지보수", "합성연구원", "2025.01.01~2025.12.31", 80000000, "100%", 80000000, "계약"]]
    rows = [para(1, "용역 실적 증명서"), para(2, "(합성 예시 — 실제 증명서 아님)"), para(3, f"업체명: {COMPANY_NAME}"),
            para(4, unit_caption)]
    rows += [cell(0, c, t) for c, t in enumerate(header)]
    for r, line in enumerate(data, 1):
        rows += [cell(r, c, f"{v // scale:,}" if isinstance(v, int) else v) for c, v in enumerate(line)]
    rows += [para(5, "위와 같이 용역 실적을 증명합니다."), para(6, "2025년 10월 15일"), para(7, "발급기관: 합성공단 이사장")]
    return rows


def _pdf_rows():
    pages = [["정보보호 관리체계 인증서", "(합성 예시 — 실제 인증 아님)", "인증번호: 제 ISMS-SYN-2024-017 호",
              f"업체명: {COMPANY_NAME}", "인증범위: 합성 클라우드 서비스 운영", "발급일: 2024. 3. 4.",
              "유효기간: 2024. 3. 4. ~ 2027. 3. 3.", "위 업체는 정보보호 관리체계 인증 기준에 적합하므로 인증서를 발급합니다.",
              "합성인증원장"],
             ["품질경영시스템 인증서", "인증번호: QMS-SYN-0420", f"업체명: {COMPANY_NAME}", "인증규격: ISO 9001:2015",
              "최초 인증일: 2022. 6. 10.", "유효기간: 2025. 6. 10. ~ 2028. 6. 9.", "합성품질인증원"]]
    return [(f"C3-p{p}-b{b}", "PDF_BLOCK", "TEXT", {"page": p, "block": b, "bbox": [50.0, 60.0 + 20 * b, 550.0, 75.0 + 20 * b]},
             t) for p, page in enumerate(pages, 1) for b, t in enumerate(page, 1)]


def _document(key, fmt, rows, parser, status="PARSED", coverage="COMPLETE", missing=()):
    did = f"doc-{key.lower()}-synthetic"
    blocks = [{"blockId": bid, "documentId": did, "order": i, "kind": kind, "locationKind": lk, "location": loc,
               "text": t, "textSha256": sha256_text(t), "spanKey": "", "normalizedText": t}
              for i, (bid, lk, kind, loc, t) in enumerate(rows, 1)]
    sha = _blocks_sha(blocks)
    for b in blocks:
        b["spanKey"] = f"{b['blockId']}@{sha[:12]}"
    pages = sorted({b["location"].get("page") for b in blocks}, key=lambda p: (p is None, p))
    units = []
    for n, page in enumerate(pages):
        own = [b for b in blocks if b["location"].get("page") == page]
        text = "\n".join(b["text"] for b in own)
        units.append({"unitId": f"{did}-u{n}", "n": n, "page": page, "blockIds": [b["blockId"] for b in own],
                      "charCount": len(text), "text": text})
    unit_ids = [f"page:{p}" if p else "document" for p in pages]
    return {"parseSchemaVersion": "parse-local-0.1", "parseResultId": "prs-" + _hex(did)[:32], "documentId": did,
            "contentVersion": 1, "documentDomain": "COMPANY", "fileSha256": _hex("synthetic-file-" + did),
            "documentStatus": status,
            "versions": {"pipelineVersion": "synthetic", "parserVersion": parser, "segmentationVersion": "seg-v2",
                         "ocrEngineVersion": None},
            "coverage": {"state": coverage, "processedUnits": [u for u in unit_ids if u not in missing],
                         "missingUnits": list(missing),
                         "reasons": [{"code": "SYNTHETIC_UNREAD", "units": list(missing)}] if missing else []},
            "blocks": blocks, "units": units, "blocksSha256": sha, "warnings": [],
            "extensions": {"parseApi": {"format": {"detected": fmt}}, "synthetic": True}}


def documents():
    return {"C1": _document("C1", "HWPX", _hwpx_rows(), "python-hwpx-synthetic"),
            "C2": _document("C2", "DOCX", _docx_rows(), "docling-synthetic"),
            "C3": _document("C3", "PDF", _pdf_rows(), "pymupdf-synthetic")}


def c2_thousand_won():
    """C2 with '(단위: 천원)' and cell numbers in thousands: amounts must stay unresolved, never multiplied."""
    return _document("C2K", "DOCX", _docx_rows("(단위: 천원)", 1000), "docling-synthetic")


DOCUMENT_TYPE = {"C1": "PROJECT_EVIDENCE", "C2": "PROJECT_EVIDENCE", "C2K": "PROJECT_EVIDENCE", "C3": "CERTIFICATE"}

# ---- gold spec: (field, value, blockId, source text inside the block) -----------------------------------------
GOLD = {
    "C1": {"documentKind": ("CONTRACT", "C1-s0-P001", "용역 계약서"), "candidates": [
        {"type": "PROJECT", "fields": {
            "projectName": ("합성 공공데이터 검색 시스템 구축 용역", "C1-s0-P003-T1R0C1", "합성 공공데이터 검색 시스템 구축 용역"),
            "client": ("합성시 정보화담당관", "C1-s0-P003-T1R1C1", "합성시 정보화담당관"),
            "contractorName": (COMPANY_NAME, "C1-s0-P003-T1R2C1", COMPANY_NAME),
            "totalAmount": (300000000, "C1-s0-P003-T1R3C1", "금 삼억원정(₩300,000,000"),
            "periodStart": ("2025-01-02", "C1-s0-P003-T1R4C1", "2025. 1. 2."),
            "periodEnd": ("2025-08-31", "C1-s0-P003-T1R4C1", "2025. 8. 31."),
            "contractDate": ("2024-12-27", "C1-s0-P003-T1R5C1", "2024년 12월 27일"),
            "partyRole": ("JOINT_MEMBER", "C1-s0-P003-T1R6C1", "공동수급(공동이행방식) 구성원"),
            "shareRate": (40.0, "C1-s0-P003-T1R6C1", "40%"),
            "shareAmount": (120000000, "C1-s0-P003-T1R7C1", "120,000,000원"),
            "performanceStatus": ("CONTRACTED", "C1-s0-P004", "계약을 체결"),
        }}]},
    "C2": {"documentKind": ("PERFORMANCE_CERTIFICATE", "C2-P001", "용역 실적 증명서"), "candidates": [
        {"type": "PROJECT", "fields": {
            "projectName": ("합성 민원 챗봇 고도화", "C2-T1R1C1", "합성 민원 챗봇 고도화"),
            "client": ("합성청", "C2-T1R1C2", "합성청"),
            "periodStart": ("2023-03-02", "C2-T1R1C3", "2023.03.02"), "periodEnd": ("2023-11-30", "C2-T1R1C3", "2023.11.30"),
            "totalAmount": (250000000, "C2-T1R1C4", "250,000,000"), "shareRate": (100.0, "C2-T1R1C5", "100%"),
            "shareAmount": (250000000, "C2-T1R1C6", "250,000,000"),
            "performanceStatus": ("COMPLETED", "C2-T1R1C7", "준공")}},
        {"type": "PROJECT", "fields": {
            "projectName": ("합성 통계 분석 플랫폼 구축", "C2-T1R2C1", "합성 통계 분석 플랫폼 구축"),
            "client": ("합성공단", "C2-T1R2C2", "합성공단"),
            "periodStart": ("2024-02-01", "C2-T1R2C3", "2024.02.01"), "periodEnd": ("2024-12-20", "C2-T1R2C3", "2024.12.20"),
            "totalAmount": (500000000, "C2-T1R2C4", "500,000,000"), "shareRate": (30.0, "C2-T1R2C5", "30%"),
            "shareAmount": (150000000, "C2-T1R2C6", "150,000,000"),
            "performanceStatus": ("IN_PROGRESS", "C2-T1R2C7", "수행중")}},
        {"type": "PROJECT", "fields": {
            "projectName": ("합성 문서관리 유지보수", "C2-T1R3C1", "합성 문서관리 유지보수"),
            "client": ("합성연구원", "C2-T1R3C2", "합성연구원"),
            "periodStart": ("2025-01-01", "C2-T1R3C3", "2025.01.01"), "periodEnd": ("2025-12-31", "C2-T1R3C3", "2025.12.31"),
            "totalAmount": (80000000, "C2-T1R3C4", "80,000,000"), "shareRate": (100.0, "C2-T1R3C5", "100%"),
            "shareAmount": (80000000, "C2-T1R3C6", "80,000,000"),
            "performanceStatus": ("CONTRACTED", "C2-T1R3C7", "계약")}}]},
    "C3": {"documentKind": ("CERTIFICATE", "C3-p1-b1", "인증서"), "candidates": [
        {"type": "CERTIFICATION", "fields": {
            "certificationName": ("정보보호 관리체계 인증서", "C3-p1-b1", "정보보호 관리체계 인증서"),
            "certificationNo": ("ISMS-SYN-2024-017", "C3-p1-b3", "ISMS-SYN-2024-017"),
            "holderName": (COMPANY_NAME, "C3-p1-b4", COMPANY_NAME),
            "issueDate": ("2024-03-04", "C3-p1-b6", "2024. 3. 4."),
            "validFrom": ("2024-03-04", "C3-p1-b7", "2024. 3. 4."), "validUntil": ("2027-03-03", "C3-p1-b7", "2027. 3. 3."),
            "issuer": ("합성인증원장", "C3-p1-b9", "합성인증원장")}},
        {"type": "CERTIFICATION", "fields": {
            "certificationName": ("품질경영시스템 인증서", "C3-p2-b1", "품질경영시스템 인증서"),
            "certificationNo": ("QMS-SYN-0420", "C3-p2-b2", "QMS-SYN-0420"),
            "holderName": (COMPANY_NAME, "C3-p2-b3", COMPANY_NAME),
            "issueDate": ("2022-06-10", "C3-p2-b5", "2022. 6. 10."),
            "validFrom": ("2025-06-10", "C3-p2-b6", "2025. 6. 10."), "validUntil": ("2028-06-09", "C3-p2-b6", "2028. 6. 9."),
            "issuer": ("합성품질인증원", "C3-p2-b7", "합성품질인증원")}}]},
}


def _thousand(gold):
    """C2K: same positions; amount cells hold thousands, so the expected value is None (UNRESOLVED), not x1000."""
    out = copy.deepcopy(gold)
    for c in out["candidates"]:
        for k in ("totalAmount", "shareAmount"):
            v, bid, _ = c["fields"][k]
            c["fields"][k] = (None, bid, f"{v // 1000:,}")
    return out


GOLD["C2K"] = _thousand(GOLD["C2"])
ENUM_FIELDS = ("partyRole", "performanceStatus")


def block_index(doc):
    """blockId -> [n] as the prompt numbers them (all synthetic blocks are non-empty)."""
    return {b["blockId"]: i for i, b in enumerate(doc["blocks"])}


def model_output(key, doc=None):
    """Synthetic 'perfect' model output for document ``key`` built from GOLD (text + src only)."""
    doc = doc or documents()[key]
    idx = block_index(doc)
    gold = GOLD[key]
    kind, kb, kt = gold["documentKind"]
    out = {"documentKind": {"value": kind, "text": kt, "src": idx[kb]}, "candidates": [], "notFound": [], "review": []}
    for c in gold["candidates"]:
        fields = {}
        for name, (value, bid, text) in c["fields"].items():
            fields[name] = {"text": text, "src": idx[bid]}
            if name in ENUM_FIELDS:
                fields[name]["value"] = value
        out["candidates"].append({"type": c["type"], "fields": fields, "review": []})
    return out


def model_response(payload, rid="resp_synthetic_company", status="completed", incomplete=None):
    text = payload if isinstance(payload, str) else json.dumps(payload, ensure_ascii=False)
    resp = {"id": rid, "object": "response", "status": status, "model": "gpt-6.1-sol",
            "output": [{"type": "message", "content": [{"type": "output_text", "text": text}]}],
            "usage": {"input_tokens": 0, "output_tokens": 0, "_synthetic": True}}
    if incomplete:
        resp["incomplete_details"] = {"reason": incomplete}
    return resp


def request(key, doc=None, types=None, request_id=None, options=None, stage=None):
    """Prepare/postprocess request body for synthetic document ``key``."""
    doc = doc or (c2_thousand_won() if key == "C2K" else documents()[key])
    doc_type = DOCUMENT_TYPE[key]
    body = {"requestId": request_id or f"ce-syn-{key.lower()}", "extractionSchemaMajor": EXTRACTION_SCHEMA_MAJOR,
            "target": {"companyId": COMPANY_ID, "documentId": doc["documentId"], "contentVersion": doc["contentVersion"],
                       "parseResultId": doc["parseResultId"], "fileSha256": doc["fileSha256"], "documentType": doc_type},
            "requestedCandidateTypes": types or (["CERTIFICATION"] if doc_type == "CERTIFICATE" else ["PROJECT"]),
            "versions": {"fieldSetVersion": FIELD_SET_VERSION, "promptVersion": PROMPT_VERSION,
                         "profileFieldsVersion": BE1_PROFILE_FIELDS_VERSIONS[0]},
            "parsedDocument": doc, "options": options or {}}
    if stage is not None:
        body["stage"] = stage
    return body


def responded(payload, request_sha, **kw):
    return {"status": "RESPONDED", "requestSha256": request_sha, "response": model_response(payload, **kw)}


def clone(obj):
    return copy.deepcopy(obj)
