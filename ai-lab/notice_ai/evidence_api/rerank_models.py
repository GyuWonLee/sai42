"""Request model of POST /internal/v1/rerank (rerank-local-0.1; based on 096 rerank-0.1-draft, BE agreement pending).

The BE filters candidates by permission before the call. The AI checks the request against its own declared
scope defensively and never widens it: no index, no DB lookup, no search outside the request.
"""
from typing import Literal, Optional

from pydantic import BaseModel, ConfigDict, Field


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


class AccessScope(Strict):
    companyId: str = Field(min_length=1, max_length=200)
    dataBasis: Literal["COMPANY_SHARED", "PUBLIC_ONLY"]
    noticeVersionId: Optional[str] = Field(default=None, max_length=200)


class ProfileRevision(Strict):
    revisionId: Optional[str] = None
    profileVersion: Optional[int] = None
    profileHash: Optional[str] = None


class QuerySource(Strict):
    documentId: Optional[str] = None
    contentVersion: Optional[int] = None
    spanKeys: list[str] = Field(default_factory=list)
    taskItemId: Optional[str] = None


class Query(Strict):
    queryId: str = Field(min_length=1, max_length=200)
    text: str = Field(min_length=1, max_length=4000)
    textSha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    source: Optional[QuerySource] = None


class CandidateSource(Strict):
    documentId: Optional[str] = None
    contentVersion: Optional[int] = None
    parseResultId: Optional[str] = None
    unitId: Optional[str] = None
    spanKeys: list[str] = Field(default_factory=list)


class CandidateScope(Strict):
    companyId: str = Field(min_length=1, max_length=200)


class Candidate(Strict):
    candidateId: str = Field(min_length=1, max_length=200)
    kind: Literal["COMPANY_DOCUMENT_UNIT", "PERFORMANCE_RECORD", "COMPANY_PROFILE_ITEM"]
    text: str = Field(min_length=1, max_length=20000)
    textSha256: str = Field(pattern=r"^[0-9a-f]{64}$")
    recordId: Optional[str] = None
    evidenceId: Optional[str] = None
    source: CandidateSource = CandidateSource()
    scope: CandidateScope


class Options(Strict):
    scorer: Literal["BM25_ONLY", "CROSS_ENCODER"] = Field(
        description="required; BM25_ONLY is an explicit baseline, never a silent fallback")
    topK: int = Field(default=5, ge=1, le=50)
    returnAllScores: bool = False
    firstStage: Literal["AUTO", "NONE"] = Field(
        default="AUTO", description="AUTO: BM25 narrows to directRerankMax before the model; NONE: refuse instead")
    directRerankMax: Optional[int] = Field(default=None, ge=1, description="may lower the server cap, never raise it")
    maxCandidates: Optional[int] = Field(default=None, ge=1, description="may lower the server cap, never raise it")
    timeoutMs: Optional[int] = Field(default=None, ge=100, description="may lower the server cap, never raise it")


class RerankRequest(Strict):
    requestId: str = Field(min_length=1, max_length=200)
    rerankSchemaMajor: int
    purpose: Literal["TASK_EVIDENCE"]
    accessScope: AccessScope
    profileRevision: Optional[ProfileRevision] = None
    queries: list[Query] = Field(min_length=1)
    candidates: list[Candidate] = Field(default_factory=list)
    options: Options
