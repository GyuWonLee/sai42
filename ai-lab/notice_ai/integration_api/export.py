"""Write OpenAPI, JSON Schemas and representative examples (task 105). Run with the task-101 interpreter from ai-lab:

  python -m notice_ai.integration_api.export --run ../output/ai-integrated-20261102/runs/<e2e run> \
         --out ../output/ai-integrated-20261102

Examples come from a harness run (real local outputs; stage responses there are synthetic and say so). Excerpts
keep whole blocks/objects but not whole documents; they carry "_excerpt" and are not hash-valid as a whole.
Error bodies are produced by the app itself (TestClient, no network). Nothing outside --out and this package's
openapi.json is written.
"""
import argparse
import json
import os
import tempfile
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

from . import policy
from .app import ProjectionRequest, create_app
from .models import IntegratedParsedDocument, IntegratedParseResultEnvelope, IntegrationExtension
from .subprocess_parser import SubprocessParser

PACKAGE_OPENAPI = Path(__file__).with_name("openapi.json")


def openapi(parser=None):
    with tempfile.TemporaryDirectory(prefix="p105-openapi-") as d:
        app = create_app(Path(d), parser=parser or SubprocessParser(), start_worker=False, probe_on_start=False)
        return app.openapi()


def _dump(path, obj):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(obj, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")


def _load(run, name):
    return json.loads((run / "results" / name).read_text(encoding="utf-8"))


def _doc_excerpt(env, pick, note):
    d = env["parsedDocument"]
    blocks = [b for b in d["blocks"] if pick(b, d)][:3]
    ann = d["extensions"]["integration"]["blocks"]
    return {"_excerpt": True, "_note": note, "aiJobId": env["aiJobId"], "parseIdentitySha256": env["parseIdentitySha256"],
            "resultContentSha256": env["resultContentSha256"],
            "parsedDocument": {k: d[k] for k in ("parseSchemaVersion", "parseResultId", "documentStatus", "versions",
                                                 "coverage", "blocksSha256", "warnings")},
            "blocks": blocks, "annotations": {b["blockId"]: ann.get(b["blockId"]) for b in blocks},
            "integration": {k: v for k, v in d["extensions"]["integration"].items() if k != "blocks"},
            "parseApi": {k: d["extensions"]["parseApi"].get(k) for k in ("format", "ocr", "scan", "processingUnits")}}


def examples(run, out):
    ex = out / "examples"
    company = _load(run, "parse-COMPANY-company_contract.pdf.json")
    _dump(ex / "01-parse-result-company-synthetic-full.json", company)
    _dump(ex / "02-parse-hwpx-table-cells.json", _doc_excerpt(
        _load(run, "parse-NOTICE-E1.hwpx.json"), lambda b, d: b["kind"] == "TABLE_CELL",
        "공개 E1 HWPX: python-hwpx 셀 블록(row/column은 location, 표 구조는 annotations.table)"))
    _dump(ex / "03-parse-pdf-control-chars.json", _doc_excerpt(
        _load(run, "parse-NOTICE-H1.pdf.json"), lambda b, d: "\x01" in b["text"],
        "공개 H1 PDF: text는 U+0001 그대로, normalizedText는 공백, 경고 CONTROL_CHARACTERS_IN_TEXT"))
    _dump(ex / "04-parse-pdf-mixed-partial.json", _doc_excerpt(
        _load(run, "parse-NOTICE-S08_mixed.pdf.json"), lambda b, d: True,
        "합성 S08 혼합 PDF(OCR 꺼짐): 스캔·도형 쪽 unread, 큰 그림 쪽 partial → PARTIAL"))
    _dump(ex / "05-parse-pdf-scan-no-text.json", _doc_excerpt(
        _load(run, "parse-NOTICE-S07_scan_from_S01.pdf.json"), lambda b, d: True,
        "변환 S07 스캔 PDF(OCR 꺼짐): NO_TEXT / NOT_PROCESSED, 정상 0건이 아님"))
    _dump(ex / "06-parse-docx-list-markers.json", _doc_excerpt(
        _load(run, "parse-NOTICE-list_numbering.docx.json"),
        lambda b, d: b["text"][:2] in ("1.", "3)") or (d["extensions"]["integration"]["blocks"].get(b["blockId"]) or {})
        .get("listMarker"), "합성 DOCX: 직접 입력 번호는 text, Word 자동 번호는 annotations.listMarker(inText:false)"))
    proj = _load(run, "A-projection.json")
    _dump(ex / "07-source-projection-response.json", {
        "_excerpt": True, "_note": "공고 A(J2 PDF + E1 HWPX + 합성 DOCX). blocks는 문서별 앞 2개만",
        **{k: proj[k] for k in ("projectionVersion", "textPolicy", "sourceManifest", "documents", "projectionSha256")},
        "blocks": [b for i, b in enumerate(proj["blocks"]) if i < 2 or proj["blocks"][i - 1]["documentId"] != b["documentId"]
                   or (i > 1 and proj["blocks"][i - 2]["documentId"] != b["documentId"])]})
    prep = _load(run, "A-prepare-postprocess.json")
    nx = prep["nextModelRequest"]
    _dump(ex / "08-postprocess-prepare-next-request.json", {
        "_excerpt": True, "_note": "1단계 GMS 요청 준비(BE가 이 본문 그대로 호출·보관). promptUnits는 앞 3개",
        "overallStatus": prep["overallStatus"], "stage": nx["stage"], "requestSha256": nx["requestSha256"],
        "callPolicy": nx["callPolicy"], "promptUnitCount": len(nx["promptUnits"]), "promptUnits": nx["promptUnits"][:3]})
    final = _load(run, "A-final-postprocess.json")
    ev_key = next(iter(final["evidence"]))
    _dump(ex / "09-postprocess-final-synthetic.json", {
        "_excerpt": True, "_note": "합성 기계적 1·2단계 응답(모델 출력 아님)으로 만든 후처리 결과. 품질 근거 아님",
        **{k: final[k] for k in ("postprocessSchemaVersion", "overallStatus", "overallReason", "stages", "source",
                                 "humanReview", "automaticEligibilityDecisionAllowed")},
        "items": final["items"][:1], "evidence": {ev_key: final["evidence"][ev_key]},
        "eligibilityTree": final["eligibilityTree"]})
    links = _load(run, "A-evidence-relink.json")
    cell = next(v for v in links.values() if v.get("kind") == "TABLE_CELL")
    _dump(ex / "10-evidence-relink.json", {"_excerpt": True, "_note": "evidenceKey → 저장된 파싱 결과의 원문 위치·표 셀",
                                           "tableCell": cell, "text": next(v for v in links.values() if v.get("kind") == "TEXT")})
    _dump(ex / "11-rerank-bm25-and-relink.json", _load(run, "A-rerank-bm25.json"))
    b = _load(run, "B-final-postprocess.json")
    _dump(ex / "12-postprocess-partial-documents.json", {
        "_excerpt": True, "_note": "PARTIAL 문서가 있는 공고: overallStatus PARTIAL (022 미채택 정책 예시)",
        **{k: b[k] for k in ("overallStatus", "overallReason")}, "documents": b["source"]["documents"]})


def error_examples(out):
    ex = out / "examples" / "errors"
    with tempfile.TemporaryDirectory(prefix="p105-errors-") as d:
        empty = Path(d) / "no-model"
        empty.mkdir()
        app = create_app(Path(d) / "data", parser=SubprocessParser(), model_dir=str(empty), require_model=True,
                         max_body_bytes=1000)
        with TestClient(app) as c, patch.dict(os.environ, {policy.AUTH_TOKEN_ENV: "example-token"}):
            h = {"Authorization": "Bearer example-token", "X-Request-Id": "example-request-1"}
            _dump(ex / "401.json", c.post("/internal/v1/structuring/postprocess", json={}).json())
            _dump(ex / "422-validation.json", c.post("/internal/v1/rerank", json={"requestId": 1}, headers=h).json())
            _dump(ex / "404-parse-api-error.json", c.get("/internal/v1/document-processes/apj-x", headers=h).json())
            _dump(ex / "413.json", c.post("/internal/v1/rerank", content=b"{" + b" " * 2000 + b"}", headers=dict(
                h, **{"Content-Type": "application/json"})).json())
            _dump(ex / "503-model-required.json", c.get("/health/ready").json())


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--run", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args(argv)
    out = Path(args.out)
    spec = openapi()
    PACKAGE_OPENAPI.write_text(json.dumps(spec, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    _dump(out / "openapi.json", spec)
    for model in (IntegratedParsedDocument, IntegratedParseResultEnvelope, IntegrationExtension, ProjectionRequest):
        _dump(out / "schemas" / f"{model.__name__}.json", model.model_json_schema())
    examples(Path(args.run), out)
    error_examples(out)
    print("written", out)


if __name__ == "__main__":
    main()
