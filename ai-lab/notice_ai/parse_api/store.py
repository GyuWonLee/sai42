"""Parse job store (SQLite + result files) in the server data folder.

The notice-structuring ``api.jobs.JobStore`` is keyed by notice version and carries budget/usage columns, so
this API keeps the same rules in its own small store instead of bending that one:
- one job per (serviceJobId, attemptNo); same key + same requestHash -> EXISTING_JOB, different hash or a
  second attemptNo under one serviceJobId -> 409 IDEMPOTENCY_KEY_REUSED;
- a new key whose attemptNo is not above every attempt received for (documentId, contentVersion) ->
  409 STALE_PROCESSING_ATTEMPT;
- a result file is written once and never replaced; after the local TTL it is deleted, the row keeps ids/hash;
- signed URLs are not stored (request kept without downloadUrl/expiresAt).

Layout: ``jobs.sqlite``, ``results/<parseResultId>.json`` (kept), ``work/<aiJobId>/`` (temporary source).
"""
import json
import shutil
import sqlite3
import time
import uuid
from contextlib import closing
from datetime import datetime, timedelta, timezone
from pathlib import Path

from ..api.errors import ApiError

SCHEMA = """
CREATE TABLE IF NOT EXISTS parse_jobs (
  ai_job_id TEXT PRIMARY KEY, service_job_id TEXT NOT NULL, attempt_no INTEGER NOT NULL,
  document_domain TEXT NOT NULL, document_id TEXT NOT NULL, content_version INTEGER NOT NULL,
  notice_version_id TEXT, file_sha256 TEXT NOT NULL, request_hash TEXT NOT NULL, request_json TEXT NOT NULL,
  job_status TEXT NOT NULL, stage TEXT, progress_json TEXT, cancel_requested INTEGER NOT NULL DEFAULT 0,
  cancel_reason TEXT, parse_result_id TEXT UNIQUE, result_sha256 TEXT, document_status TEXT, error_json TEXT,
  result_expires_at TEXT, result_deleted_at TEXT, created_at TEXT NOT NULL, updated_at TEXT NOT NULL,
  UNIQUE (service_job_id, attempt_no));
CREATE TABLE IF NOT EXISTS document_attempts (
  document_id TEXT NOT NULL, content_version INTEGER NOT NULL, max_attempt_no INTEGER NOT NULL,
  PRIMARY KEY (document_id, content_version));
"""
OPEN = ("QUEUED", "PROCESSING")


def now_iso(dt=None):
    return (dt or datetime.now(timezone.utc)).strftime("%Y-%m-%dT%H:%M:%SZ")


def sanitized(request):
    body = json.loads(json.dumps(request))
    body["file"].pop("downloadUrl", None)
    body["file"].pop("expiresAt", None)
    return body


class ParseJobStore:
    def __init__(self, data_dir):
        self.root = Path(data_dir)
        self.results = self.root / "results"
        self.work = self.root / "work"
        self.results.mkdir(parents=True, exist_ok=True)
        self.work.mkdir(parents=True, exist_ok=True)
        self.path = self.root / "jobs.sqlite"
        with closing(self._conn()) as c:
            c.executescript(SCHEMA)

    def _conn(self):
        c = sqlite3.connect(self.path, timeout=30, isolation_level=None, check_same_thread=False)
        c.row_factory = sqlite3.Row
        return c

    def _tx(self, fn):
        with closing(self._conn()) as c:
            for _ in range(100):
                try:
                    c.execute("BEGIN IMMEDIATE")
                    break
                except sqlite3.OperationalError:
                    time.sleep(0.05)
            else:
                raise ApiError(503, "AI_SERVICE_UNAVAILABLE", "작업 저장소가 바쁩니다.", retryable=True)
            try:
                out = fn(c)
                c.execute("COMMIT")
                return out
            except BaseException:
                c.execute("ROLLBACK")
                raise

    @staticmethod
    def _row(c, ai_job_id):
        return c.execute("SELECT * FROM parse_jobs WHERE ai_job_id=?", (ai_job_id,)).fetchone()

    # ---- reads -------------------------------------------------------------------------------------------
    def get(self, ai_job_id):
        with closing(self._conn()) as c:
            return self._row(c, ai_job_id)

    def find_key(self, service_job_id, attempt_no):
        with closing(self._conn()) as c:
            return c.execute("SELECT * FROM parse_jobs WHERE service_job_id=? AND attempt_no=?",
                             (service_job_id, attempt_no)).fetchone()

    def latest_attempt(self, document_id, content_version):
        with closing(self._conn()) as c:
            r = c.execute("SELECT max_attempt_no FROM document_attempts WHERE document_id=? AND content_version=?",
                          (document_id, content_version)).fetchone()
            return r[0] if r else 0

    def result_path(self, row):
        return self.results / f"{row['parse_result_id']}.json"

    def work_dir(self, ai_job_id):
        return self.work / ai_job_id

    # ---- create-or-get -------------------------------------------------------------------------------------
    def create_or_get(self, request, request_hash):
        """(row, 'CREATED'|'EXISTING_JOB'), decided in one write transaction (concurrent duplicates -> one job)."""
        def tx(c):
            row = c.execute("SELECT * FROM parse_jobs WHERE service_job_id=? AND attempt_no=?",
                            (request["serviceJobId"], request["attemptNo"])).fetchone()
            if row:
                if row["request_hash"] != request_hash:
                    raise _reused(request)
                return row, "EXISTING_JOB"
            if c.execute("SELECT 1 FROM parse_jobs WHERE service_job_id=?", (request["serviceJobId"],)).fetchone():
                raise _reused(request)  # one serviceJobId is one attempt
            top = c.execute("SELECT max_attempt_no FROM document_attempts WHERE document_id=? AND content_version=?",
                            (request["documentId"], request["contentVersion"])).fetchone()
            if top and request["attemptNo"] <= top[0]:
                raise ApiError(409, "STALE_PROCESSING_ATTEMPT", "같은 문서·내용 버전에 더 최근 시도가 있어 받지 않습니다.",
                               details={"attemptNo": request["attemptNo"], "latestAttemptNo": top[0]})
            ai_job_id = "apj-" + uuid.uuid4().hex[:16]
            now = now_iso()
            c.execute("INSERT INTO parse_jobs (ai_job_id, service_job_id, attempt_no, document_domain, document_id,"
                      " content_version, notice_version_id, file_sha256, request_hash, request_json, job_status,"
                      " created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                      (ai_job_id, request["serviceJobId"], request["attemptNo"], request["documentDomain"],
                       request["documentId"], request["contentVersion"], request["noticeVersionId"],
                       request["file"]["sha256"], request_hash, json.dumps(sanitized(request), ensure_ascii=False),
                       "QUEUED", now, now))
            c.execute("INSERT INTO document_attempts VALUES (?,?,?) ON CONFLICT(document_id, content_version)"
                      " DO UPDATE SET max_attempt_no=excluded.max_attempt_no",
                      (request["documentId"], request["contentVersion"], request["attemptNo"]))
            return self._row(c, ai_job_id), "CREATED"
        return self._tx(tx)

    # ---- transitions ---------------------------------------------------------------------------------------
    def set_stage(self, ai_job_id, stage, progress=None):
        """Moves an open job to PROCESSING/stage. Returns the row (callers read cancel_requested from it)."""
        def tx(c):
            c.execute("UPDATE parse_jobs SET job_status='PROCESSING', stage=?, progress_json=?, updated_at=?"
                      " WHERE ai_job_id=? AND job_status IN ('QUEUED','PROCESSING')",
                      (stage, json.dumps(progress) if progress else None, now_iso(), ai_job_id))
            return self._row(c, ai_job_id)
        return self._tx(tx)

    def request_cancel(self, ai_job_id, reason):
        """QUEUED -> CANCELLED at once. PROCESSING -> flag (worker stops at the next page/stage boundary).
        Finished jobs: nothing changes."""
        def tx(c):
            row = self._row(c, ai_job_id)
            now = now_iso()
            if row["job_status"] == "QUEUED":
                c.execute("UPDATE parse_jobs SET job_status='CANCELLED', cancel_requested=1, cancel_reason=?,"
                          " updated_at=? WHERE ai_job_id=?", (reason, now, ai_job_id))
            elif row["job_status"] == "PROCESSING" and not row["cancel_requested"]:
                c.execute("UPDATE parse_jobs SET cancel_requested=1, cancel_reason=?, updated_at=? WHERE ai_job_id=?",
                          (reason, now, ai_job_id))
            return self._row(c, ai_job_id)
        return self._tx(tx)

    def publish(self, ai_job_id, envelope_bytes, parse_result_id, result_sha256, document_status, ttl_seconds):
        """Writes the result once and marks SUCCEEDED, unless a cancel arrived first (then CANCELLED, no file).
        Returns the final job status."""
        final = self.results / f"{parse_result_id}.json"
        tmp = self.results / f"{parse_result_id}.json.tmp"
        if final.exists():
            raise RuntimeError("result already written")
        tmp.write_bytes(envelope_bytes)

        def tx(c):
            row = self._row(c, ai_job_id)
            now = datetime.now(timezone.utc)
            if row["job_status"] not in OPEN:
                return row["job_status"]
            if row["cancel_requested"]:
                c.execute("UPDATE parse_jobs SET job_status='CANCELLED', stage='WRITING_RESULT', updated_at=?"
                          " WHERE ai_job_id=?", (now_iso(now), ai_job_id))
                return "CANCELLED"
            tmp.replace(final)
            c.execute("UPDATE parse_jobs SET job_status='SUCCEEDED', stage='WRITING_RESULT', progress_json=NULL,"
                      " parse_result_id=?, result_sha256=?, document_status=?, result_expires_at=?, updated_at=?"
                      " WHERE ai_job_id=?",
                      (parse_result_id, result_sha256, document_status,
                       now_iso(now + timedelta(seconds=ttl_seconds)), now_iso(now), ai_job_id))
            return "SUCCEEDED"
        try:
            return self._tx(tx)
        finally:
            tmp.unlink(missing_ok=True)

    def finish_without_result(self, ai_job_id, status, stage, error):
        assert status in ("FAILED", "CANCELLED")

        def tx(c):
            c.execute("UPDATE parse_jobs SET job_status=?, stage=?, error_json=?, updated_at=?"
                      " WHERE ai_job_id=? AND job_status IN ('QUEUED','PROCESSING')",
                      (status, stage, json.dumps(error, ensure_ascii=False) if error else None, now_iso(), ai_job_id))
            return self._row(c, ai_job_id)
        return self._tx(tx)

    # ---- cleanup -------------------------------------------------------------------------------------------
    def remove_work(self, ai_job_id):
        shutil.rmtree(self.work_dir(ai_job_id), ignore_errors=True)

    def close_open_jobs(self, error):
        """On start: jobs of a previous process are closed (FAILED, retryable), not re-run; their temporary
        sources and half-written results are deleted."""
        def tx(c):
            rows = [r[0] for r in c.execute("SELECT ai_job_id FROM parse_jobs WHERE job_status IN"
                                            " ('QUEUED','PROCESSING')").fetchall()]
            c.execute("UPDATE parse_jobs SET job_status='FAILED', error_json=?, progress_json=NULL, updated_at=?"
                      " WHERE job_status IN ('QUEUED','PROCESSING')", (json.dumps(error, ensure_ascii=False), now_iso()))
            return rows
        closed = self._tx(tx)
        leftovers = []
        for p in self.work.iterdir():
            leftovers.append(p.name)
            if p.is_dir():
                shutil.rmtree(p, ignore_errors=True)
            else:
                p.unlink(missing_ok=True)
        for p in self.results.glob("*.tmp"):
            p.unlink(missing_ok=True)
        return closed, leftovers

    def expire_results(self, now=None):
        """Deletes result files past result_expires_at. Returns the parseResultIds removed."""
        stamp = now_iso(now)

        def tx(c):
            rows = c.execute("SELECT ai_job_id, parse_result_id FROM parse_jobs WHERE job_status='SUCCEEDED'"
                             " AND result_deleted_at IS NULL AND result_expires_at <= ?", (stamp,)).fetchall()
            for r in rows:
                (self.results / f"{r['parse_result_id']}.json").unlink(missing_ok=True)
                # Derived HWPX for BE preview (hwp_oss) shares the result's retention.
                (self.results / f"{r['parse_result_id']}.hwpx").unlink(missing_ok=True)
                c.execute("UPDATE parse_jobs SET result_deleted_at=? WHERE ai_job_id=?", (stamp, r["ai_job_id"]))
            return [r["parse_result_id"] for r in rows]
        return self._tx(tx)


def _reused(request):
    return ApiError(409, "IDEMPOTENCY_KEY_REUSED", "같은 실행 번호에 다른 요청 본문입니다.",
                    details={"serviceJobId": request["serviceJobId"], "attemptNo": request["attemptNo"]})
