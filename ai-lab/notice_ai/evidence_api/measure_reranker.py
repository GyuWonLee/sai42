"""Real CPU run of the local bge-reranker-v2-m3 through the rerank service, on small public/synthetic inputs.

python -m notice_ai.evidence_api.measure_reranker --out <dir>   writes <dir>/runs/<runId>/
Queries: public notice J blocks (task lines) + one synthetic query. Candidates: synthetic company texts only.
Each rerank() call takes and releases the shared lock itself; a busy lock is recorded, never removed.
Measures: model load, scoring time, process RSS/peak, token counts and truncation, repeat determinism.
Scores are uncalibrated logits for ordering; they are not a quality measurement (no labelled data).
"""
import argparse
import hashlib
import json
import os
import platform
import time
import uuid
from datetime import datetime
from pathlib import Path

import psutil

from ..ingest import load_extracted
from ..util import sha256_text
from .cross_encoder import DEFAULT_MODEL_DIR
from .errors import ApiError
from .j_replay import J_INPUT, J_MANIFEST
from .rerank import RerankEngine, rerank
from .rerank_models import RerankRequest

COMPANY = "company-synthetic-measure"
J_QUERY_BLOCKS = ["J2-p1-b12", "J2-p1-b14"]  # same public lines as 096 R01
SYNTHETIC_QUERY = "공공 데이터 수집 및 의미 기반 검색 기능 구축"
CANDIDATES = {
    "syn-c1": "용역명: OO도 교육청 학습지원 챗봇 구축(합성). 수행 내용: sLLM 기반 질의응답 서비스, 문서 임베딩과 벡터 검색 RAG 파이프라인, 프롬프트 필터와 응답 가드레일 적용",
    "syn-c2": "용역명: OO대학교 학생 이탈 위험 예측 모델 개발(합성). 출결·성적·상담 기록으로 학생별 위험도를 산정하고 상담 개입 이력을 관리하는 대시보드 개발",
    "syn-c3": "대학 학사정보시스템 유지관리(합성, 2024): 수강신청·성적 모듈 개선, DB 이중화",
    "syn-c4": "공공기관 문서 수집 크롤러와 형태소 분석 기반 키워드 검색 시스템 구축(합성)",
    "syn-c5": "사내 그룹웨어 전자결재 모듈 고도화 및 모바일 앱 개발(합성)",
}
LONG = "syn-long"


def _rss():
    m = psutil.Process().memory_info()
    return {"rssMB": round(m.rss / 2**20, 1), "peakMB": round(getattr(m, "peak_wset", 0) / 2**20, 1) or None}


def _request(rid, queries, cands, **opts):
    return {"requestId": rid, "rerankSchemaMajor": 0, "purpose": "TASK_EVIDENCE",
            "accessScope": {"companyId": COMPANY, "dataBasis": "COMPANY_SHARED", "noticeVersionId": None},
            "queries": [{"queryId": k, "text": v, "textSha256": sha256_text(v)} for k, v in queries.items()],
            "candidates": [{"candidateId": k, "kind": "COMPANY_DOCUMENT_UNIT", "text": v, "textSha256": sha256_text(v),
                            "scope": {"companyId": COMPANY}} for k, v in cands.items()],
            "options": dict({"scorer": "CROSS_ENCODER", "returnAllScores": True}, **opts)}


def _call(engine, raw):
    started = time.perf_counter()
    try:
        out = rerank(RerankRequest.model_validate(raw), raw, engine)
        return {"ok": True, "wallMs": round((time.perf_counter() - started) * 1000, 1), "response": out}
    except ApiError as ex:
        return {"ok": False, "error": ex.body(), "status": ex.status}


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--out", required=True)
    p.add_argument("--threads", type=int, default=8)
    p.add_argument("--verify-weights", action="store_true", help="sha256 of model.safetensors vs HF etag (reads 2.2 GB)")
    a = p.parse_args()
    run_id = f"{datetime.now().strftime('%Y%m%d-%H%M%S')}-reranker-cpu-{uuid.uuid4().hex[:6]}"
    out_dir = Path(a.out) / "runs" / run_id
    out_dir.mkdir(parents=True, exist_ok=False)

    blocks = {b["blockId"]: b["text"] for b in load_extracted(J_INPUT, J_MANIFEST)["blocks"]}
    queries = {f"J-{bid}": blocks[bid] for bid in J_QUERY_BLOCKS}
    queries["syn-q"] = SYNTHETIC_QUERY
    cands = dict(CANDIDATES)
    cands[LONG] = ("합성 장문 후보: " + "데이터 수집, 정제, 적재, 색인, 검색 API 개발과 운영 지원. " * 40).strip()

    rec = {"runId": run_id, "createdAt": datetime.now().astimezone().isoformat(), "machine": {
        "platform": platform.platform(), "processor": platform.processor(), "logicalCpus": os.cpu_count(),
        "totalRamGB": round(psutil.virtual_memory().total / 2**30, 1)},
        "threads": a.threads, "inputs": {"queries": {k: {"source": "PUBLIC_NOTICE_J" if k.startswith("J-") else "SYNTHETIC",
                                                        "chars": len(v), "textSha256": sha256_text(v)} for k, v in queries.items()},
                                         "candidates": {k: {"source": "SYNTHETIC", "chars": len(v)} for k, v in cands.items()}},
        "memoryBeforeLoad": _rss()}
    if a.verify_weights:
        h = hashlib.sha256()
        with open(DEFAULT_MODEL_DIR / "model.safetensors", "rb") as f:
            for chunk in iter(lambda: f.read(1 << 24), b""):
                h.update(chunk)
        rec["weightsSha256"] = h.hexdigest()

    engine = RerankEngine(threads=a.threads)
    rec["readinessBefore"] = engine.readiness()
    calls = []
    base = _request("measure-1", queries, cands)
    for i in range(3):  # 1st includes model load; 2nd/3rd warm, same input for determinism
        res = _call(engine, dict(base, requestId=f"measure-{i + 1}"))
        res["memoryAfter"] = _rss()
        calls.append(res)
        if not res["ok"]:
            break
    if calls and calls[-1]["ok"]:
        twenty = {f"syn-x{i:02d}": f"{CANDIDATES['syn-c4']} 변형 {i}" for i in range(20)}
        res = _call(engine, _request("measure-20", {"syn-q": SYNTHETIC_QUERY}, twenty))
        res["memoryAfter"] = _rss()
        res["case"] = "1 query x 20 candidates (directRerankMax)"
        calls.append(res)
    rec["calls"] = [{k: v for k, v in c.items() if k != "response"} | (
        {"timing": c["response"]["timing"], "resultContentSha256": c["response"]["resultContentSha256"]} if c["ok"] else {})
        for c in calls]
    ok = [c for c in calls if c["ok"]]
    if ok:
        first = ok[0]["response"]
        rec["model"] = first["scorer"]["model"]
        rec["tokens"] = {r["queryId"]: {x["candidateId"]: [x["pairTokens"], x["truncated"]] for x in r["ranked"]}
                         for r in first["results"]}
        rec["deterministicAcrossRepeats"] = len({c["response"]["resultContentSha256"] for c in ok[:3]}) == 1
        rec["rankings"] = {r["queryId"]: [(x["candidateId"], x["rawScore"]) for x in r["ranked"]] for r in first["results"]}
        (out_dir / "response-1.json").write_text(json.dumps(first, ensure_ascii=False, indent=2), encoding="utf-8")
    rec["note"] = ("CPU 실측 1회분. 점수는 보정되지 않은 logit 순서값이며 사람 라벨이 없어 품질·정확도 측정이 아니다. "
                   "노트북 측정이며 서버 지연·메모리를 보장하지 않는다.")
    (out_dir / "measurement.json").write_text(json.dumps(rec, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({"runDir": str(out_dir), "ok": len(ok), "calls": len(calls)}))


if __name__ == "__main__":
    main()
