"""Stage 2: only selected eligibility blocks + overview go to the model for a condition tree and summary.

Validation never trusts the model for facts: numbers and reference times must
appear in the cited source, conditional groups must not read as mandatory for
every bidder, and nothing here decides whether a company is eligible.
"""
import json
import re
from collections import OrderedDict

from . import MODEL
from .prompts import STAGE2_MAX_OUTPUT, response_request

SUBJECT_ROLES = {"ANY", "LEAD_ORGANIZATION", "PARTICIPANT_ORGANIZATION", "CONSORTIUM", "UNKNOWN"}
CONDITIONAL = re.compile(r"(시|경우|때)$|경우에|에 한하여|에 한해|시에는")
FULL_DATE = re.compile(r"(\d{4})\s*[.\-년]\s*(\d{1,2})\s*[.\-월]\s*(\d{1,2})")
SUMMARY_MAX = 100


def eligibility_blocks(restored):
    """Unique E evidence blocks in first-seen order (same construction as 080)."""
    blocks = OrderedDict()
    for item in restored["items"]:
        if item["area"] == "E":
            for s in item["evidence"]["spans"]:
                blocks[s["blockId"]] = s
    return blocks


CLAUSE_MARKER = re.compile(r"^\s*([ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ]\.?|\d{1,2}[.)]|[가-하]\.)\s*")
# Words that carry exceptions, subjects, reference times or limits. Clauses differing in any of them stay apart.
GUARD_WORDS = ["경우", "제외", "단,", "다만", "예외", "불인정", "인정되지", "대표사", "구성원", "공동수급", "하도급", "전원",
               "각각", "마감일", "공고일", "기준", "이내", "이상", "이하", "미만", "초과", "전일", "당일", "유효기간", "까지",
               "부터", "또는", "및", "아니", "않", "없", "불허", "불가", "금지", "대기업", "중소", "본사", "지사"]
MERGE_MIN_SIMILARITY = 0.85


def _clauses(blocks):
    """Consecutive blocks of one document, split where a line starts with a list/heading marker."""
    out = []
    for key, b in blocks.items():
        doc = b["documentId"]
        if not out or out[-1]["documentId"] != doc or CLAUSE_MARKER.match(b["quote"]):
            out.append({"documentId": doc, "blockIds": [], "text": ""})
        out[-1]["blockIds"].append(key)
        out[-1]["text"] += "\n" + b["quote"]
    return out


def _norm(text):
    body = CLAUSE_MARKER.sub("", text.strip(), count=1)
    return re.sub(r"[\s()\[\]「」『』,.·:;'\"“”‘’]", "", body)


def _grams(text, n=4):
    return {text[i:i + n] for i in range(max(len(text) - n + 1, 1))}


def equivalence(a, b):
    """(equivalent?, reasons). Same digits, same guard words, and near-identical wording both ways."""
    na, nb = _norm(a), _norm(b)
    reasons = []
    if sorted(_digits(na)) != sorted(_digits(nb)):
        reasons.append("DIGITS_DIFFER")
    sqa, sqb = re.sub(r"\s+", "", a), re.sub(r"\s+", "", b)  # PDF line breaks split words
    ga = {w for w in GUARD_WORDS if w in sqa}
    gb = {w for w in GUARD_WORDS if w in sqb}
    if ga != gb:
        reasons.append(f"GUARD_WORDS_DIFFER:{sorted(ga ^ gb)}")
    sa, sb = _grams(na), _grams(nb)
    sim = min(len(sa & sb) / len(sa), len(sa & sb) / len(sb)) if sa and sb else 0.0
    if sim < MERGE_MIN_SIMILARITY:
        reasons.append(f"WORDING_DIFFERS:{sim:.2f}")
    return not reasons, reasons, round(sim, 3)


def merge_equivalent(blocks):
    """Drop clauses of a later document that repeat a clause already sent; keep every source.

    Returns (blocks to send, merge records). Nothing is merged when digits, exception /
    subject / reference-time words or wording differ; those near-duplicates are recorded.
    """
    clauses = _clauses(blocks)
    first_doc = clauses[0]["documentId"] if clauses else None
    canonical = [c for c in clauses if c["documentId"] == first_doc]
    drop, records = set(), []
    for c in clauses:
        if c["documentId"] == first_doc:
            continue
        best = None
        for k in canonical:
            ok, reasons, sim = equivalence(k["text"], c["text"])
            if best is None or sim > best[2]:
                best = (k, ok, sim, reasons)
        if best and best[1]:
            drop.update(c["blockIds"])
            records.append({"status": "MERGED", "documentId": c["documentId"], "mergedBlockIds": c["blockIds"],
                            "intoBlockIds": best[0]["blockIds"], "similarity": best[2]})
        elif best and best[2] >= 0.6:
            records.append({"status": "KEPT_NEAR_DUPLICATE", "documentId": c["documentId"], "blockIds": c["blockIds"],
                            "nearestBlockIds": best[0]["blockIds"], "similarity": best[2], "reasons": best[3]})
    kept = OrderedDict((k, v) for k, v in blocks.items() if k not in drop)
    return kept, records


def attach_equivalent_sources(tree_doc, all_blocks, records):
    """Nodes citing a kept clause also list the merged duplicate's own source blocks."""
    tree = (tree_doc or {}).get("tree")
    if not tree:
        return
    merged = [r for r in records if r["status"] == "MERGED"]
    for n in tree["nodes"]:
        extra = []
        for r in merged:
            if set(n["sourceBlockIds"]) & set(r["intoBlockIds"]):
                extra.extend(all_blocks[i] for i in r["mergedBlockIds"] if i in all_blocks)
        if extra:
            n["equivalentSources"] = extra


def build_request(title, overview, blocks, instructions, max_output=STAGE2_MAX_OUTPUT):
    text = ("Return JSON.\n사업명: " + title + "\n사업개요:\n"
            + "\n".join(f"[U{u['n']}] {u['text']}" for u in overview)
            + "\n참가자격 원문:\n" + "\n".join(f"[{k}] {b['quote']}" for k, b in blocks.items()))
    return response_request(MODEL, instructions, text, max_output)


def _digits(text):
    return re.findall(r"\d+", (text or "").replace(",", ""))


def _source_digits(text):
    return re.sub(r"[\s,]", "", text)


def _legacy_role(subject):
    subject = subject or ""
    if "공동수급" in subject:
        return "CONSORTIUM"
    if "대표" in subject:
        return "LEAD_ORGANIZATION"
    if "구성원" in subject:
        return "PARTICIPANT_ORGANIZATION"
    return "ANY"


def validate_tree(data, blocks):
    nodes = data.get("nodes")
    errors, issues = [], []
    for t in data.get("issues") or []:  # v2: strings; v3: {"code","nodeIds","text"}
        if isinstance(t, str):
            issues.append({"source": "MODEL", "text": t, "status": "OPEN"})
        elif isinstance(t, dict) and isinstance(t.get("text"), str):
            issues.append({"source": "MODEL", "code": t.get("code"), "nodeIds": t.get("nodeIds") or [],
                           "text": t["text"], "status": "OPEN"})
    if not isinstance(nodes, list) or not nodes:
        return None, ["MISSING_NODES"], issues
    by_id = {}
    for n in nodes:
        if not isinstance(n, dict) or not isinstance(n.get("id"), str):
            errors.append("INVALID_NODE")
            continue
        if n["id"] in by_id:
            errors.append(f"DUPLICATE_NODE_ID:{n['id']}")
        by_id[n["id"]] = n
    root = data.get("rootId")
    if root not in by_id:
        errors.append("MISSING_ROOT")

    out = {}
    for nid, n in by_id.items():
        kind, op, children = n.get("kind"), n.get("op"), n.get("children") or []
        node_issues = []
        if kind == "CONDITION" and (op is not None or children):
            errors.append(f"INVALID_LEAF:{nid}")
        if kind == "LOGICAL" and (op not in ("AND", "OR", "NOT") or not children):
            errors.append(f"INVALID_LOGIC:{nid}")
        if kind not in ("LOGICAL", "CONDITION"):
            errors.append(f"UNKNOWN_KIND:{nid}")
        if op == "NOT" and len(children) != 1:
            errors.append(f"NOT_ARITY:{nid}")
        if op == "OR" and len(children) < 2:
            node_issues.append("OR_WITH_SINGLE_ALTERNATIVE")
        for c in children:
            if c not in by_id:
                errors.append(f"UNKNOWN_CHILD:{nid}->{c}")
        source_ids = n.get("sourceBlockIds") or []
        bad = [i for i in source_ids if i not in blocks]
        if bad:
            errors.append(f"SOURCE_NOT_SENT:{nid}:{bad[:3]}")
        cited = "\n".join(blocks[i]["quote"] for i in source_ids if i in blocks)
        if kind == "CONDITION" and not source_ids:
            node_issues.append("NO_SOURCE_EVIDENCE")
        missing = [d for d in _digits(n.get("condition")) if d not in _source_digits(cited)]
        if missing:
            node_issues.append(f"NUMBER_NOT_IN_SOURCE:{missing}")

        ref, rejected, basis = n.get("referenceTime"), None, None
        if ref:
            if not cited or any(d not in _source_digits(cited) for d in _digits(ref)):
                rejected, ref = ref, None
                node_issues.append("REFERENCE_TIME_NOT_IN_SOURCE")
            else:
                m = FULL_DATE.search(ref)
                if m:  # an explicit calendar date in the source; relative times stay text only
                    basis = f"{int(m.group(1)):04d}-{int(m.group(2)):02d}-{int(m.group(3)):02d}"

        if "appliesWhen" in n or "subjectRole" in n:
            applies = n.get("appliesWhen") or None
            role = n.get("subjectRole") if n.get("subjectRole") in SUBJECT_ROLES else "UNKNOWN"
            if n.get("subjectRole") not in SUBJECT_ROLES:
                node_issues.append("INVALID_SUBJECT_ROLE")
            role_source, scope_source = "MODEL", "MODEL" if applies else None
        else:  # legacy-080 schema: free-text subject only
            subject = (n.get("subject") or "").strip()
            applies = subject if CONDITIONAL.search(subject) else None
            role, role_source = _legacy_role(subject), "HEURISTIC_FROM_SUBJECT_TEXT"
            scope_source = "HEURISTIC_FROM_SUBJECT_TEXT" if applies else None
            if applies:
                node_issues.append("CONDITIONAL_APPLICATION_NOT_EXPLICIT")
        out[nid] = {
            "id": nid, "kind": kind, "op": op, "children": list(children),
            "condition": n.get("condition"), "subjectRole": role, "subjectRoleSource": role_source,
            "appliesWhen": applies, "appliesWhenSource": scope_source,
            "referenceTime": ref, "rejectedReferenceTime": rejected, "basisDate": basis,
            "sourceBlockIds": [i for i in source_ids if i in blocks],
            "evidence": [blocks[i] for i in source_ids if i in blocks],
            "modelReviewRequired": bool(n.get("reviewRequired")),
            "modelRuleType": n.get("ruleType"),
            "issues": node_issues,
        }

    # Cycles / reachability, then inherited applicability along the root path.
    visiting, visited = set(), set()

    def visit(i, inherited):
        if i in visiting:
            errors.append(f"CYCLE:{i}")
            return
        if i in visited or i not in out:
            return
        visiting.add(i)
        node = out[i]
        effective = node["appliesWhen"] or inherited
        node["effectiveAppliesWhen"] = effective
        node["applicationScope"] = ("ALL" if not effective else "CONSORTIUM" if "공동" in effective else "UNKNOWN")
        if node["subjectRole"] == "CONSORTIUM" and not effective:
            node["issues"].append("CONSORTIUM_RULE_WITHOUT_APPLICABILITY")
        for c in node["children"]:
            visit(c, effective)
        visiting.discard(i)
        visited.add(i)

    if root in out:
        visit(root, None)
    if set(out) - visited:
        errors.append(f"UNREACHABLE:{sorted(set(out) - visited)}")
    for node in out.values():
        node["reviewRequired"] = bool(node["modelReviewRequired"] or node["issues"])
    return {"rootId": root, "nodes": list(out.values())}, errors, issues


def validate_summary(data, overview):
    summary = data.get("summary") if isinstance(data.get("summary"), dict) else {}
    text = (summary.get("text") or "").strip()
    units = {u["n"]: u for u in overview}
    if not overview:
        return {"status": "NOT_GENERATED", "reason": "NO_OVERVIEW_SELECTED", "text": None}
    if not text:
        return {"status": "NOT_GENERATED", "reason": "EMPTY_MODEL_SUMMARY", "text": None}
    refs = summary.get("sourceUnitIds") or []
    problems = []
    if len(text) > SUMMARY_MAX:
        problems.append("TOO_LONG")
    if not refs or any(r not in units for r in refs):
        problems.append("INVALID_SOURCE_UNITS")
    source = _source_digits("\n".join(u["text"] for u in overview))
    missing = [d for d in _digits(text) if d not in source]
    if missing:
        problems.append(f"NUMBER_NOT_IN_OVERVIEW:{missing}")
    return {
        "status": "INVALID" if problems else "AI_DRAFT",
        "reason": problems or None,
        "text": None if problems else text,
        "rejectedText": text if problems else None,
        "sourceUnitIds": refs,
        "sourceUnitKeys": [units[r]["unitKey"] for r in refs if r in units],
        "humanReview": "PENDING",
    }


def interpret(output_text, blocks, overview):
    data = json.loads(output_text)
    tree, errors, issues = (None, [], []) if not blocks else validate_tree(data, blocks)
    if not blocks:
        tree_status = "NOT_REQUESTED"
    elif errors:
        tree_status = "INVALID"
    else:
        tree_status = "REVIEW_REQUIRED"  # human review precedes any automatic use
    return {
        "eligibilityTree": {
            "status": tree_status,
            "tree": tree if not errors else None,
            "rejectedTree": tree if errors else None,
            "validationErrors": errors,
            "issues": issues,
            "nodeCount": len(tree["nodes"]) if tree else None,
            "humanReview": "PENDING",
            "adoptionStatus": "REVIEW_REQUIRED",
            "automaticEligibilityDecisionAllowed": False,
        },
        "summary": validate_summary(data, overview),
    }
