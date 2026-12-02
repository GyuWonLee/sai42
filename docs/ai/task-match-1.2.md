# Task match 1.2 — common-app integration

2026-11-11. Common-app integration on backend `e9ef0722`, incorporating the previously local 1.2 candidate.
Publication of this change does not imply production deployment or BE3 recovery activation.
See [stored-response recovery and operations](task-match-postprocess-recovery.md) for replay invariants,
retryable HTTP 500, proposed backoff/alerts and the BE3 scoring-reuse prerequisite.

## HTTP and ownership

- `GET /internal/v1/task-matches/spec`
- `POST /internal/v1/task-matches/prepare`
- `POST /internal/v1/task-matches`

All use the common middleware, `Authorization: Bearer` and `NOTICE_AI_INTERNAL_TOKEN`.
The BE consumer contract is `task-match-1.2`, prompt `task-match-prompt-1.2-secure1`.
The HTTP adapter also preserves secure 1.1 compatibility; 1.0 generation is blocked.
Pure old functions remain for local replay. The unrelated old structuring router is not mounted.
AI prepares/validates; BE owns the ledger, provider send, original response retention, 101/103 and aggregation.
No provider client, retry or model call is added by this module.

## Fixed evidence

Each task in 1.2 requires a nonempty `noticeEvidenceIds` and `evidenceSource`.
All tasks in one request must use the same source.
`fixedInput.evidenceFallbackReason` is a required key, including JSON null when not using fallback.

| BE2 Area.taskEvidenceState | AI task.evidenceSource | AI fixedInput.evidenceFallbackReason |
|---|---|---|
| ADOPTED_013 | ADOPTED_013 | null |
| ADOPTION_HAS_NO_013 | EXTRACTION_CITATION | ADOPTION_HAS_NO_013 |

The BE maps the Area signal; the AI endpoint does not accept a second copy or query the DB.
The fallback is only for a sealed adoption with no task 013 anywhere, not a partial missing-task case.
BE must prove and authorize per-task citations, merged-task membership, currentness and ownership before preparing.
Missing/null/unproven Area signal is not evidence for fallback. A task with empty evidence is held before prepare.
The API rejects empty evidence, missing reason, mixed sources and inconsistent source/reason.
Company evidence is scoped to the selected projects (BE1 056 IDs); notice evidence is the authorized per-task 009 snapshot.
The candidate's ability to validate fallback does not enable the BE fallback gate.

## Two different hashes

`modelRequestSha256` keeps the existing AI canonical-JSON algorithm.
`wireRequestSha256` is SHA256 of exact UTF-8 modelRequest bytes:
Python `json.dumps(ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False)`.
Keys are sorted by Unicode code point, arrays preserve order, with no BOM or whitespace.
JSON numbers in modelRequest are integers only; nested floats are rejected before preparing an outbound request.
`store:false`, `stream:false`, `max_completion_tokens:8000`, and no temperature are retained.
Java `TaskMatchWireBytes` implements this wire algorithm. It is distinct from the BE3 fixed-input envelope's UTF-16 key sort.
The validation response carries the same wire SHA; BE compares it with the prepared ledger value.
New checks leave the 323 1.2 prepare/finish bodies and hashes unchanged for existing fixtures.

## Completion and failure

Normal non-comparable: `comparable=false`, `relevance=null`, one of
`NOTICE_TEXT_AMBIGUOUS` / `COMPANY_INFORMATION_INSUFFICIENT`.
`EXTRACTION_FAILED`, missing/duplicate task output, foreign evidence, refusal, incomplete output or request-hash mismatch are rejected.
`NO_EVIDENCE` requires BE's completed-company-comparison flag and empty selected projects/company evidence.
No relevance is an official score; `aggregateOwner=BE3`, `weightsUsed=false`, human review stays PENDING.
Replaying the same stored completion is deterministic and performs no paid retry.

BE3's new rules (ratio below .5 undetermined, .5 judged, zero tasks undetermined,
participation-only intentional skip, 101 mode/finalization migrations) remain BE-owned.
Do not send zero tasks to this endpoint or manufacture task output for an intentionally skipped step.

## Release boundary

BE consumer settings: BE3_TASK_MATCH_ENABLED=false, BE3_TASK_MATCH_BASE_URL,
BE3_TASK_MATCH_INTERNAL_TOKEN (same secret as NOTICE_AI_INTERNAL_TOKEN).
Base URL has no API path. Each BE→AI request has a total 30-second bound including connect and body receive,
connect at most 5 seconds inside that bound, and no automatic retry.
A postprocess timeout retains provider bytes and does not trigger provider resend. Unknown send outcome stays UNKNOWN.

Production URL is not established by local tests. Before reporting it, deploy the compatible common app,
verify the exact release, authenticated spec and both routes from the real BE container,
and preserve OFF switches and the existing parser/company/chat contracts.
Role/ACL work, 010 v3, BE3 migrations and input_file retention are not implemented by this change.
