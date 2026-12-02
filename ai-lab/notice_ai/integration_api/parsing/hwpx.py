"""HWPX with python-hwpx 6.8.0 (Apache-2.0) TextExtractor, read-only. Replaces ``ingest._parse_hwpx`` on this path.

Why (task 102/104 I6): the existing parser reads only ``hp:t.text`` and drops the characters that follow a child
element inside ``hp:t`` (tab, line break, ...): 213 characters in E1 (S04), 220 in L4 (S05). TextExtractor reads
them. Paragraph numbering is the same as ingest (1-based over every ``hp:p`` of the section in document order,
nested table paragraphs included), so blockIds keep the ingest pattern; ``parserVersion`` differs, hence new
blocksSha256 / spanKeys / parseResultId. Old results are not touched.

Table cells: row/column from ``hp:cellAddr`` and spans from ``hp:cellSpan`` of the nearest enclosing ``hp:tc``.
Mapping logic follows task 102's ``adapters/hwpx_lib.py`` (not imported: experiment code stays read-only).
"""
from importlib.metadata import version
from pathlib import Path

from .. import policy
from .document import Coverage, build, char_warnings, warning

PARSER = f"python-hwpx-{version('python-hwpx')}-textextractor-1"


def _local(tag):
    return tag.rsplit("}", 1)[-1]


def _child(el, name):
    return next((c for c in el if _local(c.tag) == name), None)


def _int(v, default=None):
    try:
        return int(v)
    except (TypeError, ValueError):
        return default


def _images(section_el):
    """[(ratio|None)] per hp:pic: picture size / page size of the section (HWPUNIT both)."""
    page = next((e for e in section_el.iter() if _local(e.tag) == "pagePr"), None)
    pw, ph = (_int(page.get("width")), _int(page.get("height"))) if page is not None else (None, None)
    out = []
    for pic in (e for e in section_el.iter() if _local(e.tag) == "pic"):
        sz = _child(pic, "sz")
        w, h = (_int(sz.get("width")), _int(sz.get("height"))) if sz is not None else (None, None)
        out.append(round(min(w * h / (pw * ph), 1.0), 4) if w and h and pw and ph else None)
    return out


def parse(path, meta, checkpoint, clock):
    from hwpx.tools.text_extractor import TextExtractor, build_parent_map

    doc_id = meta["document_id"]
    rows, units, warnings = [], [], []
    cov = Coverage()
    small, large, unknown = [], [], []
    checkpoint("PARSING", {"step": "HWPX_SECTIONS"})
    with TextExtractor(path) as ex:
        sections = list(ex.iter_sections())
        if not sections:
            raise ValueError("no section")
        for sec in sections:
            unit = f"section:{sec.name}"
            stem = Path(sec.name).stem
            parents = build_parent_map(sec.element)
            tables = [e for e in sec.element.iter() if _local(e.tag) == "tbl"]
            table_no = {id(t): i for i, t in enumerate(tables, 1)}
            cell_para = {}
            count = 0
            for para in ex.iter_paragraphs(sec):
                text = para.text(object_behavior="skip").strip()
                if not text:
                    continue
                tc = tbl = None
                node = parents.get(para.element)
                while node is not None and tbl is None:
                    name = _local(node.tag)
                    if name == "tc" and tc is None:
                        tc = node
                    elif name == "tbl":
                        tbl = node
                    node = parents.get(node)
                n = para.index + 1
                loc = {"section": sec.name, "paragraph": n, "page": None,
                       "table": table_no[id(tbl)] if tbl is not None else None, "row": None, "column": None}
                ann, kind = {}, "TEXT"
                if tc is not None:
                    addr, span = _child(tc, "cellAddr"), _child(tc, "cellSpan")
                    if addr is None:
                        warnings.append(warning("CELL_ADDRESS_MISSING", [unit],
                                                f"표 셀 주소(cellAddr)가 없는 문단이 있습니다: paragraph {n}"))
                    else:
                        row, col = _int(addr.get("rowAddr")), _int(addr.get("colAddr"))
                        key = (loc["table"], row, col)
                        cell_para[key] = cell_para.get(key, 0) + 1
                        loc.update(row=row, column=col)
                        kind = "TABLE_CELL"
                        ann["table"] = {"tableId": f"{doc_id}-{stem}-T{loc['table']:03d}", "row": row, "column": col,
                                        "rowSpan": _int(span.get("rowSpan"), 1) if span is not None else 1,
                                        "columnSpan": _int(span.get("colSpan"), 1) if span is not None else 1,
                                        "cellParagraph": cell_para[key]}
                rows.append({"blockId": f"{doc_id}-{stem}-P{n:04d}", "documentId": doc_id, "kind": kind,
                             "locationKind": "HWPX_PARAGRAPH", "location": loc, "text": text, "annotation": ann})
                count += 1
            imgs = _images(sec.element)
            rec = {"unit": unit, "blockCount": count, "tables": len(tables), "pictures": len(imgs),
                   "imageAreaRatios": imgs}
            if count:
                rec["status"] = "TEXT"
                cov.ok(unit)
                if any(r is None for r in imgs):
                    unknown.append(unit)
                    cov.part("IMAGE_SIZE_UNKNOWN", unit)
                if any(r is not None and r >= policy.IMAGE_AREA_RATIO_PARTIAL for r in imgs):
                    large.append(unit)
                    cov.part("LARGE_IMAGE_NOT_READ", unit)
                elif imgs:
                    small.append(unit)
            elif imgs:
                rec["status"] = "SCAN_OR_IMAGE_SUSPECTED"
                cov.not_read("SCAN_OR_IMAGE_SUSPECTED", unit)
            else:
                rec["status"] = "EMPTY_SECTION"
                cov.ok(unit)
            units.append(rec)
            checkpoint("PARSING", {"sectionsDone": len(units), "sectionsTotal": len(sections)})
    if large:
        warnings.append(warning("LARGE_IMAGE_NOT_READ", large))
    if small:
        warnings.append(warning("SMALL_IMAGES_NOT_READ", small))
    if unknown:
        warnings.append(warning("IMAGE_SIZE_UNKNOWN", unknown))
    cw, report = char_warnings(rows, lambda r: f"section:{r['location']['section']}", cov)
    warnings += cw
    warnings.append(warning("HEADING_HIERARCHY_NOT_EXTRACTED", [],
                            "제목 계층을 추출하지 않습니다. HWPX 블록 kind는 TEXT 또는 TABLE_CELL입니다."))
    return build(meta, rows, cov, warnings, processing_units=units, text_source="HWPX_XML", char_report=report,
                 ext={"parserConfig": {"objectBehavior": "skip", "includeNested": True}})
