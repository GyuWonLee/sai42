"""FastAPI app and router for the document-parsing API (local, parse-local-0.1).

  POST /internal/v1/document-processes                    202 Accepted
  GET  /internal/v1/document-processes/{aiJobId}          200 status (polling)
  GET  /internal/v1/document-processes/{aiJobId}/result   200 stored result bytes | 409 | 410
  POST /internal/v1/document-processes/{aiJobId}/cancel   200 status
  GET  /health/live, /health/ready

Composition for a shared app (task ④): ``service = ParseService(dir)``, ``app.include_router(build_router(service))``
and ``install_error_handlers(app)``. ``create_app`` does exactly that for this API alone.
"""
import json
import os
import uuid
from pathlib import Path

from fastapi import APIRouter, Depends, FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, Response
from starlette.exceptions import HTTPException as StarletteHTTPException

from ..api.errors import ApiError
from . import PARSE_API_VERSION, policy
from .models import Accepted, CancelRequest, DocumentProcessRequest, ErrorResponse, JobStatusBody, ParseResultEnvelope
from .service import ParseService

AI_LAB = Path(__file__).resolve().parents[2]
# Task-100 owned output folder (not ai-lab/runs). Restart semantics need a stable folder, hence one default.
DEFAULT_DATA_DIR = AI_LAB.parent / "output" / "ai-parse-api-20261102" / "runs" / "server-default"
BASE = policy.ROUTE_PREFIX + "/document-processes"
ERRORS = {s: {"model": ErrorResponse} for s in (401, 404, 409, 410, 413, 422)}


def _rid(request):
    return request.headers.get("X-Request-Id") or "req_" + uuid.uuid4().hex[:12]


def error_body(err, request_id):
    return {"success": False, "error": err.body(), "meta": {"requestId": request_id, "pipelineVersion": PARSE_API_VERSION}}


def _fields(errors):
    return sorted({".".join(str(p) for p in e["loc"] if p != "body") or "body" for e in errors})


def install_error_handlers(app):
    """Error body of api/errors.py. FastAPI's default 422 body (which echoes the input, URL included) is replaced."""
    @app.exception_handler(ApiError)
    async def _api_error(request, exc):
        return JSONResponse(error_body(exc, _rid(request)), status_code=exc.status)

    @app.exception_handler(RequestValidationError)
    async def _validation(request, exc):
        err = ApiError(422, "VALIDATION_ERROR", "요청 형식이 계약과 다릅니다.", details={"fields": _fields(exc.errors())})
        return JSONResponse(error_body(err, _rid(request)), status_code=422)

    @app.exception_handler(StarletteHTTPException)
    async def _http(request, exc):
        code = "RESOURCE_NOT_FOUND" if exc.status_code == 404 else "VALIDATION_ERROR"
        err = ApiError(exc.status_code, code, "경로를 찾을 수 없습니다." if exc.status_code == 404 else "허용되지 않은 요청입니다.")
        return JSONResponse(error_body(err, _rid(request)), status_code=exc.status_code)


def require_internal_token(request: Request):
    """Bearer NOTICE_AI_INTERNAL_TOKEN when the variable is set; unset = local test mode (not production auth)."""
    token = os.environ.get(policy.AUTH_TOKEN_ENV)
    if token and request.headers.get("Authorization") != f"Bearer {token}":
        raise ApiError(401, "AUTHENTICATION_REQUIRED", "내부 서비스 인증이 필요합니다.")


def build_router(service):
    router = APIRouter(prefix=BASE, dependencies=[Depends(require_internal_token)], tags=["document-processes"],
                       responses=ERRORS)

    def job_or_404(ai_job_id):
        row = service.store.get(ai_job_id)
        if row is None:
            raise ApiError(404, "RESOURCE_NOT_FOUND", "알 수 없는 aiJobId입니다.", details={"aiJobId": ai_job_id})
        return row

    @router.post("", status_code=202, response_model=Accepted, summary="문서 파싱 요청(비동기)")
    def create(body: DocumentProcessRequest):
        req = body.model_dump(mode="json")
        # Echo the scope as sent: only the key that matches the domain (model already checked it).
        req["accessScope"] = {k: v for k, v in req["accessScope"].items() if v is not None}
        row, disposition = service.accept(req)
        return {"serviceJobId": row["service_job_id"], "aiJobId": row["ai_job_id"], "attemptNo": row["attempt_no"],
                "documentId": row["document_id"], "contentVersion": row["content_version"],
                "fileHash": row["file_sha256"], "noticeVersionId": row["notice_version_id"],
                "status": row["job_status"], "requestDisposition": disposition, "requestHash": row["request_hash"],
                "pipelineVersion": service.pipeline_version}

    @router.get('/preview-capability',summary='SDK 원본 PDF 워커 가동 확인')
    def preview_capability():
        import time
        ready=False
        if os.environ.get('NOTICE_AI_HWP_SDK_MODE')=='SSH_QUEUE':
            try:
                worker=json.loads((Path(os.environ['NOTICE_AI_HWP_SDK_WORK_ROOT'])/'worker.json').read_text())
                ready=worker['state']=='READY' and 0<=time.time()-worker['at']<30
            except (OSError,ValueError,KeyError,TypeError):pass
        from ..integration_api.hwp_oss import OssHwpStep
        # derivedHwpx: HWP5 is converted on this server (hwp2hwpx) and GET /{aiJobId}/derived-hwpx can serve it.
        hwpx=OssHwpStep(None).readiness()
        return {'nativePreview':os.environ.get('NOTICE_AI_HWP_SDK_MODE')=='SSH_QUEUE','workerReady':ready,
                'derivedHwpx':hwpx['state']=='READY','derivedHwpxReason':hwpx['reason']}

    @router.get("/{ai_job_id}", response_model=JobStatusBody, summary="작업 상태(polling)")
    def status(ai_job_id: str):
        service.maybe_cleanup()
        return service.status_body(job_or_404(ai_job_id))

    @router.get("/{ai_job_id}/result", summary="불변 파싱 결과(SUCCEEDED 뒤)",
                responses={200: {"model": ParseResultEnvelope}})
    def result(ai_job_id: str):
        service.maybe_cleanup()
        row = job_or_404(ai_job_id)
        if row["job_status"] in ("QUEUED", "PROCESSING"):
            raise ApiError(409, "AI_JOB_NOT_COMPLETED", "처리가 끝나지 않았습니다.", row["stage"], True,
                           {"aiJobId": ai_job_id, "status": row["job_status"]})
        if row["job_status"] != "SUCCEEDED":
            details = {"aiJobId": ai_job_id, "status": row["job_status"]}
            if row["error_json"]:
                details["cause"] = json.loads(row["error_json"])["code"]
            raise ApiError(409, "AI_RESULT_NOT_AVAILABLE", "결과 없이 종료된 실행입니다.", row["stage"], False, details)
        path = service.store.result_path(row)
        if row["result_deleted_at"] or not path.exists():
            raise ApiError(410, "RESULT_EXPIRED", "로컬 보관 기간이 지나 결과 파일을 삭제했습니다. 새 시도로 다시 요청해 주세요.",
                           None, False, {"aiJobId": ai_job_id, "parseResultId": row["parse_result_id"],
                                         "resultContentSha256": row["result_sha256"]})
        return Response(path.read_bytes(), media_type="application/json")

    @router.get('/{ai_job_id}/preview',summary='HWP SDK 원본 페이지 PDF(동일 결과 보관기간)',
                responses={200:{'content':{'application/pdf':{}}}})
    def sdk_preview(ai_job_id: str):
        # Reuse result's status/expiry/ownership boundary, never an arbitrary filesystem path.
        response=result(ai_job_id)
        if os.environ.get('NOTICE_AI_HWP_SDK_MODE')!='SSH_QUEUE':
            raise ApiError(409,'HWP_PREVIEW_NOT_AVAILABLE','SDK 원본 미리보기가 없습니다.',None,False,{})
        from ..integration_api.hwp_preview import native_preview
        return native_preview(json.loads(response.body),os.environ['NOTICE_AI_HWP_SDK_WORK_ROOT'])

    @router.get('/{ai_job_id}/derived-hwpx',summary='HWP5를 이 서버에서 변환한 HWPX(동일 결과 보관기간). BE가 원본 미리보기 PDF를 직접 만든다',
                responses={200:{'content':{'application/hwp+zip':{}}}})
    def derived_hwpx(ai_job_id: str):
        # Same status/expiry/ownership boundary as /result (404·409 AI_JOB_NOT_COMPLETED·410 RESULT_EXPIRED).
        row=job_or_404(ai_job_id)
        response=result(ai_job_id)
        from ..integration_api.hwp_oss import derived_hwpx_response
        return derived_hwpx_response(json.loads(response.body),service.store.results,row['parse_result_id'])

    if policy.CANCEL_ENABLED:
        @router.post("/{ai_job_id}/cancel", response_model=JobStatusBody, summary="취소(협조적: 쪽·단계 경계에서 중단)")
        def cancel(ai_job_id: str, body: CancelRequest):
            row = job_or_404(ai_job_id)
            if (body.serviceJobId, body.attemptNo) != (row["service_job_id"], row["attempt_no"]):
                raise ApiError(422, "VALIDATION_ERROR", "이 aiJobId의 serviceJobId·attemptNo와 다릅니다.",
                               details={"fields": ["serviceJobId", "attemptNo"]})
            return service.status_body(service.store.request_cancel(ai_job_id, body.reasonCode))

    return router


def build_health_router(service):
    router = APIRouter(tags=["health"])

    @router.get("/health/live")
    def live():
        return {"status": "UP"}

    @router.get("/health/ready")
    def ready():
        problems = []
        try:
            import pymupdf  # noqa: F401
            import lxml  # noqa: F401
        except ImportError as ex:
            problems.append(type(ex).__name__)
        if not os.access(service.store.root, os.W_OK):
            problems.append("DATA_DIR_NOT_WRITABLE")
        alive = all(t.is_alive() for t in service.threads) and bool(service.threads)
        if not alive:
            problems.append("WORKER_NOT_RUNNING")
        if problems:
            raise ApiError(503, "AI_SERVICE_UNAVAILABLE", "파싱 처리기가 준비되지 않았습니다.", retryable=True,
                           details={"problems": problems})
        return {"status": "UP", "formats": ["PDF", "HWPX"], "ocr": "NOT_AVAILABLE",
                "authMode": "BEARER" if os.environ.get(policy.AUTH_TOKEN_ENV) else "LOCAL_TEST_NO_AUTH"}

    return router


def create_app(data_dir=DEFAULT_DATA_DIR, start_worker=True, hook=None, service=None):
    service = service or ParseService(Path(data_dir), start_worker=start_worker, hook=hook)
    app = FastAPI(title="notice-ai document parsing API (local)", version=PARSE_API_VERSION,
                  description="parse-local-0.1. 로컬 구현이며 BE·팀 합의 전. OCR·의미 추출·LLM 호출 없음.")
    app.state.service = service
    install_error_handlers(app)
    app.include_router(build_router(service))
    app.include_router(build_health_router(service))
    return app
