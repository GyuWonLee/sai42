"""Request model of POST /internal/v1/structuring/postprocess (postprocess-local-0.1, BE agreement pending).

The BE sends what it already holds: the source manifest of the parsed documents it stored, the source blocks
(all of them, or only the ones the model responses reference), the numbered prompt units the stage-1 request
was built from, and each stage's raw Responses API object exactly as GMS returned it.
"""
from typing import Literal, Optional

from pydantic import BaseModel, ConfigDict, Field, StrictInt

DocumentStatus = Literal["PARSED", "PARTIAL", "NO_TEXT", "UNSUPPORTED_FORMAT", "PARSE_FAILED"]
USABLE_STATUSES = ("PARSED", "PARTIAL")


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


class SourceDocument(Strict):
    """One ParsedDocument (parse-local-0.1) as the BE stored it. Fields keep the common contract's names."""
    documentId: str = Field(min_length=1, max_length=200)
    contentVersion: StrictInt = Field(ge=0)
    parseResultId: str = Field(min_length=1, max_length=200)
    format: str = Field(min_length=1, max_length=20, description="PDF, HWPX, DOCX, ... as recorded by the parser")
    fileSha256: Optional[str] = Field(default=None, pattern=r"^[0-9a-f]{64}$")
    parserVersion: Optional[str] = Field(default=None, max_length=200)
    documentStatus: DocumentStatus
    blocksSha256: Optional[str] = Field(default=None, pattern=r"^[0-9a-f]{64}$",
                                        description="ingest._blocks_sha over ordered [blockId, location, text]")
    blockCount: StrictInt = Field(ge=0)


class SourceManifest(Strict):
    title: str = Field(min_length=1, max_length=500, description="notice title placed first in the stage-1 input")
    documents: list[SourceDocument] = Field(min_length=1, max_length=50)
    inputManifestSha256: Optional[str] = Field(
        default=None, pattern=r"^[0-9a-f]{64}$",
        description="optional; when sent it must equal notice_ai.ingest.input_manifest over title+documents")


class SourceBlock(BaseModel):
    """A ParsedDocument block. Extra ParsedDocument fields (order, kind, tableId, ...) are accepted and ignored."""
    model_config = ConfigDict(extra="ignore")
    blockId: str = Field(min_length=1, max_length=300)
    documentId: str = Field(min_length=1, max_length=200)
    location: dict
    text: str
    textSha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    order: Optional[StrictInt] = Field(default=None, ge=1)
    spanKey: Optional[str] = None
    contentVersion: Optional[StrictInt] = None
    parseResultId: Optional[str] = None


class PromptUnit(Strict):
    """One numbered unit [n] of the stage-1 input (seg-v2). Text is rebuilt from blocks, never sent twice."""
    n: StrictInt = Field(ge=0)
    unitKey: str = Field(min_length=1, max_length=200)
    documentId: str
    page: Optional[StrictInt] = None
    blockIds: list[str] = Field(min_length=1)


class StageInput(Strict):
    """RESPONDED: GMS answered (any response status). FAILED: the BE call failed without a usable response.
    NOT_EXECUTED: the BE did not call (not yet, budget blocked, cancelled)."""
    status: Literal["RESPONDED", "FAILED", "NOT_EXECUTED"]
    reason: Optional[Literal["NOT_CALLED_YET", "BUDGET_BLOCKED", "CANCELLED", "CALL_FAILED", "TIMEOUT",
                             "HTTP_ERROR"]] = None
    requestSha256: Optional[str] = Field(default=None, pattern=r"^[0-9a-f]{64}$",
                                         description="notice_ai.util.sha256_json of the exact request body sent")
    response: Optional[dict] = Field(default=None, description="raw Responses API object as received")


class Stages(Strict):
    stage1: StageInput = StageInput(status="NOT_EXECUTED", reason="NOT_CALLED_YET")
    stage2: StageInput = StageInput(status="NOT_EXECUTED", reason="NOT_CALLED_YET")


class Extraction(Strict):
    profile: str = Field(description="prompt profile served: v2 (default) or v3 (experimental)")
    schemaVersion: str
    segmentationVersion: str
    stage1PromptVersion: str
    stage2PromptVersion: str


class RequestedInput(Strict):
    inputKey: str = Field(min_length=1, max_length=200)
    inputKind: Literal["DOCUMENT", "BODY", "API_COMPONENT"]
    documentId: Optional[str] = Field(default=None, min_length=1, max_length=200)
    contentVersion: Optional[StrictInt] = Field(default=None, ge=0)
    parseResultId: Optional[str] = Field(default=None, min_length=1, max_length=200)
    contentFingerprint: str = Field(pattern=r"^[0-9a-f]{64}$")
    requiredAreas: list[Literal["O", "E", "T", "V", "S", "D"]] = Field(default_factory=list, max_length=6)
    scopeVersion: Literal["ALL_PARSED_BLOCKS/v1"]


class PostprocessRequest(Strict):
    requestId: str = Field(min_length=1, max_length=200)
    postprocessSchemaMajor: StrictInt
    noticeVersionId: Optional[str] = Field(default=None, max_length=200, description="echoed, not interpreted")
    structuringAttemptId: Optional[str] = Field(default=None, max_length=200,
                                                description="BE attempt id, echoed, not interpreted")
    extraction: Extraction
    requestedAreas: list[Literal["O", "E", "T", "V", "S", "D"]] = Field(min_length=1)
    sourceScope: Literal["FULL", "REFERENCED_ONLY"]
    sourceManifest: SourceManifest
    blocks: list[SourceBlock] = Field(default_factory=list, max_length=20000)
    sourceContext: Optional[dict] = Field(default=None, description="Optional source-context-1 quality/table metadata; FULL source only, hash/reference checked")
    promptUnits: Optional[list[PromptUnit]] = Field(
        default=None, max_length=20000,
        description="required for REFERENCED_ONLY; optional for FULL (then compared with the rebuilt units)")
    stages: Stages = Stages()
    requestedInputs: Optional[list[RequestedInput]] = Field(default=None, min_length=1, max_length=100)
