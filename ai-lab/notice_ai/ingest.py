"""Input stage: accept existing extracted blocks or parse raw PDF/HWP/HWPX on CPU.

Document status keeps "no file", "unsupported", "parse failed" and "no text"
apart. OCR is out of scope, so a scanned PDF ends as NO_TEXT, never as an
empty-but-successful document.
"""
import re
import subprocess
import sys
import tempfile
import zipfile
from collections import OrderedDict
from pathlib import Path

from .util import read_json, sha256_file, sha256_json

PARSED = "PARSED"
NO_TEXT = "NO_TEXT"
UNSUPPORTED_FORMAT = "UNSUPPORTED_FORMAT"
PARSE_FAILED = "PARSE_FAILED"
FILE_NOT_FOUND = "FILE_NOT_FOUND"

PARSERS = {".pdf": "pymupdf-blocks-1", ".hwp": "hwp5proc-xml-1", ".hwpx": "hwpx-xml-1"}


def _blocks_sha(blocks):
    return sha256_json([[b["blockId"], b["location"], b["text"]] for b in blocks])


def _document(doc_id, fmt, parser, blocks, status, file_sha=None, source_path=None, error=None):
    return {
        "documentId": doc_id,
        "format": fmt,
        "sourcePath": source_path,
        "fileSha256": file_sha,
        "parserVersion": parser,
        "blocksSha256": _blocks_sha(blocks) if blocks else None,
        "blockCount": len(blocks),
        "status": status,
        "error": error,
    }


def load_extracted(input_path, manifest_path=None):
    """Existing extraction ({title, blocks}) plus optional manifest with file hashes."""
    data = read_json(input_path)
    files = {}
    if manifest_path:
        for d in read_json(manifest_path).get("documents", []):
            files[d["id"]] = d
    grouped = OrderedDict()
    for b in data["blocks"]:
        grouped.setdefault(b["documentId"], []).append(b)
    documents = []
    for doc_id, blocks in grouped.items():
        meta = files.get(doc_id, {})
        fmt = Path(meta["path"]).suffix.lstrip(".").upper() if meta.get("path") else "UNKNOWN"
        documents.append(_document(doc_id, fmt, "existing-extraction", blocks, PARSED,
                                   file_sha=meta.get("sha256"), source_path=meta.get("path")))
    return {
        "title": data["title"],
        "source": {"kind": "EXTRACTED_BLOCKS", "path": str(input_path), "sha256": sha256_file(input_path)},
        "documents": documents,
        "blocks": data["blocks"],
    }


def _parse_pdf(path, doc_id):
    try:
        import pymupdf as fitz  # the old `fitz` name prints a deprecation warning to stdout
    except ImportError:
        import fitz
    rows = []
    with fitz.open(path) as doc:
        for pi, page in enumerate(doc, 1):
            # Block numbers count empty blocks too, matching extract_opportunity_v2 IDs.
            for bi, b in enumerate(page.get_text("blocks"), 1):
                text = b[4].strip()
                if text:
                    rows.append({"blockId": f"{doc_id}-p{pi}-b{bi}", "documentId": doc_id,
                                 "location": {"page": pi, "block": bi, "bbox": list(b[:4])}, "text": text})
    return rows


def _parse_hwp(path, doc_id):
    from lxml import etree
    with tempfile.TemporaryDirectory() as td:
        xml = Path(td) / "doc.xml"
        proc = subprocess.run([sys.executable, "-c", "from hwp5.hwp5proc import main; main()",
                               "xml", "--output", str(xml), str(path)], capture_output=True)
        if proc.returncode:
            raise RuntimeError(proc.stderr.decode("utf-8", errors="replace")[-500:])
        paras = etree.parse(str(xml)).findall(".//Paragraph")
    rows = []
    for i, para in enumerate(paras, 1):
        text = "".join(el.text or "" for el in para.findall(".//Text")
                       if next(el.iterancestors("Paragraph"), None) is para).strip()
        if text:
            rows.append({"blockId": f"{doc_id}-P{i:04d}", "documentId": doc_id,
                         "location": {"paragraph": i, "page": None}, "text": text})
    return rows


def _parse_hwpx(path, doc_id):
    from lxml import etree
    rows = []
    with zipfile.ZipFile(path) as z:
        for section in sorted(n for n in z.namelist() if re.match(r"Contents/section\d+\.xml$", n)):
            root = etree.fromstring(z.read(section))
            tables = root.xpath('//*[local-name()="tbl"]')
            for i, para in enumerate(root.xpath('//*[local-name()="p"]'), 1):
                text = "".join(
                    el.text or "" for el in para.xpath('.//*[local-name()="t"]')
                    if next((a for a in el.iterancestors() if etree.QName(a).localname == "p"), None) is para
                ).strip()
                if not text:
                    continue
                table = next((a for a in para.iterancestors() if etree.QName(a).localname == "tbl"), None)
                rows.append({"blockId": f"{doc_id}-{Path(section).stem}-P{i:04d}", "documentId": doc_id,
                             "location": {"section": section, "paragraph": i, "page": None,
                                          "table": tables.index(table) + 1 if table is not None else None},
                             "text": text})
    return rows


def detect_format(path):
    """PDF / HWP / HWPX from the file content, None when it is none of them. The extension is not trusted."""
    with open(path, "rb") as f:
        head = f.read(8)
    if head.startswith(b"%PDF-"):
        return "PDF"
    if head == bytes.fromhex("D0CF11E0A1B11AE1"):  # OLE compound file: HWP 5.x
        return "HWP"
    if head.startswith(b"PK\x03\x04"):
        try:
            with zipfile.ZipFile(path) as z:
                mime = z.read("mimetype").decode("ascii", errors="replace").strip().lower()
        except (KeyError, zipfile.BadZipFile):
            return None
        return "HWPX" if "hwp" in mime else None
    return None


def load_raw(paths, title):
    documents, blocks = [], []
    stems = [Path(p).stem for p in paths]
    for raw in paths:
        path = Path(raw)
        suffix = path.suffix.lower()
        # Same stem with different extensions would collide in block IDs; keep the extension then.
        doc_id = path.stem if stems.count(path.stem) == 1 else path.name
        fmt = suffix.lstrip(".").upper() or "UNKNOWN"
        if not path.is_file():
            documents.append(_document(doc_id, fmt, None, [], FILE_NOT_FOUND, source_path=str(path)))
            continue
        file_sha = sha256_file(path)
        parser = PARSERS.get(suffix)
        if parser is None:
            documents.append(_document(doc_id, fmt, None, [], UNSUPPORTED_FORMAT, file_sha, str(path)))
            continue
        try:
            rows = {".pdf": _parse_pdf, ".hwp": _parse_hwp, ".hwpx": _parse_hwpx}[suffix](path, doc_id)
        except Exception as ex:  # parser failure is a recorded state, not a crash
            documents.append(_document(doc_id, fmt, parser, [], PARSE_FAILED, file_sha, str(path),
                                       error=f"{type(ex).__name__}: {str(ex)[:300]}"))
            continue
        documents.append(_document(doc_id, fmt, parser, rows, PARSED if rows else NO_TEXT, file_sha, str(path)))
        blocks += rows
    return {
        "title": title,
        "source": {"kind": "RAW_FILES", "paths": [str(p) for p in paths]},
        "documents": documents,
        "blocks": blocks,
    }


def input_manifest(notice_input):
    """Identity of what was read. Feeds cache keys and adoption checks."""
    docs = [{k: d[k] for k in ("documentId", "format", "fileSha256", "parserVersion", "blocksSha256", "status")}
            for d in notice_input["documents"]]
    manifest = {"title": notice_input["title"], "documents": docs}
    manifest["sha256"] = sha256_json(manifest)
    return manifest
