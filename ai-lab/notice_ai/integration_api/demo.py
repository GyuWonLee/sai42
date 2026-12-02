"""Mechanical stand-ins for GMS responses, keyed to the exact promptUnits / stage-2 input of a new projection.

They exist only to drive the wiring end to end (prepare -> responses -> post-processing -> rerank -> relink).
They are NOT model output and say nothing about extraction quality: area choice is a keyword rule over unit text,
tree conditions copy the first characters of the selected source blocks. Every object carries
``_synthetic: true`` in ``usage`` and the harness labels the run SYNTHETIC_MECHANICAL.
"""
import json

from ..util import sha256_text

RULES = [("E", ("자격",)), ("V", ("평가", "배점")), ("S", ("제출",)), ("T", ("과업", "내용")), ("D", ("계약",))]


def model_response(payload, rid):
    return {"id": rid, "object": "response", "status": "completed", "model": "synthetic-not-gms",
            "output": [{"type": "message", "content": [{"type": "output_text",
                                                        "text": json.dumps(payload, ensure_ascii=False)}]}],
            "usage": {"input_tokens": 0, "output_tokens": 0, "_synthetic": True}}


def unit_texts(prompt_units, projection):
    text = {b["blockId"]: b["text"] for b in projection["blocks"]}
    return {u["n"]: "\n".join(text[b] for b in u["blockIds"]) for u in prompt_units}


def stage1_payload(prompt_units, projection, table_area="V"):
    """O = unit 0; each other area = first unit whose text has the area keyword (none found -> not selected).
    table_area: also select the first unit holding a TABLE_CELL block under that area, so the table path is
    exercised end to end."""
    texts = unit_texts(prompt_units, projection)
    items, rule = [["O", 0, 0]], {"O": "unit 0"}
    for area, words in RULES:
        n = next((n for n in sorted(texts) if any(w in texts[n] for w in words)), None)
        if n is not None:
            items.append([area, n, n])
            rule[area] = f"first unit containing {words}"
    cells = {b["blockId"] for b in projection["blocks"] if b.get("kind") == "TABLE_CELL"}
    n = next((u["n"] for u in prompt_units if cells & set(u["blockIds"])), None)
    if table_area and n is not None and [table_area, n, n] not in items:
        items.append([table_area, n, n])
        rule[f"{table_area}#table"] = "first unit holding a TABLE_CELL block"
    return {"items": items, "review": []}, rule


def stage2_payload(postprocess_result, max_conditions=3):
    """AND root over up to three CONDITION nodes, one per eligibility evidence block sent to stage 2."""
    pool = postprocess_result["evidence"]
    blocks = []
    for it in postprocess_result["items"]:
        if it["area"] in ("E", "ELIGIBILITY"):
            for k in it.get("evidenceKeys") or []:
                if pool[k]["blockId"] not in [b for b, _ in blocks]:
                    blocks.append((pool[k]["blockId"], pool[k]["quote"]))
    blocks = blocks[:max_conditions]
    children = [f"n{i}" for i in range(2, len(blocks) + 2)]
    nodes = [{"id": "n1", "kind": "LOGICAL", "op": "AND", "children": children, "appliesWhen": None,
              "subjectRole": "ANY", "ruleType": None, "condition": None, "referenceTime": None,
              "sourceBlockIds": [], "reviewRequired": False}]
    for cid, (bid, quote) in zip(children, blocks):
        nodes.append({"id": cid, "kind": "CONDITION", "op": None, "children": [], "appliesWhen": None,
                      "subjectRole": "ANY", "ruleType": "PARTICIPATION_ELIGIBILITY",
                      "condition": quote[:40], "referenceTime": None, "sourceBlockIds": [bid],
                      "reviewRequired": True})
    overview = [it["unitRange"][0] for it in postprocess_result["items"] if it["area"] in ("O", "OVERVIEW")][:1]
    return {"nodes": nodes, "rootId": "n1", "summary": {"text": "합성 요약(모델 출력 아님)", "sourceUnitIds": overview},
            "issues": []}


def queries_from_tree(postprocess_result, limit=3):
    """Rerank queries from the eligibility tree conditions (synthetic) with their source evidence keys."""
    tree = (postprocess_result.get("eligibilityTree") or {}).get("tree") or {}
    out = []
    for node in tree.get("nodes", []):
        if node.get("kind") == "CONDITION" and node.get("condition"):
            out.append({"queryId": f"q-{node['id']}", "text": node["condition"],
                        "textSha256": sha256_text(node["condition"])})
    return out[:limit]
