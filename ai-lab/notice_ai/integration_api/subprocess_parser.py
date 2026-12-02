"""API-process side of the parser child (protocol in ``parser_worker.py``).

``SubprocessParser`` is a drop-in for ``parse_api.parser.parse_file`` given to ``ParseService(parse_fn=...)``:
same keyword arguments, same contract (document problems are a documentStatus, ``Cancelled`` propagates).
Differences: the work runs in another interpreter; cancel and the hard timeout kill the child process, so a long
single page or conversion is interrupted (task 100 could only stop between pages).

Outcomes:
  child result written and valid          -> the ParsedDocument
  hard timeout                            -> PARSE_FAILED document, reason PARSER_TIMEOUT (nothing partial kept)
  cancel requested                        -> child killed, Cancelled raised (ParseService records CANCELLED)
  child crashed / invalid result          -> ParserProcessFailed (ParseService records job FAILED AI_PARSE_FAILED)
"""
import json
import os
import queue
import shutil
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path

from ..parse_api.formats import detect, normalize_declared
from . import policy
from .models import validate_document
from .parsing.document import FAILED, not_parsed

WORKER_MODULE = "notice_ai.integration_api.parser_worker"


class ParserProcessFailed(Exception):
    pass


def _reader(stream, q):
    for line in iter(stream.readline, b""):
        try:
            q.put(json.loads(line.decode("utf-8")))
        except ValueError:
            pass  # not protocol output; ignored (library chatter goes to stderr)
    q.put({"event": "_eof"})


class SubprocessParser:
    def __init__(self, python=None, timeout=policy.PARSER_HARD_TIMEOUT_SECONDS, temp_dir=None,
                 poll=policy.PARSER_POLL_SECONDS, probe_timeout=policy.PARSER_PROBE_TIMEOUT_SECONDS):
        self.python = python or policy.default_parser_python()
        self.timeout, self.poll, self.probe_timeout = timeout, poll, probe_timeout
        self.temp_dir = temp_dir or os.environ.get(policy.PARSER_TEMP_DIR_ENV) or None
        self._procs, self._lock = set(), threading.Lock()
        self._probe = None
        self.closed = False

    # ---- process handling ----------------------------------------------------------------------------------
    def _env(self):
        env = {k: v for k, v in os.environ.items() if k != policy.AUTH_TOKEN_ENV}  # the child needs no secret
        env.update({"HF_HUB_OFFLINE": "1", "TRANSFORMERS_OFFLINE": "1", "PYTHONIOENCODING": "utf-8",
                    "PYTHONDONTWRITEBYTECODE": "1", "PYTHONPATH": str(policy.AI_LAB)})
        return env

    def _spawn(self, args, stderr):
        if self.closed:
            raise ParserProcessFailed("PARSER_CLOSED")
        if not Path(self.python).is_file():
            raise ParserProcessFailed("PARSER_PYTHON_NOT_FOUND")
        flags = subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0
        proc = subprocess.Popen([self.python, "-B", "-m", WORKER_MODULE, *args, "--parent-pid", str(os.getpid())],
                                cwd=str(policy.AI_LAB), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                stderr=stderr, env=self._env(), creationflags=flags)
        with self._lock:
            self._procs.add(proc)
        return proc

    def _kill(self, proc):
        try:
            if proc.poll() is None:
                if sys.platform == "win32":
                    subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                   creationflags=subprocess.CREATE_NO_WINDOW, timeout=10, check=False)
                if proc.poll() is None:
                    proc.kill()
            proc.wait(timeout=10)
        except Exception:
            pass
        try:
            proc.stdout.close()
        except Exception:
            pass
        with self._lock:
            self._procs.discard(proc)

    def active(self):
        with self._lock:
            return len(self._procs)

    def close(self):
        """Shutdown: refuse new work and kill running children."""
        self.closed = True
        with self._lock:
            procs = list(self._procs)
        for p in procs:
            self._kill(p)

    # ---- probe ---------------------------------------------------------------------------------------------
    def probe(self, refresh=False, deadline=None):
        if self._probe is not None and not refresh:
            return self._probe
        started = time.monotonic()
        try:
            proc = self._spawn(["probe"], subprocess.DEVNULL)
        except ParserProcessFailed as ex:
            self._probe = {"state": "FAILED", "reason": str(ex), "python": self.python, "formats": {}}
            return self._probe
        q = queue.Queue()
        threading.Thread(target=_reader, args=(proc.stdout, q), daemon=True).start()
        deadline = min(deadline, time.monotonic()+self.probe_timeout) if deadline is not None else time.monotonic()+self.probe_timeout
        found, reason = None, "NO_PROBE_OUTPUT"
        try:
            while found is None:
                try:
                    ev = q.get(timeout=max(0.0, deadline - time.monotonic()))
                except queue.Empty:
                    reason = "PROBE_TIMEOUT"
                    break
                if ev.get("event") == "probe":
                    found = ev
                elif ev.get("event") == "_eof":
                    break
        finally:
            self._kill(proc)
        if found is None:
            self._probe = {"state": "FAILED", "reason": reason, "python": self.python, "formats": {}}
        else:
            self._probe = {"state": "READY", "reason": None, "python": self.python, "protocol": found["protocol"],
                           "childPython": found["python"], "formats": found["formats"],
                           "libraries": found["libraries"]}
        self._probe["probeMs"] = round((time.monotonic() - started) * 1000)
        return self._probe

    def enabled_formats(self, deadline=None):
        formats = self.probe(deadline=deadline).get("formats", {})
        return [f for f in policy.FORMATS_ENABLED if formats.get(f, {}).get("state") == "READY"]

    # ---- parse ---------------------------------------------------------------------------------------------
    def __call__(self, path, *, parse_result_id, document_id, content_version, document_domain, file_sha256,
                 declared_format, requested_outputs, checkpoint=None, clock=time.monotonic, deadline=None):
        checkpoint = checkpoint or (lambda stage, progress: None)
        path = Path(path)
        work = path.parent
        args = {"parse_result_id": parse_result_id, "document_id": document_id, "content_version": content_version,
                "document_domain": document_domain, "file_sha256": file_sha256, "declared_format": declared_format,
                "requested_outputs": list(requested_outputs), "enabled_formats": self.enabled_formats(deadline=deadline)}
        if deadline is not None and time.monotonic() >= deadline:
            return self._timeout_doc(path, args)
        src = path
        copied = None
        if self.temp_dir:
            Path(self.temp_dir).mkdir(parents=True, exist_ok=True)
            copied = Path(self.temp_dir) / f"p105-{uuid.uuid4().hex}.bin"
            shutil.copyfile(path, copied)
            src = copied
        job, out = work / "parser-job.json", work / "parser-result.json"
        job.write_text(json.dumps({"path": str(src), "arguments": args}), encoding="utf-8")
        stderr = open(work / "parser-stderr.log", "wb")  # removed with the work folder; never returned
        proc = None
        try:
            proc = self._spawn(["parse", "--job", str(job), "--out", str(out)], stderr)
            q = queue.Queue()
            threading.Thread(target=_reader, args=(proc.stdout, q), daemon=True).start()
            deadline = min(deadline, time.monotonic() + self.timeout) if deadline is not None else time.monotonic() + self.timeout
            stage, progress, error, eof, last_sent = "PARSING", None, None, False, 0.0
            while True:
                fresh = False
                try:
                    ev = q.get(timeout=self.poll)
                    if ev.get("event") == "progress":
                        stage, progress, fresh = ev.get("stage") or stage, ev.get("progress"), True
                    elif ev.get("event") == "error":
                        error = ev.get("exception")
                    elif ev.get("event") == "_eof":
                        eof = True
                except queue.Empty:
                    pass
                now = time.monotonic()
                if fresh or now - last_sent >= self.poll:
                    checkpoint(stage, progress)  # raises Cancelled -> finally kills the child
                    last_sent = now
                if eof and proc.poll() is not None:
                    break
                if now > deadline:
                    self._kill(proc)
                    return self._timeout_doc(path, args)
            code = proc.returncode
            if code != 0 or not out.exists():
                raise ParserProcessFailed(f"EXIT_{code}" + (f"_{error}" if error else ""))
            doc = json.loads(out.read_text(encoding="utf-8"))
            try:
                validate_document(doc)
            except Exception:
                raise ParserProcessFailed("INVALID_PARSER_RESULT")
            return doc
        finally:
            if proc is not None:
                self._kill(proc)
            stderr.close()
            if copied is not None:
                copied.unlink(missing_ok=True)

    def _timeout_doc(self, path, args):
        declared = args["declared_format"]
        meta = {"parse_result_id": args["parse_result_id"], "document_id": args["document_id"],
                "content_version": args["content_version"], "document_domain": args["document_domain"],
                "file_sha256": args["file_sha256"], "declared": declared,
                "declared_normalized": normalize_declared(declared), "detected": detect(path), "parser_version": None,
                "parser_libraries": (self._probe or {}).get("libraries") or {},
                "requested_outputs": args["requested_outputs"]}
        return not_parsed(meta, FAILED, "PARSER_TIMEOUT",
                          f"파서 프로세스가 {self.timeout:.0f}초 안에 끝나지 않아 중단했습니다. 부분 결과는 채택하지 않습니다.")
