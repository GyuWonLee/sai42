"""Run the required AI CI suites and fail unless the expected tests really ran and passed.

  python -B ci/run_required.py [--manifest ci/required_suites.json] [--out DIR] [--strict-env]

Run from ai-lab/ (or anywhere: paths are resolved from this file). Steps:
  1. preflight: Python version, pinned packages installed, required modules import. A missing package is a failure
     (exit 3), never a skip. --strict-env (CI) also requires the exact Python minor and pinned versions, and that
     heavy model/OCR packages are absent, so the job proves it does not depend on them.
  2. every suite runs in its own child process (``--child``) with unittest discovery; the child writes one JSON
     line per run into a fresh temp folder, tagged with a nonce the parent generated. A result file that was not
     produced by this run (wrong nonce, missing) or a child exit code that disagrees with its results is an error.
  3. validation against the manifest: each suite ran >0 tests and not all skipped, every required test id passed,
     every skip is listed in allowedSkips with a reason.
Outputs (always written, also on failure): DIR/summary.json and DIR/junit.xml.

Exit codes: 0 ok · 1 test failure/error or child crash/timeout · 2 required-coverage violation (missing required
test, unexpected skip, zero/all-skipped suite) · 3 preflight failure · 4 invalid manifest or arguments.
No network, model, source document or paid service is used by this runner.
"""
import argparse
import importlib
import importlib.metadata
import importlib.util
import json
import os
import platform
import re
import secrets
import subprocess
import sys
import tempfile
import time
import traceback
import unittest
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

AI_LAB = Path(__file__).resolve().parents[1]
DEFAULT_MANIFEST = AI_LAB / "ci" / "required_suites.json"
SCHEMA = "ai-ci-required-1"
SUMMARY_SCHEMA = "ai-ci-summary-1"
EXIT_OK, EXIT_TESTS, EXIT_COVERAGE, EXIT_PREFLIGHT, EXIT_USAGE = 0, 1, 2, 3, 4
MESSAGE_LIMIT = 2000


# ---- child: run one suite, write outcomes ------------------------------------------------------------------------
class RecordingResult(unittest.TextTestResult):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.records, self._t0 = [], {}

    def startTest(self, test):
        self._t0[test.id()] = time.perf_counter()
        super().startTest(test)

    def _add(self, test, outcome, message=None):
        start = self._t0.pop(test.id(), None)
        self.records.append({"id": test.id(), "outcome": outcome,
                             "seconds": round(time.perf_counter() - start, 3) if start else 0.0,
                             "message": (message or "")[-MESSAGE_LIMIT:] or None})

    def addSuccess(self, test):
        super().addSuccess(test)
        self._add(test, "passed")

    def addFailure(self, test, err):
        super().addFailure(test, err)
        self._add(test, "failed", self._exc_info_to_string(err, test))

    def addError(self, test, err):
        super().addError(test, err)
        self._add(test, "error", self._exc_info_to_string(err, test))

    def addSkip(self, test, reason):
        super().addSkip(test, reason)
        self._add(test, "skipped", reason)

    def addExpectedFailure(self, test, err):
        super().addExpectedFailure(test, err)
        self._add(test, "expected_failure", self._exc_info_to_string(err, test))

    def addUnexpectedSuccess(self, test):
        super().addUnexpectedSuccess(test)
        self._add(test, "unexpected_success")

    def addSubTest(self, test, subtest, err):
        super().addSubTest(test, subtest, err)
        if err is not None:  # a failing subtest fails its parent test id
            outcome = "failed" if issubclass(err[0], test.failureException) else "error"
            self.records.append({"id": test.id(), "outcome": outcome, "seconds": 0.0,
                                 "message": self._exc_info_to_string(err, test)[-MESSAGE_LIMIT:]})


def run_child(suite, nonce, result_file):
    start = (AI_LAB / suite["start"]).resolve()
    loader = unittest.TestLoader()
    tests = loader.discover(str(start), pattern=suite.get("pattern", "test*.py"), top_level_dir=str(AI_LAB))
    runner = unittest.TextTestRunner(stream=sys.stderr, verbosity=1, resultclass=RecordingResult)
    result = runner.run(tests)
    out = {"nonce": nonce, "suite": suite["name"], "records": result.records,
           "testsRun": result.testsRun, "wasSuccessful": result.wasSuccessful()}
    tmp = Path(str(result_file) + ".tmp")
    tmp.write_text(json.dumps(out, ensure_ascii=False), encoding="utf-8")
    os.replace(tmp, result_file)
    return 0 if result.wasSuccessful() else 1


# ---- manifest and preflight --------------------------------------------------------------------------------------
class ManifestError(ValueError):
    pass


def load_manifest(path):
    try:
        m = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, ValueError) as ex:
        raise ManifestError(f"manifest unreadable: {type(ex).__name__}: {ex}")
    if m.get("schema") != SCHEMA:
        raise ManifestError(f"manifest schema must be {SCHEMA}")
    suites = m.get("suites")
    if not isinstance(suites, list) or not suites:
        raise ManifestError("manifest has no suites")
    names = set()
    for s in suites:
        if not isinstance(s, dict) or not s.get("name") or not s.get("start"):
            raise ManifestError("every suite needs name and start")
        if s["name"] in names:
            raise ManifestError(f"duplicate suite {s['name']}")
        names.add(s["name"])
        if not isinstance(s.get("requiredTests", []), list) or not isinstance(s.get("allowedSkips", {}), dict):
            raise ManifestError(f"{s['name']}: requiredTests must be a list and allowedSkips an object")
        if not s.get("requiredTests"):
            raise ManifestError(f"{s['name']}: requiredTests is empty")
        overlap = set(s.get("requiredTests", [])) & set(s.get("allowedSkips", {}))
        if overlap:
            raise ManifestError(f"{s['name']}: tests both required and allowed to skip: {sorted(overlap)[:3]}")
        if not all(isinstance(v, str) and v.strip() for v in s.get("allowedSkips", {}).values()):
            raise ManifestError(f"{s['name']}: every allowed skip needs a reason")
        if not (AI_LAB / s["start"]).is_dir():
            raise ManifestError(f"{s['name']}: start folder {s['start']} not found")
    return m


def read_pins(requirements_file):
    """name -> version from `name==version` lines (comments, options and markers ignored)."""
    pins = {}
    for line in Path(requirements_file).read_text(encoding="utf-8").splitlines():
        line = line.split("#", 1)[0].strip()
        m = re.match(r"^([A-Za-z0-9_.\-]+)==([^\s;\\]+)", line)
        if m:
            pins[canonical(m.group(1))] = m.group(2)
    return pins


def canonical(name):
    return re.sub(r"[-_.]+", "-", name).lower()


def preflight(manifest, strict):
    problems, warnings, info = [], [], {}
    pre = manifest.get("preflight", {})
    want = pre.get("python")
    got = "%d.%d" % sys.version_info[:2]
    info["python"] = platform.python_version()
    if want and got != want:
        (problems if strict else warnings).append(f"PYTHON_VERSION {got} != {want}")
    pins = {}
    for req in pre.get("pinnedRequirements", []):
        path = AI_LAB / req
        if not path.is_file():
            problems.append(f"PINNED_REQUIREMENTS_MISSING {req}")
            continue
        pins.update(read_pins(path))
    pins.update({canonical(k): v for k, v in pre.get("extraPins", {}).items()})
    installed = {}
    for name, version in sorted(pins.items()):
        try:
            have = importlib.metadata.version(name)
        except importlib.metadata.PackageNotFoundError:
            problems.append(f"PACKAGE_MISSING {name}=={version}")
            continue
        installed[name] = have
        if have != version:
            (problems if strict else warnings).append(f"PACKAGE_VERSION {name} {have} != {version}")
    info["packages"] = installed
    if str(AI_LAB) not in sys.path:
        sys.path.insert(0, str(AI_LAB))  # this checkout's ai-lab, never another copy of notice_ai
    for mod in pre.get("importModules", []):
        try:
            loaded = importlib.import_module(mod)
        except Exception as ex:  # ImportError and anything a module raises at import time
            problems.append(f"IMPORT_FAILED {mod}: {type(ex).__name__}: {str(ex)[:200]}")
            continue
        origin = getattr(loaded, "__file__", None)
        if mod.split(".")[0] in ("notice_ai", "ci") and origin and AI_LAB not in Path(origin).resolve().parents:
            problems.append(f"IMPORT_WRONG_CHECKOUT {mod} from {origin}")
    present = [m for m in pre.get("absentInStrict", []) if importlib.util.find_spec(m) is not None]
    info["heavyModulesPresent"] = present
    if present:
        (problems if strict else warnings).append(f"HEAVY_MODULES_PRESENT {present}")
    return problems, warnings, info


# ---- parent: run suites in children, validate --------------------------------------------------------------------
def run_suite(suite, workdir, timeout):
    nonce = secrets.token_hex(16)
    result_file = Path(workdir) / f"{suite['name']}.json"
    env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1", PYTHONIOENCODING="utf-8",
               PYTHONPATH=str(AI_LAB) + os.pathsep + os.environ.get("PYTHONPATH", ""))
    env.update({k: str(v) for k, v in suite.get("env", {}).items()})
    cmd = [sys.executable, "-B", str(Path(__file__).resolve()), "--child", suite["name"],
           "--manifest-json", json.dumps(suite), "--nonce", nonce, "--result-file", str(result_file)]
    t0 = time.perf_counter()
    try:
        proc = subprocess.run(cmd, cwd=str(AI_LAB), env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, timeout=timeout)
        code, log, timed_out = proc.returncode, (proc.stdout + proc.stderr).decode("utf-8", "replace"), False
    except subprocess.TimeoutExpired as ex:
        code, log, timed_out = None, ((ex.stdout or b"") + (ex.stderr or b"")).decode("utf-8", "replace"), True
    seconds = round(time.perf_counter() - t0, 2)
    data = None
    if result_file.is_file():
        try:
            data = json.loads(result_file.read_text(encoding="utf-8"))
        except ValueError:
            data = None
    return {"exitCode": code, "timedOut": timed_out, "seconds": seconds, "log": log, "data": data, "nonce": nonce}


def evaluate(suite, run):
    """-> (suite summary dict, [test failures], [coverage violations])"""
    name = suite["name"]
    failures, violations = [], []
    data = run["data"]
    if run["timedOut"]:
        failures.append(f"{name}: CHILD_TIMEOUT")
    if data is None or data.get("nonce") != run["nonce"] or data.get("suite") != name:
        failures.append(f"{name}: CHILD_NO_RESULT exit={run['exitCode']} (crash before writing results "
                        "or a result file not produced by this run)")
        records = []
    else:
        records = data["records"]
    by_id = {}
    for r in records:  # a failing subtest after a pass: keep the worst outcome per id
        prev = by_id.get(r["id"])
        rank = {"error": 4, "failed": 3, "unexpected_success": 3, "skipped": 1, "expected_failure": 1, "passed": 0}
        if prev is None or rank[r["outcome"]] > rank[prev["outcome"]]:
            by_id[r["id"]] = r
    counts = {k: 0 for k in ("passed", "failed", "error", "skipped", "expected_failure", "unexpected_success")}
    for r in by_id.values():
        counts[r["outcome"]] += 1
    bad = [r["id"] for r in by_id.values() if r["outcome"] in ("failed", "error", "unexpected_success")]
    failures += [f"{name}: {r} {by_id[r]['outcome'].upper()}" for r in sorted(bad)]
    if data is not None and run["exitCode"] not in (None, 0) and not bad:
        failures.append(f"{name}: CHILD_EXIT_{run['exitCode']} although no test failed (exit code kept)")
    if data is not None and run["exitCode"] == 0 and bad:
        failures.append(f"{name}: CHILD_EXIT_0_WITH_FAILURES")
    if data is not None:
        if not by_id:
            violations.append(f"{name}: NO_TESTS_RAN")
        elif counts["passed"] == 0:
            violations.append(f"{name}: ALL_SKIPPED_OR_NOT_PASSED")
        for tid in suite["requiredTests"]:
            got = by_id.get(tid)
            if got is None:
                violations.append(f"{name}: REQUIRED_TEST_NOT_RUN {tid}")
            elif got["outcome"] != "passed":
                violations.append(f"{name}: REQUIRED_TEST_{got['outcome'].upper()} {tid}")
        allowed = suite.get("allowedSkips", {})
        for r in by_id.values():
            if r["outcome"] in ("skipped", "expected_failure") and r["id"] not in allowed:
                violations.append(f"{name}: UNEXPECTED_{r['outcome'].upper()} {r['id']} ({r['message']})")
    summary = {"name": name, "start": suite["start"], "pattern": suite.get("pattern", "test*.py"),
               "childExitCode": run["exitCode"], "timedOut": run["timedOut"], "seconds": run["seconds"],
               "tests": len(by_id), **counts,
               "allowedSkipped": sum(1 for r in by_id.values() if r["outcome"] == "skipped"
                                     and r["id"] in suite.get("allowedSkips", {})),
               "requiredTests": len(suite["requiredTests"]),
               "requiredPassed": sum(1 for t in suite["requiredTests"]
                                     if by_id.get(t, {}).get("outcome") == "passed"),
               "records": sorted(by_id.values(), key=lambda r: r["id"])}
    summary["childProblems"] = [f for f in failures if f.split(": ", 1)[1].startswith("CHILD_")]
    return summary, failures, violations


def write_junit(path, suites, preflight_problems):
    root = ET.Element("testsuites", name="ai-required")
    if preflight_problems:
        ts = ET.SubElement(root, "testsuite", name="preflight", tests="1", failures="0", errors="1", skipped="0")
        tc = ET.SubElement(ts, "testcase", classname="ci.preflight", name="environment")
        ET.SubElement(tc, "error", message="preflight failed").text = "\n".join(preflight_problems)
    for s in suites:
        ts = ET.SubElement(root, "testsuite", name=s["name"], tests=str(s["tests"]),
                           failures=str(s["failed"] + s["unexpected_success"]), errors=str(s["error"]),
                           skipped=str(s["skipped"] + s["expected_failure"]), time=str(s["seconds"]))
        for r in s["records"]:
            cls, _, meth = r["id"].rpartition(".")
            tc = ET.SubElement(ts, "testcase", classname=cls, name=meth, time=str(r["seconds"]))
            if r["outcome"] in ("failed", "unexpected_success"):
                ET.SubElement(tc, "failure", message=r["outcome"]).text = r["message"] or ""
            elif r["outcome"] == "error":
                ET.SubElement(tc, "error", message="error").text = r["message"] or ""
            elif r["outcome"] in ("skipped", "expected_failure"):
                ET.SubElement(tc, "skipped", message=(r["message"] or "")[:500])
        if s["childProblems"]:  # crash/timeout/exit-code mismatch: visible in the JUnit report too
            ts.set("errors", str(s["error"] + 1))
            tc = ET.SubElement(ts, "testcase", classname=f"ci.child.{s['name']}", name="child_process")
            ET.SubElement(tc, "error", message="child process problem").text = "\n".join(s["childProblems"])
    ET.ElementTree(root).write(path, encoding="utf-8", xml_declaration=True)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--manifest", default=str(DEFAULT_MANIFEST))
    ap.add_argument("--out", default=None, help="report folder (default: a new temp folder)")
    ap.add_argument("--strict-env", action="store_true", help="CI: exact Python/pins, heavy packages absent")
    ap.add_argument("--only", action="append", default=[], help="run only these suites (local use; CI runs all)")
    ap.add_argument("--timeout", type=float, default=None, help="per-suite timeout seconds (default from manifest)")
    ap.add_argument("--child", help=argparse.SUPPRESS)
    ap.add_argument("--manifest-json", help=argparse.SUPPRESS)
    ap.add_argument("--nonce", help=argparse.SUPPRESS)
    ap.add_argument("--result-file", help=argparse.SUPPRESS)
    args = ap.parse_args(argv)

    if args.child:
        return run_child(json.loads(args.manifest_json), args.nonce, args.result_file)

    out = Path(args.out) if args.out else Path(tempfile.mkdtemp(prefix="ai-ci-report-"))
    out.mkdir(parents=True, exist_ok=True)
    for stale in ("summary.json", "junit.xml"):  # never leave an older report that could be read as this run
        (out / stale).unlink(missing_ok=True)
    started = datetime.now(timezone.utc).isoformat(timespec="seconds")
    summary = {"schema": SUMMARY_SCHEMA, "startedAt": started, "manifest": str(args.manifest),
               "strictEnv": args.strict_env, "commit": os.environ.get("CI_COMMIT_SHA"),
               "pipelineSource": os.environ.get("CI_PIPELINE_SOURCE"), "platform": platform.platform(),
               "preflight": {}, "suites": [], "failures": [], "violations": [], "exitCode": None}

    def finish(code, suites=(), preflight_problems=()):
        summary["exitCode"] = code
        summary["finishedAt"] = datetime.now(timezone.utc).isoformat(timespec="seconds")
        summary["result"] = {EXIT_OK: "PASSED", EXIT_TESTS: "TESTS_FAILED", EXIT_COVERAGE: "COVERAGE_VIOLATION",
                             EXIT_PREFLIGHT: "PREFLIGHT_FAILED", EXIT_USAGE: "INVALID_MANIFEST"}[code]
        (out / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
        write_junit(out / "junit.xml", list(suites), list(preflight_problems))
        print(f"[ai-ci] {summary['result']} exit={code} report={out}")
        for s in summary["suites"]:
            print(f"[ai-ci]  {s['name']}: tests={s['tests']} passed={s['passed']} failed={s['failed']} "
                  f"errors={s['error']} skipped={s['skipped']} (allowed {s['allowedSkipped']}) "
                  f"required={s['requiredPassed']}/{s['requiredTests']} exit={s['childExitCode']}")
        for line in summary["failures"] + summary["violations"]:
            print(f"[ai-ci]  ! {line}")
        return code

    try:
        manifest = load_manifest(args.manifest)
    except ManifestError as ex:
        summary["violations"].append(f"MANIFEST: {ex}")
        return finish(EXIT_USAGE)
    suites = [s for s in manifest["suites"] if not args.only or s["name"] in args.only]
    if args.only and len(suites) != len(set(args.only)):
        summary["violations"].append(f"MANIFEST: unknown suite in --only {args.only}")
        return finish(EXIT_USAGE)
    summary["partial"] = bool(args.only)

    problems, warnings, info = preflight(manifest, args.strict_env)
    summary["preflight"] = {"problems": problems, "warnings": warnings, **info}
    if problems:
        summary["failures"] += [f"PREFLIGHT: {p}" for p in problems]
        return finish(EXIT_PREFLIGHT, preflight_problems=problems)

    timeout = args.timeout or manifest.get("suiteTimeoutSeconds", 600)
    evaluated = []
    with tempfile.TemporaryDirectory(prefix="ai-ci-run-") as workdir:
        for suite in suites:
            run = run_suite(suite, workdir, timeout)
            s, f, v = evaluate(suite, run)
            if f or v:
                (out / f"{suite['name']}.log").write_text(run["log"][-200000:], encoding="utf-8")
            evaluated.append(s)
            summary["suites"].append({k: v for k, v in s.items() if k != "records"})
            summary["failures"] += f
            summary["violations"] += v
    summary["executedSuites"] = [s["name"] for s in evaluated]
    summary["totals"] = {k: sum(s[k] for s in evaluated) for k in
                         ("tests", "passed", "failed", "error", "skipped", "allowedSkipped")}
    summary["tests"] = {s["name"]: s["records"] for s in evaluated}
    code = EXIT_TESTS if summary["failures"] else EXIT_COVERAGE if summary["violations"] else EXIT_OK
    return finish(code, evaluated)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except SystemExit:
        raise
    except BaseException:  # an unexpected runner bug must not look like success
        traceback.print_exc()
        sys.exit(EXIT_TESTS)
