"""Why an OCR line needs a human look, beyond "it is OCR text" (which every OCR line is).

Pure text patterns over the verbatim OCR output; nothing is corrected, removed or confirmed. A reason only says
the line contains something a misread would change the meaning of (task 108: ₩ read as W, digits, ~, 아님).
The same function runs on the parse result, on prepare input and on post-processing evidence, so the reasons a
consumer sees at each step come from one versioned rule set.
"""
import re
import unicodedata

OCR_REVIEW_RULES_VERSION = "ocr-review-rules-0.1"

ALWAYS = "OCR_TEXT_UNVERIFIED"
RULES = (
    ("AMOUNT", re.compile(r"\d[\d,.]*\s*(?:원|만\s*원|억|천\s*원)|[₩￦]\s*\d|\d{1,3}(?:,\d{3})+")),
    # Task 108: the Korean dictionary has no ₩, so "₩1,000" comes out as "W1,000". Flagged, never rewritten.
    ("CURRENCY_W_UNCERTAIN", re.compile(r"(?<![A-Za-z])W\s*\d|\d\s*W(?![A-Za-z])")),
    ("PERCENT", re.compile(r"\d\s*%")),
    ("DATE_OR_PERIOD", re.compile(r"\d{2,4}\s*[.\-/년]\s*\d{1,2}|~|∼|\d{1,2}:\d{2}|\d+\s*(?:개월|년간|일간|일\s*이내|년\s*이내)"
                                  r"|기간|까지|부터")),
    ("CERTIFICATE_OR_ID_NUMBER", re.compile(r"제\s*[\w-]*\d[\w-]*\s*호|\d{2,}-\d{2,}|(?:번호|No\.?)\s*[:：]?\s*[\w-]*\d")),
    ("NEGATION", re.compile(r"아니|않|아님|불가|제외|없음|없는|금지|불인정|미해당|비해당|해당\s*없")),
)
SYMBOLS_ONLY = "SYMBOLS_ONLY"
CODES = (ALWAYS,) + tuple(code for code, _ in RULES) + (SYMBOLS_ONLY,)


def has_letter_or_digit(text):
    return any(unicodedata.category(ch)[0] in "LN" for ch in text)


def reasons(text):
    """Reason codes in CODES order. Always starts with OCR_TEXT_UNVERIFIED."""
    out = [ALWAYS] + [code for code, rx in RULES if rx.search(text)]
    if not has_letter_or_digit(text):
        out.append(SYMBOLS_ONLY)
    return out
