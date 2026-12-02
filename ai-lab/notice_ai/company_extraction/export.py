"""Write OpenAPI, JSON Schemas, the BE1 mapping and synthetic examples into a new directory (refuses an existing one).

  python -m notice_ai.company_extraction.export --out <dir>

Examples are SYNTHETIC: documents from samples.py, model responses built by hand from the gold spec (and broken
copies of them for the counterexamples). They show shapes and checks, not extraction quality.
"""
import argparse
import json
from pathlib import Path

from .app import create_app
from .fields import NOT_PRODUCED_BE1_KEYS, PROFILE_FIELDS_VERSIONS, be1_mapping
from .models import CompanyPostprocessRequest, CompanyPostprocessResult, CompanyPrepareRequest
from . import samples as S
from .service import postprocess, prepare


def _w(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def _post(body):
    return postprocess(CompanyPostprocessRequest.model_validate(body), body)


def _counterexamples():
    out = {}
    idx = S.block_index(S.documents()["C1"])
    o = S.model_output("C1")
    o["candidates"][0]["fields"]["performanceStatus"]["value"] = "COMPLETED"
    o["candidates"][0]["fields"]["shareAmount"] = {"text": "₩300,000,000", "src": idx["C1-s0-P003-T1R3C1"]}
    o["candidates"][0]["fields"]["totalAmount"] = {"text": "150,000,000원", "src": idx["C1-s0-P006-T2R1C1"]}
    out["C1-contract-as-completed-share-as-total-other-table-amount"] = o
    idx = S.block_index(S.documents()["C3"])
    o = S.model_output("C3")
    o["candidates"][0]["fields"]["validUntil"] = {"text": "2024. 3. 4.", "src": idx["C3-p1-b6"]}
    o["candidates"][1]["fields"]["validUntil"] = {"text": "2027. 3. 3.", "src": idx["C3-p1-b7"]}
    out["C3-issue-date-as-expiry-and-other-certificate-validity"] = o
    return out


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    args = ap.parse_args(argv)
    out = Path(args.out)
    if out.exists():
        raise SystemExit(f"refusing to write into existing {out}")
    _w(out / "openapi.json", create_app().openapi())
    for name, model in (("PrepareRequest", CompanyPrepareRequest), ("PostprocessRequest", CompanyPostprocessRequest),
                        ("PostprocessResult", CompanyPostprocessResult)):
        _w(out / "schemas" / f"{name}.schema.json", model.model_json_schema())
    _w(out / "be1-mapping.json", be1_mapping())
    _w(out / "be1-versions.json", {"profileFieldsVersions": list(PROFILE_FIELDS_VERSIONS),
                                   "notProducedBe1Keys": list(NOT_PRODUCED_BE1_KEYS)})
    shas = {}
    for key in ("C1", "C2", "C3", "C2K"):
        body = S.request(key)
        p = prepare(CompanyPostprocessRequest.model_validate(body), body)
        shas[key] = p["modelRequest"]["requestSha256"]
        _w(out / "examples" / key / "prepare.request.json", body)
        _w(out / "examples" / key / "prepare.response.json", p)
        doc = S.c2_thousand_won() if key == "C2K" else None
        pbody = S.request(key, stage=S.responded(S.model_output(key, doc), shas[key]))
        _w(out / "examples" / key / "postprocess.request.json", pbody)
        _w(out / "examples" / key / "postprocess.response.json", _post(pbody))
    for name, o in _counterexamples().items():
        key = name[:2]
        pbody = S.request(key, stage=S.responded(o, shas[key]))
        _w(out / "examples" / "counterexamples" / f"{name}.response.json", _post(pbody))
    print(json.dumps({"out": str(out), "requestSha256": shas}, ensure_ascii=False))


if __name__ == "__main__":
    main()
