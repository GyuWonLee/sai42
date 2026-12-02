"""evaluation-points-1: close unparsed V ranges that are provably not allocation tables, and say why.

A range may leave `unparsedRanges` only with a recorded reason:
  POLICY_PROSE            no point header, no table score cell, and every 'N점' in it is a policy about points
                          (deduction, cut-off, rank gap, score basis, share of a cap, consistent stage totals).
  SCORE_LOOKUP_TABLE      a rating scale whose own title names a criterion and its points, and that criterion is a
                          leaf/group of an already checked allocation table with the same points; no score exceeds it.
Allocation tables that parse, and tables already covered by a parsed one, are handled by parse / evaluation_ranges.
Nothing here creates, moves or sums official points; officialPointsInferred is always False.
"""
import re

from .evaluation_policy import explained_residue, point_table_scan, stage_totals, stage_totals_consistent

VERSION = "evaluation-points-1"
_N = r"\d+(?:\.\d+)?"
POINT = re.compile(r"(" + _N + r")\s*점")
NUMBER = re.compile(r"^" + _N + r"$")
HEADER_LINES = {"배점", "배점한도", "(배점)", "백분율(배점)", "배점(점)", "배점(%)", "평가항목", "평가요소", "항목별배점",
                "평가부문", "점수", "평가점수"}
HEADER_FORM = re.compile(r"\(?배점(?:기준)?(?:\([^)]{0,8}\))?\)?")  # 배점, (배점), 배점 기준, 배점(점), 배점(10점)
TOTAL_LINES = re.compile(r"^(?:합계|총점|총계|계)(?:\d.*)?$")
CAP_HEADER = re.compile(r"배점\s*\(\s*(" + _N + r")\s*점\s*\)")  # a column header such as '배점(10점)'
DECLARATION = re.compile(r"([가-힣][가-힣 ·]{1,30}?)\s*(?:평가\s*기준\s*)?\(\s*(?:배점\s*)?(" + _N + r")\s*점\s*\)")


def _compact(text):
    return re.sub(r"\s+", "", text)


def _is_cell(span):
    loc = span.get("location") or {}
    return all(type(loc.get(k)) is int for k in ("table", "row", "column"))


def header_signal(spans):
    for span in spans:
        quote = span["quote"]
        for line in (quote, *quote.splitlines()):
            compact = _compact(line)
            if compact in HEADER_LINES or HEADER_FORM.fullmatch(compact):
                return True
        if _is_cell(span) and NUMBER.fullmatch(quote.strip()):
            return True  # a score-like cell of a table: no header word is needed to see this is tabular
    return False


def prose_range(item):
    """POLICY_PROSE when nothing in the range can be an allocation, else None."""
    spans = item["evidence"]["spans"]
    if not spans or header_signal(spans):
        return None
    text = "\n".join(span["quote"] for span in spans)
    if POINT.search(explained_residue(text)):
        return None
    totals = stage_totals(text)
    if not stage_totals_consistent(totals):
        return None
    return {"kind": "POLICY_PROSE", "reason": "NO_POINT_HEADER_AND_ONLY_POLICY_POINT_STATEMENTS",
            "declaredStageTotals": [{"stage": s, "value": v} for s, v in dict(totals).items()]}


def _leaves(points):
    """Allocations (items and groups) of tables whose total and group checks all match."""
    out = []
    for point in points:
        if (point["candidates"] and point["checks"] and all(c["result"] == "MATCH" for c in point["checks"])
                and any(c["role"] == "TOTAL" for c in point["candidates"])):
            out += [(point["itemKey"], c) for c in point["candidates"] if c["role"] != "TOTAL"]
    return out


def _name(text):
    return re.sub(r"[ㅇ○◦·*\s]|평가기준|평가|기준", "", text)


def rating_range(item, leaves):
    """SCORE_LOOKUP_TABLE for a rating scale that belongs to an allocation already parsed and checked."""
    spans = item["evidence"]["spans"]
    if not spans or not leaves:
        return None
    text = "\n".join(span["quote"] for span in spans)
    if any(TOTAL_LINES.match(_compact(line)) for span in spans for line in span["quote"].splitlines()):
        return None
    tied = []
    header_caps = {float(m[1]) for m in CAP_HEADER.finditer(text)}
    text = CAP_HEADER.sub(" ", text)
    for match in DECLARATION.finditer(text):
        name, cap = _name(match[1]), float(match[2])
        basis = next(((key, c) for key, c in leaves if float(c["officialPoints"]) == cap and len(name) >= 3
                      and (name in _name(c["label"]) or _name(c["label"]) in name and len(_name(c["label"])) >= 3)), None)
        if basis is None:
            return None  # a point declaration that is not an already checked allocation: keep the hold
        tied.append({"criterion": match[1].strip(), "cap": cap, "basisItemKey": basis[0], "basisKey": basis[1]["key"]})
    if not tied:
        return None
    rest = DECLARATION.sub(" ", text)
    cap = max(t["cap"] for t in tied)
    if header_caps - {t["cap"] for t in tied}:
        return None  # a column header names a cap no checked allocation has
    if any(float(m[1]) > cap for m in POINT.finditer(explained_residue(rest))):
        return None
    return {"kind": "SCORE_LOOKUP_TABLE", "reason": "RATING_SCALE_OF_CHECKED_ALLOCATION", "ties": tied}


RESOLUTION_RULES = ("ALLOCATION_TABLE_REFERENCE", "SCORE_SCALE_TABLE", "CRITERION_SCORE_LOOKUP", "CONFIRMED_STAGE_TOTAL_TABLE",
                    "CONFIRMED_QUALIFYING_THRESHOLD", "EVALUATION_SOURCE_POLICY")


def source_rules_reason(point):
    """Why evaluation_ranges.resolve closed a range: the rules it recorded in the range's sourcePolicy."""
    kinds = sorted({r["kind"] for r in point.get("sourcePolicy", {}).get("rules", []) if r["kind"] in RESOLUTION_RULES})
    return {"kind": "SOURCE_RULES", "reason": "COVERED_TABLE_SCALE_OR_POLICY_PROSE_WITH_RECORDED_RULES", "ruleKinds": kinds}


def finalize_points(node, points, selected, blocks, log, *, procurement=False):
    """Apply the evaluation-points-1 rules to what is still unparsed; node is derivedStatuses.EVALUATION_POINTS.

    log maps itemKey -> reason for ranges earlier steps already closed. Closed ranges are listed in resolvedRanges.
    """
    leaves = _leaves(points)
    by_key = {p["itemKey"]: p for p in points}
    for key in node.get("unparsedRanges", []):
        item = selected.get(key)
        found = item is not None and (rating_range(item, leaves) or prose_range(item))
        if found:
            log[key] = found
            by_key[key]["resolution"] = dict(found, version=VERSION, reviewRequired=True, officialPointsInferred=False)
    node["unparsedRanges"] = [k for k in node.get("unparsedRanges", []) if k not in log]
    if log:
        node["resolvedRanges"] = [dict(v, itemKey=k) for k, v in log.items()]
    if node["status"] == "POINTS_NOT_PARSED" and not node["unparsedRanges"] and points and blocks is not None:
        # No range parsed and none is an allocation: the whole source must also have no point header or
        # unexplained point statement before the area counts as having no official point table.
        scan = point_table_scan(blocks, procurement=procurement, explained=True)
        if scan["status"] == "NO_POINT_TABLE_SIGNAL":
            node.update(status="NOT_FOUND_IN_DOCUMENT", unparsedRanges=[],
                        reason="NO_OFFICIAL_POINT_TABLE_IN_FULL_SOURCE", sourceScan=scan)
