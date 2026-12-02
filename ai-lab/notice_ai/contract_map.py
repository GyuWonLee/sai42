"""Proposal-only mapping of one run onto ERD 009/010/011/012/013/106 shapes.

Numbers are ERD table numbers, not API enums. Fields the AI cannot know
(is_required of a submission, requirement mandatory flag) stay null for BE2.
Nothing here is an agreed team contract.
"""


# subject_role values the ERD dictionary has today. Anything else is never coerced (e.g. UNKNOWN -> ANY).
ERD_SUBJECT_ROLES = {"ANY", "LEAD_ORGANIZATION", "PARTICIPANT_ORGANIZATION", "CONSORTIUM"}


def _first_line(text, limit=80):
    line = next((l.strip() for l in text.splitlines() if l.strip()), "")
    return line[:limit]


def _mandatory_flags(tree):
    nodes = {n["id"]: n for n in tree["nodes"]}
    flags = {}

    def walk(nid, mandatory, path):
        node = nodes[nid]
        flags[nid] = (mandatory, path + [nid])
        for c in node["children"]:
            # Children of OR are alternatives and NOT negates; only AND passes "mandatory" down.
            walk(c, mandatory and node["op"] == "AND", path + [nid])

    walk(tree["rootId"], True, [])
    return flags


def build(result, restored, tree_doc, evaluation, classified=None, submission_lists=None):
    """classified: items after the local context rule (model area kept as modelArea)."""
    spans, links = {}, []

    def link(entity, json_item_id, span_list):
        for s in span_list:
            spans.setdefault(s["spanKey"], {
                "spanKey": s["spanKey"], "noticeDocumentId": s["documentId"], "quoteText": s["quote"],
                "pageNo": s["location"].get("page"), "locationJson": s["location"], "contentHash": s["quoteSha256"],
                "alsoAppearsAt": s["alsoAppearsAt"]})
            links.append({"entityType": entity, "jsonItemId": json_item_id, "spanKey": s["spanKey"],
                          "linkRole": "SOURCE"})

    rules = []
    tree = (tree_doc or {}).get("tree")
    if tree:
        flags = _mandatory_flags(tree)
        parents = {c: n["id"] for n in tree["nodes"] for c in n["children"]}
        for n in tree["nodes"]:
            mandatory, path = flags.get(n["id"], (False, [n["id"]]))
            siblings = next((p["children"] for p in tree["nodes"] if n["id"] in p["children"]), [n["id"]])
            rules.append({
                "itemId": f"E-{n['id']}", "parentItemId": f"E-{parents[n['id']]}" if n["id"] in parents else None,
                "ruleKind": n["kind"], "logicalOperator": n["op"], "ruleOrder": siblings.index(n["id"]),
                "title": n["condition"] or f"{n['op']} 묶음", "applicationScope": n.get("applicationScope", "UNKNOWN"),
                "appliesWhen": n.get("effectiveAppliesWhen"), "isMandatory": mandatory,
                "reviewRequired": n["reviewRequired"], "canonicalPath": "/E/" + "/".join(path),
                "subjectRole": n["subjectRole"] if n["subjectRole"] in ERD_SUBJECT_ROLES else None,
                "modelSubjectRole": n["subjectRole"],
                "contractCheck": ({"status": "OK"} if n["subjectRole"] in ERD_SUBJECT_ROLES else
                                  {"status": "BLOCKED_REVIEW_REQUIRED",
                                   "reasons": [f"SUBJECT_ROLE_NOT_IN_ERD:{n['subjectRole']}"]}),
                "basisDate": n["basisDate"],
                # BE3 compares only PARTICIPATION_ELIGIBILITY (and CONSORTIUM_CONDITION for consortium bids).
                "ruleType": n.get("ruleType"), "ruleTypeSource": n.get("ruleTypeSource"),
                "issues": n.get("issues", []),
                "referenceTimeText": n["referenceTime"]})
            link("ELIGIBILITY_RULE", f"E-{n['id']}", n["evidence"])

    requirements, submissions, ranges = [], [], []
    source_items = classified if classified is not None else (restored["items"] if restored else [])
    for item in source_items:
        base = {"itemId": item["itemKey"], "title": _first_line(item["text"]), "description": item["text"],
                "canonicalPath": f"/{item['area']}/{item['itemKey']}", "reviewRequired": item["reviewRequired"],
                "modelArea": item.get("modelArea", item["area"]), "areaSource": item.get("areaSource", "MODEL")}
        if item["area"] in ("T", "D"):
            requirements.append(dict(base, requirementType="TASK_RANGE" if item["area"] == "T" else "DELIVERABLE_RANGE",
                                     isMandatory=None))
            link("REQUIREMENT", item["itemKey"], item["evidence"]["spans"])
        elif item["area"] == "S":
            submissions.append(dict(base, submissionPhase="BID_OR_PROPOSAL", isRequired=None, dueAt=None))
            link("SUBMISSION_REQUIREMENT", item["itemKey"], item["evidence"]["spans"])
        elif item["area"] == "V":
            ranges.append(item["itemKey"])

    documents = []
    for lst in submission_lists or []:
        for x in lst["items"]:
            item_id = f"S-DOC-{lst['documentId']}-{x['no']}"
            documents.append({"itemId": item_id, "noticeDocumentId": lst["documentId"], "listHeading": lst["heading"],
                              "order": x["no"], "title": x["text"], "copies": x["copies"], "formRef": x["formRef"],
                              "appliesWhen": x["appliesWhen"], "isConditional": x["appliesWhen"] is not None,
                              "submissionPhase": "BID_OR_PROPOSAL", "isRequired": None, "source": "LOCAL_LIST_PARSER",
                              "sourceBlockIds": x["blockIds"]})
            link("SUBMISSION_DOCUMENT", item_id,
                 [s for i in source_items for s in i["evidence"]["spans"] if s["blockId"] in x["blockIds"]])

    # Same clause, two entities: the rule keeps its condition, the bid-list document carries the duty.
    # Where BE stores this relation (ERD 013 link or a column) is not agreed.
    rule_submission_links = [
        {"ruleItemId": f"E-{l['ruleNodeId']}", "documentName": l["documentName"],
         "classification": l["classification"], "obligationSpanKeys": l["obligationSpanKeys"],
         "obligationText": l["obligationText"], "ruleAppliesWhen": l["ruleAppliesWhen"],
         "submissionDocumentItemIds": [f"S-DOC-{x['documentId']}-{x['no']}" for x in l["submissionItems"]],
         "conditionRuleItemIds": [f"E-{n}" for n in l["conditionNodeIds"]], "status": l["status"]}
        for l in (tree_doc or {}).get("submissionLinks", [])]

    criteria = []
    for parsed in evaluation or []:
        for c in parsed["candidates"]:
            item_id = f"{parsed['itemKey']}-{c['key']}"
            criteria.append({"itemId": item_id, "parentItemId": f"{parsed['itemKey']}-{c['parent']}" if c.get("parent") else None,
                             "level": c["role"], "title": c["label"] or None, "officialPoints": c["officialPoints"],
                             "countInSum": c["countInSum"], "canonicalPath": f"/V/{parsed['itemKey']}/{c['key']}",
                             "reviewRequired": True})
            span_keys = set(c["spanKeys"])
            link("EVALUATION_CRITERION", item_id,
                 [s for i in restored["items"] if i["itemKey"] == parsed["itemKey"]
                  for s in i["evidence"]["spans"] if s["spanKey"] in span_keys])
    return {
        "status": "PROPOSAL_NOT_AGREED",
        "resultId": result["resultId"],
        "pipelineVersion": result["versions"]["pipelineVersion"],
        "erd009EvidenceSpans": list(spans.values()),
        "erd010EligibilityRules": rules,
        # Rows BE2 must not store as-is: a value outside the ERD dictionary needs a person or a contract change.
        "erd010BlockedRuleIds": [r["itemId"] for r in rules if r["contractCheck"]["status"] != "OK"],
        "erd011Requirements": requirements,
        "erd012EvaluationCriteria": criteria,
        "erd012UnparsedEvaluationRanges": [k for k in ranges
                                            if not any(p["itemKey"] == k and p["candidates"] for p in evaluation or [])],
        "erd013EntityEvidence": links,
        "erd106SubmissionRequirements": submissions,
        "erd106SubmissionDocumentsParsed": documents,
        "ruleSubmissionLinks": rule_submission_links,
        "openIssues": ((result.get("localReview") or {}).get("openIssues") or []) + (tree_doc or {}).get("issues", []),
    }
