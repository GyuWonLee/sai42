"""The required-suite runner must turn every bad case into a failing exit code and a readable report.

Each case runs the real CLI (``ci/run_required.py``) in a subprocess against small modules under
``fixtures/runner`` (named case_*.py, so normal discovery never picks them up) and checks exit code, summary.json
and junit.xml. Nothing here reuses the runner's own evaluation code to compute the expectation.
"""
import json
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

AI_LAB = Path(__file__).resolve().parents[2]
RUNNER = AI_LAB / "ci" / "run_required.py"
FIX = "ci/tests/fixtures/runner"
P = "ci.tests.fixtures.runner"


def suite(name, pattern, required, allowed=None, **extra):
    return dict({"name": name, "start": FIX, "pattern": pattern, "requiredTests": required,
                 "allowedSkips": allowed or {}}, **extra)


PASS_SUITE = suite("pass", "case_pass.py", [f"{P}.case_pass.Pass.test_a", f"{P}.case_pass.Pass.test_b"],
                   {f"{P}.case_pass.Pass.test_optional": "optional sample"})


class RunnerCli(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="ai-ci-selftest-")
        self.root = Path(self.tmp.name)
        self.addCleanup(self.tmp.cleanup)

    def run_cli(self, suites, *args, preflight=None, raw=None, timeout=120):
        manifest = self.root / "manifest.json"
        body = raw if raw is not None else {"schema": "ai-ci-required-1", "preflight": preflight or {},
                                             "suites": suites}
        manifest.write_text(json.dumps(body), encoding="utf-8")
        out = self.root / "report"
        proc = subprocess.run([sys.executable, "-B", str(RUNNER), "--manifest", str(manifest), "--out", str(out),
                               *args], cwd=str(AI_LAB), capture_output=True, timeout=timeout)
        summary = json.loads((out / "summary.json").read_text(encoding="utf-8"))
        junit = ET.parse(out / "junit.xml").getroot()
        return proc.returncode, summary, junit, proc.stdout.decode("utf-8", "replace")

    def problems(self, summary):
        return "\n".join(summary["failures"] + summary["violations"])

    def test_all_required_pass_with_allowed_skip_is_0(self):
        code, s, junit, _ = self.run_cli([PASS_SUITE])
        self.assertEqual(code, 0, self.problems(s))
        self.assertEqual(s["result"], "PASSED")
        self.assertEqual((s["suites"][0]["tests"], s["suites"][0]["passed"], s["suites"][0]["allowedSkipped"]),
                         (3, 2, 1))
        self.assertEqual(s["executedSuites"], ["pass"])
        ts = junit.find("testsuite")
        self.assertEqual((ts.get("name"), ts.get("tests"), ts.get("skipped"), ts.get("failures")),
                         ("pass", "3", "1", "0"))

    def test_failing_test_is_1_and_reported(self):
        code, s, junit, _ = self.run_cli([suite("fail", "case_fail.py", [f"{P}.case_fail.Fail.test_good"])])
        self.assertEqual(code, 1)
        self.assertIn("test_bad FAILED", self.problems(s))
        self.assertEqual(s["suites"][0]["childExitCode"], 1)
        self.assertEqual(len(junit.findall(".//failure")), 1)

    def test_all_skipped_suite_is_2(self):
        code, s, _, _ = self.run_cli([suite("skip", "case_allskip.py", [f"{P}.case_allskip.AllSkip.test_one"])])
        self.assertEqual(code, 2)
        self.assertIn("ALL_SKIPPED", self.problems(s))
        self.assertIn("REQUIRED_TEST_SKIPPED", self.problems(s))

    def test_required_test_not_run_is_2(self):
        required = PASS_SUITE["requiredTests"] + [f"{P}.case_pass.Pass.test_removed"]
        code, s, _, _ = self.run_cli([dict(PASS_SUITE, requiredTests=required)])
        self.assertEqual(code, 2)
        self.assertIn("REQUIRED_TEST_NOT_RUN ci.tests.fixtures.runner.case_pass.Pass.test_removed", self.problems(s))

    def test_skip_not_listed_is_2(self):
        code, s, _, _ = self.run_cli([dict(PASS_SUITE, allowedSkips={})])
        self.assertEqual(code, 2)
        self.assertIn("UNEXPECTED_SKIPPED ci.tests.fixtures.runner.case_pass.Pass.test_optional", self.problems(s))

    def test_child_crash_keeps_exit_code_and_fails(self):
        code, s, junit, _ = self.run_cli([PASS_SUITE, suite("crash", "case_crash.py",
                                                            [f"{P}.case_crash.Crash.test_kills_process"])])
        self.assertEqual(code, 1)
        crash = [x for x in s["suites"] if x["name"] == "crash"][0]
        self.assertEqual(crash["childExitCode"], 7)
        self.assertIn("crash: CHILD_NO_RESULT exit=7", self.problems(s))
        self.assertEqual(s["executedSuites"], ["pass", "crash"])
        self.assertTrue(any(tc.get("name") == "child_process" for tc in junit.iter("testcase")))

    def test_missing_package_in_test_module_is_an_error_not_a_skip(self):
        code, s, _, _ = self.run_cli([suite("imp", "case_import_error.py",
                                            [f"{P}.case_import_error.NeverLoaded.test_x"])])
        self.assertEqual(code, 1)
        self.assertIn("ERROR", self.problems(s))
        self.assertIn("REQUIRED_TEST_NOT_RUN", self.problems(s))

    def test_module_level_skip_for_missing_package_is_2(self):
        code, s, _, _ = self.run_cli([suite("modskip", "case_module_skip.py",
                                            [f"{P}.case_module_skip.NeverLoaded.test_x"])])
        self.assertEqual(code, 2)
        self.assertIn("UNEXPECTED_SKIPPED", self.problems(s))
        self.assertIn("REQUIRED_TEST_NOT_RUN", self.problems(s))

    def test_preflight_missing_package_is_3_and_runs_nothing(self):
        code, s, junit, _ = self.run_cli([PASS_SUITE], preflight={"extraPins": {"definitely-not-installed-ai-ci": "1.0"}})
        self.assertEqual(code, 3)
        self.assertIn("PACKAGE_MISSING definitely-not-installed-ai-ci==1.0", self.problems(s))
        self.assertEqual(s["suites"], [])
        self.assertEqual(junit.find("testsuite").get("name"), "preflight")

    def test_preflight_import_failure_is_3(self):
        code, s, _, _ = self.run_cli([PASS_SUITE], preflight={"importModules": ["definitely_missing_module_for_ai_ci"]})
        self.assertEqual(code, 3)
        self.assertIn("IMPORT_FAILED definitely_missing_module_for_ai_ci", self.problems(s))

    def test_strict_env_rejects_present_heavy_module_and_wrong_python(self):
        pre = {"absentInStrict": ["json"], "python": "2.7"}
        code, s, _, _ = self.run_cli([PASS_SUITE], "--strict-env", preflight=pre)
        self.assertEqual(code, 3)
        self.assertIn("HEAVY_MODULES_PRESENT", self.problems(s))
        self.assertIn("PYTHON_VERSION", self.problems(s))
        code, s, _, _ = self.run_cli([PASS_SUITE], preflight=pre)  # local run: warnings only
        self.assertEqual(code, 0, self.problems(s))
        self.assertTrue(s["preflight"]["warnings"])

    def test_invalid_manifests_are_4(self):
        bad = [{"schema": "ai-ci-required-1", "suites": []},
               {"schema": "other", "suites": [PASS_SUITE]},
               {"schema": "ai-ci-required-1", "suites": [dict(PASS_SUITE, requiredTests=[])]},
               {"schema": "ai-ci-required-1", "suites": [dict(PASS_SUITE, allowedSkips={"x": ""})]},
               {"schema": "ai-ci-required-1", "suites": [dict(PASS_SUITE, start="ci/no-such-folder")]}]
        for raw in bad:
            code, s, _, _ = self.run_cli(None, raw=raw)
            self.assertEqual(code, 4, raw)
            self.assertEqual(s["result"], "INVALID_MANIFEST")

    def test_stale_passing_report_is_replaced(self):
        out = self.root / "report"
        out.mkdir()
        (out / "summary.json").write_text(json.dumps({"result": "PASSED", "exitCode": 0}), encoding="utf-8")
        code, s, _, _ = self.run_cli([suite("fail", "case_fail.py", [f"{P}.case_fail.Fail.test_good"])])
        self.assertEqual((code, s["exitCode"], s["result"]), (1, 1, "TESTS_FAILED"))

    def test_timeout_is_1(self):
        code, s, _, _ = self.run_cli([suite("slow", "case_slow.py", [f"{P}.case_slow.Slow.test_hangs"])],
                                     "--timeout", "3")
        self.assertEqual(code, 1)
        self.assertIn("CHILD_TIMEOUT", self.problems(s))


if __name__ == "__main__":
    unittest.main()
