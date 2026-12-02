"""End-to-end local demonstration over real HTTP (task 105). Run with the task-101 interpreter from ai-lab:

  python -m notice_ai.integration_api.harness --out ../output/ai-integrated-20261102 [--cross-encoder]

Writes a NEW run folder <out>/runs/<timestamp>-e2e-http/ (refuses an existing one): summary.json (every check with
expected / observed / pass), results/ (parse envelopes, projection, post-processing, rerank, relink), server.log.

What is real: the integrated server process on 127.0.0.1, a local file server standing in for signed URLs, the
parser child processes, public sample files (J2, H1, E1, L4, J1) and synthetic ones, post-processing and BM25
(and with --cross-encoder one small CPU reranker call under the shared lock).
What is NOT: no BE, no GMS. Stage responses are SYNTHETIC_MECHANICAL (demo.py) keyed to this run's promptUnits;
they test the wiring, not extraction quality. The stored public J responses are only replayed by task 101's own
regression tests; here they are used once to show that they are refused against a new parse.
"""
import argparse
import hashlib
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import uuid
from datetime import datetime
from pathlib import Path

import httpx

from ..util import sha256_text
from . import demo, policy
from .projection import company_candidates, postprocess_request, relink_candidates, relink_evidence
from .tests import fixtures as fx

NOTICE_A = ["J2.pdf", "E1.hwpx", "list_numbering.docx"]
NOTICE_B = ["S08_mixed.pdf", "L4.hwpx"]
STATUS_SAMPLES = ["H1.pdf", "S06_merged_table.docx", "S07_scan_from_S01.pdf", "S09_certificate.png", "J1.hwp",
                  "empty.docx"]
COMPANY = ["company_contract.pdf", "S06_merged_table.docx"]


class Run:
    def __init__(self, folder):
        self.dir = folder
        (folder / "results").mkdir(parents=True)
        self.checks = []

    def check(self, name, expected, observed, ok=None):
        ok = (expected == observed) if ok is None else bool(ok)
        self.checks.append({"check": name, "expected": expected, "observed": observed, "pass": ok})
        print(("PASS " if ok else "FAIL ") + name, flush=True)
        return ok

    def save(self, name, obj):
        (self.dir / "results" / name).write_text(json.dumps(obj, ensure_ascii=False, indent=1), encoding="utf-8")


def _free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def _start_server(run, data_dir, token, port):
    env = dict(os.environ, **{policy.AUTH_TOKEN_ENV: token, "PYTHONIOENCODING": "utf-8"})
    log = open(run.dir / "server.log", "wb")
    flags = subprocess.CREATE_NEW_PROCESS_GROUP if sys.platform == "win32" else 0
    proc = subprocess.Popen([sys.executable, "-B", "-m", "notice_ai.integration_api", "--port", str(port),
                             "--data-dir", str(data_dir)], cwd=str(policy.AI_LAB), stdout=log, stderr=subprocess.STDOUT,
                            env=env, creationflags=flags)
    base = f"http://127.0.0.1:{port}"
    for _ in range(300):
        try:
            if httpx.get(base + "/health/live", timeout=1).status_code == 200:
                return proc, log, base
        except httpx.HTTPError:
            pass
        time.sleep(0.2)
    raise RuntimeError("server did not start")


def _stop_server(proc, log):
    graceful = False
    try:
        if sys.platform == "win32":
            proc.send_signal(signal.CTRL_BREAK_EVENT)
        else:
            proc.send_signal(signal.SIGINT)
        proc.wait(timeout=20)
        graceful = True
    except Exception:
        proc.kill()
        proc.wait(timeout=20)
    log.close()
    return graceful


def _port_open(port):
    with socket.socket() as s:
        s.settimeout(0.5)
        return s.connect_ex(("127.0.0.1", port)) == 0


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--cross-encoder", action="store_true", help="one small CPU reranker call (shared lock)")
    args = ap.parse_args(argv)
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    run = Run(Path(args.out) / "runs" / f"{stamp}-e2e-http")
    started = time.perf_counter()
    tmp = Path(tempfile.mkdtemp(prefix="p105-e2e-"))
    token = uuid.uuid4().hex
    H = {"Authorization": f"Bearer {token}"}
    meta = {"runId": run.dir.name, "kind": "LOCAL_E2E_HTTP", "stageResponses": "SYNTHETIC_MECHANICAL",
            "be": "NOT_CONNECTED (harness stands in)", "gms": "NOT_CALLED", "apiPython": sys.version.split()[0]}
    server = log = None
    try:
        files = fx.stage_files(tmp / "served", fx.make_synthetic(tmp / "syn") and tmp / "syn")
        meta["samples"] = {k: {"format": v[1], "origin": v[2], "sha256": v[3], "sizeBytes": v[0].stat().st_size}
                           for k, v in files.items()}
        srv = fx.FileServer(tmp / "served")
        port = _free_port()
        data_dir = run.dir / "server-data"
        server, log, base = _start_server(run, data_dir, token, port)
        c = httpx.Client(base_url=base, timeout=60)
        ready = c.get("/health/ready").json()
        run.save("health-ready.json", ready)
        run.check("health/ready 200 with PDF/HWPX/DOCX READY, OCR OFF",
                  ["READY", "READY", "READY", "OFF"],
                  [ready["parsing"]["formats"][f]["state"] for f in ("PDF", "HWPX", "DOCX")] + [ready["parsing"]["ocr"]])
        run.check("401 without token (parse route)", 401,
                  c.post("/internal/v1/document-processes", json={}).status_code)
        rid = "harness-rid-1"
        r = c.post("/internal/v1/rerank", json={}, headers=dict(H, **{"X-Request-Id": rid}))
        run.check("422 validation + X-Request-Id echoed", [422, rid, rid],
                  [r.status_code, r.headers.get("x-request-id"), r.json()["meta"]["requestId"]])

        # ---- parse everything over HTTP ----------------------------------------------------------------
        nv_a, nv_b, nv_s, company = (str(uuid.uuid4()) for _ in range(4))
        plan = [(n, "NOTICE", nv_a) for n in NOTICE_A] + [(n, "NOTICE", nv_b) for n in NOTICE_B] + \
               [(n, "NOTICE", nv_s) for n in STATUS_SAMPLES] + [(n, "COMPANY", None) for n in COMPANY]
        jobs = []
        for name, domain, nv in plan:
            p, fmt, origin, sha = files[name]
            body = fx.parse_request(srv, name, fmt, sha, p.stat().st_size, domain=domain, notice_version_id=nv,
                                    company_id=company)
            t0 = time.perf_counter()
            r = c.post("/internal/v1/document-processes", json=body, headers=H)
            jobs.append((name, domain, r.json()["aiJobId"], t0, body))
        envs, parsed = {}, {}
        for name, domain, job, t0, body in jobs:
            for _ in range(3000):
                s = c.get(f"/internal/v1/document-processes/{job}", headers=H).json()
                if s["status"] not in ("QUEUED", "PROCESSING"):
                    break
                time.sleep(0.1)
            wall = round(time.perf_counter() - t0, 2)
            r1 = c.get(f"/internal/v1/document-processes/{job}/result", headers=H)
            r2 = c.get(f"/internal/v1/document-processes/{job}/result", headers=H)
            env = r1.json()
            key = f"{domain}:{name}"
            envs[key] = env
            d = env["parsedDocument"]
            ext = d["extensions"]
            parsed[key] = {"jobStatus": s["status"], "documentStatus": d["documentStatus"],
                           "coverage": d["coverage"]["state"], "missingUnits": d["coverage"]["missingUnits"],
                           "reasons": [x["code"] for x in d["coverage"]["reasons"]],
                           "warnings": [w["code"] for w in d["warnings"]], "blocks": len(d["blocks"]),
                           "tableCells": sum(1 for b in d["blocks"] if b["kind"] == "TABLE_CELL"),
                           "units": len(d["units"]), "parserVersion": d["versions"]["parserVersion"],
                           "pipelineVersion": d["versions"]["pipelineVersion"],
                           "characters": ext["integration"]["characters"]["totals"],
                           "resultBytesStable": r1.content == r2.content,
                           "secondsSubmitToResult_includesQueue": wall}
            run.save(f"parse-{domain}-{name}.json", env)
        run.save("parse-summary.json", parsed)
        run.check("all parse jobs SUCCEEDED and result bytes stable on re-read", True,
                  all(v["jobStatus"] == "SUCCEEDED" and v["resultBytesStable"] for v in parsed.values()))
        expect = {"NOTICE:J2.pdf": "PARSED", "NOTICE:E1.hwpx": "PARSED", "NOTICE:list_numbering.docx": "PARSED",
                  "NOTICE:S08_mixed.pdf": "PARTIAL", "NOTICE:L4.hwpx": "PARTIAL", "NOTICE:H1.pdf": "PARSED",
                  "NOTICE:S06_merged_table.docx": "PARSED", "NOTICE:S07_scan_from_S01.pdf": "NO_TEXT",
                  "NOTICE:S09_certificate.png": "UNSUPPORTED_FORMAT", "NOTICE:J1.hwp": "UNSUPPORTED_FORMAT",
                  "NOTICE:empty.docx": "NO_TEXT", "COMPANY:company_contract.pdf": "PARSED",
                  "COMPANY:S06_merged_table.docx": "PARSED"}
        run.check("documentStatus per sample", expect, {k: parsed[k]["documentStatus"] for k in expect})
        run.check("mixed/scan samples never COMPLETE (S08 PARTIAL, S07 NO_TEXT/NOT_PROCESSED)",
                  [["page:2", "page:4", "page:5", "page:6"], "PARTIAL", "NOT_PROCESSED"],
                  [sorted(parsed["NOTICE:S08_mixed.pdf"]["missingUnits"]), parsed["NOTICE:S08_mixed.pdf"]["coverage"],
                   parsed["NOTICE:S07_scan_from_S01.pdf"]["coverage"]])
        run.check("empty DOCX is NO_TEXT with COMPLETE coverage (normal zero, not failure)", ["NO_TEXT", "COMPLETE"],
                  [parsed["NOTICE:empty.docx"]["documentStatus"], parsed["NOTICE:empty.docx"]["coverage"]])
        run.check("H1 control characters kept in text and reported", [2925, True],
                  [parsed["NOTICE:H1.pdf"]["characters"].get("controlChars"),
                   "CONTROL_CHARACTERS_IN_TEXT" in parsed["NOTICE:H1.pdf"]["warnings"]])
        run.check("HWPX/DOCX table cells extracted (E1 35, L4 1212, S06 13)", [35, 1212, 13],
                  [parsed["NOTICE:E1.hwpx"]["tableCells"], parsed["NOTICE:L4.hwpx"]["tableCells"],
                   parsed["NOTICE:S06_merged_table.docx"]["tableCells"]])

        # ---- notice A: projection -> prepare -> synthetic stage 1/2 -> post-processing -> relink --------------
        title = "합성 통합 시험 공고 A (공개 J2·E1 + 합성 DOCX)"
        a_envs = [envs[f"NOTICE:{n}"] for n in NOTICE_A]
        proj = c.post("/internal/v1/structuring/source-projection",
                      json={"title": title, "noticeVersionId": nv_a, "parseResults": a_envs}, headers=H).json()
        run.save("A-projection.json", proj)
        md = proj["sourceManifest"]["documents"]
        run.check("projection manifest format/parserVersion/blockCount from parse results",
                  [[e["parsedDocument"]["extensions"]["parseApi"]["format"]["detected"],
                    e["parsedDocument"]["versions"]["parserVersion"], len(e["parsedDocument"]["blocks"])]
                   for e in a_envs], [[d["format"], d["parserVersion"], d["blockCount"]] for d in md])
        pp0 = c.post("/internal/v1/structuring/postprocess", json=postprocess_request(proj, request_id="A-prepare",
                     notice_version_id=nv_a), headers=H).json()
        nx1 = pp0["nextModelRequest"]
        pu = nx1["promptUnits"]
        run.save("A-prepare-postprocess.json", pp0)
        doc_unit_ids = {u["unitId"] for e in a_envs for u in e["parsedDocument"]["units"]}
        run.check("notice promptUnits keyed to manifest, disjoint from document unitIds",
                  [True, True, list(range(len(pu)))],
                  [all(u["unitKey"].startswith(f"seg-v2:{proj['sourceManifest']['inputManifestSha256'][:12]}:")
                       for u in pu), not (doc_unit_ids & {u["unitKey"] for u in pu}), [u["n"] for u in pu]])
        stage1_input = nx1["request"]["input"] if isinstance(nx1["request"].get("input"), str) else \
            json.dumps(nx1["request"], ensure_ascii=False)
        run.check("typed list markers '1.' and '3)' reach the stage-1 GMS input", [True, True],
                  ["1. 직접 입력한 번호 항목" in stage1_input, "3) 괄호 번호 항목" in stage1_input])
        run.check("auto-numbering marker not injected into stage-1 input", False, "1. 자동 번호 첫째" in stage1_input)
        p1, rule = demo.stage1_payload(pu, proj)
        st1 = {"status": "RESPONDED", "requestSha256": nx1["requestSha256"],
               "response": demo.model_response(p1, "resp_synthetic_A1")}
        pp1 = c.post("/internal/v1/structuring/postprocess", json=postprocess_request(
            proj, request_id="A-stage1", notice_version_id=nv_a, stage1=st1), headers=H).json()
        nx2 = pp1["nextModelRequest"]
        p2 = demo.stage2_payload(pp1)
        st2 = {"status": "RESPONDED", "requestSha256": nx2["requestSha256"],
               "response": demo.model_response(p2, "resp_synthetic_A2")}
        final = c.post("/internal/v1/structuring/postprocess", json=postprocess_request(
            proj, request_id="A-final", notice_version_id=nv_a, stage1=st1, stage2=st2), headers=H).json()
        run.save("A-synthetic-stage-responses.json", {"note": "SYNTHETIC_MECHANICAL, not GMS output", "rule": rule,
                                                       "stage1": st1, "stage2": st2})
        run.save("A-final-postprocess.json", final)
        run.check("stage requests VERIFIED and both stages COMPLETED (synthetic)",
                  ["VERIFIED", "COMPLETED", "VERIFIED", "COMPLETED"],
                  [final["stages"]["stage1"]["requestIdentity"], final["stages"]["stage1"]["status"],
                   final["stages"]["stage2"]["requestIdentity"], final["stages"]["stage2"]["status"]])
        links = relink_evidence(final, a_envs)
        run.save("A-evidence-relink.json", links)
        run.check("every evidence key relinks to a stored source position", True,
                  bool(links) and all(v["status"] == "LINKED" for v in links.values()))
        cells = [v for v in links.values() if v.get("kind") == "TABLE_CELL"]
        run.check("relinked TABLE_CELL evidence keeps tableId/row/column/span equal to its location", [True, True],
                  [bool(cells), all(v["table"] and (v["table"]["row"], v["table"]["column"]) ==
                                    (v["location"]["row"], v["location"]["column"]) for v in cells)])

        # ---- notice C (H1): control characters through projection and back ---------------------------------
        h1 = [envs["NOTICE:H1.pdf"]]
        projc = c.post("/internal/v1/structuring/source-projection",
                       json={"title": "공개 H1 제어문자 경로 확인", "noticeVersionId": nv_s, "parseResults": h1},
                       headers=H).json()
        dc = projc["documents"][0]
        run.check("projection replaces control chars only, recomputes hashes and spanKeys",
                  [True, False, True],
                  [len(dc["textChangedBlockIds"]) > 0, any("\x01" in b["text"] for b in projc["blocks"]),
                   dc["projectedBlocksSha256"] != dc["rawBlocksSha256"] and
                   all(b["spanKey"].endswith("@" + dc["projectedBlocksSha256"][:12]) for b in projc["blocks"])])
        c0 = c.post("/internal/v1/structuring/postprocess", json=postprocess_request(projc, request_id="C-prepare"),
                    headers=H).json()
        c1p, _ = demo.stage1_payload(c0["nextModelRequest"]["promptUnits"], projc)
        cfin = c.post("/internal/v1/structuring/postprocess", json=postprocess_request(projc, request_id="C-stage1", stage1={
            "status": "RESPONDED", "requestSha256": c0["nextModelRequest"]["requestSha256"],
            "response": demo.model_response(c1p, "resp_synthetic_C1")}), headers=H).json()
        lc = relink_evidence(cfin, h1)
        changed = [v for v in lc.values() if v["blockId"] in set(dc["textChangedBlockIds"])]
        run.save("C-evidence-relink.json", lc)
        run.check("evidence on changed blocks relinks to raw text with the control characters", [True, True, True],
                  [bool(changed), all(v["status"] == "LINKED" and not v["quoteEqualsRawText"] for v in changed),
                   all("\x01" in v["rawText"] for v in changed)])

        # ---- contract refusals over HTTP ----------------------------------------------------------------
        def code(resp):
            return [resp.status_code, resp.json()["error"]["code"]]

        bad = postprocess_request(proj, request_id="A-bad-units", prompt_units=[dict(u, unitKey=u["unitKey"] + "x")
                                                                                for u in pu])
        run.check("wrong promptUnits refused", [422, "PROMPT_UNITS_MISMATCH"],
                  code(c.post("/internal/v1/structuring/postprocess", json=bad, headers=H)))
        bad = postprocess_request(proj, request_id="A-bad-manifest")
        bad["sourceManifest"] = dict(bad["sourceManifest"], inputManifestSha256="0" * 64)
        run.check("manifest hash tamper refused", [422, "MANIFEST_HASH_MISMATCH"],
                  code(c.post("/internal/v1/structuring/postprocess", json=bad, headers=H)))
        bad = postprocess_request(proj, request_id="A-bad-version")
        bad["blocks"][0] = dict(bad["blocks"][0], parseResultId="prs-" + "f" * 32)
        run.check("block from another parse result refused", [422, "SOURCE_VERSION_MISMATCH"],
                  code(c.post("/internal/v1/structuring/postprocess", json=bad, headers=H)))
        bad = postprocess_request(proj, request_id="A-bad-sha", stage1=dict(st1, requestSha256="1" * 64))
        run.check("stage-1 response for another request body refused", [422, "MODEL_REQUEST_MISMATCH"],
                  code(c.post("/internal/v1/structuring/postprocess", json=bad, headers=H)))
        from ..evidence_api import j_replay
        if j_replay.available("v2"):
            s1 = j_replay.entries("v2")[0]
            forced = postprocess_request(proj, request_id="A-forced-J", stage1={
                "status": "RESPONDED", "requestSha256": s1["keyMaterial"]["requestSha256"], "response": s1["response"]})
            run.check("stored public J response forced onto a new parse is refused", [422, "MODEL_REQUEST_MISMATCH"],
                      code(c.post("/internal/v1/structuring/postprocess", json=forced, headers=H)))
        tampered = json.loads(json.dumps(a_envs[0]))
        tampered["parsedDocument"]["blocks"][0]["text"] += " "
        run.check("tampered parse envelope refused by projection", [422, "RESULT_HASH_MISMATCH"],
                  code(c.post("/internal/v1/structuring/source-projection", json={
                      "title": title, "noticeVersionId": nv_a, "parseResults": [tampered]}, headers=H)))
        run.check("parse result of another notice version refused", [422, "NOTICE_VERSION_MISMATCH"],
                  code(c.post("/internal/v1/structuring/source-projection", json={
                      "title": title, "noticeVersionId": nv_a,
                      "parseResults": a_envs + [envs["NOTICE:H1.pdf"]]}, headers=H)))

        # ---- notice B: partial documents never give a COMPLETE result --------------------------------------
        b_envs = [envs[f"NOTICE:{n}"] for n in NOTICE_B]
        projb = c.post("/internal/v1/structuring/source-projection",
                       json={"title": "합성 통합 시험 공고 B (부분 파싱 문서)", "noticeVersionId": nv_b,
                             "parseResults": b_envs}, headers=H).json()
        b0 = c.post("/internal/v1/structuring/postprocess", json=postprocess_request(projb, request_id="B-prepare"),
                    headers=H).json()
        b1p, _ = demo.stage1_payload(b0["nextModelRequest"]["promptUnits"], projb)
        b1 = {"status": "RESPONDED", "requestSha256": b0["nextModelRequest"]["requestSha256"],
              "response": demo.model_response(b1p, "resp_synthetic_B1")}
        bpp1 = c.post("/internal/v1/structuring/postprocess", json=postprocess_request(
            projb, request_id="B-stage1", stage1=b1), headers=H).json()
        nb2 = bpp1["nextModelRequest"]
        b2 = None if nb2 is None else {"status": "RESPONDED", "requestSha256": nb2["requestSha256"],
                                       "response": demo.model_response(demo.stage2_payload(bpp1), "resp_synthetic_B2")}
        bfinal = c.post("/internal/v1/structuring/postprocess", json=postprocess_request(
            projb, request_id="B-final", stage1=b1, stage2=b2), headers=H).json()
        run.save("B-final-postprocess.json", bfinal)
        run.check("notice with PARTIAL documents is never COMPLETE (022: not adoptable)",
                  ["PARTIAL", "SOME_DOCUMENTS_PARTIALLY_PARSED"], [bfinal["overallStatus"], bfinal["overallReason"]])

        # ---- rerank: tree conditions vs company document units ----------------------------------------------
        cands = []
        for n in COMPANY:
            cands += company_candidates(envs[f"COMPANY:{n}"], company)
        queries = demo.queries_from_tree(final) or [{"queryId": "q-fixed", "text": "소프트웨어사업자 실적",
                                                     "textSha256": sha256_text("소프트웨어사업자 실적")}]
        rr_body = {"requestId": "A-rerank-bm25", "rerankSchemaMajor": 0, "purpose": "TASK_EVIDENCE",
                   "accessScope": {"companyId": company, "dataBasis": "COMPANY_SHARED", "noticeVersionId": nv_a},
                   "queries": queries, "candidates": cands, "options": {"scorer": "BM25_ONLY", "topK": 3}}
        rr = c.post("/internal/v1/rerank", json=rr_body, headers=H).json()
        rl = relink_candidates(rr, [envs[f"COMPANY:{n}"] for n in COMPANY])
        run.save("A-rerank-bm25.json", {"request": rr_body, "response": rr, "relink": rl})
        run.check("BM25 rerank ranks company units and every ranked id relinks", True,
                  bool(rl) and all(x["status"] == "LINKED" for x in rl) and rr["scorer"]["name"] == "BM25_ONLY")
        foreign = json.loads(json.dumps(rr_body))
        foreign["candidates"][0]["scope"]["companyId"] = str(uuid.uuid4())
        run.check("candidate of another company refused", [422, "CANDIDATE_SCOPE_MISMATCH"],
                  code(c.post("/internal/v1/rerank", json=foreign, headers=H)))
        if args.cross_encoder:
            ce = dict(rr_body, requestId="A-rerank-ce", queries=queries[:1], candidates=cands[:5],
                      options={"scorer": "CROSS_ENCODER", "topK": 3})
            r = c.post("/internal/v1/rerank", json=ce, headers=H, timeout=300)
            body = r.json()
            run.save("A-rerank-cross-encoder.json", {"request": ce, "status": r.status_code, "response": body})
            run.check("CROSS_ENCODER callable (1 query, <=5 candidates; quality not measured)", [200, "CROSS_ENCODER"],
                      [r.status_code, (body.get("scorer") or {}).get("name") if r.status_code == 200 else
                       body["error"]["code"]])

        # ---- shutdown, restart, immutability -------------------------------------------------------------
        h = c.get("/health/ready").json()
        run.check("no parser child left running before shutdown", 0, h["parsing"]["parserProcess"]["activeChildren"])
        c.close()
        graceful = _stop_server(server, log)
        server = None
        run.check("server stopped and port closed", False, _port_open(port))
        meta["gracefulShutdown"] = graceful
        server, log, base = _start_server(run, data_dir, token, port)
        c = httpx.Client(base_url=base, timeout=60)
        name, domain, job, _, _ = jobs[0]
        again = c.get(f"/internal/v1/document-processes/{job}/result", headers=H)
        before = (run.dir / "results" / f"parse-{domain}-{name}.json").read_text(encoding="utf-8")
        run.check("result identical after restart (immutable)", True,
                  json.loads(again.content) == json.loads(before))
        c.close()
        _stop_server(server, log)
        server = None
        left = [p.name for p in (data_dir / "work").iterdir()] if (data_dir / "work").exists() else []
        run.check("no temporary source files left in server work dir", [], left)
        srv.close()
    finally:
        if server is not None:
            _stop_server(server, log)
        shutil.rmtree(tmp, ignore_errors=True)
    meta["tempRemoved"] = not tmp.exists()
    meta["seconds"] = round(time.perf_counter() - started, 1)
    summary = dict(meta, passed=sum(c["pass"] for c in run.checks), failed=sum(not c["pass"] for c in run.checks),
                   checks=run.checks)
    (run.dir / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=1), encoding="utf-8")
    sums = []
    for p in sorted(run.dir.rglob("*")):
        if p.is_file() and "server-data" not in p.parts:
            sums.append(f"{hashlib.sha256(p.read_bytes()).hexdigest()}  {p.relative_to(run.dir).as_posix()}")
    (run.dir / "SHA256SUMS.txt").write_text("\n".join(sums) + "\n", encoding="utf-8")
    print(json.dumps({"run": str(run.dir), "passed": summary["passed"], "failed": summary["failed"]}))
    return 0 if summary["failed"] == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
