"""In-request relevance reordering. The score orders candidates for one query under one scorer; it is not an
eligibility decision, a probability, an evaluation score or a task-fit rate, and it is never averaged across
queries. A query with no candidates or only low scores gets no NO_EVIDENCE verdict here.

Caps below are local safety values, not measured service limits (096: 5 pairs took 1.47 s median on a
laptop CPU in run 20261013-173114; nothing was measured on a server).
"""
import time
import math
from collections import Counter

from ..util import sha256_text
from . import RERANK_SCHEMA_MAJOR, RERANK_SCHEMA_VERSION
from .bm25 import BM25_VERSION, normalize, scores as bm25_scores
from .cross_encoder import LOADED, MAX_LENGTH, NOT_LOADED, CrossEncoder, ScoringTimeout
from .errors import ApiError, ids, reject
from .fingerprint import input_sha256, seal
from .resource_lock import DEFAULT_LOCK, ResourceBusy, ResourceLock

POLICY = {
    "maxQueries": 20,
    "maxCandidates": 200,        # 096: over 200 is a signal to review indexing, not something to cut silently
    "directRerankMax": 20,       # 096: up to 20 candidates per query go straight to the model
    "maxModelPairs": 100,        # queries x model-scored candidates per request
    "maxQueryTokens": 256,       # a longer query is not cut; that query fails with QUERY_TOO_LONG_FOR_MODEL
    "timeoutMs": 30000,          # model scoring only; model loading is reported separately
    "measured": False,
    "note": "로컬 안전 상한이며 서버에서 측정한 값이 아니다. 서버 CPU 측정 후 BE와 다시 정한다.",
}
INTERPRETATION = {
    "scoreIsEligibility": False, "scoreIsProbability": False, "crossQueryComparable": False,
    "lowScoreMeansNoEvidence": False,
    "note": "rawScore는 같은 질의·같은 scorer·같은 입력 구성 안에서 순서를 정하는 값이다. 자격 충족·심사점수·확률·과업 적합률이 아니다.",
}


class RerankEngine:
    def __init__(self, model_dir=None, lock_path=DEFAULT_LOCK, threads=8, require_model=False):
        self.encoder = CrossEncoder(model_dir, threads) if model_dir else CrossEncoder(threads=threads)
        self.lock_path, self.require_model = lock_path, require_model

    def readiness(self):
        model = self.encoder.check()
        return {"BM25_ONLY": {"state": "READY", "reasons": []}, "CROSS_ENCODER": model}

    def preload(self):
        """Load under the shared lock (startup option). Returns load ms; raises ResourceBusy."""
        with ResourceLock(self.lock_path, purpose="CPU_RERANKER_LOAD"):
            return self.encoder.load()

    def rank_texts(self, query, texts, scorer):
        """Score a bounded, already authorized retrieval shortlist using the same CPU engine/lock.

        Returns scores in input order and their version; no HTTP purpose or source identities are invented.
        """
        if not texts:
            return [], None
        if len(texts) > POLICY['directRerankMax']:
            raise reject('TOO_MANY_CANDIDATES', '직접 리랭킹 후보 상한을 넘습니다.', 'RERANK')
        if scorer == 'BM25_ONLY':
            return bm25_scores(query, texts), BM25_VERSION
        if scorer != 'CROSS_ENCODER':
            raise reject('RERANK_SCORER_UNSUPPORTED', '지원하지 않는 리랭킹 방식입니다.', 'RERANK')
        if self.encoder.check()['state'] not in (LOADED, NOT_LOADED):
            raise ApiError(503, 'AI_MODEL_NOT_READY', '리랭커 모델이 준비되지 않았습니다.', 'RERANK', True)
        try:
            with ResourceLock(self.lock_path):
                self.encoder.load()
                if self.encoder.query_tokens(query) > POLICY['maxQueryTokens']:
                    raise reject('QUERY_TOO_LONG_FOR_MODEL', '리랭커 질의 토큰 상한을 넘습니다.', 'RERANK')
                deadline = time.perf_counter() + POLICY['timeoutMs'] / 1000
                values = self.encoder.score(query, texts, deadline)
                if time.perf_counter() > deadline:
                    raise ScoringTimeout()
        except ResourceBusy:
            raise ApiError(503, 'AI_RESOURCE_BUSY', '공유 CPU 모델 자원이 사용 중입니다.', 'RERANK', True)
        except ScoringTimeout:
            raise ApiError(504, 'AI_RERANK_TIMEOUT', '리랭킹 시간이 상한을 넘었습니다.', 'RERANK', True)
        except ApiError:
            raise
        except Exception:
            raise ApiError(503, 'AI_MODEL_NOT_READY', '리랭커 모델 실행을 준비하지 못했습니다.', 'RERANK', True)
        if len(values) != len(texts) or any(isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v) for v in values):
            raise ApiError(502, 'AI_RERANK_INVALID_RESPONSE', '리랭커 점수 응답이 올바르지 않습니다.', 'RERANK')
        return values, 'bge-reranker-v2-m3@' + (self.encoder.info()['revision'] or '?')


def _check(req, engine):
    if req.rerankSchemaMajor != RERANK_SCHEMA_MAJOR:
        raise reject("RERANK_SCHEMA_UNSUPPORTED", "지원하지 않는 리랭킹 요청 주 버전입니다.", "VALIDATION",
                     requested=req.rerankSchemaMajor, supported=[RERANK_SCHEMA_MAJOR])
    for name, rows, key in (("queries", req.queries, "queryId"), ("candidates", req.candidates, "candidateId")):
        dup = [k for k, n in Counter(getattr(r, key) for r in rows).items() if n > 1]
        if dup:
            raise reject("DUPLICATE_ID", f"{name}에 같은 ID가 두 번 있습니다.", "VALIDATION", field=key, **ids(dup))
        bad = [getattr(r, key) for r in rows if sha256_text(r.text) != r.textSha256]
        if bad:
            raise reject("TEXT_HASH_MISMATCH", "본문과 textSha256이 다릅니다.", "VALIDATION", field=key, **ids(bad))
    foreign = [c.candidateId for c in req.candidates if c.scope.companyId != req.accessScope.companyId]
    if foreign:
        raise reject("CANDIDATE_SCOPE_MISMATCH", "요청 범위와 다른 기업의 후보가 있습니다. 일부만 처리하지 않습니다.", "VALIDATION",
                     mismatchCount=len(foreign), **ids(foreign))
    versions = {}
    for c in req.candidates:
        if c.source.documentId is None:
            continue
        v = (c.source.contentVersion, c.source.parseResultId)
        if versions.setdefault(c.source.documentId, v) != v:
            raise reject("CANDIDATE_VERSION_CONFLICT", "같은 문서의 다른 내용 버전·파싱 결과가 섞여 있습니다.", "VALIDATION",
                         documentId=c.source.documentId)
    o = req.options
    cap = min(POLICY["maxCandidates"], o.maxCandidates or POLICY["maxCandidates"])
    if len(req.candidates) > cap:
        raise reject("TOO_MANY_CANDIDATES", "후보 수가 상한을 넘습니다. 일부만 골라 처리하지 않습니다.", "VALIDATION",
                     candidateCount=len(req.candidates), maxCandidates=cap)
    if len(req.queries) > POLICY["maxQueries"]:
        raise reject("TOO_MANY_QUERIES", "질의 수가 상한을 넘습니다.", "VALIDATION", queryCount=len(req.queries),
                     maxQueries=POLICY["maxQueries"])
    direct = min(POLICY["directRerankMax"], o.directRerankMax or POLICY["directRerankMax"])
    if o.scorer == "CROSS_ENCODER":
        if o.firstStage == "NONE" and len(req.candidates) > direct:
            raise reject("FIRST_STAGE_REQUIRED", "firstStage=NONE인데 후보가 직접 리랭킹 상한을 넘습니다.", "VALIDATION",
                         candidateCount=len(req.candidates), directRerankMax=direct)
        pairs = len(req.queries) * min(len(req.candidates), direct)
        if pairs > POLICY["maxModelPairs"]:
            raise reject("TOO_MANY_PAIRS", "질의×후보 쌍 수가 상한을 넘습니다.", "VALIDATION", pairs=pairs,
                         maxModelPairs=POLICY["maxModelPairs"])
        state = engine.encoder.check()
        if state["state"] not in (LOADED, NOT_LOADED):
            raise ApiError(503, "AI_MODEL_NOT_READY", "리랭커 모델이 준비되지 않았습니다. BM25로 대체하지 않습니다.", "RERANK",
                           True, {"scorer": "CROSS_ENCODER", "reasons": state["reasons"]})
    return direct


def _order(ids_scores):
    return sorted(ids_scores, key=lambda x: (-x[1], x[0]))


def _result(qid, cands, scored, top_k, all_scores, first_stage, extra=None):
    order = _order(scored)
    shown = order if all_scores else order[:top_k]
    ranked = [dict({"candidateId": cid, "rank": r, "rawScore": s}, **((extra or {}).get(cid, {})))
              for r, (cid, s) in enumerate(shown, 1)]
    not_ranked = [{"candidateId": cid, "reason": "BELOW_TOP_K"} for cid, _ in order[len(shown):]]
    not_ranked += first_stage.pop("_excluded", [])
    return {"queryId": qid, "status": "RANKED", "reason": None, "candidateCount": len(cands),
            "scoredCount": len(scored), "firstStage": first_stage, "ranked": ranked, "notRanked": not_ranked}


def _empty(qid, status, reason, n):
    return {"queryId": qid, "status": status, "reason": reason, "candidateCount": n, "scoredCount": 0,
            "firstStage": None, "ranked": [], "notRanked": []}


def rerank(req, raw, engine):
    started = time.perf_counter()
    direct = _check(req, engine)
    o, cands = req.options, req.candidates
    texts = {c.candidateId: c.text for c in cands}
    results, load_ms, scoring_ms = [], None, None

    if o.scorer == "BM25_ONLY":
        scorer = {"name": "BM25_ONLY", "version": BM25_VERSION, "model": None}
        semantics = "BM25_RAW_UNNORMALIZED"
        for q in req.queries:
            if not cands:
                results.append(_empty(q.queryId, "NO_CANDIDATES", "NO_CANDIDATES_IN_REQUEST", 0))
                continue
            s = bm25_scores(q.text, [c.text for c in cands])
            results.append(_result(q.queryId, cands, list(zip(texts, s)), o.topK, o.returnAllScores,
                                   {"method": "NONE", "kept": len(cands)}))
    else:
        semantics = "RELEVANCE_RAW_LOGIT_UNCALIBRATED"
        if not cands:
            results = [_empty(q.queryId, "NO_CANDIDATES", "NO_CANDIDATES_IN_REQUEST", 0) for q in req.queries]
        else:
            try:
                with ResourceLock(engine.lock_path):
                    load_ms = engine.encoder.load()
                    t0 = time.perf_counter()
                    deadline = t0 + min(POLICY["timeoutMs"], o.timeoutMs or POLICY["timeoutMs"]) / 1000
                    for q in req.queries:
                        results.append(_model_query(q, cands, texts, direct, engine.encoder, deadline, o))
                    scoring_ms = round((time.perf_counter() - t0) * 1000, 1)
            except ResourceBusy as ex:
                holder = ex.holder or {}
                raise ApiError(503, "AI_RESOURCE_BUSY", "공유 CPU 모델 자원을 다른 작업이 쓰고 있습니다.", "RERANK", True,
                               {"holderTask": holder.get("task"), "holderStartedAt": holder.get("startedAt")})
            except ScoringTimeout:
                raise ApiError(504, "AI_RERANK_TIMEOUT", "리랭킹 시간이 상한을 넘었습니다. 부분 결과를 반환하지 않습니다.", "RERANK",
                               True, {"timeoutMs": min(POLICY["timeoutMs"], o.timeoutMs or POLICY["timeoutMs"])})
        scorer = {"name": "CROSS_ENCODER", "version": "bge-reranker-v2-m3@" + (engine.encoder.info()["revision"] or "?"),
                  "model": engine.encoder.info()}

    body = {
        "rerankSchemaVersion": RERANK_SCHEMA_VERSION, "requestId": req.requestId, "inputSha256": input_sha256(raw),
        "purpose": req.purpose, "accessScope": req.accessScope.model_dump(),
        "scorer": scorer, "scoreSemantics": semantics,
        "inputComposition": {"pair": ["query.text", "candidate.text"], "normalization": "NFC, whitespace collapsed",
                             "candidateTextReturned": False},
        "policy": dict(POLICY, directRerankMax=direct),
        "results": results,
        "interpretation": INTERPRETATION,
        "timing": {},
    }
    seal(body)
    body["timing"] = {"totalMs": round((time.perf_counter() - started) * 1000, 1), "modelLoadMs": load_ms,
                      "scoringMs": scoring_ms}
    return body


def _model_query(q, cands, texts, direct, enc, deadline, o):
    if enc.query_tokens(q.text) > POLICY["maxQueryTokens"]:
        return _empty(q.queryId, "FAILED", "QUERY_TOO_LONG_FOR_MODEL", len(cands))
    first = {"method": "NONE", "kept": len(cands)}
    kept = [c.candidateId for c in cands]
    if len(cands) > direct:
        order = _order(zip(kept, bm25_scores(q.text, [c.text for c in cands])))
        kept = [cid for cid, _ in order[:direct]]
        first = {"method": BM25_VERSION, "kept": direct, "keptCandidateIds": kept,
                 "_excluded": [{"candidateId": cid, "reason": "FILTERED_BY_FIRST_STAGE", "firstStageRank": r,
                                "firstStageScore": s} for r, (cid, s) in enumerate(order[direct:], direct + 1)]}
    extra = {}
    for cid in kept:
        n = enc.pair_tokens(q.text, texts[cid])
        extra[cid] = {"pairTokens": n, "scoredTokens": min(n, MAX_LENGTH), "truncated": n > MAX_LENGTH}
    s = enc.score(q.text, [texts[cid] for cid in kept], deadline)
    return _result(q.queryId, cands, list(zip(kept, s)), o.topK, o.returnAllScores, first, extra)
