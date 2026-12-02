"""Closed machine identifier grammar; never used to exempt document text from masking."""
import re

_UUID = r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
_BLOCK = r"(?:-p[1-9][0-9]{0,5}-(?:b|ocr)[0-9]{1,6}|-section[0-9]{1,4}-P[0-9]{4,6}|-P[0-9]{4,6})"
OPAQUE = re.compile(r"(?:task-[0-9a-f]{64}|[0-9a-f]{64}|(?:PARSE:)?prs-[0-9a-f]{32}|" + _UUID
                    + r"(?:" + _BLOCK + r")?(?:@[0-9a-f]{12})?)\Z")
