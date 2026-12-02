"""Lossless selected-item source sharing. No source selection, trimming or model calls."""
import copy
import json

VERSION = "compact-selected-sources/v1"


def pack(items):
    segments, by_value, selected = {}, {}, []
    for item in items:
        row = copy.deepcopy(item)
        refs = []
        for source in row.get("sources", []):
            key = json.dumps(source, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)
            if key not in by_value:
                ref = "s" + str(len(segments))
                by_value[key] = ref
                segments[ref] = source
            refs.append({"sourceRef": by_value[key]})
        row["sources"] = refs
        selected.append(row)
    return {"encoding": VERSION, "sourceSegments": segments, "selectedItems": selected}


def unpack(packet):
    """Invert the encoding for identity checks; never trusts model-provided references."""
    if packet.get("encoding") != VERSION:
        raise ValueError("Unsupported source encoding")
    rows = copy.deepcopy(packet["selectedItems"])
    for row in rows:
        row["sources"] = [copy.deepcopy(packet["sourceSegments"][s["sourceRef"]]) for s in row["sources"]]
    return rows
