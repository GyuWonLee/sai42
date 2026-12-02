"""Character checks and the two derived texts. ``text`` (the extracted original) is never changed here.

normalizedText (search/display helper, NORMALIZATION_VERSION):
  NFC, zero-width characters removed, C0/C1 control characters (tab/newline/CR excepted) -> space, whitespace
  collapsed. U+FFFD and private-use characters are kept as they are: the original character cannot be recovered,
  so it is neither guessed nor silently dropped.

projection text (LLM input, PROJECTION_TEXT_POLICY): only control characters -> space, then strip. Nothing else
  changes, so quotes restored from projected blocks differ from ``text`` only where a control character stood.

Why control -> space: in the Hancom PDF H1 (task 102 S02) PyMuPDF puts U+0001 where the layout has a space
(2,925 times); text mode gives U+FFFD for the same glyphs. That is one sample; other producers may differ, so every
change is counted and reported (warning CONTROL_CHARACTERS_IN_TEXT), not hidden.
"""
import re
import unicodedata

NORMALIZATION_VERSION = "norm-nfc-ws-ctl-2"
PROJECTION_TEXT_POLICY = "control-to-space-1"

ZERO_WIDTH = re.compile("[​‌‍⁠﻿]")
CONTROL = re.compile("[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f]")
REPLACEMENT = "�"


def _private_use(ch):
    o = ord(ch)
    return 0xE000 <= o <= 0xF8FF or 0xF0000 <= o <= 0xFFFFD or 0x100000 <= o <= 0x10FFFD


def char_issues(text):
    """Counts of characters whose original value is unknown or not text. Empty dict when clean."""
    out = {}
    n = len(CONTROL.findall(text))
    if n:
        out["controlChars"] = n
    n = text.count(REPLACEMENT)
    if n:
        out["replacementChars"] = n
    n = sum(1 for ch in text if _private_use(ch))
    if n:
        out["privateUseChars"] = n
    return out


def normalize(text):
    text = CONTROL.sub(" ", ZERO_WIDTH.sub("", unicodedata.normalize("NFC", text)))
    return re.sub(r"\s+", " ", text).strip()


def projection_text(text):
    return CONTROL.sub(" ", text).strip()
