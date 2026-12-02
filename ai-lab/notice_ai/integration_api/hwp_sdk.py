"""Operator-only, opt-in HWP5 -> SDK HWPX -> existing parser step (local evaluation).

No native imports at module scope. Paths are never accepted from API request fields.
Request directories are retained for evaluation, including cancelled/failed requests.
"""
from collections import Counter
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import sys
import threading
import time
import uuid
import xml.etree.ElementTree as ET
import zipfile

from ..parse_api.formats import detect, normalize_declared
from .models import validate_document
from .parsing.document import FAILED, UNSUPPORTED, not_parsed
from .subprocess_parser import ParserProcessFailed

ADAPTER_VERSION = "hwp-sdk-local-1"
SDK_VERSION = "203.0.113.10"
SDK_PINS = {"SHDKFunctionExport.dll": "3f89e8c25bdfdec6533935a20aea54da2ad1221a7aa478014dbb46a0fed145cb",
            "hwpsdk.py": "3f6d3a6e96b31bf1d7a1d80653870db43c96dbaafdf426c30ece3c53eabee81d"}
PREFIX = "NOTICE_AI_HWP_SDK_"


def sha256(path):
    with open(path, "rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


class SdkFailure(Exception):
    def __init__(self, code, unsupported=False):
        self.code, self.unsupported = code, unsupported
        super().__init__(code)


def inspect_hwpx(path):
    """CRC/XML plus explicit field references. This is not a visual/semantic check."""
    fields = []
    try:
        with zipfile.ZipFile(path) as z:
            if z.testzip() is not None or z.read("mimetype").strip() != b"application/hwp+zip":
                raise ValueError()
            names = z.namelist()
            sections = [n for n in names if n.startswith("Contents/section") and n.endswith(".xml")]
            if not sections or "Contents/content.hpf" not in names:
                raise ValueError()
            for name in names:
                if name.endswith((".xml", ".hpf")):
                    root = ET.fromstring(z.read(name))
                    if name in sections:
                        begins, ends = [], []
                        for e in root.iter():
                            tag = e.tag.rsplit("}", 1)[-1]
                            if tag == "fieldBegin":
                                begins.append(e.get("id"))
                            elif tag == "fieldEnd":
                                ends.append(e.get("beginIDRef"))
                        b, e = Counter(begins), Counter(ends)
                        fields.append(dict(section=name, begins=len(begins), ends=len(ends),
                                           unmatchedBegins=sum((b-e).values()), unmatchedEnds=sum((e-b).values())))
    except Exception:
        raise SdkFailure("SDK_OUTPUT_INTEGRITY_FAILED") from None
    return fields


class HwpSdkStep:
    def __init__(self, parser, config=None):
        self.parser = parser
        c = config if config is not None else {k: os.environ.get(PREFIX+k, "") for k in
                                              ("MODE", "BIN", "PYTHON", "LICENSE", "WORK_ROOT", "TIMEOUT")}
        self.config = c
        self.enabled = c.get("MODE", "OFF") == "LOCAL_OPT_IN"
        self.closed = False
        self._lock = threading.Lock()
        self._procs = set()
        self._guard = threading.Lock()

    def readiness(self):
        if not self.enabled:
            return {"state": "NOT_SUPPORTED", "reason": "LEGACY_HWP_NOT_IN_SERVICE_SCOPE"}
        c = self.config
        reason = None
        if sys.platform != "win32":
            reason = "SDK_OS_UNSUPPORTED"
        elif any(not c.get(k) for k in ("BIN", "PYTHON", "LICENSE", "WORK_ROOT")):
            reason = "SDK_CONFIG_MISSING"
        else:
            try:
                timeout = float(c.get("TIMEOUT") or 120)
                if not math.isfinite(timeout) or timeout <= 0 or timeout > 120:
                    raise ValueError()
                for k in ("BIN", "WORK_ROOT"):
                    p = Path(c[k])
                    if not p.is_absolute() or not str(p).isascii():
                        raise ValueError()
                if not Path(c["PYTHON"]).is_file() or not Path(c["LICENSE"]).is_file():
                    reason = "SDK_CONFIG_PATH_MISSING"
                elif not (Path(c["BIN"]) / "hwpsdk.py").is_file() or not (Path(c["BIN"]) / "SHDKFunctionExport.dll").is_file():
                    reason = "SDK_DLL_MISSING"
                elif not Path(c["WORK_ROOT"]).is_dir():
                    reason = "SDK_WORK_ROOT_MISSING"
                elif any(sha256(Path(c["BIN"])/name) != expected for name, expected in SDK_PINS.items()):
                    reason = "SDK_VERSION_PIN_MISMATCH"
            except (ValueError, OSError):
                reason = "SDK_CONFIG_INVALID"
        if self.closed:
            reason = "SDK_CLOSED"
        return {"state": "UNAVAILABLE" if reason else "READY", "reason": reason,
                "initialization": "NOT_PROBED", "scope": "LOCAL_EVALUATION", "adapterVersion": ADAPTER_VERSION}

    def active(self):
        with self._guard:
            return len(self._procs)

    def _stop(self, proc):
        if proc.poll() is None:
            if sys.platform == "win32":
                subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                               creationflags=subprocess.CREATE_NO_WINDOW, timeout=10, check=False)
            if proc.poll() is None:
                proc.kill()
        proc.wait(timeout=10)
        with self._guard:
            self._procs.discard(proc)

    def close(self):
        self.closed = True
        with self._guard:
            procs = list(self._procs)
        for p in procs:
            self._stop(p)

    def _run_child(self, args, work, checkpoint, deadline):
        env = {k: v for k, v in os.environ.items() if k != "NOTICE_AI_INTERNAL_TOKEN"}
        env.update(SDK_BIN=self.config["BIN"], PATH=self.config["BIN"]+os.pathsep+env.get("PATH", ""),
                   TEMP=str(work / "temp"), TMP=str(work / "temp"), XDG_CACHE_HOME=str(work / "cache"),
                   HF_HOME=str(work / "cache"), PYTHONDONTWRITEBYTECODE="1", PYTHONIOENCODING="utf-8")
        (work / "temp").mkdir()
        (work / "cache").mkdir()
        proc = None
        with open(work / "sdk-events.jsonl", "wb") as stdout, open(work / "sdk-stderr.log", "wb") as stderr:
            try:
                with self._guard:
                    if self.closed:
                        raise SdkFailure("SDK_CLOSED")
                    proc = subprocess.Popen(args, cwd=self.config["BIN"], env=env, stdin=subprocess.DEVNULL,
                                            stdout=stdout, stderr=stderr,
                                            creationflags=subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0)
                    self._procs.add(proc)
                (work / "child.json").write_text(json.dumps({"pid": proc.pid}), encoding="utf-8")
                while proc.poll() is None:
                    checkpoint("PARSING", {"step": "HWP_SDK_CONVERSION"})
                    if time.monotonic() >= deadline:
                        raise SdkFailure("SDK_TIMEOUT")
                    time.sleep(0.05)
                checkpoint("PARSING", {"step": "HWP_SDK_CONVERSION"})
                return proc.returncode
            except OSError:
                raise SdkFailure("SDK_LAUNCH_FAILED") from None
            finally:
                if proc is not None:
                    self._stop(proc)
                    (work / "child.json").write_text(json.dumps({"pid": proc.pid, "returncode": proc.returncode,
                                                                "reaped": proc.poll() is not None}), encoding="utf-8")

    def __call__(self, path, *, checkpoint=None, clock=time.monotonic, **kw):
        path = Path(path)
        if not self.enabled:
            return self.parser(path, checkpoint=checkpoint, clock=clock, **kw)
        with path.open("rb") as stream:
            head = stream.read(32)
        if detect(path) != "HWP" and not head.startswith(b"HWP Document File V3"):
            return self.parser(path, checkpoint=checkpoint, clock=clock, **kw)
        checkpoint = checkpoint or (lambda stage, progress: None)
        detected = "HWP" if detect(path) == "HWP" else None
        meta = dict(kw, declared=kw["declared_format"], declared_normalized=normalize_declared(kw["declared_format"]),
                    detected=detected, parser_version=None, parser_libraries={})
        def fail(code, unsupported=False):
            return not_parsed(meta, UNSUPPORTED if unsupported else FAILED, code,
                              "HWP 로컬 변환/파싱을 완료하지 못했습니다. 오류 코드로 실패 단계를 확인해 주세요.")
        checkpoint("VALIDATING", None)
        if kw["declared_format"] != "HWP":
            return fail("DECLARED_FORMAT_MISMATCH", True)
        if head.startswith(b"HWP Document File V3"):
            return fail("HWP3_UNSUPPORTED", True)
        state = self.readiness()
        if state["state"] != "READY":
            return fail(state["reason"], state["reason"] != 'SDK_REMOTE_WORKER_UNAVAILABLE')
        if sha256(path) != kw["file_sha256"]:
            return fail("SDK_INPUT_HASH_MISMATCH")
        deadline = time.monotonic() + self.parser.timeout
        locked = False
        try:
            while not locked:
                checkpoint("PARSING", {"step": "HWP_SDK_WAIT"})
                if self.closed:
                    raise SdkFailure("SDK_CLOSED")
                if time.monotonic() >= deadline:
                    raise SdkFailure("SDK_QUEUE_TIMEOUT")
                locked = self._lock.acquire(timeout=0.05)
            root = Path(self.config["WORK_ROOT"]).resolve()
            work = root / ("req-" + uuid.uuid4().hex)
            work.mkdir(exist_ok=False)
            src, out = work / "input.hwp", work / "converted.hwpx"
            shutil.copyfile(path, src)
            if sha256(src) != kw["file_sha256"]:
                raise SdkFailure("SDK_INPUT_HASH_MISMATCH")
            runner = work / "sdk_worker.py"
            shutil.copyfile(Path(__file__).with_name("sdk_worker.py"), runner)
            shutil.copyfile(Path(__file__).with_name("sdk_equations.py"), work / "sdk_equations.py")
            c = self.config
            rc = self._run_child([c["PYTHON"], "-I", "-B", "-X", "utf8", str(runner), "--bin", c["BIN"],
                                  "--license", c["LICENSE"], "--input", str(src), "--output", str(out)],
                                 work, checkpoint, min(deadline, time.monotonic()+float(c.get("TIMEOUT") or 120)))
            try:
                events = [json.loads(line) for line in (work / "sdk-events.jsonl").read_text(encoding="utf-8").splitlines()
                          if line.startswith("{")]
                if not all(isinstance(e, dict) for e in events):
                    raise ValueError()
            except (ValueError, UnicodeError, OSError):
                raise SdkFailure("SDK_RUNNER_PROTOCOL_FAILED") from None
            if rc == 30:
                reason = next((e.get("code") for e in events if e.get("stage") == "rejected"), None)
                if not isinstance(reason, str):
                    raise SdkFailure("SDK_RUNNER_PROTOCOL_FAILED")
                raise SdkFailure(reason, reason != "HWP_DAMAGED_CONTAINER")
            if rc != 0:
                code = {10: "SDK_INITIALIZATION_FAILED", 11: "SDK_OBJECT_FAILED", 12: "SDK_DOCUMENT_FAILED",
                        13: "SDK_OPEN_FAILED", 14: "SDK_SAVE_FAILED"}.get(rc)
                if not code:
                    stages = {e.get("stage") for e in events}
                    if "initialized" not in stages and "initialize_start" in stages:
                        code = "SDK_INITIALIZATION_FAILED"
                    elif "initialized" not in stages and "loading" in stages:
                        code = "SDK_DLL_LOAD_FAILED"
                    else:
                        code = "SDK_RUNNER_FAILED"
                raise SdkFailure(code)
            fields = inspect_hwpx(out)
            self._lock.release()
            locked = False
            derived_sha = sha256(out)
            args = dict(kw, file_sha256=derived_sha, declared_format="HWPX")
            doc = self.parser(out, checkpoint=checkpoint, clock=clock, deadline=deadline, **args)
            doc["fileSha256"] = kw["file_sha256"]
            doc["versions"]["pipelineVersion"] += "+" + ADAPTER_VERSION
            pa = doc["extensions"]["parseApi"]
            pa["format"] = {"declared": "HWP", "declaredNormalized": "HWP", "detected": "HWP"}
            conversion = {"adapterVersion": ADAPTER_VERSION, "converted": True, "engine": "Hancom HwpSDK",
                          "sdkVersion": SDK_VERSION, "inputFormat": "HWP5", "inputSha256": kw["file_sha256"],
                          "derivedFormat": "HWPX", "derivedSha256": derived_sha,
                          "parserVersion": doc["versions"]["parserVersion"], "locationBasis": "DERIVED_HWPX",
                          "fieldReferenceChecks": fields}
            pa["conversion"] = conversion
            pa.setdefault("locationSpec", {})["HWPX_PARAGRAPH"] = (
                "Coordinates in derived HWPX only; not original HWP pages or records. " +
                pa.get("locationSpec", {}).get("HWPX_PARAGRAPH", ""))
            doc["warnings"].append({"code": "HWP_DERIVED_COORDINATES", "units": ["file"],
                                     "message": "위치는 변환 HWPX 기준입니다. 원본 HWP 쪽·레코드 좌표가 아니며 제목 계층·그림·글꼴 실표시의 완전성은 확인하지 않았습니다."})
            bad = [f["section"] for f in fields if f["unmatchedBegins"] or f["unmatchedEnds"]]
            if bad:
                doc["warnings"].append({"code": "HWPX_FIELD_REFERENCE_IMBALANCE", "units": bad,
                                         "message": "누름틀 시작/끝 참조 불균형이 있습니다. 텍스트 추출과 필드 범위의 정확성은 별개이며 원본 화면 확인이 필요합니다."})
            validate_document(doc)
            (work / "integration-result.json").write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")
            return doc
        except SdkFailure as ex:
            return fail(ex.code, ex.unsupported)
        except ParserProcessFailed:
            return fail("SDK_DOWNSTREAM_PARSER_PROCESS_FAILED")
        except OSError:
            return fail("SDK_WORKSPACE_FAILED")
        finally:
            if locked:
                self._lock.release()
