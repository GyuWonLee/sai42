"""OCR page files -> ParsedDocument (pure; API process).

PDF: the text-layer document from the parser child is rebuilt with ``parsing.document.build`` after OCR rows are
added. Text-layer blocks keep their blockId, location and text (nothing is overwritten or re-OCR'd); OCR rows of a
page follow that page's text-layer rows. blocksSha256, spanKeys and units are recomputed by the same builder, so
the projection and post-processing hash checks hold. OCR rows are TEXT blocks with locationKind PDF_OCR_LINE /
IMAGE_OCR_LINE and ``location.source = "OCR"`` (part of blocksSha256, copied by the projection and into
post-processing evidence), plus an ``extensions.integration.blocks[id].ocr`` annotation.

Coverage: a unit that yielded OCR text becomes partially read with OCR_TEXT_UNVERIFIED (it stays in missingUnits,
so documentStatus is at most PARTIAL; OCR never makes a document COMPLETE before the PARTIAL policy is agreed).
Units with an empty, symbol-only, failed or skipped OCR keep their original not-read reason.
"""
from collections import OrderedDict

from ..parsing.document import FAILED, UNSUPPORTED, Coverage, build, not_parsed, warning
from . import (EMPTY, IMAGE_OCR_LINE, NOT_ATTEMPTED, NOT_PROCESSED, OCR_ADAPTER_VERSION, PARTIAL, PDF_OCR_LINE,
               SUCCEEDED, SYMBOLS_ONLY, TEXT, UNIT_FAILED)
from . import FAILED as OCR_FAILED
from .review import OCR_REVIEW_RULES_VERSION, has_letter_or_digit, reasons as review_reasons

READ_BY_OCR = "OCR_TEXT_UNVERIFIED"
REPLACED_BY_OCR = ("SCAN_OR_IMAGE_SUSPECTED", "LARGE_IMAGE_NOT_READ")
COORDINATES = {
    PDF_OCR_LINE: "page: 1-based page; line: 1-based OCR line on the page (engine order, regions in order); bbox: "
                  "[x0, y0, x1, y1] PDF points of the unrotated page, origin top-left (same system as PDF_BLOCK), "
                  "converted from render pixels by zoom = dpi/72 (scaled down above maxRenderPixels), clip origin "
                  "and the page derotation matrix; bboxPx in the annotation is the rendered-pixel box",
    IMAGE_OCR_LINE: "page: 1 (the image); line: 1-based OCR line; bbox: [x0, y0, x1, y1] pixels of the decoded image, "
                    "origin top-left; EXIF orientation is not applied (warning when the tag is not 1)",
}
NOTES = ["OCR 원문은 엔진 출력 그대로다(₩↔W 등 보정·치환 없음). 모든 OCR 블록은 사람 확인이 필요하다.",
         "engineScore는 엔진 출력값이며 정확도·완독·자격 판정 기준이 아니다.",
         "OCR한 단위도 coverage.missingUnits에 남는다(OCR_TEXT_UNVERIFIED). OCR 실행 성공만으로 COMPLETE가 되지 않는다."]


# ---- rebuild helpers ---------------------------------------------------------------------------------------------
def _rows(doc):
    ann = doc["extensions"]["integration"].get("blocks", {})
    out = []
    for b in doc["blocks"]:
        r = {k: b[k] for k in ("blockId", "documentId", "kind", "locationKind", "location", "text")}
        if b["blockId"] in ann:
            r["annotation"] = ann[b["blockId"]]
        out.append(r)
    return out


def _coverage(doc):
    cov = Coverage()
    cov.processed = list(doc["coverage"]["processedUnits"])
    detail = doc["extensions"]["integration"]["coverageDetail"]
    cov.unread = OrderedDict((r["code"], list(r["units"])) for r in detail["unread"])
    cov.partial = OrderedDict((r["code"], list(r["units"])) for r in detail["partial"])
    return cov


def _drop(bucket, code, unit):
    if unit in bucket.get(code, []):
        bucket[code].remove(unit)
        if not bucket[code]:
            del bucket[code]


def _meta(doc, parser_version=None, libraries=None):
    ext = doc["extensions"]["parseApi"]
    return {"parse_result_id": doc["parseResultId"], "document_id": doc["documentId"],
            "content_version": doc["contentVersion"], "document_domain": doc["documentDomain"],
            "file_sha256": doc["fileSha256"], "declared": ext["format"]["declared"],
            "declared_normalized": ext["format"]["declaredNormalized"], "detected": ext["format"]["detected"],
            "parser_version": parser_version or doc["versions"]["parserVersion"],
            "parser_libraries": libraries if libraries is not None else ext["parserLibraries"],
            "requested_outputs": ext["requestedOutputs"]}


def _page_no(unit):
    try:
        return int(unit.split(":")[1])
    except (IndexError, ValueError):
        return 10 ** 9


def ocr_rows(doc_id, page, body, location_kind, unit_name):
    rows = []
    for li, line in enumerate(body.get("lines", []), 1):
        rows.append({"blockId": f"{doc_id}-p{page}-ocr{li}", "documentId": doc_id, "kind": "TEXT",
                     "locationKind": location_kind,
                     "location": {"page": page, "line": li, "bbox": line["bbox"],
                                  "bboxUnit": "pt" if location_kind == PDF_OCR_LINE else "px",
                                  "origin": "TOP_LEFT", "source": "OCR"},
                     "text": line["text"],
                     "annotation": {"ocr": {"unit": unit_name, "region": line.get("region"),
                                            "engineScore": line.get("engineScore"), "bboxPx": line.get("bboxPx"),
                                            "reviewRequired": True, "reviewReasons": review_reasons(line["text"])}}})
    return rows


def unit_outcome(body):
    """(outcome, reason). Text with no letter or digit at all is SYMBOLS_ONLY, whatever its engine score."""
    if body is None:
        return UNIT_FAILED, "OCR_PAGE_RESULT_MISSING"
    if body.get("outcome") == "NOT_PROCESSED":
        return NOT_PROCESSED, body.get("reason")
    if body.get("outcome") != "DONE":
        return UNIT_FAILED, body.get("reason") or "OCR_PAGE_FAILED"
    lines = body.get("lines", [])
    if not lines:
        return EMPTY, "OCR_NO_TEXT_DETECTED"
    if not any(has_letter_or_digit(line["text"]) for line in lines):
        return SYMBOLS_ONLY, "OCR_SYMBOLS_ONLY"
    return TEXT, None


def _status(units, run_code=None):
    ok = [u for u in units if u["outcome"] in (TEXT, SYMBOLS_ONLY, EMPTY)]
    if not units:
        return NOT_ATTEMPTED, run_code or "NO_OCR_TARGET"
    if len(ok) == len(units):
        return SUCCEEDED, None
    if ok:
        return PARTIAL, run_code or "SOME_UNITS_NOT_OCR_READ"
    return OCR_FAILED, run_code or "NO_UNIT_OCR_READ"


def _review_counts(rows):
    counts = {}
    for r in rows:
        for code in r["annotation"]["ocr"]["reviewReasons"]:
            counts[code] = counts.get(code, 0) + 1
    return dict(sorted(counts.items()))


def ocr_extensions(mode, engine, units, rows, run, units_may_need, status, reason):
    """(parseApi.ocr, integration.ocr)."""
    summary = [{k: u.get(k) for k in ("unit", "mode", "outcome", "reason", "lineCount")} for u in units]
    parse_api = {"status": status, "reason": reason, "mode": mode, "unitsThatMayNeedOcr": units_may_need,
                 "engineVersion": engine.get("engineVersion"), "units": summary,
                 "ocrBlockCount": len(rows), "reviewRequired": bool(rows),
                 "completionPolicy": "OCR_UNITS_STAY_PARTIAL_UNTIL_POLICY_AGREED"}
    integration = {"adapterVersion": OCR_ADAPTER_VERSION, "engine": engine, "run": run,
                   "reviewRulesVersion": OCR_REVIEW_RULES_VERSION, "reviewReasonCounts": _review_counts(rows),
                   "coordinates": COORDINATES, "units": units, "notes": NOTES}
    return parse_api, integration


def _run_info(result):
    if result is None:
        return {"status": "NOT_RUN", "code": None, "seconds": None, "engineState": {}}
    return {"status": result.status, "code": result.code, "exception": result.exception, "seconds": result.seconds,
            "engineState": result.engine_state}


def not_attempted(doc, mode, reason, detail=None):
    """PDF left as parsed (text layer only) with the reason OCR did not run."""
    ocr = doc["extensions"]["parseApi"]["ocr"]
    ocr.update(status=NOT_ATTEMPTED, reason=reason, mode=mode)
    if detail:
        ocr["detail"] = detail
    return doc


# ---- PDF ---------------------------------------------------------------------------------------------------------
def plan_pdf(doc, max_pages):
    """[{unit, page, mode, textBoxes}] in page order, and the units not sent to OCR with their reason."""
    cov = _coverage(doc)
    may = doc["extensions"]["parseApi"]["ocr"]["unitsThatMayNeedOcr"]
    boxes = {}
    for b in doc["blocks"]:
        if b["locationKind"] == "PDF_BLOCK":
            boxes.setdefault(b["location"]["page"], []).append(b["location"]["bbox"])
    targets, skipped = [], []
    for unit in sorted(dict.fromkeys(may), key=_page_no):
        page = _page_no(unit)
        if unit in cov.unread.get("SCAN_OR_IMAGE_SUSPECTED", []):
            mode = "FULL_PAGE"
        elif unit in cov.partial.get("LARGE_IMAGE_NOT_READ", []):
            mode = "IMAGE_REGIONS"
        else:  # IMAGE_SIZE_UNKNOWN: the image regions could not be measured, so they cannot be clipped
            skipped.append({"unit": unit, "mode": None, "outcome": NOT_PROCESSED, "reason": "OCR_REGION_UNKNOWN",
                            "lineCount": 0})
            continue
        if len(targets) >= max_pages:
            skipped.append({"unit": unit, "mode": mode, "outcome": NOT_PROCESSED,
                            "reason": "OCR_PAGE_LIMIT_EXCEEDED", "lineCount": 0})
            continue
        targets.append({"unit": unit, "page": page, "mode": mode, "textBoxes": boxes.get(page, [])})
    return targets, skipped


def merge_pdf(doc, targets, skipped, result, mode, engine):
    rows = _rows(doc)
    cov = _coverage(doc)
    did = doc["documentId"]
    new_rows, units, warn = [], [], OrderedDict()
    for t in targets:
        body = (result.pages if result else {}).get(t["page"])
        outcome, reason = unit_outcome(body)
        if body is None and result is not None and result.status != "DONE":
            outcome, reason = UNIT_FAILED, result.code
        page_rows = ocr_rows(did, t["page"], body, PDF_OCR_LINE, t["unit"]) if outcome in (TEXT, SYMBOLS_ONLY) else []
        if outcome == TEXT:
            for code in REPLACED_BY_OCR:
                _drop(cov.unread, code, t["unit"])
                _drop(cov.partial, code, t["unit"])
            cov.part(READ_BY_OCR, t["unit"])
        elif outcome == SYMBOLS_ONLY:
            cov.part("OCR_SYMBOLS_ONLY", t["unit"])
        new_rows += page_rows
        warn.setdefault({TEXT: "OCR_TEXT_REVIEW_REQUIRED", SYMBOLS_ONLY: "OCR_SYMBOLS_ONLY", EMPTY: "OCR_EMPTY_RESULT"}
                        .get(outcome, "OCR_NOT_COMPLETED"), []).append(t["unit"])
        units.append({"unit": t["unit"], "page": t["page"], "mode": t["mode"], "outcome": outcome, "reason": reason,
                      "lineCount": len(page_rows), "blockIds": [r["blockId"] for r in page_rows],
                      "droppedOverlap": (body or {}).get("droppedOverlap", []),
                      "regions": (body or {}).get("regions", []), "rotation": (body or {}).get("rotation"),
                      "seconds": (body or {}).get("seconds"), "exception": (body or {}).get("exception")})
    units += skipped
    for s in skipped:
        warn.setdefault("OCR_NOT_COMPLETED", []).append(s["unit"])
    cov.processed.sort(key=_page_no)
    order = {r["blockId"]: i for i, r in enumerate(rows)}
    merged = sorted(rows + new_rows, key=lambda r: (r["location"].get("page") or 0, r["location"].get("source") == "OCR",
                                                     order.get(r["blockId"], r["location"].get("line", 0))))
    status, reason = _status(units, result.code if result is not None and result.status != "DONE" else None)
    return _rebuild(doc, merged, cov, warn, mode, engine, units, new_rows, result, status, reason)


WARNING_TEXT = {
    "OCR_TEXT_REVIEW_REQUIRED": "OCR로 읽은 글자입니다. 엔진 출력 그대로이며 사람 확인 전에는 사실로 쓰지 않습니다.",
    "OCR_SYMBOLS_ONLY": "OCR 결과가 글자·숫자 없이 기호뿐입니다(사진·도형 오인식 가능). 삭제하지 않고 그대로 두었습니다.",
    "OCR_EMPTY_RESULT": "OCR에서 글자를 찾지 못했습니다. 글자가 없다는 증명이 아닙니다.",
    "OCR_NOT_COMPLETED": "OCR을 실행하지 못했거나 상한·시간·오류로 중단된 단위입니다. 원래 읽지 못한 사유가 유지됩니다.",
    "IMAGE_EXIF_ORIENTATION_NOT_APPLIED": "EXIF 방향 값이 있으나 적용하지 않았습니다. bbox는 저장된 픽셀 방향 기준입니다.",
}


def _rebuild(doc, rows, cov, warn, mode, engine, units, new_rows, result, status, reason):
    ext = doc["extensions"]
    integ = ext["integration"]
    warnings = list(doc["warnings"]) + [warning(code, us, WARNING_TEXT[code]) for code, us in warn.items()]
    extra = {k: v for k, v in integ.items()
             if k not in ("version", "textSource", "normalization", "coverageDetail", "characters", "blocks")}
    pa_ocr, integ_ocr = ocr_extensions(mode, engine, units, new_rows, _run_info(result),
                                       ext["parseApi"]["ocr"]["unitsThatMayNeedOcr"], status, reason)
    extra["ocr"] = integ_ocr
    scan = dict(ext["parseApi"]["scan"])
    scan["note"] = ("이미지만 있는 쪽·큰 그림이 있는 쪽은 스캔 '의심'이며 확정이 아닙니다. 운영자가 켠 OCR을 실행했으며 "
                    "결과는 extensions.parseApi.ocr.units에 있습니다.")
    out = build(_meta(doc), rows, cov, warnings, processing_units=ext["parseApi"]["processingUnits"], scan=scan,
                ext=extra, text_source=integ["textSource"], char_report=integ["characters"],
                error=ext["parseApi"]["error"])
    out["extensions"]["parseApi"]["ocr"] = pa_ocr
    out["versions"]["ocrEngineVersion"] = engine.get("engineVersion") if new_rows or status != NOT_ATTEMPTED else None
    return out


# ---- PNG / JPEG --------------------------------------------------------------------------------------------------
def image_meta(*, parse_result_id, document_id, content_version, document_domain, file_sha256, declared_format,
               detected, requested_outputs, libraries):
    return {"parse_result_id": parse_result_id, "document_id": document_id, "content_version": content_version,
            "document_domain": document_domain, "file_sha256": file_sha256, "declared": declared_format,
            "declared_normalized": detected, "detected": detected, "parser_version": OCR_ADAPTER_VERSION,
            "parser_libraries": libraries, "requested_outputs": list(requested_outputs)}


def image_not_read(meta, status, code, message, mode, engine=None, exception=None, ocr_status=None):
    """Nothing read from the image. ocr_status: NOT_ATTEMPTED (OCR not ready, refused before decoding) or FAILED."""
    doc = not_parsed(meta, status, code, message, exception)
    ocr_status = ocr_status or (NOT_ATTEMPTED if status == UNSUPPORTED else OCR_FAILED)
    doc["extensions"]["parseApi"]["ocr"].update(status=ocr_status, reason=code, mode=mode)
    if engine and ocr_status == OCR_FAILED:
        doc["versions"]["ocrEngineVersion"] = engine.get("engineVersion")
    return doc


def image_document(meta, result, mode, engine):
    unit = "image:1"
    body = result.pages.get(1) if result else None
    outcome, reason = unit_outcome(body)
    if body is None and result is not None and result.status != "DONE":
        outcome, reason = UNIT_FAILED, result.code
    if outcome in (UNIT_FAILED, NOT_PROCESSED):
        code = reason or "OCR_FAILED"
        return image_not_read(meta, FAILED, code, "이미지 OCR을 끝내지 못했습니다. 부분 결과는 채택하지 않습니다.", mode, engine,
                              (body or {}).get("exception") or (result.exception if result else None))
    rows = ocr_rows(meta["document_id"], 1, body, IMAGE_OCR_LINE, unit) if outcome in (TEXT, SYMBOLS_ONLY) else []
    cov = Coverage()
    if outcome == TEXT:
        cov.part(READ_BY_OCR, unit)
    elif outcome == SYMBOLS_ONLY:
        cov.part("OCR_SYMBOLS_ONLY", unit)
    else:
        cov.not_read("OCR_EMPTY_RESULT", unit)
    warn = OrderedDict()
    warn[{TEXT: "OCR_TEXT_REVIEW_REQUIRED", SYMBOLS_ONLY: "OCR_SYMBOLS_ONLY", EMPTY: "OCR_EMPTY_RESULT"}[outcome]] = [unit]
    img = body.get("image") or {}
    if img.get("exifOrientation") not in (None, 1):
        warn["IMAGE_EXIF_ORIENTATION_NOT_APPLIED"] = [unit]
    units = [{"unit": unit, "page": 1, "mode": "FULL_IMAGE", "outcome": outcome, "reason": reason,
              "lineCount": len(rows), "blockIds": [r["blockId"] for r in rows], "image": img,
              "regions": body.get("regions", []), "seconds": body.get("seconds"), "droppedOverlap": []}]
    status, st_reason = _status(units)
    pa_ocr, integ_ocr = ocr_extensions(mode, engine, units, rows, _run_info(result), [unit], status, st_reason)
    warnings = [warning(code, us, WARNING_TEXT[code]) for code, us in warn.items()]
    out = build(meta, rows, cov, warnings,
                processing_units=[{"unit": unit, "status": "OCR", "widthPx": img.get("widthPx"),
                                   "heightPx": img.get("heightPx")}],
                scan={"status": "IMAGE_FILE", "note": "이미지 파일은 전체를 OCR했습니다. 결과는 사람 확인 전 초안입니다."},
                ext={"ocr": integ_ocr}, text_source="IMAGE_OCR")
    out["extensions"]["parseApi"]["ocr"] = pa_ocr
    out["versions"]["ocrEngineVersion"] = engine.get("engineVersion")
    return out
