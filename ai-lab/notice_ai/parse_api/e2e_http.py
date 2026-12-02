"""Real-HTTP end-to-end check: uvicorn on 127.0.0.1 (subprocess) + a local file server on an automatic port.

python -m notice_ai.parse_api.e2e_http --run-dir <new folder> [--port 8766]

Serves temporary copies of public notice files and synthetic files, posts jobs, polls, reads each result twice,
restarts the server on the same data folder and reads the results again. Writes summary.json and the HTTP
bodies to --run-dir (refuses an existing folder). The server is stopped and temporary copies are removed.
"""
import argparse
import functools
import hashlib
import http.server
import json
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

from .tests.fixtures import PUBLIC, RAW, make_all

AI_LAB = Path(__file__).resolve().parents[2]


class _Quiet(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


def _call(method, url, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as ex:
        return ex.code, ex.read()


def _port_free(port):
    with socket.socket() as s:
        return s.connect_ex(("127.0.0.1", port)) != 0


def _start(port, data_dir, log):
    proc = subprocess.Popen([sys.executable, "-m", "notice_ai.parse_api", "--port", str(port), "--data-dir", str(data_dir)],
                            cwd=AI_LAB, stdout=log, stderr=subprocess.STDOUT)
    for _ in range(200):
        try:
            if _call("GET", f"http://127.0.0.1:{port}/health/ready")[0] == 200:
                return proc
        except (urllib.error.URLError, ConnectionError):
            pass
        time.sleep(0.1)
    proc.terminate()
    raise RuntimeError("server did not become ready")


def _stop(proc, port):
    proc.terminate()
    proc.wait(15)
    for _ in range(50):
        if _port_free(port):
            return True
        time.sleep(0.1)
    return False


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--run-dir", required=True)
    ap.add_argument("--port", type=int, default=8766)
    args = ap.parse_args(argv)
    run = Path(args.run_dir)
    run.mkdir(parents=True, exist_ok=False)
    port = args.port
    if not _port_free(port):
        raise SystemExit(f"port {port} is in use; pass another --port (no process is stopped)")
    files = Path(tempfile.mkdtemp(prefix="p100-e2e-files-"))
    make_all(files)
    cases = [(n, f, "NOTICE") for n, f in PUBLIC.items() if (RAW / n).exists()]
    for n, _, _ in cases:
        shutil.copyfile(RAW / n, files / n)
    cases += [("company.pdf", "PDF", "COMPANY"), ("mixed.pdf", "PDF", "NOTICE"), ("photo.jpg", "JPG", "COMPANY")]
    httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(_Quiet, directory=str(files)))
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    fport = httpd.server_address[1]
    base = f"http://127.0.0.1:{port}/internal/v1/document-processes"
    summary = {"port": port, "fileServerPort": fport, "cases": [], "python": sys.version.split()[0]}
    log = open(run / "server.log", "wb")
    proc = _start(port, run / "server-data", log)
    try:
        jobs = []
        for name, fmt, domain in cases:
            path = files / name
            nv = str(uuid.uuid4())
            body = {"serviceJobId": str(uuid.uuid4()), "attemptNo": 1, "documentDomain": domain,
                    "documentId": str(uuid.uuid4()), "contentVersion": 1,
                    "noticeVersionId": nv if domain == "NOTICE" else None,
                    "accessScope": {"noticeVersionId": nv} if domain == "NOTICE" else {"companyId": str(uuid.uuid4())},
                    "file": {"downloadUrl": f"http://127.0.0.1:{fport}/{name}?signature=e2e-not-a-secret",
                             "expiresAt": "2030-01-01T00:00:00Z", "fileFormat": fmt, "fileName": name,
                             "sizeBytes": path.stat().st_size,
                             "sha256": hashlib.sha256(path.read_bytes()).hexdigest()},
                    "requestedOutputs": ["BLOCKS", "UNITS"], "parseSchemaMajor": 0, "resultDelivery": "POLLING"}
            t0 = time.perf_counter()
            code, raw = _call("POST", base, body)
            acc = json.loads(raw)
            jobs.append((name, body, acc, t0))
            (run / f"{name}.accepted.json").write_bytes(raw)
            assert code == 202, raw
        for name, body, acc, t0 in jobs:
            aj = acc["aiJobId"]
            while True:
                code, raw = _call("GET", f"{base}/{aj}")
                st = json.loads(raw)
                if st["status"] not in ("QUEUED", "PROCESSING"):
                    break
                time.sleep(0.05)
            elapsed = time.perf_counter() - t0
            (run / f"{name}.status.json").write_bytes(raw)
            c1, r1 = _call("GET", f"{base}/{aj}/result")
            c2, r2 = _call("GET", f"{base}/{aj}/result")
            (run / f"{name}.result.json").write_bytes(r1)
            doc = json.loads(r1)["parsedDocument"]
            summary["cases"].append({"file": name, "declared": body["file"]["fileFormat"], "domain": body["documentDomain"],
                                     "fileSha256": body["file"]["sha256"], "aiJobId": aj, "status": st["status"],
                                     "documentStatus": doc["documentStatus"], "coverage": doc["coverage"]["state"],
                                     "blocks": len(doc["blocks"]), "units": len(doc["units"]),
                                     "resultHttp": [c1, c2], "sameBytesTwice": r1 == r2,
                                     "resultSha256": hashlib.sha256(r1).hexdigest(),
                                     "secondsSubmitToFinishedPoll": round(elapsed, 3)})
        summary["stoppedCleanly"] = _stop(proc, port)
        proc = _start(port, run / "server-data", log)  # restart on the same data folder
        for case in summary["cases"]:
            code, raw = _call("GET", f"{base}/{case['aiJobId']}/result")
            case["afterRestartSameBytes"] = code == 200 and hashlib.sha256(raw).hexdigest() == case["resultSha256"]
        summary["restartStoppedCleanly"] = _stop(proc, port)
        proc = None
        summary["portFreeAfter"] = _port_free(port)
        work = run / "server-data" / "work"
        summary["workDirEmpty"] = work.is_dir() and not any(work.iterdir())
        blob = b"".join(p.read_bytes() for p in (run / "server-data").rglob("*") if p.is_file())
        blob += (run / "server.log").read_bytes() if (run / "server.log").exists() else b""
        summary["secretMarkersInDataOrLog"] = [m for m in ("signature=", "downloadUrl") if m.encode() in blob]
    finally:
        if proc:
            _stop(proc, port)
        log.close()
        httpd.shutdown()
        httpd.server_close()
        shutil.rmtree(files, ignore_errors=True)
    (run / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
