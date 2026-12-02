"""Local policy values. None of these is agreed with BE or infra; each answer should change one line here.

Fixed rules (not policy): bind 127.0.0.1 only, no OCR, no model call, no paid API, results are never rewritten.
"""

ROUTE_PREFIX = "/internal/v1"
AUTH_TOKEN_ENV = "NOTICE_AI_INTERNAL_TOKEN"  # unset = local test mode (127.0.0.1 only), not production auth

DEFAULT_PORT = 8766

# BE1 upload cap (API-TBD-002) used as this build's local default. Not an agreed AI-side limit.
MAX_FILE_BYTES = 20 * 1024 * 1024
DOWNLOAD_TIMEOUT_SECONDS = 30

# Not agreed, not measured on the service host. Pages past the cap are reported as missing (PARTIAL).
MAX_PDF_PAGES = 500
# Checked between pages only. One page's extraction (or one whole HWPX parse) is not interrupted, so this is a
# soft budget, not a hard kill. Remaining pages are reported as missing with TIME_BUDGET_EXCEEDED.
PARSE_TIME_BUDGET_SECONDS = 120.0

# Result files kept for re-reads. Local value only; BE owns long-term storage. After expiry the result route
# answers 410 RESULT_EXPIRED and the status keeps the ids and hash.
RESULT_TTL_SECONDS = 7 * 24 * 3600
# Expired-result sweep: on start and then at most this often, piggybacked on requests.
CLEANUP_INTERVAL_SECONDS = 600

MAX_CONCURRENT_JOBS = 1

CANCEL_ENABLED = True

RESTART_CLOSE_ERROR = ("AI_SERVICE_UNAVAILABLE", "서버 재시작으로 처리가 중단되었습니다. 새 시도로 다시 요청해 주세요.")

# A page whose characters are mostly U+FFFD / private-use code points gets GARBLED_TEXT_SUSPECTED.
GARBLED_RATIO = 0.3
