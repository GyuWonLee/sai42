"""API-process side of the OCR child (protocol in ``worker.py``). Imports nothing outside the standard library.

OcrRunner decides whether OCR can run at all (mode, interpreter, model files and SHA256, child probe with the
pinned engine versions and the classifier left unloaded) and runs one child at a time:

  child finished                   -> RunResult DONE with every page file
  hard timeout                     -> child killed, RunResult TIMEOUT with the pages finished before (partial)
  cancel (checkpoint raises)       -> child killed, temp files removed, Cancelled propagates
  models unusable / child crashed  -> RunResult MODEL_PROBLEM / CRASHED, no pages
  another OCR still running        -> waits up to OCR_BUSY_WAIT_SECONDS, then RunResult BUSY
"""
import hashlib
import json
import os
import queue
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

from .. import policy
from ..subprocess_parser import _reader
from . import OCR_ADAPTER_VERSION, OCR_PROTOCOL

WORKER_MODULE = "notice_ai.integration_api.ocr.worker"
OFF, READY, UNAVAILABLE = "OFF", "READY", "UNAVAILABLE"
DONE, TIMEOUT, CRASHED, MODEL_PROBLEM, BUSY = "DONE", "TIMEOUT", "CRASHED", "MODEL_PROBLEM", "BUSY"
SCRUBBED_ENV = ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy")


def _sha256_json(obj):
    return hashlib.sha256(json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
                          .encode("utf-8")).hexdigest()


def _sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class RunResult:
    def __init__(self, status, pages=None, code=None, exception=None, engine_state=None, seconds=None):
        self.status, self.pages, self.code, self.exception = status, pages or {}, code, exception
        self.engine_state, self.seconds = engine_state or {}, seconds


class OcrRunner:
    def __init__(self, mode=None, python=None, model_dir=None, *, timeout=policy.OCR_HARD_TIMEOUT_SECONDS,
                 probe_timeout=policy.OCR_PROBE_TIMEOUT_SECONDS, poll=policy.PARSER_POLL_SECONDS,
                 busy_wait=policy.OCR_BUSY_WAIT_SECONDS, settings=None, engine_factory=None,
                 expected_versions=policy.OCR_ENGINE_PINS, model_files=policy.OCR_MODEL_FILES):
        """Arguments left None are read from the environment (operator settings). engine_factory, model_files and
        expected_versions are for tests (stand-in engine and model files); they are never set from a request or
        from the environment."""
        mode = mode if mode is not None else os.environ.get(policy.OCR_MODE_ENV, "OFF")
        self.mode = mode if mode in policy.OCR_MODES else "INVALID"
        self.mode_raw_valid = mode in policy.OCR_MODES
        self.python = python if python is not None else os.environ.get(policy.OCR_PYTHON_ENV)
        self.model_dir = model_dir if model_dir is not None else os.environ.get(policy.OCR_MODEL_DIR_ENV)
        self.timeout, self.probe_timeout, self.poll, self.busy_wait = timeout, probe_timeout, poll, busy_wait
        self.settings = dict({"useCls": policy.OCR_USE_CLS, "threads": policy.OCR_THREADS,
                              "dpi": policy.OCR_RENDER_DPI, "minRegionRatio": policy.OCR_MIN_REGION_RATIO,
                              "maxRenderPixels": policy.OCR_MAX_RENDER_PIXELS,
                              "maxImagePixels": policy.OCR_MAX_IMAGE_PIXELS,
                              "timeBudgetSeconds": policy.OCR_TIME_BUDGET_SECONDS}, **(settings or {}))
        self.engine_factory, self.expected_versions, self.model_files = engine_factory, expected_versions, model_files
        self._sem = threading.BoundedSemaphore(1)
        self._procs, self._lock = set(), threading.Lock()
        self._probe, self.closed = None, False

    @property
    def enabled(self):
        """Operator switched OCR on. Readiness is separate (probe)."""
        return self.mode == "LOCAL_OPT_IN"

    # ---- configuration and models --------------------------------------------------------------------------
    def models_spec(self):
        return {"dir": str(self.model_dir) if self.model_dir else None,
                "files": {role: [name, sha] for role, (name, sha) in self.model_files.items()}}

    def check_config(self):
        """None when the interpreter and both model files are usable, else a reason code."""
        if not self.python:
            return "OCR_PYTHON_NOT_SET"
        if not Path(self.python).is_file():
            return "OCR_PYTHON_NOT_FOUND"
        if not self.model_dir:
            return "OCR_MODEL_DIR_NOT_SET"
        for role, (name, want) in self.model_files.items():
            path = Path(self.model_dir) / name
            if not path.is_file():
                return f"OCR_MODEL_MISSING:{role}"
            if _sha256_file(path) != want:
                return f"OCR_MODEL_HASH_MISMATCH:{role}"
        return None

    def engine_version(self):
        """versions.ocrEngineVersion: engine and runtime versions, model hashes and the output-relevant settings."""
        p = self._probe or {}
        libs = p.get("libraries") or {}
        cfg = {k: self.settings[k] for k in ("useCls", "threads", "dpi", "minRegionRatio", "maxRenderPixels")}
        det, rec = (self.model_files[r][1][:12] for r in ("det", "rec"))
        return (f"rapidocr-{libs.get('rapidocr')}/onnxruntime-{libs.get('onnxruntime')}/det:{det}/rec:{rec}"
                f"/cls:{'on' if cfg['useCls'] else 'off'}/cfg:{_sha256_json(cfg)[:12]}/{OCR_ADAPTER_VERSION}")

    def describe(self):
        p = self._probe or {}
        return {"adapterVersion": OCR_ADAPTER_VERSION, "engineVersion": self.engine_version(),
                "libraries": p.get("libraries") or {}, "engineState": p.get("engine") or {},
                "engineConfig": p.get("config") or {}, "childPython": p.get("childPython"),
                "models": {role: {"file": name, "sha256": sha} for role, (name, sha) in self.model_files.items()},
                "settings": dict(self.settings)}

    # ---- process handling ----------------------------------------------------------------------------------
    def _env(self):
        env = {k: v for k, v in os.environ.items() if k != policy.AUTH_TOKEN_ENV and k not in SCRUBBED_ENV}
        env.update({"PYTHONIOENCODING": "utf-8", "PYTHONDONTWRITEBYTECODE": "1", "PYTHONPATH": str(policy.AI_LAB),
                    "OMP_NUM_THREADS": "1", "OPENBLAS_NUM_THREADS": "1", "MKL_NUM_THREADS": "1",
                    "CV_IO_MAX_IMAGE_PIXELS": str(self.settings["maxImagePixels"]), "NO_PROXY": "*"})
        return env

    def _spawn(self, args, stderr):
        if self.closed:
            raise RuntimeError("OCR_RUNNER_CLOSED")
        extra = ["--engine-factory", self.engine_factory] if self.engine_factory else []
        flags = subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0
        proc = subprocess.Popen([self.python, "-B", "-m", WORKER_MODULE, *args, *extra, "--parent-pid", str(os.getpid())],
                                cwd=str(policy.AI_LAB), stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                stderr=stderr, env=self._env(), creationflags=flags)
        with self._lock:
            self._procs.add(proc)
        return proc

    def _kill(self, proc):
        try:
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
        self.closed = True
        with self._lock:
            procs = list(self._procs)
        for p in procs:
            self._kill(p)

    def _job(self, work, kind=None, path=None, targets=None):
        job = {"protocol": OCR_PROTOCOL, "kind": kind, "path": str(path) if path else None, "targets": targets or [],
               "models": self.models_spec(), "settings": self.settings}
        p = Path(work) / "ocr-job.json"
        p.write_text(json.dumps(job), encoding="utf-8")
        return p

    # ---- probe ---------------------------------------------------------------------------------------------
    def probe(self, refresh=False):
        if self._probe is not None and not refresh:
            return self._probe
        started = time.monotonic()
        self._probe = self._probe_once()
        self._probe.update(mode=self.mode, probeMs=round((time.monotonic() - started) * 1000))
        return self._probe

    def _probe_once(self):
        if not self.enabled:
            return {"state": OFF, "reason": "OCR_NOT_ENABLED" if self.mode_raw_valid else "OCR_MODE_INVALID"}
        problem = self.check_config()
        if problem:
            return {"state": UNAVAILABLE, "reason": problem}
        work = Path(tempfile.mkdtemp(prefix="p117-ocr-probe-"))
        proc = None
        try:
            job = self._job(work)
            with open(work / "stderr.log", "wb") as err:
                proc = self._spawn(["probe", "--job", str(job)], err)
                q = queue.Queue()
                threading.Thread(target=_reader, args=(proc.stdout, q), daemon=True).start()
                deadline, found, reason = time.monotonic() + self.probe_timeout, None, "NO_PROBE_OUTPUT"
                while found is None:
                    try:
                        ev = q.get(timeout=max(0.0, deadline - time.monotonic()))
                    except queue.Empty:
                        reason = "OCR_PROBE_TIMEOUT"
                        break
                    if ev.get("event") == "probe":
                        found = ev
                    elif ev.get("event") == "error":
                        reason = ev.get("code") + (f":{ev['role']}" if ev.get("role") else "")
                        break
                    elif ev.get("event") == "_eof":
                        break
        except Exception as ex:
            return {"state": UNAVAILABLE, "reason": f"OCR_PROBE_FAILED:{type(ex).__name__}"}
        finally:
            if proc is not None:
                self._kill(proc)
            shutil.rmtree(work, ignore_errors=True)
        if found is None:
            return {"state": UNAVAILABLE, "reason": reason}
        libs, engine = found.get("libraries") or {}, found.get("engine") or {}
        wrong = {k: libs.get(k) for k, v in (self.expected_versions or {}).items() if libs.get(k) != v}
        out = {"protocol": found.get("protocol"), "childPython": found.get("python"), "libraries": libs,
               "engine": engine, "config": found.get("config") or {}}
        if found.get("protocol") != OCR_PROTOCOL:
            return dict(out, state=UNAVAILABLE, reason="OCR_PROTOCOL_MISMATCH")
        if wrong:
            return dict(out, state=UNAVAILABLE, reason="OCR_ENGINE_VERSION_MISMATCH", found=wrong)
        if engine.get("clsLoaded"):
            return dict(out, state=UNAVAILABLE, reason="OCR_CLASSIFIER_LOADED")
        return dict(out, state=READY, reason=None)

    def ready(self):
        p = self.probe()
        if p["state"] != READY:  # a failed probe is retried once per document, not cached forever
            p = self.probe(refresh=True)
        return p["state"] == READY

    # ---- run -----------------------------------------------------------------------------------------------
    def run(self, kind, path, targets, work_dir, checkpoint=None):
        """kind PDF | IMAGE. targets [{page, mode, textBoxes?}]. checkpoint(stage, progress) may raise (cancel)."""
        checkpoint = checkpoint or (lambda stage, progress: None)
        total = len(targets)
        progress = {"step": "OCR", "pagesDone": 0, "pagesTotal": total}
        waited_until = time.monotonic() + self.busy_wait
        while not self._sem.acquire(timeout=self.poll):
            checkpoint("PARSING", dict(progress, waiting="OCR_BUSY"))
            if time.monotonic() > waited_until:
                return RunResult(BUSY, code="OCR_BUSY")
        work = Path(work_dir) / f"ocr-{os.getpid()}-{threading.get_ident()}"
        out = work / "pages"
        out.mkdir(parents=True, exist_ok=True)
        proc, started = None, time.monotonic()
        stderr = open(work / "stderr.log", "wb")  # removed below; never returned
        try:
            job = self._job(work, kind, path, targets)
            proc = self._spawn(["run", "--job", str(job), "--out-dir", str(out)], stderr)
            q = queue.Queue()
            threading.Thread(target=_reader, args=(proc.stdout, q), daemon=True).start()
            deadline = started + self.timeout
            error, done, eof, last = None, None, False, 0.0
            checkpoint("PARSING", progress)
            while True:
                fresh = False
                try:
                    ev = q.get(timeout=self.poll)
                    kind_ev = ev.get("event")
                    if kind_ev == "progress":
                        progress.update(pagesDone=ev.get("pagesDone"), pagesTotal=ev.get("pagesTotal"))
                        fresh = True
                    elif kind_ev == "error":
                        error = ev
                    elif kind_ev == "done":
                        done = ev
                    elif kind_ev == "_eof":
                        eof = True
                except queue.Empty:
                    pass
                now = time.monotonic()
                if fresh or now - last >= self.poll:
                    checkpoint("PARSING", dict(progress))  # Cancelled -> finally kills the child
                    last = now
                if eof and proc.poll() is not None:
                    break
                if now > deadline:
                    self._kill(proc)
                    return RunResult(TIMEOUT, self._pages(out), code="OCR_TIMEOUT",
                                     seconds=round(time.monotonic() - started, 3))
            code = proc.returncode
            pages = self._pages(out)
            secs = round(time.monotonic() - started, 3)
            if code == 4 and error:
                return RunResult(MODEL_PROBLEM, code=error.get("code") + (f":{error['role']}" if error.get("role") else ""),
                                 seconds=secs)
            if code != 0 or done is None:
                return RunResult(CRASHED, pages, code=(error or {}).get("code") or f"OCR_EXIT_{code}",
                                 exception=(error or {}).get("exception"), seconds=secs)
            return RunResult(DONE, pages, engine_state=done.get("engine"), seconds=secs)
        finally:
            if proc is not None:
                self._kill(proc)
            stderr.close()
            shutil.rmtree(work, ignore_errors=True)
            self._sem.release()

    @staticmethod
    def _pages(out):
        pages = {}
        for f in sorted(Path(out).glob("page-*.json")):
            try:
                body = json.loads(f.read_text(encoding="utf-8"))
                pages[int(body["page"])] = body
            except (ValueError, KeyError, OSError):
                continue  # a torn file cannot exist (tmp + rename); anything unreadable is ignored, not guessed
        return pages
