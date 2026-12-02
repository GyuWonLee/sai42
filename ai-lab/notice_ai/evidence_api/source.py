"""Source checks for post-processing: manifest identity, block hashes, versions, numbered prompt units.

The source manifest is the BE trust boundary. This module checks that the request is internally
consistent (block text vs textSha256, all blocks vs blocksSha256, units vs manifest); it never looks
up the BE's database, so a consistent but wrong manifest is not detected here.

FULL: every block of every usable document. Units are rebuilt with notice_ai.segment exactly as the
      stage-1 request was built, so section context, coverage and request identity can be checked.
REFERENCED_ONLY: only blocks the responses point at, plus the unit index (n -> blockIds) the stage-1
      request was numbered with. Checks that need the whole notice are reported as not executed.
"""
from .. import SCHEMA_VERSION
from ..ingest import _blocks_sha, input_manifest
from ..prompts import profile as load_profile
from ..segment import segment
from ..util import sha256_text
from .errors import ids, reject
from .postprocess_models import USABLE_STATUSES

SERVICE_PROFILES = ("v2", "v3", "v4", "v4.1", "v4.2", "v4.3", "v4.4", "v4.5", "v4.6", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7")  # legacy-080 is never served


def check_extraction(req):
    """Prompt profile, prompt and schema versions must be the exact ones this code builds requests with."""
    e = req.extraction
    if req.postprocessSchemaMajor not in (0, 1, 2, 3):
        raise reject("POSTPROCESS_SCHEMA_UNSUPPORTED", "지원하지 않는 후처리 요청 주 버전입니다.", "VALIDATION",
                      requested=req.postprocessSchemaMajor, supported=[0, 1, 2, 3])
    if req.postprocessSchemaMajor == 0 and (e.profile in ("v4", "v4.1", "v4.2", "v4.3", "v4.4", "v4.5", "v4.6", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7") or req.requestedInputs is not None):
        raise reject("CONTRACT_VERSION_MISMATCH", "신규 입력 계약은 major 1에서 사용합니다.", "VALIDATION")
    if ((req.postprocessSchemaMajor in (2, 3)) != (e.profile in ("v4.2", "v4.3", "v4.4", "v4.5", "v4.6", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7"))
            or e.profile in ("v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7") and req.postprocessSchemaMajor != 3
            or req.postprocessSchemaMajor == 3 and e.profile not in ("v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7")):
        raise reject("SECURE_CONTRACT_REQUIRED", "보안 프로파일 v4.2/v5는 각각 major2/major3 계약을 사용합니다.", "VALIDATION")
    if req.postprocessSchemaMajor in (1, 2, 3):
        from .contract_v1 import validate_inputs
        validate_inputs(req)
    if e.profile not in SERVICE_PROFILES:
        raise reject("PROMPT_PROFILE_UNSUPPORTED", "지원하지 않는 추출 프로필입니다.", "VALIDATION",
                      requested=e.profile, supported=list(SERVICE_PROFILES))
    prof = load_profile(e.profile)
    expected = {"schemaVersion": prof.get("schemaVersion", SCHEMA_VERSION), "segmentationVersion": prof["segmentation"],
                "stage1PromptVersion": prof["stage1PromptVersion"], "stage2PromptVersion": prof["stage2PromptVersion"]}
    wrong = {k: {"requested": getattr(e, k), "supported": v} for k, v in expected.items() if getattr(e, k) != v}
    if wrong:
        raise reject("EXTRACTION_VERSION_UNSUPPORTED", "프롬프트·스키마·구간화 버전이 이 서버의 고정 버전과 다릅니다.",
                     "VALIDATION", fields=wrong)
    if sorted(req.requestedAreas) != sorted(prof["stage1Areas"]) or len(set(req.requestedAreas)) != len(req.requestedAreas):
        raise reject("AREA_SUBSET_UNSUPPORTED", "이 프로필은 6개 영역을 한 요청으로 추출합니다. 영역 일부만 후처리하지 않습니다.",
                     "VALIDATION", supported=prof["stage1Areas"])
    return prof


def _manifest(req):
    docs = req.sourceManifest.documents
    seen = set()
    for d in docs:
        if d.documentId in seen:
            raise reject("DUPLICATE_DOCUMENT_ID", "같은 documentId가 manifest에 두 번 있습니다.", "SOURCE",
                         documentId=d.documentId)
        seen.add(d.documentId)
        if d.documentStatus in USABLE_STATUSES and (d.blockCount == 0 or not d.blocksSha256):
            raise reject("SOURCE_MANIFEST_INVALID", "사용 가능한 문서에 blockCount·blocksSha256이 없습니다.", "SOURCE",
                         documentId=d.documentId)
        if d.documentStatus not in USABLE_STATUSES and d.blockCount:
            raise reject("SOURCE_MANIFEST_INVALID", "텍스트가 없는 상태의 문서에 블록 수가 있습니다.", "SOURCE",
                         documentId=d.documentId, documentStatus=d.documentStatus)
    # The pipeline's manifest: same six fields, same hash, so unitKeys and cache identity stay comparable.
    notice_docs = [{"documentId": d.documentId, "format": d.format, "fileSha256": d.fileSha256,
                    "parserVersion": d.parserVersion, "blocksSha256": d.blocksSha256, "blockCount": d.blockCount,
                    "status": d.documentStatus, "error": None, "sourcePath": None} for d in docs]
    manifest = input_manifest({"title": req.sourceManifest.title, "documents": notice_docs})
    sent = req.sourceManifest.inputManifestSha256
    if sent and sent != manifest["sha256"]:
        raise reject("MANIFEST_HASH_MISMATCH", "inputManifestSha256이 title·documents로 계산한 값과 다릅니다.", "SOURCE",
                     computed=manifest["sha256"])
    return notice_docs, manifest


def _blocks(req, docs_by_id):
    out, seen, doc_order = [], set(), {d["documentId"]: i for i, d in enumerate(docs_by_id.values())}
    last_doc, last_order = -1, {}
    for b in req.blocks:
        doc = docs_by_id.get(b.documentId)
        if b.blockId in seen:
            raise reject("DUPLICATE_BLOCK_ID", "같은 blockId가 두 번 있습니다. 다른 문서나 파싱 결과가 섞였을 수 있습니다.",
                         "SOURCE", blockId=b.blockId)
        seen.add(b.blockId)
        if doc is None or doc["status"] not in USABLE_STATUSES:
            raise reject("BLOCK_DOCUMENT_NOT_IN_MANIFEST", "manifest의 사용 가능한 문서에 속하지 않는 블록입니다.", "SOURCE",
                         blockId=b.blockId, documentId=b.documentId)
        sd = doc["_source"]
        if (b.contentVersion is not None and b.contentVersion != sd.contentVersion) or \
                (b.parseResultId is not None and b.parseResultId != sd.parseResultId):
            raise reject("SOURCE_VERSION_MISMATCH", "블록의 contentVersion·parseResultId가 manifest와 다릅니다.", "SOURCE",
                         blockId=b.blockId, documentId=b.documentId)
        if sha256_text(b.text) != b.textSha256:
            raise reject("BLOCK_TEXT_HASH_MISMATCH", "블록 원문과 textSha256이 다릅니다.", "SOURCE", blockId=b.blockId)
        span_key = f"{b.blockId}@{doc['blocksSha256'][:12]}"
        if b.spanKey is not None and b.spanKey != span_key:
            raise reject("SPAN_KEY_MISMATCH", "spanKey가 blockId@blocksSha256 앞 12자와 다릅니다.", "SOURCE",
                         blockId=b.blockId)
        # Blocks arrive grouped by manifest document and in reading order; segmentation depends on it.
        pos = doc_order[b.documentId]
        if pos < last_doc or (b.order is not None and b.order <= last_order.get(b.documentId, 0)):
            raise reject("BLOCK_ORDER_INVALID", "블록이 manifest 문서 순서·문서 내 order 순서로 정렬되어 있지 않습니다.",
                         "SOURCE", blockId=b.blockId)
        last_doc = pos
        if b.order is not None:
            last_order[b.documentId] = b.order
        out.append({"blockId": b.blockId, "documentId": b.documentId, "location": b.location, "text": b.text})
    return out


def _check_full(blocks, notice_docs):
    for d in notice_docs:
        if d["status"] not in USABLE_STATUSES:
            continue
        own = [b for b in blocks if b["documentId"] == d["documentId"]]
        if len(own) != d["blockCount"]:
            raise reject("SOURCE_INCOMPLETE", "FULL인데 문서의 블록 수가 manifest blockCount와 다릅니다.", "SOURCE",
                         documentId=d["documentId"], expected=d["blockCount"], received=len(own))
        if _blocks_sha(own) != d["blocksSha256"]:
            raise reject("BLOCKS_HASH_MISMATCH", "FULL 블록으로 계산한 blocksSha256이 manifest와 다릅니다.", "SOURCE",
                         documentId=d["documentId"])


def _unit_index(units):
    return [{"n": u["n"], "unitKey": u["unitKey"], "documentId": u["documentId"], "page": u["page"],
             "blockIds": list(u["blockIds"])} for u in units]


def _units_from_request(req, blocks, manifest_sha, prof, docs_by_id):
    sent = req.promptUnits
    if not sent:
        raise reject("PROMPT_UNITS_REQUIRED", "REFERENCED_ONLY는 1단계 요청에 쓴 구간 목록(promptUnits)이 필요합니다.",
                     "SOURCE")
    by_id = {b["blockId"]: b for b in blocks}
    prefix = f"{prof['segmentation']}:{manifest_sha[:12]}:"
    units, owner = [], {}
    for i, u in enumerate(sent):
        if u.n != i or u.unitKey != f"{prefix}{u.n}":
            raise reject("PROMPT_UNITS_MISMATCH", "promptUnits 번호·unitKey가 이 manifest의 구간화 결과가 아닙니다.", "SOURCE",
                         n=u.n)
        doc = docs_by_id.get(u.documentId)
        if doc is None or doc["status"] not in USABLE_STATUSES:
            raise reject("PROMPT_UNITS_MISMATCH", "promptUnits가 manifest에 없는 문서를 가리킵니다.", "SOURCE", n=u.n)
        for bid in u.blockIds:
            if bid in owner:
                raise reject("PROMPT_UNITS_MISMATCH", "한 블록이 두 구간에 들어 있습니다.", "SOURCE", blockId=bid)
            owner[bid] = u.n
            if bid in by_id and by_id[bid]["documentId"] != u.documentId:
                raise reject("PROMPT_UNITS_MISMATCH", "구간과 블록의 documentId가 다릅니다.", "SOURCE", blockId=bid)
        present = all(b in by_id for b in u.blockIds)
        units.append({"n": u.n, "unitKey": u.unitKey, "documentId": u.documentId, "page": u.page,
                      "blockIds": list(u.blockIds),
                      # Text of units without their blocks is unknown here; "" keeps keyword hints from reading it.
                      "text": "\n".join(by_id[b]["text"] for b in u.blockIds) if present else "",
                      "_textAvailable": present})
    stray = [b for b in by_id if b not in owner]
    if stray:
        raise reject("BLOCK_NOT_IN_PROMPT_UNITS", "promptUnits 어느 구간에도 없는 블록이 있습니다.", "SOURCE", **ids(stray))
    return units


def build(req, prof):
    """Checked source view: notice_input / source_map shaped as notice_ai.pipeline builds them."""
    notice_docs, manifest = _manifest(req)
    for d, sd in zip(notice_docs, req.sourceManifest.documents):
        d["_source"] = sd
    docs_by_id = {d["documentId"]: d for d in notice_docs}
    blocks = _blocks(req, docs_by_id)
    full = req.sourceScope == "FULL"
    source_context = None
    if req.sourceContext is not None:
        from ..integration_api.source_context import validate
        try:
            source_context = validate(req.sourceContext, req.sourceManifest, blocks, full=full)
        except (ValueError, TypeError, KeyError, AttributeError) as ex:
            code = str(ex) if isinstance(ex, ValueError) and str(ex).startswith('SOURCE_CONTEXT_') else 'SOURCE_CONTEXT_INVALID'
            raise reject(code, '원문 문맥 메타데이터의 버전·지문·참조가 입력과 다릅니다.', 'SOURCE') from None
    notice_input = {"title": req.sourceManifest.title,
                    "documents": [{k: v for k, v in d.items() if k != "_source"} for d in notice_docs],
                    "blocks": blocks}
    usable = any(d["status"] in USABLE_STATUSES for d in notice_docs)
    source_map = None
    if full:
        _check_full(blocks, notice_docs)
        if usable:
            source_map = segment(notice_input, prof["segmentation"], manifest["sha256"])
            if req.promptUnits is not None:
                sent = [u.model_dump() for u in req.promptUnits]
                if sent != _unit_index(source_map["units"]):
                    raise reject("PROMPT_UNITS_MISMATCH", "보낸 promptUnits가 FULL 원문으로 다시 만든 구간과 다릅니다.", "SOURCE")
    elif usable:
        units = _units_from_request(req, blocks, manifest["sha256"], prof, docs_by_id)
        source_map = {"segmentationVersion": prof["segmentation"], "title": notice_input["title"], "units": units,
                      "duplicatePages": None, "excludedBlocks": None, "blockAliases": {}, "blocks": blocks,
                      "allSourceBlocksAccountedFor": None}
    sources = {d["documentId"]: {"contentVersion": d["_source"].contentVersion,
                                 "parseResultId": d["_source"].parseResultId} for d in notice_docs}
    return {"full": full, "usable": usable, "manifest": manifest, "notice_input": notice_input,
            "source_map": source_map, "documents": notice_input["documents"], "sources": sources,
            "source_context": source_context}


def unit_index(source_map):
    return _unit_index(source_map["units"])
