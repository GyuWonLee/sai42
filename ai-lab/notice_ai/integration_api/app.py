"""One local FastAPI app for parsing (async), post-processing and reranking (sync). Separate apps of tasks 94/100/101
are kept unchanged; this app mounts the task 100/101 routers and adds what ``include_router`` does not carry over.

  POST /internal/v1/document-processes                     parse request (202)            task 100 router
  GET  /internal/v1/document-processes/{aiJobId}           status (polling)               task 100 router
  GET  /internal/v1/document-processes/{aiJobId}/result    immutable parse result         task 100 router
  POST /internal/v1/document-processes/{aiJobId}/cancel    cooperative cancel (+ child kill) task 100 router
  POST /internal/v1/structuring/source-projection          parse results -> SourceManifest/Blocks (new, stateless)
  POST /internal/v1/structuring/postprocess                stored GMS responses -> evidence/tree task 101 router
  POST /internal/v1/rerank                                 in-request candidate reorder       task 101 router
  GET  /internal/v1/company-extractions/spec               prompt / fields / BE1 mapping      task 111 router
  POST /internal/v1/company-extractions/prepare            company GMS request body           task 111 router
  POST /internal/v1/company-extractions/postprocess        BE-held raw response -> drafts     task 111 router
  GET  /health/live, /health/ready

Common to all routes (CommonMiddleware + handlers below): Bearer auth on /internal/ (NOTICE_AI_INTERNAL_TOKEN;
unset = local test mode), whole-body cap (Content-Length and streamed), X-Request-Id correlation (echoed),
one error body for both ApiError classes (parse_api uses notice_ai.api.errors, evidence_api its own), validation
errors without input echo, a 500 body without exception text. Access log: method, path, status, ms, requestId
only (no query string, header, token or body). meta.apiVersion of every error is this app's version; each route's
own module version is in its success body (versions.*) and in /health/ready versions.

OCR (task 117) is off unless the operator sets NOTICE_AI_OCR_MODE=LOCAL_OPT_IN with NOTICE_AI_OCR_PYTHON and
NOTICE_AI_OCR_MODEL_DIR (or passes ocr=OcrRunner(...)). No request field switches it on; off, the parse path is the
unchanged parser child and no OCR module is imported by the parser.
"""
import logging
import os
import threading
import re
import time
import uuid
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Dict, List, Optional

from fastapi import APIRouter, Body, FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field
from starlette.concurrency import run_in_threadpool
from starlette.exceptions import HTTPException as StarletteHTTPException

from ..be3_contract.app import build_taskmatch_router
from ..api.errors import ApiError as ParseApiError
from ..company_extraction import COMPANY_EXTRACTION_API_VERSION
from ..company_extraction.app import build_router as build_company_router
from ..company_extraction.security import SCHEMA as COMPANY_EXTRACTION_HTTP_SCHEMA_VERSION
from ..evidence_api import EVIDENCE_API_VERSION, POSTPROCESS_SCHEMA_VERSION, RERANK_SCHEMA_VERSION
from ..evidence_api.app import build_postprocess_router, build_rerank_router
from .document_index import DocumentIndex, build_router as build_index_router
from .notice_contexts import build_router as build_notice_contexts_router
from ..evidence_api.cross_encoder import UNAVAILABLE
from ..evidence_api.errors import ApiError as EvidenceApiError
from ..evidence_api.rerank import RerankEngine
from ..parse_api import PARSE_SCHEMA_VERSION
from ..parse_api.app import build_router as build_parse_router
from ..parse_api.service import ParseService
from . import INTEGRATION_API_VERSION, INTEGRATION_EXT_VERSION, PARSE_PIPELINE_VERSION, PROJECTION_VERSION, policy
from .ocr import OCR_ADAPTER_VERSION
from .ocr.runner import READY as OCR_READY, OcrRunner
from .ocr.step import OcrParseStep
from .projection import ProjectionError, project_notice
from .subprocess_parser import SubprocessParser
from .hwp_sdk import HwpSdkStep

log = logging.getLogger("notice_ai.integration_api")
RID = re.compile(r"^[A-Za-z0-9._:-]{1,64}$")
REQUIRED_FORMATS = ("PDF", "HWPX")


def _json(status, body, rid):
    return JSONResponse(body, status_code=status, headers={"X-Request-Id": rid})


def error_body(code, message, rid, stage=None, retryable=False, details=None):
    return {"success": False,
            "error": {"code": code, "message": message, "stage": stage, "retryable": retryable,
                      "details": details or {}},
            "meta": {"requestId": rid, "apiVersion": INTEGRATION_API_VERSION}}


class CommonMiddleware:
    """Pure ASGI so the body cap also covers chunked bodies (no Content-Length) before any route reads them."""

    def __init__(self, app, max_body_bytes):
        self.app, self.max_body = app, max_body_bytes

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        started = time.perf_counter()
        headers = {k.decode("latin-1").lower(): v.decode("latin-1") for k, v in scope.get("headers", [])}
        rid = headers.get("x-request-id", "")
        rid = rid if RID.match(rid) else "req_" + uuid.uuid4().hex[:12]
        scope.setdefault("state", {})["request_id"] = rid
        status_holder = {}

        async def send_with_id(message):
            if message["type"] == "http.response.start":
                status_holder["status"] = message["status"]
                hs = [(k, v) for k, v in message.get("headers", []) if k.lower() != b"x-request-id"]
                message = dict(message, headers=hs + [(b"x-request-id", rid.encode())])
            await send(message)

        async def reply(status, body):
            await _json(status, body, rid)(scope, receive, send_with_id)

        try:
            if scope["path"].startswith(policy.ROUTE_PREFIX + "/"):
                token = os.environ.get(policy.AUTH_TOKEN_ENV)
                if token and headers.get("authorization") != f"Bearer {token}":
                    return await reply(401, error_body("AUTHENTICATION_REQUIRED", "내부 서비스 인증이 필요합니다.", rid))
            length = headers.get("content-length")
            if length is not None and (not length.isdigit() or int(length) > self.max_body):
                return await reply(413, error_body("PAYLOAD_TOO_LARGE", "요청 본문이 로컬 상한을 넘습니다.", rid,
                                                   details={"maxBytes": self.max_body}))
            if length is None and scope["method"] in ("POST", "PUT", "PATCH"):
                chunks, size = [], 0
                while True:
                    msg = await receive()
                    if msg["type"] == "http.disconnect":
                        return
                    size += len(msg.get("body", b""))
                    if size > self.max_body:
                        return await reply(413, error_body("PAYLOAD_TOO_LARGE", "요청 본문이 로컬 상한을 넘습니다.", rid,
                                                           details={"maxBytes": self.max_body}))
                    chunks.append(msg.get("body", b""))
                    if not msg.get("more_body"):
                        break
                body, sent = b"".join(chunks), False

                async def receive():  # noqa: F811 - replay the buffered body once
                    nonlocal sent
                    if sent:
                        return {"type": "http.disconnect"}
                    sent = True
                    return {"type": "http.request", "body": body, "more_body": False}
            await self.app(scope, receive, send_with_id)
        finally:
            log.info("%s %s %s %.1fms %s", scope["method"], scope["path"], status_holder.get("status"),
                     (time.perf_counter() - started) * 1000, rid)


def _rid(request):
    return getattr(request.state, "request_id", None) or "req_" + uuid.uuid4().hex[:12]


def install_error_handlers(app):
    async def api_error(request, exc):  # both ApiError classes expose status + body()
        return _json(exc.status, {"success": False, "error": exc.body(),
                                  "meta": {"requestId": _rid(request), "apiVersion": INTEGRATION_API_VERSION}},
                     _rid(request))

    app.add_exception_handler(ParseApiError, api_error)
    app.add_exception_handler(EvidenceApiError, api_error)

    from ..transmission_security import SecurityError

    @app.exception_handler(SecurityError)
    async def _security_error(request, exc):
        code = str(exc)
        if re.fullmatch(r"SECURITY_[A-Z_]{1,80}", code) is None:
            code = "TRANSMISSION_SECURITY_REJECTED"
        return _json(422, error_body(code, "전송 보호를 완료할 수 없습니다.", _rid(request),
                                    "TRANSMISSION", False), _rid(request))

    @app.exception_handler(ProjectionError)
    async def _projection(request, exc):
        return _json(422, error_body(exc.code, exc.message, _rid(request), "SOURCE_PROJECTION", False, exc.details),
                     _rid(request))

    @app.exception_handler(RequestValidationError)
    async def _validation(request, exc):
        fields = sorted({".".join(str(p) for p in e["loc"] if p != "body") or "body" for e in exc.errors()})
        return _json(422, error_body("VALIDATION_ERROR", "요청 형식이 계약과 다릅니다.", _rid(request), "VALIDATION",
                                     details={"fields": fields}), _rid(request))

    @app.exception_handler(StarletteHTTPException)
    async def _http(request, exc):
        code = "RESOURCE_NOT_FOUND" if exc.status_code == 404 else "VALIDATION_ERROR"
        msg = "경로를 찾을 수 없습니다." if exc.status_code == 404 else "허용되지 않은 요청입니다."
        return _json(exc.status_code, error_body(code, msg, _rid(request)), _rid(request))

    @app.exception_handler(Exception)
    async def _unexpected(request, exc):
        log.error("unhandled %s %s", type(exc).__name__, _rid(request))
        return _json(500, error_body("AI_INTERNAL_ERROR", "처리 중 예상하지 못한 오류가 났습니다.", _rid(request), retryable=True,
                                     details={"exception": type(exc).__name__}), _rid(request))


class ProjectionRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    title: str = Field(min_length=1, max_length=500)
    noticeVersionId: Optional[str] = Field(default=None, max_length=200)
    parseResults: List[Dict[str, Any]] = Field(min_length=1, max_length=50,
                                               description="파싱 결과 봉투(parse-api-result-0.1) 또는 ParsedDocument, BE 문서 순서")


def build_projection_router():
    router = APIRouter(prefix=policy.ROUTE_PREFIX, tags=["structuring"])

    @router.post("/structuring/source-projection", summary="파싱 결과 → 후처리 입력(SourceManifest·SourceBlock) 순수 변환",
                 responses={422: {"description": "봉투 해시·버전·블록 해시·순서·문서 상태 불일치"}})
    async def source_projection(body: ProjectionRequest = Body(...)):
        return await run_in_threadpool(project_notice, body.title, body.parseResults, body.noticeVersionId)

    return router


def _image_formats(ocr):
    if not ocr.enabled:
        return {"state": "NOT_SUPPORTED", "reason": "OCR_NOT_ENABLED"}
    p = ocr.probe()
    if p["state"] == OCR_READY:
        return {"state": "READY", "parserVersion": OCR_ADAPTER_VERSION, "reason": None}
    return {"state": "UNAVAILABLE", "reason": p.get("reason")}


def build_health_router(service, parser, engine, require_model, ocr, sdk):
    router = APIRouter(tags=["health"])

    @router.get("/health/live")
    def live():
        return {"status": "UP", "apiVersion": INTEGRATION_API_VERSION}

    @router.get("/health/ready")
    def ready():
        probe = parser.probe()
        formats = {f: probe.get("formats", {}).get(f, {"state": "UNAVAILABLE", "reason": probe.get("reason")})
                   for f in policy.FORMATS_ENABLED}
        image = _image_formats(ocr)
        formats.update({"HWP": sdk.readiness(),
                        "PNG": dict(image), "JPEG": dict(image)})
        ocr_probe = ocr.probe()
        workers = bool(service.threads) and all(t.is_alive() for t in service.threads)
        modes = {"BM25_ONLY": {"state": "READY", "reasons": []}, **engine.readiness()}
        problems = []
        if probe["state"] != "READY":
            problems.append("PARSER_PROCESS_" + str(probe.get("reason")))
        problems += [f"{f}_PARSER_UNAVAILABLE" for f in REQUIRED_FORMATS if formats[f].get("state") != "READY"]
        if not workers:
            problems.append("PARSE_WORKER_NOT_RUNNING")
        if parser.closed:
            problems.append("PARSER_CLOSED")
        if not os.access(service.store.root, os.W_OK):
            problems.append("DATA_DIR_NOT_WRITABLE")
        model_missing = require_model and modes["CROSS_ENCODER"]["state"] == UNAVAILABLE
        body = {"status": "UP", "apiVersion": INTEGRATION_API_VERSION,
                "versions": {"parsePipeline": PARSE_PIPELINE_VERSION, "parseSchema": PARSE_SCHEMA_VERSION,
                             "integrationExtension": INTEGRATION_EXT_VERSION, "projection": PROJECTION_VERSION,
                             "evidenceApi": EVIDENCE_API_VERSION, "postprocessSchema": POSTPROCESS_SCHEMA_VERSION,
                             "rerankSchema": RERANK_SCHEMA_VERSION,
                             "companyExtractionApi": COMPANY_EXTRACTION_API_VERSION,
                             "companyExtractionSchema": COMPANY_EXTRACTION_HTTP_SCHEMA_VERSION},
                "auth": "BEARER" if os.environ.get(policy.AUTH_TOKEN_ENV) else "LOCAL_TEST_MODE_NO_TOKEN",
                "parsing": {"worker": "RUNNING" if workers else "NOT_RUNNING",
                            "parserProcess": {"state": probe["state"], "reason": probe.get("reason"),
                                              "protocol": probe.get("protocol"), "childPython": probe.get("childPython"),
                                              "activeChildren": parser.active()},
                            "formats": formats, "ocr": ocr.mode, "doclingPdf": "OFF",
                            "ocrEngine": {"state": ocr_probe["state"], "reason": ocr_probe.get("reason"),
                                          "activeChildren": ocr.active(),
                                          "engineVersion": ocr.engine_version() if ocr_probe["state"] == OCR_READY
                                          else None}},
                "postprocess": {"state": "READY"},
                "companyExtraction": {"state": "READY", "modelCalls": "NONE_BE_CALLS_GMS"},
                "rerank": {"modes": modes, "crossEncoderRequired": require_model}}
        if problems or model_missing:
            code = "AI_SERVICE_UNAVAILABLE" if problems else "AI_MODEL_NOT_READY"
            raise ParseApiError(503, code, "통합 AI 서비스가 준비되지 않았습니다." if problems else
                                "리랭커 모델이 준비되지 않았습니다. BM25로 대체하지 않습니다.", retryable=True,
                                details={"problems": problems + (["CROSS_ENCODER_UNAVAILABLE"] if model_missing else []),
                                         "components": body})
        return body

    return router


def warm_models(index):
    """Load the e5 encoder and the cross-encoder with one tiny inference each, off the request path."""
    started = time.monotonic()
    try:
        if index.encoder is not None:
            index.encoder.encode(["warm-up"], "query: ")
        if index.rerank_scorer == "CROSS_ENCODER":
            index.reranker.rank_texts("warm-up", ["warm-up"], index.rerank_scorer)
        logging.getLogger(__name__).info("model warm-up done in %.1fs", time.monotonic() - started)
    except Exception as exc:  # warm-up is best effort; the first request loads lazily as before
        logging.getLogger(__name__).warning("model warm-up skipped: %s", type(exc).__name__)


def create_app(data_dir=policy.DEFAULT_DATA_DIR, *, parser=None, parser_python=None, model_dir=None, lock_path=None,
               threads=8, require_model=False, start_worker=True, hook=None, max_body_bytes=policy.MAX_BODY_BYTES,
               probe_on_start=True, preload_model=False, ocr=None, sdk_config=None, warm_on_start=False):
    parser = parser or SubprocessParser(python=parser_python)
    ocr = ocr or OcrRunner()  # operator environment; OFF unless NOTICE_AI_OCR_MODE=LOCAL_OPT_IN
    parse_fn = OcrParseStep(parser, ocr) if ocr.enabled else parser
    if sdk_config is None and os.environ.get('NOTICE_AI_HWP_SDK_MODE') == 'SSH_QUEUE':
        from .hwp_sdk_queue import QueuedHwpSdkStep
        sdk = QueuedHwpSdkStep(parser, os.environ['NOTICE_AI_HWP_SDK_WORK_ROOT'])
    else:
        sdk = HwpSdkStep(parser, sdk_config)
    from .hwp_oss import OssHwpStep, with_fallback
    # Derived HWPX is kept beside the parse result (same expiry) for BE's own preview (GET /{aiJobId}/derived-hwpx).
    oss = OssHwpStep(parser, artifact_dir=Path(data_dir) / "results")
    # Only when the SDK queue is on: servers with the jar but the SDK off keep the plain parser path, which the
    # server-side required checks (OCR offline) assert. SDK removal will change this together with those checks.
    if sdk.enabled:
        # HWP conversion uses the current parser; all other inputs retain the optional OCR path.
        # SDK first by default (preview PDF), the converter on worker problems and to keep the HWPX after SDK parses;
        # NOTICE_AI_HWP_OSS_FIRST=true reverses the order.
        previous_parse_fn = parse_fn
        hwp = with_fallback(sdk, oss)
        from ..parse_api.formats import detect
        def parse_fn(path, **kw):
            with Path(path).open("rb") as stream:
                head = stream.read(32)
            if detect(path) == "HWP" or head.startswith(b"HWP Document File V3"):
                return hwp(path, **kw)
            return previous_parse_fn(path, **kw)
    service = ParseService(Path(data_dir), start_worker=start_worker, hook=hook, parse_fn=parse_fn,
                           pipeline_version=PARSE_PIPELINE_VERSION)
    kwargs = {"threads": threads, "require_model": require_model}
    if lock_path is not None:
        kwargs["lock_path"] = lock_path
    engine = RerankEngine(model_dir, **kwargs)

    @asynccontextmanager
    async def lifespan(app):
        if probe_on_start:
            await run_in_threadpool(parser.probe)
            if ocr.enabled:
                await run_in_threadpool(ocr.probe)
        if preload_model:
            await run_in_threadpool(engine.preload)
        if warm_on_start:
            # Interactive chat: the first request after a restart paid both CPU model loads (~13-17 s per search).
            threading.Thread(target=warm_models, args=(document_index,), daemon=True, name="model-warmup").start()
        yield
        sdk.close()
        parser.close()  # kill running parser children; open jobs are closed as restarted on next start
        service.close()
        ocr.close()
        enc = engine.encoder
        enc.model = enc.tok = None  # drop the CPU model (weights freed with the last reference)

    app = FastAPI(title="notice-ai integrated AI API (local, task 105)", version=INTEGRATION_API_VERSION,
                  description="로컬 통합 API. 파싱(비동기)·후처리·리랭킹·기업 문서 후보 추출 후처리(동기). BE·팀 합의 전. "
                              "GMS·Docling PDF 호출 없음. OCR은 기본 OFF이며 운영자 환경 설정으로만 켠다(요청으로 켤 수 없음).",
                  lifespan=lifespan, docs_url=None, redoc_url=None)
    app.state.service, app.state.parser, app.state.engine, app.state.ocr = service, parser, engine, ocr
    app.state.sdk = sdk
    install_error_handlers(app)
    app.include_router(build_parse_router(service))
    app.include_router(build_projection_router())
    app.include_router(build_postprocess_router())
    app.include_router(build_rerank_router(engine))
    app.include_router(build_taskmatch_router())
    document_index = DocumentIndex(service, reranker=engine)
    app.include_router(build_index_router(document_index))
    app.include_router(build_notice_contexts_router(document_index))
    app.include_router(build_company_router(), tags=["company-extraction"])
    app.include_router(build_health_router(service, parser, engine, require_model, ocr, sdk))
    app.add_middleware(CommonMiddleware, max_body_bytes=max_body_bytes)
    return app
