"""Writes the OpenAPI document, JSON Schemas and BE examples.

python -m notice_ai.parse_api.export_contract --out <dir> [--from-run <e2e run dir>]

openapi.json is also kept next to this file (tests compare it with the live app). Examples taken from an e2e
run are validated against the Pydantic models; long public-notice results are cut to a few blocks/units and
marked so (the full bodies stay in the run folder).
"""
import argparse
import json
import tempfile
from pathlib import Path

from .app import create_app
from .models import Accepted, DocumentProcessRequest, JobStatusBody, ParsedDocument, ParseResultEnvelope

HERE = Path(__file__).resolve().parent


def openapi_doc():
    with tempfile.TemporaryDirectory() as td:
        return create_app(Path(td), start_worker=False).openapi()


def _dump(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def _trim(env, keep=3):
    doc = env["parsedDocument"]
    nb, nu = len(doc["blocks"]), len(doc["units"])
    if nb <= keep and nu <= keep:
        return env
    out = json.loads(json.dumps(env))
    d = out["parsedDocument"]
    d["blocks"], d["units"] = d["blocks"][:keep], d["units"][:keep]
    seg = d["extensions"]["parseApi"].get("segmentation", {})
    if "blockAliases" in seg:
        seg["blockAliases"] = {}
    d["extensions"]["parseApi"]["processingUnits"] = d["extensions"]["parseApi"]["processingUnits"][:keep]
    out["_exampleNote"] = (f"예시용으로 blocks {nb}→{keep}, units {nu}→{keep}, processingUnits 앞 {keep}개만 남김. "
                           "resultContentSha256·blocksSha256은 원본 전체 값이므로 이 축약본으로 재계산되지 않는다.")
    return out


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--from-run")
    args = ap.parse_args(argv)
    out = Path(args.out)
    spec = openapi_doc()
    _dump(HERE / "openapi.json", spec)
    _dump(out / "openapi.json", spec)
    for name, model in [("DocumentProcessRequest", DocumentProcessRequest), ("ParsedDocument", ParsedDocument),
                        ("ParseResultEnvelope", ParseResultEnvelope), ("JobStatus", JobStatusBody),
                        ("Accepted", Accepted)]:
        _dump(out / "schemas" / f"{name}.schema.json", model.model_json_schema())
    if args.from_run:
        run = Path(args.from_run)
        ex = out / "examples"
        for f in sorted(run.glob("*.result.json")):
            stem = f.name[: -len(".result.json")]
            env = json.loads(f.read_bytes())
            ParseResultEnvelope.model_validate(env)
            _dump(ex / f"result_{stem}.json", _trim(env))
            st = json.loads((run / f"{stem}.status.json").read_bytes())
            JobStatusBody.model_validate(st)
            _dump(ex / f"status_{stem}.json", st)
            acc = json.loads((run / f"{stem}.accepted.json").read_bytes())
            Accepted.model_validate(acc)
            _dump(ex / f"accepted_{stem}.json", acc)
    print(f"wrote {out}")


if __name__ == "__main__":
    main()
