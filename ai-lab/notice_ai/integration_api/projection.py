"""ParsedDocument (task 100/105 parse results) -> post-processing input (task 101 SourceManifest / SourceBlock),
and back from post-processing / rerank IDs to the stored source positions. Pure functions, no I/O.

Projection rules (source-projection-2, source-context-1 additive metadata):
  * documents in the order given (the BE's notice document order); blocks in each document's ``order``.
  * manifest ``format`` = extensions.parseApi.format.detected (declared when undetected), ``parserVersion`` =
    versions.parserVersion, ``blockCount`` = number of projected blocks.
  * block text = PROJECTION_TEXT_POLICY (control characters -> space, strip). A block left empty is excluded and
    listed. When any text changes, textSha256, the document's blocksSha256 and every spanKey are recomputed from the
    projected blocks; the raw values stay in ``documents[].raw*`` for the way back. blockIds never change.
  * a block is never moved, merged or renumbered; units are not copied from the parse result: post-processing
    rebuilds notice-level promptUnits (seg-v2 over title + every projected block, keyed by the manifest hash).

OCR blocks (task 117, optional): projected like any block; ``location.source = "OCR"`` travels in the block
location (and so in blocksSha256, post-processing evidence and company evidence). A document with OCR blocks also
gets ``documents[].ocr`` (block ids with review reasons and the parse result's OCR status). Existing block text,
source manifest identity and unit keys stay the same. The v2 projection hash also binds common sourceContext.

Document units (``ParsedDocument.units``, key seg-v2:<document blocksSha>) and notice promptUnits (key
seg-v2:<manifest sha>, the numbers [n] the stage-1 GMS request was built with) are different things and are never
copied into each other, even when their counts match.
"""
from ..envelope import content_sha256
from ..ingest import _blocks_sha, input_manifest
from ..parse_api.models import ParsedDocument
from ..util import sha256_json, sha256_text
from . import PROJECTION_VERSION
from .ocr import is_ocr_location
from .ocr.review import OCR_REVIEW_RULES_VERSION, reasons as ocr_review_reasons
from .textnorm import PROJECTION_TEXT_POLICY, projection_text

USABLE = ("PARSED", "PARTIAL")


class ProjectionError(Exception):
    def __init__(self, code, message, **details):
        super().__init__(code)
        self.code, self.message, self.details = code, message, details


def _unwrap(item, notice_version_id):
    """Envelope (checked seal) or bare ParsedDocument -> (doc, envelope|None)."""
    if "parsedDocument" in item:
        env = item
        body = {k: v for k, v in env.items() if k != "resultContentSha256"}
        if content_sha256(body) != env.get("resultContentSha256"):
            raise ProjectionError("RESULT_HASH_MISMATCH", "파싱 결과 봉투의 resultContentSha256이 내용과 다릅니다.",
                                  aiJobId=env.get("aiJobId"))
        if notice_version_id is not None and env.get("noticeVersionId") != notice_version_id:
            raise ProjectionError("NOTICE_VERSION_MISMATCH", "다른 공고 버전의 파싱 결과가 섞여 있습니다.",
                                  documentId=env.get("documentId"))
        return env["parsedDocument"], env
    return item, None


def _check_document(doc):
    try:
        ParsedDocument.model_validate(doc)
    except Exception:
        raise ProjectionError("PARSED_DOCUMENT_INVALID", "parse-local-0.1 ParsedDocument 형식이 아닙니다.",
                              documentId=doc.get("documentId") if isinstance(doc, dict) else None)
    if doc["documentDomain"] != "NOTICE":
        raise ProjectionError("DOCUMENT_DOMAIN_MISMATCH", "공고 후처리에는 NOTICE 문서만 넣습니다.",
                              documentId=doc["documentId"])
    blocks = doc["blocks"]
    if [b["order"] for b in blocks] != list(range(1, len(blocks) + 1)):
        raise ProjectionError("BLOCK_ORDER_INVALID", "블록 order가 1부터 연속이 아닙니다.", documentId=doc["documentId"])
    for b in blocks:
        if b["documentId"] != doc["documentId"] or sha256_text(b["text"]) != b["textSha256"]:
            raise ProjectionError("BLOCK_TEXT_HASH_MISMATCH", "블록 원문·documentId가 textSha256·문서와 다릅니다.",
                                  documentId=doc["documentId"], blockId=b["blockId"])
    if blocks and _blocks_sha(blocks) != doc["blocksSha256"]:
        raise ProjectionError("BLOCKS_HASH_MISMATCH", "블록으로 계산한 blocksSha256이 문서 값과 다릅니다.",
                              documentId=doc["documentId"])
    if bool(blocks) != (doc["documentStatus"] in USABLE):
        raise ProjectionError("DOCUMENT_STATUS_INCONSISTENT", "문서 상태와 블록 유무가 맞지 않습니다.",
                              documentId=doc["documentId"], documentStatus=doc["documentStatus"])


def project_notice(title, parse_results, notice_version_id=None):
    """title + parse results (envelopes or ParsedDocuments, BE document order) -> projection dict."""
    if not parse_results:
        raise ProjectionError("NO_DOCUMENTS", "파싱 결과가 없습니다.")
    seen, manifest_docs, blocks, docs_out = set(), [], [], []
    context_docs = []
    for item in parse_results:
        doc, env = _unwrap(item, notice_version_id)
        _check_document(doc)
        context_docs.append(doc)
        did = doc["documentId"]
        if did in seen:
            raise ProjectionError("DUPLICATE_DOCUMENT_ID", "같은 documentId가 두 번 있습니다.", documentId=did)
        seen.add(did)
        rows, changed, excluded = [], [], []
        for b in doc["blocks"]:
            text = projection_text(b["text"])
            if not text:
                excluded.append(b["blockId"])
                continue
            if text != b["text"]:
                changed.append(b["blockId"])
            rows.append({"blockId": b["blockId"], "documentId": did, "order": b["order"], "kind": b["kind"],
                         "location": b["location"], "text": text, "textSha256": sha256_text(text),
                         "contentVersion": doc["contentVersion"], "parseResultId": doc["parseResultId"]})
        usable = doc["documentStatus"] in USABLE
        if usable and not rows:
            raise ProjectionError("PROJECTION_EMPTY_DOCUMENT", "투영 후 남은 블록이 없습니다(제어문자만 있는 블록).",
                                  documentId=did)
        sha = _blocks_sha(rows) if rows else None
        for r in rows:
            r["spanKey"] = f"{r['blockId']}@{sha[:12]}"
        fmt = doc["extensions"].get("parseApi", {}).get("format", {})
        manifest_docs.append({"documentId": did, "contentVersion": doc["contentVersion"],
                              "parseResultId": doc["parseResultId"],
                              "format": fmt.get("detected") or fmt.get("declaredNormalized") or "OTHER",
                              "fileSha256": doc["fileSha256"], "parserVersion": doc["versions"]["parserVersion"],
                              "documentStatus": doc["documentStatus"], "blocksSha256": sha, "blockCount": len(rows)})
        blocks += rows
        docs_out.append({"documentId": did, "parseResultId": doc["parseResultId"],
                         "resultContentSha256": env["resultContentSha256"] if env else None,
                         "rawBlocksSha256": doc["blocksSha256"], "projectedBlocksSha256": sha,
                         "textChangedBlockIds": changed, "excludedBlockIds": excluded,
                         "coverageState": doc["coverage"]["state"], "missingUnits": doc["coverage"]["missingUnits"]})
        conversion = doc["extensions"].get("parseApi", {}).get("conversion")
        if conversion:
            docs_out[-1]["conversion"] = conversion
        ocr_rows = [r for r in rows if is_ocr_location(r["location"])]
        if ocr_rows:
            pa = doc["extensions"].get("parseApi", {}).get("ocr", {})
            docs_out[-1]["ocr"] = {"status": pa.get("status"), "engineVersion": doc["versions"].get("ocrEngineVersion"),
                                   "reviewRulesVersion": OCR_REVIEW_RULES_VERSION,
                                   "blocks": {r["blockId"]: ocr_review_reasons(r["text"]) for r in ocr_rows}}
    manifest = input_manifest({"title": title, "documents": [
        dict(d, status=d["documentStatus"]) for d in manifest_docs]})
    out = {"projectionVersion": PROJECTION_VERSION, "textPolicy": PROJECTION_TEXT_POLICY,
           "sourceManifest": {"title": title, "documents": manifest_docs, "inputManifestSha256": manifest["sha256"]},
           "blocks": blocks, "documents": docs_out}
    from .source_context import build as build_context
    out["sourceContext"] = build_context(context_docs, {b['blockId'] for b in blocks})
    out["projectionSha256"] = sha256_json(out)
    return out


def postprocess_request(projection, *, request_id, profile="v2", notice_version_id=None, attempt_id=None,
                        stage1=None, stage2=None, prompt_units=None):
    """FULL post-processing request from a projection (shape of evidence_api PostprocessRequest)."""
    from ..prompts import profile as load_profile
    from .. import SCHEMA_VERSION
    prof = load_profile(profile)
    body = {"requestId": request_id, "postprocessSchemaMajor": 0, "noticeVersionId": notice_version_id,
            "structuringAttemptId": attempt_id,
            "extraction": {"profile": profile, "schemaVersion": SCHEMA_VERSION, "segmentationVersion": prof["segmentation"],
                           "stage1PromptVersion": prof["stage1PromptVersion"],
                           "stage2PromptVersion": prof["stage2PromptVersion"]},
            "requestedAreas": prof["stage1Areas"], "sourceScope": "FULL",
            "sourceManifest": projection["sourceManifest"],
            "blocks": [{k: b[k] for k in ("blockId", "documentId", "order", "location", "text", "textSha256", "spanKey",
                                          "contentVersion", "parseResultId")} for b in projection["blocks"]],
            "stages": {"stage1": stage1 or {"status": "NOT_EXECUTED", "reason": "NOT_CALLED_YET"},
                       "stage2": stage2 or {"status": "NOT_EXECUTED", "reason": "NOT_CALLED_YET"}}}
    if profile in ("v4.3", "v5", "v5.1", "v5.2", "v5.3", "v5.4", "v5.5", "v5.6", "v5.7"):
        body["postprocessSchemaMajor"] = prof.get("requiredSchemaMajor", 2)
        body["extraction"]["schemaVersion"] = prof.get("schemaVersion", SCHEMA_VERSION)
        body["requestedInputs"] = [dict(inputKey="PARSE:"+d["parseResultId"],inputKind="DOCUMENT",
            documentId=d["documentId"],contentVersion=d["contentVersion"],parseResultId=d["parseResultId"],
            contentFingerprint=d.get("fileSha256") or d["blocksSha256"],requiredAreas=body["requestedAreas"],
            scopeVersion="ALL_PARSED_BLOCKS/v1") for d in projection["sourceManifest"]["documents"]]
    if prompt_units is not None:
        body["promptUnits"] = prompt_units
    if projection.get("sourceContext") is not None:
        body["sourceContext"] = projection["sourceContext"]
    return body


# ---- the way back -------------------------------------------------------------------------------------------
def _index(parse_results):
    idx = {}
    for item in parse_results:
        doc = item.get("parsedDocument", item)
        ann = doc["extensions"].get("integration", {}).get("blocks", {})
        for b in doc["blocks"]:
            idx[(doc["documentId"], b["blockId"])] = (doc, b, ann.get(b["blockId"]))
    return idx


def _position(doc, b, ann):
    out = {"documentId": doc["documentId"], "contentVersion": doc["contentVersion"],
           "parseResultId": doc["parseResultId"], "blockId": b["blockId"], "order": b["order"], "kind": b["kind"],
           "locationKind": b["locationKind"], "location": b["location"],
           "table": (ann or {}).get("table"), "listMarker": (ann or {}).get("listMarker"),
           "rawSpanKey": b["spanKey"], "rawText": b["text"], "rawTextSha256": b["textSha256"]}
    if (ann or {}).get("ocr"):  # OCR blocks only; other positions keep their keys
        out["ocr"] = ann["ocr"]
    conversion = doc["extensions"].get("parseApi", {}).get("conversion")
    if conversion:
        out["conversion"] = conversion
    return out


def relink_evidence(postprocess_result, parse_results):
    """evidenceKey -> stored source position (raw text, location, table cell) and whether projection changed text."""
    idx = _index(parse_results)
    out = {}
    for key, ev in postprocess_result.get("evidence", {}).items():
        hit = idx.get((ev["documentId"], ev["blockId"]))
        if hit is None or hit[0]["parseResultId"] != ev["parseResultId"]:
            out[key] = {"status": "NOT_FOUND_IN_PARSE_RESULTS", "blockId": ev["blockId"], "documentId": ev["documentId"]}
            continue
        pos = _position(*hit)
        pos.update(status="LINKED", evidenceKey=key, quoteSha256=ev["quoteSha256"],
                   quoteEqualsRawText=ev["quote"] == pos["rawText"])
        out[key] = pos
    return out


def company_candidates(parse_result, company_id, max_chars=20000):
    """Rerank candidates from a COMPANY parse result's document units (task 101 Candidate shape)."""
    doc = parse_result.get("parsedDocument", parse_result)
    if doc["documentDomain"] != "COMPANY":
        raise ProjectionError("DOCUMENT_DOMAIN_MISMATCH", "기업 문서 후보는 COMPANY 문서에서만 만듭니다.",
                              documentId=doc["documentId"])
    by_id = {b["blockId"]: b for b in doc["blocks"]}
    out = []
    for u in doc["units"]:
        text = "\n".join(t for t in (projection_text(by_id[b]["text"]) for b in u["blockIds"]) if t)[:max_chars]
        if not text:
            continue
        out.append({"candidateId": u["unitId"], "kind": "COMPANY_DOCUMENT_UNIT", "text": text,
                    "textSha256": sha256_text(text),
                    "source": {"documentId": doc["documentId"], "contentVersion": doc["contentVersion"],
                               "parseResultId": doc["parseResultId"], "unitId": u["unitId"],
                               "spanKeys": [by_id[b]["spanKey"] for b in u["blockIds"]]},
                    "scope": {"companyId": company_id}})
    return out


def relink_candidates(rerank_result, parse_results):
    """ranked candidateId (document unitId) -> unit page and block positions in the stored parse result."""
    units = {}
    for item in parse_results:
        doc = item.get("parsedDocument", item)
        ann = doc["extensions"].get("integration", {}).get("blocks", {})
        by_id = {b["blockId"]: b for b in doc["blocks"]}
        for u in doc["units"]:
            units[u["unitId"]] = (doc, u, [(by_id[b], ann.get(b)) for b in u["blockIds"]])
    out = []
    for res in rerank_result["results"]:
        for r in res["ranked"]:
            hit = units.get(r["candidateId"])
            if hit is None:
                out.append({"queryId": res["queryId"], "candidateId": r["candidateId"], "status": "NOT_FOUND"})
                continue
            doc, u, blocks = hit
            out.append({"queryId": res["queryId"], "candidateId": r["candidateId"], "rank": r["rank"],
                        "rawScore": r["rawScore"], "status": "LINKED", "unitPage": u["page"],
                        "positions": [_position(doc, b, a) for b, a in blocks]})
    return out
