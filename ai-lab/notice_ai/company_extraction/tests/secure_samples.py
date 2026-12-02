"""Synthetic structured fixtures shared by Python tests and BE wire-contract evidence."""
from .. import samples as S
from ..security import PROMPT


def request(lines=None, certificate=False):
    lines = lines if lines is not None else [
        '용역 계약서', '사업명: 가상기업 문서관리 구축', '업체명: 가상기업 주식회사',
        '발주기관: 가상기업 주식회사', '대표자: 홍가상', '담당자: 김가상',
        '주소: 서울특별시 가상구 가상로 123 405호', '연락처: 010-0000-0000',
        '이메일: synthetic@example.test', '계좌번호: 123-456789-01234',
        '계약금액: 300,000,000원', '계약기간: 2025. 1. 2. ~ 2025. 8. 31.',
        '인증번호: ISMS-SYN-2024-017', '수행상태: 준공',
    ]
    rows = [(f'SYN-b{i}', 'PDF_BLOCK', 'TEXT', {'page':1,'block':i,'bbox':[0.,0.,1.,1.]},t)
            for i,t in enumerate(lines)]
    doc = S._document('SECURE', 'PDF', rows, 'synthetic')
    if not lines: doc['documentStatus'] = 'NO_TEXT'
    body = S.request('C3' if certificate else 'C1', doc=doc)
    body['extractionSchemaMajor'] = 1
    body['versions']['promptVersion'] = PROMPT
    body['versions']['profileFieldsVersion'] = '2026-11-05.v6'
    return body
