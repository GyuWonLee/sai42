"""Stage 1: the model returns area codes with unit ranges; quotes and locations come from local source."""
import json

from . import MODEL
from .prompts import STAGE1_MAX_OUTPUT, response_request
from .util import sha256_text

# Words whose presence with zero selected items suggests an omission. A hint for review, not a metric.
OMISSION_HINTS = {
    "O": ["사업개요", "사업목적", "사업명"],
    "E": ["참가자격", "입찰참가자격", "참가 자격", "신청자격", "지원자격"],
    "T": ["과업내용", "과업 내용", "요구사항"],
    "V": ["배점", "평가항목"],
    "S": ["제출서류", "구비서류"],
    "D": ["산출물", "완료보고"],
}


class SelectionError(Exception):
    pass


def build_request(source_map, instructions):
    text = source_map["title"] + "\n" + "\n".join(f"[{u['n']}] {u['text']}" for u in source_map["units"])
    return response_request(MODEL, instructions, text, STAGE1_MAX_OUTPUT)


def span(block, doc, aliases):
    return {
        "spanKey": f"{block['blockId']}@{(doc['blocksSha256'] or '')[:12]}",
        "blockId": block["blockId"],
        "documentId": block["documentId"],
        "location": block["location"],
        "quote": block["text"],
        "quoteSha256": sha256_text(block["text"]),
        "alsoAppearsAt": aliases.get(block["blockId"], []),
    }


def interpret(output_text, source_map, documents, areas):
    try:
        data = json.loads(output_text)
    except json.JSONDecodeError as ex:
        raise SelectionError(f"INVALID_JSON: {ex}")
    rows = data.get("items")
    if not isinstance(rows, list):
        raise SelectionError("MISSING_ITEMS")
    review = {i for i in data.get("review", []) if isinstance(i, int)}
    units = source_map["units"]
    blocks = {b["blockId"]: b for b in source_map["blocks"]}
    docs = {d["documentId"]: d for d in documents}
    aliases = source_map.get("blockAliases", {})

    items, errors, duplicates, seen = [], [], [], {}
    for idx, row in enumerate(rows):
        if not isinstance(row, list) or len(row) != 3:
            errors.append({"index": idx, "area": None, "error": "INVALID_ROW"})
            continue
        area, start, end = row[0], row[1], row[2]
        if area not in areas:
            errors.append({"index": idx, "area": area if isinstance(area, str) else None, "error": "UNKNOWN_AREA"})
            continue
        if type(start) is not int or type(end) is not int or not 0 <= start <= end < len(units):
            errors.append({"index": idx, "area": area, "error": "INVALID_RANGE"})
            continue
        chosen = units[start:end + 1]
        if len({u["documentId"] for u in chosen}) != 1:
            errors.append({"index": idx, "area": area, "error": "CROSS_DOCUMENT_RANGE"})
            continue
        if (area, start, end) in seen:
            kept = seen[(area, start, end)]
            duplicates.append({"index": idx, "keptItemKey": kept["itemKey"]})
            kept["reviewRequired"] = kept["reviewRequired"] or idx in review
            continue
        spans = [span(blocks[i], docs[blocks[i]["documentId"]], aliases) for u in chosen for i in u["blockIds"]]
        item = {
            "itemKey": f"{area}-{idx}",
            "area": area,
            "selectionIndex": idx,
            "unitRange": [start, end],
            "unitKeys": [u["unitKey"] for u in chosen],
            "documentId": chosen[0]["documentId"],
            # Several blocks form one range of evidence; a sentence split across blocks stays together.
            "evidence": {"kind": "RANGE" if len(spans) > 1 else "BLOCK", "spans": spans},
            "text": "\n".join(s["quote"] for s in spans),
            "status": "AI_CANDIDATE",
            "reviewRequired": idx in review,
            "overlaps": [],
        }
        for other in items:
            if other["area"] == area and other["unitRange"][0] <= end and start <= other["unitRange"][1]:
                other["overlaps"].append(item["itemKey"])
                item["overlaps"].append(other["itemKey"])
        seen[(area, start, end)] = item
        items.append(item)

    hints = []
    for area in areas:
        if any(i["area"] == area for i in items):
            continue
        for word in OMISSION_HINTS.get(area, []):
            hit = [u["n"] for u in units if word in u["text"]]
            if hit:
                hints.append({"area": area, "keyword": word, "unitNs": hit[:5]})
                break
    return {
        "items": items,
        "validationErrors": errors,
        "duplicateSelections": duplicates,
        "possibleOmissions": hints,
        "rawLogicCandidate": data.get("logic"),
        "note": "exact local source ranges, not model paraphrases; broad ranges and semantic omissions need human review",
    }


def overview_units(restored, source_map, profile_name, max_chars):
    """Units sent as the overview for the summary. legacy-080 fixed units 0-2; v2 uses selected O ranges."""
    units = source_map["units"]
    if profile_name == "legacy-080":
        return [u for u in units if u["n"] in (0, 1, 2)], False
    chosen, size, truncated = [], 0, False
    for item in restored["items"]:
        if item["area"] != "O":
            continue
        for n in range(item["unitRange"][0], item["unitRange"][1] + 1):
            if any(u["n"] == n for u in chosen):
                continue
            if size + len(units[n]["text"]) > max_chars and chosen:
                truncated = True
                break
            chosen.append(units[n])
            size += len(units[n]["text"])
    return chosen, truncated
