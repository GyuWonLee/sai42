import copy
import hashlib
import json
import math
import re
import unicodedata
from .identifiers import OPAQUE
from dataclasses import dataclass, field

POLICY_VERSION = "transmission-ko-1.0"
MAX_CHARS = 200000
TOKEN = re.compile(r"\[PII:[A-Z_]+\]")
SECRET = re.compile(r"(?i)(bearer\s+\S+|sk-[\w-]{8,}|(?:password|api[_-]?key|secret|token|비밀번호|비밀키|인증키)\s*[:=]\s*\S+|X-Amz-(?:Signature|Credential)=|AWSAccessKeyId=)")
SEP = r"[\s.\-·‐‑‒–—―:/()]*"
DIGITS = re.compile(r"(?<![0-9])(?:[0-9]" + SEP + r"){6,18}[0-9](?![0-9])")
EMAIL = re.compile(r"(?<![\w.+-])[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+\s*@\s*[A-Za-z0-9-]+(?:\s*\.\s*[A-Za-z0-9-]+)+", re.I)
LABEL = re.compile(r"(?i)(계좌(?:번호)?|통장(?:번호)?|account|카드(?:번호)?|card|주민(?:등록)?(?:번호)?|외국인(?:등록)?(?:번호)?|휴대(?:전화|폰)?|핸드폰|전화(?:번호)?|연락처|tel|phone|사업자(?:등록)?번호|인증번호|인증서번호|금액|계약금액|기간|발급일|유효기간)\s*[:：=#]?\s*$")


class SecurityError(ValueError):
    """Code only; no user content in args, repr or explicit exception chain."""


@dataclass(frozen=True)
class Span:
    original_start: int
    original_end: int
    sent_start: int
    sent_end: int
    kind: str
    confidence: str


@dataclass(frozen=True, repr=False)
class Masked:
    text: str = field(repr=False)
    spans: tuple[Span, ...] = field(repr=False)
    policy_version: str = POLICY_VERSION

    def __repr__(self):
        return f"Masked(policy={self.policy_version}, detections={len(self.spans)})"


def _normalized(text):
    # Per-codepoint NFKC + dropped zero-width characters; retain exact source ranges.
    chars, offsets = [], []
    for i, ch in enumerate(text):
        if ch in "\u200b\u200c\u200d\u2060\ufeff":
            continue
        for n in unicodedata.normalize("NFKC", ch):
            chars.append(n); offsets.append(i)
    return "".join(chars), offsets


def _luhn(digits):
    values = [int(x) for x in digits]
    return sum((v * 2 - 9 if v * 2 > 9 else v * 2) if i % 2 == len(values) % 2 else v
               for i, v in enumerate(values)) % 10 == 0


def _candidates(text):
    for m in EMAIL.finditer(text):
        yield m.start(), m.end(), "EMAIL", "HIGH"
    for m in DIGITS.finditer(text):
        # The broad run can include dates, amounts or several numbers. Search
        # high-risk fixed formats separately below instead of trusting the run.
        raw = m.group(); digits = re.sub(r"\D", "", raw)
        ctx = LABEL.search(text[max(0, m.start()-40):m.start()])
        label = ctx.group(1).lower() if ctx else ""
        if any(x in label for x in ("계좌", "통장", "account")) and 7 <= len(digits) <= 19:
            yield m.start(), m.end(), "ACCOUNT", "CONTEXT"
        elif any(x in label for x in ("카드", "card")) and 12 <= len(digits) <= 19:
            yield m.start(), m.end(), "CARD", "CONTEXT"
        elif any(x in label for x in ("주민", "외국인")):
            yield m.start(), m.end(), "IDENTITY", "UNCERTAIN"
        elif label and any(x in label for x in ("휴대", "핸드폰", "전화", "연락처", "tel", "phone")):
            yield m.start(), m.end(), "PHONE", "CONTEXT"
        elif "금액" in label and re.match(r"\s*(?:원|KRW|USD|달러)(?![A-Za-z])", text[m.end():], re.I):
            # Explicit currency context only. Business/certificate labels never
            # exempt arbitrary long digit strings or defeat stronger detectors.
            continue
        elif 13 <= len(digits) <= 19:
            yield m.start(), m.end(), "CARD" if _luhn(digits) else "NUMBER", "HIGH" if _luhn(digits) else "UNCERTAIN"
    patterns = [
        (r"(?<![0-9])(?:[0-9]"+SEP+r"){6}[1-8](?:"+SEP+r"[0-9]){6}(?![0-9])", "IDENTITY"),
        (r"(?<![0-9])(?:\+?82"+SEP+r"0?|0)(?:1[016789]|2|[3-6][1-5]|70|80)"+SEP+r"(?:[0-9]"+SEP+r"){6,7}[0-9](?![0-9])", "PHONE"),
    ]
    for pattern, kind in patterns:
        for m in re.finditer(pattern, text):
            # A likely date is required for unlabelled identity-shaped numbers.
            d = re.sub(r"\D", "", m.group())
            if kind == "IDENTITY" and not (1 <= int(d[2:4]) <= 12 and 1 <= int(d[4:6]) <= 31):
                continue
            yield m.start(), m.end(), kind, "HIGH"


def mask_text(text):
    if not isinstance(text, str):
        raise SecurityError("SECURITY_TYPE")
    if len(text) > MAX_CHARS:
        raise SecurityError("SECURITY_LIMIT")
    normalized, offsets = _normalized(text)
    if SECRET.search(normalized):
        raise SecurityError("SECURITY_SECRET")
    candidates = sorted(_candidates(normalized), key=lambda x: (x[0], -x[1], x[2]))
    merged = []
    for start, end, kind, confidence in candidates:
        a, b = offsets[start], offsets[end-1]+1
        if merged and a < merged[-1][1]:
            old = merged[-1]
            merged[-1] = (old[0], max(b, old[1]), old[2] if old[2] == kind else "MIXED", "UNCERTAIN" if old[3] != confidence else confidence)
        else:
            merged.append((a, b, kind, confidence))
    parts, spans, cursor, sent = [], [], 0, 0
    for a, b, kind, confidence in merged:
        unchanged = text[cursor:a]; marker = f"[PII:{kind}]"
        parts.extend((unchanged, marker)); sent += len(unchanged)
        spans.append(Span(a, b, sent, sent+len(marker), kind, confidence))
        sent += len(marker); cursor = b
    parts.append(text[cursor:])
    return Masked("".join(parts), tuple(spans))


def protect_json(value):
    """New JSON-compatible object; scan keys and numeric scalar values too.

    Numeric scalars looking like PII become strings. Never apply this blindly to
    fixed contract IDs/hashes; builders must validate opaque identifiers first.
    """
    nodes = 0
    def visit(obj, depth=0):
        nonlocal nodes
        nodes += 1
        if depth > 30 or nodes > 20000:
            raise SecurityError("SECURITY_LIMIT")
        if obj is None or type(obj) is bool:
            return obj
        if isinstance(obj, str):
            return mask_text(obj).text
        if type(obj) in (int, float):
            if type(obj) is float and not math.isfinite(obj):
                raise SecurityError("SECURITY_TYPE")
            masked = mask_text(str(obj))
            return masked.text if masked.spans else obj
        if type(obj) is list:
            return [visit(v, depth+1) for v in obj]
        if type(obj) is dict:
            result = {}
            for key, val in obj.items():
                if not isinstance(key, str):
                    raise SecurityError("SECURITY_TYPE")
                safe_key = mask_text(key).text
                if safe_key in result:
                    raise SecurityError("SECURITY_KEY_COLLISION")
                # Labels stored as JSON keys can supply financial number context.
                if re.search(r"(?i)계좌|account|통장|카드|card|주민|외국인|전화|phone|mobile|tel", key):
                    if type(val) in (str, int, float):
                        val = mask_text(key + ": " + str(val)).text[len(safe_key)+2:]
                result[safe_key] = visit(val, depth+1)
            return result
        raise SecurityError("SECURITY_TYPE")
    result = visit(value)
    wire_bytes(result)  # Aggregate size/UTF-8 validation before returning anything.
    return result


def wire_bytes(value):
    """Deterministic wire encoding, NOT a replacement for any existing hash contract."""
    failed = False
    try:
        data = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")
    except (ValueError, TypeError, UnicodeError, RecursionError):
        failed = True
    if failed:
        raise SecurityError("SECURITY_SERIALIZATION")
    if len(data) > 1000000:
        raise SecurityError("SECURITY_LIMIT")
    return data


@dataclass(repr=False)
class View:
    _sent: list = field(repr=False)
    _original: dict = field(repr=False)
    _masked: dict = field(repr=False)
    _binding: str = field(repr=False)
    policy_version: str = POLICY_VERSION
    _closed: bool = False

    def __repr__(self):
        return f"View(policy={self.policy_version}, closed={self._closed})"

    def _check(self):
        if self._closed or self.policy_version != POLICY_VERSION:
            raise SecurityError("SECURITY_VIEW_UNAVAILABLE")

    @property
    def blocks(self):
        self._check()
        return copy.deepcopy(self._sent)

    @property
    def binding_sha256(self):
        self._check()
        return self._binding

    def close(self):
        self._sent.clear(); self._original.clear(); self._masked.clear()
        self._binding = ""; self._closed = True

    def __enter__(self):
        self._check(); return self

    def __exit__(self, *args):
        self.close()


def build_view(blocks):
    """Minimal model projection of [{blockId,text}]; other metadata stays local.

    A must keep row/n/location separately and never expose private maps. Binding
    is internal identity for source-version checks, not a public source hash.
    """
    if type(blocks) is not list or len(blocks) > 10000:
        raise SecurityError("SECURITY_TYPE")
    sent, originals, masks = [], {}, {}
    for b in blocks:
        if not isinstance(b, dict) or not isinstance(b.get("blockId"), str) or not isinstance(b.get("text"), str):
            raise SecurityError("SECURITY_BLOCK")
        bid = b["blockId"]
        if not bid or bid in originals or (not OPAQUE.fullmatch(bid) and mask_text(bid).text != bid):
            raise SecurityError("SECURITY_BLOCK_ID")
        masked = mask_text(b["text"])
        sent.append(dict(blockId=bid, text=masked.text))
        originals[bid] = b["text"]; masks[bid] = masked
    wire_bytes(sent)
    binding = hashlib.sha256(wire_bytes([POLICY_VERSION, [[b["blockId"], b["text"]] for b in blocks]])).hexdigest()
    return View(sent, originals, masks, binding)


def restore_quote(view, block_id, start, end, quote, *, purpose="value", expected_binding=None, authorized=False):
    """Resolve exact sent span. Sensitive overlap is never an extracted value.

    Internal evidence restoration requires current authorization + exact source
    binding from A's version check. Returned raw text must stay within that local
    check; use safe_quote before public output. No substring guessing.
    """
    view._check()
    if purpose not in {"value", "internal_evidence"}:
        raise SecurityError("SECURITY_PURPOSE")
    if not authorized or expected_binding != view.binding_sha256:
        raise SecurityError("SECURITY_SOURCE_AUTHORIZATION")
    if block_id not in view._masked or type(start) is not int or type(end) is not int:
        raise SecurityError("SECURITY_RANGE")
    masked = view._masked[block_id]
    if not 0 <= start < end <= len(masked.text) or masked.text[start:end] != quote:
        raise SecurityError("SECURITY_QUOTE_MISMATCH")
    overlap = [s for s in masked.spans if start < s.sent_end and end > s.sent_start]
    if overlap and purpose == "value":
        raise SecurityError("SECURITY_SENSITIVE_VALUE")
    if any(s.sent_start < x < s.sent_end for s in masked.spans for x in (start, end)):
        raise SecurityError("SECURITY_AMBIGUOUS_RANGE")
    # Reserved marker typed by the user is not a trustworthy generated mapping.
    for m in TOKEN.finditer(masked.text, start, end):
        if not any(s.sent_start == m.start() and s.sent_end == m.end() for s in masked.spans):
            raise SecurityError("SECURITY_AMBIGUOUS_MARKER")
    def original_offset(pos):
        delta = sum((s.original_end-s.original_start)-(s.sent_end-s.sent_start)
                    for s in masked.spans if s.sent_end <= pos)
        return pos + delta
    a, b = original_offset(start), original_offset(end)
    return dict(blockId=block_id, start=a, end=b, quote=view._original[block_id][a:b])


def safe_quote(restored):
    """Protected output projection: omit original offsets and any private map."""
    return mask_text(restored["quote"]).text
