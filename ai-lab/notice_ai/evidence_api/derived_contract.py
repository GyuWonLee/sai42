"""Closed status vocabulary for generated derived results; never grants adoption or review."""

DERIVED_STATUSES = {
    "ELIGIBILITY_TREE": frozenset({"REVIEW_REQUIRED", "INVALID", "NOT_REQUESTED", "NOT_FOUND_IN_DOCUMENT",
                                   "NOT_EXECUTED", "FAILED"}),
    "SUMMARY": frozenset({"AI_DRAFT", "INVALID", "NOT_GENERATED", "NOT_EXECUTED", "FAILED"}),
    "EVALUATION_POINTS": frozenset({"PARSED", "POINTS_NOT_PARSED", "NOT_REQUESTED", "NOT_FOUND_IN_DOCUMENT",
                                    "NOT_EXECUTED", "PARTIAL", "FAILED"}),
}


def contract_errors(derived):
    """Preserve original results; report missing/malformed/unsupported parts as contract errors."""
    if not isinstance(derived, dict):
        return [("DERIVED_STATUSES", "DERIVED_STATUSES_INVALID")]
    errors = []
    for part, allowed in DERIVED_STATUSES.items():
        node = derived.get(part)
        status = node.get("status") if isinstance(node, dict) else None
        if not isinstance(status, str) or status not in allowed:
            errors.append((part, "DERIVED_STATUS_UNSUPPORTED"))
    for part in sorted(derived.keys() - DERIVED_STATUSES.keys()):
        errors.append((part, "DERIVED_PART_UNSUPPORTED"))
    return errors


def description():
    return {"contract": "derived-statuses/v1", "statuses": {k: sorted(v) for k, v in DERIVED_STATUSES.items()},
            "unsupported": "validity.HAS_INVALID_PARTS; original derivedStatuses preserved",
            "adoption": "BE decides separately; supported status is not adoption permission"}
