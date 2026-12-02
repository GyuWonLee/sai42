"""Closed structured-document projection. No NER claims, network or stored replacement map."""
import base64
import datetime
import hashlib
import re

from ..transmission_security import mask_text, wire_bytes, SecurityError
from ..transmission_security.core import SECRET, _normalized

POLICY = "company-structured-ko-1.0"
PROMPT = "company-extract-ko-0.3-secure-structured1"
SCHEMA = "company-extraction/v1"
MODEL_CONTRACT = "company-model-request-v1"
# A model/limit change requires a new reviewed contract ID, never an in-place override.
MODEL_CONTRACTS = {MODEL_CONTRACT: {"model": "gpt-6.1-sol", "maxOutputTokens": 4000}}
UNSUPPORTED = frozenset({'SECURITY_UNCLASSIFIED_INPUT', 'SECURITY_BUSINESS_VALUE_AMBIGUOUS', 'SECURITY_TABLE_METADATA'})
SUFFIX = ("\n보안 구조화 입력이다. [PII:...] 표식의 실제 내용을 추측하지 않는다. "
          "필드 text에는 제공된 표식을 포함한 정확한 부분 문자열과 src만 사용한다. 출력은 JSON이다.")
LABELS = {
    "성명":"PERSON", "이름":"PERSON", "대표자":"PERSON", "담당자":"PERSON",
    "주소":"ADDRESS", "소재지":"ADDRESS", "사업장주소":"ADDRESS", "사업장 주소":"ADDRESS",
    "업체명":"ORG", "기업명":"ORG", "상호":"ORG", "발주기관":"ORG", "발급기관":"ORG",
    "계약상대자":"ORG", "수급인":"ORG", "수행사":"ORG", "발주처":"ORG", "인증기관":"ORG",
    "계약건명":"TEXT", "사업명":"TEXT", "용역명":"TEXT", "인증명":"TEXT", "인증범위":"TEXT",
    "전화":"CONTACT", "연락처":"CONTACT", "이메일":"CONTACT", "계좌번호":"CONTACT",
    "주민등록번호":"CONTACT", "사업자등록번호":"CONTACT",
    "계약금액":"AMOUNT", "총액":"AMOUNT", "지분금액":"AMOUNT", "실적인정금액":"AMOUNT",
    "계약기간":"DATE", "수행기간":"DATE", "유효기간":"DATE", "계약일":"DATE", "발급일":"DATE",
    "착수일":"DATE", "준공일":"DATE", "완료일":"DATE", "최초 인증일":"DATE",
    "인증번호":"CERT", "인증서번호":"CERT", "인증규격":"CERT", "지분율":"RATE",
    "수행상태":"STATUS", "참여형태":"ROLE",
}
FIXED = {"용역 계약서", "계약서", "용역 실적 증명서", "실적증명서", "인증서",
         "정보보호 관리체계 인증서", "품질경영시스템 인증서", "(단위: 원)", "(단위: 천원)", "번호"}
FORMS = {
    "AMOUNT": r"(?:금\s*)?[0-9][0-9, .]*\s*(?:원|KRW|USD|달러)?(?:\s*\(부가가치세 포함\))?",
    "DATE": r"[0-9][0-9\s.년월일~/–—-]*",
    "CERT": r"(?:제\s*)?(?:ISMS(?:-P)?|QMS|EMS|ISO|KC|GS)[- /][A-Z0-9:./_-]{1,79}(?:\s*호)?",
    "RATE": r"(?:100|[0-9]{1,2})(?:\.[0-9]{1,6})?\s*%",
    "STATUS": r"(?:준공|완료|수행중|수행 중|계약|중단|해지|준공예정)",
    "ROLE": r"(?:단독|주계약자|공동수급|공동이행|분담이행|구성원)",
}


def project(blocks, extended=False):
    """Only fixed labels and full-match business values survive; all other prose refuses the request.

    Same values share a document-local marker. Original text/ranges stay solely in local blocks for
    deterministic postprocessing, never in modelRequest. Two-column key/value tables are supported.
    """
    from .fields import NO_EXPIRY_CUES
    labels = dict(LABELS)
    if extended:
        labels.update({"유효기간": "VALIDITY", "만료일": "VALIDITY", "실제 완료일": "DATE",
                       "실제 준공일": "DATE", "완수일": "DATE"})
    registry = {}
    cells = {(b['table'], b['row'], b['column']): b['text'] for b in blocks if b['table'] is not None}

    def value(text, kind, offset, spans):
        if not text.strip():
            raise SecurityError('SECURITY_UNCLASSIFIED_INPUT')
        if kind == 'VALIDITY':
            if text.strip() in NO_EXPIRY_CUES:
                return text
            kind = 'DATE'
        if kind in FORMS:
            if not re.fullmatch(FORMS[kind], text.strip()) or (kind == 'CERT' and not re.search(r'[0-9]',text)):
                raise SecurityError('SECURITY_BUSINESS_VALUE_AMBIGUOUS')
            if kind == 'AMOUNT' and len(re.findall(r'[0-9]',text)) > 12:
                raise SecurityError('SECURITY_BUSINESS_VALUE_AMBIGUOUS')
            if kind == 'DATE':
                numbers = re.findall(r'[0-9]+',text)
                if len(numbers) not in (3,6):
                    raise SecurityError('SECURITY_BUSINESS_VALUE_AMBIGUOUS')
                try:
                    for i in range(0,len(numbers),3):
                        if len(numbers[i]) != 4 or not 1900 <= int(numbers[i]) <= 2199:
                            raise ValueError()
                        datetime.date(*map(int,numbers[i:i+3]))
                except ValueError:
                    raise SecurityError('SECURITY_BUSINESS_VALUE_AMBIGUOUS') from None
            # Strong phone/identity detectors still win over a business label.
            if mask_text(text).spans:
                raise SecurityError('SECURITY_BUSINESS_VALUE_AMBIGUOUS')
            return text
        key = (kind, text.strip())
        if key not in registry:
            registry[key] = f'[PII:{kind}_{1 + sum(k[0] == kind for k in registry)}]'
        token = registry[key]
        spans.append((offset, offset+len(text), token, kind))
        return token

    result = []
    for b in blocks:
        original = b['text']
        normalized, _ = _normalized(original)
        if len(original) > 30000 or SECRET.search(normalized) or '[PII:' in normalized:
            raise SecurityError('SECURITY_INPUT_RESTRICTED')
        # Non-text metadata never travels to the model: only bounded integer table indices below.
        if b['table'] is not None and (type(b['row']) is not int or type(b['column']) is not int
                or type(b['location'].get('table')) is not int
                or any(not 0 <= n <= 10000 for n in (b['row'],b['column'],b['location']['table']))):
            raise SecurityError('SECURITY_TABLE_METADATA')
        spans = []
        if original in FIXED or original in labels:
            sent = original
        elif b['table'] is not None and b['column'] == 1 and cells.get((b['table'],b['row'],0)) in labels:
            sent = value(original, labels[cells[b['table'],b['row'],0]], 0, spans)
        else:
            lines = []
            cursor = 0
            for line in original.splitlines(keepends=True):
                content = line.rstrip('\r\n'); ending = line[len(content):]
                if not content.strip():
                    lines.append(line);cursor += len(line);continue
                m = re.fullmatch(r'([^:：]+)[:：]\s*(.*)', content)
                if not m or m[1].strip() not in labels:
                    raise SecurityError('SECURITY_UNCLASSIFIED_INPUT')
                start = m.start(2)
                lines.append(content[:start] + value(m[2],labels[m[1].strip()],cursor+start,spans) + ending)
                cursor += len(line)
            sent = ''.join(lines)
        # Record both ranges without keeping any mapping in public request/result metadata.
        mapped = []; delta = 0
        for start,end,token,kind in spans:
            mapped.append((start,end,start+delta,start+delta+len(token),kind))
            delta += len(token)-(end-start)
        result.append(dict(b,text=sent,_secureOriginal=original,_secureSpans=mapped))
    return result


def restore(block, quote):
    sent = block['text']
    if not quote or sent.count(quote) != 1:
        raise SecurityError('SECURITY_QUOTE_MISMATCH')
    start = sent.index(quote); end = start+len(quote)
    spans = block['_secureSpans']
    for a,b,c,d,kind in spans:
        if start < d and end > c:
            if start != c or end != d or kind not in {'ORG','TEXT'}:
                raise SecurityError('SECURITY_SENSITIVE_VALUE')
    def original_offset(pos):
        return pos + sum((b-a)-(d-c) for a,b,c,d,_ in spans if d <= pos)
    a,b = original_offset(start), original_offset(end)
    return a,b,block['_secureOriginal'][a:b]


def envelope(request, policy=POLICY):
    contract = MODEL_CONTRACTS[MODEL_CONTRACT]
    if request.get('model') != contract['model'] or request.get('max_output_tokens') != contract['maxOutputTokens']:
        raise SecurityError('TRANSMISSION_SECURITY_REJECTED')
    data = wire_bytes(request)
    return {'wireRequestBase64':base64.b64encode(data).decode('ascii'),
            'wireRequestSha256':hashlib.sha256(data).hexdigest(), 'transmissionPolicyVersion':policy,
            'modelContractVersion': MODEL_CONTRACT}
