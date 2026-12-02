"""Source-bound local comparisons for CONDITION nodes the model left without one.

Only narrow, high-precision shapes are derived:
- INDUSTRY_LICENSE (EXISTS): a single 4-digit registration code with "등록" (BE3 judges it from structured limits;
  its node reference time may sit in another evidence block of the same node).
- CERTIFICATION (EXISTS): 직접생산확인증명서 without a product number / 중소기업(ㆍ소상공인) 확인서 held by the bidder.
- COMPANY_SIZE (EXISTS): the bidder is a single 중소기업 / 소기업 / 소상공인 class.
- SANCTION (NOT_EXISTS): 부정당업자 are excluded (BE3 judges it from structured sanction data).
Negations (in the condition and in the quoted source sentence), enumerations, procedures, exceptions,
conditional application and unclear reference times are skipped. The source quote is the single sentence
that carries the target. Every draft must pass the major3 validator; nothing here decides eligibility.
"""
import re

VERSION = "local-comparison-2"
PROFILES = ("v5.6", "v5.7")
REASON = "LOCAL_COMPARISON_DERIVED"

# Negation/exclusion wording. Checked in the condition and in the quoted source sentence.
_NEG = ("불가", "제외", "않", "아니", "아닌", "없", "금지", "미보유", "미등록", "미소지", "미발급", "미취득", "못",
        "불필요", "면제", "무관", "여부")
# Any of these in the condition means it is not a plain "holds X / is X" requirement.
_SKIP = _NEG + ("제한", "미만", "이하", "초과", "유효기간", "신청", "일치", "이내", "간주", "협동조합", "특별법인",
                "확인되지", "조합원", "대기업", "중견", "경우", "단서", "다만", "공동수급", "구성원", "하도급", "또는",
                "중 ", "달라", "안 됨", "안됨", "가점", "감점", "우대", "배점")
# Source sentences that restrict, score or exempt are not a plain holding requirement either.
_SEG_SKIP = _NEG + ("제한", "가점", "감점", "우대", "배점")
_HOLD = ("소지", "보유", "갖춘", "갖출", "갖추", "발급받은")
_TEMPORAL = ("까지", "기준", "현재", "마감", "공고일", "이후", "이전", "부터", "전일", "당일")
_CODE = re.compile(r"(?<!\d)(\d{4})\s*\)")
_PRODUCT_NO = re.compile(r"\d{5,}")
# Only a bare "직접생산확인(증명서) 소지" condition; a product-qualified one cannot be judged without products.
_DIRECT_ONLY = re.compile(r"^직접생산확인(?:증명서)?\s*(?:를|을)?\s*(?:소지|보유|갖춘|갖출|발급받은)(?:한|하고\s*있는)?\s*(?:자|업체)?\s*\.?$")
_SME_CERT = re.compile(r"중소기업\s*[ㆍ·]?\s*(?:소상공인\s*)?확인서")
# Sentence boundaries: sentence end, or a new list item on the next line. Plain line wraps stay joined.
_BOUNDARY = re.compile(r"(?<=[.。])\s+|\n(?=\s*(?:[-○●◇◦•※▶□■]|\d{1,2}\s*[.)]|[가-하]\s*[.)]|\(\d{1,2}\)))")


def _segments(quote):
    return [s.strip() for s in _BOUNDARY.split(quote) if s and s.strip()]


def _reference(node_ref, quote, required, context=None):
    """(ok, basis). Only an exact single-point phrase maps to a basis; anything else is skipped.

    Without a node reference time, any time wording in the node's whole evidence (context) blocks NOT_SPECIFIED."""
    if node_ref is None:
        if any(t in (context if context is not None else quote) for t in _TEMPORAL):
            return (not required), None
        return True, "NOT_SPECIFIED" if required else None
    if node_ref not in quote:
        return False, None
    if any(t in node_ref for t in ("부터", "전일", "이후", "이전", "계속")):
        return (not required), None
    if "공고일" in node_ref and "마감" not in node_ref:
        return True, "NOTICE_DATE"
    if any(t in node_ref for t in ("입찰마감", "입찰 마감")):
        return True, "BID_DEADLINE"
    if any(t in node_ref for t in ("등록마감", "등록 마감")):
        return True, "REGISTRATION_DEADLINE"
    return (not required), None


def _license_target(quote, match):
    end, i, depth = match.end(), match.end() - 1, 0
    while i >= 0:
        ch = quote[i]
        if ch == ")":
            depth += 1
        elif ch == "(":
            depth -= 1
        elif depth == 0 and not (ch.isalnum() or ch in "·ㆍ"):
            break
        i -= 1
    target = quote[i + 1:end]
    return target if target and target[0] != "(" and re.search(r"[가-힣]", target.split("(")[0]) else None


# The size must be what the condition requires, i.e. its final noun, not a word inside a law name.
_SIZE_END = re.compile(r"(중소기업|소기업|소상공인)(?:자)?\s*(?:이어야\s*함|여야\s*함|일\s*것|인\s*자|에\s*해당하는\s*자)?\s*\.?$")
_SIZE_NOUN = re.compile(r"중소기업|(?<!중)소기업|소상공인")
_SIZE_CODES = {"중소기업": "SMALL_MEDIUM", "소기업": "SMALL", "소상공인": "MICRO"}
# "중·소기업자" (a separator inside 중소기업) is the 중소기업 class, never a 소기업 requirement.
_SPLIT_SME = re.compile(r"(중\s*[·ㆍ․・]\s*소기업)(?:자)?\s*(?:이어야\s*함|여야\s*함|일\s*것|인\s*자|에\s*해당하는\s*자)?\s*\.?$")


def _size(cond):
    """(targetCode, target text) of the single size class the condition requires, or None."""
    text = re.sub(r"「[^」]*」", "", cond).strip()  # law titles name classes they do not require
    split = _SPLIT_SME.search(text)
    if split:
        rest = text[:split.start()]
        # "대·중·소기업", "여성기업·중·소기업자", "시중·소기업자" enumerate or embed other classes.
        if _SIZE_NOUN.search(rest) or re.search(r"[·ㆍ․・,、]\s*$|[가-힣]$", rest):
            return None
        return "SMALL_MEDIUM", split.group(1)
    m = _SIZE_END.search(text)
    if not m or len(_SIZE_NOUN.findall(text)) != 1:
        return None  # enumerations such as "소기업·소상공인" or "중소기업 및 소상공인" are not one code
    if re.search(r"중\s*[^\w\s]\s*$", text[:m.start()]):
        return None  # an unknown separator form stays underived
    return _SIZE_CODES[m.group(1)], m.group(1)


def _sanction(cond):
    """A plain exclusion of sanctioned (부정당) bidders, without exceptions or other actors' duties."""
    excluded = (any(t in cond for t in ("불가", "않", "아닌", "없", "제외"))
                or re.search(r"제한\s*(?:됨|함|한다)?\s*\.?$", cond.strip()))
    return bool("부정당" in cond and excluded
                and not any(t in cond for t in ("다만", "경우", "하도급", "공동수급", "구성원", "해제", "유예")))


def _sanction_target(seg):
    m = re.search(r"부정당(?:업자|업체)", seg)
    # The sentence itself must exclude: a "제한" inside a cited article title is not evidence.
    excluded = (any(t in seg for t in ("불가", "없", "아니", "않"))
                or re.search(r"제한\s*(?:됨|함|한다|받는다)?\s*\.?$", seg))
    return ("SANCTION", None, m.group(0)) if m and excluded else None


def _candidate(cond, seg):
    """(subject, targetCode, target) for one source sentence, or None."""
    if any(n in seg for n in _SEG_SKIP):
        return None
    codes = set(_CODE.findall(cond))
    if codes:
        if len(codes) != 1 or "등록" not in cond or "등록" not in seg:
            return None
        for m in _CODE.finditer(seg):
            if m.group(1) in codes:
                target = _license_target(seg, m)
                if target:
                    return "INDUSTRY_LICENSE", None, target
        return None
    holds = any(h in cond for h in _HOLD)
    if "직접생산확인" in cond and holds and "직접생산확인" in seg:
        # BE certifications carry no product; a product-specific certificate must not match any product.
        if not _DIRECT_ONLY.match(cond.strip()) or _PRODUCT_NO.search(seg):
            return None
        return ("CERTIFICATION", "DIRECT_PRODUCTION",
                "직접생산확인증명서" if "직접생산확인증명서" in seg else "직접생산확인")
    if "확인서" in cond and holds:
        if not _SME_CERT.search(cond):
            return None
        m = _SME_CERT.search(seg)
        return ("CERTIFICATION", "SME_CONFIRMATION", m.group(0)) if m else None
    if "확인" in cond or "인증" in cond or len(cond) > 80:
        return None
    size = _size(cond)
    if size and size[1] in seg:
        return "COMPANY_SIZE", size[0], size[1]
    return None


def derive(node, body):
    """Return a raw {comparison, requiredValue} draft or None. The caller validates it."""
    cond = node.get("condition")
    if (not isinstance(cond, str) or node.get("ruleType") != "PARTICIPATION_ELIGIBILITY"
            or node.get("subjectRole") not in (None, "ANY") or node.get("appliesWhen") is not None
            or node.get("effectiveAppliesWhen") is not None):
        return None
    sanction = _sanction(cond)
    if not sanction and any(s in cond for s in _SKIP):
        return None
    node_ref = node.get("referenceTime")
    evidence = body.get("evidence") or {}
    quotes = [(evidence.get(k) or {}).get("quote") for k in node.get("evidenceKeys", [])]
    quotes = [q for q in quotes if isinstance(q, str) and q.strip()]
    for quote in quotes:
        for seg in _segments(quote):
            found = _sanction_target(seg) if sanction else _candidate(cond, seg)
            if not found:
                continue
            subject, code, target = found
            if subject in ("INDUSTRY_LICENSE", "SANCTION"):
                # BE3 judges these from structured data; the time phrase only has to be source-bound.
                ok, basis = node_ref is None or any(node_ref in q for q in quotes), None
            else:
                ok, basis = _reference(node_ref, seg, True, "\n".join(quotes))
            if not ok:
                continue
            return {"comparison": {
                "subject": subject, "operator": "NOT_EXISTS" if subject == "SANCTION" else "EXISTS", "unit": None,
                "target": target, "sourceQuote": seg, "referenceTime": node_ref, "targetCode": code,
                "dictionaryVersion": "2026-11-05.v6" if subject == "CERTIFICATION" else None,
                "referenceBasis": basis, "referenceDate": None, "lookback": None, "performanceDateBasis": None,
                "vatBasis": None, "jointPerformance": None, "performanceAggregation": None,
                "jointPerformanceCondition": None}, "requiredValue": None}
    return None
