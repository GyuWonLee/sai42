"""CLI. Writes into a new run directory only (refuses an existing one).

  python -m notice_ai.rerank_evaluation.evaluate init --out <run>
      synthetic eval set (eval-set.json), review sheet (review-sheet.csv), BM25_ONLY predictions
      (pred-BM25_ONLY.json) and the CROSS_ENCODER request for a later locked run (request-CROSS_ENCODER.json)
  python -m notice_ai.rerank_evaluation.evaluate score --set <eval-set.json> --pred <a.json> [--pred <b.json>] --k 5 --out <run>
      report.json + report.md
  python -m notice_ai.rerank_evaluation.evaluate import-review --set <eval-set.json> --sheet <csv> --out <run>

No model is loaded here. A CROSS_ENCODER prediction is produced elsewhere (integration API / evidence API with the
shared lock) from request-CROSS_ENCODER.json and converted with predict.from_rerank_response.
"""
import argparse
import json
import sys
from pathlib import Path

from .dataset import EvalSet, set_sha256, synthetic_set
from .metrics import evaluate
from .predict import bm25_predictions, rerank_request
from .review import export_sheet, import_sheet


def _new_dir(path):
    p = Path(path)
    if p.exists():
        raise SystemExit(f"refusing to write into existing {p}")
    p.mkdir(parents=True)
    return p


def _write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def _read(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def markdown(report):
    k = report["k"]
    lines = [f"# 리랭커 오프라인 평가 — {report['evalSetId']}", "",
             f"- 라벨 상태: **{report['gold']['status']}** (사람 검수 {report['gold']['reviewedLabels']}/"
             f"{report['gold']['totalLabels']}, 합성 자료: {report['gold']['synthetic']}). {report['gold']['note']}",
             f"- 비교 질의(모든 시스템이 응답): {len(report['pairedQueries'])}개, 제외: {report['excludedFromComparison'] or '없음'}",
             "", f"| 시스템 | 출처 | 묶음 | 질의 | recall@{k} | MRR | nDCG@{k} | 관련 후보 결과 | 관련보다 위 혼동 |",
             "|---|---|---|---|---|---|---|---|---|"]
    for name, s in report["systems"].items():
        for group, v in s["summary"].items():
            lines.append(f"| {name} | {s['origin']} | {group} | {v['queries']} | {v[f'recall@{k}']} | {v['mrr']} | "
                         f"{v[f'nDCG@{k}']} | {v['relevantOutcomes']} | {v['trapsAboveFirstRelevant']} |")
    lines += ["", "rawScore는 scorer끼리 비교하지 않는다. 관련성 순위 지표는 실적 인정 판정이 아니다."]
    return "\n".join(lines) + "\n"


def main(argv=None):
    ap = argparse.ArgumentParser(prog="notice_ai.rerank_evaluation.evaluate")
    sub = ap.add_subparsers(dest="cmd", required=True)
    a = sub.add_parser("init")
    a.add_argument("--out", required=True)
    a.add_argument("--direct-rerank-max", type=int, default=8)
    b = sub.add_parser("score")
    b.add_argument("--set", required=True)
    b.add_argument("--pred", action="append", required=True)
    b.add_argument("--k", type=int, default=5)
    b.add_argument("--out", required=True)
    c = sub.add_parser("import-review")
    c.add_argument("--set", required=True)
    c.add_argument("--sheet", required=True)
    c.add_argument("--out", required=True)
    args = ap.parse_args(argv)

    if args.cmd == "init":
        out = _new_dir(args.out)
        es = synthetic_set()
        _write(out / "eval-set.json", es)
        export_sheet(es, out / "review-sheet.csv")
        _write(out / "pred-BM25_ONLY.json", bm25_predictions(es))
        _write(out / "request-CROSS_ENCODER.json",
               rerank_request(es, "CROSS_ENCODER", "eval-CROSS_ENCODER", args.direct_rerank_max))
        print(json.dumps({"evalSetSha256": set_sha256(es), "queries": len(es["queries"]),
                          "candidates": len(es["candidates"]), "labels": len(es["labels"])}, ensure_ascii=False))
    elif args.cmd == "score":
        es = EvalSet.model_validate(_read(args.set)).model_dump()
        report = evaluate(es, [_read(p) for p in args.pred], args.k)
        out = _new_dir(args.out)
        _write(out / "report.json", report)
        (out / "report.md").write_text(markdown(report), encoding="utf-8")
        # report.md is the record; the echo must not crash a cp949 console (Windows, redirected output).
        print(markdown(report).encode(sys.stdout.encoding or "utf-8", "replace").decode(sys.stdout.encoding or "utf-8"))
    else:
        es = EvalSet.model_validate(_read(args.set)).model_dump()
        new, summary = import_sheet(es, args.sheet)
        EvalSet.model_validate(new)
        out = _new_dir(args.out)
        _write(out / "eval-set.json", new)
        _write(out / "import-summary.json", summary)
        print(json.dumps(summary, ensure_ascii=False))


if __name__ == "__main__":
    main()
