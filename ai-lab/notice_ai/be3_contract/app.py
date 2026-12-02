"""Common-app task matching routes. No provider client or retry mechanism."""
from fastapi import APIRouter, Request as HttpRequest
from starlette.concurrency import run_in_threadpool

from ..evidence_api.errors import reject
from ..transmission_security import SecurityError
from .taskmatch import Request, prepare, finish


def _call(fn, *args):
    try:
        return fn(*args)
    except SecurityError:
        # Do not return private source text or provider response content.
        raise reject('TASK_MATCH_SECURITY_REJECTED', '보안 전송 계약을 확인해야 합니다.', 'TASK_MATCH') from None


def _guard(body):
    if body.schemaVersion not in {'task-match-1.1', 'task-match-1.2'}:
        raise reject('SECURE_CONTRACT_REQUIRED', '보안 요청 계약이 필요합니다.', 'TASK_MATCH')


def build_taskmatch_router():
    router = APIRouter(prefix='/internal/v1/task-matches', tags=['task-match-1.2'])

    @router.get('/spec')
    def spec():
        return dict(schemaVersion='task-match-1.2', promptVersion='task-match-prompt-1.2-secure2',
                    supportedHttpSchemas=['task-match-1.1', 'task-match-1.2'],
                    defaultBeConsumerSchema='task-match-1.2', legacyHttpGeneration='BLOCKED',
                    transmissionPolicyVersion='transmission-ko-1.0',
                    modelRequestNumbers='INTEGER_ONLY_NO_FLOAT_OR_EXPONENT',
                    modelCalls=0, callPolicy='BE_LEDGER_ONLY_NO_AI_SEND_OR_RETRY',
                    wireSerialization='UTF8_SORT_CODEPOINT_KEYS_NO_WHITESPACE_NO_BOM',
                    wireRequestSha256='SHA256_OF_EXACT_MODEL_REQUEST_BYTES',
                    modelRequestSha256='EXISTING_AI_CANONICAL_JSON_SHA256',
                    areaTaskEvidenceState=dict(
                        ADOPTED_013=dict(evidenceSource='ADOPTED_013', evidenceFallbackReason=None),
                        ADOPTION_HAS_NO_013=dict(evidenceSource='EXTRACTION_CITATION',
                                                evidenceFallbackReason='ADOPTION_HAS_NO_013')),
                    areaSignalOwner='BE2_AREA_TO_BE3_FIXED_INPUT_NOT_AI_INFERRED',
                    emptyTaskEvidence='HOLD_BEFORE_PREPARE', aggregateOwner='BE3', weightsUsed=False)

    @router.post('/prepare')
    async def preparation(body: Request):
        _guard(body)
        return await run_in_threadpool(_call, prepare, body)

    @router.post('')
    async def validation(request: HttpRequest, body: Request):
        _guard(body)
        return await run_in_threadpool(_call, finish, body, await request.json())

    return router
