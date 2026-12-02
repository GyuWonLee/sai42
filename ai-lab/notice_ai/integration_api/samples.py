"""Synthetic test documents (no real company or notice text). Run with the parser interpreter (task-102 env):

  <parser-python> -m notice_ai.integration_api.samples OUT_DIR

Writes and prints {name: {path, sha256, sizeBytes, origin}}:
  company_contract.pdf  합성 기업 계약실적증명서 (Korean text layer, 1 page)
  list_numbering.docx   목록 표식 회귀: 직접 입력 "1." "3)" + Word 자동 번호 + 병합 셀 표
  empty.docx            빈 DOCX (NO_TEXT)
"""
import hashlib
import json
import sys
import zipfile
from pathlib import Path

COMPANY_LINES = [
    "계약실적증명서 (합성 예시)",
    "업체명: 가나다소프트 주식회사 (가상)",
    "계약명: 합성 공공데이터 수집 시스템 구축",
    "계약기간: 2024. 03. 01. ~ 2024. 12. 31.",
    "계약금액: 금 384,500,000원 (부가세 포함)",
    "지분율: 60% (공동수급 대표사)",
    "하도급 실적이 아님을 확인합니다.",
]


def company_pdf(path):
    import pymupdf
    doc = pymupdf.open()
    page = doc.new_page()
    for i, line in enumerate(COMPANY_LINES):
        page.insert_text((60, 80 + 28 * i), line, fontname="korea", fontsize=11)
    doc.save(str(path))


def list_docx(path):
    import docx
    d = docx.Document()
    d.add_heading("1. 입찰 참가자격", level=1)
    d.add_paragraph("1. 직접 입력한 번호 항목: 소프트웨어사업자 등록")
    d.add_paragraph("3) 괄호 번호 항목: 최근 3년 이내 유사 실적 1건 이상")
    d.add_paragraph("자동 번호 첫째: 공동수급 시 구성원 모두 자격 보유", style="List Number")
    d.add_paragraph("자동 번호 둘째: 부정당업자 제재 기간 중인 자는 참가할 수 없음", style="List Number")
    d.add_paragraph("글머리 항목: 제출서류는 별표 참조", style="List Bullet")
    t = d.add_table(rows=3, cols=3)
    t.cell(0, 0).text, t.cell(0, 1).text, t.cell(0, 2).text = "구분", "배점", "비고"
    t.cell(1, 0).text, t.cell(1, 1).text = "기술평가", "70"
    t.cell(2, 0).text, t.cell(2, 1).text = "가격평가", "30"
    merged = t.cell(1, 2).merge(t.cell(2, 2))
    merged.text = "가. 세부 기준은 별첨"
    d.save(str(path))


def empty_docx(path):
    import docx
    docx.Document().save(str(path))


def tail_hwpx(path):
    """Minimal synthetic HWPX: text after a child element must survive extraction."""
    section = ('<?xml version="1.0" encoding="UTF-8"?>'
               '<hs:sec xmlns:hs="http://www.hancom.co.kr/hwpml/2011/section" '
               'xmlns:hp="http://www.hancom.co.kr/hwpml/2011/paragraph">'
               '<hp:p><hp:run><hp:t>합성 원문 앞<hp:lineBreak/>원문 뒤 누락 금지</hp:t></hp:run></hp:p>'
               '</hs:sec>')
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("mimetype", "application/hwp+zip", compress_type=zipfile.ZIP_STORED)
        z.writestr("Contents/section0.xml", section)


def main(out):
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    made = {}
    for name, fn in (("company_contract.pdf", company_pdf), ("list_numbering.docx", list_docx),
                     ("empty.docx", empty_docx), ("tail.hwpx", tail_hwpx)):
        p = out / name
        fn(p)
        data = p.read_bytes()
        made[name] = {"path": str(p), "sha256": hashlib.sha256(data).hexdigest(), "sizeBytes": len(data),
                      "origin": "SYNTHETIC"}
    print(json.dumps(made, ensure_ascii=True))


if __name__ == "__main__":
    main(sys.argv[1])
