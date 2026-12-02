"""Local company-document candidate extraction: version-pinned spec, GMS request assembly, deterministic
post-processing of the BE-held raw response. Extraction scope: project records (contract / performance certificate)
and certifications, with source pointers.

  POST /internal/v1/company-extractions/prepare      ParsedDocument -> exact GMS request body + identity
  POST /internal/v1/company-extractions/postprocess  same input + BE-held raw response -> checked AI_DRAFT candidates

Nothing here calls GMS, reads a service DB or writes a company profile. The BE calls GMS with the body as built,
keeps the raw response and sends it back; every value in the result is a draft for user confirmation (API 6.13).
The routes are a local proposal next to API 9.3; they do not replace it. The existing notice post-processing and
the common integration app are imported read-only and never changed.
"""

COMPANY_EXTRACTION_API_VERSION = "company-extraction-api-0.1.0"
# Request / result contract of the two routes.
EXTRACTION_SCHEMA_VERSION = "company-extraction-local-0.1"
EXTRACTION_SCHEMA_MAJOR = 0
# Local field set (draft namespace). Not a BE1 dictionary version; see fields.py for the BE1 mapping.
FIELD_SET_VERSION = "company-fields-local-0.1"
# Prompt text + output format. A change of either is a new version (request hashes change).
PROMPT_VERSION = "company-extract-ko-0.2"
# Deterministic checks of post-processing (value parsing, label context, table rows, status cues).
CHECKS_VERSION = "company-checks-0.1"
# Current first, checked against backend 5cca06ab ProfileFields.java:35. v6 changes employeeCount,
# not the PROJECT / CERTIFICATION extraction targets. v5 changes KIPRIS patents, not this draft
# extraction format. New BE member-project/NTIS fields do not add extraction fields. v4/v3 consumers remain
# supported; no automatic adoption or patent extraction. See fields.PROFILE_FIELDS_VERSIONS and docs section 8.
BE1_PROFILE_FIELDS_VERSIONS = ("2026-11-05.v6", "2026-11-04.v5", "2026-11-02.v4", "2026-11-01.v3")
