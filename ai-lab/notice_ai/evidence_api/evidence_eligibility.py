"""BE2 009 storage eligibility. Never normalise or rewrite source text or hashes."""
from .errors import reject

VERSION = "be2-009-btrim-1"


def is_storable(text):
    """PostgreSQL default btrim: exclude None/empty/U+0020-only, not other whitespace."""
    if text is None:
        return False
    if not isinstance(text, str):
        raise TypeError("Evidence source text must be string or None")
    return text.strip(" ") != ""


def apply(req, body):
    """Filter v2 output evidence/references before metadata checks and sealing.

    P/blocks, coverage, source hashes and model request bytes stay unchanged.
    Unknown sources are not silently classified as whitespace.
    """
    excluded_blocks = {b.blockId for b in req.blocks if not is_storable(b.text)}
    excluded = {key for key, span in body["evidence"].items()
                if span["blockId"] in excluded_blocks}
    body["evidence"] = {key: span for key, span in body["evidence"].items()
                        if key not in excluded}

    def visit(value):
        if isinstance(value, list):
            return [visit(row) for row in value
                    if not (isinstance(row, dict) and row.get("spanKey") in excluded)]
        if not isinstance(value, dict):
            return value
        result = {}
        for key, item in value.items():
            if key in ("evidenceKeys", "equivalentEvidenceKeys", "spanKeys", "alsoAppearsAt") and isinstance(item, list):
                result[key] = [ref for ref in item if ref not in excluded]
            elif key in ("blockIds", "sourceBlockIds") and isinstance(item, list):
                result[key] = [ref for ref in item if ref not in excluded_blocks]
            else:
                result[key] = visit(item)
        return result

    for section in ("items", "eligibilityTree", "evaluationPoints", "submissionDocuments", "evidence"):
        body[section] = visit(body.get(section))
    for item in body["items"]:
        if not item["evidenceKeys"]:
            raise reject("EVIDENCE_MISSING", "선택 항목에 009 저장 대상인 원문 근거가 없습니다.", "EVIDENCE",
                         itemKey=item["itemKey"], reason="SOURCE_BLOCK_NOT_STORABLE")
    if "ocrSources" in body:
        from ..integration_api.ocr.trace import notice_trace
        body["ocrSources"] = notice_trace([b.model_dump() for b in req.blocks], body)
    body["versions"]["evidenceEligibilityVersion"] = VERSION
