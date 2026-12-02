"""Checks of the request against its own ParsedDocument, and the numbered block view the prompt is built from.

The ParsedDocument is the BE trust boundary: AI checks internal consistency (block text vs textSha256, all blocks vs
blocksSha256, spanKey, order, status) and the correlation fields, never the BE database.
"""
from ..evidence_api.errors import reject
from ..ingest import _blocks_sha
from ..integration_api.textnorm import projection_text
from ..util import sha256_text
from . import BE1_PROFILE_FIELDS_VERSIONS, EXTRACTION_SCHEMA_MAJOR, FIELD_SET_VERSION, PROMPT_VERSION
from .fields import DOCUMENT_TYPES

USABLE = ("PARSED", "PARTIAL")


def check_versions(req):
    from .security import PROMPT as SECURE_PROMPT
    from .fields import EXTENDED_FIELD_SET, EXTENDED_PROMPT
    secure = req.extractionSchemaMajor == 1
    extended = secure and req.versions.fieldSetVersion == EXTENDED_FIELD_SET
    if req.extractionSchemaMajor not in (EXTRACTION_SCHEMA_MAJOR, 1):
        raise reject("EXTRACTION_SCHEMA_UNSUPPORTED", "지원하지 않는 기업 추출 요청 주 버전입니다.", "VALIDATION",
                     requested=req.extractionSchemaMajor, supported=[EXTRACTION_SCHEMA_MAJOR])
    v = req.versions
    wrong = {}
    if v.fieldSetVersion not in ((FIELD_SET_VERSION, EXTENDED_FIELD_SET) if secure else (FIELD_SET_VERSION,)):
        wrong["fieldSetVersion"] = {"requested": v.fieldSetVersion,
                                    "supported": [FIELD_SET_VERSION, EXTENDED_FIELD_SET] if secure else [FIELD_SET_VERSION]}
    expected_prompt = EXTENDED_PROMPT if extended else SECURE_PROMPT if secure else PROMPT_VERSION
    if v.promptVersion != expected_prompt:
        wrong["promptVersion"] = {"requested": v.promptVersion, "supported": [expected_prompt]}
    if v.profileFieldsVersion not in BE1_PROFILE_FIELDS_VERSIONS:
        wrong["profileFieldsVersion"] = {"requested": v.profileFieldsVersion,
                                         "supported": list(BE1_PROFILE_FIELDS_VERSIONS)}
    if wrong:
        raise reject("EXTRACTION_VERSION_UNSUPPORTED", "항목·프롬프트·BE1 사전 버전이 이 서버의 고정 버전과 다릅니다.",
                     "VALIDATION", fields=wrong)
    doc_type = req.target.documentType
    if doc_type not in DOCUMENT_TYPES:
        raise reject("DOCUMENT_TYPE_UNSUPPORTED", "이 버전은 PROJECT_EVIDENCE·CERTIFICATE 문서만 추출합니다.", "VALIDATION",
                     documentType=doc_type, supported=sorted(DOCUMENT_TYPES))
    types = req.requestedCandidateTypes
    if len(set(types)) != len(types):
        raise reject("DUPLICATE_CANDIDATE_TYPE", "requestedCandidateTypes에 같은 유형이 두 번 있습니다.", "VALIDATION")
    extra = [t for t in types if t not in DOCUMENT_TYPES[doc_type]]
    if extra:
        raise reject("CANDIDATE_TYPE_NOT_FOR_DOCUMENT", "이 문서 유형에서 추출하지 않는 후보 유형입니다.", "VALIDATION",
                     documentType=doc_type, requested=extra, supported=list(DOCUMENT_TYPES[doc_type]))
    return sorted(types)


def check_document(req):
    """Correlation and hash checks; returns the ParsedDocument as a dict."""
    doc = req.parsedDocument.model_dump()
    t = req.target
    did = doc["documentId"]
    if doc["documentDomain"] != "COMPANY":
        raise reject("DOCUMENT_DOMAIN_MISMATCH", "기업 추출에는 COMPANY 문서만 넣습니다.", "SOURCE", documentId=did)
    if t.documentId != did:
        raise reject("DOCUMENT_ID_MISMATCH", "target.documentId가 파싱 결과와 다릅니다.", "SOURCE", documentId=did)
    if t.contentVersion != doc["contentVersion"] or t.parseResultId != doc["parseResultId"]:
        raise reject("SOURCE_VERSION_MISMATCH", "target의 contentVersion·parseResultId가 파싱 결과와 다릅니다.", "SOURCE",
                     documentId=did)
    if t.fileSha256 != doc["fileSha256"]:
        raise reject("FILE_HASH_MISMATCH", "target.fileSha256이 파싱 결과의 파일 해시와 다릅니다.", "SOURCE", documentId=did)
    blocks = doc["blocks"]
    if [b["order"] for b in blocks] != list(range(1, len(blocks) + 1)):
        raise reject("BLOCK_ORDER_INVALID", "블록 order가 1부터 연속이 아닙니다.", "SOURCE", documentId=did)
    for b in blocks:
        if b["documentId"] != did:
            raise reject("BLOCK_DOCUMENT_MISMATCH", "다른 문서의 블록이 섞여 있습니다.", "SOURCE", blockId=b["blockId"])
        if sha256_text(b["text"]) != b["textSha256"]:
            raise reject("BLOCK_TEXT_HASH_MISMATCH", "블록 원문과 textSha256이 다릅니다.", "SOURCE", blockId=b["blockId"])
    if len({b["blockId"] for b in blocks}) != len(blocks):
        raise reject("DUPLICATE_BLOCK_ID", "같은 blockId가 두 번 있습니다.", "SOURCE", documentId=did)
    if blocks:
        if _blocks_sha(blocks) != doc["blocksSha256"]:
            raise reject("BLOCKS_HASH_MISMATCH", "블록으로 계산한 blocksSha256이 문서 값과 다릅니다.", "SOURCE", documentId=did)
        bad = [b["blockId"] for b in blocks if b["spanKey"] != f"{b['blockId']}@{doc['blocksSha256'][:12]}"]
        if bad:
            raise reject("SPAN_KEY_MISMATCH", "spanKey가 blockId@blocksSha256 앞 12자와 다릅니다.", "SOURCE",
                         blockId=bad[0], count=len(bad))
    if bool(blocks) != (doc["documentStatus"] in USABLE):
        raise reject("DOCUMENT_STATUS_INCONSISTENT", "문서 상태와 블록 유무가 맞지 않습니다.", "SOURCE", documentId=did,
                     documentStatus=doc["documentStatus"])
    return doc


def _table_key(loc):
    """(section, table) for table cells; None for anything else."""
    if loc.get("row") is None or loc.get("column") is None:
        return None
    return (loc.get("section"), loc.get("table"))


def numbered_blocks(doc):
    """Blocks in order with the [n] number and projected text; blocks empty after projection are skipped."""
    out = []
    for b in doc["blocks"]:
        text = projection_text(b["text"])
        if not text:
            continue
        loc = b["location"] or {}
        out.append({"n": len(out), "blockId": b["blockId"], "spanKey": b["spanKey"], "kind": b["kind"],
                    "locationKind": b["locationKind"], "location": loc, "raw": b["text"], "rawSha256": b["textSha256"],
                    "text": text, "table": _table_key(loc), "row": loc.get("row"), "column": loc.get("column")})
    return out
