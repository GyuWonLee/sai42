"""Rerank service. BM25 runs for real; the cross-encoder path uses a stub so no model is loaded here.
The real model is measured separately under the shared lock (tools/measure_reranker.py)."""
import json
import tempfile
import time
import unittest
from pathlib import Path

from notice_ai.evidence_api.cross_encoder import LOADED, NOT_LOADED, UNAVAILABLE, ScoringTimeout
from notice_ai.evidence_api.errors import ApiError
from notice_ai.evidence_api.rerank import RerankEngine, rerank
from notice_ai.evidence_api.rerank_models import RerankRequest
from notice_ai.util import sha256_text

COMPANY = "company-synthetic-1"
TEXTS = {
    "c1": "용역명: 교육청 학습지원 챗봇 구축. 수행 내용: sLLM 질의응답, 문서 임베딩과 벡터 검색 RAG 파이프라인, 응답 가드레일",
    "c2": "용역명: 학생 이탈 위험 예측 모델 개발. 출결·성적으로 위험도를 산정하고 상담 개입 이력 관리",
    "c3": "대학 학사정보시스템 유지관리: 수강신청·성적 모듈 개선, DB 이중화",
}
QUERIES = {"q1": "sLLM 서빙, 임베딩·벡터 저장소, RAG 엔진, 가드레일 구축",
           "q2": "위기학생 조기경보(위험도 산정 및 개입 관리)"}


def cand(cid, text, company=COMPANY, doc=None, version=1):
    return {"candidateId": cid, "kind": "COMPANY_DOCUMENT_UNIT", "text": text, "textSha256": sha256_text(text),
            "source": {"documentId": doc, "contentVersion": version if doc else None}, "scope": {"companyId": company}}


def request(scorer="BM25_ONLY", cands=None, queries=None, **options):
    queries = queries or QUERIES
    cands = [cand(k, v) for k, v in TEXTS.items()] if cands is None else cands
    return {"requestId": "rr-test", "rerankSchemaMajor": 0, "purpose": "TASK_EVIDENCE",
            "accessScope": {"companyId": COMPANY, "dataBasis": "COMPANY_SHARED", "noticeVersionId": "nv-1"},
            "queries": [{"queryId": k, "text": v, "textSha256": sha256_text(v)} for k, v in queries.items()],
            "candidates": cands, "options": dict({"scorer": scorer}, **options)}


class StubEncoder:
    """Stands in for CrossEncoder: deterministic scores, token counts = characters + 3."""

    def __init__(self, state=NOT_LOADED, delay=0.0, reasons=()):
        self.state, self.delay, self.reasons, self.loaded = state, delay, list(reasons), False

    def check(self):
        return {"state": LOADED if self.loaded and self.state != UNAVAILABLE else self.state, "reasons": self.reasons}

    def load(self):
        self.loaded = True
        return 1.0

    def info(self):
        return {"modelId": "stub", "revision": "stub"}

    def query_tokens(self, q):
        return len(q) + 2

    def pair_tokens(self, q, t):
        return len(q) + len(t) + 3

    def score(self, q, texts, deadline):
        time.sleep(self.delay)
        if time.perf_counter() > deadline:
            raise ScoringTimeout()
        return [round(len(set(q) & set(t)) / 10, 6) for t in texts]


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.lock = Path(self.tmp.name) / "resource.lock"
        self.engine = RerankEngine(Path(self.tmp.name) / "no-model", lock_path=self.lock)

    def tearDown(self):
        self.tmp.cleanup()

    def run_req(self, raw):
        return rerank(RerankRequest.model_validate(raw), raw, self.engine)

    def refused(self, raw, status, code):
        with self.assertRaises(ApiError) as ctx:
            self.run_req(raw)
        self.assertEqual((ctx.exception.status, ctx.exception.code), (status, code))
        return ctx.exception


class Bm25(Base):
    def test_ranks_ids_and_scores_without_text(self):
        out = self.run_req(request(topK=2))
        self.assertEqual(out["scorer"]["name"], "BM25_ONLY")
        self.assertEqual(out["scoreSemantics"], "BM25_RAW_UNNORMALIZED")
        q1 = out["results"][0]
        self.assertEqual(q1["ranked"][0]["candidateId"], "c1")
        self.assertEqual([r["rank"] for r in q1["ranked"]], [1, 2])
        self.assertEqual(q1["notRanked"], [{"candidateId": "c3", "reason": "BELOW_TOP_K"}])
        self.assertEqual(out["results"][1]["ranked"][0]["candidateId"], "c2")
        dump = json.dumps(out, ensure_ascii=False)
        for text in list(TEXTS.values()) + list(QUERIES.values()):
            self.assertNotIn(text, dump)

    def test_deterministic_and_return_all(self):
        a, b = self.run_req(request()), self.run_req(dict(request(), requestId="rr-other"))
        self.assertEqual(a["resultContentSha256"], b["resultContentSha256"])
        self.assertEqual(a["inputSha256"], b["inputSha256"])
        out = self.run_req(request(topK=1, returnAllScores=True))
        self.assertEqual(len(out["results"][0]["ranked"]), 3)

    def test_no_candidates_is_not_no_evidence(self):
        out = self.run_req(request(cands=[]))
        for r in out["results"]:
            self.assertEqual((r["status"], r["reason"], r["ranked"]), ("NO_CANDIDATES", "NO_CANDIDATES_IN_REQUEST", []))
        self.assertNotIn("NO_EVIDENCE", json.dumps(out))
        self.assertFalse(out["interpretation"]["lowScoreMeansNoEvidence"])

    def test_many_candidates_are_all_scored_by_bm25(self):
        cands = [cand(f"x{i:03d}", f"합성 후보 {i} 데이터 검색") for i in range(150)]
        out = self.run_req(request(cands=cands, queries={"q": "데이터 검색"}))
        self.assertEqual((out["results"][0]["scoredCount"], out["results"][0]["firstStage"]["method"]), (150, "NONE"))


class RequestChecks(Base):
    def test_scope_mix_refused_whole(self):
        cands = [cand("c1", TEXTS["c1"]), cand("c2", TEXTS["c2"], company="other-company")]
        err = self.refused(request(cands=cands), 422, "CANDIDATE_SCOPE_MISMATCH")
        self.assertEqual((err.details["mismatchCount"], err.details["ids"]), (1, ["c2"]))

    def test_duplicate_ids(self):
        self.refused(request(cands=[cand("c1", TEXTS["c1"]), cand("c1", TEXTS["c2"])]), 422, "DUPLICATE_ID")
        raw = request()
        raw["queries"].append(dict(raw["queries"][0]))
        self.refused(raw, 422, "DUPLICATE_ID")

    def test_text_hash(self):
        raw = request()
        raw["candidates"][0]["text"] += "!"
        err = self.refused(raw, 422, "TEXT_HASH_MISMATCH")
        self.assertNotIn(TEXTS["c1"], json.dumps(err.details, ensure_ascii=False))

    def test_version_mix(self):
        cands = [cand("c1", TEXTS["c1"], doc="d1", version=1), cand("c2", TEXTS["c2"], doc="d1", version=2)]
        self.refused(request(cands=cands), 422, "CANDIDATE_VERSION_CONFLICT")

    def test_caps_are_not_raised_by_options_and_nothing_is_cut(self):
        cands = [cand(f"x{i}", f"후보 {i}") for i in range(201)]
        self.refused(request(cands=cands, maxCandidates=500), 422, "TOO_MANY_CANDIDATES")
        self.refused(request(cands=cands[:5], maxCandidates=4), 422, "TOO_MANY_CANDIDATES")
        many_q = {f"q{i}": f"질의 {i}" for i in range(21)}
        self.refused(request(queries=many_q), 422, "TOO_MANY_QUERIES")

    def test_schema_major(self):
        raw = request()
        raw["rerankSchemaMajor"] = 1
        self.refused(raw, 422, "RERANK_SCHEMA_UNSUPPORTED")


class ModelPath(Base):
    def use(self, enc):
        self.engine.encoder = enc
        return enc

    def test_model_not_ready_is_503_not_bm25(self):
        err = self.refused(request("CROSS_ENCODER"), 503, "AI_MODEL_NOT_READY")
        self.assertIn("MODEL_DIR_NOT_FOUND", err.details["reasons"])
        self.assertEqual(self.engine.readiness()["CROSS_ENCODER"]["state"], UNAVAILABLE)
        self.assertEqual(self.run_req(request("BM25_ONLY"))["scorer"]["name"], "BM25_ONLY")

    def test_scores_with_truncation_flags_and_lock_released(self):
        self.use(StubEncoder())
        long_text = "가" * 600
        cands = [cand("c1", TEXTS["c1"]), cand("long", long_text)]
        out = self.run_req(request("CROSS_ENCODER", cands=cands, queries={"q": "짧은 질의"}))
        ranked = {r["candidateId"]: r for r in out["results"][0]["ranked"]}
        self.assertEqual((ranked["long"]["truncated"], ranked["long"]["scoredTokens"]), (True, 512))
        self.assertEqual(ranked["long"]["pairTokens"], 3 + len("짧은 질의") + 600)
        self.assertFalse(ranked["c1"]["truncated"])
        self.assertEqual(out["scoreSemantics"], "RELEVANCE_RAW_LOGIT_UNCALIBRATED")
        self.assertFalse(self.lock.exists())

    def test_first_stage_narrowing_reports_excluded_ids(self):
        self.use(StubEncoder())
        cands = [cand(f"x{i:02d}", f"데이터 검색 후보 {i}" + (" 데이터 검색" * (i % 3))) for i in range(25)]
        out = self.run_req(request("CROSS_ENCODER", cands=cands, queries={"q": "데이터 검색"}, topK=3))
        r = out["results"][0]
        self.assertEqual((r["candidateCount"], r["scoredCount"], r["firstStage"]["kept"]), (25, 20, 20))
        excluded = [n for n in r["notRanked"] if n["reason"] == "FILTERED_BY_FIRST_STAGE"]
        self.assertEqual(len(excluded), 5)
        self.assertEqual(len([n for n in r["notRanked"] if n["reason"] == "BELOW_TOP_K"]), 17)
        self.assertEqual(sorted([n["firstStageRank"] for n in excluded]), [21, 22, 23, 24, 25])
        self.refused(request("CROSS_ENCODER", cands=cands, queries={"q": "x"}, firstStage="NONE"), 422,
                     "FIRST_STAGE_REQUIRED")

    def test_pair_cap(self):
        self.use(StubEncoder())
        cands = [cand(f"x{i}", f"후보 {i}") for i in range(20)]
        queries = {f"q{i}": f"질의 {i}" for i in range(6)}  # 6 x 20 = 120 > 100
        self.refused(request("CROSS_ENCODER", cands=cands, queries=queries), 422, "TOO_MANY_PAIRS")
        self.assertEqual(len(self.run_req(request("BM25_ONLY", cands=cands, queries=queries))["results"]), 6)

    def test_long_query_fails_that_query_only(self):
        self.use(StubEncoder())
        out = self.run_req(request("CROSS_ENCODER", queries={"long": "가" * 300, "ok": "검색"}))
        status = {r["queryId"]: (r["status"], r["reason"]) for r in out["results"]}
        self.assertEqual(status, {"long": ("FAILED", "QUERY_TOO_LONG_FOR_MODEL"), "ok": ("RANKED", None)})

    def test_timeout_gives_no_partial_result(self):
        self.use(StubEncoder(delay=0.3))
        self.refused(request("CROSS_ENCODER", timeoutMs=100), 504, "AI_RERANK_TIMEOUT")
        self.assertFalse(self.lock.exists())

    def test_busy_lock_is_left_alone(self):
        self.use(StubEncoder())
        self.lock.write_text(json.dumps({"task": "102-parser", "pid": 1, "startedAt": "x"}), encoding="utf-8")
        err = self.refused(request("CROSS_ENCODER"), 503, "AI_RESOURCE_BUSY")
        self.assertEqual(err.details["holderTask"], "102-parser")
        self.assertTrue(self.lock.exists())

    def test_zero_candidates_needs_no_model_run(self):
        enc = self.use(StubEncoder())
        out = self.run_req(request("CROSS_ENCODER", cands=[]))
        self.assertEqual({r["status"] for r in out["results"]}, {"NO_CANDIDATES"})
        self.assertFalse(enc.loaded)


if __name__ == "__main__":
    unittest.main()
