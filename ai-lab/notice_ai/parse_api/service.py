"""Parse service: request intake, one background worker, result sealing, cleanup. No HTTP here.

Cancel is cooperative: the worker checks the flag at every stage boundary and between PDF pages, stops there,
deletes the temporary source and publishes nothing. A single page extraction or one HWPX parse call is not
interrupted midway. A cancel that arrives after the result was published changes nothing.
"""
import json
import queue
import threading
import time
import uuid
from datetime import datetime, timezone

from ..envelope import content_sha256
from ..util import sha256_json
from . import PARSE_API_VERSION, PARSE_SCHEMA_VERSION, RESULT_ENVELOPE_VERSION, SUPPORTED_PARSE_SCHEMA_MAJORS, policy
from .download import FILE_TOO_LARGE, OK, SIGNED_URL_EXPIRED, fetch
from .parser import Cancelled, parse_file
from .store import ParseJobStore, now_iso
from ..api.errors import ApiError

RETRYABLE = {SIGNED_URL_EXPIRED: True, "DOWNLOAD_FAILED": True, FILE_TOO_LARGE: False, "HASH_MISMATCH": False}


def job_error(code, message, stage, retryable, details=None):
    return {"code": code, "message": message, "stage": stage, "retryable": retryable, "details": details or {}}


def request_hash(request):
    """sha256 over the validated request without downloadUrl/expiresAt (a reissued URL is the same request)."""
    body = json.loads(json.dumps(request))
    body["file"].pop("downloadUrl", None)
    body["file"].pop("expiresAt", None)
    return sha256_json(body)


def parse_identity(doc):
    """Same value <=> same file, parser, libraries, segmentation and outputs. A changed parser gives a new value
    (and always a new parseResultId; old results are never updated)."""
    ext = doc["extensions"]["parseApi"]
    identity = {"parseSchemaVersion": doc["parseSchemaVersion"], "fileSha256": doc["fileSha256"],
                        "documentId": doc["documentId"], "contentVersion": doc["contentVersion"],
                        "documentDomain": doc["documentDomain"], "versions": doc["versions"],
                        "parserLibraries": ext["parserLibraries"], "normalizationVersion": ext["normalizationVersion"],
                        "requestedOutputs": sorted(ext["requestedOutputs"])}
    if ext.get("conversion"):
        identity["conversion"] = ext["conversion"]
    return sha256_json(identity)


class ParseService:
    def __init__(self, data_dir, start_worker=True, hook=None, clock=time.monotonic, parse_fn=None,
                 pipeline_version=PARSE_API_VERSION):
        """hook(ai_job_id, stage, progress) runs at every checkpoint before the cancel check (tests use it to
        hold a job mid-way). clock feeds the per-document time budget. parse_fn replaces ``parse_file`` with the
        same keyword contract (task 105 passes its parser-subprocess adapter); pipeline_version is reported."""
        self.store = ParseJobStore(data_dir)
        self.hook, self.clock = hook, clock
        self.parse_fn = parse_fn or parse_file
        self.pipeline_version = pipeline_version
        restart_error = job_error(policy.RESTART_CLOSE_ERROR[0], policy.RESTART_CLOSE_ERROR[1], None, True,
                                  {"cause": "SERVICE_RESTARTED"})
        self.closed_on_start, self.leftovers_removed = self.store.close_open_jobs(restart_error)
        self.expired_on_start = self.store.expire_results()
        self._last_sweep = time.monotonic()
        self.q = queue.Queue()
        self.threads = []
        self.closed = False
        if start_worker:
            self.start()

    # ---- intake --------------------------------------------------------------------------------------------
    def accept(self, request):
        """request: validated DocumentProcessRequest as a JSON dict. Returns (row, disposition)."""
        if self.closed:
            raise ApiError(503, "AI_SERVICE_UNAVAILABLE", "파싱 처리기가 종료 중입니다.", retryable=True)
        self.maybe_cleanup()
        h = request_hash(request)
        existing = self.store.find_key(request["serviceJobId"], request["attemptNo"])
        if existing is None:  # an existing key is answered or refused before the checks below
            if request["parseSchemaMajor"] not in SUPPORTED_PARSE_SCHEMA_MAJORS:
                raise ApiError(422, "PARSE_SCHEMA_UNSUPPORTED", "요청한 파싱 결과 주 버전을 만들 수 없습니다.",
                               details={"requestedMajor": request["parseSchemaMajor"],
                                        "supportedMajors": list(SUPPORTED_PARSE_SCHEMA_MAJORS),
                                        "parseSchemaVersion": PARSE_SCHEMA_VERSION})
            if request["file"]["sizeBytes"] > policy.MAX_FILE_BYTES:
                raise ApiError(413, "FILE_TOO_LARGE", "신고 파일 크기가 로컬 상한을 넘습니다.",
                               details={"sizeBytes": request["file"]["sizeBytes"], "maxBytes": policy.MAX_FILE_BYTES})
        row, disposition = self.store.create_or_get(request, h)
        if disposition == "CREATED":
            self.q.put((row["ai_job_id"], request))
        return row, disposition

    def maybe_cleanup(self):
        if time.monotonic() - self._last_sweep >= policy.CLEANUP_INTERVAL_SECONDS:
            self._last_sweep = time.monotonic()
            self.store.expire_results()

    # ---- worker --------------------------------------------------------------------------------------------
    def start(self):
        for _ in range(policy.MAX_CONCURRENT_JOBS):
            t = threading.Thread(target=self._loop, daemon=True, name="parse-api-worker")
            t.start()
            self.threads.append(t)

    def _loop(self):
        while True:
            ai_job_id, request = self.q.get()
            if ai_job_id is None:
                self.q.task_done()
                return
            try:
                self.run_one(ai_job_id, request)
            finally:
                self.q.task_done()

    def run_one(self, ai_job_id, request):
        if self.store.get(ai_job_id)["job_status"] != "QUEUED":
            return  # cancelled while queued, or closed by a restart
        work = self.store.work_dir(ai_job_id)
        work.mkdir(parents=True, exist_ok=True)
        stage = {"now": None}

        def checkpoint(name, progress=None):
            if self.hook:
                self.hook(ai_job_id, name, progress)
            row = self.store.set_stage(ai_job_id, name, progress)
            stage["now"] = name
            if row["cancel_requested"]:
                raise Cancelled(name)

        f = request["file"]
        try:
            checkpoint("DOWNLOADING")
            src = work / "source.bin"  # never the client file name
            expires = datetime.fromisoformat(f["expiresAt"].replace("Z", "+00:00"))
            status, sha, size, message = fetch(f["downloadUrl"], expires, f["sha256"], src, policy.MAX_FILE_BYTES,
                                               policy.DOWNLOAD_TIMEOUT_SECONDS)
            if status != OK:
                details = {"maxBytes": policy.MAX_FILE_BYTES} if status == FILE_TOO_LARGE else {}
                if status == "HASH_MISMATCH":
                    details = {"expectedSha256": f["sha256"], "receivedSha256": sha}
                self.store.finish_without_result(ai_job_id, "FAILED", "DOWNLOADING",
                                                 job_error(status, message, "DOWNLOADING", RETRYABLE[status], details))
                return
            prs = "prs-" + uuid.uuid4().hex
            doc = self.parse_fn(src, parse_result_id=prs, document_id=request["documentId"],
                             content_version=request["contentVersion"], document_domain=request["documentDomain"],
                             file_sha256=sha, declared_format=f["fileFormat"],
                             requested_outputs=request["requestedOutputs"], checkpoint=checkpoint, clock=self.clock)
            if size != f["sizeBytes"]:
                doc["warnings"].append({"code": "DECLARED_SIZE_MISMATCH", "units": ["file"],
                                        "message": f"신고 크기 {f['sizeBytes']}와 받은 크기 {size}가 다릅니다(해시는 일치)."})
            if doc["extensions"]["parseApi"].get("conversion"):
                doc["extensions"]["parseApi"]["sourceFile"] = {
                    "fileName": f["fileName"], "sha256": sha, "format": "HWP",
                    "documentId": request["documentId"]}
            checkpoint("WRITING_RESULT")
            ext = doc["extensions"]["parseApi"]
            env = {"resultEnvelopeVersion": RESULT_ENVELOPE_VERSION,
                   **{k: request[k] for k in ("serviceJobId", "attemptNo")}, "aiJobId": ai_job_id,
                   **{k: request[k] for k in ("documentDomain", "documentId", "contentVersion", "noticeVersionId",
                                              "accessScope")},
                   "file": {"sha256": sha, "sizeBytes": size, "declaredFormat": f["fileFormat"],
                            "detectedFormat": ext["format"]["detected"]},
                   "parseIdentitySha256": parse_identity(doc), "parsedDocument": doc, "createdAt": now_iso(),
                   "humanReview": "PENDING"}
            env["resultContentSha256"] = content_sha256(env)
            body = json.dumps(env, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            self.store.publish(ai_job_id, body, prs, env["resultContentSha256"], doc["documentStatus"],
                               policy.RESULT_TTL_SECONDS)
        except Cancelled as c:
            self.store.finish_without_result(ai_job_id, "CANCELLED", c.stage, None)
        except Exception as ex:  # unexpected: recorded by type only (no paths, URLs or text)
            self.store.finish_without_result(
                ai_job_id, "FAILED", stage["now"],
                job_error("AI_PARSE_FAILED", "처리 중 예상하지 못한 오류가 났습니다.", stage["now"], True,
                          {"exception": type(ex).__name__}))
        finally:
            self.store.remove_work(ai_job_id)

    def drain(self, timeout=60):
        """Tests: wait until the queue is empty."""
        end = time.monotonic() + timeout
        while self.q.unfinished_tasks and time.monotonic() < end:
            time.sleep(0.02)
        return not self.q.unfinished_tasks

    def close(self):
        self.closed = True
        for _ in self.threads:
            self.q.put((None, None))
        for thread in self.threads:
            thread.join(timeout=10)

    # ---- views ---------------------------------------------------------------------------------------------
    def status_body(self, row):
        done = row["job_status"] == "SUCCEEDED"
        expired = bool(row["result_deleted_at"])
        return {"serviceJobId": row["service_job_id"], "aiJobId": row["ai_job_id"], "attemptNo": row["attempt_no"],
                "documentDomain": row["document_domain"], "documentId": row["document_id"],
                "contentVersion": row["content_version"], "noticeVersionId": row["notice_version_id"],
                "status": row["job_status"], "stage": row["stage"],
                "progress": json.loads(row["progress_json"]) if row["progress_json"] else None,
                "resultAvailable": done and not expired, "parseResultId": row["parse_result_id"] if done else None,
                "resultContentSha256": row["result_sha256"] if done else None,
                "documentStatus": row["document_status"] if done else None,
                "resultExpiresAt": row["result_expires_at"] if done else None, "resultExpired": expired,
                "latestAttemptNo": self.store.latest_attempt(row["document_id"], row["content_version"]),
                "cancelRequested": bool(row["cancel_requested"]),
                "error": json.loads(row["error_json"]) if row["error_json"] and row["job_status"] == "FAILED" else None,
                "pipelineVersion": self.pipeline_version, "updatedAt": row["updated_at"]}
