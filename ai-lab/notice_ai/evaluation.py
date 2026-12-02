"""Local parse of official points inside selected V ranges, keeping total / group / item levels apart.

Only leaf items count toward a sum; group subtotals and totals are checks, so a
consumer never adds 100 + 10 + 70 + 5 + ... . Parsing starts after a '배점'
header cell and stops at the total row; a range without the header yields no
points rather than guessed numbers. PDF blocks often hold several cells, so the
parse works line by line and keeps each line's source span.
Official points are not relevance scores. All output stays a review candidate.
"""
import re
from collections import Counter

GROUP = re.compile(r"^\((\d+(?:\.\d+)?)\)$")
NUMBER = re.compile(r"^\d+(?:\.\d+)?$")
SECTION = re.compile(r"^([가-하]|\d{1,2})\.\s")
DECLARED = re.compile(r"([가-힣A-Za-z·]+(?:\s[가-힣A-Za-z·]+)?)\s*\(\s*(\d+(?:\.\d+)?)\s*점\s*\)")
TOTAL_LABEL = re.compile(r"합\s*계|총\s*점|총\s*계|^계$|합산")
PERCENT_HEADERS = {"(배점)", "백분율(배점)"}  # evaluation-points-1
# evaluation-points-2: other spellings of the allocation column header. Like the percent headers they are accepted
# only when the table checks out (one total row, every group and the total match the sum of their items).
HEADERS_V2 = {"평가배점", "배점한도", "배점(점)", "배점(점수)", "배점(100점)"}
SUBTOTAL = re.compile(r"^소\s*계$")


def _num(text):
    value = float(text)
    return int(value) if value.is_integer() else value


def _declared(spans):
    out = []
    for s in spans:
        found = []
        for m in DECLARED.finditer(s["quote"]):
            words = m.group(1).split()
            if len(words) > 1 and len(words[0]) == 1:  # leading particle such as '를'
                words = words[1:]
            label = " ".join(words)
            found.append({"label": label, "points": _num(m.group(2)),
                          "role": "TOTAL" if TOTAL_LABEL.search(label) else "DECLARED", "spanKey": s["spanKey"]})
        parts = [f["points"] for f in found if f["role"] == "DECLARED"]
        for f in found:
            if f["role"] == "TOTAL":
                f["check"] = {"sumOfDeclaredInSameSentence": sum(parts),
                              "result": "MATCH" if parts and sum(parts) == f["points"] else "UNVERIFIED"}
        out += found
    return out


def parse_item(item, include_label_spans=False, points_v1=False, points_v2=False):
    spans = item["evidence"]["spans"]
    structured = _cell_tables(item, include_label_spans, points_v1, points_v2=points_v2)
    if structured is not None:
        if points_v2 and structured["status"] != "PARSED":
            # a cell table that failed may still read line by line when its lines check out (checked retry only)
            lined = _lines(item, include_label_spans, points_v1, False)
            retry = _lines(item, include_label_spans, points_v1, True)
            if _checked(retry) and lined["status"] != "PARSED":
                return retry
        return structured
    result = _lines(item, include_label_spans, points_v1, False)
    if points_v2 and result["status"] != "PARSED":
        retry = _lines(item, include_label_spans, points_v1, True)
        if _checked(retry):
            return retry
    return result


def _checked(result):
    """evaluation-points-2 gate: a total row and every check matching. Anything else stays unparsed."""
    return (result["status"] == "PARSED" and any(c["role"] == "TOTAL" for c in result["candidates"])
            and result["checks"] and all(c["result"] == "MATCH" for c in result["checks"]))


def _lines(item, include_label_spans, points_v1, relaxed):
    """Line-by-line parse. relaxed (evaluation-points-2, checked retry only): header spellings in HEADERS_V2 start
    the table, and numbered lines ('1. 기술능력평가') before the total row are labels, not the end of the table."""
    spans = item["evidence"]["spans"]
    lines = [(line.strip(), s["spanKey"]) for s in spans for line in s["quote"].split("\n") if line.strip()]
    result = {"itemKey": item["itemKey"], "declaredPoints": _declared(spans), "candidates": [], "checks": [],
              "reviewRequired": True}
    start = next((i for i, (t, _) in enumerate(lines) if re.sub(r"\s", "", t) == "배점"), None)
    if start is None and relaxed:
        start = next((i for i, (t, _) in enumerate(lines) if re.sub(r"\s", "", t) in HEADERS_V2), None)
    variant = False
    if start is None and points_v1:  # '백분율 (배점)' style header: accepted only when the total row checks out
        start = next((i for i, (t, _) in enumerate(lines) if re.sub(r"\s", "", t) in PERCENT_HEADERS), None)
        variant = start is not None
    if start is None:
        result["status"] = "POINTS_TABLE_NOT_FOUND"
        return result

    candidates, labels, details, group = [], [], [], None
    label_keys, detail_keys = [], []
    subtotal_checks, since = [], 0
    def keys(selected, point):
        return list(dict.fromkeys([*selected, point])) if include_label_spans else [point]
    for text, span_key in lines[start + 1:]:
        if SECTION.match(text) and not relaxed:
            break
        if GROUP.match(text):
            group = {"key": f"G{len(candidates)}", "role": "GROUP", "label": " ".join(labels[-2:]),
                     "officialPoints": _num(GROUP.match(text).group(1)), "parent": None, "countInSum": False,
                     "spanKeys": keys(label_keys[-2:], span_key)}
            candidates.append(group)
            labels, details = [], []
            label_keys, detail_keys = [], []
        elif NUMBER.match(text):
            label = " ".join(labels)
            role = "TOTAL" if TOTAL_LABEL.search(label) else "ITEM"
            if points_v1 and role == "ITEM" and re.fullmatch(r"소\s*계", label):
                # evaluation-points-1: a subtotal row is a check on the items above it, not an allocation of its own
                above = [c["officialPoints"] for c in candidates[since:] if c["role"] == "ITEM"]
                subtotal_checks.append({"subtotal": f"S{len(subtotal_checks)}", "subtotalPoints": _num(text),
                                        "sumOfItems": round(sum(above), 4), "itemCount": len(above),
                                        "result": "MATCH" if above and round(sum(above), 4) == _num(text) else "MISMATCH"})
                since = len(candidates)
                labels, details = [], []
                label_keys, detail_keys = [], []
                continue
            candidates.append({"key": f"I{len(candidates)}", "role": role, "label": label,
                               "officialPoints": _num(text), "description": details,
                               "parent": group["key"] if group and role == "ITEM" else None,
                               "countInSum": role == "ITEM", "spanKeys": keys(label_keys + detail_keys, span_key)})
            labels, details = [], []
            label_keys, detail_keys = [], []
            if role == "TOTAL":
                break  # end of the score table
        elif text.startswith("-") or details:  # wrapped bullet lines stay in the description
            details.append(text)
            detail_keys.append(span_key)
        elif text != "비고":
            labels.append(re.sub(r"\s+", " ", text))
            label_keys.append(span_key)

    groups = [c for c in candidates if c["role"] == "GROUP"]
    items = [c for c in candidates if c["role"] == "ITEM"]
    for g in groups:
        children = [c["officialPoints"] for c in items if c["parent"] == g["key"]]
        total = round(sum(children), 4)
        result["checks"].append({"group": g["key"], "label": g["label"], "groupPoints": g["officialPoints"],
                                 "sumOfItems": total, "itemCount": len(children),
                                 "result": "MATCH" if total == g["officialPoints"] else
                                 ("INCOMPLETE_RANGE" if total < g["officialPoints"] else "MISMATCH")})
    result["checks"] += subtotal_checks
    for t in (c for c in candidates if c["role"] == "TOTAL"):
        basis = groups or items
        total = round(sum(c["officialPoints"] for c in basis), 4)
        result["checks"].append({"total": t["key"], "totalPoints": t["officialPoints"],
                                 "sumOf": "GROUPS" if groups else "ITEMS", "sum": total,
                                 "result": "MATCH" if total == t["officialPoints"] else "MISMATCH"})
    result["candidates"] = candidates
    result["status"] = "PARSED" if candidates else "POINTS_TABLE_EMPTY"
    if variant and not (any(c["role"] == "TOTAL" for c in candidates) and result["checks"]
                        and all(c["result"] == "MATCH" for c in result["checks"])):
        result.update(candidates=[], status="POINTS_TABLE_STRUCTURE_UNSUPPORTED")
    return result


def _cell_tables(item, include_label_spans, points_v1=False, only=None, points_v2=False):
    """Read only the selected table's explicit allocation column, not nested rating tables."""
    tables = {}
    for span in item['evidence']['spans']:
        loc = span.get('location') or {}
        if any(type(loc.get(k)) is not int for k in ('table', 'row', 'column')):
            continue
        key = (span.get('documentId', item.get('documentId')), loc.get('section'), loc['table'])
        tables.setdefault(key, {}).setdefault((loc['row'], loc['column']), []).append(span)
    headers = [(key, row, col) for key, cells in tables.items() for (row, col), spans in cells.items()
               if re.sub(r'\s', '', '\n'.join(s['quote'] for s in spans)) == '배점']
    if not headers and points_v2:  # evaluation-points-2: other header spellings; a cell table parses only when checked
        headers = [(key, row, col) for key, cells in tables.items() for (row, col), spans in cells.items()
                   if re.sub(r'\s', '', '\n'.join(s['quote'] for s in spans)) in HEADERS_V2]
    if not headers:
        return None
    if only is not None:
        headers = [only]
    result = dict(itemKey=item['itemKey'], declaredPoints=_declared(item['evidence']['spans']),
                  candidates=[], checks=[], reviewRequired=True, status='POINTS_TABLE_STRUCTURE_UNSUPPORTED')
    if len(headers) != 1:
        return result if not points_v1 else _select_checked_table(item, include_label_spans, headers, result,
                                                                   points_v2=points_v2)
    key, header_row, allocation_col = headers[0]
    cells = tables[key]
    candidates, active = [], {}
    def refs(spans):
        return list(dict.fromkeys(s['spanKey'] for s in spans))
    for row in sorted({r for r, _ in cells if r > header_row}):
        score_spans = cells.get((row, allocation_col), [])
        score = '\n'.join(s['quote'] for s in score_spans).strip()
        if not score:
            continue
        if points_v1:  # '100점' in the total row
            score = re.sub(r'\s*점$', '', score)
        if not NUMBER.fullmatch(score):
            return result
        row_cells = [(col, spans, '\n'.join(s['quote'] for s in spans).strip())
                     for (r, col), spans in sorted(cells.items()) if r == row and col < allocation_col]
        labels, label_spans = [], []
        subtotal = [c for c, _, t in row_cells if SUBTOTAL.match(re.sub(r'\s', '', t))] if points_v2 else []
        if subtotal:
            # evaluation-points-2: '전략 및 방법론 | 소 계 | 18' heads a group. Rows below it whose label cells sit right
            # of the group name are its items, until a row has a label cell at or left of the group column.
            named = [(c, spans, t) for c, spans, t in row_cells if t and c < subtotal[0]]
            if not named:
                return result
            col, spans, text = named[-1]
            active = {c: value for c, value in active.items() if c < col}
            candidate = dict(key=f'G{len(candidates)}', role='GROUP', label=re.sub(r'\s+', ' ', text).strip(),
                             officialPoints=_num(score), parent=active[max(active)]['key'] if active else None,
                             countInSum=False, spanKeys=refs([*(spans if include_label_spans else []), *score_spans]))
            candidates.append(candidate)
            active[col] = candidate
            continue
        for col, spans, text in row_cells:
            group = re.search(r'\((\d+(?:\.\d+)?)(?:점)?\)\s*$', text)
            if group:
                label = re.sub(r'^[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ]+\.\s*', '', text[:group.start()].strip())
                label = re.sub(r'\s+', ' ', label).strip()
                if not label:
                    return result
                active = {c: value for c, value in active.items() if c < col}
                parent = active[max(active)]['key'] if active else None
                candidate = dict(key=f'G{len(candidates)}', role='GROUP', label=label,
                                 officialPoints=_num(group.group(1)), parent=parent, countInSum=False,
                                 spanKeys=refs(spans))
                candidates.append(candidate)
                active[col] = candidate
            elif text:
                if points_v1:  # a label cell starts a new block: groups at its own or a deeper column are over
                    active = {c: value for c, value in active.items() if c < col}
                labels.append(text)
                label_spans.extend(spans)
        label = '\n'.join(labels).strip()
        if not label:
            return result
        total = bool(TOTAL_LABEL.fullmatch(re.sub(r'\s', '', label)))
        lines = label.splitlines()
        candidate = dict(key=f'I{len(candidates)}', role='TOTAL' if total else 'ITEM',
                         label=lines[0], officialPoints=_num(score), description=lines[1:],
                         parent=None if total or not active else active[max(active)]['key'],
                         countInSum=not total,
                         spanKeys=refs([*(label_spans if include_label_spans else []), *score_spans]))
        candidates.append(candidate)
        if total and not (points_v1 and len(candidates) == 1):  # v1: a total row directly under the header comes first
            break
    groups = [c for c in candidates if c['role'] == 'GROUP']
    totals = [c for c in candidates if c['role'] == 'TOTAL']
    if len(totals) != 1:
        return result
    checks = []
    for group in groups:
        children = [c for c in candidates if c.get('parent') == group['key']]
        subtotal = round(sum(c['officialPoints'] for c in children), 4)
        checks.append(dict(group=group['key'], label=group['label'], groupPoints=group['officialPoints'],
                           sumOfItems=subtotal, itemCount=len(children),
                           result='MATCH' if children and subtotal == group['officialPoints'] else 'MISMATCH'))
    roots = [c for c in candidates if c['role'] != 'TOTAL' and c.get('parent') is None]
    subtotal = round(sum(c['officialPoints'] for c in roots), 4)
    checks.append(dict(total=totals[0]['key'], totalPoints=totals[0]['officialPoints'],
                       sumOf='GROUPS' if groups else 'ITEMS', sum=subtotal,
                       result='MATCH' if subtotal == totals[0]['officialPoints'] else 'MISMATCH'))
    result['checks'] = checks
    if any(check['result'] != 'MATCH' for check in checks):
        return result
    result.update(candidates=candidates, status='PARSED')
    return result


def _score_scale(item, key, header):
    """Descending numeric scores of a rating table ('5, 4.75, 4.5, 3.5'), or None when the column is anything else."""
    _, header_row, column = header
    cells = {}
    for span in item['evidence']['spans']:
        loc = span.get('location') or {}
        if any(type(loc.get(k)) is not int for k in ('table', 'row', 'column')):
            continue
        if (span.get('documentId', item.get('documentId')), loc.get('section'), loc['table']) == key:
            cells.setdefault((loc['row'], loc['column']), []).append(span['quote'])
    if any(TOTAL_LABEL.fullmatch(re.sub(r'\s', '', ''.join(q))) for q in cells.values()):
        return None
    scores = []  # an empty list is a table cut off after its header: this range holds none of its scores
    for (row, col), quotes in sorted(cells.items()):
        text = '\n'.join(quotes).strip()
        if col == column and row > header_row and text:
            if not NUMBER.fullmatch(text):
                return None
            scores.append(_num(text))
    return scores if not scores or len(scores) >= 2 and all(a > b for a, b in zip(scores, scores[1:])) else None


def _select_checked_table(item, include_label_spans, headers, unsupported, points_v2=False):
    """evaluation-points-1: several '배점' header tables in one range, e.g. an allocation table with a nested rating
    table. Accept only if exactly one table parses to a checked table and every other header table is a descending
    score scale whose best score is one of that table's allocations; the others never contribute points."""
    by_table = {}
    for header in headers:
        by_table.setdefault(header[0], []).append(header)
    parsed, others = [], []
    for key, found in by_table.items():
        table = (_cell_tables(item, include_label_spans, True, only=found[0], points_v2=points_v2)
                 if len(found) == 1 else None)
        (parsed if table is not None and table['status'] == 'PARSED' else others).append((key, found[0], table))
    if len(parsed) != 1:
        return unsupported
    result = parsed[0][2]
    allocations = {c['officialPoints'] for c in result['candidates'] if c['role'] != 'TOTAL'}
    ignored = []
    for key, header, _ in others:
        scale = _score_scale(item, key, header)
        if scale is None or scale and scale[0] not in allocations:
            return unsupported
        ignored.append(dict(table=key[2], kind='SCORE_SCALE', scores=scale))
    result['tableSelection'] = dict(version='evaluation-points-1', parsedTable=parsed[0][0][2], ignoredTables=ignored)
    return result


def _table_key(item, span):
    loc = span.get('location') or {}
    if all(type(loc.get(k)) is int for k in ('table', 'row', 'column')):
        return span.get('documentId', item.get('documentId')), loc.get('section'), loc['table']
    return None


def _allocation_signal(spans):
    """'배점' or a bare number line outside any table cell: the range may still hold points of its own."""
    text = '\n'.join(s['quote'] for s in spans)
    return '배점' in re.sub(r'\s', '', text) or any(NUMBER.fullmatch(line.strip()) for line in text.splitlines())


def _merge_split_tables(items, results, include_label_spans, points_v1):
    """evaluation-points-2: one table selected as several V ranges (the header in one range, its rows in the next).

    The cells of that table from every range are read as one table. A checked result (one total row, every check
    MATCH) goes to the range holding the table's first row only, so its allocations are never stored twice; the other
    ranges of that table get continuedIn when the rest of their text carries no allocation signal of its own.
    """
    by_table = {}
    for i, item in enumerate(items):
        for s in item['evidence']['spans']:
            key = _table_key(item, s)
            if key is not None:
                by_table.setdefault(key, {}).setdefault(i, []).append(s)
    covered = {}  # item index -> owner itemKey for each split table that parsed
    for key, parts in by_table.items():
        if len(parts) < 2:
            continue
        order = sorted(parts, key=lambda i: min(s['location']['row'] for s in parts[i]))
        owner = order[0]
        if results[owner]['candidates']:
            continue  # the owner already parsed a table of its own; never replace or add to it
        seen, spans = set(), []
        for i in sorted(parts):
            for s in parts[i]:
                if s['spanKey'] not in seen:
                    seen.add(s['spanKey'])
                    spans.append(s)
        merged = dict(items[owner], evidence=dict(items[owner]['evidence'], spans=spans))
        table = _cell_tables(merged, include_label_spans, points_v1, points_v2=True)
        if table is None or table['status'] != 'PARSED':
            continue
        table['itemKey'] = items[owner]['itemKey']
        table['declaredPoints'] = results[owner]['declaredPoints']
        table['tableMerge'] = dict(version='evaluation-points-2', table=key[2],
                                   ranges=[items[i]['itemKey'] for i in sorted(parts)])
        results[owner] = table
        for i in parts:
            if i != owner:
                covered.setdefault(i, set()).add(key)
                covered[i].add(('owner', items[owner]['itemKey']))
    for i, keys in covered.items():
        if results[i]['candidates']:
            continue
        tables = {k for k in keys if k[0] != 'owner'}
        rest = [s for s in items[i]['evidence']['spans'] if _table_key(items[i], s) not in tables]
        if not _allocation_signal(rest):
            results[i]['continuedIn'] = sorted(k[1] for k in keys if k[0] == 'owner')


def _drop_repeated_tables(items, results):
    """evaluation-points-2: a checked table must not be stored twice. A checked result that reads the same table
    cells as a kept one, or whose leaf allocations are a breakdown of a kept table's leaves (a detail table such as
    '정량평가 20점' under the full 100-point table), keeps no candidates and points to that range.
    Tables are compared largest first (most leaves, then range order), so the full table is kept whichever range
    comes first (BE3 review)."""
    table_of = {s['spanKey']: _table_key(item, s) for item in items for s in item['evidence']['spans']}
    def tables(res):
        return {table_of.get(k) for c in res['candidates'] for k in c['spanKeys']} - {None}
    def leaves(res):
        return sorted(c['officialPoints'] for c in res['candidates'] if c['role'] == 'ITEM')
    kept = []
    order = sorted((i for i, res in enumerate(results) if _checked(res)), key=lambda i: (-len(leaves(results[i])), i))
    for i in order:
        res = results[i]
        earlier = None
        for j in kept:
            mine, theirs = Counter(leaves(res)), Counter(leaves(results[j]))
            same_cells = bool(tables(res)) and tables(res) <= tables(results[j]) and mine == theirs
            detail = sum(mine.values()) < sum(theirs.values()) and not (mine - theirs)
            if same_cells or detail:
                earlier = j
                break
        if earlier is None:
            kept.append(i)
            continue
        owner = results[earlier]['itemKey']
        results[i] = dict(itemKey=res['itemKey'], declaredPoints=res['declaredPoints'], candidates=[], checks=[],
                          reviewRequired=True, status='POINTS_TABLE_REPEATED', continuedIn=[owner],
                          repeatedTable=dict(version='evaluation-points-2', ownerItemKey=owner,
                                             kind='SAME_TABLE' if same_cells else 'DETAIL_OF_TABLE'))


# evaluation-points-2: "기술능력평가(90점)와 가격평가(10점)", "기술능력(90%)과 입찰가격(10%)", "기술평가 90% / 가격평가 10%"
TECH_PRICE = re.compile(r"기술[가-힣()（）\s]{0,14}?[(（:：\s]*(?:비중\s*)?(\d{1,3})\s*(?:점|%|％)?\s*[)）]?"
                        r"[^\d]{0,16}?(?:입찰\s*)?가격[가-힣\s]{0,6}?[(（:：\s]*(?:비중\s*)?(\d{1,3})\s*(?:점|%|％)")


def _price_leaf(items, results):
    """evaluation-points-2: a technical table that checks out at T (< 100) points gets a price leaf of 100 - T only
    when the notice states both numbers ('기술능력평가(90점)와 가격평가(10점)'). Every such statement in the selected
    ranges must agree; nothing is computed from the table alone (BE3 review: price leaves only check the sum)."""
    from .evidence_api.evaluation_stage import classify
    kept = [r for r in results if _checked(r)]
    totals = [c['officialPoints'] for r in kept for c in r['candidates'] if c['role'] == 'TOTAL']
    if len(kept) != 1 or len(totals) != 1 or not 0 < totals[0] < 100:
        return
    if any(classify(c['label']) == 'PRICE' for c in kept[0]['candidates'] if c['role'] != 'TOTAL'):
        return
    technical, price = totals[0], round(100 - totals[0], 4)
    found = []
    for i, item in enumerate(items):
        for s in item['evidence']['spans']:
            for m in TECH_PRICE.finditer(re.sub(r'\s+', ' ', s['quote'])):
                found.append((i, s, m, (_num(m.group(1)), _num(m.group(2)))))
    if not found or any(pair != (technical, price) for *_, pair in found):
        return
    owner = next((f for f in found if results[f[0]] is kept[0]), found[0])
    i, span, match, _ = owner
    results[i]['candidates'] = results[i]['candidates'] + [dict(
        key=f'P{len(results[i]["candidates"])}', role='ITEM', label='가격평가', officialPoints=price,
        description=[match.group(0).strip()], parent=None, countInSum=True, spanKeys=[span['spanKey']],
        source='DECLARED_PRICE_STATEMENT')]
    results[i]['declaredPrice'] = dict(version='evaluation-points-2', technicalTotal=technical, pricePoints=price,
                                       statements=len(found))
    if results[i]['status'] != 'PARSED':
        results[i]['status'] = 'PRICE_DECLARED'


def _full_allocation(results):
    checked = [r for r in results if _checked(r)]
    totals = [c['officialPoints'] for r in checked for c in r['candidates'] if c['role'] == 'TOTAL']
    price = sum(r['declaredPrice']['pricePoints'] for r in results if r.get('declaredPrice'))
    return bool(checked) and len(totals) == len(checked) and round(sum(totals) + price, 4) == 100


def _drop_unchecked(results):
    """evaluation-points-2: once checked tables (and a declared price leaf) total exactly 100, an unchecked line-mode
    result (no total row, e.g. a credit-rating score scale '2, 1.9, 1.8') is not an allocation and keeps no
    candidates; otherwise BE3 would read its numbers as leaves and the sum would leave 100."""
    if not _full_allocation(results):
        return
    for i, r in enumerate(results):
        if r['candidates'] and not _checked(r) and not r.get('declaredPrice'):
            results[i] = dict(itemKey=r['itemKey'], declaredPoints=r['declaredPoints'], candidates=[], checks=[],
                              reviewRequired=True, status='POINTS_TABLE_UNCHECKED',
                              uncheckedDropped=dict(version='evaluation-points-2', candidates=len(r['candidates'])))


def continued_ranges(points):
    """itemKey -> closing reason for ranges that hold no allocation of their own (evaluation-points-2).

    TABLE_CONTINUED_IN_RANGE: its table was read in another range (split or repeated table).
    COVERED_BY_FULL_ALLOCATION: the checked tables of this notice already total exactly 100 points, so no other
    range can add an allocation without breaking that total; the range stays a review candidate, nothing is inferred.
    """
    closed = {p['itemKey']: {'kind': 'TABLE_CONTINUED_IN_RANGE', 'ownerItemKeys': p['continuedIn'],
                             'version': 'evaluation-points-2'}
              for p in points if p.get('continuedIn') and not p['candidates']}
    if _full_allocation(points):
        owners = sorted({p['itemKey'] for p in points if _checked(p) or p.get('declaredPrice')})
        for p in points:
            if not p['candidates'] and p['itemKey'] not in closed:
                closed[p['itemKey']] = {'kind': 'COVERED_BY_FULL_ALLOCATION', 'ownerItemKeys': owners,
                                        'version': 'evaluation-points-2'}
    return closed


def parse(restored, include_label_spans=False, *, analyze_policies=False, procurement=False, points_v1=False,
          points_v2=False):
    items = [item for item in restored["items"] if item["area"] == "V"]
    out = [parse_item(item, include_label_spans, points_v1, points_v2) for item in items]
    if points_v2:
        _merge_split_tables(items, out, include_label_spans, points_v1)
        _drop_repeated_tables(items, out)
        _price_leaf(items, out)
        _drop_unchecked(out)
    if analyze_policies:
        from .evaluation_policy import analyze
        for item, parsed in zip(items, out):
            if not parsed["candidates"]:
                parsed["sourcePolicy"] = analyze(item, procurement=procurement, points_v1=points_v1)
    return out
