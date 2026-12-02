"""Format routing for the integrated parser. Same signature and status rules as ``parse_api.parser.parse_file``:
document problems become documentStatus (never an exception); only the caller's checkpoint may raise.

Imported in the parser child (task-102 env). Parser libraries are imported only inside the format modules.
"""
import time

from ...parse_api.formats import UNSUPPORTED_REASON, detect, normalize_declared
from ...parse_api.parser import parser_library_versions
from .document import FAILED, UNSUPPORTED, not_parsed

# Formats this build parses and the module that reads each.
MODULES = {"PDF": "pdf", "HWPX": "hwpx", "DOCX": "docx"}
REASON = dict(UNSUPPORTED_REASON, PNG="OCR_NOT_ENABLED", JPEG="OCR_NOT_ENABLED")


def _module(fmt):
    import importlib
    return importlib.import_module(f"{__name__}.{MODULES[fmt]}")


def library_versions():
    out = parser_library_versions()
    from importlib.metadata import PackageNotFoundError, version
    for name in ("python-hwpx", "docling", "docling-core", "python-docx"):
        try:
            out[name] = version(name)
        except PackageNotFoundError:
            out[name] = None
    return out


def probe(formats=("PDF", "HWPX", "DOCX")):
    """{format: {state: READY|UNAVAILABLE, parserVersion, reason}} by importing each format module."""
    out = {}
    for fmt in formats:
        try:
            out[fmt] = {"state": "READY", "parserVersion": _parser_version(fmt), "reason": None}
        except Exception as ex:  # missing library -> that format only is unavailable
            out[fmt] = {"state": "UNAVAILABLE", "parserVersion": None, "reason": type(ex).__name__}
    return out


def _parser_version(fmt):
    if fmt == "PDF":
        # Block extraction is ingest's pymupdf-blocks-1 unchanged; the added page checks are versioned by
        # pipelineVersion and extensions.integration.version.
        from ...ingest import PARSERS
        import pymupdf  # noqa: F401
        return PARSERS[".pdf"]
    mod = _module(fmt)
    if fmt == "DOCX":
        import docx  # noqa: F401
        import docling.document_converter  # noqa: F401  (the converter itself, not only the data model)
    else:
        import hwpx  # noqa: F401
    return mod.PARSER


def parse_document(path, *, parse_result_id, document_id, content_version, document_domain, file_sha256,
                   declared_format, requested_outputs, enabled_formats=("PDF", "HWPX", "DOCX"),
                   checkpoint=None, clock=time.monotonic):
    checkpoint = checkpoint or (lambda stage, progress: None)
    declared = normalize_declared(declared_format)
    detected = detect(path)
    meta = {"parse_result_id": parse_result_id, "document_id": document_id, "content_version": content_version,
            "document_domain": document_domain, "file_sha256": file_sha256, "declared": declared_format,
            "declared_normalized": declared, "detected": detected, "parser_version": None,
            "parser_libraries": library_versions(), "requested_outputs": list(requested_outputs)}
    checkpoint("VALIDATING", None)
    if detected != declared:
        return not_parsed(meta, UNSUPPORTED, "DECLARED_FORMAT_MISMATCH", "신고 형식과 파일 내용 시그니처가 다릅니다.")
    if detected not in MODULES:
        return not_parsed(meta, UNSUPPORTED, REASON.get(detected, "UNKNOWN_CONTENT_SIGNATURE"),
                          "이 형식은 통합 파싱 기본 경로에서 읽지 않습니다(OCR 꺼짐·구형 HWP 미지원).")
    if detected not in enabled_formats:
        return not_parsed(meta, UNSUPPORTED, f"{detected}_PARSER_NOT_READY",
                          "이 형식의 파서가 준비되지 않았습니다. 다른 형식 처리에는 영향이 없습니다.")
    try:
        meta["parser_version"] = _parser_version(detected)
    except Exception as ex:
        return not_parsed(meta, UNSUPPORTED, f"{detected}_PARSER_NOT_READY",
                          "이 형식의 파서 라이브러리를 불러오지 못했습니다.", type(ex).__name__)
    checkpoint("PARSING", None)
    try:
        doc = _module(detected).parse(path, meta, checkpoint, clock)
    except Exception as ex:  # unreadable file: a recorded document state, not a job failure
        return not_parsed(meta, FAILED, "PARSER_ERROR", "파일을 여는 중 오류가 났습니다(손상·암호화 가능).",
                          type(ex).__name__)
    checkpoint("SEGMENTING", None)
    return doc
