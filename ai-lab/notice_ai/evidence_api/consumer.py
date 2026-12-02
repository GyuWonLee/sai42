"""Optional AI-side acceptance guard for the existing rerank contract; no BE API/storage.

The caller owns authentication, live membership checks and the current request generation.
Call only after obtaining those values again, immediately before consuming a response.
Cancellation discards a response; it does not promise to stop synchronous model computation.
"""
import copy
import math

from . import RERANK_SCHEMA_VERSION
from .fingerprint import input_sha256, seal
from .rerank_models import RerankRequest


class ResponseRejected(ValueError):
    """Only a stable code is exposed; never include input, profile or response text."""


def accept_result(request, response, *, current_company_id, current_input_sha256,
                  current_request_id, deadline, now, cancelled=False):
    if cancelled:
        raise ResponseRejected('CANCELLED')
    if now >= deadline:
        raise ResponseRejected('DEADLINE_EXCEEDED')
    req = RerankRequest.model_validate(request)
    digest = input_sha256(request)
    if (req.accessScope.companyId != current_company_id or digest != current_input_sha256
            or req.requestId != current_request_id):
        raise ResponseRejected('STALE_CONTEXT')
    try:
        out = copy.deepcopy(response)
        if (out['requestId'] != req.requestId or out['inputSha256'] != digest
                or out['accessScope'] != req.accessScope.model_dump()
                or out['purpose'] != req.purpose
                or out['rerankSchemaVersion'] != RERANK_SCHEMA_VERSION):
            raise ResponseRejected('RESPONSE_CONTEXT_MISMATCH')
        expected_semantics = {'BM25_ONLY': 'BM25_RAW_UNNORMALIZED',
                              'CROSS_ENCODER': 'RELEVANCE_RAW_LOGIT_UNCALIBRATED'}
        if (out['scorer']['name'] != req.options.scorer
                or out['scoreSemantics'] != expected_semantics[req.options.scorer]):
            raise ResponseRejected('SCORER_MISMATCH')
        if seal(copy.deepcopy(out))['resultContentSha256'] != out['resultContentSha256']:
            raise ResponseRejected('RESULT_HASH_MISMATCH')
        qids = [q.queryId for q in req.queries]
        rows = out['results']
        if len(rows) != len(qids) or {r['queryId'] for r in rows} != set(qids):
            raise ResponseRejected('QUERY_SET_MISMATCH')
        candidates = {c.candidateId for c in req.candidates}
        for row in rows:
            ranked, excluded = row['ranked'], row['notRanked']
            ids = [r['candidateId'] for r in ranked + excluded]
            if row['candidateCount'] != len(candidates) or row['status'] not in ('RANKED','NO_CANDIDATES','FAILED'):
                raise ResponseRejected('RESULT_SHAPE_INVALID')
            if row['status'] == 'RANKED':
                if not candidates or len(ids) != len(set(ids)) or set(ids) != candidates:
                    raise ResponseRejected('CANDIDATE_SET_MISMATCH')
                if [r['rank'] for r in ranked] != list(range(1,len(ranked)+1)):
                    raise ResponseRejected('RANK_INVALID')
                if any(isinstance(r['rawScore'], bool) or not math.isfinite(r['rawScore']) for r in ranked):
                    raise ResponseRejected('SCORE_INVALID')
            elif ids or row['scoredCount'] != 0:
                raise ResponseRejected('RESULT_SHAPE_INVALID')
            elif row['status'] == 'NO_CANDIDATES' and (candidates or row['reason'] != 'NO_CANDIDATES_IN_REQUEST'):
                raise ResponseRejected('RESULT_SHAPE_INVALID')
            elif row['status'] == 'FAILED' and row['reason'] != 'QUERY_TOO_LONG_FOR_MODEL':
                raise ResponseRejected('RESULT_SHAPE_INVALID')
        return out
    except ResponseRejected:
        raise
    except (KeyError, TypeError, ValueError, OverflowError):
        raise ResponseRejected('RESULT_SHAPE_INVALID') from None
