"""Local async document-parsing API (task 100). PDF and HWPX are parsed with the existing CPU parsers.

Separate from the notice-structuring server in ``notice_ai.api``: own app, router, job store and data folder.
Entry points: ``create_app(data_dir)`` and ``build_router(service)`` in ``app.py``. See README.md.
"""

PARSE_API_VERSION = "parse-api-0.1.0"
PARSE_SCHEMA_VERSION = "parse-local-0.1"
RESULT_ENVELOPE_VERSION = "parse-api-result-0.1"
SUPPORTED_PARSE_SCHEMA_MAJORS = (0,)
