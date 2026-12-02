"""Assemble a ParsedDocument (parse-local-0.1, validated by ``parse_api.models.ParsedDocument``) from parser rows.

The common fields keep task 100's meaning with one documented extension: a unit that was read but whose content is
known to be incomplete (large embedded image, unrecoverable characters) is listed in ``processedUnits`` *and*
``missingUnits``; ``coverage.reasons`` says why. What the parsers add beyond the common fields lives in the typed
namespace ``extensions.integration`` (models.IntegrationExtension); task 100's ``extensions.parseApi`` keys are
kept so ``parse_api.service.parse_identity`` and existing readers work unchanged.

Pure Python: imported by the parser child (task-102 env) and by the API process (task-101 env).
"""
from collections import OrderedDict

from ... import segment as seg
from ...ingest import _blocks_sha
from ...util import sha256_text
from ...parse_api import PARSE_SCHEMA_VERSION
from ...parse_api.parser import _segment
from .. import INTEGRATION_EXT_VERSION, PARSE_PIPELINE_VERSION, policy
from ..textnorm import NORMALIZATION_VERSION, PROJECTION_TEXT_POLICY, char_issues, normalize

PARSED, PARTIAL, NO_TEXT, UNSUPPORTED, FAILED = "PARSED", "PARTIAL", "NO_TEXT", "UNSUPPORTED_FORMAT", "PARSE_FAILED"

LOCATION_SPEC = {
    "PDF_BLOCK": "page: 1-based page; block: 1-based index among all PyMuPDF text blocks of the page (empty blocks "
                 "counted, as ingest); bbox: [x0, y0, x1, y1] PDF points, origin top-left",
    "HWPX_PARAGRAPH": "section: zip member; paragraph: 1-based index among all <hp:p> of the section in document "
                      "order (nested table paragraphs included, same numbering as ingest); table: 1-based table "
                      "index in the section or null; row/column: 0-based hp:cellAddr of the enclosing cell or null; "
                      "page: null",
    "DOCX_PARAGRAPH": "paragraph: 1-based index among body <w:p> (python-docx order) or null when Docling's text could "
                      "not be matched exactly (warning DOCX_PARAGRAPH_NOT_LINKED); table/row/column: null; page: null",
    "DOCX_TABLE_CELL": "table: 1-based index among body <w:tbl> or null when not matched; row/column: 0-based start "
                       "cell of Docling's table grid; paragraph: null; page: null",
    "PDF_OCR_LINE": "optional OCR (off by default). page: 1-based page; line: 1-based OCR line of the page; bbox: "
                    "[x0, y0, x1, y1] PDF points of the unrotated page, origin top-left (same as PDF_BLOCK); "
                    "bboxUnit pt; source OCR",
    "IMAGE_OCR_LINE": "optional OCR (off by default). page: 1 (the image); line: 1-based OCR line; bbox: [x0, y0, x1, "
                      "y1] pixels of the decoded image, origin top-left, EXIF orientation not applied; bboxUnit px; "
                      "source OCR",
}

MESSAGES = {
    "CONTROL_CHARACTERS_IN_TEXT": "원문 text에 제어문자가 있습니다. text는 그대로 두고 normalizedText와 후처리 입력(projection)에서만 공백으로 바꿨습니다.",
    "UNRECOVERABLE_CHARACTERS": "U+FFFD(복원 불가 문자)가 있습니다. 원래 글자를 추정하지 않았고 해당 단위는 일부만 읽은 것으로 표시합니다.",
    "PRIVATE_USE_CHARACTERS": "사용자 정의 영역 문자가 있습니다(글꼴 전용 기호 가능). 의미를 확인하지 않았습니다.",
    "LARGE_IMAGE_NOT_READ": "쪽 면적 기준 큰 그림을 읽지 않았습니다(OCR 꺼짐). 그림 속 글자가 있을 수 있어 일부만 읽은 것으로 표시합니다.",
    "SMALL_IMAGES_NOT_READ": "작은 그림(로고·도장 등 추정)을 읽지 않았습니다(OCR 꺼짐). 내용 확인은 하지 않았습니다.",
    "IMAGE_SIZE_UNKNOWN": "크기를 알 수 없는 그림이 있어 읽지 않은 내용이 있을 수 있습니다.",
}


def warning(code, units, message=None):
    return {"code": code, "units": list(units), "message": message or MESSAGES[code]}


class Coverage:
    """Collects unit outcomes. unread: nothing read from the unit. partial: read, content known incomplete."""

    def __init__(self):
        self.processed, self.unread, self.partial = [], OrderedDict(), OrderedDict()

    def ok(self, unit):
        if unit not in self.processed:
            self.processed.append(unit)

    def not_read(self, code, unit):
        self.unread.setdefault(code, [])
        if unit not in self.unread[code]:
            self.unread[code].append(unit)

    def part(self, code, unit):
        self.ok(unit)
        self.partial.setdefault(code, [])
        if unit not in self.partial[code]:
            self.partial[code].append(unit)

    def common(self):
        missing = []
        for units in list(self.unread.values()) + list(self.partial.values()):
            missing += [u for u in units if u not in missing]
        reasons = [{"code": c, "units": u} for c, u in list(self.unread.items()) + list(self.partial.items())]
        state = "COMPLETE" if not missing else ("NOT_PROCESSED" if not self.processed else "PARTIAL")
        return {"state": state, "processedUnits": list(self.processed), "missingUnits": missing, "reasons": reasons}

    def detail(self):
        return {"unread": [{"code": c, "units": u} for c, u in self.unread.items()],
                "partial": [{"code": c, "units": u} for c, u in self.partial.items()]}


def char_warnings(rows, unit_of, cov):
    """Character checks per unit. Adds coverage partial for U+FFFD, warnings for the rest. Returns (warnings, totals)."""
    per = OrderedDict()
    totals = {}
    for r in rows:
        issues = char_issues(r["text"])
        if issues:
            r.setdefault("annotation", {})["charIssues"] = issues
            u = unit_of(r)
            for k, v in issues.items():
                per.setdefault(k, OrderedDict()).setdefault(u, 0)
                per[k][u] += v
                totals[k] = totals.get(k, 0) + v
    out = []
    if "controlChars" in per:
        out.append(warning("CONTROL_CHARACTERS_IN_TEXT", per["controlChars"]))
    if "replacementChars" in per:
        units = [u for u, n in per["replacementChars"].items() if n >= policy.REPLACEMENT_CHARS_PARTIAL]
        for u in units:
            cov.part("UNRECOVERABLE_CHARACTERS", u)
        out.append(warning("UNRECOVERABLE_CHARACTERS", per["replacementChars"]))
    if "privateUseChars" in per:
        out.append(warning("PRIVATE_USE_CHARACTERS", per["privateUseChars"]))
    return out, {"totals": totals, "byUnit": {k: dict(v) for k, v in per.items()}}


def build(meta, rows, cov, warnings, *, status=None, error=None, processing_units=None, scan=None, ext=None,
          text_source=None, char_report=None):
    """meta: parse_result_id, document_id, content_version, document_domain, file_sha256, declared, declared_normalized,
    detected, parser_version, parser_libraries, requested_outputs. rows: blockId, documentId, kind, locationKind,
    location, text, optional annotation."""
    blocks_sha = _blocks_sha(rows) if rows else None
    blocks, annotations = [], OrderedDict()
    for i, r in enumerate(rows, 1):
        blocks.append({"blockId": r["blockId"], "documentId": r["documentId"], "order": i, "kind": r["kind"],
                       "locationKind": r["locationKind"], "location": r["location"], "text": r["text"],
                       "textSha256": sha256_text(r["text"]), "spanKey": f"{r['blockId']}@{blocks_sha[:12]}",
                       "normalizedText": normalize(r["text"])})
        if r.get("annotation"):
            annotations[r["blockId"]] = r["annotation"]
    want_units = "UNITS" in meta["requested_outputs"]
    plain = [{k: r[k] for k in ("blockId", "documentId", "location", "text")} for r in rows]
    units, segmentation = _segment(plain, blocks_sha, want_units)
    if status is None:
        status = NO_TEXT if not rows else (PARTIAL if cov.common()["missingUnits"] else PARSED)
    loc_kinds = sorted({r["locationKind"] for r in rows})
    ocr_units = [u for code in ("SCAN_OR_IMAGE_SUSPECTED", "LARGE_IMAGE_NOT_READ", "IMAGE_SIZE_UNKNOWN")
                 for u in cov.unread.get(code, []) + cov.partial.get(code, [])]
    parse_api_ext = {
        "format": {"declared": meta["declared"], "declaredNormalized": meta["declared_normalized"],
                   "detected": meta["detected"]},
        "parserLibraries": meta["parser_libraries"], "normalizationVersion": NORMALIZATION_VERSION,
        "ocr": {"status": "NOT_ATTEMPTED", "reason": "OCR_NOT_ENABLED", "mode": policy.OCR_MODE,
                "unitsThatMayNeedOcr": ocr_units},
        "requestedOutputs": list(meta["requested_outputs"]),
        "processingUnits": processing_units or [], "segmentation": segmentation,
        "scan": scan or {"status": "NOT_CHECKED"}, "error": error,
        "textStats": {"blockCount": len(blocks), "charCount": sum(len(b["text"]) for b in blocks)},
    }
    if loc_kinds:
        parse_api_ext["locationSpec"] = {k: LOCATION_SPEC[k] for k in loc_kinds}
    integration = {
        "version": INTEGRATION_EXT_VERSION, "textSource": text_source,
        "normalization": {"normalizedText": NORMALIZATION_VERSION, "projectionText": PROJECTION_TEXT_POLICY},
        "coverageDetail": dict(cov.detail(), criteria={
            "imageAreaRatioPartial": policy.IMAGE_AREA_RATIO_PARTIAL,
            "replacementCharsPartial": policy.REPLACEMENT_CHARS_PARTIAL,
            "note": "그림 면적 비율과 U+FFFD 기준만 사용했다. 작은 그림 속 글자·벡터 도형 속 글자는 확인하지 않았다."}),
        "characters": char_report or {"totals": {}, "byUnit": {}},
        "blocks": annotations,
    }
    if ext:
        integration.update(ext)
    return {
        "parseSchemaVersion": PARSE_SCHEMA_VERSION, "parseResultId": meta["parse_result_id"],
        "documentId": meta["document_id"], "contentVersion": meta["content_version"],
        "documentDomain": meta["document_domain"], "fileSha256": meta["file_sha256"], "documentStatus": status,
        "versions": {"pipelineVersion": PARSE_PIPELINE_VERSION, "parserVersion": meta.get("parser_version"),
                     "segmentationVersion": seg.V2 if want_units else None, "ocrEngineVersion": None},
        "coverage": cov.common(), "blocks": blocks, "units": units, "blocksSha256": blocks_sha,
        "warnings": warnings, "extensions": {"parseApi": parse_api_ext, "integration": integration},
    }


def not_parsed(meta, status, code, message, exception=None, unit="file"):
    """UNSUPPORTED_FORMAT / PARSE_FAILED document: nothing read, reason kept."""
    cov = Coverage()
    cov.not_read(code, unit)
    err = {"code": code, "message": message}
    if exception:
        err["exception"] = exception
    return build(meta, [], cov, [], status=status, error=err)
