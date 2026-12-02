"""Content-signature format detection. Extensions and client MIME types are not trusted.

PDF/HWP/HWPX reuse ``ingest.detect_format``; DOCX, PNG and JPEG are added here. JPG is a declared alias of JPEG.
"""
import zipfile

from ..ingest import detect_format as _ingest_detect

DECLARED = ("PDF", "HWP", "HWPX", "DOCX", "PNG", "JPG", "JPEG", "OTHER")

# What this build does with each detected format.
PARSEABLE = ("PDF", "HWPX")
UNSUPPORTED_REASON = {
    "HWP": "LEGACY_HWP_NOT_IN_SERVICE_SCOPE",  # existing hwp5 parser kept, not offered by this API
    "DOCX": "DOCX_PARSER_NOT_READY",
    "PNG": "OCR_NOT_AVAILABLE",
    "JPEG": "OCR_NOT_AVAILABLE",
    None: "UNKNOWN_CONTENT_SIGNATURE",
}


def normalize_declared(fmt):
    return "JPEG" if fmt == "JPG" else fmt


def detect(path):
    """PDF | HWP | HWPX | DOCX | PNG | JPEG | None."""
    with open(path, "rb") as f:
        head = f.read(8)
    if head.startswith(b"\x89PNG\r\n\x1a\n"):
        return "PNG"
    if head.startswith(b"\xff\xd8\xff"):
        return "JPEG"
    found = _ingest_detect(path)
    if found:
        return found
    if head.startswith(b"PK\x03\x04"):
        try:
            with zipfile.ZipFile(path) as z:
                names = set(z.namelist())
        except zipfile.BadZipFile:
            return None
        if "[Content_Types].xml" in names and "word/document.xml" in names:
            return "DOCX"
        bundle = bundle_members(path)
        if bundle:
            return bundle[0]
    return None


BUNDLE_MAX_MEMBERS = 30
BUNDLE_MAX_BYTES = 300 * 1024 * 1024


def member_name(info):
    """Readable member name. Korean archives often store CP949 names without the UTF-8 flag."""
    if info.flag_bits & 0x800:
        return info.filename
    try:
        return info.filename.encode("cp437").decode("cp949")
    except (UnicodeEncodeError, UnicodeDecodeError):
        return info.filename


def _member_kind(head, z, info):
    if head.startswith(b"%PDF-"):
        return "PDF"
    if head.startswith(b"PK\x03\x04"):
        import io
        try:
            with zipfile.ZipFile(io.BytesIO(z.read(info))) as inner:
                mime = inner.read("mimetype").decode("ascii", errors="replace").strip().lower()
            return "HWPX" if "hwp" in mime else None
        except (KeyError, zipfile.BadZipFile):
            return None
    return None


def bundle_members(path):
    """(format, [(info, readable name)], [names not read]) for a plain ZIP that bundles notice documents.

    Some notices attach every document as one ZIP. HWPX members are read when there is at least one (other
    members are reported as not read); otherwise a ZIP of PDF files only is read as one PDF. Members follow
    their readable names in order. Anything else is None (unsupported, as before)."""
    try:
        with zipfile.ZipFile(path) as z:
            infos = [i for i in z.infolist() if not i.is_dir()]
            if not infos or len(infos) > BUNDLE_MAX_MEMBERS or sum(i.file_size for i in infos) > BUNDLE_MAX_BYTES:
                return None
            if any(i.flag_bits & 0x1 for i in infos):
                return None
            kinds = {}
            for info in infos:
                with z.open(info) as member:
                    kinds[info.filename] = _member_kind(member.read(8), z, info)
    except (zipfile.BadZipFile, OSError, RuntimeError, NotImplementedError):
        return None
    named = sorted(((i, member_name(i)) for i in infos), key=lambda pair: pair[1])
    for fmt in ("HWPX", "PDF"):
        chosen = [(i, n) for i, n in named if kinds[i.filename] == fmt]
        if chosen and (fmt == "HWPX" or len(chosen) == len(named)):
            return fmt, chosen, [n for i, n in named if kinds[i.filename] != fmt]
    return None


def pdf_bundle_members(path):
    """Readable member names when the file is a ZIP of PDF files only, else None."""
    bundle = bundle_members(path)
    return [n for _, n in bundle[1]] if bundle and bundle[0] == "PDF" else None
