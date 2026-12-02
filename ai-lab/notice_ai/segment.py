"""Group source blocks into short numbered units for the model; keep all locations locally.

Only whole pages that repeat are merged. Isolated numbers and table cells are
never deduplicated globally.

seg-v2 compares pages block by block with whitespace collapsed (not removed), so
["12", "3"] and ["1", "23"] stay different pages, and every duplicate block maps
1:1 to its canonical block. legacy-080 joins the page and strips all whitespace;
it is kept only to rebuild the stored 080 requests.
"""
import re
from collections import OrderedDict

LEGACY = "legacy-080"
V2 = "seg-v2"
UNIT_CHARS = 450
PAGE_NUMBER = re.compile(r"-\s*\d+\s*-")


def is_page_number(block):
    return bool(PAGE_NUMBER.fullmatch(block["text"].strip()))


def _page_key(version, page_blocks, content):
    if version == LEGACY:
        return re.sub(r"\s+", "", "\n".join(b["text"] for b in page_blocks))
    if not content:
        return None
    return "\x1f".join(re.sub(r"\s+", " ", b["text"]).strip() for b in content)


def segment(notice_input, version, manifest_sha):
    if version not in (LEGACY, V2):
        raise ValueError(f"unknown segmentation {version}")
    blocks = notice_input["blocks"]
    pages = OrderedDict()
    for b in blocks:
        pages.setdefault((b["documentId"], b["location"].get("page")), []).append(b)

    canonical = {}
    units, duplicate_pages, excluded = [], [], []
    aliases = {}  # canonical blockId -> other places the same block appears
    for (doc, page), page_blocks in pages.items():
        content = [b for b in page_blocks if not is_page_number(b)]
        key = _page_key(version, page_blocks, content)
        if key is not None and key in canonical:
            first = canonical[key]
            entry = {"documentId": doc, "page": page, "canonicalDocumentId": first["documentId"],
                     "canonicalPage": first["page"], "canonicalUnits": first["units"],
                     "originalBlockIds": [b["blockId"] for b in page_blocks]}
            if version == V2:
                entry["blockMap"] = [{"blockId": b["blockId"], "canonicalBlockId": c}
                                     for b, c in zip(content, first["contentBlockIds"])]
                for b, c in zip(content, first["contentBlockIds"]):
                    aliases.setdefault(c, []).append({"blockId": b["blockId"], "documentId": doc,
                                                      "location": b["location"]})
            duplicate_pages.append(entry)
            continue

        page_units, pending, length = [], [], 0

        def flush():
            nonlocal pending, length
            if pending:
                n = len(units)
                units.append({"n": n, "unitKey": f"{version}:{manifest_sha[:12]}:{n}", "documentId": doc,
                              "page": page, "blockIds": [b["blockId"] for b in pending],
                              "text": "\n".join(b["text"] for b in pending)})
                page_units.append(n)
                pending, length = [], 0

        for b in page_blocks:
            if is_page_number(b):
                excluded.append({"reason": "STANDALONE_PRINTED_PAGE_NUMBER", "blockId": b["blockId"]})
                continue
            # Keep every content block in reading/table order; grouping is reversible.
            if pending and length + len(b["text"]) > UNIT_CHARS:
                flush()
            pending.append(b)
            length += len(b["text"]) + 1
        flush()
        if key is not None:
            canonical[key] = {"documentId": doc, "page": page, "units": page_units,
                              "contentBlockIds": [b["blockId"] for b in content]}

    covered = {i for u in units for i in u["blockIds"]}
    covered |= {i for d in duplicate_pages for i in d["originalBlockIds"]}
    covered |= {e["blockId"] for e in excluded}
    missing = [b["blockId"] for b in blocks if b["blockId"] not in covered]
    if missing:
        raise AssertionError(f"source coverage lost: {missing[:5]}")
    return {
        "segmentationVersion": version,
        "title": notice_input["title"],
        "units": units,
        "duplicatePages": duplicate_pages,
        "excludedBlocks": excluded,
        "blockAliases": aliases,
        "blocks": blocks,
        "allSourceBlocksAccountedFor": True,
    }
