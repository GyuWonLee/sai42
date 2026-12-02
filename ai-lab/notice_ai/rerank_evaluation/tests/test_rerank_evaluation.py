"""Calculator checks with hand-computed values and the BM25 path. No model, no download, no GMS.

The hand-made 'CROSS_ENCODER' prediction below is a synthetic ranking written to exercise the first-stage-miss and
pairing logic; it is not a model output.
"""
import copy
import csv
import json
import math
import tempfile
import unittest
from pathlib import Path

from notice_ai.rerank_evaluation import evaluate as cli
from notice_ai.rerank_evaluation.dataset import EvalSet, set_sha256, synthetic_set
from notice_ai.rerank_evaluation.metrics import ComparisonError, evaluate, query_metrics
from notice_ai.rerank_evaluation.predict import bm25_predictions
from notice_ai.rerank_evaluation.review import export_sheet, import_sheet
from notice_ai.util import sha256_text


def mini_set():
    qs = [{"queryId": q, "kind": k, "itemRef": q, "text": t, "textSha256": sha256_text(t),
           "source": {"noticeId": "n", "noticeVersionId": "v", "documentId": None, "spanKeys": []}}
          for q, k, t in (("Q1", "EVALUATION_ITEM", "검색 구축 실적"), ("Q2", "TASK_ITEM", "무관 과업"))]
    cs = [{"candidateId": c, "companyId": "co", "kind": "PERFORMANCE_RECORD", "text": c + " 본문",
           "textSha256": sha256_text(c + " 본문"), "source": {"spanKeys": []}, "facts": {"claimType": "BUILD_COMPLETED"}}
          for c in "ABCD"]
    rel = {("Q1", "A"): (2, None, "RECOGNIZABLE"), ("Q1", "B"): (1, None, "UNDETERMINED"),
           ("Q1", "C"): (0, "SURFACE_ONLY", "NOT_RECOGNIZABLE"), ("Q1", "D"): (2, None, "UNDETERMINED")}
    labels = [{"queryId": q["queryId"], "candidateId": c["candidateId"],
               "relevance": rel.get((q["queryId"], c["candidateId"]), (0, None, "NOT_APPLICABLE"))[0],
               "trap": rel.get((q["queryId"], c["candidateId"]), (0, None, ""))[1],
               "recognition": rel.get((q["queryId"], c["candidateId"]), (0, None, "NOT_APPLICABLE"))[2],
               "reason": "test", "labelBasis": "EXPLICIT", "labelSource": "AI_DRAFT", "reviewStatus": "UNREVIEWED"}
              for q in qs for c in cs]
    return EvalSet.model_validate({"evalSetSchemaVersion": "rerank-eval-set-local-0.1", "evalSetId": "mini",
                                   "synthetic": True, "companyId": "co", "queries": qs, "candidates": cs,
                                   "labels": labels}).model_dump()


def pred(es, system, rankings, kept=None):
    return {"predictionSchemaVersion": "rerank-eval-pred-local-0.1", "systemId": system, "origin": "SYNTHETIC_HANDMADE",
            "scorer": {"name": system, "version": "test"}, "evalSetSha256": set_sha256(es),
            "results": [{"queryId": q, "status": "RANKED", "reason": None,
                         "ranked": [{"candidateId": c, "rank": i, "rawScore": -i} for i, c in enumerate(r, 1)],
                         "firstStage": {"method": "bm25", "keptCandidateIds": kept[q]} if kept and q in kept else None}
                        for q, r in rankings.items()]}


class Metrics(unittest.TestCase):
    def test_hand_computed_values(self):
        es = mini_set()
        labels = {lb["candidateId"]: lb for lb in es["labels"] if lb["queryId"] == "Q1"}
        m = query_metrics(["C", "A", "B", "D"], labels, 2)
        dcg = 3 / math.log2(3)
        self.assertEqual((m["recall"], m["mrr"]), (0.5, 0.5))
        self.assertAlmostEqual(m["nDCG"], dcg / (3 + dcg), places=6)
        self.assertEqual(m["relevantOutcome"], {"A": "HIT", "D": "BELOW_K"})
        self.assertEqual(m["trapsAboveFirstRelevant"], [{"candidateId": "C", "trap": "SURFACE_ONLY", "rank": 1}])
        self.assertEqual(m["recognizableInTopK"], 1)
        m = query_metrics(["C", "A", "B", "D"], labels, 2, kept={"A", "B", "C"})
        self.assertEqual(m["relevantOutcome"]["D"], "FIRST_STAGE_MISS")
        q2 = {lb["candidateId"]: lb for lb in es["labels"] if lb["queryId"] == "Q2"}
        m = query_metrics(["A", "B"], q2, 2)
        self.assertEqual((m["recall"], m["mrr"], m["nDCG"], m["note"]), (None, None, None, "NO_RELEVANT_LABEL"))

    def test_missing_predictions_are_not_zero(self):
        es = mini_set()
        full = pred(es, "S1", {"Q1": ["A", "D", "B", "C"], "Q2": ["A", "B", "C", "D"]})
        part = pred(es, "S2", {"Q2": ["D", "C", "B", "A"]})
        r = evaluate(es, [full, part], 2)
        self.assertEqual((r["pairedQueries"], r["excludedFromComparison"]), (["Q2"], ["Q1"]))
        self.assertEqual(r["systems"]["S2"]["missingQueries"], ["Q1"])
        self.assertIsNone(r["systems"]["S1"]["summary"]["ALL"]["recall@2"])  # Q2 has no relevant label
        alone = evaluate(es, [full], 2)["systems"]["S1"]["summary"]
        self.assertEqual((alone["ALL"]["recall@2"], alone["EVALUATION_ITEM"]["mrr"]), (1.0, 1.0))
        none = evaluate(es, [full, pred(es, "S3", {})], 2)
        self.assertEqual(none["pairedQueries"], [])
        self.assertIsNone(none["systems"]["S3"]["summary"]["ALL"]["recall@2"])
        self.assertEqual(none["gold"]["status"], "PRE_REVIEW_REFERENCE")

    def test_refuses_mismatched_inputs(self):
        es = mini_set()
        p = pred(es, "S1", {"Q1": ["A", "B"]})
        bad = copy.deepcopy(p)
        bad["evalSetSha256"] = "0" * 64
        with self.assertRaises(ComparisonError):
            evaluate(es, [bad], 2)
        bad = copy.deepcopy(p)
        bad["results"][0]["ranked"][1]["candidateId"] = "A"
        with self.assertRaises(ComparisonError):
            evaluate(es, [bad], 2)
        bad = copy.deepcopy(p)
        bad["results"][0]["ranked"][1]["candidateId"] = "Z"
        with self.assertRaises(ComparisonError):
            evaluate(es, [bad], 2)
        with self.assertRaises(ComparisonError):
            evaluate(es, [p, copy.deepcopy(p)], 2)


class SyntheticSet(unittest.TestCase):
    def test_set_and_bm25(self):
        es = synthetic_set()
        self.assertEqual((len(es["queries"]), len(es["candidates"]), len(es["labels"])), (6, 11, 66))
        self.assertTrue(all(lb["labelSource"] == "AI_DRAFT" and lb["reviewStatus"] == "UNREVIEWED" for lb in es["labels"]))
        traps = {lb["trap"] for lb in es["labels"] if lb["trap"]}
        self.assertTrue({"PRODUCT_NOT_BUILD", "CONTRACT_NOT_COMPLETED", "SUBCONTRACT_ROLE", "SHARE_AMOUNT",
                         "SURFACE_ONLY", "PROPOSAL_NOT_AWARDED"} <= traps)
        # Relevance and recognition are independent: relevant but undetermined recognition exists.
        self.assertTrue(any(lb["relevance"] == 2 and lb["recognition"] == "UNDETERMINED" for lb in es["labels"]))
        p1, p2 = bm25_predictions(es), bm25_predictions(es)
        self.assertEqual(p1["rerankResultSha256"], p2["rerankResultSha256"])
        self.assertEqual(p1["scorer"]["name"], "BM25_ONLY")
        self.assertTrue(all(r["status"] == "RANKED" and len(r["ranked"]) == 11 for r in p1["results"]))
        # A hand-made second system that keeps 8 BM25 candidates, to exercise the first-stage split.
        ce = copy.deepcopy(p1)
        ce.update(systemId="CE_SYNTHETIC", origin="SYNTHETIC_HANDMADE", scorer={"name": "CROSS_ENCODER", "version": "hand"})
        for r in ce["results"]:
            kept = [x["candidateId"] for x in r["ranked"][:8]]
            r["firstStage"] = {"method": "bm25-char-bigram-0.1", "keptCandidateIds": kept}
            r["ranked"] = [dict(x, rank=i) for i, x in enumerate(list(reversed(r["ranked"][:8])) + r["ranked"][8:], 1)]
        rep = evaluate(es, [p1, ce], 5)
        self.assertEqual(len(rep["pairedQueries"]), 6)
        self.assertEqual(rep["gold"]["status"], "PRE_REVIEW_REFERENCE")
        bm25_out = rep["systems"]["BM25_ONLY"]["summary"]["ALL"]["relevantOutcomes"]
        ce_out = rep["systems"]["CE_SYNTHETIC"]["summary"]["ALL"]["relevantOutcomes"]
        self.assertNotIn("FIRST_STAGE_MISS", bm25_out)
        self.assertEqual(sum(bm25_out.values()), sum(ce_out.values()))  # same relevant pairs counted


class ReviewAndCli(unittest.TestCase):
    def test_review_roundtrip_and_cli(self):
        es = synthetic_set()
        with tempfile.TemporaryDirectory(prefix="p111-eval-") as tmp:
            tmp = Path(tmp)
            export_sheet(es, tmp / "sheet.csv")
            with open(tmp / "sheet.csv", encoding="utf-8-sig", newline="") as f:
                rows = list(csv.DictReader(f))
            self.assertEqual(len(rows), 66)
            rows[0].update(humanRelevance="1", humanRecognition="UNDETERMINED", humanReason="검수 예시",
                           reviewer="reviewer-a", reviewedAt="2026-11-02")
            rows[1].update(humanRelevance="2")  # incomplete -> error, not counted
            with open(tmp / "filled.csv", "w", encoding="utf-8-sig", newline="") as f:
                w = csv.DictWriter(f, list(rows[0]))
                w.writeheader()
                w.writerows(rows)
            new, summary = import_sheet(es, tmp / "filled.csv")
            EvalSet.model_validate(new)
            self.assertEqual((summary["reviewed"], len(summary["errors"]), summary["skipped"]), (1, 1, 64))
            self.assertEqual(sum(lb["reviewStatus"] == "HUMAN_REVIEWED" for lb in new["labels"]), 1)
            self.assertEqual(set_sha256(new), set_sha256(es))
            cli.main(["init", "--out", str(tmp / "run")])
            with self.assertRaises(SystemExit):
                cli.main(["init", "--out", str(tmp / "run")])
            cli.main(["score", "--set", str(tmp / "run" / "eval-set.json"), "--pred",
                      str(tmp / "run" / "pred-BM25_ONLY.json"), "--k", "5", "--out", str(tmp / "score")])
            rep = json.loads((tmp / "score" / "report.json").read_text(encoding="utf-8"))
            self.assertEqual(rep["gold"]["status"], "PRE_REVIEW_REFERENCE")
            req = json.loads((tmp / "run" / "request-CROSS_ENCODER.json").read_text(encoding="utf-8"))
            self.assertEqual((req["options"]["scorer"], req["options"]["directRerankMax"]), ("CROSS_ENCODER", 8))


if __name__ == "__main__":
    unittest.main()
