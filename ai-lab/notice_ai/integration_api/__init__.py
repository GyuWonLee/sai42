"""Task 105 local integration API: document parsing (task 100) + post-processing / reranking (task 101) in one app,
with the parsers chosen from the task 102 comparison (python-hwpx for HWPX, Docling for DOCX only, PyMuPDF for PDF).

Two processes by design (see README.md "환경 전략"):
  * the API process runs in the task-101 environment (FastAPI, torch 2.7.1 CPU reranker);
  * parsing runs in a child process started with the task-102 environment's interpreter (PyMuPDF, python-hwpx,
    Docling), one process per job, killed on cancel, timeout or shutdown.

This package root and the ``parsing`` sub-package must import without FastAPI, torch or the parser libraries,
because the parser child imports them from the other environment.
"""

INTEGRATION_API_VERSION = "integration-api-0.1.0"
# pipelineVersion written into parse results produced by this service (task 100 wrote parse-api-0.1.0).
PARSE_PIPELINE_VERSION = "integrated-parse-0.1.0"
# Typed namespace added under ParsedDocument.extensions; the parse-local-0.1 fields themselves are unchanged.
INTEGRATION_EXT_VERSION = "integration-ext-0.1"
# ParsedDocument -> SourceManifest / SourceBlock projection rules (projection.py).
PROJECTION_VERSION = "source-projection-2"
DEFAULT_PORT = 8768
