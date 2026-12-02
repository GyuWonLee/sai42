"""Version-pinned extraction spec and request assembly for the BE's GMS calls. Pure functions; nothing is sent.

The request bodies are built by the unchanged notice_ai.stage1/stage2 builders, so their sha256_json matches
what post-processing rebuilds and checks. The BE sends the body as is and keeps the raw response.
"""
from .. import secure_boundary as security
from .. import ENDPOINT, MODEL, SCHEMA_VERSION
from .. import stage1, stage2
from ..prompts import OVERVIEW_MAX_CHARS, STAGE1_MAX_OUTPUT, STAGE2_MAX_OUTPUT, profile as load_profile
from ..util import sha256_json, sha256_text
from .evidence_eligibility import VERSION as EVIDENCE_ELIGIBILITY_VERSION

CALL_POLICY = ("AI가 호출하지 않았다. BE가 사전 예산 확인 후 1회 호출하며 자동 유료 재시도는 하지 않는다. "
               "요청 본문을 바꾸면 requestSha256이 달라져 후처리에서 거절된다.")


def prompt_spec(profile_name):
    """Everything that shapes a request of this profile, for the BE to pin."""
    p = load_profile(profile_name)
    return {
        "profile": p["name"], "schemaVersion": p.get("schemaVersion", SCHEMA_VERSION), "segmentationVersion": p["segmentation"],
        "model": MODEL, "endpoint": ENDPOINT, "areas": p["stage1Areas"],
        "stage1": {"promptVersion": p["stage1PromptVersion"], "instructions": p["stage1Instructions"],
                   "instructionsSha256": sha256_text(p["stage1Instructions"]), "maxOutputTokens": STAGE1_MAX_OUTPUT,
                   "input": ("출력 형식: JSON\n prefix; " if p.get("jsonModeInputHeader") else "") + "title + '\\n' + '\\n'.join(f'[{n}] {unit text}') over seg-v2 units"},
        "stage2": {"promptVersion": p["stage2PromptVersion"], "instructions": p["stage2Instructions"],
                   "instructionsSha256": sha256_text(p["stage2Instructions"]),
                   "maxOutputTokens": p.get("stage2MaxOutput", STAGE2_MAX_OUTPUT),
                   "mergeEquivalentEligibility": bool(p.get("stage2MergeEquivalent")),
                   "overviewMaxChars": OVERVIEW_MAX_CHARS,
                   "input": "built by post-processing from the stage-1 result (nextModelRequest); not rebuilt by BE"},
        "requestOptions": {"reasoning": {"effort": "low"}, "text": {"format": {"type": "json_object"}}, "store": False},
        "liveVerification": p.get("liveVerification"),
        **({"jointConditionFailurePolicy": p["jointConditionFailurePolicy"]} if "jointConditionFailurePolicy" in p else {}),
        **({"transmissionPolicyVersion": p["transmissionPolicyVersion"], "requiredSchemaMajor": p.get("requiredSchemaMajor", 2)} if "transmissionPolicyVersion" in p else {}),
        **({"evaluationEvidenceVersion": p["evaluationEvidenceVersion"]} if "evaluationEvidenceVersion" in p else {}),
        **({"evidenceEligibilityVersion": EVIDENCE_ELIGIBILITY_VERSION} if "transmissionPolicyVersion" in p else {}),
    }


def stage1_request(source_map, prof, source_context=None):
    secure = "transmissionPolicyVersion" in prof
    if secure:
        import copy
        source_map = copy.deepcopy(source_map)
        # B validates block identities; original source_map/P are never mutated.
        view = security.view_for(source_map["blocks"])
        masked = {b["blockId"]: b["text"] for b in view.blocks}
        for b in source_map["blocks"]: b["text"] = masked[b["blockId"]]
        for unit in source_map["units"]: unit["text"] = security.text(unit["text"])
        source_map["title"] = security.text(source_map["title"])
        source_context = security.tree(source_context)
    req = stage1.build_request(source_map, prof["stage1Instructions"])
    if prof.get('jsonModeInputHeader'):
        req['input'] = '출력 형식: JSON\n' + req['input']
    if source_context is not None:
        from ..integration_api.source_context import augment
        req = augment(req, source_map, source_context)
    if "transmissionPolicyVersion" in prof: security.model_request(req)
    return req, sha256_json(req)


def stage2_request(title, overview, blocks, prof, source_context=None, context_block_ids=(), selected_items=None, submission_lists=None):
    if "transmissionPolicyVersion" in prof:
        # The builder consumes only n/text and quote. Keep source coordinates and aliases in
        # the evidence view; they never enter the model request or its transmission checks.
        title = security.text(title)
        overview = security.tree([{"n": unit["n"], "text": unit["text"]} for unit in overview])
        blocks = security.tree({key: {"quote": block["quote"]} for key, block in blocks.items()})
        source_context = security.tree(source_context)
        selected_items, submission_lists = security.tree(selected_items), security.tree(submission_lists)
    req = stage2.build_request(title, overview, blocks, prof["stage2Instructions"],
                               prof.get("stage2MaxOutput", STAGE2_MAX_OUTPUT))
    if source_context is not None:
        from ..integration_api.source_context import augment_selected
        req = augment_selected(req, source_context, set(context_block_ids))
    if prof["name"] in ("v4", "v4.1", "v4.2", "v4.3", "v4.4", "v4.5", "v4.6", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7"):
        import json
        if prof.get("compactSelectedSources"):
            from .compact_sources import pack
            req["input"] += "\nselectedItems(필수성 추출용, sourceRef는 sourceSegments 참조):\n" + json.dumps(
                pack(selected_items or []), ensure_ascii=False, separators=(",", ":"))
            req["input"] += "\nsubmissionDocuments(제출서류 필수성):\n" + json.dumps(
                submission_lists or [], ensure_ascii=False, separators=(",", ":"))
        else:
            req["input"] += "\nselectedItems(필수성 추출용):\n" + json.dumps(selected_items or [], ensure_ascii=False)
            req["input"] += "\nsubmissionDocuments(제출서류 필수성):\n" + json.dumps(submission_lists or [], ensure_ascii=False)
    if prof.get('jsonModeInputHeader'):
        req['input'] = '출력 형식: JSON\n' + req['input']
    if "transmissionPolicyVersion" in prof: security.model_request(req)
    return req, sha256_json(req)


def next_request(stage, request, request_sha, **extra):
    return dict({"stage": stage, "request": request, "requestSha256": request_sha, "callPolicy": CALL_POLICY}, **extra)
