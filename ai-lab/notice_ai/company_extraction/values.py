"""Values read from restored source text. Each parser returns (value, reasons, reject): value is None when the text
does not give one value of the field's kind; nothing is inferred, completed or scaled.
"""
import datetime
import re
from decimal import Decimal, InvalidOperation

HANGUL_DIGIT = {"영": 0, "공": 0, "일": 1, "이": 2, "삼": 3, "사": 4, "오": 5, "육": 6, "륙": 6, "칠": 7, "팔": 8, "구": 9}
SMALL_UNIT = {"십": 10, "백": 100, "천": 1000}
BIG_UNIT = {"만": 10 ** 4, "억": 10 ** 8, "조": 10 ** 12}
_NUM_CHARS = "0-9,." + "".join(HANGUL_DIGIT) + "".join(SMALL_UNIT) + "".join(BIG_UNIT)
AMOUNT_SPAN = re.compile(f"[0-9{''.join(HANGUL_DIGIT)}{''.join(SMALL_UNIT)}{''.join(BIG_UNIT)}][{_NUM_CHARS}\\s]*")
NUMBER = re.compile(r"[0-9][0-9,]*(?:\.[0-9]+)?")
FULL_DATE = re.compile(r"(?<!\d)(\d{4})\s*[.\-/년]\s*(\d{1,2})\s*[.\-/월]\s*(\d{1,2})(?!\d)")
SHORT_YEAR_DATE = re.compile(r"(?<![\d.])'?(\d{2})\s*[.\-/]\s*(\d{1,2})\s*[.\-/]\s*(\d{1,2})(?!\d)")
YEAR_MONTH = re.compile(r"(?<!\d)(\d{4})\s*[.\-/년]\s*(\d{1,2})(?!\d)")
RELATIVE = ("로부터", "이내", "개월", "일간", "후 ", "부터 ")
RATE = re.compile(r"(?<![\d.])(\d{1,3}(?:\.\d+)?)\s*(?:%|％|퍼센트)")
RESIDENT_NO = re.compile(r"\d{6}\s*-\s*[1-8]\d{6}")
PHONE = re.compile(r"(?<!\d)0\d{1,2}-\d{3,4}-\d{4}(?!\d)")
UNIT_SCALE = re.compile(r"단위\s*[:：]?\s*(천원|백만원|만원|억원)")


def personal_data(text):
    return bool(RESIDENT_NO.search(text) or PHONE.search(text))


def _korean_number(span):
    """'삼억오천만' / '3억 5,000만' / '300,000,000' -> int; None when not one exact integer."""
    total, section, current = Decimal(0), Decimal(0), None
    tokens = re.findall(r"[0-9][0-9,]*(?:\.[0-9]+)?|\S", span)
    for tok in tokens:
        if tok[0].isdigit():
            if current is not None:
                return None  # two numbers side by side
            try:
                current = Decimal(tok.replace(",", ""))
            except InvalidOperation:
                return None
        elif tok in HANGUL_DIGIT:
            if current is not None:
                return None
            current = Decimal(HANGUL_DIGIT[tok])
        elif tok in SMALL_UNIT:
            section += (current if current is not None else 1) * SMALL_UNIT[tok]
            current = None
        elif tok in BIG_UNIT:
            section += current if current is not None else 0
            total += (section if section else 1) * BIG_UNIT[tok]
            section, current = Decimal(0), None
        elif tok in ",.":
            continue
        else:
            return None
    total += section + (current or 0)
    return int(total) if total == total.to_integral_value() else None


def amount(text, context_text=""):
    """-> (int KRW | None, currency, reasons, reject_reason)."""
    reasons = []
    values = []
    for m in AMOUNT_SPAN.finditer(text):
        span = m.group(0).strip(" ,.")
        if not span:
            continue
        has_digit = any(c.isdigit() for c in span)
        after = text[m.end():m.end() + 1]
        if not has_digit and not (any(c in SMALL_UNIT or c in BIG_UNIT for c in span) and after == "원"):
            continue  # '사업', '구축': hangul digits in words are not amounts
        v = _korean_number(span)
        if v is None:
            return None, None, reasons, "AMOUNT_NOT_PARSABLE"
        values.append(v)
    if not values:
        return None, None, reasons, "AMOUNT_NOT_PARSABLE"
    if len(set(values)) > 1:
        return None, None, reasons, "AMOUNT_TEXT_INCONSISTENT"
    scale = UNIT_SCALE.search(text) or UNIT_SCALE.search(context_text)
    if scale:
        # '(단위: 천원)' tables: the cell number is not in won. Not multiplied here.
        return None, None, reasons + [f"AMOUNT_UNIT_SCALE:{scale.group(1)}"], "AMOUNT_UNIT_SCALE_IN_CONTEXT"
    if re.search(r"\$|USD|달러|EUR|€", text):
        return None, None, reasons, "CURRENCY_NOT_KRW"
    currency = "KRW" if re.search(r"원|₩|KRW|\\", text + " " + context_text) else None
    if currency is None:
        reasons.append("CURRENCY_NOT_STATED")
    if re.search(r"부가(가치)?세|VAT", text + " " + context_text, re.I):
        reasons.append("VAT_TEXT_PRESENT")
    return values[0], currency, reasons, None


def date(text):
    """-> (ISO date | None, reasons, reject_reason)."""
    full = FULL_DATE.findall(text)
    if len(full) > 1:
        return None, [], "DATE_RANGE_IN_ONE_VALUE"
    if len(full) == 1:
        y, m, d = (int(x) for x in full[0])
        try:
            return datetime.date(y, m, d).isoformat(), [], None
        except ValueError:
            return None, [], "DATE_INVALID"
    if SHORT_YEAR_DATE.search(text):
        return None, [], "DATE_TWO_DIGIT_YEAR"
    if YEAR_MONTH.search(text):
        return None, [], "DATE_PARTIAL"
    if any(w in text + " " for w in RELATIVE):
        return None, [], "DATE_RELATIVE"
    return None, [], "DATE_NOT_PARSABLE"


def rate(text):
    found = RATE.findall(text)
    if not found:
        return None, [], "RATE_NOT_PARSABLE"
    if len(set(found)) > 1:
        return None, [], "RATE_TEXT_INCONSISTENT"
    v = Decimal(found[0])
    if v < 0 or v > 100:
        return None, [], "RATE_OUT_OF_RANGE"
    return float(v), [], None


def ident(text):
    t = text.strip()
    if not re.search(r"\d", t):
        return None, [], "IDENT_WITHOUT_DIGIT"
    return t, [], None


def plain(text):
    t = text.strip()
    if not t:
        return None, [], "EMPTY_TEXT"
    return t, (["TEXT_LONG"] if len(t) > 300 else []), None


# ---- label context --------------------------------------------------------------------------------------------
SEPARATORS = ",(;/|\n·)"


def _hits(text, words):
    """[(end, len, word)] of every occurrence."""
    out = []
    for w in words:
        start = text.find(w)
        while start != -1:
            out.append((start + len(w), len(w), w))
            start = text.find(w, start + 1)
    return out


def classify(text, labels, conflicts):
    """LABEL / CONFLICT / AMBIGUOUS / None for one piece of context text."""
    lab, con = _hits(text, labels), _hits(text, conflicts)
    # A label word inside a longer conflict word does not count ('금액' in '실적인정금액' is still a label, but
    # '기간' inside '유효기간' does not support a project period).
    con_spans = [(e - n, e) for e, n, _ in con]
    lab = [h for h in lab if not any(s <= h[0] - h[1] and h[0] <= e and (e - s) > h[1] for s, e in con_spans)]
    if lab and not con:
        return "LABEL"
    if con and not lab:
        return "CONFLICT"
    return "AMBIGUOUS" if lab and con else None


def nearest(text, labels, conflicts):
    """Kind of the keyword that ends closest to the end of ``text``."""
    hits = [(e, n, "LABEL") for e, n, _ in _hits(text, labels)] + [(e, n, "CONFLICT") for e, n, _ in _hits(text, conflicts)]
    if not hits:
        return None
    top = max(hits)
    same = {k for e, n, k in hits if (e, n) == top[:2]}
    return "AMBIGUOUS" if len(same) > 1 else top[2]


def label_context(before, outer, labels, conflicts):
    """before: block text in front of the value; outer: [context texts] in priority order (row header, column
    header, previous block). -> LABEL_FOUND / LABEL_CONFLICT / LABEL_AMBIGUOUS / LABEL_NOT_FOUND."""
    seg_start = max(before.rfind(c) for c in SEPARATORS)
    segment = before[seg_start + 1:]
    for kind in (classify(segment, labels, conflicts), nearest(before, labels, conflicts)):
        if kind:
            return "LABEL_" + {"LABEL": "FOUND", "CONFLICT": "CONFLICT", "AMBIGUOUS": "AMBIGUOUS"}[kind]
    for text in outer:
        kind = classify(text, labels, conflicts)
        if kind:
            return "LABEL_" + {"LABEL": "FOUND", "CONFLICT": "CONFLICT", "AMBIGUOUS": "AMBIGUOUS"}[kind]
    return "LABEL_NOT_FOUND"


def range_position(before, after):
    """START when the value is followed by a range mark, END when preceded by one, else None."""
    if re.match(r"\s*(~|∼|-\s|부터|～)", after):
        return "START"
    if re.search(r"(~|∼|～|\s-)\s*$", before):
        return "END"
    return None
