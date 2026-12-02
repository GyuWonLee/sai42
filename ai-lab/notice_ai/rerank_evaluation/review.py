"""Human review sheet: export every label with the query/candidate text and source refs; import reviewed rows.

A row counts as reviewed only when humanRelevance, humanRecognition, humanReason, reviewer and reviewedAt are all
filled. Imported rows become labelSource HUMAN / HUMAN_REVIEWED; untouched rows stay AI_DRAFT. Nothing is counted
as reviewed by default.
"""
import copy
import csv

COLUMNS = ["queryId", "queryKind", "itemRef", "queryText", "candidateId", "candidateKind", "candidateText",
           "candidateSource", "aiRelevance", "aiTrap", "aiRecognition", "aiReason", "aiLabelBasis",
           "humanRelevance", "humanTrap", "humanRecognition", "humanReason", "reviewer", "reviewedAt"]
RECOGNITION = ("RECOGNIZABLE", "NOT_RECOGNIZABLE", "UNDETERMINED", "NOT_APPLICABLE")


def _source(c):
    s = c["source"]
    if s.get("documentId"):
        return f"{s['documentId']} v{s['contentVersion']} {s['parseResultId']} {' '.join(s['spanKeys'])}"
    return f"profile {s.get('profileRevisionId')}"


def export_sheet(eval_set, path):
    qs = {q["queryId"]: q for q in eval_set["queries"]}
    cs = {c["candidateId"]: c for c in eval_set["candidates"]}
    with open(path, "w", encoding="utf-8-sig", newline="") as f:  # BOM so spreadsheet tools read Korean
        w = csv.DictWriter(f, COLUMNS)
        w.writeheader()
        for lb in eval_set["labels"]:
            q, c = qs[lb["queryId"]], cs[lb["candidateId"]]
            w.writerow({"queryId": q["queryId"], "queryKind": q["kind"], "itemRef": q["itemRef"], "queryText": q["text"],
                        "candidateId": c["candidateId"], "candidateKind": c["kind"], "candidateText": c["text"],
                        "candidateSource": _source(c), "aiRelevance": lb["relevance"], "aiTrap": lb["trap"] or "",
                        "aiRecognition": lb["recognition"], "aiReason": lb["reason"], "aiLabelBasis": lb["labelBasis"],
                        "humanRelevance": "", "humanTrap": "", "humanRecognition": "", "humanReason": "",
                        "reviewer": "", "reviewedAt": ""})


def import_sheet(eval_set, path):
    """-> (new eval set dict, {"reviewed": n, "skipped": n, "errors": [...]})."""
    out = copy.deepcopy(eval_set)
    idx = {(lb["queryId"], lb["candidateId"]): lb for lb in out["labels"]}
    reviewed, skipped, errors = 0, 0, []
    with open(path, encoding="utf-8-sig", newline="") as f:
        for n, row in enumerate(csv.DictReader(f), 2):
            human = [row.get(k, "").strip() for k in ("humanRelevance", "humanRecognition", "humanReason", "reviewer",
                                                      "reviewedAt")]
            if not any(human):
                skipped += 1
                continue
            lb = idx.get((row["queryId"], row["candidateId"]))
            if lb is None or not all(human) or human[0] not in ("0", "1", "2") or human[1] not in RECOGNITION:
                errors.append({"line": n, "queryId": row.get("queryId"), "candidateId": row.get("candidateId"),
                               "error": "INCOMPLETE_OR_INVALID_REVIEW_ROW"})
                continue
            lb.update(relevance=int(human[0]), recognition=human[1], reason=human[2], reviewer=human[3],
                      reviewedAt=human[4], trap=row.get("humanTrap", "").strip() or None, labelSource="HUMAN",
                      reviewStatus="HUMAN_REVIEWED", labelBasis="EXPLICIT")
            reviewed += 1
    return out, {"reviewed": reviewed, "skipped": skipped, "errors": errors}
