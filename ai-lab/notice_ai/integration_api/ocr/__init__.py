"""Optional OCR step of the integrated parser (task 117). Off by default; see README.md "OCR (선택)".

  runner.py   API process: model check, one OCR child at a time, timeout / cancel / kill, partial page files
  worker.py   OCR child (task-108 environment: RapidOCR + ONNX Runtime + PyMuPDF + Pillow); stdlib-only at import
  merge.py    API process: OCR lines -> blocks of the ParsedDocument (PDF pages that may need OCR, PNG/JPEG)
  review.py   review-required reasons of OCR text (amount, period, certificate number, negation, symbols)
  imageinfo.py  PNG/JPEG size from the header, before any decoding
  step.py     parse_fn wrapper given to ParseService when OCR is switched on

What OCR text is: engine output, kept verbatim (no W->₩ or other correction), always reviewRequired. The engine
score is stored as engineScore; it is not an accuracy and is not used for success, coverage or eligibility.
OCR never turns a unit into COMPLETE: OCR'd units stay in coverage.missingUnits (OCR_TEXT_UNVERIFIED).
"""

OCR_ADAPTER_VERSION = "ocr-adapter-0.1.0"
OCR_PROTOCOL = "ocr-worker-protocol-1"
# Block location kinds written by OCR. Both carry location.source = "OCR".
PDF_OCR_LINE, IMAGE_OCR_LINE = "PDF_OCR_LINE", "IMAGE_OCR_LINE"
OCR_LOCATION_KINDS = (PDF_OCR_LINE, IMAGE_OCR_LINE)

# extensions.parseApi.ocr.status
NOT_ATTEMPTED, SUCCEEDED, PARTIAL, FAILED = "NOT_ATTEMPTED", "SUCCEEDED", "PARTIAL", "FAILED"
# per-unit outcome
TEXT, SYMBOLS_ONLY, EMPTY, UNIT_FAILED, NOT_PROCESSED = "TEXT", "SYMBOLS_ONLY", "EMPTY", "FAILED", "NOT_PROCESSED"


def is_ocr_location(location):
    return isinstance(location, dict) and location.get("source") == "OCR"
