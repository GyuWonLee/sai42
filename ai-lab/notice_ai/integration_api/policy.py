"""Local policy values of the integrated service. None is agreed with BE or measured on a server.

Values inherited from task 100 (file cap, page cap, soft time budget, TTL) stay in ``parse_api/policy.py``.
"""
import os
import sys
from pathlib import Path

AI_LAB = Path(__file__).resolve().parents[2]

ROUTE_PREFIX = "/internal/v1"
AUTH_TOKEN_ENV = "NOTICE_AI_INTERNAL_TOKEN"  # same variable as tasks 100/101; unset = local test mode

DEFAULT_DATA_DIR = AI_LAB.parent / "output" / "ai-integrated-20261102" / "runs" / "server-default"

# Whole request body. Post-processing a notice with every block (J: about 1 MB) is the largest expected body;
# 101 used 30 MB. A parse request is a small JSON (the file itself is downloaded, not posted).
MAX_BODY_BYTES = 30 * 1024 * 1024

# ---- parser child process ----------------------------------------------------------------------------------
PARSER_PYTHON_ENV = "NOTICE_AI_PARSER_PYTHON"
# Optional ASCII-only folder: the source file is copied there before the child opens it (Windows non-ASCII path
# problems of docling-parse, task 102 section 4). Not needed for the adopted PDF/HWPX/DOCX paths; unset by default.
PARSER_TEMP_DIR_ENV = "NOTICE_AI_PARSER_TEMP_DIR"


def default_parser_python():
    """Task-102 environment (read-only use). Override with NOTICE_AI_PARSER_PYTHON or create_app(parser_python=...)."""
    sub = "Scripts/python.exe" if sys.platform == "win32" else "bin/python"
    return os.environ.get(PARSER_PYTHON_ENV) or str(AI_LAB / ".venv-task102-parser" / sub)


# Hard wall-clock limit of one parser child. Task 100's soft page budget (120 s, checked between PDF pages) stays
# inside the child; this kills a child stuck inside one call (one PDF page, one HWPX/DOCX conversion).
PARSER_HARD_TIMEOUT_SECONDS = 180.0
PARSER_PROBE_TIMEOUT_SECONDS = 120.0
# How often the API process forwards child progress to the job store (also the cancel check interval).
PARSER_POLL_SECONDS = 0.25

# ---- what counts as "not fully read" -----------------------------------------------------------------------
# One embedded image covering at least this share of a page may hold unread text: that page/section is reported
# as partially read (PARTIAL). Smaller images (logos, stamps) only give a warning. Same 0.3 as task 102's page
# classifier; not validated on real scanned notices.
IMAGE_AREA_RATIO_PARTIAL = 0.3
# A page/section containing U+FFFD lost characters that cannot be recovered: partially read.
REPLACEMENT_CHARS_PARTIAL = 1

FORMATS_ENABLED = ("PDF", "HWPX", "DOCX")
OCR_MODE = "OFF"  # OCR and Docling PDF are not on the default path (task 104/105 decision)

# ---- optional OCR (task 117) ---------------------------------------------------------------------------------
# Off unless the operator sets all three variables; no request field can switch it on. Values below are local
# provisional limits, not measured service capacity.
OCR_MODE_ENV = "NOTICE_AI_OCR_MODE"          # OFF (default) | LOCAL_OPT_IN
OCR_PYTHON_ENV = "NOTICE_AI_OCR_PYTHON"      # interpreter of the OCR environment (task-108 venv reused as is)
OCR_MODEL_DIR_ENV = "NOTICE_AI_OCR_MODEL_DIR"  # folder with the two ONNX files below; nothing is downloaded
OCR_MODES = ("OFF", "LOCAL_OPT_IN")

# The only model pair this build accepts (task 108 provenance, official RapidOCR v3.10.0 ModelScope files).
OCR_MODEL_FILES = {
    "det": ("ch_PP-OCRv5_det_mobile.onnx", "4d97c44a20d30a81aad087d6a396b08f786c4635742afc391f6621f5c6ae78ae"),
    "rec": ("korean_PP-OCRv5_rec_mobile.onnx", "cd6e2ea50f6943ca7271eb8c56a877a5a90720b7047fe9c41a2e541a25773c9b"),
}
OCR_ENGINE_PINS = {"rapidocr": "3.10.0", "onnxruntime": "1.31.1"}
OCR_USE_CLS = False          # task 108: the bundled direction classifier turned Korean lines upside down
OCR_THREADS = 2              # onnxruntime intra-op threads (inter-op 1, OpenMP/BLAS/OpenCV 1)
OCR_RENDER_DPI = 200         # task 102/108 rendering
OCR_MIN_REGION_RATIO = 0.05  # image regions OCR'd on text pages with a large image (task 102/108 router)
OCR_MAX_PAGES = 20           # OCR'd PDF pages per document; the rest are reported as not OCR'd
OCR_MAX_RENDER_PIXELS = 20_000_000   # one rendered page/region; larger renders are scaled down, never skipped
OCR_MAX_IMAGE_PIXELS = 40_000_000    # PNG/JPEG width*height from the header, checked before decoding
OCR_TIME_BUDGET_SECONDS = 240.0      # soft: checked between pages in the child; pages after it are not OCR'd
OCR_HARD_TIMEOUT_SECONDS = 300.0     # the child is killed; pages already written are kept (partial)
OCR_PROBE_TIMEOUT_SECONDS = 120.0
OCR_BUSY_WAIT_SECONDS = 600.0        # one OCR child at a time; a second request waits at most this long
