"""Area and overall statuses.

itemCount: null = not executed / failed / not requested, 0 = processed and nothing found.
reviewRequired is a separate flag, never a substitute for a status.
"""
from .ingest import PARSED

ALL_AREAS = ["O", "E", "T", "V", "S", "D"]
AREA_NAMES = {"O": "OVERVIEW", "E": "ELIGIBILITY", "T": "TASK", "V": "EVALUATION",
              "S": "BID_SUBMISSION", "D": "DELIVERABLE"}

SUCCEEDED = "SUCCEEDED"
NOT_FOUND = "NOT_FOUND_IN_DOCUMENT"
NOT_REQUESTED = "NOT_REQUESTED"
NOT_EXECUTED = "NOT_EXECUTED"
PARTIAL = "PARTIAL"
FAILED = "FAILED"

# Stage outcomes that are "not run" rather than "ran and failed".
NOT_RUN_REASONS = {"PREPARE_ONLY", "CACHE_MISS", "CACHE_MISMATCH", "BUDGET_BLOCKED", "STAGE1_NOT_AVAILABLE",
                   "LIVE_NOT_ALLOWED_FOR_PROFILE", "NO_USABLE_INPUT"}


def area_statuses(requested, stage1, restored):
    out = {}
    for area in ALL_AREAS:
        name = AREA_NAMES[area]
        if area not in requested:
            out[name] = {"status": NOT_REQUESTED, "itemCount": None, "reviewRequired": False}
            continue
        if stage1["status"] != "COMPLETED":
            reason = stage1.get("reason")
            out[name] = {"status": NOT_EXECUTED if reason in NOT_RUN_REASONS else FAILED, "reason": reason,
                         "itemCount": None, "reviewRequired": False}
            continue
        items = [i for i in restored["items"] if i["area"] == area]
        errors = [e for e in restored["validationErrors"] if e.get("area") == area]
        omission = [h for h in restored["possibleOmissions"] if h["area"] == area]
        if errors:
            status = PARTIAL if items else FAILED
        else:
            status = SUCCEEDED if items else NOT_FOUND
        out[name] = {
            "status": status,
            "reason": "INVALID_MODEL_ROWS" if errors else None,
            "itemCount": len(items) if status != FAILED else None,
            "reviewRequired": bool(errors or omission or any(i["reviewRequired"] for i in items)),
            "possibleOmissions": omission,
        }
    unassigned = [e for e in restored["validationErrors"] if not e.get("area")] if restored else []
    return out, unassigned


def overall(documents, areas):
    if not documents:
        return "NO_INPUT", "NO_DOCUMENTS"
    usable = [d for d in documents if d["status"] == PARSED]
    if not usable:
        return FAILED, "ALL_DOCUMENTS_UNUSABLE"
    states = [a["status"] for a in areas.values() if a["status"] != NOT_REQUESTED]
    if states and all(s == NOT_EXECUTED for s in states):
        return NOT_EXECUTED, None
    if all(s in (SUCCEEDED, NOT_FOUND) for s in states):
        return ("COMPLETE", None) if len(usable) == len(documents) else (PARTIAL, "SOME_DOCUMENTS_UNUSABLE")
    if any(s in (SUCCEEDED, NOT_FOUND, PARTIAL) for s in states):
        return PARTIAL, "SOME_AREAS_NOT_COMPLETED"
    return FAILED, "NO_AREA_COMPLETED"
