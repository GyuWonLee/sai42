"""Which parts of a prepare / post-processing result rest on OCR text (pure; used by evidence_api and
company_extraction). Added to a result only when its input has OCR blocks, so results without OCR keep their
exact shape and hashes.

The trace is a pointer list, not a decision: nothing is rejected, downgraded or confirmed here, and a consumer that
ignores ``ocrSources`` sees the same values as before. Whether OCR-based values may be stored or adopted is a BE /
team policy (006/022) that is not decided by this flag.
"""
from . import is_ocr_location
from .review import OCR_REVIEW_RULES_VERSION, reasons

ID_KEYS = ("itemKey", "candidateId", "nodeId", "id", "pointKey")
NOTE = ("OCR 블록을 근거로 한 위치 목록이다. 값 채택·저장 차단을 구현한 것이 아니며 BE·팀 정책 전까지 사람 확인 표시로만 쓴다. "
        "reviewReasons는 OCR 원문 패턴(금액·기간·번호·부정어·기호)이며 판정이 아니다.")


def ocr_blocks(blocks):
    """{blockId: review reasons} of blocks whose location says source OCR. blocks: dicts with location, text."""
    return {b["blockId"]: reasons(b["text"]) for b in blocks if is_ocr_location(b.get("location"))}


def _walk(obj, hits, path, owner, out):
    if isinstance(obj, dict):
        owner = next((obj[k] for k in ID_KEYS if isinstance(obj.get(k), str)), owner)
        found = hits(obj)
        if found:
            out.append({"path": path or "$", "owner": owner, "refs": found})
        for k, v in obj.items():
            _walk(v, hits, f"{path}.{k}" if path else k, owner, out)
    elif isinstance(obj, list):
        for i, v in enumerate(obj):
            _walk(v, hits, f"{path}[{i}]", owner, out)


def references(result, hits, skip=("evidence", "ocrSources", "nextModelRequest", "modelRequest", "notes")):
    out = []
    for k, v in result.items():
        if k not in skip:
            _walk(v, hits, k, None, out)
    return out


def notice_trace(input_blocks, result):
    """Post-processing result of a notice: OCR input blocks, evidence keys built from them and every result part
    (items, tree nodes, points, lists) whose evidenceKeys include one."""
    blocks = ocr_blocks(input_blocks)
    if not blocks:
        return None
    ev = {k: e["blockId"] for k, e in (result.get("evidence") or {}).items() if e.get("blockId") in blocks}
    refs = references(result, lambda d: [k for k in d.get("evidenceKeys") or [] if k in ev]
                      if isinstance(d.get("evidenceKeys"), list) else [])
    used = set(ev.values())
    return {"reviewRulesVersion": OCR_REVIEW_RULES_VERSION, "inputBlocks": blocks,
            "evidence": {k: {"blockId": b, "reviewReasons": blocks[b]} for k, b in sorted(ev.items())},
            "referencedBy": refs, "inputBlocksWithoutEvidence": [b for b in blocks if b not in used],
            "note": NOTE}


def company_trace(sent_blocks, all_blocks, result=None):
    """Company prepare / post-processing: OCR blocks in the model input (sent / cut) and the candidate fields
    whose evidence block is one of them."""
    blocks = ocr_blocks(all_blocks)
    if not blocks:
        return None
    sent = [b["blockId"] for b in sent_blocks if b["blockId"] in blocks]
    out = {"reviewRulesVersion": OCR_REVIEW_RULES_VERSION, "inputBlocks": blocks, "sentBlockIds": sent,
           "notSentBlockIds": [b for b in blocks if b not in set(sent)], "note": NOTE}
    if result is not None:
        def hits(d):
            e = d.get("evidence")
            return [e["blockId"]] if isinstance(e, dict) and e.get("blockId") in blocks else []
        out["referencedBy"] = references(result, hits)
    return out
