"""FastAPI app for task 101: post-processing and reranking, both synchronous and stateless.

  POST /internal/v1/structuring/postprocess
  POST /internal/v1/rerank
  GET  /health/live, /health/ready

`create_app(...)` is a standalone local server (127.0.0.1:8767). `build_postprocess_router()` and
`build_rerank_router(engine)` plus `install_error_handlers(app)` let a later common app mount the same routes.
Auth: when NOTICE_AI_INTERNAL_TOKEN is set, /internal/ routes need "Authorization: Bearer <value>"; when unset the
server is a local test server. That is not production authentication.
"""
import os
import uuid
from typing import Literal

from fastapi import APIRouter, Body, FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.concurrency import run_in_threadpool
from starlette.exceptions import HTTPException as StarletteHTTPException

from . import EVIDENCE_API_VERSION, POSTPROCESS_SCHEMA_VERSION, RERANK_SCHEMA_VERSION
from .errors import ApiError, response_body
from .postprocess import postprocess
from .postprocess_models import PostprocessRequest
from .rerank import RerankEngine, rerank
from .rerank_models import RerankRequest

ROUTE_PREFIX = "/internal/v1"
AUTH_TOKEN_ENV = "NOTICE_AI_INTERNAL_TOKEN"
MAX_BODY_BYTES = 30 * 1024 * 1024  # local cap; the J notice with every block is about 1 MB


def _rid(request):
    return request.headers.get("X-Request-Id") or "req_" + uuid.uuid4().hex[:12]


def _fields(errors):
    return sorted({".".join(str(p) for p in e["loc"] if p != "body") for e in errors})


def install_error_handlers(app, api_version=EVIDENCE_API_VERSION):
    from ..transmission_security import SecurityError
    @app.exception_handler(SecurityError)
    async def _security_error(request, exc):
        return JSONResponse(response_body(ApiError(422,str(exc),"보안 보호를 완료할 수 없습니다.","TRANSMISSION",False),_rid(request),api_version),status_code=422)
    """api_version: meta.apiVersion of every error body (the serving app; default this app's version)."""
    @app.exception_handler(ApiError)
    async def _api_error(request, exc):
        from ..secure_boundary import safe_error
        return JSONResponse(safe_error(response_body(exc, _rid(request), api_version)), status_code=exc.status)

    @app.exception_handler(RequestValidationError)
    async def _validation(request, exc):  # FastAPI's default 422 echoes input; only field paths are returned
        err = ApiError(422, "VALIDATION_ERROR", "요청 형식이 계약과 다릅니다.", "VALIDATION",
                       details={"fields": _fields(exc.errors())})
        return JSONResponse(response_body(err, _rid(request), api_version), status_code=422)

    @app.exception_handler(StarletteHTTPException)
    async def _http(request, exc):
        code = "RESOURCE_NOT_FOUND" if exc.status_code == 404 else "VALIDATION_ERROR"
        err = ApiError(exc.status_code, code, "경로를 찾을 수 없습니다." if exc.status_code == 404 else "허용되지 않은 요청입니다.")
        return JSONResponse(response_body(err, _rid(request), api_version), status_code=exc.status_code)

    @app.middleware("http")
    async def _auth_and_size(request, call_next):
        if request.url.path.startswith(ROUTE_PREFIX):
            token = os.environ.get(AUTH_TOKEN_ENV)
            if token and request.headers.get("Authorization") != f"Bearer {token}":
                err = ApiError(401, "AUTHENTICATION_REQUIRED", "내부 서비스 인증이 필요합니다.")
                return JSONResponse(response_body(err, _rid(request), api_version), status_code=401)
            size = request.headers.get("content-length")
            if size and size.isdigit() and int(size) > MAX_BODY_BYTES:
                err = ApiError(413, "PAYLOAD_TOO_LARGE", "요청 본문이 로컬 상한을 넘습니다.", details={"maxBytes": MAX_BODY_BYTES})
                return JSONResponse(response_body(err, _rid(request), api_version), status_code=413)
        return await call_next(request)


def build_postprocess_router():
    router = APIRouter(prefix=ROUTE_PREFIX)

    @router.get("/structuring/spec", summary="구조화 응답 버전·프롬프트 계약 조회")
    def structuring_spec(profile: Literal["v2", "v3", "v4", "v4.1", "v4.2", "v4.3", "v4.4", "v4.5", "v4.6", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7"] = "v5.7"):
        from .prepare import prompt_spec
        from .evaluation_stage import spec as evaluation_stage_spec
        from .derived_contract import description as derived_status_spec
        return {"supportedSchemas": [{"major": 0, "version": POSTPROCESS_SCHEMA_VERSION},
                                     {"major": 1, "version": "postprocess/v1"}, {"major": 2, "version": "postprocess/v2"}, {"major": 3, "version": "postprocess/v3"}],
                "recommendedMajor": 3, "extraction": prompt_spec(profile),
                "evaluationStage": evaluation_stage_spec(),
                "derivedStatuses": derived_status_spec(),
                "secureContract": __import__("notice_ai.secure_contract",fromlist=["description"]).description(),
                "liveVerification": "보안 계약은 오프라인·합성 검증만; 실모델·사람 검수 전"}

    @router.post("/structuring/postprocess", summary="BE가 보관한 단계별 GMS 응답의 결정적 후처리",
                 responses={200: {"description": "major 2/3: postprocess/v2·v3 (RI·보안 바이트·근거 지문); major 0/1은 로컬 보관응답 재생 전용"},
                            422: {"description": "형식 오류 또는 원문·버전·해시·참조 불일치로 거절"}})
    async def postprocess_route(request: Request, body: PostprocessRequest = Body(...)):
        # The raw JSON (already read by FastAPI) feeds the input hash; CPU work runs off the event loop.
        from ..secure_contract import guard_legacy
        guard_legacy(body.postprocessSchemaMajor in (2, 3))
        return await run_in_threadpool(postprocess, body, await request.json())

    return router


def build_rerank_router(engine):
    router = APIRouter(prefix=ROUTE_PREFIX)

    @router.post("/rerank", summary="요청 안 후보의 질의별 관련성 재정렬",
                 responses={200: {"description": f"{RERANK_SCHEMA_VERSION} 결과(ID·순위·원점수, 본문 없음)"},
                            422: {"description": "형식·범위·상한 위반"},
                            503: {"description": "AI_MODEL_NOT_READY 또는 AI_RESOURCE_BUSY"},
                            504: {"description": "AI_RERANK_TIMEOUT"}})
    async def rerank_route(request: Request, body: RerankRequest = Body(...)):
        return await run_in_threadpool(rerank, body, await request.json(), engine)

    return router


def create_app(model_dir=None, lock_path=None, threads=8, require_model=False):
    """require_model=True: /health/ready fails while the cross-encoder is unavailable (CROSS_ENCODER deployments)."""
    kwargs = {"threads": threads, "require_model": require_model}
    if lock_path is not None:
        kwargs["lock_path"] = lock_path
    engine = RerankEngine(model_dir, **kwargs)
    app = FastAPI(title="notice-ai evidence API (local, task 101)", version=EVIDENCE_API_VERSION,
                  docs_url=None, redoc_url=None)
    app.state.engine = engine
    install_error_handlers(app)

    app.include_router(build_postprocess_router())
    app.include_router(build_rerank_router(engine))

    @app.get("/health/live")
    def live():
        return {"status": "UP", "apiVersion": EVIDENCE_API_VERSION}

    @app.get("/health/ready")
    def ready():
        modes = {"POSTPROCESS": {"state": "READY", "reasons": []}, **engine.readiness()}
        auth = "TOKEN" if os.environ.get(AUTH_TOKEN_ENV) else "LOCAL_TEST_MODE_NO_TOKEN"
        if require_model and modes["CROSS_ENCODER"]["state"] == "UNAVAILABLE":
            raise ApiError(503, "AI_MODEL_NOT_READY", "리랭커 모델이 준비되지 않았습니다.", retryable=True,
                           details={"modes": {k: v["state"] for k, v in modes.items()},
                                    "reasons": modes["CROSS_ENCODER"]["reasons"]})
        return {"status": "UP", "apiVersion": EVIDENCE_API_VERSION, "modes": modes, "auth": auth,
                "crossEncoderRequired": require_model}

    return app
