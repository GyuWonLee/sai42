"""Request and result models of the company-extraction routes (company-extraction-local-0.1, BE agreement pending).

The BE sends what it holds for one company document: the ParsedDocument (parse-local-0.1) it stored, the
correlation fields it checks itself (documentId, contentVersion, parseResultId, fileSha256), the versions it pinned,
and for post-processing the raw Responses API object exactly as GMS returned it. Result models describe the output
for OpenAPI and tests; the route returns plain dicts built by postprocess.py.

Class names carry a Company prefix: the common app's OpenAPI keys components by class name, and the notice
post-processing / rerank / parse models already own PostprocessRequest, StageInput, Options, Candidate and Versions.
"""
from typing import Any, Dict, List, Literal, Optional

from pydantic import BaseModel, ConfigDict, Field

from ..parse_api.models import ParsedDocument

SHA256 = r"^[0-9a-f]{64}$"
CandidateType = Literal["PROJECT", "CERTIFICATION"]


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


class CompanyTarget(Strict):
    """Correlation fields. Each must equal the ParsedDocument's own value; nothing is looked up."""
    companyId: str = Field(min_length=1, max_length=200, description="echoed; the BE checks permission before the call")
    documentId: str = Field(min_length=1, max_length=200)
    contentVersion: int = Field(ge=1)
    parseResultId: str = Field(min_length=1, max_length=200)
    fileSha256: str = Field(pattern=SHA256)
    documentType: Literal["PROJECT_EVIDENCE", "CERTIFICATE", "PORTFOLIO", "FINANCIAL", "OTHER"] = Field(
        description="BE1 075 document_type as uploaded (6.12). PORTFOLIO/FINANCIAL/OTHER are not handled in this version")


class CompanyVersions(Strict):
    fieldSetVersion: str = Field(description="company-fields-local-0.1; opt-in company-fields-local-0.2 adds completedDate/noExpiry")
    promptVersion: str = Field(description="HTTP 0.1: company-extract-ko-0.3-secure-structured1; HTTP 0.2: company-extract-ko-0.4-completion-validity1; internal legacy: company-extract-ko-0.2")
    profileFieldsVersion: str = Field(description="BE1 ProfileFields.VERSION the BE pinned, e.g. 2026-11-01.v3")


class CompanyOptions(Strict):
    maxInputChars: Optional[int] = Field(default=None, ge=1000, description="may lower the server cap, never raise it")
    onOverflow: Literal["REJECT", "TRUNCATE_AT_BLOCK"] = Field(
        default="REJECT", description="TRUNCATE_AT_BLOCK sends whole blocks up to the cap; the result is then never COMPLETE")


class CompanyPrepareRequest(Strict):
    requestId: str = Field(min_length=1, max_length=200)
    extractionSchemaMajor: int
    target: CompanyTarget
    requestedCandidateTypes: List[CandidateType] = Field(min_length=1)
    versions: CompanyVersions
    parsedDocument: ParsedDocument
    options: CompanyOptions = CompanyOptions()


class CompanyStageInput(Strict):
    """RESPONDED: GMS answered (any response status). FAILED: the call failed without a usable response.
    NOT_EXECUTED: the BE did not call (not yet, budget blocked, cancelled)."""
    status: Literal["RESPONDED", "FAILED", "NOT_EXECUTED"]
    reason: Optional[Literal["NOT_CALLED_YET", "BUDGET_BLOCKED", "CANCELLED", "CALL_FAILED", "TIMEOUT",
                             "HTTP_ERROR"]] = None
    requestSha256: Optional[str] = Field(default=None, pattern=SHA256,
                                         description="notice_ai.util.sha256_json of the exact request body sent")
    response: Optional[Dict[str, Any]] = Field(default=None, description="raw Responses API object as received")


class CompanyPostprocessRequest(CompanyPrepareRequest):
    stage: CompanyStageInput = CompanyStageInput(status="NOT_EXECUTED", reason="NOT_CALLED_YET")


# ---- result (documentation models) ---------------------------------------------------------------------------
class CompanyEvidence(BaseModel):
    spanKey: str
    blockId: str
    blockIndex: int = Field(description="[n] number in the model input")
    locationKind: str
    location: Dict[str, Any]
    kind: str
    quote: str = Field(description="the stored block text, restored from the ParsedDocument (not model output)")
    quoteSha256: str
    match: Dict[str, Any] = Field(description="start/end/text of the value inside the block's projected text")


class CompanyFieldResult(BaseModel):
    fieldCandidateId: str = Field(description="candidateId.field, for per-field decisions (API 6.13)")
    status: Literal["EXTRACTED", "UNRESOLVED", "REJECTED", "NOT_IN_RESPONSE"] = Field(
        description="UNRESOLVED: the cited source text exists but gives no single value (relative/partial/two dates, "
                    "two amounts, '천원' scale, ...); value is null with a reason")
    value: Any = Field(description="normalised from the restored source text; null when not normalisable")
    sourceText: Optional[str] = Field(description="restored source substring the value was read from")
    evidence: Optional[CompanyEvidence]
    labelContext: Optional[str] = Field(description="LABEL_FOUND / LABEL_NOT_FOUND / LABEL_AMBIGUOUS / LABEL_CONFLICT / NOT_CHECKED")
    reviewReasons: List[str]
    rejectedReason: Optional[str]
    modelOutput: Optional[Dict[str, Any]] = Field(description="the model's own field object, kept for review")


class CompanyCandidate(BaseModel):
    candidateId: str
    type: CandidateType
    status: Literal["AI_DRAFT", "REJECTED"]
    proposalStatus: Literal["PROPOSED", "INVALID"] = Field(description="ERD 078 proposal_status")
    reviewRequired: Literal[True]
    userConfirmation: Literal["PENDING"]
    confidence: None = Field(description="not produced: no calibrated confidence exists (078 confidence is nullable)")
    fields: Dict[str, CompanyFieldResult]
    reviewReasons: List[str]
    modelReview: List[str]


class CompanyTypeStatus(BaseModel):
    status: Literal["SUCCEEDED", "NOT_FOUND_IN_PROCESSED_INPUT", "PARTIAL", "FAILED", "NOT_EXECUTED", "NOT_REQUESTED"]
    reason: Optional[str]
    candidateCount: Optional[int] = Field(description="null: not run / failed; 0: processed and nothing found")
    rejectedCount: Optional[int]


class CompanyPostprocessResult(BaseModel):
    extractionSchemaVersion: str
    requestId: str
    inputSha256: str
    target: Dict[str, Any]
    versions: Dict[str, Any]
    requestedCandidateTypes: List[CandidateType]
    input: Dict[str, Any] = Field(description="blocks sent, chars, cap, truncation, inputCoverage COMPLETE/PARTIAL/NOT_AVAILABLE")
    stage: Dict[str, Any]
    overallStatus: Literal["COMPLETE", "PARTIAL", "FAILED", "NOT_EXECUTED"] = Field(
        description="processing completeness only; see contentCheck for rejected values")
    overallReason: Optional[str]
    contentCheck: Dict[str, Any] = Field(description="validity axis, separate from overallStatus")
    typeStatuses: Dict[str, CompanyTypeStatus]
    fieldCoverage: Optional[Dict[str, Any]] = Field(description="per type, per field: status counts; null when not run")
    documentKind: Optional[Dict[str, Any]]
    candidates: List[CompanyCandidate]
    rejectedOutputs: List[Dict[str, Any]]
    modelNotFound: Optional[List[str]]
    modelReview: Optional[List[str]]
    nextModelRequest: Optional[Dict[str, Any]]
    humanReview: Literal["PENDING"]
    automaticProfileAdoptionAllowed: Literal[False]
    notes: List[str]
    ocrSources: Optional[Dict[str, Any]] = Field(
        default=None, description="present only when the document has OCR blocks (task 117): OCR input blocks, "
                                  "review reasons and the candidate fields whose evidence is OCR text; not an adoption rule")
    resultContentSha256: str
    timing: Dict[str, Any]
