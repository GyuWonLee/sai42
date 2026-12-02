"""Request models and the ParsedDocument / envelope / status models (used for OpenAPI, JSON Schema and tests).

Common-contract field names (00_공통기준.md parse-local-0.1) are kept exactly. Anything this API adds lives under
``extensions.parseApi`` or in the async envelope, never as a renamed common field.
"""
from datetime import datetime
from typing import Any, Dict, List, Literal, Optional

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

UUID = r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
SHA256 = r"^[0-9a-f]{64}$"

DocumentDomain = Literal["NOTICE", "COMPANY"]
DeclaredFormat = Literal["PDF", "HWP", "HWPX", "DOCX", "PNG", "JPG", "JPEG", "OTHER"]
JobStatus = Literal["QUEUED", "PROCESSING", "SUCCEEDED", "FAILED", "CANCELLED"]
DocumentStatus = Literal["PARSED", "PARTIAL", "NO_TEXT", "UNSUPPORTED_FORMAT", "PARSE_FAILED"]
Stage = Literal["DOWNLOADING", "VALIDATING", "PARSING", "SEGMENTING", "WRITING_RESULT"]


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


# ---- request ---------------------------------------------------------------------------------------------
class FileRef(Strict):
    downloadUrl: str = Field(pattern=r"^https?://", description="짧은 만료 읽기 전용 URL. 저장·로그·응답에 남기지 않는다")
    expiresAt: datetime
    fileFormat: DeclaredFormat = Field(description="BE 신고 형식. JPG는 JPEG로 정규화해 내용 시그니처와 대조")
    fileName: str = Field(min_length=1, max_length=255)
    sizeBytes: int = Field(ge=1)
    sha256: str = Field(pattern=SHA256)


class AccessScope(Strict):
    companyId: Optional[str] = Field(default=None, pattern=UUID)
    noticeVersionId: Optional[str] = Field(default=None, pattern=UUID)


class DocumentProcessRequest(Strict):
    serviceJobId: str = Field(pattern=UUID)
    attemptNo: int = Field(ge=1)
    documentDomain: DocumentDomain
    documentId: str = Field(pattern=UUID)
    contentVersion: int = Field(ge=1)
    noticeVersionId: Optional[str] = Field(pattern=UUID)
    accessScope: AccessScope
    file: FileRef
    requestedOutputs: List[Literal["BLOCKS", "UNITS"]] = Field(min_length=1)
    parseSchemaMajor: int = Field(ge=0, description="parse-local-0.1의 주 버전 0만 지원. 그 밖은 422 PARSE_SCHEMA_UNSUPPORTED")
    resultDelivery: Literal["POLLING"]

    @field_validator("requestedOutputs")
    @classmethod
    def _outputs(cls, v):
        if len(set(v)) != len(v):
            raise ValueError("items must be unique")
        if "BLOCKS" not in v:
            raise ValueError("BLOCKS is required")
        return v

    @model_validator(mode="after")
    def _scope(self):
        s = self.accessScope
        if self.documentDomain == "NOTICE":
            if not self.noticeVersionId or s.noticeVersionId != self.noticeVersionId or s.companyId:
                raise ValueError("NOTICE needs noticeVersionId and accessScope.noticeVersionId equal to it only")
        else:
            if self.noticeVersionId is not None or not s.companyId or s.noticeVersionId:
                raise ValueError("COMPANY needs noticeVersionId null and accessScope.companyId only")
        return self


class CancelRequest(Strict):
    serviceJobId: str = Field(pattern=UUID)
    attemptNo: int = Field(ge=1)
    reasonCode: str = Field(pattern=r"^[A-Z][A-Z0-9_]{1,63}$")


# ---- ParsedDocument (common contract) ---------------------------------------------------------------------
class Versions(Strict):
    pipelineVersion: str
    parserVersion: Optional[str]
    segmentationVersion: Optional[str]
    ocrEngineVersion: Optional[str]


class CoverageReason(Strict):
    code: str
    units: List[str]


class Coverage(Strict):
    state: Literal["COMPLETE", "PARTIAL", "NOT_PROCESSED"]
    processedUnits: List[str]
    missingUnits: List[str]
    reasons: List[CoverageReason]


class Block(Strict):
    blockId: str
    documentId: str
    order: int = Field(ge=1)
    kind: Literal["TEXT", "HEADING", "TABLE_CELL", "OTHER"]
    locationKind: str
    location: Dict[str, Any]
    text: str = Field(min_length=1)
    textSha256: str = Field(pattern=SHA256)
    spanKey: str
    normalizedText: str


class Unit(Strict):
    unitId: str
    n: int = Field(ge=0)
    page: Optional[int]
    blockIds: List[str] = Field(min_length=1)
    charCount: int = Field(ge=0)
    text: str


class Warning_(Strict):
    code: str
    units: List[str]
    message: str


class ParsedDocument(Strict):
    parseSchemaVersion: Literal["parse-local-0.1"]
    parseResultId: str = Field(pattern=r"^prs-[0-9a-f]{32}$")
    documentId: str
    contentVersion: int = Field(ge=1)
    documentDomain: DocumentDomain
    fileSha256: str = Field(pattern=SHA256)
    documentStatus: DocumentStatus
    versions: Versions
    coverage: Coverage
    blocks: List[Block]
    units: List[Unit]
    blocksSha256: Optional[str] = Field(pattern=SHA256)
    warnings: List[Warning_]
    extensions: Dict[str, Any] = Field(description="parseApi namespace: format·processingUnits·segmentation·scan·ocr·error")


# ---- async envelope / status -----------------------------------------------------------------------------
class JobError(BaseModel):
    code: str
    message: str
    stage: Optional[str]
    retryable: bool
    details: Dict[str, Any]


class ResultFile(Strict):
    sha256: str
    sizeBytes: int
    declaredFormat: DeclaredFormat
    detectedFormat: Optional[str]


class ParseResultEnvelope(Strict):
    resultEnvelopeVersion: Literal["parse-api-result-0.1"]
    serviceJobId: str
    attemptNo: int
    aiJobId: str
    documentDomain: DocumentDomain
    documentId: str
    contentVersion: int
    noticeVersionId: Optional[str]
    accessScope: AccessScope
    file: ResultFile
    parseIdentitySha256: str = Field(pattern=SHA256, description="파일 해시·파서·라이브러리·구간화·요청 출력의 지문. 같으면 같은 입력·설정")
    parsedDocument: ParsedDocument
    createdAt: str
    humanReview: Literal["PENDING"]
    resultContentSha256: str = Field(pattern=SHA256, description="이 필드를 뺀 봉투의 JCS SHA-256")


class Accepted(Strict):
    serviceJobId: str
    aiJobId: str
    attemptNo: int
    documentId: str
    contentVersion: int
    fileHash: str
    noticeVersionId: Optional[str]
    status: JobStatus
    requestDisposition: Literal["CREATED", "EXISTING_JOB"]
    requestHash: str
    pipelineVersion: str


class JobStatusBody(Strict):
    serviceJobId: str
    aiJobId: str
    attemptNo: int
    documentDomain: DocumentDomain
    documentId: str
    contentVersion: int
    noticeVersionId: Optional[str]
    status: JobStatus
    stage: Optional[Stage]
    progress: Optional[Dict[str, Any]] = Field(description="참고값. 완료 예측 아님")
    resultAvailable: bool
    parseResultId: Optional[str]
    resultContentSha256: Optional[str]
    documentStatus: Optional[DocumentStatus]
    resultExpiresAt: Optional[str]
    resultExpired: bool
    latestAttemptNo: int = Field(description="이 문서·내용 버전에 AI가 받은 가장 큰 attemptNo")
    cancelRequested: bool
    error: Optional[JobError]
    pipelineVersion: str
    updatedAt: str


class ErrorResponse(BaseModel):
    success: Literal[False]
    error: JobError
    meta: Dict[str, Any]
