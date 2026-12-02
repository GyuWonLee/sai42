"""Local checks on a validated eligibility tree. Deterministic; runs on stored responses too.

- ruleType separates who may bid from how a consortium is formed and from contract-
  execution limits, so BE3 compares companies only against PARTICIPATION_ELIGIBILITY
  (plus CONSORTIUM_CONDITION when the company bids as a consortium). Subcontracting
  rules stay in the tree, typed CONTRACT_PERFORMANCE_RESTRICTION; they are not dropped.
- A CONDITION holding two requirements is flagged POSSIBLY_NON_ATOMIC. It is not split
  locally because a wrong split changes the AND/OR meaning. A trailing clause that only
  says what is not recognised for the same requirement (e.g. "지사·지점 소재만으로는 인정되지
  않음") is a clarification, not a second requirement; it stays in the condition text.
  A location and a business type in one noun phrase ("소재지가 부산인 소프트웨어 사업자")
  are two requirements even without a connector.
- When a consortium is allowed and the source never says whether eligibility applies to
  the lead, every member or the consortium as a whole, an OPEN issue is added.
- A duty to submit a document found in a rule's source ("공동수급표준협정서를 제출하여야 함")
  is a submission obligation, not a company qualification. It is linked to the matching
  bid-list item through the same source block; tree nodes from that clause are kept.
  A duty missing from every bid list, or written as a tree condition, is an OPEN issue.
- A condition is model prose. Japanese kana or Han characters in it that never appear in the
  eligibility source (e.g. "規定に" for "규정에") are flagged FOREIGN_SCRIPT_NOT_IN_SOURCE; the text
  is not rewritten, the node becomes review-required.
- Issue lists record which checks ran. An empty list is never "confirmed, no issue".
"""
import re

TREE_CHECKS_VERSION = "tree-checks-0.5"

RULE_TYPES = {"PARTICIPATION_ELIGIBILITY", "CONSORTIUM_CONDITION", "CONTRACT_PERFORMANCE_RESTRICTION", "UNKNOWN"}
SUBCONTRACT = re.compile(r"하도급")
NON_ATOMIC = re.compile(r"(?:하며|이며|이고|이면서|하고,|고\s*,)")
CLARIFYING = re.compile(r"불인정|인정되지\s*않|인정하지\s*않|인정\s*불가")
LOCATION_AND_TYPE = re.compile(r"(소재지|본사|소재)[^,.]{0,20}인\s*[^,.]{0,20}(사업자|업자|업체|기업)")


def non_atomic(condition):
    """True when the condition holds two requirements; clarifying clauses are not counted."""
    clauses = [c.strip(" ,") for c in NON_ATOMIC.split(condition or "")]
    clauses = [c for i, c in enumerate(clauses) if c and not (i and CLARIFYING.search(c))]
    return len(clauses) > 1 or any(LOCATION_AND_TYPE.search(c) for c in clauses)
MEMBER_RULE = re.compile(r"구성원\s*(모두|전원|각각|전부)|각\s*구성원|모든\s*구성원|대표사\s*(는|가|만|에\s*한)|구성원\s*중\s*1")
CONSORTIUM_ALLOWED = re.compile(r"공동수급[^.\n]{0,20}(허용|가능)|공동이행|분담이행")
SUBMIT_DUTY = re.compile(r"([가-힣A-Za-z0-9()·]+?)(?:를|을)\s*(?:반드시\s*)?제출(?:하여야|해야|할\s*것)")
LOCAL_CHECKS = ["RULE_TYPE", "NON_ATOMIC_CONDITION", "APPLICATION_SUBJECT", "SUBJECT_ROLE_CONTRACT", "SOURCE_DIFFERENCE",
                "SOURCE_CONFLICT", "SUBMISSION_LINK", "FOREIGN_SCRIPT"]


FOREIGN_SCRIPT = re.compile(r"[぀-ヿㇰ-ㇿｦ-ﾟ㐀-䶿一-鿿]")


def foreign_script(condition, source):
    """Kana or Han characters in model prose that the eligibility source never uses."""
    return sorted({ch for ch in FOREIGN_SCRIPT.findall(condition or "") if ch not in (source or "")})


def _squash(text):
    return re.sub(r"\s+", "", text or "")


def submission_links(tree, submission_lists):
    """One record per document named in a duty clause: the clause spans, the rule citing them, the bid-list items."""
    nodes = {n["id"]: n for n in tree["nodes"]}
    parents = {c: n["id"] for n in tree["nodes"] for c in n["children"]}

    def depth(nid):
        d = 0
        while nid in parents:
            nid, d = parents[nid], d + 1
        return d

    found = {}
    for n in tree["nodes"]:
        for e in n.get("evidence", []):
            for m in SUBMIT_DUTY.finditer(e["quote"]):
                rec = found.setdefault(_squash(m.group(1)), {"name": m.group(1), "clause": m.group(0),
                                                             "spans": {}, "nodeIds": []})
                rec["spans"][e["spanKey"]] = e["blockId"]
                if n["id"] not in rec["nodeIds"]:
                    rec["nodeIds"].append(n["id"])
    links = []
    for key, rec in found.items():
        name = rec["name"]
        items = [{"documentId": l["documentId"], "no": x["no"], "text": x["text"], "appliesWhen": x["appliesWhen"],
                  "blockIds": x["blockIds"]}
                 for l in submission_lists for x in l["items"] if key in _squash(x["text"])]
        rule = min(rec["nodeIds"], key=depth)  # the group that holds the clause, not each leaf
        links.append({
            "classification": "SUBMISSION_OBLIGATION", "documentName": name,
            "obligationSpanKeys": list(rec["spans"]), "obligationBlockIds": list(rec["spans"].values()),
            "obligationText": rec["clause"], "ruleNodeId": rule, "citingNodeIds": rec["nodeIds"],
            "ruleAppliesWhen": nodes[rule].get("effectiveAppliesWhen"),
            "conditionNodeIds": [n["id"] for n in tree["nodes"]
                                 if n["kind"] == "CONDITION" and key in _squash(n.get("condition"))],
            "submissionItems": items, "status": "LINKED" if items else "NOT_IN_SUBMISSION_LIST"})
    return links


def _local_type(node):
    text = (node.get("condition") or "") + " " + " ".join(e["quote"] for e in node.get("evidence", []))
    if SUBCONTRACT.search(node.get("condition") or ""):
        return "CONTRACT_PERFORMANCE_RESTRICTION"
    if node.get("applicationScope") == "CONSORTIUM" or node.get("subjectRole") == "CONSORTIUM":
        return "CONSORTIUM_CONDITION"
    if SUBCONTRACT.search(text) and not (node.get("condition") or "").strip():
        return "CONTRACT_PERFORMANCE_RESTRICTION"
    return "PARTICIPATION_ELIGIBILITY"


def _replace_with_evidence(node, source):
    """Swap a condition that carries invented foreign script for its own evidence quotes.

    Only quotes that are themselves free of foreign script missing from the source are used, so the
    displayed text is always source text. The model wording is kept in modelCondition."""
    quotes = [(e.get("quote") or "").strip() for e in node.get("evidence", [])]
    quotes = [q for q in quotes if q and not foreign_script(q, source)]
    if not quotes:
        return False
    node["modelCondition"] = node.get("condition")
    node["condition"] = " ".join(dict.fromkeys(quotes))
    node["conditionSource"] = "EVIDENCE_QUOTE"
    return True


def apply(tree_doc, eligibility_text, source_issues=(), submission_lists=()):
    """Annotate tree_doc in place and return the list of local issues."""
    issues = []
    tree = tree_doc.get("tree")
    if not tree:
        tree_doc["issueCheck"] = {"checksRun": [], "noIssueConfirmed": False,
                                  "note": "트리가 없어 점검하지 않음"}
        return issues
    nodes = {n["id"]: n for n in tree["nodes"]}

    for n in tree["nodes"]:
        if n["kind"] != "CONDITION":
            continue
        local = _local_type(n)
        model = n.get("modelRuleType")
        if model in RULE_TYPES and model != "UNKNOWN":
            n["ruleType"], n["ruleTypeSource"] = model, "MODEL"
            if model != local:
                n["issues"].append(f"RULE_TYPE_DIFFERS_FROM_LOCAL:{local}")
        else:
            n["ruleType"], n["ruleTypeSource"] = local, "LOCAL_RULE"
        foreign = foreign_script(n.get("condition"), eligibility_text)
        if foreign:
            replaced = _replace_with_evidence(n, eligibility_text)
            n["issues"].append("FOREIGN_SCRIPT_NOT_IN_SOURCE")
            issues.append({"code": "FOREIGN_SCRIPT_NOT_IN_SOURCE", "status": "OPEN", "source": "LOCAL_RULE",
                           "nodeIds": [n["id"]], "characters": "".join(foreign),
                           "conditionReplaced": replaced,
                           "text": "조건 문장에 원문에 없는 외국 문자(일본어·한자)가 섞임. "
                                   + ("조건 문구를 근거 원문으로 바꿈" if replaced else "근거 원문이 없어 바꾸지 못함. 확인 필요")})
        if non_atomic(n.get("condition")):
            n["issues"].append("POSSIBLY_NON_ATOMIC")
            issues.append({"code": "POSSIBLY_NON_ATOMIC", "status": "OPEN", "source": "LOCAL_RULE",
                           "nodeIds": [n["id"]], "text": "한 조건에 요건이 둘 이상일 수 있음. BE3 대조 전 분리 필요"})

    def logical_type(nid):
        n = nodes[nid]
        if n["kind"] == "CONDITION":
            return n["ruleType"]
        kinds = {logical_type(c) for c in n["children"] if c in nodes}
        n["ruleType"] = kinds.pop() if len(kinds) == 1 else "MIXED"
        n["ruleTypeSource"] = "DERIVED_FROM_CHILDREN"
        return n["ruleType"]

    if tree.get("rootId") in nodes:
        logical_type(tree["rootId"])

    if CONSORTIUM_ALLOWED.search(eligibility_text) and not MEMBER_RULE.search(eligibility_text):
        targets = [n["id"] for n in tree["nodes"]
                   if n["kind"] == "CONDITION" and n["ruleType"] == "PARTICIPATION_ELIGIBILITY"]
        for nid in targets:
            nodes[nid]["issues"].append("APPLICATION_SUBJECT_NOT_STATED")
        issues.append({"code": "APPLICATION_SUBJECT_NOT_STATED", "status": "OPEN", "source": "LOCAL_RULE",
                       "nodeIds": targets,
                       "text": "공동수급이 허용되지만 참가자격을 대표사·구성원 전원·컨소시엄 전체 중 누구에게 적용하는지 원문에 없음"})

    unknown_role = [n["id"] for n in tree["nodes"] if n.get("subjectRole") == "UNKNOWN"]
    if unknown_role:
        for nid in unknown_role:
            nodes[nid]["issues"].append("SUBJECT_ROLE_NOT_IN_CONTRACT")
        issues.append({"code": "SUBJECT_ROLE_NOT_IN_CONTRACT", "status": "OPEN", "source": "LOCAL_RULE",
                       "nodeIds": unknown_role,
                       "text": "적용 주체가 UNKNOWN이며 ERD subject_role 사전에 없는 값. ANY로 바꾸지 않고 저장 전 검토 필요"})
    links = submission_links(tree, submission_lists)
    for link in links:
        if link["status"] == "NOT_IN_SUBMISSION_LIST":
            issues.append({"code": "SUBMISSION_DUTY_NOT_LISTED", "status": "OPEN", "source": "LOCAL_RULE",
                           "nodeIds": [link["ruleNodeId"]], "blockIds": link["obligationBlockIds"],
                           "text": f"자격 원문에 '{link['documentName']}' 제출 의무가 있으나 제출서류 목록에서 찾지 못함"})
        if link["conditionNodeIds"]:
            for nid in link["conditionNodeIds"]:
                nodes[nid]["issues"].append("SUBMISSION_DUTY_IN_TREE")
            issues.append({"code": "SUBMISSION_DUTY_IN_TREE", "status": "OPEN", "source": "LOCAL_RULE",
                           "nodeIds": link["conditionNodeIds"],
                           "text": f"'{link['documentName']}' 제출 의무가 자격 조건 노드로 들어감. 삭제하지 않고 제출서류와 연결, "
                                   "기업 판정 포함 여부는 BE3 확인 필요"})
    tree_doc["submissionLinks"] = links
    issues.extend(source_issues)
    for n in tree["nodes"]:
        n["reviewRequired"] = bool(n["modelReviewRequired"] or n["issues"])
    tree_doc["localIssues"] = issues
    tree_doc["issueCheck"] = {
        "checksRun": LOCAL_CHECKS, "version": TREE_CHECKS_VERSION,
        "modelIssues": len(tree_doc.get("issues") or []), "localOpenIssues": len(issues),
        "noIssueConfirmed": False,
        "note": "모델·로컬 점검이 이슈를 내지 않아도 확인 완료가 아니다. 사람 검수 전까지 OPEN 상태를 유지한다.",
    }
    return issues
