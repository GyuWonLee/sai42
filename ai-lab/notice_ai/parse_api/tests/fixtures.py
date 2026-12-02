"""Synthetic test files (no private data). Public notice files are read from ai-lab/data/opportunity_v2/raw."""
import io
import zipfile
from pathlib import Path

AI_LAB = Path(__file__).resolve().parents[3]
RAW = AI_LAB / "data" / "opportunity_v2" / "raw"
PUBLIC = {"H1.pdf": "PDF", "J2.pdf": "PDF", "D1.hwpx": "HWPX"}

COMPANY_LINES = [
    "합성 기업 문서 — 계약실적증명서(시험용, 실제 기업 아님)",
    "발주기관: 가상시청 정보통신과",
    "사업명: 가상 민원 문서 검색 시스템 구축",
    "계약기간: 2025-01-01 ~ 2025-08-31",
    "계약금액: 금 삼억원정 (300,000,000원, 부가세 포함)",
    "수행 상태: 준공 완료",
]


def _png_bytes():
    import pymupdf
    pix = pymupdf.Pixmap(pymupdf.csRGB, pymupdf.IRect(0, 0, 64, 64), False)
    pix.clear_with(200)
    return pix.tobytes("png")


def make_all(folder):
    import pymupdf
    folder = Path(folder)
    png = _png_bytes()

    doc = pymupdf.open()
    page = doc.new_page()
    for i, line in enumerate(COMPANY_LINES):
        page.insert_text((60, 80 + 24 * i), line, fontname="korea", fontsize=11)
    doc.save(folder / "company.pdf")

    # Mixed: text page, image-only page (scan stand-in), page with nothing at all.
    doc = pymupdf.open()
    doc.new_page().insert_text((72, 72), "Page one has a text layer.")
    doc.new_page().insert_image(pymupdf.Rect(50, 50, 500, 700), stream=png)
    doc.new_page()
    doc.save(folder / "mixed.pdf")

    doc = pymupdf.open()
    doc.new_page().insert_image(pymupdf.Rect(50, 50, 500, 700), stream=png)
    doc.save(folder / "scan.pdf")

    doc = pymupdf.open()
    for i in range(1, 6):
        doc.new_page().insert_text((72, 72), f"Numbered page {i} body text.")
    doc.save(folder / "five.pdf")

    (folder / "corrupt.pdf").write_bytes(b"%PDF-1.7\n1 0 obj << /Type /Catalog >> broken\n")
    (folder / "notpdf.pdf").write_text("plain text pretending to be a pdf", encoding="utf-8")
    (folder / "image.png").write_bytes(png)
    pix = pymupdf.Pixmap(png)
    (folder / "photo.jpg").write_bytes(pix.tobytes("jpeg"))

    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("[Content_Types].xml", '<?xml version="1.0"?><Types/>')
        z.writestr("word/document.xml", '<?xml version="1.0"?><w:document xmlns:w="w"/>')
    (folder / "doc.docx").write_bytes(buf.getvalue())

    # Minimal synthetic HWPX (mimetype + one section with a paragraph and a one-cell table).
    hp = "http://www.hancom.co.kr/hwpml/2011/paragraph"
    section = (f'<?xml version="1.0" encoding="UTF-8"?><hs:sec xmlns:hs="http://www.hancom.co.kr/hwpml/2011/section"'
               f' xmlns:hp="{hp}"><hp:p><hp:run><hp:t>합성 HWPX 본문 문단</hp:t></hp:run></hp:p>'
               f'<hp:p><hp:run><hp:tbl><hp:tr><hp:tc><hp:subList><hp:p><hp:run><hp:t>표 안 문단</hp:t></hp:run></hp:p>'
               f'</hp:subList></hp:tc></hp:tr></hp:tbl></hp:run></hp:p></hs:sec>')
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("mimetype", "application/hwp+zip", compress_type=zipfile.ZIP_STORED)
        z.writestr("Contents/section0.xml", section)
    (folder / "synthetic.hwpx").write_bytes(buf.getvalue())
    return folder
