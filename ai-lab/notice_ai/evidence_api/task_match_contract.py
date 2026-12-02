"""Proposed API 9.6 wire contract and offline validation only. No router or judgment provider.

Mirrors TaskMatchClient + strict TaskMatchResponseValidator on backend 99e2cb49.
Proven-empty tasks bypass 9.6 in BE3; they must not be sent as an ordinary empty request.
"""
from typing import Literal
from uuid import UUID
from pydantic import Field, StrictBool
from .postprocess_models import Strict


class Task(Strict):
    id: UUID
    text: str = Field(min_length=1, max_length=50000)
    noticeEvidenceIds: list[UUID] = Field(max_length=500)


class Project(Strict):
    id: UUID
    title: str = Field(min_length=1, max_length=1000)
    description: str | None = Field(default=None, max_length=50000)
    sourceType: str = Field(min_length=1, max_length=200)
    companyEvidenceIds: list[UUID] = Field(max_length=500)


class TaskMatchRequest(Strict):
    schemaVersion: Literal["task-matches/v1"]
    companyId: UUID
    dataBasis: Literal["PUBLIC_ONLY", "COMPANY_SHARED"]
    profileRevisionId: UUID
    companyProfileVersion: int = Field(strict=True, gt=0)
    noticeVersionId: UUID
    tasks: list[Task] = Field(min_length=1, max_length=500)
    projects: list[Project] = Field(max_length=1000)
    companyComparisonCompleted: StrictBool


class Match(Strict):
    taskId: UUID
    comparable: StrictBool
    relevance: Literal["DIRECT", "PARTIAL", "INDIRECT", "NO_EVIDENCE"] | None
    nonComparableReason: Literal["NOTICE_TEXT_AMBIGUOUS", "COMPANY_INFORMATION_INSUFFICIENT", "EXTRACTION_FAILED"] | None
    noticeEvidenceIds: list[UUID] = Field(max_length=500)
    companyEvidenceIds: list[UUID] = Field(max_length=500)
    projectIds: list[UUID] = Field(max_length=1000)


class TaskMatchResponse(Strict):
    schemaVersion: Literal["task-matches/v1"]
    matches: list[Match] = Field(min_length=1, max_length=500)
    modelVersion: str = Field(min_length=1, max_length=200)
    promptVersion: str = Field(min_length=1, max_length=200)


def validate(request, response):
    tasks = {t.id: t for t in request.tasks}
    projects = {p.id: p for p in request.projects}
    matches = {m.taskId: m for m in response.matches}
    if len(tasks) != len(request.tasks) or len(projects) != len(request.projects):
        raise ValueError("DUPLICATE_REQUEST_IDENTITY")
    if len(matches) != len(response.matches) or set(matches) != set(tasks):
        raise ValueError("TASK_SET_MISMATCH")
    company_ids = {e for p in request.projects for e in p.companyEvidenceIds}
    for m in response.matches:
        if (not set(m.noticeEvidenceIds) <= set(tasks[m.taskId].noticeEvidenceIds)
                or not set(m.companyEvidenceIds) <= company_ids or not set(m.projectIds) <= set(projects)):
            raise ValueError("EVIDENCE_NOT_ALLOWED")
        if m.nonComparableReason == "EXTRACTION_FAILED":
            raise ValueError("EXTRACTION_FAILED")
        if (m.comparable and (m.relevance is None or m.nonComparableReason is not None)
                or not m.comparable and (m.relevance is not None or m.nonComparableReason is None)
                or m.comparable and m.relevance == "NO_EVIDENCE" and not request.companyComparisonCompleted
                or m.comparable and m.relevance != "NO_EVIDENCE" and not m.companyEvidenceIds):
            raise ValueError("MODEL_RESULT_INVALID")
    return response
