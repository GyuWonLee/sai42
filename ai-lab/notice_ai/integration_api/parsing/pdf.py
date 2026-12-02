"""PDF: task 100's PyMuPDF page loop (same blockIds, locations and text as ``ingest._parse_pdf``) plus the checks
task 104 found missing (I7):

* a page with a text layer and a large image (>= IMAGE_AREA_RATIO_PARTIAL of the page) is *partially* read, not
  complete: text beside a scanned table or photo is not the whole page. Smaller images are a warning only.
* U+FFFD marks the page partially read; control characters (U+0001 in Hancom PDFs) are kept in ``text`` and
  reported. Neither is guessed back or silently deleted.

Docling PDF and OCR are not used here (off on the default path).
"""
from ...parse_api import parser as p100
from .. import policy
from .document import Coverage, build, char_warnings, warning


def _image_ratio(page, fitz):
    area = abs(page.rect)
    if not area:
        return None
    covered = 0.0
    for info in page.get_image_info():
        covered += abs(fitz.Rect(info["bbox"]) & page.rect)
    return round(min(covered / area, 1.0), 4)


def parse(path, meta, checkpoint, clock):
    fitz = p100._pymupdf()
    rows, pages, processed, missing, warnings, total = p100._pdf(path, meta["document_id"], checkpoint, clock)
    cov = Coverage()
    for u in processed:
        cov.ok(u)
    for code, units in missing.items():
        for u in units:
            cov.not_read(code, u)
    small, large, unknown = [], [], []
    checkpoint("PARSING", {"step": "PAGE_IMAGE_CHECK"})
    with fitz.open(path) as doc:
        for rec in pages:
            if rec.get("status") != "TEXT":
                continue
            try:
                ratio = _image_ratio(doc[int(rec["unit"].split(":")[1]) - 1], fitz)
            except Exception:
                ratio = None
            rec["imageAreaRatio"] = ratio
            if ratio is None:
                unknown.append(rec["unit"])
                cov.part("IMAGE_SIZE_UNKNOWN", rec["unit"])
            elif ratio >= policy.IMAGE_AREA_RATIO_PARTIAL:
                large.append(rec["unit"])
                cov.part("LARGE_IMAGE_NOT_READ", rec["unit"])
            elif ratio > 0:
                small.append(rec["unit"])
    if large:
        warnings.append(warning("LARGE_IMAGE_NOT_READ", large))
    if small:
        warnings.append(warning("SMALL_IMAGES_NOT_READ", small))
    if unknown:
        warnings.append(warning("IMAGE_SIZE_UNKNOWN", unknown))
    for r in rows:
        r.update(kind="TEXT", locationKind="PDF_BLOCK")
    cw, report = char_warnings(rows, lambda r: f"page:{r['location']['page']}", cov)
    warnings += cw
    warnings.append(warning("HEADING_HIERARCHY_NOT_EXTRACTED", [],
                            "제목 계층을 추출하지 않습니다. PDF 블록 kind는 모두 TEXT입니다."))
    suspected = missing.get("SCAN_OR_IMAGE_SUSPECTED", [])
    scan = {"status": "NOT_DETECTED" if not suspected and not large else
            ("FULL_SUSPECTED" if len(suspected) == total else "PARTIAL_SUSPECTED"),
            "pagesWithoutText": [p["unit"] for p in pages if p["status"] not in ("TEXT", "NOT_PROCESSED", "FAILED")],
            "pagesWithLargeImages": large,
            "note": "이미지만 있는 쪽·큰 그림이 있는 쪽은 스캔 '의심'이며 확정이 아닙니다. OCR은 실행하지 않았습니다."}
    return build(meta, rows, cov, warnings, processing_units=pages, scan=scan, text_source="PDF_TEXT_LAYER",
                 char_report=report)
