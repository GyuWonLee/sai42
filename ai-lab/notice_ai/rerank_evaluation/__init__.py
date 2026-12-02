"""Task 111 offline rerank evaluation (prepared before BE3): evaluation-set format, AI-draft labels with a human
review sheet, prediction files and a calculator that compares systems on the same queries, candidates and K.

query     = an RFP evaluation item or task item (original text + ID), kept apart by ``kind``.
candidate = a company record / description / evidence text with its document or profile version.
Relevance and performance recognition are separate labels. AI labels stay drafts until a person reviews them;
metrics over unreviewed labels are reported as PRE_REVIEW_REFERENCE, never as measured quality. A system without
predictions for a query is left out of that query, not scored 0.

Nothing here loads a model, downloads anything or calls the BE / GMS. BM25 predictions come from the existing
evidence_api.rerank (imported read-only); CROSS_ENCODER predictions are read from a file produced later.
"""

EVAL_SET_SCHEMA_VERSION = "rerank-eval-set-local-0.1"
PREDICTION_SCHEMA_VERSION = "rerank-eval-pred-local-0.1"
REPORT_SCHEMA_VERSION = "rerank-eval-report-local-0.1"
