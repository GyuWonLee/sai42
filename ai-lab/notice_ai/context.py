"""Local section context: heading paths, area corrections, section coverage, bid submission lists.

All of this is deterministic and runs on stored responses too. It never calls the model.

- Every block gets the heading path above it (Roman / "1." / "가." / 【별지】 markers) and a
  context: BID_SUBMISSION (before the contract), ELIGIBILITY, EVALUATION, PERFORMANCE
  (after the contract), OVERVIEW or UNKNOWN. The deepest heading that matches decides,
  so "제출" inside a contract clause stays PERFORMANCE and a list under "제출서류" stays BID.
- Model ranges whose spans sit under a context that contradicts the area are split:
  D/T spans under a bid-submission heading move to S, S spans under a performance
  heading move to D. Eligibility and evaluation ranges are not split or moved. Spans of
  theirs that sit under another context and that another model item of the matching area
  already holds are trimmed (TRIMMED_COVERED_ELSEWHERE); nothing leaves the notice, and
  the rest stays flagged. Stage 2 and the points parser read the model's own items, so
  this changes neither their input nor a cache key.
  The model's area is kept as modelArea; moved parts are LOCAL_CONTEXT_RULE candidates.
- Bid-submission, eligibility and evaluation sections that no item covers are reported.
  "No item" is a hint for review, not proof of absence.
- Numbered bid-submission lists are parsed line by line per document and compared
  across documents; differences are SOURCE_DIFFERENCE issues, not resolved here.
"""
import re

from .segment import is_page_number

CONTEXT_VERSION = "context-0.4"

BID = "BID_SUBMISSION"
ELIG = "ELIGIBILITY"
EVAL = "EVALUATION"
PERF = "PERFORMANCE"
OVERVIEW = "OVERVIEW"
UNKNOWN = "UNKNOWN"

# Checked against heading text with spaces removed, in this order.
CATEGORY_WORDS = [
    (BID, ["제출서류", "구비서류", "제출기간", "제출장소", "제출방법", "입찰제안서제출", "제안서제출", "제안서작성",
           "작성요령", "작성지침", "제안서의효력", "유의사항", "제안서목차", "제안설명회", "프리젠테이션", "프레젠테이션",
           "입찰일정", "입찰개요", "별지"]),
    (ELIG, ["참가자격", "참여자격", "신청자격", "지원자격", "공동수급", "하도급", "참여제한"]),
    (EVAL, ["평가방법", "평가기준", "평가항목", "배점", "협상적격자", "경영상태평가", "사업수행실적", "낙찰자"]),
    (PERF, ["계약조건", "계약특수조건", "산출물", "검사", "검수", "하자", "과업수행", "추진일정", "요구사항", "과업범위",
            "보고", "착수", "기밀", "보안"]),
    (OVERVIEW, ["사업개요", "과업개요", "사업목적", "과업목적", "추진배경", "기대효과", "추진목표"]),
]

# Areas whose spans may sit under each context. UNKNOWN is always allowed.
ALLOWED = {
    "S": {BID},
    "D": {PERF},
    "T": {PERF, OVERVIEW},
    "E": {ELIG},
    "V": {EVAL},
}
MOVE_TO = {("D", BID): "S", ("T", BID): "S", ("S", PERF): "D"}
FLAG_ONLY_AREAS = {"E", "V"}
# Areas whose item may hold text of each context; "O" is the overview item.
CONTEXT_OWNERS = {BID: {"S"}, ELIG: {"E"}, EVAL: {"V"}, PERF: {"D", "T"}, OVERVIEW: {"O", "T"}}
COVERAGE_AREA = {BID: "S", ELIG: "E", EVAL: "V"}

ROMAN = re.compile(r"^[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ]\s*\S")
FORM = re.compile(r"^【\s*별지")
NUMBERED = re.compile(r"^\d{1,2}\.\s*\S")
LETTERED = re.compile(r"^[가-하]\.\s*\S")
LIST_ITEM = re.compile(r"^(\d{1,2})\)\s*(.+)$", re.S)
COPIES = re.compile(r"(각\s*)?\d+\s*(부|개|매|장)")
FORM_REF = re.compile(r"별지\s*제?\s*\d+\s*호")
CONDITIONAL_PAREN = re.compile(r"\(([^()]*?(?:시|경우|때))\)")
EQUIVALENT_MIN = 0.85


def _squash(text):
    return re.sub(r"\s+", "", text or "")


def heading_title(text):
    """'가. 제출기간 : 2026...' -> '가. 제출기간'. Long marker sentences are list content, not titles."""
    t = (text or "").strip()
    head = t.split(":", 1)[0].strip() if ":" in t[:20] else t
    return head


def heading_level(text):
    t = (text or "").strip()
    if FORM.match(t) or ROMAN.match(t):
        return 0
    title = heading_title(t)
    if NUMBERED.match(t) and len(title) <= 45:
        return 1
    if LETTERED.match(t) and len(title) <= 30:
        return 2
    return None


ROMAN_DIGITS = "ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ"
LETTERS = "가나다라마바사아자차카타파하"


def heading_marker(text):
    """(number, style) of a heading marker: 'Ⅳ 제안서' -> (4, 'R '), 'Ⅴ. 프로젝트' -> (5, 'R.'), '3. 유의' -> (3, 'N.')."""
    t = (text or "").strip()
    if FORM.match(t):
        return None, "FORM"
    if t[:1] in ROMAN_DIGITS:
        return ROMAN_DIGITS.index(t[0]) + 1, "R." if t[1:2] == "." else "R "
    m = re.match(r"(\d{1,2})\.", t)
    if m:
        return int(m.group(1)), "N."
    if t[:1] in LETTERS and t[1:2] == ".":
        return LETTERS.index(t[0]) + 1, "L."
    return None, None


def category(heading_text):
    s = _squash(heading_text)
    for cat, words in CATEGORY_WORDS:
        if any(w in s for w in words):
            return cat
    return None


# Leader characters of a table-of-contents row, possibly spaced ("· · · ·"), then a page number.
TOC_LEADER = r"(?:[·…‥⋯․ㆍ.]\s*){3,}"
TOC_LINE = re.compile(TOC_LEADER + r"\d{1,3}\s*$|\t\s*\d{1,3}\s*$")
# Only a full yy.mm.dd date ("26.11.19.(목)"); "3. 3개년 실적" or "2. 2026년 일정" stay real headings.
DATE_MARKER = re.compile(r"^\d{1,2}\.\s?\d{1,2}\.\s?\d{1,2}(?:\.|\s|\(|$)")


def false_heading(text):
    """Table-of-contents rows ('Ⅳ 입찰 참가자격 ······ 32') and dates ('26.11.19.(목) …') are not section titles."""
    t = (text or "").strip()
    return bool(TOC_LINE.search(t) or re.search(TOC_LEADER + r"\s*$", t) or DATE_MARKER.match(t))


def index_blocks(source_map, *, skip_false_headings=False):
    """blockId -> {path, context, contextHeading, heading(level) if the block is itself a heading}.

    A marker line counts as a heading only if it continues the numbering of real headings
    under the same parent and uses the same marker style that level already uses in the
    document. Rows of a table of contents restart the numbering ('1.' after '4.') or switch
    style ('Ⅴ.' where real headings are 'Ⅳ '), so they stay body text of their section.
    """
    out, order = {}, []
    stacks, styles, rejected = {}, {}, {}
    for b in source_map["blocks"]:
        if is_page_number(b):
            continue
        doc = b["documentId"]
        stack = stacks.setdefault(doc, [])
        level = heading_level(b["text"])
        if skip_false_headings and level is not None and false_heading(b["text"]):
            level = None
        number, style = heading_marker(b["text"]) if level is not None else (None, None)
        if level is not None and style != "FORM":
            known = styles.setdefault(doc, {}).setdefault(level, style)
            siblings = [h for h in stack if h["level"] == level]
            last = siblings[-1]["number"] if siblings else None
            if known != style or (last is not None and number is not None and number <= last):
                rejected[b["blockId"]] = "STYLE_MISMATCH" if known != style else "NUMBERING_RESTART"
                level = None
        if level is not None:
            while stack and stack[-1]["level"] >= level:
                stack.pop()
            stack.append({"level": level, "blockId": b["blockId"], "text": heading_title(b["text"])[:60],
                          "number": number})
        context, decided_by = UNKNOWN, None
        for h in reversed(stack):
            cat = category(h["text"])
            if cat:
                context, decided_by = cat, h["blockId"]
                break
        out[b["blockId"]] = {"path": [h["text"] for h in stack], "pathBlockIds": [h["blockId"] for h in stack],
                             "context": context, "contextHeading": decided_by, "headingLevel": level,
                             "documentId": b["documentId"], "text": b["text"]}
        order.append(b["blockId"])
    return out, order


def _covered_ids(items, area=None):
    ids = set()
    for i in items:
        if area and i["area"] != area:
            continue
        for s in i["evidence"]["spans"]:
            ids.add(s["blockId"])
            ids.update(a["blockId"] for a in s.get("alsoAppearsAt") or [])
    return ids


def _runs(spans, ctx_of):
    runs = []
    for s in spans:
        ctx = ctx_of(s)
        if runs and runs[-1][0] == ctx:
            runs[-1][1].append(s)
        else:
            runs.append([ctx, [s]])
    return runs


def classify(restored, source_map, *, skip_false_headings=False):
    """Return (classified items, corrections). The model's own items are not modified."""
    idx, _ = index_blocks(source_map, skip_false_headings=skip_false_headings)

    def ctx_of(s):
        return idx.get(s["blockId"], {}).get("context", UNKNOWN)

    items, corrections, moved = [], [], {}
    for item in restored["items"]:
        area = item["area"]
        allowed = ALLOWED.get(area)
        if not allowed:
            items.append(dict(item, modelArea=area, areaSource="MODEL"))
            continue
        bad = [s for s in item["evidence"]["spans"] if ctx_of(s) not in allowed | {UNKNOWN}]
        if not bad:
            items.append(dict(item, modelArea=area, areaSource="MODEL"))
            continue
        finding = {"itemKey": item["itemKey"], "modelArea": area,
                   "conflicts": [{"context": c, "blockIds": [s["blockId"] for s in ss],
                                  "heading": idx[ss[0]["blockId"]]["path"][-1:] if ss[0]["blockId"] in idx else []}
                                 for c, ss in _runs(bad, ctx_of)]}
        if area in FLAG_ONLY_AREAS:
            others = [i for i in restored["items"] if i["itemKey"] != item["itemKey"]]

            def holder(s):
                owners = CONTEXT_OWNERS.get(ctx_of(s), set())
                return next((i["itemKey"] for i in others if i["area"] in owners
                             and s["blockId"] in _covered_ids([i])), None)

            covered = {s["blockId"]: holder(s) for s in bad if holder(s)}
            keep = [s for s in item["evidence"]["spans"] if s["blockId"] not in covered]
            if covered and keep:
                finding["action"] = "TRIMMED_COVERED_ELSEWHERE"
                finding["trimmed"] = [{"blockId": b, "coveredBy": k} for b, k in covered.items()]
                left = [s for s in keep if s in bad]
                if left:
                    finding["flaggedKept"] = [s["blockId"] for s in left]
                corrections.append(finding)
                items.append(dict(item, evidence=dict(item["evidence"], spans=keep),
                                  text="\n".join(s["quote"] for s in keep), modelArea=area,
                                  areaSource="LOCAL_CONTEXT_RULE_TRIMMED", reviewRequired=True,
                                  contextConflicts=finding["conflicts"]))
                continue
            finding["action"] = "FLAGGED_ONLY"
            corrections.append(finding)
            items.append(dict(item, modelArea=area, areaSource="MODEL", reviewRequired=True,
                              contextConflicts=finding["conflicts"]))
            continue
        keep = [s for s in item["evidence"]["spans"] if s not in bad or (area, ctx_of(s)) not in MOVE_TO]
        finding["action"] = "SPLIT"
        finding["kept"] = [s["blockId"] for s in keep]
        finding["moved"] = []
        for ctx, ss in _runs([s for s in bad if (area, ctx_of(s)) in MOVE_TO], ctx_of):
            target = MOVE_TO[(area, ctx)]
            moved.setdefault(target, []).append((item, ss))
            finding["moved"].append({"toArea": target, "blockIds": [s["blockId"] for s in ss]})
        trimmed = [s for s in keep if ctx_of(s) not in allowed | {UNKNOWN}]
        if trimmed:  # e.g. eligibility text inside an S range: kept but flagged
            finding["flaggedKept"] = [s["blockId"] for s in trimmed]
        corrections.append(finding)
        if keep:
            items.append(dict(item, evidence=dict(item["evidence"], spans=keep),
                              text="\n".join(s["quote"] for s in keep), modelArea=area,
                              areaSource="LOCAL_CONTEXT_RULE_TRIMMED", reviewRequired=True))

    for target, parts in moved.items():
        for origin, spans in parts:
            already = _covered_ids([i for i in items if i["area"] == target])
            if all(s["blockId"] in already for s in spans):
                for c in corrections:
                    if c["itemKey"] == origin["itemKey"]:
                        for m in c["moved"]:
                            if m["blockIds"] == [s["blockId"] for s in spans]:
                                m["coveredByExisting"] = True
                continue
            items.append({
                "itemKey": f"{target}-from-{origin['itemKey']}", "area": target, "modelArea": origin["area"],
                "areaSource": "LOCAL_CONTEXT_RULE", "derivedFrom": origin["itemKey"],
                "selectionIndex": origin["selectionIndex"], "unitRange": origin["unitRange"],
                "unitKeys": origin["unitKeys"], "documentId": origin["documentId"],
                "evidence": {"kind": "RANGE" if len(spans) > 1 else "BLOCK", "spans": spans},
                "text": "\n".join(s["quote"] for s in spans), "status": "AI_CANDIDATE",
                "reviewRequired": True, "overlaps": [],
            })

    # S ranges that start with eligibility text already selected as E: drop those spans from S.
    e_ids = _covered_ids([i for i in items if i["area"] == "E"])
    for item in items:
        if item["area"] != "S":
            continue
        spans = item["evidence"]["spans"]
        lead = 0
        while lead < len(spans) and ctx_of(spans[lead]) == ELIG and spans[lead]["blockId"] in e_ids:
            lead += 1
        if lead and lead < len(spans):
            corrections.append({"itemKey": item["itemKey"], "modelArea": item["modelArea"], "action": "TRIMMED_LEADING_ELIGIBILITY",
                                "blockIds": [s["blockId"] for s in spans[:lead]], "coveredByArea": "E"})
            item["evidence"] = dict(item["evidence"], spans=spans[lead:])
            item["text"] = "\n".join(s["quote"] for s in spans[lead:])
            item["reviewRequired"] = True
            if item["areaSource"] == "MODEL":
                item["areaSource"] = "LOCAL_CONTEXT_RULE_TRIMMED"
    return complete_evaluation_continuations(items, source_map, corrections)


def complete_evaluation_continuations(items, source_map, corrections):
    """Retain selected award-procedure continuations under their original heading.

    This only links existing evidence, never invents text or marks a missing
    source as covered. Original area items and model selections remain intact.
    """
    import copy
    items, corrections = copy.deepcopy(items), list(corrections)
    idx, order = index_blocks(source_map)
    for pos, bid in enumerate(order):
        head = idx[bid]
        if head['headingLevel'] not in (0, 1) or '낙찰자결정방법' not in _squash(head['text']):
            continue
        body = []
        for nxt in order[pos + 1:]:
            entry = idx[nxt]
            if entry['documentId'] != head['documentId'] or (
                entry['headingLevel'] is not None and entry['headingLevel'] <= head['headingLevel']):
                break
            if _squash(entry['text']):
                body.append(nxt)
        covered = _covered_ids(items, 'V')
        # Require an actual evaluation selection in this section first.
        if not set(body) & covered:
            continue
        missing = [b for b in body if b not in covered]
        linked = []
        owners = []
        for block_id in missing:
            match = next(((i, s) for i in items for s in i['evidence']['spans']
                          if s['blockId'] == block_id and idx[block_id]['context'] == EVAL
                          and s['quote'] == idx[block_id]['text']), None)
            if match:
                item, span = match
                linked.append(copy.deepcopy(span))
                owners.append(item['itemKey'])
        if not linked:
            continue
        key = 'V-continuation-' + str(pos)
        source_item = next(i for i in items if i['itemKey'] == owners[0])
        items.append(dict(source_item, itemKey=key, area='V', modelArea=source_item.get('modelArea', source_item['area']),
            areaSource='LOCAL_EVALUATION_CONTINUATION', derivedFrom=owners[0],
            evidence={'kind': 'RANGE', 'spans': linked}, text='\n'.join(s['quote'] for s in linked),
            reviewRequired=True, overlaps=[]))
        corrections.append({'itemKey': key, 'modelArea': 'V', 'action': 'LINKED_EVALUATION_CONTINUATION',
                            'headingBlockId': bid, 'blockIds': [s['blockId'] for s in linked],
                            'sourceItemKeys': sorted(set(owners))})
    return items, corrections


def _ngrams(text, n=5):
    s = _squash(text)
    return {s[i:i + n] for i in range(max(len(s) - n + 1, 1))} if s else set()


def coverage(items, source_map, *, overview_is_not_submission=False, skip_false_headings=False):
    """Check bid-submission / eligibility / evaluation sections (level 0-1 headings) against items."""
    idx, order = index_blocks(source_map, skip_false_headings=skip_false_headings)
    sections = []
    for pos, bid in enumerate(order):
        info = idx[bid]
        if info["headingLevel"] not in (0, 1) or FORM.match(info["text"].strip()):
            continue
        cat = category(info["text"])
        if overview_is_not_submission:
            title = re.sub(r"[\s\x00-\x1f]", "", info["text"])
            title = re.sub(r"^\d{1,2}\.", "", title)
            if title == "입찰개요":
                # General procurement metadata is not a missing submission requirement.
                continue
        if cat not in COVERAGE_AREA:
            continue
        body = []
        for nxt in order[pos + 1:]:
            n = idx[nxt]
            if n["documentId"] != info["documentId"]:
                break
            if n["headingLevel"] is not None and n["headingLevel"] <= info["headingLevel"]:
                break
            body.append(nxt)
        sections.append((bid, info, cat, body))

    report, hints = [], []
    for bid, info, cat, body in sections:
        area = COVERAGE_AREA[cat]
        covered = _covered_ids([i for i in items if i["area"] == area])
        content = [b for b in body if _squash(idx[b]["text"])]
        if not content:
            continue
        missing = [b for b in content if b not in covered]
        entry = {"headingBlockId": bid, "heading": info["text"].strip()[:60], "documentId": info["documentId"],
                 "context": cat, "area": area, "blocks": len(content), "uncoveredBlocks": len(missing)}
        if not missing:
            entry["status"] = "COVERED"
        else:
            area_text = "\n".join(s["quote"] for i in items if i["area"] == area for s in i["evidence"]["spans"])
            grams = _ngrams("\n".join(idx[b]["text"] for b in missing))
            ratio = round(len(grams & _ngrams(area_text)) / len(grams), 3) if grams else 1.0
            entry["equivalentTextRatio"] = ratio
            if ratio >= EQUIVALENT_MIN:
                entry["status"] = "EQUIVALENT_TEXT_SELECTED_ELSEWHERE"
            else:
                entry["status"] = "NOT_SELECTED" if len(missing) == len(content) else "PARTIAL"
                entry["uncoveredBlockIds"] = missing[:40]
                hints.append({"area": area, "kind": "SECTION_NOT_SELECTED", "heading": entry["heading"],
                              "headingBlockId": bid, "status": entry["status"], "uncoveredBlocks": len(missing),
                              "equivalentTextRatio": ratio})
        report.append(entry)
    return report, hints


def _parse_item(no, text):
    t = re.sub(r"\s+", " ", text).strip()
    copies = [m.group(0) for m in COPIES.finditer(t)]
    when = [m.group(1).strip() for m in CONDITIONAL_PAREN.finditer(t)]
    form = FORM_REF.search(t)
    return {"no": no, "text": t, "copies": copies[-1] if copies else None, "appliesWhen": when[0] if when else None,
            "formRef": form.group(0) if form else None, "key": _squash(re.sub(r"\(.*?\)|\[.*?\]", "", t))[:10]}


def submission_lists(source_map):
    """Numbered lists under '제출서류/구비서류' headings, per document. Line-level, no model."""
    idx, order = index_blocks(source_map)
    lists = []
    for pos, bid in enumerate(order):
        info = idx[bid]
        s = _squash(info["text"])
        if info["headingLevel"] is None or not any(w in s for w in ("제출서류", "구비서류")):
            continue
        items, notes, current = [], [], None
        block_ids = []
        for nxt in order[pos + 1:]:
            n = idx[nxt]
            if n["documentId"] != info["documentId"]:
                break
            if n["headingLevel"] is not None and n["headingLevel"] <= info["headingLevel"]:
                break
            text = n["text"].strip()
            m = LIST_ITEM.match(text)
            if m:
                current = {"no": int(m.group(1)), "raw": m.group(2), "blockIds": [nxt]}
                items.append(current)
            elif text.startswith("※"):
                (current.setdefault("notes", []) if current else notes).append(text)
                if current:
                    current["blockIds"].append(nxt)
            elif current and n["headingLevel"] is None:
                current["raw"] += " " + text
                current["blockIds"].append(nxt)
            else:
                continue
            block_ids.append(nxt)
        if not items or any(set(block_ids) <= set(l["blockIds"]) for l in lists):
            continue  # nested headings ('6. 제출서류' > '다. 제출서류') hold the same list once
        parsed = []
        for it in items:
            p = _parse_item(it["no"], it["raw"])
            p["blockIds"] = it["blockIds"]
            if it.get("notes"):
                p["notes"] = it["notes"]
            parsed.append(p)
        lists.append({"documentId": info["documentId"], "headingBlockId": bid, "heading": info["text"].strip()[:60],
                      "context": info["context"], "items": parsed, "notes": notes, "blockIds": block_ids})
    return lists


def compare_submission_lists(lists):
    """Documents with identical lists form one group; each differing pair of groups is one issue."""
    groups = []
    for l in lists:
        sig = [_squash(x["text"]) for x in l["items"]]
        for g in groups:
            if g["sig"] == sig:
                g["documentIds"].append(l["documentId"])
                break
        else:
            groups.append({"sig": sig, "list": l, "documentIds": [l["documentId"]]})
    issues = []
    for i, ga in enumerate(groups):
        for gb in groups[i + 1:]:
            a, b = ga["list"], gb["list"]
            ka = {x["key"]: x for x in a["items"]}
            kb = {x["key"]: x for x in b["items"]}
            only_a = [ka[k] for k in ka if k not in kb]
            only_b = [kb[k] for k in kb if k not in ka]
            changed = [(ka[k], kb[k]) for k in ka if k in kb and _squash(ka[k]["text"]) != _squash(kb[k]["text"])]
            if only_a or only_b or changed:
                issues.append({
                    "code": "SOURCE_DIFFERENCE", "status": "OPEN", "source": "LOCAL_RULE",
                    "text": (f"제출서류 목록이 문서마다 다름: {'·'.join(ga['documentIds'])} {len(a['items'])}건, "
                             f"{'·'.join(gb['documentIds'])} {len(b['items'])}건"),
                    "onlyIn": {a["documentId"]: [x["text"] for x in only_a], b["documentId"]: [x["text"] for x in only_b]},
                    "changed": [{"a": x["text"], "b": y["text"]} for x, y in changed],
                    "blockIds": [x["blockIds"][0] for x in only_a + only_b] + [x["blockIds"][0] for x, _ in changed],
                })
    return issues


PROHIBITED_SUBCONTRACT = re.compile(r"하도급[^.。\n]{0,20}(불허|허용하지\s*않|불가|금지)")


def subcontract_conflicts(source_map, lists):
    """'하도급 불허' in the source while a bid list asks for a subcontracting document."""
    prohibit = [b for b in source_map["blocks"] if PROHIBITED_SUBCONTRACT.search(b["text"])]
    asks = [(l["documentId"], x) for l in lists for x in l["items"] if "하도급" in x["text"]]
    if not prohibit or not asks:
        return []
    return [{
        "code": "SOURCE_CONFLICT", "status": "OPEN", "source": "LOCAL_RULE",
        "text": "원문은 하도급을 허용하지 않는데 제출서류에 하도급 관련 서류가 있음",
        "blockIds": [b["blockId"] for b in prohibit[:3]] + [x["blockIds"][0] for _, x in asks],
        "detail": {"prohibition": [b["text"].strip()[:80] for b in prohibit[:3]],
                   "submissionItems": [f"{d}: {x['text']}" for d, x in asks]},
    }]
