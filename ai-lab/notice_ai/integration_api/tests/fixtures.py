"""Test helpers shared by the unit tests and the e2e harness: sample files, a local file server, request bodies.

Public samples are read in place (never copied into the repo); synthetic ones are generated into a temporary
folder by ``samples.py`` running in the parser interpreter. Nothing here calls a paid or external service.
"""
import functools
import hashlib
import http.server
import json
import shutil
import subprocess
import threading
import time
import uuid
from pathlib import Path

from .. import policy

AI_LAB = policy.AI_LAB
RAW = AI_LAB / "data" / "opportunity_v2" / "raw"
P102 = AI_LAB.parent / "output" / "ai-parser-comparison-20261102" / "samples" / "files"
PUBLIC = {  # name -> (path, declared format, origin)
    "J2.pdf": (RAW / "J2.pdf", "PDF", "REAL_PUBLIC"),
    "H1.pdf": (RAW / "H1.pdf", "PDF", "REAL_PUBLIC"),
    "E1.hwpx": (RAW / "E1.hwpx", "HWPX", "REAL_PUBLIC"),
    "L4.hwpx": (RAW / "L4.hwpx", "HWPX", "REAL_PUBLIC"),
    "J1.hwp": (RAW / "J1.hwp", "HWP", "REAL_PUBLIC"),
    "S06_merged_table.docx": (P102 / "S06_merged_table.docx", "DOCX", "SYNTHETIC_TASK102"),
    "S07_scan_from_S01.pdf": (P102 / "S07_scan_from_S01.pdf", "PDF", "CONVERTED_TASK102"),
    "S08_mixed.pdf": (P102 / "S08_mixed.pdf", "PDF", "SYNTHETIC_TASK102"),
    "S09_certificate.png": (P102 / "S09_certificate.png", "PNG", "SYNTHETIC_TASK102"),
}
SYNTHETIC = {"company_contract.pdf": "PDF", "list_numbering.docx": "DOCX", "empty.docx": "DOCX", "tail.hwpx": "HWPX"}


def make_synthetic(folder, parser_python=None):
    out = subprocess.run([parser_python or policy.default_parser_python(), "-B", "-m",
                          "notice_ai.integration_api.samples", str(folder)], cwd=str(AI_LAB), capture_output=True,
                         timeout=300, env=dict(__import__("os").environ, PYTHONPATH=str(AI_LAB)))
    if out.returncode:
        raise RuntimeError("sample generation failed")
    return json.loads(out.stdout.decode("utf-8").strip().splitlines()[-1])


def stage_files(folder, synthetic_dir=None):
    """Copy public + synthetic samples into a served folder. Returns {name: (path, format, origin, sha256)}."""
    folder = Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    out = {}
    for name, (src, fmt, origin) in PUBLIC.items():
        if src.exists():
            shutil.copyfile(src, folder / name)
            out[name] = (folder / name, fmt, origin)
    if synthetic_dir:
        for name, fmt in SYNTHETIC.items():
            shutil.copyfile(Path(synthetic_dir) / name, folder / name)
            out[name] = (folder / name, fmt, "SYNTHETIC_TASK105")
    return {k: v + (hashlib.sha256(v[0].read_bytes()).hexdigest(),) for k, v in out.items()}


class _Quiet(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


class FileServer:
    """127.0.0.1 static server on a free port (stands in for a short-lived signed URL)."""

    def __init__(self, folder):
        handler = functools.partial(_Quiet, directory=str(folder))
        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def url(self, name):
        return f"http://127.0.0.1:{self.port}/{name}"

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


def parse_request(server, name, fmt, sha, size, *, domain="NOTICE", notice_version_id=None, company_id=None,
                  document_id=None, service_job_id=None, attempt=1, expires="2099-01-01T00:00:00Z"):
    nv = notice_version_id if domain == "NOTICE" else None
    scope = {"noticeVersionId": nv} if domain == "NOTICE" else {"companyId": company_id}
    return {"serviceJobId": service_job_id or str(uuid.uuid4()), "attemptNo": attempt, "documentDomain": domain,
            "documentId": document_id or str(uuid.uuid4()), "contentVersion": 1, "noticeVersionId": nv,
            "accessScope": scope,
            "file": {"downloadUrl": server.url(name), "expiresAt": expires, "fileFormat": fmt, "fileName": name,
                     "sizeBytes": size, "sha256": sha},
            "requestedOutputs": ["BLOCKS", "UNITS"], "parseSchemaMajor": 0, "resultDelivery": "POLLING"}


def wait(client, ai_job_id, timeout=240, headers=None):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        s = client.get(f"/internal/v1/document-processes/{ai_job_id}", headers=headers or {}).json()
        if s["status"] not in ("QUEUED", "PROCESSING"):
            return s
        time.sleep(0.1)
    raise TimeoutError(ai_job_id)
