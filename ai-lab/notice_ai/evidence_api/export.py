"""Writes task-101 artifacts: OpenAPI, prompt specs, examples, and a new J replay run with comparisons.

python -m notice_ai.evidence_api.export --out <output dir>
Reads ai-lab/runs (stored J responses and past runs) only; writes only under <out>. No model, no network.
Example responses are real outputs of this code on synthetic or public inputs; the rerank example uses BM25.
"""
import argparse
import json
import tempfile
import uuid
from datetime import datetime
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

from .. import adapter
from ..util import read_json, sha256_text
from . import company_draft, j_replay
from .app import create_app
from .postprocess import postprocess
from .postprocess_models import PostprocessRequest
from .prepare import prompt_spec
from .tests import fixtures as F

AI_LAB = Path(__file__).resolve().parents[2]
HISTORICAL = {"v3": ["20261030-111546-replay-54a350", "20261029-163759-live-afd3dc"],
              "v2": ["20261029-141945-live-608c59"]}


def _w(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def _pp(raw):
    with patch.object(adapter, "call") as call:
        out = postprocess(PostprocessRequest.model_validate(raw), raw)
        assert not call.called
    out["timing"] = {"totalMs": "(per call; excluded from resultContentSha256)"}
    return out


def _client():
    tmp = tempfile.TemporaryDirectory()
    return tmp, TestClient(create_app(model_dir=Path(tmp.name) / "no-model", lock_path=Path(tmp.name) / "lock"))


def examples(out):
    ex = out / "examples"
    tmp, c = _client()
    try:
        r0 = _pp(F.request())
        _w(ex / "PP01_합성_1단계요청준비.request.json", F.request())
        _w(ex / "PP01_합성_1단계요청준비.response.json", r0)
        s1 = F.responded(F.STAGE1, r0["nextModelRequest"]["requestSha256"], rid="resp_synthetic_s1")
        r1 = _pp(F.request(stage1=s1))
        _w(ex / "PP02_합성_1단계응답_2단계요청준비.request.json", F.request(stage1=s1))
        _w(ex / "PP02_합성_1단계응답_2단계요청준비.response.json", r1)
        s2 = F.responded(F.STAGE2, r1["nextModelRequest"]["requestSha256"], rid="resp_synthetic_s2")
        final = F.request(stage1=s1, stage2=s2)
        _w(ex / "PP03_합성_최종후처리.request.json", final)
        final_res = _pp(final)
        _w(ex / "PP03_합성_최종후처리.response.json", final_res)
        ro = j_replay.referenced_only(final, final_res)
        _w(ex / "PP04_합성_참조블록만.request.json", ro)
        _w(ex / "PP04_합성_참조블록만.response.json", _pp(ro))
        bad = F.clone(ro)
        bad["blocks"] = [b for b in bad["blocks"] if b["blockId"] != "SYNA-p2-b4"]
        errors = {"PP05_참조블록누락": (c.post("/internal/v1/structuring/postprocess", json=bad), bad)}
        bad = F.clone(final)
        bad["blocks"][3]["contentVersion"] = 2
        errors["PP06_다른내용버전혼입"] = (c.post("/internal/v1/structuring/postprocess", json=bad), None)
        bad = F.clone(final)
        bad["stages"]["stage1"]["requestSha256"] = "0" * 64
        errors["PP07_요청본문불일치"] = (c.post("/internal/v1/structuring/postprocess", json=bad), None)
        bad = F.clone(final)
        bad["extraction"]["profile"] = "legacy-080"
        errors["PP08_미지원프로필"] = (c.post("/internal/v1/structuring/postprocess", json=bad), None)

        from .tests.test_rerank import cand, request as rr
        req = rr(topK=2)
        req["requestId"] = "rr-example-1"
        _w(ex / "RR01_BM25기준선.request.json", req)
        _w(ex / "RR01_BM25기준선.response.json", c.post("/internal/v1/rerank", json=req).json())
        req = rr(cands=[])
        errors_rr = {"RR02_후보없음": c.post("/internal/v1/rerank", json=req)}
        req = rr(cands=[cand("c1", "합성 후보 하나"), cand("c2", "다른 기업 후보", company="other-company")])
        errors_rr["RR03_기업범위혼입"] = c.post("/internal/v1/rerank", json=req)
        errors_rr["RR04_모델미준비"] = c.post("/internal/v1/rerank", json=rr("CROSS_ENCODER"))
        errors_rr["RR05_후보상한초과"] = c.post("/internal/v1/rerank", json=rr(cands=[cand(f"x{i}", f"후보 {i}")
                                                                               for i in range(201)]))
        for name, (resp, _) in errors.items():
            _w(ex / f"{name}.response.json", {"httpStatus": resp.status_code, "body": resp.json()})
        for name, resp in errors_rr.items():
            _w(ex / f"{name}.response.json", {"httpStatus": resp.status_code, "body": resp.json()})
        _w(ex / "HEALTH_ready_모델없음.response.json", c.get("/health/ready").json())
        (out / "openapi.json").write_text(json.dumps(c.get("/openapi.json").json(), ensure_ascii=False, indent=2) + "\n",
                                          encoding="utf-8")
    finally:
        tmp.cleanup()

    doc = F.parsed_documents()[0]
    keys = [b["spanKey"] for b in doc["blocks"]]
    _w(ex / "CD01_기업후보_근거경계_초안.json", {
        "_example": "공고 합성 문서를 블록 저장소 대용으로 쓴 형식 예시다. 기업 문서 추출 구현·결과가 아니다.",
        "draftVersion": company_draft.COMPANY_DRAFT_VERSION, "extractionStatus": company_draft.EXTRACTION_STATUS,
        "inputCandidates": [
            {"candidateId": "cand-1", "type": "OTHER", "value": {"projectName": "합성 데이터 플랫폼 구축"},
             "spanKeys": [keys[1]]},
            {"candidateId": "cand-2", "type": "OTHER", "value": {"amountText": "9개월"}, "spanKeys": [keys[2]]},
            {"candidateId": "cand-3", "type": "OTHER", "value": {"projectName": "x"}, "spanKeys": ["NOPE@000000000000"]}],
        "checked": company_draft.check_candidates([
            {"candidateId": "cand-1", "type": "OTHER", "value": {"projectName": "합성 데이터 플랫폼 구축"},
             "spanKeys": [keys[1]]},
            {"candidateId": "cand-2", "type": "OTHER", "value": {"amountText": "9개월"}, "spanKeys": [keys[2]]},
            {"candidateId": "cand-3", "type": "OTHER", "value": {"projectName": "x"}, "spanKeys": ["NOPE@000000000000"]}],
            doc),
        "candidateSchema": company_draft.CompanyCandidate.model_json_schema()})
    _w(ex / "PARSED_DOCUMENTS_합성fixture.json", F.parsed_documents())


def handoff(out):
    for p in ("v2", "v3"):
        _w(out / "handoff" / f"prompt-spec-{p}.json", prompt_spec(p))


def j_run(out):
    run_id = f"{datetime.now().strftime('%Y%m%d-%H%M%S')}-j-replay-{uuid.uuid4().hex[:6]}"
    rd = out / "runs" / run_id
    rd.mkdir(parents=True, exist_ok=False)
    summary = {"runId": run_id, "kind": "STORED_PUBLIC_J_RESPONSES_POSTPROCESS", "profiles": {}}
    for prof in ("v3", "v2"):
        raw = j_replay.build_request(prof, request_id=f"pp-J-{prof}")
        res = _pp(raw)
        _w(rd / f"J-{prof}-FULL.response.json", res)
        tmp, run_dir, ref = j_replay.reference_run(prof)
        try:
            current = j_replay.compare(res, run_dir, ref)
        finally:
            tmp.cleanup()
        hist = {}
        for name in HISTORICAL[prof]:
            hdir = AI_LAB / "runs/notice-ai" / name
            href = read_json(hdir / "result.json")
            hist[name] = {"pipelineVersion": href["versions"]["pipelineVersion"],
                          "localReviewVersions": (href.get("localReview") or {}).get("versions"),
                          "comparison": j_replay.compare(res, hdir, href)}
        ro_raw = j_replay.referenced_only(raw, res)
        ro = _pp(ro_raw)
        _w(rd / f"J-{prof}-REFERENCED_ONLY.response.json", ro)
        summary["profiles"][prof] = {
            "storedResponses": {"stage1CacheKey": j_replay.J_CACHE[prof][0], "stage2CacheKey": j_replay.J_CACHE[prof][1]},
            "requestBytes": len(json.dumps(raw, ensure_ascii=False).encode()),
            "referencedOnlyRequestBytes": len(json.dumps(ro_raw, ensure_ascii=False).encode()),
            "blocks": {"full": len(raw["blocks"]), "referencedOnly": len(ro_raw["blocks"])},
            "result": {"overallStatus": res["overallStatus"], "items": len(res["items"]),
                       "evidence": len(res["evidence"]), "treeNodes": len(res["eligibilityTree"]["tree"]["nodes"]),
                       "resultContentSha256": res["resultContentSha256"],
                       "stageRequestIdentity": {k: v["requestIdentity"] for k, v in res["stages"].items()}},
            "vsCurrentPipelineReplay": current,
            "vsStoredHistoricalRuns": hist,
            "referencedOnly": {"overallStatus": ro["overallStatus"],
                               "treeEqualsFull": ro["eligibilityTree"]["tree"] == res["eligibilityTree"]["tree"],
                               "summaryEqualsFull": ro["summary"] == res["summary"],
                               "pointsEqualFull": ro["evaluationPoints"] == res["evaluationPoints"],
                               "items": len(ro["items"]), "itemsAreModelItems": all(
                                   i["areaSource"] == "MODEL" for i in ro["items"]),
                               "checksNotRun": ro["eligibilityTree"]["issueCheck"].get("checksNotRun")},
        }
    summary["note"] = ("저장된 공개 J 응답으로 후처리만 재생했다. 모델 호출 없음. 현재 파이프라인 재생과의 일치는 후처리 동일성이며 "
                       "프롬프트·추출 품질 검증이 아니다. 과거 run 차이는 당시 context/tree-checks 버전 기준이다.")
    _w(rd / "summary.json", summary)
    return rd


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--out", required=True)
    p.add_argument("--skip-j", action="store_true")
    a = p.parse_args()
    out = Path(a.out)
    examples(out)
    handoff(out)
    if not a.skip_j and j_replay.available("v3") and j_replay.available("v2"):
        print(j_run(out))


if __name__ == "__main__":
    main()
