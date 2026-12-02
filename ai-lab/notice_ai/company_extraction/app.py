"""FastAPI router for company extraction, plus a standalone app (local proposal).

  GET  /internal/v1/company-extractions/spec         prompt, field set, BE1 mapping (for the BE to pin)
  POST /internal/v1/company-extractions/prepare      exact GMS request body + identity
  POST /internal/v1/company-extractions/postprocess  BE-held raw response -> checked AI_DRAFT candidates
  GET  /health/live, /health/ready

The common app (integration_api.app, task 114) mounts ``build_router()`` under its own auth, body cap, X-Request-Id and
error envelope. The standalone ``create_app()`` uses the evidence API's handlers with this API's version in
meta.apiVersion.
"""
import os

from fastapi import APIRouter, Body, FastAPI, Request
from starlette.concurrency import run_in_threadpool

from ..evidence_api.app import AUTH_TOKEN_ENV, ROUTE_PREFIX, install_error_handlers
from . import COMPANY_EXTRACTION_API_VERSION, EXTRACTION_SCHEMA_VERSION
from .fields import NOT_PRODUCED_BE1_KEYS, PROFILE_FIELDS_VERSIONS, be1_mapping
from .models import CompanyPostprocessRequest, CompanyPostprocessResult, CompanyPrepareRequest
from .prompt import prompt_spec
from .service import postprocess, prepare
from . import security
from ..evidence_api.errors import reject

ERRORS = {401: {"description": "AUTHENTICATION_REQUIRED (NOTICE_AI_INTERNAL_TOKEN set, wrong/missing Bearer)"},
          413: {"description": "PAYLOAD_TOO_LARGE"},
          422: {"description": "형식 오류(VALIDATION_ERROR, 필드 경로만) 또는 버전·해시·문서 상관 필드·요청 본문 불일치로 거절"}}


def build_router():
    router = APIRouter(prefix=ROUTE_PREFIX + "/company-extractions")

    @router.get("/spec", summary="기업 추출 프롬프트·항목·BE1 매핑 고정값")
    def spec(fieldSetVersion: str | None = None):
        from ..util import sha256_text
        from .fields import EXTENDED_FIELD_SET, EXTENDED_PROMPT, EXTENDED_POLICY, EXTENDED_CHECKS, EXTENDED_FIELDS
        from .prompt import instructions
        if fieldSetVersion not in (None, "company-fields-local-0.1", EXTENDED_FIELD_SET):
            raise reject("EXTRACTION_VERSION_UNSUPPORTED", "지원하지 않는 항목 버전입니다.", "VALIDATION")
        extended = fieldSetVersion == EXTENDED_FIELD_SET
        prompt = prompt_spec()
        prompt.update(promptVersion=security.PROMPT, instructions=prompt['instructions']+security.SUFFIX,
                      instructionsSha256=sha256_text(prompt['instructions']+security.SUFFIX))
        if extended:
            prompt.update(promptVersion=EXTENDED_PROMPT, fieldSetVersion=EXTENDED_FIELD_SET,
                          instructions=instructions(True)+security.SUFFIX,
                          instructionsSha256=sha256_text(instructions(True)+security.SUFFIX))
        return {"extractionSchemaVersion": security.SCHEMA, "transmissionPolicyVersion": EXTENDED_POLICY if extended else security.POLICY,
                "modelContractVersion": security.MODEL_CONTRACT, "modelContracts": security.MODEL_CONTRACTS,
                "securePromptVersion": EXTENDED_PROMPT if extended else security.PROMPT, "httpSchemaMajor": 1, "secureProfileFieldsVersions": [r["version"] for r in PROFILE_FIELDS_VERSIONS], "prompt": prompt, "be1Mapping": be1_mapping(extended),
                "be1MappingStatus": "LOCAL_DRAFT_NOT_TEAM_AGREED", "profileFieldsVersions": list(PROFILE_FIELDS_VERSIONS),
                "notProducedBe1Keys": list(NOT_PRODUCED_BE1_KEYS)}

    @router.post("/prepare", summary="기업 문서 1건의 GMS 요청 본문 조립(호출하지 않음)",
                 responses={**ERRORS, 200: {"description": "modelRequest(BE가 그대로 보낼 본문)와 입력 범위·지문"}})
    async def prepare_route(request: Request, body: CompanyPrepareRequest = Body(...)):
        if body.extractionSchemaMajor != 1:
            raise reject('SECURE_CONTRACT_REQUIRED', '기업 문서 HTTP 추출은 보안 계약 v1만 받습니다.', 'VALIDATION')
        return await run_in_threadpool(prepare, body, await request.json())

    @router.post("/postprocess", summary="BE가 보관한 GMS 원응답의 결정적 후처리(AI_DRAFT 후보)",
                 # Documented, not used as response_model: filtering would drop per-field extras (currency, ...).
                 responses={**ERRORS, 200: {"description": f"{EXTRACTION_SCHEMA_VERSION} 결과",
                                            "model": CompanyPostprocessResult}})
    async def postprocess_route(request: Request, body: CompanyPostprocessRequest = Body(...)):
        if body.extractionSchemaMajor != 1:
            raise reject('SECURE_CONTRACT_REQUIRED', '기업 문서 HTTP 후처리는 보안 계약 v1만 받습니다.', 'VALIDATION')
        return await run_in_threadpool(postprocess, body, await request.json())

    return router


def create_app():
    app = FastAPI(title="notice-ai company extraction API (local proposal, task 111)",
                  version=COMPANY_EXTRACTION_API_VERSION, docs_url=None, redoc_url=None)
    install_error_handlers(app, COMPANY_EXTRACTION_API_VERSION)
    app.include_router(build_router())

    @app.get("/health/live")
    def live():
        return {"status": "UP", "apiVersion": COMPANY_EXTRACTION_API_VERSION}

    @app.get("/health/ready")
    def ready():
        auth = "TOKEN" if os.environ.get(AUTH_TOKEN_ENV) else "LOCAL_TEST_MODE_NO_TOKEN"
        return {"status": "UP", "apiVersion": COMPANY_EXTRACTION_API_VERSION, "auth": auth,
                "modelCalls": "NONE_BE_CALLS_GMS"}

    return app
