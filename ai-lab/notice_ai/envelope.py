"""Run directory -> StructuringResult envelope (contract v1.2, spec sections 6-11A).

Moved from the contract tool `tools/build_examples.py` (Mapper). Differences: service IDs and document
IDs come from the request instead of stand-ins, and a budget-blocked stage keeps its refused reservation.
The envelope is sealed once (resultSchemaVersion + resultContentSha256) and never rebuilt for a resultId.
"""
import hashlib
import json
import math
from pathlib import Path

from .util import read_json

RESULT_SCHEMA_VERSION = "1.2"
SUPPORTED_RESULT_MAJORS = (1,)
RATE_VERSION = "user-rate-2026-10-29: input 0.02 / output 0.1 credit per token"

AREA = {"O": "OVERVIEW", "E": "ELIGIBILITY", "T": "TASK", "V": "EVALUATION", "S": "BID_SUBMISSION", "D": "DELIVERABLE"}
AREA_STATUS = {"NOT_FOUND_IN_DOCUMENT": "NOT_FOUND_IN_PROCESSED_INPUT"}
DOC_STATUS = {"FILE_NOT_FOUND": "DOWNLOAD_FAILED"}
REASONS = {"STAGE2_NOT_COMPLETED": "DERIVED_NOT_COMPLETED"}
ISSUE_CODE = {"SUBJECT_ROLE_NOT_IN_CONTRACT": "SUBJECT_ROLE_UNKNOWN", "INVALID_SUBJECT_ROLE": "SUBJECT_ROLE_UNKNOWN"}
ISSUE_ENUM = {"APPLICATION_SUBJECT_UNCLEAR", "APPLICATION_SUBJECT_NOT_STATED", "SUBJECT_ROLE_UNKNOWN",
              "POSSIBLY_NON_ATOMIC", "RULE_TYPE_DIFFERS_FROM_LOCAL", "SOURCE_DIFFERENCE", "SOURCE_CONFLICT",
              "NUMBER_NOT_IN_SOURCE", "REFERENCE_TIME_NOT_IN_SOURCE", "CONDITIONAL_APPLICATION_NOT_EXPLICIT",
              "SUBMISSION_DUTY_NOT_LISTED", "SUBMISSION_DUTY_IN_TREE"}
FORMATS = ("PDF", "HWP", "HWPX")


# ---- sealing (spec 11A) ------------------------------------------------------------------------------
def canonical_json(obj):
    """RFC 8785 (JCS) for the value ranges of this contract: sorted keys, no whitespace, UTF-8 as is,
    integral floats as integers, other floats in shortest round-trip form."""
    if isinstance(obj, dict):
        return "{" + ",".join(json.dumps(k, ensure_ascii=False) + ":" + canonical_json(obj[k]) for k in sorted(obj)) + "}"
    if isinstance(obj, list):
        return "[" + ",".join(canonical_json(x) for x in obj) + "]"
    if isinstance(obj, float):
        if not math.isfinite(obj):
            raise ValueError("non-finite number")
        if obj.is_integer() and abs(obj) < 1e21:
            return str(int(obj))
        if not 1e-6 <= abs(obj) < 1e21:
            raise ValueError(f"number outside the supported JCS range: {obj!r}")
        return repr(obj)
    return json.dumps(obj, ensure_ascii=False)


def content_sha256(env):
    body = {k: v for k, v in env.items() if k != "resultContentSha256"}
    return hashlib.sha256(canonical_json(body).encode("utf-8")).hexdigest()


def seal(env):
    env["resultSchemaVersion"] = RESULT_SCHEMA_VERSION
    env["resultContentSha256"] = content_sha256(env)
    return env


def _opt(path):
    return read_json(path) if Path(path).exists() else None


def usage_rows(run_dir, ai_job_id, model, stages=None, only_finished=False):
    """One row per stage (usageId = aiJobId:STAGE). only_finished: rows for stages that have an outcome so far
    (status responses while running or after a cancel). A refused (budget-blocked) stage keeps its reservation."""
    run_dir = Path(run_dir)
    stages = stages or {}
    out = []
    for stage in ("stage1", "stage2"):
        sdir = run_dir / stage
        pre = _opt(sdir / "preflight.json")
        m = _opt(sdir / "measurement.json")
        blocked = (stages.get(stage) or {}).get("reason") == "BUDGET_BLOCKED"
        if only_finished and not (m or blocked or (sdir / "error.json").exists()):
            continue
        base = {"usageId": f"{ai_job_id}:{stage.upper()}", "stage": stage.upper(), "model": model,
                "reservedCredits": pre["reservedCredits"] if pre else 0.0, "rateVersion": RATE_VERSION,
                "dashboardVerified": False}
        if m and m["source"] == "LIVE":
            resp = _opt(sdir / "response.json") or {}
            out.append(dict(base, callSource="LIVE", responseId=resp.get("id"), inputTokens=m["usage"].get("input_tokens"),
                            outputTokens=m["usage"].get("output_tokens"), chargeBasis="MEASURED_USAGE",
                            measuredCredits=m["calculatedCredits"], conservativeCredits=m["calculatedCredits"],
                            elapsedSeconds=m["elapsedSeconds"]))
        elif m and m["source"] == "CACHE":
            out.append(dict(base, callSource="CACHE", responseId=None, inputTokens=None, outputTokens=None,
                            reservedCredits=0.0, chargeBasis="NO_CHARGE_CACHE", measuredCredits=None,
                            conservativeCredits=0.0, elapsedSeconds=None))
        elif (sdir / "error.json").exists():
            out.append(dict(base, callSource="LIVE", responseId=None, inputTokens=None, outputTokens=None,
                            chargeBasis="UNKNOWN_NO_USAGE", measuredCredits=None,
                            conservativeCredits=base["reservedCredits"], elapsedSeconds=None))
        else:
            out.append(dict(base, callSource="NOT_CALLED", responseId=None, inputTokens=None, outputTokens=None,
                            reservedCredits=base["reservedCredits"] if blocked else 0.0, chargeBasis="NOT_CALLED",
                            measuredCredits=None, conservativeCredits=0.0, elapsedSeconds=None))
    return out


def peak_committed(usage):
    """Largest (spent before the stage + that stage's reservation) over the stages that were called."""
    spent, peak = 0.0, 0.0
    for u in usage:
        if u["chargeBasis"] in ("MEASURED_USAGE", "UNKNOWN_NO_USAGE"):
            peak = max(peak, spent + u["reservedCredits"])
        spent += u["conservativeCredits"]
    return round(peak, 4)


class Mapper:
    """Maps one run directory to a StructuringResult envelope.

    ids: serviceJobId, aiJobId, attemptNo, noticeId, noticeVersionId.
    doc_map: local document id (J1, D1 ...) -> {"documentId": uuid, "contentVersion": int}.
    """

    def __init__(self, run_dir, ids, doc_map, budget_req, input_selection_ref=None):
        self.dir = Path(run_dir)
        self.r = read_json(self.dir / "result.json")
        self.ids = ids
        self.doc_map = doc_map
        self.budget_req = budget_req
        self.input_selection_ref = input_selection_ref
        self.doc_sha = {d["documentId"]: d["blocksSha256"] for d in self.r["documents"]}
        self.evidence = {}

    def doc(self, local):
        return self.doc_map[local]["documentId"]

    def version(self, local):
        return self.doc_map[local]["contentVersion"]

    def key(self, doc_local, block_id):
        return f"{block_id}@{(self.doc_sha[doc_local] or '')[:12]}"

    # ---- evidence ----------------------------------------------------------
    def add_span(self, s):
        k = s["spanKey"]
        if k not in self.evidence:
            loc = s.get("location") or {}
            also = []
            for a in s.get("alsoAppearsAt") or []:
                ak = self.key(a["documentId"], a["blockId"])
                also.append(ak)
                self.add_span({"spanKey": ak, "blockId": a["blockId"], "documentId": a["documentId"],
                               "location": a.get("location"), "quote": s["quote"], "quoteSha256": s["quoteSha256"]})
            self.evidence[k] = {
                "evidenceKey": k, "documentId": self.doc(s["documentId"]), "contentVersion": self.version(s["documentId"]),
                "blockId": s["blockId"],
                "location": {"page": loc.get("page"), "paragraph": loc.get("paragraph"), "block": loc.get("block"),
                             "bbox": loc.get("bbox")},
                "quote": s["quote"], "quoteSha256": s["quoteSha256"], "alsoAppearsAt": also}
        return k

    def block_key(self, block_id):
        doc_local = block_id.split("-")[0]
        k = self.key(doc_local, block_id)
        return k if k in self.evidence else None

    # ---- sections ----------------------------------------------------------
    def documents(self):
        out = []
        for d in self.r["documents"]:
            out.append({"documentId": self.doc(d["documentId"]), "contentVersion": self.version(d["documentId"]),
                        "fileSha256": d["fileSha256"], "fileFormat": d["format"] if d["format"] in FORMATS else "OTHER",
                        "inputStatus": DOC_STATUS.get(d["status"], d["status"]), "parserVersion": d["parserVersion"],
                        "blocksSha256": d["blocksSha256"], "blockCount": d["blockCount"], "error": d["error"]})
        return out

    def items(self):
        c = _opt(self.dir / "classified-items.json")
        out = []
        for it in (c or {}).get("items", []):
            out.append({"itemId": it["itemKey"], "area": AREA[it["area"]], "modelArea": AREA[it.get("modelArea", it["area"])],
                        "areaSource": "MODEL" if it.get("areaSource", "MODEL") == "MODEL" else "LOCAL_CONTEXT_RULE",
                        "title": next((l.strip() for l in it["text"].splitlines() if l.strip()), "")[:80],
                        "text": it["text"], "evidenceKeys": [self.add_span(s) for s in it["evidence"]["spans"]],
                        "reviewRequired": it["reviewRequired"]})
        return out

    def areas(self):
        out = {}
        for name, a in self.r["areaStatuses"].items():
            hints = []
            for h in a.get("possibleOmissions") or []:
                if "headingBlockId" in h:
                    hints.append({"code": "SECTION_NOT_SELECTED" if h.get("status") == "NOT_SELECTED" else "SECTION_PARTIALLY_SELECTED",
                                  "headingEvidenceKey": self.block_key(h["headingBlockId"]), "text": h["heading"]})
                else:
                    hints.append({"code": "KEYWORD_PRESENT_AREA_EMPTY", "headingEvidenceKey": None, "text": h["keyword"]})
            out[name] = {"status": AREA_STATUS.get(a["status"], a["status"]), "reason": a.get("reason"),
                         "itemCount": a.get("itemCount"), "reviewRequired": a.get("reviewRequired", False),
                         # dict.fromkeys: the local run lists an item twice when two corrections touch it
                         "localCorrections": list(dict.fromkeys(a.get("localCorrections") or [])),
                         "possibleOmissions": hints}
        return out

    def tree(self):
        doc = _opt(self.dir / "eligibility-tree.json")
        derived = self.r["derivedStatuses"]["ELIGIBILITY_TREE"]
        if not doc or not doc.get("tree"):
            status = AREA_STATUS.get(derived["status"], derived["status"])
            return {"status": status, "reason": derived.get("reason"), "rootNodeId": None,
                    "nodeCount": 0 if status == "NOT_FOUND_IN_PROCESSED_INPUT" else None, "nodes": [],
                    "automaticDecisionAllowed": False}, doc
        t = doc["tree"]
        nodes = {n["id"]: n for n in t["nodes"]}
        parents = {c: n["id"] for n in t["nodes"] for c in n["children"]}
        mandatory = {}

        def walk(nid, m):
            mandatory[nid] = m
            for c in nodes[nid]["children"]:
                walk(c, m and nodes[nid]["op"] == "AND")
        walk(t["rootId"], True)
        out = []
        for n in t["nodes"]:
            eff = n.get("effectiveAppliesWhen")
            scope = n.get("applicationScope", "UNKNOWN")
            siblings = nodes[parents[n["id"]]]["children"] if n["id"] in parents else [n["id"]]
            out.append({
                "nodeId": n["id"], "parentNodeId": parents.get(n["id"]), "kind": n["kind"], "logicalOperator": n["op"],
                "order": siblings.index(n["id"]), "conditionText": n["condition"],
                "ruleType": n.get("ruleType") or "UNKNOWN", "ruleTypeSource": n.get("ruleTypeSource") or "LOCAL_RULE",
                "subjectRole": n["subjectRole"], "subjectRoleSource": n.get("subjectRoleSource") or "MODEL",
                "appliesWhen": {"text": eff, "inherited": not n.get("appliesWhen")} if eff else None,
                "applicationScope": scope,
                "applicationScopeBasis": ("NO_CONDITION_STATED" if not eff else
                                          "EXPLICIT_CONDITION" if scope == "CONSORTIUM" else "UNCLEAR_CONDITION"),
                "isMandatoryInScope": mandatory.get(n["id"], False),
                "referenceTime": {"text": n["referenceTime"], "basisDate": n["basisDate"]} if n["referenceTime"] else None,
                "exceptions": None,
                "evidenceKeys": [self.add_span(s) for s in n["evidence"]],
                "equivalentEvidenceKeys": [self.add_span(s) for s in n.get("equivalentSources") or []],
                "reviewRequired": n["reviewRequired"],
                "issueCodes": list(dict.fromkeys(ISSUE_CODE.get(i.split(":")[0], i.split(":")[0]) for i in n["issues"])),
            })
        return {"status": doc["status"], "reason": None, "rootNodeId": t["rootId"], "nodeCount": doc["nodeCount"],
                "nodes": out, "automaticDecisionAllowed": False}, doc

    def summary(self):
        s = _opt(self.dir / "summary.json")
        d = self.r["derivedStatuses"]["SUMMARY"]
        if not s:
            return {"status": d["status"], "reason": d.get("reason"), "text": None, "evidenceKeys": [],
                    "humanReview": "PENDING"}
        units = read_json(self.dir / "source-map.json")["units"]
        by_key = {u["unitKey"]: u for u in units}
        keys = []
        for uk in s.get("sourceUnitKeys", []):
            for bid in by_key[uk]["blockIds"]:
                k = self.block_key(bid)
                if k:
                    keys.append(k)
        return {"status": s["status"], "reason": s.get("reason"), "text": s["text"] if s["status"] == "AI_DRAFT" else None,
                "evidenceKeys": list(dict.fromkeys(keys)), "humanReview": "PENDING"}

    def evaluation(self):
        pts = _opt(self.dir / "evaluation-points.json") or []
        c = _opt(self.dir / "classified-items.json") or {"items": []}
        spans = {s["spanKey"]: s for i in c["items"] for s in i["evidence"]["spans"]}
        out = []
        for p in pts:
            for cand in p["candidates"]:
                out.append({"itemId": f"{p['itemKey']}-{cand['key']}", "sourceItemId": p["itemKey"],
                            "parentItemId": f"{p['itemKey']}-{cand['parent']}" if cand.get("parent") else None,
                            "level": cand["role"], "title": cand["label"] or None,
                            "officialPoints": cand["officialPoints"], "countInSum": cand["countInSum"],
                            "evidenceKeys": [self.add_span(spans[k]) for k in cand["spanKeys"] if k in spans]})
        return out

    def submission_documents(self):
        sd = _opt(self.dir / "submission-documents.json") or {"lists": []}
        out = []
        for lst in sd["lists"]:
            for x in lst["items"]:
                out.append({"itemId": f"S-DOC-{lst['documentId']}-{x['no']}", "documentId": self.doc(lst["documentId"]),
                            "listHeading": lst["heading"], "order": x["no"], "title": x["text"], "copies": x["copies"],
                            "formRef": x["formRef"], "appliesWhen": x["appliesWhen"],
                            "isConditional": x["appliesWhen"] is not None, "isRequired": None,
                            "submissionPhase": "BID_OR_PROPOSAL", "source": "LOCAL_LIST_PARSER",
                            "evidenceKeys": [k for k in map(self.block_key, x["blockIds"]) if k]})
        return out

    def rule_submission_links(self, tree_doc):
        """NOT_CHECKED when the duty-link check did not run: no list is not 'no duty'."""
        if not tree_doc or "submissionLinks" not in tree_doc:
            return {"status": "NOT_CHECKED", "items": None}
        out = []
        for n, l in enumerate(tree_doc["submissionLinks"], 1):
            out.append({"linkId": f"RSL-{n}", "classification": l["classification"], "documentName": l["documentName"],
                        "obligationText": l["obligationText"],
                        "obligationEvidenceKeys": [k for k in map(self.block_key, l["obligationBlockIds"]) if k],
                        "ruleNodeId": l["ruleNodeId"], "ruleAppliesWhen": l["ruleAppliesWhen"],
                        "submissionItemIds": [f"S-DOC-{x['documentId']}-{x['no']}" for x in l["submissionItems"]],
                        "conditionNodeIds": l["conditionNodeIds"], "status": l["status"]})
        return {"status": "CHECKED", "items": out}

    def issues(self, tree_doc):
        raw = [dict(i, source="MODEL") for i in (tree_doc or {}).get("issues") or []]
        raw += (tree_doc or {}).get("localIssues") or (self.r.get("localReview") or {}).get("openIssues") or []
        out = []
        for n, i in enumerate(raw, 1):
            orig = i.get("code") or "MODEL_OTHER"
            code = ISSUE_CODE.get(orig, orig)
            code = code if code in ISSUE_ENUM else "MODEL_OTHER"
            out.append({"issueId": f"iss-{n}", "code": code, "originalCode": None if code == orig else orig,
                        "source": "MODEL" if i.get("source") == "MODEL" else "LOCAL_RULE", "status": "OPEN",
                        "targets": {"nodeIds": i.get("nodeIds") or [], "itemIds": [],
                                    "evidenceKeys": [k for k in map(self.block_key, i.get("blockIds") or []) if k]},
                        "text": i["text"]})
        checks = (tree_doc or {}).get("issueCheck", {}).get("checksRun") or ["SOURCE_DIFFERENCE", "SOURCE_CONFLICT"]
        return out, {"checksRun": checks, "noIssueConfirmed": False}

    def envelope(self):
        r = self.r
        items = self.items()
        tree, tree_doc = self.tree()
        issues, check = self.issues(tree_doc)
        usage = usage_rows(self.dir, self.ids["aiJobId"], r["versions"]["model"], r.get("stages"))
        pending = []
        for p in r["pendingParts"]:
            if p["part"] == "STAGE2_TREE_AND_SUMMARY":
                pending += [{"part": x, "status": p["status"], "reason": p["reason"]} for x in ("ELIGIBILITY_TREE", "SUMMARY")]
            else:
                pending.append({"part": p["part"], "status": p["status"], "reason": p.get("reason")})
        env = {
            "serviceJobId": self.ids["serviceJobId"], "aiJobId": self.ids["aiJobId"], "attemptNo": self.ids["attemptNo"],
            "noticeId": self.ids["noticeId"], "noticeVersionId": self.ids["noticeVersionId"], "resultId": r["resultId"],
            "inputSelectionRef": self.input_selection_ref,
            "versions": {"pipelineVersion": r["versions"]["pipelineVersion"], "schemaVersion": r["versions"]["schemaVersion"],
                         "model": r["versions"]["model"], "structuringProfile": r["profile"],
                         "segmentationVersion": r["versions"]["segmentationVersion"],
                         "stage1PromptVersion": r["versions"]["stage1PromptVersion"],
                         "stage2PromptVersion": r["versions"]["stage2PromptVersion"],
                         "postProcessing": (r.get("localReview") or {}).get("versions") or {"context": None, "treeChecks": None}},
            "inputManifestSha256": r["inputManifestSha256"], "documents": self.documents(),
            "completeness": r["overallStatus"],
            "completenessReasons": [REASONS.get(r["overallReason"], r["overallReason"])] if r["overallReason"] else [],
            "pendingParts": pending, "humanReview": "PENDING", "areas": self.areas(), "items": items,
            "eligibilityTree": tree, "summary": self.summary(), "evaluationCriteria": self.evaluation(),
            "taskWeightCandidates": {"status": "NOT_IMPLEMENTED", "items": None},
            "submissionDocuments": self.submission_documents(),
            "ruleSubmissionLinks": self.rule_submission_links(tree_doc),
            "evidence": None, "issues": issues, "issueCheck": check, "usage": usage,
            "budget": dict(self.budget_req, budgetHold=r.get("budgetHold", False),
                           peakCommittedThisRun=peak_committed(usage),
                           measuredThisRun=round(sum(u["measuredCredits"] or 0 for u in usage), 4),
                           conservativeThisRun=round(sum(u["conservativeCredits"] for u in usage), 4)),
            "createdAt": r["createdAt"][:19] + "Z",
        }
        env["evidence"] = sorted(self.evidence.values(), key=lambda e: e["evidenceKey"])
        return seal(env)
