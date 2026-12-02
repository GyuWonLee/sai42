"""Offline metrics over one evaluation set and one or more prediction files.

Per system and query: Recall@K (relevance 2), MRR (first relevance-2 hit), nDCG@K (gain 2^rel - 1), traps ranked
above the best relevance-2 candidate, and for each relevance-2 candidate whether it was dropped by the first stage
(FIRST_STAGE_MISS), ranked below K (BELOW_K) or found (HIT). Queries without a relevance-2 candidate have no
Recall/MRR (reported as such, not 0). Systems are compared only on queries both answered (paired), with the same
evaluation set and K; anything else is refused. Relevance and recognition are reported apart.
"""
import math
from collections import Counter, defaultdict

from . import REPORT_SCHEMA_VERSION
from .dataset import set_sha256

RELEVANT = 2


class ComparisonError(Exception):
    pass


def _labels(eval_set):
    out = defaultdict(dict)
    for lb in eval_set["labels"]:
        out[lb["queryId"]][lb["candidateId"]] = lb
    return out


def gold_status(eval_set):
    reviewed = sum(lb["reviewStatus"] == "HUMAN_REVIEWED" for lb in eval_set["labels"])
    total = len(eval_set["labels"])
    status = "REVIEWED_GOLD" if reviewed == total else "PRE_REVIEW_REFERENCE"
    return {"status": status, "reviewedLabels": reviewed, "totalLabels": total, "synthetic": eval_set["synthetic"],
            "note": "사람 검수 전 라벨의 지표는 검수 전 참고값이며 품질 측정이 아니다." if status != "REVIEWED_GOLD" else
            "모든 라벨이 사람 검수됨."}


def check_prediction(pred, eval_set):
    if pred["evalSetSha256"] != set_sha256(eval_set):
        raise ComparisonError(f"{pred['systemId']}: evalSetSha256이 평가 자료와 다릅니다(다른 질의·후보로 만든 예측).")
    cands = {c["candidateId"] for c in eval_set["candidates"]}
    queries = {q["queryId"] for q in eval_set["queries"]}
    for r in pred["results"]:
        if r["queryId"] not in queries:
            raise ComparisonError(f"{pred['systemId']}: 평가 자료에 없는 queryId {r['queryId']}")
        ids = [x["candidateId"] for x in r["ranked"]]
        if len(set(ids)) != len(ids) or not set(ids) <= cands:
            raise ComparisonError(f"{pred['systemId']}: {r['queryId']} 순위에 중복·자료 밖 후보가 있습니다.")
        if [x["rank"] for x in r["ranked"]] != list(range(1, len(ids) + 1)):
            raise ComparisonError(f"{pred['systemId']}: {r['queryId']} rank가 1부터 연속이 아닙니다.")


def query_metrics(ranked_ids, labels, k, kept=None):
    rel = {cid: lb["relevance"] for cid, lb in labels.items()}
    gold = [cid for cid, r in rel.items() if r == RELEVANT]
    top = ranked_ids[:k]
    dcg = sum((2 ** rel.get(cid, 0) - 1) / math.log2(i + 2) for i, cid in enumerate(top))
    ideal = sorted(rel.values(), reverse=True)[:k]
    idcg = sum((2 ** r - 1) / math.log2(i + 2) for i, r in enumerate(ideal))
    out = {"nDCG": round(dcg / idcg, 6) if idcg else None, "rankedCount": len(ranked_ids)}
    if not gold:
        out.update(recall=None, mrr=None, relevantCount=0, note="NO_RELEVANT_LABEL")
    else:
        pos = {cid: i + 1 for i, cid in enumerate(ranked_ids)}
        first = min((pos[c] for c in gold if c in pos), default=None)
        out.update(recall=round(sum(c in top for c in gold) / len(gold), 6), mrr=round(1 / first, 6) if first else 0.0,
                   relevantCount=len(gold))
        out["relevantOutcome"] = {c: ("FIRST_STAGE_MISS" if kept is not None and c not in kept else
                                      "HIT" if c in top else "BELOW_K" if c in pos else "NOT_RANKED") for c in sorted(gold)}
        best = first or len(ranked_ids) + 1
        out["trapsAboveFirstRelevant"] = sorted(
            [{"candidateId": c, "trap": labels[c]["trap"], "rank": pos[c]} for c in ranked_ids
             if labels[c]["trap"] and pos[c] < best], key=lambda x: x["rank"])
    out["recognizableInTopK"] = sum(labels[c]["recognition"] == "RECOGNIZABLE" for c in top if c in labels)
    return out


def _mean(values):
    vals = [v for v in values if v is not None]
    return round(sum(vals) / len(vals), 6) if vals else None


def evaluate(eval_set, predictions, k):
    """predictions: list of prediction dicts. Returns the report dict."""
    labels = _labels(eval_set)
    kinds = {q["queryId"]: q["kind"] for q in eval_set["queries"]}
    systems, answered = {}, {}
    for pred in predictions:
        check_prediction(pred, eval_set)
        if pred["systemId"] in systems:
            raise ComparisonError(f"systemId {pred['systemId']} 중복")
        per_query, missing, failed = {}, [], []
        by_q = {r["queryId"]: r for r in pred["results"]}
        for qid in kinds:
            r = by_q.get(qid)
            if r is None:
                missing.append(qid)
            elif r["status"] != "RANKED":
                failed.append({"queryId": qid, "status": r["status"], "reason": r.get("reason")})
            else:
                kept = (r.get("firstStage") or {}).get("keptCandidateIds")
                per_query[qid] = query_metrics([x["candidateId"] for x in r["ranked"]], labels[qid], k,
                                               set(kept) if kept else None)
        answered[pred["systemId"]] = set(per_query)
        systems[pred["systemId"]] = {"origin": pred["origin"], "scorer": pred["scorer"]["name"],
                                     "scorerVersion": pred["scorer"].get("version"), "perQuery": per_query,
                                     "missingQueries": missing, "notRankedQueries": failed}
    common = set(kinds)
    for s in answered.values():
        common &= s
    for name, s in systems.items():
        s["summary"] = {}
        for group, ids in (("ALL", sorted(common)),
                           ("EVALUATION_ITEM", sorted(q for q in common if kinds[q] == "EVALUATION_ITEM")),
                           ("TASK_ITEM", sorted(q for q in common if kinds[q] == "TASK_ITEM"))):
            rows = [s["perQuery"][q] for q in ids]
            outcomes = Counter(o for r in rows for o in (r.get("relevantOutcome") or {}).values())
            traps = Counter(t["trap"] for r in rows for t in r.get("trapsAboveFirstRelevant", []))
            s["summary"][group] = {"queries": len(ids),
                                   "queriesWithRelevant": sum(r["relevantCount"] > 0 for r in rows),
                                   f"recall@{k}": _mean(r["recall"] for r in rows), "mrr": _mean(r["mrr"] for r in rows),
                                   f"nDCG@{k}": _mean(r["nDCG"] for r in rows),
                                   "relevantOutcomes": dict(sorted(outcomes.items())),
                                   "trapsAboveFirstRelevant": dict(sorted(traps.items()))}
    return {"reportSchemaVersion": REPORT_SCHEMA_VERSION, "evalSetId": eval_set["evalSetId"],
            "evalSetSha256": set_sha256(eval_set), "k": k, "gold": gold_status(eval_set),
            "pairedQueries": sorted(common),
            "excludedFromComparison": sorted(set(kinds) - common),
            "systems": systems,
            "interpretation": {"rawScoreComparedAcrossScorers": False, "lowScoreMeansNotEligible": False,
                               "relevanceIsRecognition": False,
                               "note": "순위 지표는 관련성 라벨로만 계산한다. 실적 인정(recognition)은 별도이며 공고 기준 확인 전에는 판정이 아니다."}}
