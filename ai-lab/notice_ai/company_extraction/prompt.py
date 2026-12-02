"""Version-pinned company extraction prompt and the exact GMS request body. Pure functions; nothing is sent.

Input text: one header line per fact the BE declared, then every block as ``[n] text`` in document order. Table
cells carry ``(표 t r행 c열)`` so the model can keep a row together. The model returns block numbers and verbatim
source text only; every number, date and status in the result is read later from the restored source text by
post-processing, never taken from the model's wording.
"""
from .. import ENDPOINT, MODEL
from ..prompts import response_request
from ..util import sha256_json, sha256_text
from . import FIELD_SET_VERSION, PROMPT_VERSION
from .fields import DOCUMENT_KIND, FIELDS, PARTY_ROLE, PERFORMANCE_STATUS

MAX_INPUT_CHARS = 30000      # local cap of the input text, not a measured model limit
MAX_OUTPUT_TOKENS = 4000     # local cap; a truncated answer comes back as status "incomplete" and is FAILED
CALL_POLICY = ("AI가 호출하지 않았다. BE가 호출 전 횟수 확보와 예산 확인 후 호출한다. 같은 문서·내용 버전에서 자동 재시도와 다시 처리를 합해 최대 3회다. "
               "자동 재시도는 요청 미전송이 확실한 연결 실패와 429만 허용하며 Retry-After가 없으면 30초 × 누적 호출 수만큼 기다린다. "
               "읽기 시간 초과·5xx·응답 중 끊김과 결과 불명확 호출도 횟수에 남기며 자동 재시도하지 않는다. "
               "예산 장치 연결·검증 전에는 DOCUMENT_EXTRACTION_ENABLED를 OFF로 유지한다. 응답 수신 후 postprocess 실패는 보관한 응답으로만 재처리한다. "
               "요청 본문을 바꾸면 requestSha256이 달라져 후처리에서 거절된다.")

INSTRUCTIONS = f"""너는 기업 증빙 문서(계약서·실적증명서·인증서)에서 사업 실적과 인증 후보를 찾는 추출기다. 판정·계산·추정은 하지 않는다.

입력: 첫 줄들은 BE가 신고한 문서 유형과 요청 후보 유형이다. 이어서 문서 블록이 "[n] 텍스트" 형식으로 문서 순서대로 온다. 표 셀은 "[n] (표 t r행 c열) 텍스트"다.

출력: 아래 JSON 객체 하나만 출력한다.
{{"documentKind": {{"value": "{'|'.join(DOCUMENT_KIND)}", "text": "근거 원문", "src": n}} 또는 null,
 "candidates": [{{"type": "PROJECT|CERTIFICATION", "fields": {{필드명: 필드값 또는 null}}, "review": ["사유 코드"]}}],
 "notFound": ["요청 유형 중 문서에서 찾지 못한 유형"],
 "review": ["문서 전체에 대한 사유 코드"]}}

필드값: {{"text": "원문 그대로의 부분 문자열", "src": n}}. 열거형 필드는 {{"value": "열거값", "text": "그 값의 근거가 되는 원문 표현", "src": n}}.
PROJECT 필드: {', '.join(FIELDS['PROJECT'])}
 - performanceStatus 값: {'|'.join(PERFORMANCE_STATUS)}. partyRole 값: {'|'.join(PARTY_ROLE)}.
CERTIFICATION 필드: {', '.join(FIELDS['CERTIFICATION'])}

규칙:
1. text는 src 번호 블록 안에 있는 연속된 원문을 글자 그대로 옮긴다. 숫자·단위·기호·날짜 형식을 바꾸거나 계산하거나 한글 숫자를 아라비아 숫자로 바꾸지 않는다. 값이 걸친 블록이 여러 개면 값이 있는 블록 하나만 고른다.
2. 원문에 없는 값은 null로 둔다. 다른 필드나 다른 사업의 값으로 채우지 않는다.
3. 계약 체결만 적힌 문서는 performanceStatus를 CONTRACTED로 둔다. 준공·완료·검수 같은 완료 표현이 원문에 있을 때만 COMPLETED다. 기간 종료일이 지났다는 이유로 완료로 추정하지 않는다.
4. 인증서의 발급일(발행일)은 issueDate다. 유효기간 종료일이 원문에 따로 있을 때만 validUntil을 채운다. 발급일을 유효기간으로 쓰지 않는다.
5. 공동수급 전체 계약금액은 totalAmount, 이 기업 몫으로 원문에 적힌 금액만 shareAmount다. 지분율로 금액을 계산하지 않는다. 몫이 적혀 있지 않으면 shareAmount는 null이다.
6. 표에서는 같은 행의 값만 같은 사업으로 묶는다. 다른 행·다른 표의 금액·기간을 가져오지 않는다. 표 머리글·항목 이름은 값이 아니다.
7. 기간이 "시작 ~ 종료"처럼 한 블록에 있으면 periodStart·periodEnd(또는 validFrom·validUntil)의 text에 각 날짜 부분만 넣는다. 날짜가 상대 표현(계약일로부터 6개월 등)이거나 모호하면 null로 두고 review에 DATE_AMBIGUOUS를 넣는다.
8. 대표자 성명·주민등록번호·전화번호·개인 주소 같은 개인정보는 어떤 필드에도 넣지 않는다.
9. 요청 후보 유형에 없는 유형은 출력하지 않는다. 찾지 못한 요청 유형은 notFound에 넣는다.
"""

INSTRUCTIONS_SHA256 = sha256_text(INSTRUCTIONS)


def input_text(blocks, document_type, types, max_chars, on_overflow, *, json_hint=False):
    """-> (text, sent_blocks, input_meta). Raises ValueError('INPUT_TOO_LONG') when REJECT and over the cap."""
    header = f"문서 유형(BE 신고): {document_type}\n요청 후보 유형: {', '.join(types)}"
    if json_hint:
        header = "출력 형식: JSON\n" + header
    lines, sent, total = [], [], len(header)
    for b in blocks:
        cell = f"(표 {b['location'].get('table')} {b['row']}행 {b['column']}열) " if b["table"] is not None else ""
        line = f"[{b['n']}] {cell}{b['text']}"
        if total + 1 + len(line) > max_chars:
            if on_overflow == "REJECT":
                raise ValueError("INPUT_TOO_LONG")
            break
        lines.append(line)
        sent.append(b)
        total += 1 + len(line)
    cut = blocks[len(sent):]
    meta = {"blocksTotal": len(blocks), "blocksSent": len(sent), "inputChars": total, "maxInputChars": max_chars,
            "onOverflow": on_overflow, "truncated": bool(cut),
            "truncatedBlockIds": [b["blockId"] for b in cut][:50], "truncatedBlockCount": len(cut)}
    return "\n".join([header] + lines), sent, meta


def instructions(extended=False):
    if not extended:
        return INSTRUCTIONS
    return INSTRUCTIONS + """
추가 계약 company-fields-local-0.2:
PROJECT에 completedDate를 추가한다. 실제 준공일·완료일의 원문 날짜만 인용한다.
계약기간 종료일, 낙찰일, 준공예정일로 대체하지 않는다. 완료 근거가 없으면 null이다.
contractDate에는 계약 체결일만 인용하고 낙찰일로 대체하지 않는다.
CERTIFICATION에 noExpiry를 추가한다. 원문에 무기한·유효기간 없음·유효기간 제한 없음·만료일 없음이
명시된 경우만 {"text":"정확한 무기한 표현", "src":n}으로 반환한다. 그 외에는 null이다.
validUntil이 없다는 이유로 무기한으로 추정하지 않는다. 무기한은 시작 조건 충족을 뜻하지 않는다.
"""


def build_request(text, extended=False):
    req = response_request(MODEL, instructions(extended), text, MAX_OUTPUT_TOKENS)
    return req, sha256_json(req)


def prompt_spec():
    """Everything that shapes a request, for the BE to pin."""
    return {"promptVersion": PROMPT_VERSION, "fieldSetVersion": FIELD_SET_VERSION, "model": MODEL, "endpoint": ENDPOINT,
            "instructions": INSTRUCTIONS, "instructionsSha256": INSTRUCTIONS_SHA256,
            "maxOutputTokens": MAX_OUTPUT_TOKENS, "maxInputChars": MAX_INPUT_CHARS,
            "input": "header lines + '\\n'.join(f'[{n}] (표 t r행 c열)? {projected block text}')",
            "requestOptions": {"reasoning": {"effort": "low"}, "text": {"format": {"type": "json_object"}},
                               "store": False},
            "fields": {t: list(f) for t, f in FIELDS.items()},
            "liveVerification": {"status": "NOT_RUN",
                                 "note": "실제 GMS 응답으로 이 프롬프트의 추출 품질을 측정하지 않았다(합성 응답 시험만)."}}
