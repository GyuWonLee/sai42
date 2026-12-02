"""Strict opt-in runtime smoke; requires local Docker image and supplied documents.

Copies explicit fixtures to a NEW run directory, never alters their originals.
No ports, no network, one CPU/2GiB per converter. Missing prerequisites FAIL.
"""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import time
import uuid


def command(args, **kwargs):
    return subprocess.run(args, capture_output=True, text=True, encoding="utf-8", **kwargs)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--image", required=True)
    parser.add_argument("--docx", type=Path, required=True)
    parser.add_argument("--hwpx", type=Path, required=True)
    parser.add_argument("--large-hwpx", type=Path)
    parser.add_argument("--known-failure-hwpx", type=Path)
    parser.add_argument("--run-dir", type=Path, required=True)
    args = parser.parse_args()
    inspected = command(["docker", "image", "inspect", args.image], timeout=15)
    if inspected.returncode:
        raise RuntimeError("required local image is unavailable")
    image = json.loads(inspected.stdout)[0]
    root = args.run_dir.resolve()
    root.mkdir(parents=True, exist_ok=False)
    inputs, output = root / "input", root / "output"
    inputs.mkdir()
    output.mkdir()
    fixtures = [(args.docx, "document.docx"), (args.hwpx, "document.hwpx")]
    if args.large_hwpx:
        fixtures.append((args.large_hwpx, "large.hwpx"))
    if args.known_failure_hwpx:
        fixtures.append((args.known_failure_hwpx, "known-failure.hwpx"))
    hashes = []
    for source, name in fixtures:
        shutil.copyfile(source, inputs / name)
        hashes.append({"fixture": name, "sha256": hashlib.sha256(source.read_bytes()).hexdigest()})
    (inputs / "broken.docx").write_bytes(b"broken zip")
    (inputs / "unsupported.hwp").write_bytes(b"unsupported")
    (output / "existing.pdf").write_bytes(b"preserve")
    wrapper = '''/opt/preview-venv/bin/python /opt/sai42/document-preview/convert.py "$@"
preview_status=$?
/opt/preview-venv/bin/python -c 'import json,pathlib; p=pathlib.Path("/sys/fs/cgroup"); print(json.dumps({"kind":"cgroup", "peakBytes":int((p/"memory.peak").read_text()), "cpuStat":(p/"cpu.stat").read_text()}))'
exit "$preview_status"'''
    common = ["docker", "run", "--rm", "--network=none", "--read-only", "--cpus=1", "--memory=2g",
              "--pids-limit=128", "--cap-drop=ALL", "--security-opt=no-new-privileges",
              "--tmpfs=/tmp:rw,nosuid,size=256m",
              "--mount", f"type=bind,source={inputs},target=/input,readonly",
              "--mount", f"type=bind,source={output},target=/output"]
    results = []

    def case(name, cli, exit_code, code, environment=None, shell_script=None):
        started = time.monotonic()
        env_args = []
        for key, value in (environment or {}).items():
            env_args += ["--env", key + "=" + value]
        response = command(common + env_args + ["--entrypoint=/bin/sh", args.image, "-c", shell_script or wrapper, "preview-smoke", *cli], timeout=170)
        record = {"case": name, "exitCode": response.returncode, "elapsedSeconds": round(time.monotonic() - started, 3)}
        payloads = []
        for line in (response.stdout + "\n" + response.stderr).splitlines():
            try:
                payloads.append(json.loads(line))
            except json.JSONDecodeError:
                pass
        record["payloads"] = payloads
        expected_codes = {code} if isinstance(code, str) else set(code)
        record["passed"] = response.returncode == exit_code and any(p.get("code") in expected_codes for p in payloads)
        record["workspacesRemaining"] = len(list(output.glob("lo-preview-*")))
        record["passed"] = record["passed"] and record["workspacesRemaining"] == 0
        results.append(record)
        (root / "results.json").write_text(json.dumps({"imageId": image["Id"], "fixtures": hashes, "cases": results}, indent=2), encoding="utf-8")
        print(name, "PASS" if record["passed"] else "FAIL", record["elapsedSeconds"], flush=True)
        if not record["passed"]:
            (root / (name + ".diagnostic.txt")).write_text(response.stdout + "\n" + response.stderr, encoding="utf-8")

    def conversion(name, source, expected=0, code="OK", extra=None):
        case(name, ["--input", "/input/" + source, "--output", "/output/" + name + ".pdf", *(extra or [])], expected, code)
        if expected != 0 and (output / (name + ".pdf")).exists():
            raise AssertionError("failed conversion published a PDF")

    case("configuration", ["--check"], 0, "CONFIGURATION_OK")
    conversion("docx", "document.docx")
    conversion("hwpx", "document.hwpx")
    conversion("timeout", "document.docx", 3, "TIMEOUT", ["--timeout-seconds", "0.05"])
    conversion("broken", "broken.docx", 2, "INVALID_DOCUMENT")
    conversion("unsupported", "unsupported.hwp", 2, "UNSUPPORTED_FORMAT")
    case("unconfigured", ["--check"], 4, "CONVERTER_NOT_CONFIGURED", {"DOCUMENT_PREVIEW_SOFFICE": ""})
    case("existing", ["--input", "/input/document.docx", "--output", "/output/existing.pdf"], 4, "OUTPUT_EXISTS")
    if (output / "existing.pdf").read_bytes() != b"preserve":
        raise AssertionError("existing output changed")
    if args.large_hwpx:
        conversion("large-hwpx", "large.hwpx")
    if args.known_failure_hwpx:
        # Importers can exit nonzero OR exit zero without a PDF. Both are retryable.
        conversion("known-failure", "known-failure.hwpx", 3, {"CONVERTER_FAILURE", "INVALID_PDF_OUTPUT"})
    parallel = '''/opt/preview-venv/bin/python /opt/sai42/document-preview/convert.py --input /input/document.docx --output /output/parallel-docx.pdf &
preview_one=$!
/opt/preview-venv/bin/python /opt/sai42/document-preview/convert.py --input /input/document.hwpx --output /output/parallel-hwpx.pdf &
preview_two=$!
wait "$preview_one"; preview_one_status=$?
wait "$preview_two"; preview_two_status=$?
test "$preview_one_status" -eq 0 && test "$preview_two_status" -eq 0'''
    case("parallel-isolation", [], 0, "OK", shell_script=parallel)
    if not (output / "parallel-docx.pdf").exists() or not (output / "parallel-hwpx.pdf").exists():
        raise AssertionError("concurrent jobs did not both produce PDFs")

    # Real SIGTERM while LibreOffice is running (not just a mocked subprocess).
    name = "sai42-pdf-cancel-" + uuid.uuid4().hex[:12]
    cancelled_started = time.monotonic()
    try:
        # Remove --rm only for this one named container so its exit can be inspected.
        cancel_common = [item for item in common if item != "--rm"]
        cancel_source = "large.hwpx" if args.large_hwpx else "document.hwpx"
        launched = command(cancel_common + ["--detach", "--name", name, args.image,
                           "--input", "/input/" + cancel_source, "--output", "/output/cancel.pdf"], timeout=20)
        if launched.returncode:
            raise RuntimeError("cancellation fixture did not start")
        deadline = time.monotonic() + 15
        child_started = False
        while time.monotonic() < deadline:
            processes = command(["docker", "top", name, "-eo", "pid,args"], timeout=5)
            if processes.returncode == 0 and "soffice.bin" in processes.stdout:
                child_started = True
                break
            time.sleep(0.1)
        if not child_started:
            raise RuntimeError("cancellation fixture did not reach child process")
        command(["docker", "stop", "--time", "10", name], timeout=20)
        state = json.loads(command(["docker", "inspect", name], timeout=10).stdout)[0]["State"]
        logs = command(["docker", "logs", name], timeout=10)
        diagnostics = [json.loads(line) for line in (logs.stdout + logs.stderr).splitlines() if line.startswith("{")]
        passed = state["ExitCode"] == 3 and not state["Running"] and any(p.get("code") == "CANCELLED" for p in diagnostics)
        passed = passed and not (output / "cancel.pdf").exists() and not list(output.glob("lo-preview-*"))
        results.append({"case": "sigterm-cleanup", "exitCode": state["ExitCode"], "passed": passed,
                        "payloads": diagnostics, "elapsedSeconds": round(time.monotonic() - cancelled_started, 3),
                        "workspacesRemaining": len(list(output.glob("lo-preview-*")))})
        (root / "results.json").write_text(json.dumps({"imageId": image["Id"], "fixtures": hashes, "cases": results}, indent=2), encoding="utf-8")
        print("sigterm-cleanup", "PASS" if passed else "FAIL", flush=True)
    finally:
        command(["docker", "rm", "--force", name], timeout=15)
    if not all(record["passed"] for record in results):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
