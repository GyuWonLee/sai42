"""Task 101 local API: deterministic post-processing of BE-held model responses, and in-request reranking.

Two routes, both synchronous and stateless:
  POST /internal/v1/structuring/postprocess  stored stage responses -> restored evidence, tree, statuses
  POST /internal/v1/rerank                   BE-filtered candidates -> per-query order with raw scores

Nothing here calls GMS or any paid API, reads a service DB, or keeps an index. The existing notice_ai
modules are imported read-only; this package never changes them.
"""

# 0.1.1 (task 114): postprocess results add the top-level `validity` summary; same input, new result hash.
EVIDENCE_API_VERSION = "evidence-api-0.1.1"
POSTPROCESS_SCHEMA_VERSION = "postprocess-local-0.1"
POSTPROCESS_SCHEMA_MAJOR = 0
RERANK_SCHEMA_VERSION = "rerank-local-0.1"
RERANK_SCHEMA_MAJOR = 0
PARSE_SCHEMA_VERSION = "parse-local-0.1"  # common ParsedDocument contract of 2026-11-02 (00_공통기준.md)
DEFAULT_PORT = 8767
