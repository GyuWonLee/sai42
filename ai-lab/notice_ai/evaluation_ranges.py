"""Source-only supporting score tables; lookup scores never become allocations."""
import re
from .evaluation_policy import point_table_scan


def compact(text):
    return re.sub(r'\s+', '', text)


def table_id(span):
    loc = span.get('location') or {}
    if all(type(loc.get(k)) is int for k in ('table', 'row', 'column')):
        return span.get('documentId'), loc.get('section'), loc['table']


def score(text):
    match = re.fullmatch(r'(\d+(?:\.\d+)?)(?:점)?', compact(text))
    return float(match[1]) if match else None


def score_scale(texts, caps):
    """A rating scale: every numeric column runs strictly downwards from a points value of a checked allocation."""
    if any(compact(text) in ('합계', '총점', '총계', '계') for text in texts.values()):
        return False
    columns = {}
    for (row, col), text in sorted(texts.items()):
        if (value := score(text)) is not None:
            columns.setdefault(col, []).append(value)
    return bool(columns) and all(len(values) >= 3 and values[0] in caps and all(a > b for a, b in zip(values, values[1:]))
                                 for values in columns.values())


def resolve(items, points, relaxed=False):
    """Enrich policies and return resolved ranges; retain unsupported point statements.

    relaxed (evaluation-points-1): no technical/price stage pair is required, and statements that are policies about
    points (deductions, cut-offs, rank gaps, stage totals) no longer count as unsupported point statements.
    """
    from .evidence_api.evaluation_stage import classify
    selected = {i['itemKey']: i for i in items}
    pool = {s['spanKey']: s for i in items for s in i['evidence']['spans']}
    allocations, stages, covered = {}, {}, set()
    for p in points:
        if (not p['candidates'] or not p['checks'] or any(c['result'] != 'MATCH' for c in p['checks'])
                or not any(c['role'] == 'TOTAL' for c in p['candidates'])):
            continue
        for c in p['candidates']:
            if c['role'] != 'TOTAL':
                if compact(c['label']) in allocations and allocations[compact(c['label'])] != float(c['officialPoints']):
                    return set()
                allocations[compact(c['label'])] = float(c['officialPoints'])
            if c['role'] != 'TOTAL' and c.get('parent') is None and classify(c['label']):
                if classify(c['label']) in stages and stages[classify(c['label'])] != float(c['officialPoints']):
                    return set()
                stages[classify(c['label'])] = float(c['officialPoints'])
            covered.update(t for k in c['spanKeys'] if k in pool and (t := table_id(pool[k])) is not None)
    if not relaxed and set(stages) != {'TECHNICAL', 'PRICE'}:
        return set()
    tables = {}
    for s in pool.values():
        if (key := table_id(s)) is not None:
            tables.setdefault(key, []).append(s)
    supported = {}
    for key, spans in tables.items():
        refs = [s['spanKey'] for s in spans]
        if key in covered:
            supported[key] = dict(kind='ALLOCATION_TABLE_REFERENCE', spanKeys=refs)
            continue
        cells = {}
        for s in spans:
            loc = s['location']
            cells.setdefault((loc['row'], loc['column']), []).append(s)
        texts = {rc: '\n'.join(s['quote'] for s in values) for rc, values in cells.items()}
        headers = [rc for rc, text in texts.items() if compact(text) == '배점']
        if len(headers) == 1:
            row, col = headers[0]
            values = {}
            for r in sorted({r for r, _ in cells if r > row}):
                label = compact(' '.join(v for (rr, cc), v in texts.items() if rr == r and cc < col))
                amount = score(texts.get((r, col), ''))
                name = classify(label) or ('TOTAL' if label in ('합계', '총점', '총계') else None)
                if name is None or amount is None or name in values:
                    values = {}; break
                values[name] = amount
            if stages and values == dict(stages, TOTAL=sum(stages.values())):
                supported[key] = dict(kind='CONFIRMED_STAGE_TOTAL_TABLE', spanKeys=refs)
                continue
        if relaxed and score_scale(texts, set(allocations.values())):
            supported[key] = dict(kind='SCORE_SCALE_TABLE', officialPointsInferred=False, spanKeys=refs)
            continue
        rating = [rc for rc, text in texts.items() if compact(text) in ('평점', '평점(점)')]
        if len(rating) != 1:
            continue
        paragraph = min((s['location'].get('paragraph', 10**9) for s in spans), default=10**9)
        preceding = [s for s in pool.values() if s.get('documentId') == key[0]
                     and (s.get('location') or {}).get('section') == key[1] and table_id(s) is None
                     and type((s.get('location') or {}).get('paragraph')) is int
                     and s['location']['paragraph'] < paragraph]
        preceding.sort(key=lambda s: s['location']['paragraph'], reverse=True)
        declaration = next(((s, m) for s in preceding[:3]
                            if (m := re.match(r'\s*([가-힣·]+)\s*\((\d+(?:\.\d+)?)점\)', s['quote']))), None)
        if declaration is None:
            continue
        cap_span, match = declaration
        cap = float(match[2])
        if allocations.get(compact(match[1])) != cap:
            continue
        row, col = rating[0]
        score_cells = ({rc for rc in texts if rc[0] == row and rc[1] > col} if col == 0
                       else {rc for rc in texts if rc[1] == col and rc[0] > row})
        administrative = {rc for rc in score_cells if compact(texts[rc]) == '-'
                          and any('행정처분' in value for (r, _), value in texts.items() if r == rc[0])}
        score_cells -= administrative
        numbers = [score(texts[rc]) for rc in score_cells]
        if not numbers or any(n is None or n > cap for n in numbers) or max(numbers) != cap:
            continue
        if any(re.search(r'\d+(?:\.\d+)?\s*점', text) for rc, text in texts.items()
               if rc not in score_cells and rc != rating[0]):
            continue
        supported[key] = dict(kind='CRITERION_SCORE_LOOKUP', criterion=match[1], cap=cap,
                              officialPointsInferred=False, spanKeys=[cap_span['spanKey'], *refs],
                              requiredSpanKeys=[cap_span['spanKey'], *(s['spanKey'] for rc in score_cells | {rating[0]} for s in cells[rc])])
    resolved = set()
    for p in points:
        if p['candidates']:
            continue
        spans = selected[p['itemKey']]['evidence']['spans']
        local = {s['spanKey'] for s in spans}
        accepted, rules, remaining = set(), [], []
        for key, rule in supported.items():
            if rule['kind'] == 'ALLOCATION_TABLE_REFERENCE':
                refs = [s['spanKey'] for s in spans if table_id(s) == key]
                if refs:
                    accepted.update(refs); rules.append(dict(rule, spanKeys=refs))
            elif any(table_id(s) == key for s in spans) and set(rule.get('requiredSpanKeys', rule['spanKeys'])).issubset(local):
                refs = [k for k in rule['spanKeys'] if k in local]
                accepted.update(refs)
                rules.append({**{k: v for k, v in rule.items() if k != 'requiredSpanKeys'}, 'spanKeys': refs})
        for s in spans:
            if s['spanKey'] in accepted:
                continue
            value = compact(s['quote'])
            threshold = re.search(r'기술능력평가(?:점수(?:가|는)?|분야)?배점한도\((\d+(?:\.\d+)?)점\)의(\d+(?:\.\d+)?)%\((\d+(?:\.\d+)?)점\)', value)
            if threshold and float(threshold[1]) == stages.get('TECHNICAL') and abs(float(threshold[1])*float(threshold[2])/100-float(threshold[3])) < 1e-9:
                residue = value[:threshold.start()] + value[threshold.end():]
                if not re.search(r'\d+(?:\.\d+)?점', residue):
                    rules.append(dict(kind='CONFIRMED_QUALIFYING_THRESHOLD', conditionsPreservedInSource=True,
                                      officialPointsInferred=False, spanKeys=[s['spanKey']]))
                    continue
            remaining.append(dict(blockId=s['blockId'], text=s['quote']))
        policy = p.get('sourcePolicy') or {}
        contextual = policy.get('kind') in ('SCORING_POLICY', 'EVALUATION_PROCEDURE') or rules or any(
            re.search(r'(?:실적.*(?:평가|인정|증빙)|신용평가등급.*(?:확인서|증빙))', s['quote']) for s in spans)
        unsupported_header = any(compact(s['text']) in ('평점', '평점(점)', '점수', '평가점수', '배점(점)') for s in remaining)
        if relaxed:  # no point header word and no score cell may be left outside the accepted tables
            from .evaluation_resolution import header_signal
            loose_scores = header_signal([s for s in spans if s['spanKey'] not in accepted])
        else:
            loose_scores = False
        if contextual and not unsupported_header and not loose_scores and point_table_scan(remaining, procurement=True, explained=relaxed)['status'] == 'NO_POINT_TABLE_SIGNAL':
            if not rules:
                rules.append(dict(kind='EVALUATION_SOURCE_POLICY', conditionsPreservedInSource=True,
                                  officialPointsInferred=False, spanKeys=[s['spanKey'] for s in spans]))
            p['sourcePolicy'] = dict(policy, kind='SCORING_POLICY', reviewRequired=True, officialPointsInferred=False,
                                     rules=[*policy.get('rules', []), *rules])
            resolved.add(p['itemKey'])
    return resolved
