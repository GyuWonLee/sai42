"""Source-only scoring policies. Percent weights and deductions are never table points."""
import re

VERSION = "evaluation-policy-2"

# A qualifying total is a decision threshold, never an allocation to a criterion.
TOTAL_THRESHOLD = re.compile(r"종합\s*평점(?:이|은|을)?\s*(\d+(?:\.\d+)?)\s*점\s*이상")
PROCUREMENT_PROCEDURE = re.compile(
    r"적격\s*심사.{0,40}(?:대상|기준|평가|서류|제출|실시)|"
    r"(?:낙찰자|동일\s*가격).{0,60}(?:결정|추첨)|예정\s*가격.{0,60}(?:결정|추첨)")
STAGE_TOTAL = re.compile(r"((?:기술(?:능력)?|입찰가격)평\s*가)\s*(?:점수\s*)?(\d+(?:\.\d+)?)\s*점")
PRICE_ALLOCATION_SHARE = re.compile(r"가격\s*점수\s*배점\s*한도(?:의)?\s*(\d+(?:\.\d+)?)\s*%\s*에\s*해당하는")
FULL_SCORE_BASIS = re.compile(r"총\s*점\s*\d+(?:\.\d+)?\s*점\s*만\s*점")
CONDITIONAL_ZERO = re.compile(
    r"(?:미만|제출하지\s*않을\s*경우|미제출)(?:(?!\d+(?:\.\d+)?\s*점).){0,80}?0\s*점(?:으로\s*처리|을\s*부여)", re.S)


POINTS_VERSION = "evaluation-points-1"
_N = r"\d+(?:\.\d+)?"
# Statements about points that never allocate points to a criterion (evaluation-points-1). Each is removed from a
# text before the "any N점 left?" check, so an allocation number is still found next to them.
EXPLAINED_STATEMENTS = tuple(re.compile(pattern) for pattern in (
    _N + r"\s*점\s*(?:을\s*)?감\s*점",  # deduction, also when a line break splits '감점'
    r"순위\s*간\s*점수\s*차(?:\s*\(\s*원\s*점수\s*차\s*\))?\s*(?:는|가)?\s*\(?\s*" + _N + r"\s*점\s*\)?",  # rank gap
    r"(?:" + _N + r"\s*점\s*배점\s*에\s*)?" + _N + r"\s*점\s*(?:\(\s*" + _N + r"\s*점\s*만점\s*\)\s*)?(?:이상|미만|이하|초과)",
    _N + r"\s*점\s*만점(?:\s*으로\s*환산)?",  # '90점 만점으로 환산', '(100점 만점)'
    r"배점\s*한도\s*\(\s*" + _N + r"\s*점\s*\)\s*의\s*" + _N + r"\s*%",  # share of a cap: '배점한도(90점)의 85%'
))
STAGE_TOTAL_STATEMENT = re.compile(
    r"(기술(?:\s*능력|\s*성)?\s*평가|(?:입찰\s*)?가격\s*평가)(?:\s*점수)?\s*\(?\s*(" + _N + r")\s*점\s*\)?")
SUM_STATEMENT = re.compile(r"=\s*총\s*100\s*점")


def _without_policies(text):
    text = re.sub(r"[\x00-\x08\x0b\x0c\x0e-\x1f]", " ", text)
    for pattern in EXPLAINED_STATEMENTS:
        text = pattern.sub(" ", text)
    return text


def stage_totals(text):
    """(stage, points) pairs of '기술평가(90점) + 가격평가(10점)' style statements."""
    return [("TECHNICAL" if m[1].startswith("기술") else "PRICE", float(m[2]))
            for m in STAGE_TOTAL_STATEMENT.finditer(_without_policies(text))]


def stage_totals_consistent(pairs):
    """Declared stage totals must agree and, with both stages stated, add up to 100."""
    by_stage = {}
    for stage, value in pairs:
        if by_stage.setdefault(stage, value) != value or not 0 < value <= 100:
            return False
    return len(by_stage) < 2 or sum(by_stage.values()) == 100


def explained_residue(text):
    """Text with deductions, cut-offs, rank gaps, score bases, cap shares and stage totals taken out."""
    return SUM_STATEMENT.sub(" ", STAGE_TOTAL_STATEMENT.sub(" ", _without_policies(text)))


def analyze(item, *, procurement=False, points_v1=False):
    rules = []
    text = re.sub(r"[\s\x00-\x1f]+", " ", item["text"])
    for span in item["evidence"]["spans"]:
        value = re.sub(r"[\s\x00-\x1f]+", " ", span["quote"])
        ref = [span["spanKey"]]
        for match in STAGE_TOTAL.finditer(value):
            rules.append({"kind": "DECLARED_STAGE_TOTAL", "stage": "TECHNICAL" if match[1].startswith("기술") else "PRICE",
                          "value": float(match[2]), "unit": "POINT", "spanKeys": ref})
        if CONDITIONAL_ZERO.search(value):
            rules.append({"kind": "CONDITIONAL_ZERO_SCORE", "value": 0, "unit": "POINT",
                          "conditionsPreservedInSource": True, "spanKeys": ref})
        if procurement:
            for match in TOTAL_THRESHOLD.finditer(value):
                rules.append({"kind": "QUALIFYING_TOTAL_THRESHOLD", "value": float(match[1]),
                              "unit": "POINT", "operator": "GTE", "conditionsPreservedInSource": True,
                              "spanKeys": ref})
        if points_v1:
            known = {(r.get("stage"), r.get("value")) for r in rules if r["kind"] == "DECLARED_STAGE_TOTAL" and r["spanKeys"] == ref}
            for stage, points in stage_totals(value):
                if (stage, points) not in known:
                    rules.append({"kind": "DECLARED_STAGE_TOTAL", "stage": stage, "value": points, "unit": "POINT", "spanKeys": ref})
        for match in re.finditer(r"(기술능력평가|입찰가격평가)\s*(\d+(?:\.\d+)?)\s*%", value):
            rules.append({"kind": "EVALUATION_WEIGHT_PERCENT", "stage": "TECHNICAL" if match[1] == "기술능력평가" else "PRICE",
                          "value": float(match[2]), "unit": "PERCENT", "spanKeys": ref})
        for match in re.finditer(r"(\d+(?:\.\d+)?)\s*점\s*(?:을\s*)?감점", value):
            rules.append({"kind": "CONDITIONAL_DEDUCTION", "value": float(match[1]), "unit": "POINT",
                          "conditionsPreservedInSource": True, "spanKeys": ref})
        match = re.search(r"배점한도(?:의)?\s*(\d+(?:\.\d+)?)\s*%\s*이상", value)
        if match:
            rules.append({"kind": "QUALIFYING_THRESHOLD", "value": float(match[1]), "unit": "PERCENT_OF_ALLOCATION",
                          "operator": "GTE", "spanKeys": ref})
        match = PRICE_ALLOCATION_SHARE.search(value)
        if match:
            # e.g. 입찰가격이 사업금액의 100분의 80 미만이면 가격점수 배점한도의 30%: a conditional share, not a table score.
            rules.append({"kind": "CONDITIONAL_PRICE_SCORE_RULE", "value": float(match[1]), "unit": "PERCENT_OF_ALLOCATION",
                          "conditionsPreservedInSource": True, "spanKeys": ref})
        elif "입찰가격" in value and "예정가격" in value and "100분의" in value:
            # Keep the conditional price formula as source evidence, not a guessed official score.
            rules.append({"kind": "CONDITIONAL_PRICE_SCORE_RULE", "conditionsPreservedInSource": True, "spanKeys": ref})
    procedure = bool(re.search(r"온라인.*평가|평가.*(?:발표|검토시간|검토 시간)", text))
    if procurement:
        procedure = procedure or any(PROCUREMENT_PROCEDURE.search(
            re.sub(r"[\s\x00-\x1f]+", " ", s["quote"])) for s in item["evidence"]["spans"])
    return {"version": VERSION, "kind": "SCORING_POLICY" if rules else "EVALUATION_PROCEDURE" if procedure else "UNRESOLVED",
            "rules": rules, "reviewRequired": True, "officialPointsInferred": False}


def resolved_policy_range(item, point, table_totals, *, procurement=False):
    """Resolve policy prose only after a parsed table confirms every declared stage total."""
    if point.get('candidates') or point.get('sourcePolicy', {}).get('kind') not in ('SCORING_POLICY', 'EVALUATION_PROCEDURE'):
        return False
    spans = item['evidence']['spans']
    if not spans:
        return False
    text = '\n'.join(span['quote'] for span in spans)
    for match in STAGE_TOTAL.finditer(text):
        stage = 'TECHNICAL' if match[1].startswith('기술') else 'PRICE'
        if (stage, float(match[2])) not in table_totals:
            return False
    text = CONDITIONAL_ZERO.sub('', STAGE_TOTAL.sub('', text))
    return point_table_scan([dict(blockId=spans[0]['blockId'], text=text)],
                            procurement=procurement)['status'] == 'NO_POINT_TABLE_SIGNAL'


def point_table_scan(blocks, *, procurement=False, explained=False):
    """Conservative full-source absence check; unsupported point statements keep the hold.

    explained=True (evaluation-points-1) also sets aside statements that are policies about points, not allocations:
    deductions, qualifying cut-offs, rank gaps, score bases, shares of a cap and mutually consistent stage totals.
    """
    if explained:
        return _explained_scan(blocks, procurement)
    signals = []
    for block in blocks:
        text = re.sub(r"[\x00-\x08\x0b\x0c\x0e-\x1f]", " ", block["text"])
        for line in text.splitlines():
            compact = re.sub(r"\s", "", line)
            if (compact in {"배점", "평가항목", "평가요소", "항목별배점", "평가부문", "배점한도"}
                    or re.fullmatch(r"배점\((?:점|%)\)", compact)):
                signals.append({"blockId": block["blockId"], "kind": "POINT_TABLE_HEADER"})
        # A deduction is an explicit policy, not a positive criterion allocation; neither is the
        # full-score basis it is taken from ("총점 100점 만점 기준에서 5점을 감점").
        without_deductions = re.sub(r"\d+(?:\.\d+)?\s*점\s*(?:을\s*)?감점", "", text)
        without_deductions = FULL_SCORE_BASIS.sub("", without_deductions)
        if procurement:
            without_deductions = TOTAL_THRESHOLD.sub("", without_deductions)
        if re.search(r"\d+(?:\.\d+)?\s*점", without_deductions):
            signals.append({"blockId": block["blockId"], "kind": "UNRESOLVED_POINT_STATEMENT"})
    return {"version": VERSION, "checkedBlocks": len(blocks), "signals": signals,
            "status": "POTENTIAL_POINT_TABLE_OR_STATEMENT" if signals else "NO_POINT_TABLE_SIGNAL"}


def _mask(pattern, text):
    return pattern.sub(lambda match: " " * len(match[0]), text)


def _explained_scan(blocks, procurement):
    """point_table_scan for evaluation-points-1. Statements are matched across block borders (a sentence such as
    '5점을 감' + '점합니다' is cut in two by the PDF), so the text is joined and masked, keeping offsets for blockId."""
    signals, parts, offsets, position = [], [], [], 0
    for block in blocks:
        text = re.sub(r"[\x00-\x08\x0b\x0c\x0e-\x1f]", " ", block["text"])
        for line in text.splitlines():
            compact = re.sub(r"\s", "", line)
            if (compact in {"배점", "평가항목", "평가요소", "항목별배점", "평가부문", "배점한도"}
                    or re.fullmatch(r"배점\((?:점|%)\)", compact)):
                signals.append({"blockId": block["blockId"], "kind": "POINT_TABLE_HEADER"})
        parts.append(text)
        offsets.append((position, block["blockId"]))
        position += len(text) + 1
    masked = "\n".join(parts)
    for pattern in (FULL_SCORE_BASIS, *((TOTAL_THRESHOLD,) if procurement else ()), *EXPLAINED_STATEMENTS):
        masked = _mask(pattern, masked)
    stages = []
    for match in STAGE_TOTAL_STATEMENT.finditer(masked):
        stages.append(("TECHNICAL" if match[1].startswith("기술") else "PRICE", float(match[2])))
    masked = _mask(STAGE_TOTAL_STATEMENT, masked)
    masked = _mask(SUM_STATEMENT, masked)
    flagged = set()
    for match in re.finditer(r"\d+(?:\.\d+)?\s*점", masked):
        block_id = [b for start, b in offsets if start <= match.start()][-1]
        if block_id not in flagged:
            flagged.add(block_id)
            signals.append({"blockId": block_id, "kind": "UNRESOLVED_POINT_STATEMENT"})
    if blocks and not signals and not stage_totals_consistent(stages):
        signals.append({"blockId": blocks[0]["blockId"], "kind": "INCONSISTENT_STAGE_TOTALS"})
    return {"version": VERSION, "checkedBlocks": len(blocks), "signals": signals,
            "status": "POTENTIAL_POINT_TABLE_OR_STATEMENT" if signals else "NO_POINT_TABLE_SIGNAL"}
