"""Run orchestration. Every run writes a new directory; no stage output is replaced.

Modes
  prepare  parse, segment, build requests, budget check, cache lookup. No network.
  replay   use only cache entries that match the full request identity. No network.
  live     cache first; on miss call Sol once per stage if the budget passes. No retry.
"""
import uuid
from datetime import datetime, timezone
from pathlib import Path

from . import MODEL, PIPELINE_VERSION, SCHEMA_VERSION, adapter, budget, context, ledger, contract_map, evaluation, stage1, stage2, tree_checks
from .cache import HIT, MISS, ResponseCache, key_material, response_text
from .ingest import PARSED, input_manifest, load_extracted
from .prompts import OVERVIEW_MAX_CHARS, STAGE2_MAX_OUTPUT, profile as load_profile
from .segment import segment
from .status import FAILED, NOT_EXECUTED, NOT_REQUESTED, SUCCEEDED, area_statuses, overall
from .util import read_json, sha256_json, sha256_text, write_new_json

MODES = ("prepare", "replay", "live")
DEFAULT_BUDGET = 1200.0


def default_notice_key(title):
    return "notice-" + sha256_text(title)[:12]


def _execute(stage, request, material, mode, cache, pre, prof, stage_dir, guard):
    lookup, key, entry = cache.lookup(material, request)
    write_new_json(stage_dir / "cache-lookup.json", {"result": lookup, "cacheKey": key, "keyMaterial": material})
    if mode != "live" or lookup == HIT:
        # Preview only: no reservation is taken when no call can follow.
        write_new_json(stage_dir / "scope-budget.json", guard["ledger"].check(guard["scope"], pre["reservedCredits"]))
    if mode == "prepare":
        return {"status": "NOT_EXECUTED", "reason": "PREPARE_ONLY", "cache": lookup}, None, 0.0
    if lookup == HIT:
        write_new_json(stage_dir / "response.json", entry["response"])
        write_new_json(stage_dir / "measurement.json", {"source": "CACHE", "cacheKey": key, "origin": entry["origin"],
                                                        "originalMeasurement": entry["measurement"],
                                                        "creditsChargedThisRun": 0.0})
        return {"status": "COMPLETED", "source": "CACHE", "cacheKey": key}, entry["response"], 0.0
    if mode == "replay":
        return {"status": "NOT_EXECUTED", "reason": "CACHE_MISS" if lookup == MISS else "CACHE_MISMATCH",
                "cache": lookup}, None, 0.0
    if not prof["liveAllowed"]:
        return {"status": "NOT_EXECUTED", "reason": "LIVE_NOT_ALLOWED_FOR_PROFILE"}, None, 0.0
    if pre["status"] != budget.PASS:
        return {"status": "NOT_EXECUTED", "reason": "BUDGET_BLOCKED",
                "cumulativeReservedCredits": pre["cumulativeReservedCredits"], "budgetCredits": pre["budgetCredits"]}, None, 0.0
    book, rid = guard["ledger"], f"{guard['runId']}:{stage}"
    held = book.reserve(guard["scope"], rid, pre["reservedCredits"], guard["runId"], stage)
    write_new_json(stage_dir / "scope-budget.json", held)
    if held["status"] != ledger.PASS:
        return {"status": "NOT_EXECUTED", "reason": "BUDGET_BLOCKED", "budgetLevel": "SCOPE", "scope": guard["scope"],
                "cumulativeWithReservation": held["cumulativeWithReservation"],
                "limitCredits": held["limitCredits"]}, None, 0.0
    try:
        response, elapsed = adapter.call(request)
    except adapter.CallFailed as ex:
        write_new_json(stage_dir / "error.json", {"code": ex.code, "detail": ex.detail})
        book.fail_unknown(rid, ex.code)
        return {"status": "FAILED", "reason": ex.code}, None, 0.0
    except BaseException:
        book.fail_unknown(rid, "UNEXPECTED_EXCEPTION")
        raise
    write_new_json(stage_dir / "response.json", response)
    usage = response.get("usage") or {}
    charged = budget.credits(usage)
    book.settle(rid, response.get("id") or rid, charged)
    measurement = {"source": "LIVE", "model": MODEL, "status": response.get("status"), "usage": usage,
                   "calculatedCredits": charged, "elapsedSeconds": elapsed, "creditsChargedThisRun": charged,
                   "estimatedInputTokens": pre["inputTokenEstimate"],
                   "actualMinusEstimatedInputTokens": usage.get("input_tokens", 0) - pre["inputTokenEstimate"],
                   "dashboardDeductionVerified": False}
    write_new_json(stage_dir / "measurement.json", measurement)
    if response.get("status") != "completed":
        return {"status": "FAILED", "reason": "INCOMPLETE_RESPONSE"}, None, charged
    try:
        key = cache.store(material, request, response, measurement, {"kind": "LIVE", "run": str(stage_dir.parent)})
    except ValueError:
        return {"status": "FAILED", "reason": "INVALID_JSON_OUTPUT"}, None, charged
    return {"status": "COMPLETED", "source": "LIVE", "cacheKey": key}, response, charged


def run(notice_input, runs_root, mode, profile_name="v2", budget_credits=DEFAULT_BUDGET, notice_key=None,
        registry=None, budget_scope=None, cache_root=None, ledger_root=None, progress=None):
    """cache_root/ledger_root default to runs_root/cache and runs_root/ledger (CLI behaviour).
    progress(stage) is called at stage boundaries; it may raise to stop before the next model stage."""
    if mode not in MODES:
        raise ValueError(f"mode must be one of {MODES}")
    runs_root = Path(runs_root)
    step = progress or (lambda stage: None)
    prof = load_profile(profile_name)
    manifest = input_manifest(notice_input)
    notice_key = notice_key or default_notice_key(notice_input["title"])
    run_id = f"{datetime.now().strftime('%Y%m%d-%H%M%S')}-{mode}-{uuid.uuid4().hex[:6]}"
    run_dir = runs_root / run_id
    run_dir.mkdir(parents=True, exist_ok=False)
    attempt = registry.issue_attempt(notice_key) if registry and mode != "prepare" else None
    result = {
        "runId": run_id, "resultId": f"res-{uuid.uuid4()}", "noticeKey": notice_key, "attemptNo": attempt,
        "mode": mode, "profile": prof["name"], "createdAt": datetime.now(timezone.utc).isoformat(),
        "versions": {"pipelineVersion": PIPELINE_VERSION, "schemaVersion": SCHEMA_VERSION, "model": MODEL,
                     "segmentationVersion": prof["segmentation"], "stage1PromptVersion": prof["stage1PromptVersion"],
                     "stage2PromptVersion": prof["stage2PromptVersion"],
                     "parserVersions": sorted({d["parserVersion"] or "" for d in manifest["documents"]})},
        "inputManifestSha256": manifest["sha256"], "documents": notice_input["documents"],
        "humanReview": "PENDING",
    }
    write_new_json(run_dir / "input-manifest.json", dict(manifest, source=notice_input["source"]))
    cache = ResponseCache(Path(cache_root) if cache_root else runs_root / "cache")
    estimator = budget.Estimator()
    guard = {"ledger": ledger.Ledger(Path(ledger_root) if ledger_root else runs_root / "ledger"), "runId": run_id,
             "scope": budget_scope or ledger.default_scope(notice_key, prof["name"])}
    requested = prof["stage1Areas"]
    restored, tree_doc, summary, points = None, None, None, None
    classified, corrections, coverage_hints, source_issues, sub_lists = None, [], [], [], []
    stage1_state = {"status": "NOT_EXECUTED", "reason": "NO_USABLE_INPUT"}
    stage2_state = {"status": "NOT_EXECUTED", "reason": "STAGE1_NOT_AVAILABLE"}
    charged = 0.0

    usable = [d for d in notice_input["documents"] if d["status"] == PARSED]
    if usable:
        step("SEGMENTING")
        source_map = segment(notice_input, prof["segmentation"], manifest["sha256"])
        write_new_json(run_dir / "source-map.json", source_map)
        s1 = run_dir / "stage1"
        s1.mkdir()
        req1 = stage1.build_request(source_map, prof["stage1Instructions"])
        pre1 = budget.preflight(req1, estimator, budget_credits, 0.0)
        write_new_json(s1 / "request.json", req1)
        write_new_json(s1 / "preflight.json", pre1)
        mat1 = key_material("stage1", req1, prof, manifest, requested)
        step("STAGE1_MODEL")
        stage1_state, resp1, cost = _execute("stage1", req1, mat1, mode, cache, pre1, prof, s1, guard)
        charged += cost
        if resp1 is not None:
            try:
                restored = stage1.interpret(response_text(resp1), source_map, notice_input["documents"], requested)
            except stage1.SelectionError as ex:
                stage1_state = {"status": "FAILED", "reason": str(ex).split(":")[0]}
        if restored:
            write_new_json(s1 / "restored.json", restored)
            points = evaluation.parse(restored)
            write_new_json(run_dir / "evaluation-points.json", points)
            # Local section context: never changes what is sent to the model, only how results are filed.
            classified, corrections = context.classify(restored, source_map)
            coverage_report, coverage_hints = context.coverage(classified, source_map)
            sub_lists = context.submission_lists(source_map)
            source_issues = (context.compare_submission_lists(sub_lists)
                             + context.subcontract_conflicts(source_map, sub_lists))
            write_new_json(run_dir / "classified-items.json", {"version": context.CONTEXT_VERSION,
                                                               "items": classified, "corrections": corrections})
            write_new_json(run_dir / "section-coverage.json", {"version": context.CONTEXT_VERSION,
                                                               "sections": coverage_report, "hints": coverage_hints})
            write_new_json(run_dir / "submission-documents.json", {"version": context.CONTEXT_VERSION,
                                                                   "lists": sub_lists, "issues": source_issues})
            restored_sha = sha256_json([[i["itemKey"], i["unitKeys"]] for i in restored["items"]])
            all_blocks = stage2.eligibility_blocks(restored)
            blocks, merges = (stage2.merge_equivalent(all_blocks) if prof.get("stage2MergeEquivalent")
                              else (all_blocks, []))
            overview, truncated = stage1.overview_units(restored, source_map, prof["name"], OVERVIEW_MAX_CHARS)
            if not blocks and not overview:
                stage2_state = {"status": "NOT_EXECUTED", "reason": "NO_ELIGIBILITY_OR_OVERVIEW_SELECTED"}
            else:
                s2 = run_dir / "stage2"
                s2.mkdir()
                req2 = stage2.build_request(source_map["title"], overview, blocks, prof["stage2Instructions"],
                                            prof.get("stage2MaxOutput", STAGE2_MAX_OUTPUT))
                if merges:
                    write_new_json(s2 / "input-merge.json", {"sentBlocks": len(blocks),
                                                             "eligibilityBlocks": len(all_blocks), "records": merges})
                pre2 = budget.preflight(req2, estimator, budget_credits, charged)
                write_new_json(s2 / "request.json", req2)
                write_new_json(s2 / "preflight.json", dict(pre2, overviewTruncated=truncated,
                                                           fullSourceResent=False))
                mat2 = key_material("stage2", req2, prof, manifest, requested)
                step("STAGE2_MODEL")
                stage2_state, resp2, cost = _execute("stage2", req2, mat2, mode, cache, pre2, prof, s2, guard)
                charged += cost
                if resp2 is not None:
                    try:
                        refined = stage2.interpret(response_text(resp2), blocks, overview)
                    except ValueError as ex:  # JSONDecodeError included
                        stage2_state = {"status": "FAILED", "reason": f"INVALID_STAGE2_OUTPUT: {type(ex).__name__}"}
                    else:
                        based_on = {"resultId": result["resultId"], "inputManifestSha256": manifest["sha256"],
                                    "stage1RestoredSha256": restored_sha,
                                    "overviewUnitKeys": [u["unitKey"] for u in overview]}
                        tree_doc = dict(refined["eligibilityTree"], basedOn=based_on)
                        stage2.attach_equivalent_sources(tree_doc, all_blocks, merges)
                        tree_checks.apply(tree_doc, "\n".join(b["quote"] for b in all_blocks.values()), source_issues,
                                          sub_lists)
                        summary = dict(refined["summary"], basedOn=based_on)
                        write_new_json(run_dir / "eligibility-tree.json", tree_doc)
                        write_new_json(run_dir / "summary.json", summary)

    step("POST_PROCESSING")
    areas, unassigned = area_statuses(requested, stage1_state, restored)
    _mark_local_review(areas, corrections, coverage_hints)
    result["overallStatus"], result["overallReason"] = overall(notice_input["documents"], areas)
    result["areaStatuses"] = areas
    result["unassignedValidationErrors"] = unassigned
    result["stages"] = {"stage1": stage1_state, "stage2": stage2_state}
    result["derivedStatuses"] = _derived(areas, stage2_state, tree_doc, summary, points)
    result["pendingParts"] = _pending(areas, stage2_state)
    if result["overallStatus"] == "COMPLETE" and result["pendingParts"]:
        result["overallStatus"], result["overallReason"] = "PARTIAL", "STAGE2_NOT_COMPLETED"
    result["budgetHold"] = any(st.get("reason") == "BUDGET_BLOCKED" for st in result["stages"].values())
    result["localReview"] = None if classified is None else {
        "versions": {"context": context.CONTEXT_VERSION, "treeChecks": tree_checks.TREE_CHECKS_VERSION},
        "classifiedAreaCounts": {a: sum(i["area"] == a for i in classified) for a in requested},
        "areaCorrections": len(corrections), "sectionsNotSelected": len(coverage_hints),
        "openIssues": (tree_doc or {}).get("localIssues", source_issues),
    }
    result["qualityBasis"] = {
        "responseSources": {k: v.get("source") for k, v in result["stages"].items()},
        "promptProfile": prof["name"], "promptLiveVerification": prof.get("liveVerification"),
        "note": ("로컬 후처리는 저장 응답으로 재현·확인할 수 있다. 프롬프트 품질은 그 프롬프트로 실제 호출한 응답으로만 "
                 "확인한다. 사람 검수 전이다."),
    }
    result["cost"] = {"creditsChargedThisRun": round(charged, 4), "budgetCredits": budget_credits,
                      "scope": guard["ledger"].state(guard["scope"]),
                      "rates": "user-provided 0.02 input / 0.1 output per token; dashboard not verified"}
    write_new_json(run_dir / "result.json", result)
    if restored:
        write_new_json(run_dir / "erd-mapping-proposal.json",
                       contract_map.build(result, restored, tree_doc, points, classified, sub_lists))
    return run_dir, result


def _mark_local_review(areas, corrections, hints):
    from .status import AREA_NAMES
    for c in corrections:
        names = {AREA_NAMES[c["modelArea"]]} | {AREA_NAMES[m["toArea"]] for m in c.get("moved", [])}
        for name in names:
            if name in areas and areas[name]["status"] not in (NOT_REQUESTED, NOT_EXECUTED):
                areas[name]["reviewRequired"] = True
                areas[name].setdefault("localCorrections", []).append(c["itemKey"])
    for h in hints:
        name = AREA_NAMES[h["area"]]
        if name in areas and areas[name]["status"] not in (NOT_REQUESTED, NOT_EXECUTED):
            areas[name]["reviewRequired"] = True
            areas[name].setdefault("possibleOmissions", []).append(h)


def _pending(areas, stage2_state):
    """Parts not processed in this run, so a partial run is never reported as complete."""
    out = [{"part": name, "status": a["status"], "reason": a.get("reason")} for name, a in areas.items()
           if a["status"] in (NOT_EXECUTED, FAILED)]
    if stage2_state["status"] != "COMPLETED" and stage2_state.get("reason") != "NO_ELIGIBILITY_OR_OVERVIEW_SELECTED":
        out.append({"part": "STAGE2_TREE_AND_SUMMARY", "status": stage2_state["status"],
                    "reason": stage2_state.get("reason")})
    return out


def _derived(areas, stage2_state, tree_doc, summary, points):
    def not_run(dependency):
        return {"status": "NOT_EXECUTED" if stage2_state["status"] != "FAILED" else "FAILED",
                "reason": stage2_state.get("reason") or dependency}

    if areas["ELIGIBILITY"]["status"] == NOT_REQUESTED:
        tree = {"status": NOT_REQUESTED}
    elif areas["ELIGIBILITY"]["status"] == "NOT_FOUND_IN_DOCUMENT":
        tree = {"status": "NOT_FOUND_IN_DOCUMENT", "nodeCount": 0}
    elif tree_doc:
        tree = {"status": tree_doc["status"], "nodeCount": tree_doc["nodeCount"],
                "reviewRequired": True, "validationErrors": tree_doc["validationErrors"]}
    else:
        tree = not_run("ELIGIBILITY_NOT_AVAILABLE")
    if summary:
        summ = {"status": summary["status"], "reason": summary.get("reason")}
    else:
        summ = not_run("OVERVIEW_NOT_AVAILABLE")
    if areas["EVALUATION"]["status"] != SUCCEEDED:
        pts = {"status": areas["EVALUATION"]["status"]}
    else:
        parsed = [p["itemKey"] for p in points if p["candidates"]]
        pts = {"status": "PARSED" if parsed else "POINTS_NOT_PARSED", "parsedRanges": parsed,
               "unparsedRanges": [p["itemKey"] for p in points if not p["candidates"]], "reviewRequired": True}
    return {"ELIGIBILITY_TREE": tree, "SUMMARY": summ, "EVALUATION_POINTS": pts}


def import_legacy(legacy_run, input_path, manifest_path, runs_root):
    """Bind stored 080 responses to the cache only if the rebuilt requests are identical."""
    legacy_run = Path(legacy_run)
    notice_input = load_extracted(input_path, manifest_path)
    manifest = input_manifest(notice_input)
    prof = load_profile("legacy-080")
    source_map = segment(notice_input, prof["segmentation"], manifest["sha256"])
    cache = ResponseCache(Path(runs_root) / "cache")
    report = {"legacyRun": str(legacy_run), "inputManifestSha256": manifest["sha256"], "stages": {}}

    req1 = stage1.build_request(source_map, prof["stage1Instructions"])
    if req1 != read_json(legacy_run / "request.json"):
        report["stages"]["stage1"] = "REQUEST_MISMATCH_NOT_IMPORTED"
        return report
    resp1 = read_json(legacy_run / "response.json")
    origin = {"kind": "LEGACY_IMPORT", "run": str(legacy_run)}
    mat1 = key_material("stage1", req1, prof, manifest, prof["stage1Areas"])
    report["stages"]["stage1"] = {"imported": cache.store(mat1, req1, resp1, read_json(legacy_run / "measurement.json"),
                                                          dict(origin, files=["request.json", "response.json"]))}

    restored = stage1.interpret(response_text(resp1), source_map, notice_input["documents"], prof["stage1Areas"])
    overview, _ = stage1.overview_units(restored, source_map, prof["name"], OVERVIEW_MAX_CHARS)
    req2 = stage2.build_request(source_map["title"], overview, stage2.eligibility_blocks(restored),
                                prof["stage2Instructions"])
    if req2 != read_json(legacy_run / "refine-request.json"):
        report["stages"]["stage2"] = "REQUEST_MISMATCH_NOT_IMPORTED"
        return report
    mat2 = key_material("stage2", req2, prof, manifest, prof["stage1Areas"])
    report["stages"]["stage2"] = {"imported": cache.store(
        mat2, req2, read_json(legacy_run / "refine-response.json"), read_json(legacy_run / "refine-measurement.json"),
        dict(origin, files=["refine-request.json", "refine-response.json"]))}
    return report
