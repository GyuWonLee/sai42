"""Stored public J responses -> postprocess request, and the reference replay with notice_ai.pipeline.

J (public notice) blocks predate the common ParsedDocument contract: they have no contentVersion,
parseResultId or textSha256. This adapter fills contentVersion=1 and parseResultId="replay-<docId>" as
stand-ins and computes textSha256; manifest fields come from the same load_extracted the pipeline used.
Read-only on ai-lab/runs: cache entries are copied into a temporary directory for the reference run.
"""
import shutil
import tempfile
from pathlib import Path
from unittest.mock import patch

from .. import adapter, pipeline
from ..ingest import input_manifest, load_extracted
from ..prompts import profile as load_profile
from ..util import read_json, sha256_text

AI_LAB = Path(__file__).resolve().parents[2]
J_INPUT = AI_LAB / "runs/20261029-gms-cost-J-02-compact/input.json"
J_MANIFEST = AI_LAB / "runs/20261029-gms-cost-J-02-compact/manifest.json"
CACHE = AI_LAB / "runs/notice-ai/cache"
J_CACHE = {  # stored live responses (public notice J), see notice_ai/tests/test_regression.py
    "v3": ("39e90045e95d88ffe1850cad3de700a5e491ecbabf5a2584fc7dc67bf0ba9b9c",   # run 20261029-145743-live-25f115
           "70b56ff882cf4ebe11c5a2113ec67104fb44ab061477a32ebe9e8fd603f6d808"),  # run 20261029-163759-live-afd3dc
    "v2": ("c04ef40f8c6405855638b10462d3c56417a6447615ddf4bb99bcdd07e5373cdc",   # run 20261029-141945-live-608c59
           "74d825b478a19847e3afaa89df1236407261ecc1c16ebe0b6d9cd4d6b7a895cc"),
}


def available(profile="v3"):
    return J_INPUT.exists() and J_MANIFEST.exists() and all((CACHE / f"{k}.json").exists() for k in J_CACHE[profile])


def entries(profile="v3"):
    return [read_json(CACHE / f"{k}.json") for k in J_CACHE[profile]]


def build_request(profile="v3", scope="FULL", stages=("stage1", "stage2"), request_id="pp-J-replay"):
    notice = load_extracted(J_INPUT, J_MANIFEST)
    manifest = input_manifest(notice)
    prof = load_profile(profile)
    docs = [{"documentId": d["documentId"], "contentVersion": 1, "parseResultId": f"replay-{d['documentId']}",
             "format": d["format"], "fileSha256": d["fileSha256"], "parserVersion": d["parserVersion"],
             "documentStatus": d["status"], "blocksSha256": d["blocksSha256"], "blockCount": d["blockCount"]}
            for d in notice["documents"]]
    blocks = [{"blockId": b["blockId"], "documentId": b["documentId"], "location": b["location"], "text": b["text"],
               "textSha256": sha256_text(b["text"])} for b in notice["blocks"]]
    s1, s2 = entries(profile)
    stage_in = {}
    for name, e in (("stage1", s1), ("stage2", s2)):
        stage_in[name] = ({"status": "RESPONDED", "requestSha256": e["keyMaterial"]["requestSha256"],
                           "response": e["response"]} if name in stages else
                          {"status": "NOT_EXECUTED", "reason": "NOT_CALLED_YET"})
    return {
        "requestId": request_id, "postprocessSchemaMajor": 0, "noticeVersionId": "public-J",
        "structuringAttemptId": f"J-{profile}-stored",
        "extraction": {"profile": profile, "schemaVersion": "notice-structure-0.1",
                       "segmentationVersion": prof["segmentation"], "stage1PromptVersion": prof["stage1PromptVersion"],
                       "stage2PromptVersion": prof["stage2PromptVersion"]},
        "requestedAreas": prof["stage1Areas"], "sourceScope": scope,
        "sourceManifest": {"title": notice["title"], "documents": docs, "inputManifestSha256": manifest["sha256"]},
        "blocks": blocks, "stages": stage_in,
    }


def referenced_only(full_request, full_result):
    """REFERENCED_ONLY variant of a FULL request: promptUnits from the stage-1 nextModelRequest-equivalent
    rebuild, and only the blocks of units that usable stage-1 rows select."""
    from .postprocess_models import PostprocessRequest
    from . import source
    req = PostprocessRequest.model_validate(full_request)
    prof = source.check_extraction(req)
    src = source.build(req, prof)
    units = source.unit_index(src["source_map"])
    chosen = {n for it in full_result["items"] for n in range(it["unitRange"][0], it["unitRange"][1] + 1)}
    want = {b for u in units if u["n"] in chosen for b in u["blockIds"]}
    out = dict(full_request, sourceScope="REFERENCED_ONLY", promptUnits=units,
               blocks=[b for b in full_request["blocks"] if b["blockId"] in want])
    return out


def reference_run(profile="v3"):
    """notice_ai.pipeline.run in replay mode on copies of the stored responses. Returns (tmpdir, run_dir, result)."""
    tmp = tempfile.TemporaryDirectory()
    runs = Path(tmp.name) / "runs"
    (runs / "cache").mkdir(parents=True)
    for k in J_CACHE[profile]:
        shutil.copy(CACHE / f"{k}.json", runs / "cache" / f"{k}.json")
    with patch.object(adapter, "call") as call:
        run_dir, result = pipeline.run(load_extracted(J_INPUT, J_MANIFEST), runs, "replay", profile,
                                       notice_key="J-evidence-api-replay")
        assert not call.called
    return tmp, run_dir, result


def _strip_node(n):
    return {k: v for k, v in n.items() if k not in ("evidence", "equivalentSources")}


def _ref_items(items):
    return [{"itemKey": i["itemKey"], "area": i["area"], "modelArea": i.get("modelArea", i["area"]),
             "areaSource": i.get("areaSource", "MODEL"), "unitRange": i["unitRange"], "unitKeys": i["unitKeys"],
             "spanKeys": [s["spanKey"] for s in i["evidence"]["spans"]],
             "quotes": [s["quote"] for s in i["evidence"]["spans"]], "text": i["text"],
             "reviewRequired": bool(i["reviewRequired"])} for i in items]


def _our_items(result):
    from ..status import AREA_NAMES
    code = {v: k for k, v in AREA_NAMES.items()}
    ev = result["evidence"]
    return [{"itemKey": i["itemKey"], "area": code[i["area"]], "modelArea": code[i["modelArea"]],
             "areaSource": i["areaSource"], "unitRange": i["unitRange"], "unitKeys": i["unitKeys"],
             "spanKeys": i["evidenceKeys"], "quotes": [ev[k]["quote"] for k in i["evidenceKeys"]], "text": i["text"],
             "reviewRequired": i["reviewRequired"]} for i in result["items"]]


def compare(result, run_dir, ref):
    """Section-by-section comparison with a pipeline replay run. Fields that differ by construction
    (resultId-based basedOn, run ids, cost/ledger) are excluded and listed in `excluded`."""
    from ..envelope import AREA_STATUS
    run_dir = Path(run_dir)
    out = {}

    def check(name, ours, theirs):
        try:
            ours, theirs = ours(), theirs()
        except FileNotFoundError:
            out[name] = "REFERENCE_FILE_MISSING"
            return
        out[name] = "MATCH" if ours == theirs else {"status": "DIFF", "ours": _brief(ours), "reference": _brief(theirs)}

    def f(name):
        return read_json(run_dir / name)

    from ..util import sha256_json
    tree_nodes = lambda: f("eligibility-tree.json")["tree"]["nodes"]
    ours_nodes = result["eligibilityTree"]["tree"]["nodes"]
    check("items(classified)", lambda: _our_items(result), lambda: _ref_items(f("classified-items.json")["items"]))
    check("areaCorrections", lambda: result["areaCorrections"], lambda: f("classified-items.json")["corrections"])
    check("rejectedSelections", lambda: result["rejectedSelections"], lambda: f("stage1/restored.json")["validationErrors"])
    check("duplicateSelections", lambda: result["duplicateSelections"],
          lambda: f("stage1/restored.json")["duplicateSelections"])
    check("evaluationPoints", lambda: result["evaluationPoints"], lambda: f("evaluation-points.json"))
    check("sectionCoverage", lambda: {k: result["sectionCoverage"][k] for k in ("sections", "hints")},
          lambda: {k: f("section-coverage.json")[k] for k in ("sections", "hints")})
    check("submissionDocuments", lambda: {k: result["submissionDocuments"][k] for k in ("lists", "issues")},
          lambda: {k: f("submission-documents.json")[k] for k in ("lists", "issues")})
    check("tree.nodes(without evidence objects)",
          lambda: [{k: v for k, v in n.items() if k not in ("evidenceKeys", "equivalentEvidenceKeys", "conditionSource")}
                   for n in ours_nodes], lambda: [_strip_node(n) for n in tree_nodes()])
    check("tree.nodeEvidence(spanKeys)", lambda: [n["evidenceKeys"] for n in ours_nodes],
          lambda: [[e["spanKey"] for e in n["evidence"]] for n in tree_nodes()])
    check("tree.equivalentSources(spanKeys)", lambda: [n["equivalentEvidenceKeys"] for n in ours_nodes],
          lambda: [[e["spanKey"] for e in n.get("equivalentSources", [])] for n in tree_nodes()])
    skip = ("tree", "rejectedTree", "basedOn")
    check("tree.document(other fields)", lambda: {k: v for k, v in result["eligibilityTree"].items() if k not in skip},
          lambda: {k: v for k, v in f("eligibility-tree.json").items() if k not in skip})
    check("summary", lambda: {k: v for k, v in result["summary"].items() if k != "basedOn"},
          lambda: {k: v for k, v in f("summary.json").items() if k != "basedOn"})

    def ref_areas():
        out_ = {n: dict(a, status=AREA_STATUS.get(a["status"], a["status"])) for n, a in ref["areaStatuses"].items()}
        for a in out_.values():
            if "localCorrections" in a:
                a["localCorrections"] = list(dict.fromkeys(a["localCorrections"]))
        return out_
    check("areas", lambda: {n: {k: v for k, v in a.items() if k != "completeness"} for n, a in result["areas"].items()},
          ref_areas)
    check("overallStatus", lambda: [result["overallStatus"], result["overallReason"]],
          lambda: [ref["overallStatus"], ref["overallReason"]])
    check("derivedStatuses", lambda: result["derivedStatuses"], lambda: ref["derivedStatuses"])
    check("pendingParts", lambda: result["pendingParts"], lambda: ref["pendingParts"])
    check("stage1 request", lambda: result["stages"]["stage1"]["requestSha256"],
          lambda: sha256_json(f("stage1/request.json")))
    check("stage2 request", lambda: result["stages"]["stage2"]["requestSha256"],
          lambda: sha256_json(f("stage2/request.json")))
    out["excluded"] = ["eligibilityTree.basedOn / summary.basedOn (reference uses a random resultId)",
                       "runId, resultId, attemptNo, cost, ledger, createdAt (run bookkeeping, not post-processing)"]
    return out


def _brief(v):
    import json
    text = json.dumps(v, ensure_ascii=False)
    return text if len(text) <= 400 else text[:400] + f"... ({len(text)} chars)"
