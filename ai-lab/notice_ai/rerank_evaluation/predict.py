"""Prediction files: the rerank request built from an evaluation set, BM25_ONLY predictions from the unchanged
evidence_api.rerank (no model), and the adapter from any rerank-local-0.1 response.

A CROSS_ENCODER prediction is made later with the same request builder and the same candidates / K, by a run that
holds the shared CPU lock (not in task 111). Its response is converted with ``from_rerank_response``.
"""
from ..evidence_api.rerank import rerank
from ..evidence_api.rerank_models import RerankRequest
from . import PREDICTION_SCHEMA_VERSION
from .dataset import set_sha256


def rerank_request(eval_set, scorer, request_id, direct_rerank_max=None):
    """rerank-local-0.1 request over every query and candidate of the set; all scores returned (no top-K cut)."""
    options = {"scorer": scorer, "topK": min(50, len(eval_set["candidates"])), "returnAllScores": True,
               "firstStage": "AUTO"}
    if direct_rerank_max is not None:
        options["directRerankMax"] = direct_rerank_max
    return {"requestId": request_id, "rerankSchemaMajor": 0, "purpose": "TASK_EVIDENCE",
            "accessScope": {"companyId": eval_set["companyId"], "dataBasis": "COMPANY_SHARED", "noticeVersionId": None},
            "queries": [{"queryId": q["queryId"], "text": q["text"], "textSha256": q["textSha256"]}
                        for q in eval_set["queries"]],
            "candidates": [{"candidateId": c["candidateId"], "kind": c["kind"], "text": c["text"],
                            "textSha256": c["textSha256"],
                            "source": {k: c["source"][k] for k in ("documentId", "contentVersion", "parseResultId",
                                                                   "spanKeys")},
                            "scope": {"companyId": c["companyId"]}} for c in eval_set["candidates"]],
            "options": options}


def from_rerank_response(resp, eval_set, system_id, origin):
    """origin: REAL_API_OUTPUT (the function/route ran) or SYNTHETIC_HANDMADE (written by hand for calculator tests)."""
    results = []
    for r in resp["results"]:
        fs = r.get("firstStage") or {}
        results.append({"queryId": r["queryId"], "status": r["status"], "reason": r.get("reason"),
                        "ranked": [{"candidateId": x["candidateId"], "rank": x["rank"], "rawScore": x["rawScore"]}
                                   for x in r["ranked"]],
                        "firstStage": {"method": fs.get("method"), "keptCandidateIds": fs.get("keptCandidateIds")}
                        if fs else None})
    return {"predictionSchemaVersion": PREDICTION_SCHEMA_VERSION, "systemId": system_id, "origin": origin,
            "scorer": resp["scorer"], "scoreSemantics": resp.get("scoreSemantics"),
            "rerankInputSha256": resp.get("inputSha256"), "rerankResultSha256": resp.get("resultContentSha256"),
            "evalSetSha256": set_sha256(eval_set), "policy": resp.get("policy"), "results": results}


def bm25_predictions(eval_set, system_id="BM25_ONLY"):
    """Runs the evidence API's BM25_ONLY path in process (the engine is not touched for BM25_ONLY)."""
    raw = rerank_request(eval_set, "BM25_ONLY", f"eval-{system_id}")
    resp = rerank(RerankRequest.model_validate(raw), raw, None)
    return from_rerank_response(resp, eval_set, system_id, "REAL_API_OUTPUT")
