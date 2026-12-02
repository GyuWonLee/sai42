"""DOCX with Docling 2.140.0 (MIT), DOCX backend only: no PDF pipeline, no layout/TableFormer models, no OCR.

Mapping follows task 102's ``adapters/docling_adapter.py`` (not imported):
* block text is Docling ``orig`` (the source line); Docling's cleaned ``text`` is kept in the annotation when it
  differs. Numbers typed into the paragraph ("1.", "3)") are therefore in ``text``.
* Word automatic numbering is not paragraph text. Docling renders it into ``marker`` ("1.", "2."). It is stored in
  the block annotation ``listMarker`` with ``inText: false`` and is NOT added to ``text`` (nothing that the
  paragraph text does not contain is written into it). Whether the marker matches Word's rendering for non-decimal
  formats was not verified.
* Docling gives no page and no source paragraph index: paragraphs and tables are re-linked to python-docx body
  order by exact (whitespace-collapsed) text; unmatched items keep ``paragraph: null`` with a warning.
"""
import re
from importlib.metadata import version

from .. import policy
from .document import Coverage, build, char_warnings, warning

PARSER = f"docling-{version('docling')}-docx-1"
HEADING = {"title", "section_header"}
OTHER = {"page_header", "page_footer", "caption", "footnote", "picture", "formula", "code", "reference"}
UNIT = "part:word/document.xml"
EMU_PER_TWIP = 635

_converter = None


def converter():
    global _converter
    if _converter is None:
        from docling.datamodel.base_models import InputFormat
        from docling.document_converter import DocumentConverter
        _converter = DocumentConverter(allowed_formats=[InputFormat.DOCX])
    return _converter


def _norm(text):
    return re.sub(r"\s+", " ", text or "").strip()


def _local(tag):
    return tag.rsplit("}", 1)[-1]


def _body(path):
    """python-docx body order [('p', n, text) | ('tbl', n, None)] and embedded image area ratios."""
    import docx
    d = docx.Document(str(path))
    body = d.element.body
    out, np_, nt = [], 0, 0
    for el in body.iterchildren():
        tag = _local(el.tag)
        if tag == "p":
            np_ += 1
            out.append(("p", np_, _norm("".join(t.text or "" for t in el.iter() if _local(t.tag) == "t"))))
        elif tag == "tbl":
            nt += 1
            out.append(("tbl", nt, None))
    page = None
    try:
        s = d.sections[0]
        page = int(s.page_width) * int(s.page_height)  # EMU
    except Exception:
        pass
    ratios = []
    for el in body.iter():
        name = _local(el.tag)
        if name in ("inline", "anchor"):
            ext = next((c for c in el if _local(c.tag) == "extent"), None)
            try:
                cx, cy = int(ext.get("cx")), int(ext.get("cy"))
                ratios.append(round(min(cx * cy / page, 1.0), 4) if page else None)
            except (AttributeError, TypeError, ValueError):
                ratios.append(None)
        elif name == "pict":  # legacy VML picture: size not read here
            ratios.append(None)
    return out, ratios


def parse(path, meta, checkpoint, clock):
    from docling_core.types.doc import ContentLayer, PictureItem, TableItem, TextItem

    doc_id = meta["document_id"]
    checkpoint("PARSING", {"step": "DOCLING_DOCX"})
    res = converter().convert(str(path), raises_on_error=False)
    status = getattr(res.status, "value", str(res.status))
    if res.document is None or status == "failure":
        raise RuntimeError(f"DOCLING_{status}")
    body, ratios = _body(path)
    cursor = 0

    def link(kind, text=None):
        nonlocal cursor
        for i in range(cursor, len(body)):
            k, n, t = body[i]
            if k == kind and (kind == "tbl" or t == text):
                cursor = i + 1
                return n
        return None

    rows, warnings, unlinked, tables, pictures = [], [], [], 0, 0
    for item, _level in res.document.iterate_items(traverse_pictures=True, included_content_layers=set(ContentLayer)):
        label = getattr(item.label, "value", str(item.label))
        layer = getattr(getattr(item, "content_layer", None), "value", None)
        if isinstance(item, TableItem):
            tables += 1
            tno = link("tbl")
            if tno is None:
                unlinked.append(item.self_ref)
            tid = f"{doc_id}-T{tables:03d}"
            seen = set()
            for c in item.data.table_cells:
                text = (c.text or "").strip()
                r, col = c.start_row_offset_idx, c.start_col_offset_idx
                if not text or (r, col) in seen:
                    continue
                seen.add((r, col))
                ann = {"table": {"tableId": tid, "row": r, "column": col, "rowSpan": c.row_span,
                                 "columnSpan": c.col_span, "columnHeader": bool(c.column_header),
                                 "rowHeader": bool(c.row_header)},
                       "docling": {"ref": item.self_ref, "label": label}}
                rows.append({"blockId": f"{tid}-r{r}c{col}", "documentId": doc_id, "kind": "TABLE_CELL",
                             "locationKind": "DOCX_TABLE_CELL",
                             "location": {"paragraph": None, "table": tno, "row": r, "column": col, "page": None},
                             "text": text, "annotation": ann})
            continue
        if isinstance(item, PictureItem):
            pictures += 1
            continue
        if not isinstance(item, TextItem):
            continue
        text = (item.orig or item.text or "").strip()
        if not text:
            continue
        kind = "HEADING" if label in HEADING else ("OTHER" if label in OTHER or layer == "furniture" else "TEXT")
        para = link("p", _norm(text))
        if para is None:
            unlinked.append(item.self_ref)
        ann = {"docling": {"ref": item.self_ref, "label": label, "contentLayer": layer}}
        if item.text != text:
            ann["docling"]["cleanedText"] = item.text
        if label == "list_item":
            marker = getattr(item, "marker", None) or ""
            ann["listMarker"] = {"marker": marker, "enumerated": bool(getattr(item, "enumerated", False)),
                                 "inText": bool(marker) and text.startswith(marker),
                                 "source": "DOCLING_LIST_ITEM_MARKER"}
        rows.append({"blockId": f"{doc_id}-d{len(rows) + 1:05d}", "documentId": doc_id, "kind": kind,
                     "locationKind": "DOCX_PARAGRAPH",
                     "location": {"paragraph": para, "table": None, "row": None, "column": None, "page": None},
                     "text": text, "annotation": ann})
    cov = Coverage()
    cov.ok(UNIT)
    if unlinked:
        warnings.append(warning("DOCX_PARAGRAPH_NOT_LINKED", [UNIT],
                                f"원문 문단·표 순번에 연결하지 못한 Docling 항목 {len(unlinked)}개는 paragraph/table이 null입니다."))
    if any(r is None for r in ratios):
        cov.part("IMAGE_SIZE_UNKNOWN", UNIT)
        warnings.append(warning("IMAGE_SIZE_UNKNOWN", [UNIT]))
    if any(r is not None and r >= policy.IMAGE_AREA_RATIO_PARTIAL for r in ratios):
        cov.part("LARGE_IMAGE_NOT_READ", UNIT)
        warnings.append(warning("LARGE_IMAGE_NOT_READ", [UNIT]))
    elif ratios:
        warnings.append(warning("SMALL_IMAGES_NOT_READ", [UNIT]))
    auto = [r["blockId"] for r in rows if r["annotation"].get("listMarker", {}).get("marker")
            and not r["annotation"]["listMarker"]["inText"]]
    if auto:
        warnings.append(warning("LIST_MARKER_NOT_IN_TEXT", [UNIT],
                                f"자동 번호 {len(auto)}개는 문단 text에 없고 블록 주석 listMarker에만 있습니다(후처리 입력에는 들어가지 않음)."))
    if status == "partial_success":
        cov.part("DOCLING_PARTIAL_SUCCESS", UNIT)
    cw, report = char_warnings(rows, lambda r: UNIT, cov)
    warnings += cw
    warnings.append(warning("PAGE_NOT_AVAILABLE", [UNIT], "DOCX는 쪽 번호가 없습니다(page:null). 원문 위치는 문단·표 순번입니다."))
    units = [{"unit": UNIT, "status": "TEXT" if rows else "EMPTY", "blockCount": len(rows), "tables": tables,
              "pictures": pictures, "imageAreaRatios": ratios, "doclingStatus": status}]
    return build(meta, rows, cov, warnings, processing_units=units, text_source="DOCX_XML", char_report=report,
                 ext={"parserConfig": {"backend": "docling-msword", "pdfPipeline": False, "ocr": False,
                                       "blockText": "orig"}})
