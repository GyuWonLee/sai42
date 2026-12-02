"""HWP5 -> HWPX on the Linux AI server with hwplib/hwpxlib/hwp2hwpx (Apache-2.0), then the existing HWPX parser.

Default: the Windows SDK first (it also renders the preview PDF BE2/BE3 use); this converter when the worker cannot
take the job, and after every SDK parse it still makes and keeps the HWPX. NOTICE_AI_HWP_OSS_FIRST=true parses with
this converter first (SDK removal). The derived HWPX is kept next to the parse result (same retention) so BE can render
the original preview itself (convert.py): parse_api GET /{aiJobId}/derived-hwpx.
No PDF is produced here. Paths and commands never come from request fields.
"""
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
import time

from .hwp_sdk import SdkFailure, inspect_hwpx, sha256
from .models import validate_document
from .subprocess_parser import ParserProcessFailed

ADAPTER_VERSION = "hwp-oss-hwp2hwpx-1"
ENGINE = "hwplib 1.1.11 + hwpxlib 1.0.9 + hwp2hwpx (neolord0, Apache-2.0)"
# Built by notice_ai/integration_api/hwp2hwpx/build.sh; the operator installs that exact file at DEFAULT_JAR.
JAR_SHA256 = "78b39526f8e3e820771a9b3556beb0c7511b027c8c5a04247ba84fb033afe61c"
DEFAULT_JAR = "/opt/sai42-ai/shared/hwp2hwpx/sai42-hwp2hwpx.jar"
DEFAULT_JAVA = "/usr/bin/java"
TIMEOUT = 120
# SDK outcomes that are about the worker, not the document: the converter may still read the file.
SDK_INFRA_FAILURES = {"SDK_REMOTE_WORKER_UNAVAILABLE", "SDK_QUEUE_TIMEOUT", "SDK_TIMEOUT", "SDK_CLOSED",
                      "SDK_LAUNCH_FAILED", "SDK_RUNNER_FAILED", "SDK_RUNNER_PROTOCOL_FAILED", "SDK_WORKSPACE_FAILED"}
EXIT_CODES = {20: "HWP_OSS_READ_FAILED", 21: "HWP_OSS_CONVERT_FAILED", 22: "HWP_OSS_WRITE_FAILED"}


class OssHwpStep:
    def __init__(self, parser, java=None, jar=None, jar_sha256=JAR_SHA256, timeout=TIMEOUT, work_root=None,
                 artifact_dir=None):
        self.parser = parser
        # Where the derived HWPX is kept as <parseResultId>.hwpx (parse store results dir: same expiry as the result).
        self.artifact_dir = Path(artifact_dir) if artifact_dir else None
        self.java = java or os.environ.get("NOTICE_AI_HWP_OSS_JAVA") or DEFAULT_JAVA
        self.jar = jar or os.environ.get("NOTICE_AI_HWP_OSS_JAR") or DEFAULT_JAR
        self.jar_sha256 = jar_sha256
        self.timeout = timeout
        self.work_root = work_root
        self._verified = None  # (size, mtime_ns) of the jar whose hash matched
        self._guard = threading.Lock()

    def readiness(self):
        try:
            jar = Path(self.jar)
            if not Path(self.java).is_file() or not jar.is_file():
                return {"state": "UNAVAILABLE", "reason": "HWP_OSS_NOT_INSTALLED", "adapterVersion": ADAPTER_VERSION}
            stat = jar.stat()
            key = (stat.st_size, stat.st_mtime_ns)
            with self._guard:
                if self._verified != key:
                    if sha256(jar) != self.jar_sha256:
                        return {"state": "UNAVAILABLE", "reason": "HWP_OSS_JAR_PIN_MISMATCH",
                                "adapterVersion": ADAPTER_VERSION}
                    self._verified = key
        except OSError:
            return {"state": "UNAVAILABLE", "reason": "HWP_OSS_NOT_INSTALLED", "adapterVersion": ADAPTER_VERSION}
        return {"state": "READY", "reason": None, "adapterVersion": ADAPTER_VERSION}

    def command(self, src, out):
        return [self.java, "-jar", self.jar, str(src), str(out)]

    def _convert(self, src, out, checkpoint, deadline):
        env = {"PATH": os.environ.get("PATH", ""), "LANG": "C.UTF-8", "JAVA_TOOL_OPTIONS": "-Xmx1g -Djava.awt.headless=true"}
        try:
            proc = subprocess.Popen(self.command(src, out), cwd=str(src.parent), env=env,
                                    stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        except OSError:
            raise SdkFailure("HWP_OSS_LAUNCH_FAILED") from None
        try:
            while proc.poll() is None:
                checkpoint("PARSING", {"step": "HWP_OSS_CONVERSION"})
                if time.monotonic() >= deadline:
                    raise SdkFailure("HWP_OSS_TIMEOUT")
                time.sleep(0.05)
        finally:
            if proc.poll() is None:
                proc.kill()
            proc.wait(timeout=10)
            if proc.stderr:
                proc.stderr.close()
        if proc.returncode != 0:
            raise SdkFailure(EXIT_CODES.get(proc.returncode, "HWP_OSS_FAILED"))

    def __call__(self, path, *, checkpoint=None, clock=time.monotonic, **kw):
        """A parsed document, or raises SdkFailure (the caller keeps the SDK result in that case)."""
        checkpoint = checkpoint or (lambda stage, progress: None)
        path = Path(path)
        if self.readiness()["state"] != "READY":
            raise SdkFailure("HWP_OSS_NOT_INSTALLED")
        if sha256(path) != kw["file_sha256"]:
            raise SdkFailure("SDK_INPUT_HASH_MISMATCH")
        deadline = time.monotonic() + min(self.timeout, getattr(self.parser, "timeout", self.timeout))
        work = Path(tempfile.mkdtemp(prefix="hwp-oss-", dir=self.work_root))
        try:
            src, out = work / "input.hwp", work / "converted.hwpx"
            shutil.copyfile(path, src)
            self._convert(src, out, checkpoint, deadline)
            fields = inspect_hwpx(out)
            derived_sha = sha256(out)
            args = dict(kw, file_sha256=derived_sha, declared_format="HWPX")
            doc = self.parser(out, checkpoint=checkpoint, clock=clock, deadline=deadline, **args)
            if doc.get("documentStatus") not in ("PARSED", "PARTIAL"):
                raise SdkFailure("HWP_OSS_DERIVED_NOT_PARSED")
            doc["fileSha256"] = kw["file_sha256"]
            doc["versions"]["pipelineVersion"] += "+" + ADAPTER_VERSION
            pa = doc["extensions"]["parseApi"]
            pa["format"] = {"declared": "HWP", "declaredNormalized": "HWP", "detected": "HWP"}
            pa["conversion"] = {"adapterVersion": ADAPTER_VERSION, "converted": True, "engine": ENGINE,
                                "inputFormat": "HWP5", "inputSha256": kw["file_sha256"], "derivedFormat": "HWPX",
                                "derivedSha256": derived_sha, "parserVersion": doc["versions"]["parserVersion"],
                                "locationBasis": "DERIVED_HWPX", "fieldReferenceChecks": fields}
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
            self._keep(out, kw.get("parse_result_id"), pa["conversion"])
            return doc
        except ParserProcessFailed:
            raise SdkFailure("HWP_OSS_DOWNSTREAM_PARSER_PROCESS_FAILED") from None
        except OSError:
            raise SdkFailure("HWP_OSS_WORKSPACE_FAILED") from None
        finally:
            shutil.rmtree(work, ignore_errors=True)

    def derive_only(self, path, file_sha256, parse_result_id):
        """Convert and keep the HWPX without parsing it (SDK-first mode: the SDK result stays the parse result).

        Returns {"status": "KEPT", "derivedArtifact": {...}} or {"status": "FAILED", "code": ...}. Never raises."""
        try:
            if self.readiness()["state"] != "READY":
                return {"status": "FAILED", "code": self.readiness().get("reason") or "HWP_OSS_NOT_INSTALLED"}
            path = Path(path)
            if sha256(path) != file_sha256:
                return {"status": "FAILED", "code": "SDK_INPUT_HASH_MISMATCH"}
            work = Path(tempfile.mkdtemp(prefix="hwp-oss-", dir=self.work_root))
            try:
                src, out = work / "input.hwp", work / "converted.hwpx"
                shutil.copyfile(path, src)
                self._convert(src, out, lambda stage, progress: None, time.monotonic() + self.timeout)
                inspect_hwpx(out)
                note = {}
                self._keep(out, parse_result_id, note)
                if "derivedArtifact" not in note:
                    return {"status": "FAILED", "code": "HWP_OSS_NOT_KEPT"}
                return {"status": "KEPT", "adapterVersion": ADAPTER_VERSION, "derivedArtifact": note["derivedArtifact"]}
            finally:
                shutil.rmtree(work, ignore_errors=True)
        except SdkFailure as failed:
            return {"status": "FAILED", "code": failed.code}
        except Exception:  # conversion side output must never break the SDK parse result
            return {"status": "FAILED", "code": "HWP_OSS_FAILED"}

    def _keep(self, out, parse_result_id, conversion):
        """Keep the derived HWPX for BE preview. Failing to keep it never fails the parse (the API says NOT_AVAILABLE)."""
        if self.artifact_dir is None or not isinstance(parse_result_id, str) or not ARTIFACT_NAME.fullmatch(parse_result_id):
            return
        try:
            self.artifact_dir.mkdir(parents=True, exist_ok=True)
            target = self.artifact_dir / (parse_result_id + ".hwpx")
            tmp = target.with_name(target.name + ".tmp")
            shutil.copyfile(out, tmp)
            os.replace(tmp, target)
            conversion["derivedArtifact"] = {"format": "HWPX", "sha256": sha256(target), "bytes": target.stat().st_size}
        except OSError:
            conversion.pop("derivedArtifact", None)


ARTIFACT_NAME = re.compile(r"prs-[0-9a-f]{32}")


def oss_first_enabled():
    """NOTICE_AI_HWP_OSS_FIRST=true: parse HWP5 with the converter first. Default off (11-16 team decision: keep the
    SDK path, which also makes the preview PDF BE2/BE3 use, until the SDK licence/operation plan is decided)."""
    return os.environ.get("NOTICE_AI_HWP_OSS_FIRST", "").strip().lower() == "true"


def with_fallback(sdk, oss, oss_first=None):
    """HWP5 parse order.

    Default (SDK first): the SDK while its worker is ready; the converter when the worker cannot take the job. After an
    SDK parse the converter still makes and keeps the HWPX (extensions.parseApi.hwpOss) so BE can try its own preview.
    OSS first (switch): the converter, and the SDK when it is not installed or fails for the document.
    Either way the result keeps the original format (format.declared/detected = HWP).
    """
    def run(path, **kw):
        declared = kw.get("declared_format")
        with Path(path).open("rb") as stream:
            head = stream.read(32)
        hwp5 = declared == "HWP" and not head.startswith(b"HWP Document File V3")
        first = oss_first_enabled() if oss_first is None else oss_first
        if first:
            failure = None
            if hwp5:
                ready = oss.readiness()
                if ready["state"] == "READY":
                    try:
                        return oss(path, **kw)
                    except SdkFailure as failed:
                        failure = failed.code
                else:
                    failure = ready.get("reason") or "HWP_OSS_NOT_INSTALLED"
            doc = sdk(path, **kw)
            if failure is not None:
                _ext(doc)["hwpOss"] = {"status": "FAILED", "code": failure}
            return doc
        state = sdk.readiness() if sdk.enabled else {"state": "UNAVAILABLE", "reason": "LEGACY_HWP_NOT_IN_SERVICE_SCOPE"}
        doc = sdk(path, **kw) if state["state"] == "READY" else None
        if doc is not None:
            reasons = [r.get("code") for r in (doc.get("coverage") or {}).get("reasons", [])]
            if doc.get("documentStatus") in ("PARSED", "PARTIAL"):
                if hwp5:
                    _ext(doc)["hwpOss"] = oss.derive_only(path, kw["file_sha256"], kw.get("parse_result_id"))
                return doc
            if not (set(reasons) & SDK_INFRA_FAILURES):
                return doc
        failure = None
        if hwp5 and oss.readiness()["state"] == "READY":
            try:
                return oss(path, **kw)
            except SdkFailure as failed:
                failure = failed.code
        doc = doc if doc is not None else sdk(path, **kw)
        if failure is not None:
            _ext(doc)["hwpOss"] = {"status": "FAILED", "code": failure}
        return doc
    return run


def _ext(doc):
    return doc.setdefault("extensions", {}).setdefault("parseApi", {})


def derived_hwpx_response(envelope, results_dir, parse_result_id):
    """Serve only the derived HWPX named by a live, verified parse result (parse_api GET /{aiJobId}/derived-hwpx)."""
    from fastapi.responses import Response
    from ..api.errors import ApiError
    doc = envelope.get("parsedDocument", {})
    pa = doc.get("extensions", {}).get("parseApi", {})
    conversion = pa.get("conversion") or {}
    oss = pa.get("hwpOss") or {}
    if conversion.get("adapterVersion") == ADAPTER_VERSION:
        artifact = conversion.get("derivedArtifact")  # parsed by the converter
    elif oss.get("status") == "KEPT":
        artifact = oss.get("derivedArtifact")  # parsed by the SDK, HWPX made alongside
    elif oss.get("status") == "FAILED":
        raise ApiError(409, "HWP_OSS_CONVERT_FAILED", "이 문서는 서버 HWPX 변환에 실패했습니다.", None, False,
                       {"cause": oss.get("code")})
    else:
        raise ApiError(409, "HWPX_NOT_AVAILABLE", "서버에서 변환한 HWPX가 없는 결과입니다.", None, False,
                       {"reason": "NOT_CONVERTED_ON_SERVER"})
    if not isinstance(artifact, dict) or not ARTIFACT_NAME.fullmatch(str(parse_result_id)):
        raise ApiError(409, "HWPX_NOT_AVAILABLE", "변환 HWPX를 보관하지 않은 결과입니다.", None, False,
                       {"reason": "NOT_KEPT"})
    try:
        path = Path(results_dir) / (parse_result_id + ".hwpx")
        if path.is_symlink() or not path.is_file():
            raise ValueError()
        data = path.read_bytes()
        if (not data.startswith(b"PK") or len(data) != artifact["bytes"]
                or hashlib.sha256(data).hexdigest() != artifact["sha256"]):
            raise ValueError()
    except (OSError, ValueError, KeyError, TypeError):
        raise ApiError(409, "HWPX_INTEGRITY_FAILED", "변환 HWPX 무결성을 확인하지 못했습니다.", None, False, {}) from None
    return Response(data, media_type="application/hwp+zip",
                    headers={"Cache-Control": "private, no-store", "X-Source-Sha256": doc["fileSha256"],
                             "X-Derived-Sha256": artifact["sha256"]})
