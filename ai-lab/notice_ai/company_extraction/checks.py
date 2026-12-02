"""Model output -> checked candidates (checks company-checks-0.1). Deterministic; no model call, no profile write.

Per field: the model's {text, src} must be verbatim inside block [src] (whitespace ignored). The quote returned is
the stored block text; the value is parsed from the restored source substring, never from the model's text. Then:
  * label context around the value (fields.py labels / conflicts): a conflicting label rejects the value, a missing
    or ambiguous one is a review reason;
  * dates: a range start used as an end (or the reverse) is rejected; relative / partial / two-date text -> null;
  * enum values (status, role) need a cue word in their own source text; '준공예정' is not completion;
  * personal data patterns (resident number, phone) are rejected.
Per candidate: a key field must be EXTRACTED; in a record table (column header holds the project-name label) every
field must come from the project's row; other tables, a record start or another candidate's key block between the
key field and the value, a value inside another candidate's record span, another page, shared amount blocks, share/total/rate inconsistencies and date order are
review reasons. Nothing is computed into a field
(no share amount from a rate, no completion from an end date, no won from a '천원' table).
"""
import json
import re

from ..util import sha256_json
from . import values as V
from .fields import (AMOUNT, DATE, DOCUMENT_KIND, ENUM, ENUM_CUES, FIELDS, IDENT, KEY_FIELDS, RATE, TEXT)

from .fields import EXTENDED_FIELDS, NO_EXPIRY_CUES

LABEL_WORDS = {w for spec in FIELDS.values() for f in spec.values() for w in f["labels"] + f["conflicts"]}
START_FIELDS = ("periodStart", "validFrom")
END_FIELDS = ("periodEnd", "validUntil")
NEGATED_CUES = ("예정", "미완", "미준공", "중단", "해지")
# Words that start another record: a field cited across one of them may belong to that record.
RECORD_STARTS = {"PROJECT": ("사업명", "용역명", "계약건명", "과업명", "계약명", "공사명"),
                 "CERTIFICATION": ("인증번호", "인증서", "확인서", "등록증")}


class OutputShapeError(Exception):
    pass


def _compact(text):
    idx = [i for i, c in enumerate(text) if not c.isspace()]
    return "".join(text[i] for i in idx), idx


def locate(text, needle):
    """Every (start, end) of needle in text, whitespace ignored on both sides."""
    src, idx = _compact(text)
    n, _ = _compact(needle)
    if not n:
        return []
    out, pos = [], src.find(n)
    while pos != -1:
        out.append((idx[pos], idx[pos + len(n) - 1] + 1))
        pos = src.find(n, pos + 1)
    return out


class Context:
    """Numbered sent blocks plus table lookups for label context."""

    def __init__(self, sent, blocks_total):
        self.sent, self.blocks_total = sent, blocks_total
        self.cells, self.first = {}, {}
        for b in sent:
            if b["table"] is not None:
                self.cells.setdefault((b["table"], b["row"], b["column"]), b)
                self.first.setdefault(b["table"], b["n"])

    def outer(self, b):
        if b["table"] is not None:
            out = []
            if b["column"]:
                h = self.cells.get((b["table"], b["row"], 0))
                out.append(h["text"] if h else "")
            if b["row"]:
                h = self.cells.get((b["table"], 0, b["column"]))
                out.append(h["text"] if h else "")
            return out
        return [self.sent[b["n"] - 1]["text"]] if b["n"] > 0 else []

    def caption(self, b):
        """Text just before the block's table (where '(단위: 천원)' usually stands)."""
        if b["table"] is None:
            return ""
        i = self.first[b["table"]] - 1
        return self.sent[i]["text"] if i >= 0 and self.sent[i]["table"] is None else ""

    def header_row(self, table):
        """Row 0 of this table is a header row of a record table (it names project or certificate columns)."""
        row0 = [b["text"] for (t, r, _), b in self.cells.items() if t == table and r == 0]
        return any(w in x for x in row0 for w in ("사업명", "용역명", "계약건명", "인증번호", "인증명")) and len(row0) > 2

    def column_header(self, b):
        if b["table"] is None or not b["row"]:
            return None
        h = self.cells.get((b["table"], 0, b["column"]))
        return h["text"] if h else None


def _evidence(b, start, end):
    return {"spanKey": b["spanKey"], "blockId": b["blockId"], "blockIndex": b["n"], "locationKind": b["locationKind"],
            "location": b["location"], "kind": b["kind"], "quote": b["raw"], "quoteSha256": b["rawSha256"],
            "match": {"start": start, "end": end, "text": b["text"][start:end], "in": "PROJECTED_TEXT",
                      "projectedEqualsRaw": b["text"] == b["raw"]}}


def _field_result(status, value=None, source_text=None, evidence=None, label=None, reasons=(), rejected=None,
                  model=None, extra=None):
    out = {"status": status, "value": value, "sourceText": source_text, "evidence": evidence, "labelContext": label,
           "reviewReasons": list(dict.fromkeys(reasons)), "rejectedReason": rejected, "modelOutput": model}
    if extra:
        out.update(extra)
    return out


def _is_label(text, b, ctx):
    """A header cell or a bare label word given as a value (table labels and values mixed up)."""
    t = re.sub(r"[\s:：()（）]", "", text)
    if t in LABEL_WORDS:
        return True
    return b["table"] is not None and b["row"] == 0 and ctx.header_row(b["table"])


_RANK = {"LABEL_FOUND": 0, "LABEL_IN_VALUE": 0, "LABEL_AMBIGUOUS": 1, "LABEL_NOT_FOUND": 2, "LABEL_CONFLICT": 3, "NOT_CHECKED": 0}


def check_field(name, spec, out, ctx):
    model = out if isinstance(out, dict) else None
    if out is None:
        return _field_result("NOT_IN_RESPONSE")
    is_enum = spec["kind"] == ENUM
    if not (isinstance(out, dict) and isinstance(out.get("text"), str) and out["text"].strip()
            and type(out.get("src")) is int and (not is_enum or isinstance(out.get("value"), str))):
        return _field_result("REJECTED", rejected="FIELD_SHAPE_INVALID", model=model)
    src = out["src"]
    if not 0 <= src < len(ctx.sent):
        reason = "FIELD_SOURCE_NOT_SENT" if 0 <= src < ctx.blocks_total else "FIELD_SOURCE_OUT_OF_RANGE"
        return _field_result("REJECTED", rejected=reason, model=model)
    b = ctx.sent[src]
    if '_secureOriginal' in b:
        from .security import restore, SecurityError
        try:
            start,end,restored = restore(b, out['text'])
        except SecurityError as error:
            return _field_result('REJECTED', rejected=str(error))
        b = dict(b,text=b['_secureOriginal'])
        out = dict(out,text=restored)
        spots = [(start,end)]
    else:
        spots = locate(b["text"], out["text"])
    if not spots:
        elsewhere = [o["n"] for o in ctx.sent if o["n"] != src and locate(o["text"], out["text"])][:5]
        return _field_result("REJECTED", rejected="QUOTE_NOT_IN_CITED_SOURCE", model=model,
                             extra={"foundInOtherBlocks": elsewhere})
    # Several occurrences in one block: the one with the best label context is the value's position.
    scored = []
    for start, end in spots:
        if is_enum or not (spec["labels"] or spec["conflicts"]):
            label = "NOT_CHECKED"
        else:
            label = V.label_context(b["text"][:start], ctx.outer(b), spec["labels"], spec["conflicts"])
            if label == "LABEL_NOT_FOUND" and spec["kind"] == TEXT and                     V.classify(b["text"][start:end], spec["labels"], ()) == "LABEL":
                label = "LABEL_IN_VALUE"  # '...인증서', '합성인증원장': the name carries its own label word
        scored.append((_RANK[label], start, end, label))
    _, start, end, label = min(scored)
    restored = b["text"][start:end]
    ev = _evidence(b, start, end)
    reasons = []
    if len(spots) > 1:
        reasons.append("VALUE_REPEATED_IN_BLOCK")
    if not is_enum and _is_label(restored, b, ctx):  # an enum cue ('준공', '계약') is a word, not a value
        return _field_result("REJECTED", source_text=restored, evidence=ev, label=label, rejected="VALUE_IS_LABEL",
                             model=model)
    if V.personal_data(restored):
        return _field_result("REJECTED", source_text=restored, evidence=ev, label=label, rejected="PERSONAL_DATA_PATTERN",
                             model=model)
    if label == "LABEL_CONFLICT":
        return _field_result("REJECTED", source_text=restored, evidence=ev, label=label, rejected="LABEL_CONFLICT",
                             model=model)
    if label in ("LABEL_NOT_FOUND", "LABEL_AMBIGUOUS"):
        reasons.append(label)

    if is_enum:
        if out["value"] not in spec["values"]:
            return _field_result("REJECTED", source_text=restored, evidence=ev, label=label,
                                 rejected="ENUM_VALUE_INVALID", model=model)
        if any(w in restored for w in NEGATED_CUES):
            return _field_result("REJECTED", source_text=restored, evidence=ev, label=label, rejected="STATUS_CUE_NEGATED",
                                 model=model)
        if not any(w in restored for w in ENUM_CUES[name][out["value"]]):
            return _field_result("REJECTED", source_text=restored, evidence=ev, label=label, rejected="ENUM_CUE_MISMATCH",
                                 model=model)
        return _field_result("EXTRACTED", out["value"], restored, ev, label, reasons, model=model)

    kind = spec["kind"]
    if kind == "EXPLICIT_NO_EXPIRY":
        if restored.strip() not in NO_EXPIRY_CUES:
            return _field_result("REJECTED", source_text=restored, evidence=ev, label=label,
                                 rejected="NO_EXPIRY_NOT_EXPLICIT", model=model)
        return _field_result("EXTRACTED", True, restored, ev, label, reasons, model=model)
    extra = None
    if kind == DATE:
        pos = V.range_position(b["text"][:start], b["text"][end:])
        if name in END_FIELDS and pos == "START":
            return _field_result("REJECTED", source_text=restored, evidence=ev, label=label,
                                 rejected="RANGE_START_USED_AS_END", model=model)
        if name in START_FIELDS and pos == "END":
            return _field_result("REJECTED", source_text=restored, evidence=ev, label=label,
                                 rejected="RANGE_END_USED_AS_START", model=model)
        if name == "issueDate" and pos:
            reasons.append("ISSUE_DATE_INSIDE_RANGE")
        value, more, problem = V.date(restored)
    elif kind == AMOUNT:
        context = " ".join(ctx.outer(b) + [ctx.caption(b)])
        value, currency, more, problem = V.amount(restored, context)
        extra = {"currency": currency}
    elif kind == RATE:
        value, more, problem = V.rate(restored)
    elif kind == IDENT:
        value, more, problem = V.ident(restored)
    else:
        value, more, problem = V.plain(restored)
    reasons += more
    if problem:
        return _field_result("UNRESOLVED", None, restored, ev, label, reasons + [problem], model=model, extra=extra)
    return _field_result("EXTRACTED", value, restored, ev, label, reasons, model=model, extra=extra)


def _key_ok(ctype, fields):
    return any(fields[k]["status"] == "EXTRACTED" for k in KEY_FIELDS[ctype])


def _reject_field(f, reason):
    f.update(status="REJECTED", value=None, rejectedReason=reason)


def _project_checks(fields, ctx, reasons):
    name = fields["projectName"]
    ev = name.get("evidence")
    if name["status"] == "EXTRACTED" and ev:
        nb = ctx.sent[ev["blockIndex"]]
        header = ctx.column_header(nb)
        record_table = header is not None and any(w in header for w in FIELDS["PROJECT"]["projectName"]["labels"])
        for fname, f in fields.items():
            fev = f.get("evidence")
            if fname == "projectName" or not fev or f["status"] == "REJECTED":
                continue
            fb = ctx.sent[fev["blockIndex"]]
            if nb["table"] is not None and fb["table"] is not None and fb["table"] != nb["table"]:
                f["reviewReasons"].append("FIELD_FROM_DIFFERENT_TABLE")
            elif record_table and fb["table"] == nb["table"] and fb["row"] != nb["row"]:
                _reject_field(f, "FIELD_ROW_MISMATCH")
                continue
            if not (record_table and fb["table"] == nb["table"]):
                _across(f, nb, fb, ctx, "PROJECT", _own(fields))
    total, share, rate = (fields[k]["value"] if fields[k]["status"] == "EXTRACTED" else None
                          for k in ("totalAmount", "shareAmount", "shareRate"))
    role = fields["partyRole"]["value"] if fields["partyRole"]["status"] == "EXTRACTED" else None
    if total is not None and share is not None and rate is not None and abs(total * rate / 100 - share) > 1:
        reasons.append("SHARE_AMOUNT_INCONSISTENT")
    if total is not None and share is not None and share == total and role in ("JOINT_LEAD", "JOINT_MEMBER"):
        reasons.append("SHARE_EQUALS_TOTAL_IN_JOINT_CONTRACT")
    if share is not None and total is not None and share > total:
        reasons.append("SHARE_GREATER_THAN_TOTAL")
    if role == "SOLE" and rate is not None and rate < 100:
        reasons.append("SOLE_ROLE_WITH_PARTIAL_RATE")
    if role in ("JOINT_LEAD", "JOINT_MEMBER") and total is not None and share is None:
        reasons.append("COMPANY_SHARE_AMOUNT_NOT_STATED")
    _date_order(fields, "periodStart", "periodEnd", reasons)


def _record_start(text, ctype):
    """A block that opens a record: starts with a record label, or is a short title ending in one."""
    t = text.strip()
    return any(t.startswith(w) for w in RECORD_STARTS[ctype]) or         (len(t) <= 40 and any(t.endswith(w) for w in RECORD_STARTS[ctype]))


def _across(f, anchor, fb, ctx, ctype, own):
    lo, hi = sorted((anchor["n"], fb["n"]))
    if any(_record_start(ctx.sent[i]["text"], ctype) for i in range(lo + 1, hi) if i not in own):
        f["reviewReasons"].append("FIELD_ACROSS_OTHER_RECORD")
    if anchor["location"].get("page") != fb["location"].get("page"):
        f["reviewReasons"].append("FIELD_ON_OTHER_PAGE")


def _own(fields):
    return {f["evidence"]["blockIndex"] for f in fields.values() if f["evidence"] and f["status"] != "REJECTED"}


def _anchor(ctype, fields):
    for k in KEY_FIELDS[ctype]:
        if fields[k]["status"] == "EXTRACTED":
            return k
    return None


def _date_order(fields, a, b, reasons):
    va, vb = fields[a]["value"], fields[b]["value"]
    if fields[a]["status"] == "EXTRACTED" and fields[b]["status"] == "EXTRACTED" and va > vb:
        reasons.append("DATE_ORDER_INVALID")


def _cert_checks(fields, ctx, reasons):
    key = _anchor("CERTIFICATION", fields)
    if key:
        ab = ctx.sent[fields[key]["evidence"]["blockIndex"]]
        for name, f in fields.items():
            if f["evidence"] and f["status"] != "REJECTED" and name not in KEY_FIELDS["CERTIFICATION"]:
                _across(f, ab, ctx.sent[f["evidence"]["blockIndex"]], ctx, "CERTIFICATION", _own(fields))
    _date_order(fields, "validFrom", "validUntil", reasons)
    issue, until = fields["issueDate"], fields["validUntil"]
    if issue["status"] == "EXTRACTED" and until["status"] == "EXTRACTED" and issue["value"] == until["value"]:
        reasons.append("ISSUE_DATE_EQUALS_VALID_UNTIL")
    if until["status"] == "NOT_IN_RESPONSE":
        reasons.append("VALID_UNTIL_NOT_STATED")


def _candidate(row, ctx, doc_kind, extended=False):
    ctype = row["type"]
    spec = (EXTENDED_FIELDS if extended else FIELDS)[ctype]
    given = row["fields"]
    fields = {name: check_field(name, s, given.get(name), ctx) for name, s in spec.items()}
    unknown = sorted(k for k in given if k not in spec)
    reasons = []
    if unknown:
        reasons.append("UNKNOWN_FIELDS_IGNORED")
    if ctype == "PROJECT":
        _project_checks(fields, ctx, reasons)
        status = fields["performanceStatus"]
        if doc_kind == "CONTRACT" and status["status"] == "EXTRACTED" and status["value"] == "COMPLETED":
            reasons.append("COMPLETED_STATUS_IN_CONTRACT_DOCUMENT")
    else:
        _cert_checks(fields, ctx, reasons)
    if extended:
        if ctype == "PROJECT":
            completed = fields["completedDate"]
            if completed["status"] == "EXTRACTED":
                block = ctx.sent[completed["evidence"]["blockIndex"]]
                context = " ".join([block.get("_secureOriginal", block["text"]), *ctx.outer(block)])
                status = fields["performanceStatus"]
                if (status["status"] != "EXTRACTED" or status["value"] != "COMPLETED"
                        or any(w in context for w in ("예정", "미준공", "미완료"))):
                    _reject_field(completed, "COMPLETION_NOT_CONFIRMED_IN_SOURCE")
                elif completed["labelContext"] not in ("LABEL_FOUND", "LABEL_IN_VALUE"):
                    _reject_field(completed, "COMPLETION_DATE_LABEL_REQUIRED")
        else:
            indefinite, until = fields["noExpiry"], fields["validUntil"]
            if indefinite["status"] == "EXTRACTED" and until["status"] == "EXTRACTED":
                _reject_field(indefinite, "VALIDITY_CONFLICT")
                _reject_field(until, "VALIDITY_CONFLICT")
                reasons.append("VALIDITY_CONFLICT")
            elif indefinite["status"] == "EXTRACTED":
                reasons = [r for r in reasons if r != "VALID_UNTIL_NOT_STATED"]
    ok = _key_ok(ctype, fields)
    if not ok:
        reasons.append("NO_KEY_FIELD")
    model_review = [str(r)[:80] for r in (row.get("review") or []) if isinstance(r, (str, int))][:20]
    return {"type": ctype, "status": "AI_DRAFT" if ok else "REJECTED", "proposalStatus": "PROPOSED" if ok else "INVALID",
            "reviewRequired": True, "userConfirmation": "PENDING", "confidence": None, "fields": fields,
            "reviewReasons": reasons, "modelReview": model_review, "unknownFields": unknown[:20]}


def _ids(cands):
    seen = {}
    for i, c in enumerate(cands):
        keys = [[k, c["fields"][k]["evidence"]["spanKey"] if c["fields"][k]["evidence"] else None,
                 c["fields"][k]["sourceText"]] for k in KEY_FIELDS[c["type"]]]
        base = "cand-" + sha256_json([c["type"], keys])[:16] if c["status"] == "AI_DRAFT" else f"cand-rejected-{i}"
        n = seen.get(base, 0) + 1
        seen[base] = n
        if n > 1:
            c["reviewReasons"].append("DUPLICATE_CANDIDATE")
        c["candidateId"] = base if n == 1 else f"{base}-{n}"
        for name, f in c["fields"].items():
            f["fieldCandidateId"] = f"{c['candidateId']}.{name}"


def _cross(cands, ctx):
    projects = [c for c in cands if c["type"] == "PROJECT" and c["status"] == "AI_DRAFT"]
    used = {}
    for c in projects:
        for k in ("totalAmount", "shareAmount"):
            f = c["fields"][k]
            if f["status"] == "EXTRACTED":
                used.setdefault((f["evidence"]["spanKey"], f["evidence"]["match"]["start"]), []).append(f)
    for fs in used.values():
        if len(fs) > 1:
            for f in fs:
                f["reviewReasons"].append("AMOUNT_SOURCE_SHARED_ACROSS_CANDIDATES")
    drafts = [c for c in cands if c["status"] == "AI_DRAFT"]
    names = [(c, c["fields"][_anchor(c["type"], c["fields"])]["evidence"]["blockIndex"]) for c in drafts]
    # Record span of a candidate: from its key block to the next same-type candidate's key block.
    spans = {}
    for ctype in {c["type"] for c, _ in names}:
        order = sorted((p, i) for i, (c, p) in enumerate(names) if c["type"] == ctype)
        for j, (p, i) in enumerate(order):
            end = order[j + 1][0] if j + 1 < len(order) else len(ctx.sent)
            if end > p:
                spans[id(names[i][0])] = (p, end)
    for c, p in names:
        for fname, f in c["fields"].items():
            if fname == "projectName" or f["status"] == "REJECTED" or not f["evidence"]:
                continue
            fi = f["evidence"]["blockIndex"]
            fb, pb = ctx.sent[fi], ctx.sent[p]
            if fb["table"] is not None and fb["table"] == pb["table"]:
                continue  # rows decide inside one table
            lo, hi = sorted((p, fi))
            if any(lo < q < hi for o, q in names if o is not c and o["type"] == c["type"]):
                f["reviewReasons"].append("FIELD_ACROSS_OTHER_CANDIDATE")
            if spans.get(id(c)) and not spans[id(c)][0] <= fi < spans[id(c)][1] and                     any(s <= fi < e for k, (s, e) in spans.items() if k != id(c)):
                f["reviewReasons"].append("FIELD_IN_OTHER_CANDIDATE_SPAN")


def document_kind(out, ctx):
    if out is None:
        return None
    if not (isinstance(out, dict) and out.get("value") in DOCUMENT_KIND and isinstance(out.get("text"), str)
            and type(out.get("src")) is int and 0 <= out["src"] < len(ctx.sent)):
        return {"status": "REJECTED", "value": None, "rejectedReason": "DOCUMENT_KIND_INVALID"}
    b = ctx.sent[out["src"]]
    spots = locate(b["text"], out["text"])
    if not spots:
        return {"status": "REJECTED", "value": None, "rejectedReason": "QUOTE_NOT_IN_CITED_SOURCE"}
    s, e = spots[0]
    return {"status": "EXTRACTED", "value": out["value"], "sourceText": b["text"][s:e], "evidence": _evidence(b, s, e),
            "reviewRequired": True}


def interpret(text, ctx, types, extended=False):
    data = json.loads(text)
    if not isinstance(data, dict) or not isinstance(data.get("candidates"), list):
        raise OutputShapeError("INVALID_MODEL_OUTPUT_SHAPE")
    kind = document_kind(data.get("documentKind"), ctx)
    doc_kind = kind["value"] if kind and kind["status"] == "EXTRACTED" else None
    cands, rejected = [], []
    for i, row in enumerate(data["candidates"]):
        if not (isinstance(row, dict) and row.get("type") in FIELDS and isinstance(row.get("fields"), dict)):
            rejected.append({"index": i, "type": row.get("type") if isinstance(row, dict) else None,
                             "reason": "ROW_INVALID"})
            continue
        if row["type"] not in types:
            rejected.append({"index": i, "type": row["type"], "reason": "TYPE_NOT_REQUESTED"})
            continue
        cands.append(_candidate(row, ctx, doc_kind, extended=extended))
    _cross(cands, ctx)
    _ids(cands)
    nf = data.get("notFound")
    not_found = [t for t in nf if isinstance(t, str)] if isinstance(nf, list) else []
    doc_review = [str(r)[:80] for r in (data.get("review") or []) if isinstance(r, (str, int))][:20] \
        if isinstance(data.get("review"), list) else []
    for c in cands:
        for f in c["fields"].values():
            f["reviewReasons"] = list(dict.fromkeys(f["reviewReasons"]))
        c["reviewReasons"] = list(dict.fromkeys(c["reviewReasons"]))
    return {"documentKind": kind, "candidates": cands, "rejectedOutputs": rejected, "notFound": not_found,
            "modelReview": doc_review}
