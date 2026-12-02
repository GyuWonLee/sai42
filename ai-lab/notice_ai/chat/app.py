"""Authenticated internal chat endpoint. Defaults to disabled paid provider.

Run separately with uvicorn; BE is the only public authentication boundary.
"""
import hmac
import os
import logging
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from fastapi.exceptions import RequestValidationError
from pydantic import BaseModel, ConfigDict, Field
from .engine import Evidence, generate, Unsafe
from .provider import GmsProvider, ProviderFailure

logger = logging.getLogger(__name__)
SAFE_VALIDATION_CATEGORIES = frozenset({"CONTENT_RESTRICTED", "INVALID_EVIDENCE", "INVALID_REFERENCE",
    "UNVERIFIED_LINK", "INPUT_LIMIT", "TRIAL_USAGE_INVALID", "TRIAL_INPUT_LIMIT", "TRIAL_SOURCE_RESTRICTED",
    "TOOL_LIMIT", "TOOL_NOT_ALLOWED", "TOOL_FIELD_NOT_ALLOWED", "TOOL_RESULT_LIMIT",
    "TOOL_TOPIC_NOT_ALLOWED", "TOOL_PAGINATION_INVALID", "NOTICE_STATUS_INVALID", "PREPARATION_STATUS_INVALID"})


class Source(BaseModel):
    model_config = ConfigDict(extra="forbid")
    evidenceId: str = Field(max_length=128)
    documentId: str = Field(max_length=128)
    version: str = Field(max_length=128)
    text: str = Field(max_length=6000)
    sourceType: str = Field(pattern="^(NOTICE_DOCUMENT|COMPANY_PROFILE|COMPANY_DOCUMENT)$")
    title: str = Field(max_length=200)
    location: dict
    revisionEvidenceIds: list[str] | None = None
    noticeEvidenceIds: list[str] | None = Field(default=None, max_length=2000)


class Turn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    role: str = Field(pattern="^(USER|ASSISTANT)$")
    text: str = Field(max_length=1000)


class Answer(BaseModel):
    model_config = ConfigDict(extra="forbid")
    accessMode: str = Field(default="MEMBER", pattern="^(MEMBER|PUBLIC_TRIAL)$")
    tokenBudget: int | None = Field(default=None, ge=1025, le=20000, strict=True)
    content: str = Field(min_length=1, max_length=4000)
    conversationType: str = Field(pattern="^(NOTICE|GENERAL)$")
    evidence: list[Source] = Field(default_factory=list, max_length=6)
    history: list[Turn] = Field(default_factory=list, max_length=6)
    tools: list[dict] = Field(default_factory=list,max_length=2)


class DevFake:
    """Explicit local wiring mode; does not simulate model factual quality."""
    def complete(self, **kwargs):
        self.last_usage = {"inputTokens": 0, "outputTokens": 0}
        import json
        payload=json.loads(kwargs["input"])
        return {"text":"현재 자료만으로 확정할 수 없습니다. 기업 프로필과 자료 처리 상태를 확인해 주세요.",
                "evidenceIds":[s["id"] for s in payload["sources"][:1]],"screens":["COMPANY_PROFILE","DOCUMENTS"]}


def create_app(provider=None, key=None):
    app=FastAPI(title="Chat internal API",docs_url=None,redoc_url=None)
    internal_key=key if key is not None else os.getenv("CHAT_INTERNAL_KEY","")

    @app.middleware("http")
    async def boundary(request:Request, call_next):
        auth=request.headers.get("authorization","")
        if len(internal_key)<24 or not hmac.compare_digest(auth,"Bearer "+internal_key):
            return JSONResponse({"code":"UNAUTHORIZED"},status_code=401)
        # Read with a hard cap even when content-length is absent or forged.
        chunks=[];total=0
        async for chunk in request.stream():
            total+=len(chunk)
            if total>48000:return JSONResponse({"code":"INPUT_LIMIT"},status_code=413)
            chunks.append(chunk)
        request._body=b"".join(chunks)
        return await call_next(request)

    @app.exception_handler(RequestValidationError)
    async def invalid(request, error):
        return JSONResponse({"code":"INVALID_CHAT_REQUEST"},status_code=422)

    @app.get("/internal/chat/ready")
    def ready():
        enabled = provider is not None or (os.getenv("CHAT_PAID_ENABLED")=="true" and bool(os.getenv("CHAT_GMS_KEY")) and bool(os.getenv("CHAT_GMS_RESPONSES_URL")))
        return JSONResponse({"status":"UP" if enabled else "UNAVAILABLE","providerConfigured":enabled},status_code=200 if enabled else 503)

    @app.post("/internal/chat/answer")
    def answer(body:Answer):
        if (body.accessMode == "PUBLIC_TRIAL") != (body.tokenBudget is not None):
            return JSONResponse({"code":"INVALID_CHAT_REQUEST"},status_code=422)
        selected_provider=provider
        if selected_provider is None:
            if os.getenv("CHAT_DEV_FAKE")=="true": selected_provider=DevFake()
            elif os.getenv("CHAT_PAID_ENABLED")=="true":
                selected_provider=GmsProvider(os.environ["CHAT_GMS_RESPONSES_URL"],os.environ["CHAT_GMS_KEY"],enabled=True)
            else:return JSONResponse({"code":"CHAT_PROVIDER_DISABLED"},status_code=503)
        try:
            evidence=[Evidence(s.evidenceId,s.documentId,s.version,s.text,s.location,s.sourceType,s.title) for s in body.evidence]
            result=generate(selected_provider,body.content,evidence,[t.model_dump() for t in body.history],body.conversationType,body.tools,token_budget=body.tokenBudget)
            used={e["evidence_id"] for e in result["evidence"]}
            result["evidence"]=[s.model_dump(exclude_none=True) for s in body.evidence if s.evidenceId in used]
            return result
        except Unsafe as failure:
            category = failure.args[0] if failure.args and failure.args[0] in SAFE_VALIDATION_CATEGORIES else "CONTENT_RESTRICTED"
            logger.warning("chat_answer_failed category=%s", category)
            return JSONResponse({"code":"CONTENT_RESTRICTED"},status_code=422)
        except Exception as failure:
            category = failure.category if isinstance(failure,ProviderFailure) and failure.category in ProviderFailure.CATEGORIES else "PROVIDER_OUTCOME_UNKNOWN"
            logger.warning("chat_answer_failed category=%s", category)
            return JSONResponse({"code":"PROVIDER_OUTCOME_UNKNOWN"},status_code=502)

    return app


app=create_app()
