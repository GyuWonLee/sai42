"""Opt-in source expansion for stage2. Preserves the model response and exact source spans.

A heading selects a candidate section, never a qualification judgement. The model
still distinguishes registration procedures and conditional documents from eligibility.
"""
import copy
import re

from . import context, stage1, stage2


def expand(restored, source_map, documents, *, skip_false_headings=False):
    result = copy.deepcopy(restored)
    index, order = context.index_blocks(source_map, skip_false_headings=skip_false_headings)
    blocks = {b['blockId']: b for b in source_map['blocks']}
    docs = {d['documentId']: d for d in documents}
    covered = {s['blockId'] for i in result['items'] if i['area'] == 'E'
               for s in i['evidence']['spans']}
    units = source_map['units']
    for pos, bid in enumerate(order):
        info = index[bid]
        if info['headingLevel'] not in (0, 1) or context.category(info['text']) != context.ELIG:
            continue
        body = []
        for nxt in order[pos + 1:]:
            entry = index[nxt]
            if entry['documentId'] != info['documentId']:
                break
            if entry['headingLevel'] is not None and entry['headingLevel'] <= info['headingLevel']:
                break
            body.append(nxt)
        missing = [b for b in body if b not in covered and context._squash(index[b]['text'])]
        if not missing:
            continue
        # Include complete section context, including text already selected by stage1.
        # This keeps exceptions and line continuations together. No invented quote.
        spans = [stage1.span(blocks[b], docs[blocks[b]['documentId']], source_map.get('blockAliases', {}))
                 for b in body]
        selected = [u for u in units if set(u['blockIds']) & set(body)]
        if not selected:
            continue
        key = 'E-source-' + str(pos)
        result['items'].append(dict(itemKey=key, area='E', selectionIndex=None,
            unitRange=[selected[0]['n'], selected[-1]['n']], unitKeys=[u['unitKey'] for u in selected],
            documentId=info['documentId'], evidence={'kind': 'RANGE', 'spans': spans},
            text='\n'.join(s['quote'] for s in spans), status='AI_CANDIDATE',
            selectionSource='LOCAL_ELIGIBILITY_SECTION', reviewRequired=True, overlaps=[]))
        covered.update(body)
    return result


# exclusion-clause-2 only: circled numbers/letters and parenthesised markers that start a new list item.
_EXTRA_MARKER = re.compile(r'^\s*(?:[①-⑳㉠-㉻]|\(\s*(?:\d{1,2}|[가-하])\s*\)|[가-하]\))')


# exclusion-clause-3 only: a lead-in ("다음 중 어느 하나에 해당하는 자는 … 없음") whose listed items follow.
_LEAD_IN = re.compile(r'다음(?:중)?(?:어느하나|각호|각목|의어느|사항)')
_TERMS = ('참가자격이없', '참가할수없', '참여할수없')


def check_exclusion_evidence(tree_doc, blocks, source_map=None, *, circled_markers=False, lead_in_and_tail=False,
                             as_open_issue=False):
    """Explicit disqualification clauses must have leaf evidence, not just selected input.

    This is a conservative omission guard, not semantic completeness or human review.
    circled_markers (exclusion-clause-2) also splits clauses at ①/㉠/(1)/가) items.
    lead_in_and_tail (exclusion-clause-3): only the blocks up to the sentence that excludes must be cited (a trailing
    pledge/procedure sentence is not the condition), and a lead-in is represented when its next item is cited.
    An empty tree or an uncited exclusion item still fails.
    as_open_issue (exclusion-clause-4): when the tree cites at least one condition, an uncited exclusion item is recorded
    as an OPEN local issue instead of a validation error, and the tree keeps its status.
    """
    nodes = (tree_doc.get('tree') or {}).get('nodes', [])
    cited = {b for n in nodes if n.get('kind') == 'CONDITION' for b in n.get('sourceBlockIds', [])}
    missing = []
    ordered = [b['blockId'] for b in source_map['blocks'] if b['blockId'] in blocks] if source_map else list(blocks)
    clauses = []
    for bid in ordered:
        block = blocks[bid]
        # PDF extraction may put control characters before list markers. Normalize
        # only for boundary detection; preserve the original evidence verbatim.
        boundary = re.sub(r'[\x00-\x1f]', ' ', block['quote'])
        start = (stage2.CLAUSE_MARKER.match(boundary) or re.match(r'^\s*[○●◦•◐※*\-]', boundary)
                 or (circled_markers and _EXTRA_MARKER.match(boundary)))
        if not clauses or clauses[-1]['documentId'] != block['documentId'] or start:
            clauses.append({'documentId': block['documentId'], 'blockIds': [], 'text': ''})
        clauses[-1]['blockIds'].append(bid)
        clauses[-1]['text'] += '\n' + block['quote']
    for i, clause in enumerate(clauses):
        text = re.sub(r'[\s\x00-\x1f]', '', clause['text'])
        if any(term in text for term in _TERMS):
            ids = clause['blockIds']
            if lead_in_and_tail:
                nxt = clauses[i + 1] if i + 1 < len(clauses) else None
                if (_LEAD_IN.search(text) and nxt and nxt['documentId'] == clause['documentId']
                        and set(nxt['blockIds']) & cited):
                    continue
                seen = ''
                for k, b in enumerate(ids):
                    seen += re.sub(r'[\s\x00-\x1f]', '', blocks[b]['quote'])
                    if any(term in seen for term in _TERMS):
                        ids = ids[:k + 1]
                        break
            meaningful = {b for b in ids if re.search(r'[가-힣]', blocks[b]['quote'])}
            if not meaningful <= cited:
                missing.extend(sorted(meaningful - cited))
    if missing and as_open_issue and cited:
        # exclusion-clause-4: a tree that cites conditions stays usable; the uncited clause is an OPEN review issue
        # (not a validation error), so the tree is adopted with the gap recorded instead of being thrown away.
        issue = {'code': 'EXCLUSION_CLAUSE_NOT_REPRESENTED', 'status': 'OPEN', 'source': 'LOCAL_RULE',
                 'blockIds': sorted(set(missing)),
                 'text': '참가 불가 조항 원문이 자격 조건 노드에 인용되지 않음. 그 조항은 판정에서 빠질 수 있어 원문 확인 필요'}
        tree_doc.setdefault('localIssues', []).append(issue)
        if isinstance(tree_doc.get('issueCheck'), dict):
            tree_doc['issueCheck']['localOpenIssues'] = len(tree_doc['localIssues'])
    elif missing:
        tree_doc.setdefault('validationErrors', []).append({'code': 'EXCLUSION_CLAUSE_NOT_REPRESENTED',
                                                           'blockIds': sorted(set(missing))})
        tree_doc['status'] = 'INVALID'
    return missing
