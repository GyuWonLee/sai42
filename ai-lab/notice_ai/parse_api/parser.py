"""File on disk -> ParsedDocument dict (common contract parse-local-0.1).

Reuses the existing parsers: PDF blocks follow ``ingest._parse_pdf`` exactly (same blockIds, locations, text;
checked in tests) but run page by page so one page's failure, a page cap, a time budget or a cancel request
leaves the other pages usable and named. HWPX calls ``ingest._parse_hwpx`` as is. Units come from
``segment.segment`` (seg-v2). ``blocksSha256`` is ``ingest._blocks_sha``.

What the parsers do not give is not invented: no heading levels, no table rows/columns, no reading-order
guarantee. Those gaps are warnings, and every block kind is TEXT.
"""
import re
import time
import unicodedata
import zipfile
from collections import OrderedDict

from .. import segment as seg
from ..ingest import _blocks_sha, _parse_hwpx, PARSERS
from ..util import sha256_text
from . import PARSE_API_VERSION, PARSE_SCHEMA_VERSION, policy
from .formats import PARSEABLE, UNSUPPORTED_REASON, detect, normalize_declared, bundle_members

PARSED, PARTIAL, NO_TEXT, UNSUPPORTED, FAILED = "PARSED", "PARTIAL", "NO_TEXT", "UNSUPPORTED_FORMAT", "PARSE_FAILED"
NORMALIZATION_VERSION = "norm-nfc-ws-1"
ZERO_WIDTH = re.compile("[​‌‍⁠﻿]")
LOCATION_SPEC = {
    "PDF_BLOCK": "page: 1-based page number; block: 1-based index among all PyMuPDF text blocks of the page "
                 "(empty blocks counted, as in ingest); bbox: [x0, y0, x1, y1] in PDF points, origin top-left "
                 "(PyMuPDF page coordinates, unrotated media box)",
    "HWPX_PARAGRAPH": "section: zip member name; paragraph: 1-based index among all <p> of the section in "
                      "document order (table paragraphs included); table: 1-based table index in the section or "
                      "null; page: null (HWPX has no page layout)",
}


class Cancelled(Exception):
    def __init__(self, stage):
        super().__init__(stage)
        self.stage = stage


def _pymupdf():
    import pymupdf
    return pymupdf


def parser_library_versions():
    out = {}
    try:
        out["pymupdf"] = _pymupdf().VersionBind
    except Exception:  # pragma: no cover - reported, not fatal
        out["pymupdf"] = None
    try:
        import lxml
        out["lxml"] = lxml.__version__
    except Exception:  # pragma: no cover
        out["lxml"] = None
    return out


def normalize(text):
    """Search/segment helper text. NFC + zero-width removal + whitespace collapse. Never replaces ``text``."""
    return re.sub(r"\s+", " ", ZERO_WIDTH.sub("", unicodedata.normalize("NFC", text))).strip()


def _garbled(text):
    if not text:
        return False
    bad = sum(1 for ch in text if ch == "�" or 0xE000 <= ord(ch) <= 0xF8FF)
    return bad / len(text) >= policy.GARBLED_RATIO


# ---- PDF ---------------------------------------------------------------------------------------------------
def _pdf(path, doc_id, checkpoint, clock):
    """(rows, page_records, processed, missing{code: [unit]}, warnings). Raises on an unopenable file."""
    fitz = _pymupdf()
    rows, pages, processed = [], [], []
    missing = OrderedDict()
    warnings = []
    started = clock()
    with fitz.open(path) as doc:
        if doc.needs_pass:
            raise PermissionError("encrypted PDF")
        total = doc.page_count
        if total == 0:  # PyMuPDF "repairs" some broken files into an empty document; that is not NO_TEXT
            raise ValueError("PDF without pages")
        for pi in range(1, total + 1):
            unit = f"page:{pi}"
            stop = None
            if pi > policy.MAX_PDF_PAGES:
                stop = "PAGE_LIMIT_EXCEEDED"
            elif clock() - started > policy.PARSE_TIME_BUDGET_SECONDS:
                stop = "TIME_BUDGET_EXCEEDED"
            if stop:
                rest = [f"page:{p}" for p in range(pi, total + 1)]
                missing.setdefault(stop, []).extend(rest)
                pages += [{"unit": u, "status": "NOT_PROCESSED", "reason": stop} for u in rest]
                break
            checkpoint("PARSING", {"pagesDone": pi - 1, "pagesTotal": total})
            try:
                page = doc[pi - 1]
                raw = page.get_text("blocks")
            except Exception as ex:
                missing.setdefault("PAGE_EXTRACTION_FAILED", []).append(unit)
                pages.append({"unit": unit, "status": "FAILED", "reason": "PAGE_EXTRACTION_FAILED",
                              "exception": type(ex).__name__})
                continue
            page_rows = []
            # Same numbering as ingest._parse_pdf: empty blocks keep their number.
            for bi, b in enumerate(raw, 1):
                text = b[4].strip()
                if text:
                    page_rows.append({"blockId": f"{doc_id}-p{pi}-b{bi}", "documentId": doc_id,
                                      "location": {"page": pi, "block": bi, "bbox": list(b[:4])}, "text": text})
            if page_rows:
                rows += page_rows
                processed.append(unit)
                joined = "".join(r["text"] for r in page_rows)
                rec = {"unit": unit, "status": "TEXT", "blockCount": len(page_rows), "charCount": len(joined)}
                if _garbled(joined):
                    rec["garbledSuspected"] = True
                    warnings.append({"code": "GARBLED_TEXT_SUSPECTED", "units": [unit],
                                     "message": "깨진 문자 비율이 높습니다(글꼴 매핑 문제 가능). 원문 확인이 필요합니다."})
                pages.append(rec)
                continue
            # No text layer on this page. Images or vector drawings may still carry content; a page with
            # neither is the only one treated as read.
            try:
                has_images = bool(page.get_images(full=True))
                has_drawings = bool(page.get_drawings()) if not has_images else False
            except Exception:
                has_images, has_drawings = False, True  # unknown -> not claimed as empty
            if has_images:
                code = "SCAN_OR_IMAGE_SUSPECTED"
            elif has_drawings:
                code = "VECTOR_CONTENT_WITHOUT_TEXT"
            else:
                code = None
            if code:
                missing.setdefault(code, []).append(unit)
                pages.append({"unit": unit, "status": code, "blockCount": 0, "hasImages": has_images})
            else:
                processed.append(unit)
                pages.append({"unit": unit, "status": "EMPTY_PAGE", "blockCount": 0, "hasImages": False})
        checkpoint("PARSING", {"pagesDone": len([p for p in pages if p["status"] != "NOT_PROCESSED"]),
                               "pagesTotal": total})
    warnings += [
        {"code": "TABLE_STRUCTURE_NOT_EXTRACTED", "units": [],
         "message": "PDF 블록은 표 행·열을 복원하지 않습니다. 한 블록에 여러 셀이 섞일 수 있습니다."},
        {"code": "READING_ORDER_NOT_GUARANTEED", "units": [],
         "message": "다단·표·글상자 문서의 읽기 순서를 보장하지 않습니다(PyMuPDF 블록 순서)."},
    ]
    return rows, pages, processed, missing, warnings, total


# ---- HWPX --------------------------------------------------------------------------------------------------
def _bundle(path, bundle, doc_id, checkpoint, clock):
    """A ZIP that bundles notice documents. PDF members are joined into one PDF (pages run on); HWPX members are
    parsed one by one and their sections are named "<member>!<section>" so locations stay unique."""
    import os
    import tempfile
    fmt, members, not_read = bundle
    with zipfile.ZipFile(path) as z:
        if fmt == "PDF":
            fitz = _pymupdf()
            fd, joined = tempfile.mkstemp(suffix=".pdf")
            os.close(fd)
            try:
                with fitz.open() as out:
                    for info, _ in members:
                        with fitz.open(stream=z.read(info), filetype="pdf") as part:
                            if part.needs_pass:
                                raise PermissionError("encrypted PDF")
                            out.insert_pdf(part)
                    out.save(joined)
                rows, pages, processed, missing, warnings, total = _pdf(joined, doc_id, checkpoint, clock)
            finally:
                os.unlink(joined)
        else:
            rows, pages, processed, warnings, total = [], [], [], [], 0
            missing = OrderedDict()
            for k, (info, name) in enumerate(members, 1):
                fd, part = tempfile.mkstemp(suffix=".hwpx")
                os.close(fd)
                try:
                    with open(part, "wb") as out:
                        out.write(z.read(info))
                    m_rows, m_pages, m_processed, m_missing, m_warnings, m_total = _hwpx(part, f"{doc_id}-M{k:02d}", checkpoint)
                finally:
                    os.unlink(part)

                def prefix(unit, name=name):
                    return unit.replace("section:", f"section:{name}!", 1)
                for r in m_rows:
                    r["documentId"] = doc_id
                    r["location"]["section"] = f"{name}!{r['location']['section']}"
                rows += m_rows
                pages += [dict(pg, unit=prefix(pg["unit"])) for pg in m_pages]
                processed += [prefix(u) for u in m_processed]
                for code, units in m_missing.items():
                    missing.setdefault(code, []).extend(prefix(u) for u in units)
                for w in m_warnings:
                    found = next((x for x in warnings if x["code"] == w["code"]), None)
                    if found is None:
                        found = dict(w, units=[])
                        warnings.append(found)
                    found["units"] = found["units"] + [prefix(u) for u in w["units"]]
                total += m_total
    if not_read:
        missing.setdefault("BUNDLE_MEMBER_NOT_READ", []).extend(f"member:{n}" for n in not_read)
        pages += [{"unit": f"member:{n}", "status": "NOT_PROCESSED", "reason": "BUNDLE_MEMBER_NOT_READ"} for n in not_read]
    return rows, pages, processed, missing, warnings, total


def _hwpx(path, doc_id, checkpoint):
    from lxml import etree
    checkpoint("PARSING", None)
    with zipfile.ZipFile(path) as z:
        sections = sorted(n for n in z.namelist() if re.match(r"Contents/section\d+\.xml$", n))
        if not sections:
            raise ValueError("no Contents/sectionN.xml")
        stats = {}
        for s in sections:
            root = etree.fromstring(z.read(s))
            stats[s] = {"tables": len(root.xpath('//*[local-name()="tbl"]')),
                        "pictures": len(root.xpath('//*[local-name()="pic"]'))}
    rows = _parse_hwpx(path, doc_id)
    checkpoint("PARSING", None)
    pages, processed, warnings = [], [], []
    missing = OrderedDict()
    for s in sections:
        unit = f"section:{s}"
        count = sum(1 for r in rows if r["location"]["section"] == s)
        rec = {"unit": unit, "blockCount": count, "tables": stats[s]["tables"], "pictures": stats[s]["pictures"]}
        if count:
            rec["status"] = "TEXT"
            processed.append(unit)
        elif stats[s]["pictures"]:
            rec["status"] = "SCAN_OR_IMAGE_SUSPECTED"
            missing.setdefault("SCAN_OR_IMAGE_SUSPECTED", []).append(unit)
        else:
            rec["status"] = "EMPTY_SECTION"
            processed.append(unit)
        pages.append(rec)
    if any(v["tables"] for v in stats.values()):
        warnings.append({"code": "TABLE_CELL_STRUCTURE_NOT_EXTRACTED",
                         "units": [f"section:{s}" for s in sections if stats[s]["tables"]],
                         "message": "표 안 문단은 location.table(표 순번)만 있고 행·열·병합 정보가 없습니다."})
    pic_units = [f"section:{s}" for s in sections if stats[s]["pictures"]]
    if pic_units:
        warnings.append({"code": "EMBEDDED_IMAGES_NOT_READ", "units": pic_units,
                         "message": "문서 안 그림은 읽지 않았습니다(OCR 미실행). 그림 속 글자는 결과에 없습니다."})
    return rows, pages, processed, missing, warnings, len(sections)


# ---- assembly ----------------------------------------------------------------------------------------------
def _coverage(processed, missing):
    missing_units = [u for units in missing.values() for u in units]
    if not missing_units:
        state = "COMPLETE"
    elif not processed:
        state = "NOT_PROCESSED"
    else:
        state = "PARTIAL"
    return {"state": state, "processedUnits": processed, "missingUnits": missing_units,
            "reasons": [{"code": code, "units": units} for code, units in missing.items()]}


def _blocks(rows, kind_name, blocks_sha):
    out = []
    for i, r in enumerate(rows, 1):
        out.append({"blockId": r["blockId"], "documentId": r["documentId"], "order": i, "kind": "TEXT",
                    "locationKind": kind_name, "location": r["location"], "text": r["text"],
                    "textSha256": sha256_text(r["text"]), "spanKey": f"{r['blockId']}@{blocks_sha[:12]}",
                    "normalizedText": normalize(r["text"])})
    return out


def _segment(rows, blocks_sha, want_units):
    if not want_units:
        return [], {"state": "NOT_REQUESTED"}
    if not rows:
        return [], {"state": "NO_BLOCKS"}
    s = seg.segment({"title": "", "blocks": rows}, seg.V2, blocks_sha)
    units = [{"unitId": u["unitKey"], "n": u["n"], "page": u["page"], "blockIds": u["blockIds"],
              "charCount": len(u["text"]), "text": u["text"]} for u in s["units"]]
    return units, {"state": "DONE", "duplicatePages": s["duplicatePages"], "excludedBlocks": s["excludedBlocks"],
                   "blockAliases": s["blockAliases"],
                   "allSourceBlocksAccountedFor": s["allSourceBlocksAccountedFor"]}


def parse_file(path, *, parse_result_id, document_id, content_version, document_domain, file_sha256,
               declared_format, requested_outputs, checkpoint=None, clock=time.monotonic):
    """Never raises for document problems: they become documentStatus. Only Cancelled propagates."""
    checkpoint = checkpoint or (lambda stage, progress: None)
    declared = normalize_declared(declared_format)
    detected = detect(path)
    libs = parser_library_versions()
    base = {
        "parseSchemaVersion": PARSE_SCHEMA_VERSION, "parseResultId": parse_result_id, "documentId": document_id,
        "contentVersion": content_version, "documentDomain": document_domain, "fileSha256": file_sha256,
        "versions": {"pipelineVersion": PARSE_API_VERSION, "parserVersion": None,
                     "segmentationVersion": seg.V2 if "UNITS" in requested_outputs else None,
                     "ocrEngineVersion": None},
    }
    ext = {"format": {"declared": declared_format, "declaredNormalized": declared, "detected": detected},
           "parserLibraries": libs, "normalizationVersion": NORMALIZATION_VERSION,
           "ocr": {"status": "NOT_ATTEMPTED", "reason": "OCR_NOT_AVAILABLE"},
           "requestedOutputs": list(requested_outputs)}

    def finish(status, rows, pages, processed, missing, warnings, loc_kind=None, scan=None, error=None):
        blocks_sha = _blocks_sha(rows) if rows else None
        blocks = _blocks(rows, loc_kind, blocks_sha) if rows else []
        checkpoint("SEGMENTING", None)
        units, segmentation = _segment(rows, blocks_sha, "UNITS" in requested_outputs)
        doc = dict(base)
        doc.update({"documentStatus": status, "coverage": _coverage(processed, missing), "blocks": blocks,
                    "units": units, "blocksSha256": blocks_sha, "warnings": warnings})
        ext.update({"processingUnits": pages, "segmentation": segmentation, "scan": scan or {"status": "NOT_CHECKED"},
                    "error": error,
                    "textStats": {"blockCount": len(blocks), "charCount": sum(len(b["text"]) for b in blocks)}})
        if loc_kind:
            ext["locationSpec"] = {loc_kind: LOCATION_SPEC[loc_kind]}
        doc["extensions"] = {"parseApi": ext}
        return doc

    checkpoint("VALIDATING", None)
    if detected != declared:
        # Content and the declared format disagree: nothing is parsed, BE decides what the file really is.
        return finish(UNSUPPORTED, [], [], [], OrderedDict([("DECLARED_FORMAT_MISMATCH", ["file"])]), [],
                      error={"code": "DECLARED_FORMAT_MISMATCH",
                             "message": "신고 형식과 파일 내용 시그니처가 다릅니다."})
    if detected not in PARSEABLE:
        reason = UNSUPPORTED_REASON.get(detected, "UNKNOWN_CONTENT_SIGNATURE")
        return finish(UNSUPPORTED, [], [], [], OrderedDict([(reason, ["file"])]), [],
                      error={"code": reason, "message": "이 형식은 이번 파싱 API에서 아직 읽지 않습니다."})

    base["versions"]["parserVersion"] = PARSERS[".pdf" if detected == "PDF" else ".hwpx"]
    checkpoint("PARSING", None)
    try:
        bundle = bundle_members(path) if zipfile.is_zipfile(path) else None
        if bundle:
            rows, pages, processed, missing, warnings, total = _bundle(path, bundle, document_id, checkpoint, clock)
            ext["bundle"] = {"kind": "ZIP_OF_" + bundle[0], "members": [n for _, n in bundle[1]], "notRead": bundle[2]}
            loc_kind = "PDF_BLOCK" if detected == "PDF" else "HWPX_PARAGRAPH"
        elif detected == "PDF":
            rows, pages, processed, missing, warnings, total = _pdf(path, document_id, checkpoint, clock)
            loc_kind = "PDF_BLOCK"
        else:
            rows, pages, processed, missing, warnings, total = _hwpx(path, document_id, checkpoint)
            loc_kind = "HWPX_PARAGRAPH"
    except Cancelled:
        raise
    except Exception as ex:  # unreadable file: a recorded document state, not a job failure
        return finish(FAILED, [], [], [], OrderedDict([("PARSER_ERROR", ["file"])]), [],
                      error={"code": "PARSER_ERROR", "message": "파일을 여는 중 오류가 났습니다(손상·암호화 가능).",
                             "exception": type(ex).__name__})
    warnings.append({"code": "HEADING_HIERARCHY_NOT_EXTRACTED", "units": [],
                     "message": "제목 계층을 추출하지 않습니다. 모든 블록 kind는 TEXT입니다."})

    scan = None
    if detected == "PDF":
        suspected = missing.get("SCAN_OR_IMAGE_SUSPECTED", [])
        no_text = [p["unit"] for p in pages if p["status"] not in ("TEXT", "NOT_PROCESSED", "FAILED")]
        scan = {"status": "NOT_DETECTED" if not suspected else
                ("FULL_SUSPECTED" if len(suspected) == total else "PARTIAL_SUSPECTED"),
                "pagesWithoutText": no_text, "note": "이미지만 있는 쪽은 스캔 '의심'이며 확정이 아닙니다."}
    if not rows:
        status = NO_TEXT
    elif missing:
        status = PARTIAL
    else:
        status = PARSED
    return finish(status, rows, pages, processed, missing, warnings, loc_kind, scan)
