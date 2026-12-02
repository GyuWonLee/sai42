"""GitLab rules of this repository, checked statically (not GitLab CI Lint, not a real pipeline).

Event fixtures under ci/fixtures/events use real changed-file lists of backend merges (git diff of the merge's
first parent) and hand-written expectations. A naive "workflow only" config and a deploy rule without a path
condition must be caught.
"""
import copy
import json
import shutil
import subprocess
import sys
import tempfile
import tomllib
import unittest
from pathlib import Path

import yaml

from ci import gitlab_rules as gr

AI_LAB = Path(__file__).resolve().parents[2]
REPO = AI_LAB / "ci/fixtures/historical-ai-pipeline"
# Archived 190 proposal only: latest backend pipeline is deliberately not overwritten.
CHECKER = AI_LAB / "ci" / "gitlab_rules.py"
BASELINE = AI_LAB / "ci" / "fixtures" / "baseline-gitlab-ci.yml"
AI_JOB = "ai_required_checks"


def run_check(*args):
    proc = subprocess.run([sys.executable, "-B", str(CHECKER), "check", "--config", str(REPO / ".gitlab-ci.yml"), "--repo", str(REPO), *args], cwd=str(AI_LAB),
                          capture_output=True, timeout=120)
    return proc.returncode, proc.stdout.decode("utf-8", "replace") + proc.stderr.decode("utf-8", "replace")


class RepositoryRules(unittest.TestCase):
    def test_all_event_fixtures_match_and_backend_jobs_are_preserved(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "rules.json"
            code, log = run_check("--out", str(out), "--repo-files", str(AI_LAB / "ci/fixtures/repository-paths.json"))
            self.assertEqual(code, 0, log)
            report = json.loads(out.read_text(encoding="utf-8"))
        self.assertEqual(report["problems"], [])
        names = {e["name"] for e in report["events"]}
        for must in ("01_mr_ai_only", "02_mr_be_only", "03_mr_ai_and_be", "04_mr_ai_docs_only",
                     "06_mr_main_ci_config", "10_push_backend_be_only", "11_push_backend_ai_only",
                     "15_web_backend", "18_mr_unrelated_paths", "19_push_feature_branch_with_open_mr"):
            self.assertIn(must, names)
        ai_push = [e for e in report["events"] if e["name"] == "11_push_backend_ai_only"][0]
        self.assertEqual(ai_push["current"]["jobs"], [AI_JOB])  # AI-only merge into backend: no build, no deploy

    def test_fixture_file_lists_name_their_git_source(self):
        # Each list starts with the git command that produced it (reproducible against the backend history).
        for name in ("ai_runtime_only.txt", "be_es_89aaad3.txt", "infra_deploy_810c567.txt", "docs_b77f105.txt"):
            lines = (AI_LAB / "ci" / "fixtures" / "events" / name).read_text(encoding="utf-8").splitlines()
            self.assertRegex(lines[0], r"^# git diff --name-only [0-9a-f]{7}\^1 [0-9a-f]{7}")
            self.assertGreater(len([x for x in lines[1:] if x.strip()]), 0)

    def test_ai_path_lists_are_identical_in_workflow_and_job(self):
        main = yaml.safe_load((REPO / ".gitlab-ci.yml").read_text(encoding="utf-8"))
        ai = yaml.safe_load((REPO / ".gitlab" / "ci" / "ai.yml").read_text(encoding="utf-8"))
        wf = [r["changes"] for r in main["workflow"]["rules"] if "ai-lab/ci/**/*" in r.get("changes", [])]
        job = [r["changes"] for r in ai[AI_JOB]["rules"] if "changes" in r]
        self.assertEqual(len(wf), 2)
        self.assertEqual(len(job), 2)
        self.assertTrue(all(x == job[0] for x in wf + job))
        self.assertIn(".gitlab-ci.yml", job[0])
        self.assertIn(".gitlab/ci/ai.yml", job[0])
        self.assertIn("ai-lab/requirements/**/*", job[0])

    def test_ai_job_is_check_only_and_fits_the_runner(self):
        cfg = gr.load_config(REPO / ".gitlab-ci.yml", REPO)
        job = cfg["jobs"][AI_JOB]
        self.assertEqual(job["stage"], "test")
        self.assertEqual(job["needs"], [])
        self.assertNotIn("environment", job)
        self.assertNotIn("allow_failure", job)
        self.assertNotIn("resource_group", job)
        self.assertEqual(job["tags"], ["sai42-build"])
        runner = tomllib.loads((AI_LAB / "ci/fixtures/runner-config.toml.example").read_text(encoding="utf-8"))
        allowed = runner["runners"][0]["docker"]["allowed_images"]
        self.assertIn(job["image"], allowed)
        text = json.dumps(job)
        for forbidden in ("deploy-ci.sh", "ssh", "SAI42_CD", "torch", "docling", "huggingface.co"):
            self.assertNotIn(forbidden, text)
        self.assertEqual(job["cache"]["paths"], [".cache/ai-ci/"])
        self.assertEqual(job["artifacts"]["paths"], ["ai-ci-report/"])
        for line in job["before_script"] + job["script"]:  # an unquoted ": " turns a command into a mapping
            self.assertIsInstance(line, str, line)
        self.assertIn("--strict-env", " ".join(job["script"]))
        self.assertIn("--require-hashes", " ".join(job["before_script"]))
        self.assertIn("sha256sum -c", " ".join(job["before_script"]))

    def test_every_job_script_line_is_a_string(self):
        for name, job in gr.load_config(REPO / ".gitlab-ci.yml", REPO)["jobs"].items():
            for key in ("before_script", "script", "after_script"):
                for line in job.get(key, []):
                    self.assertIsInstance(line, str, f"{name}.{key}: {line}")

    def test_baseline_snapshot_is_the_base_commit_file(self):
        # git blob of fd2fefb:.gitlab-ci.yml (recorded in docs/ai/ci.md); the snapshot must stay byte-identical.
        import hashlib
        data = BASELINE.read_bytes().replace(b"\r\n", b"\n")
        blob = hashlib.sha1(b"blob %d\0" % len(data) + data).hexdigest()
        self.assertEqual(blob, "86942171c9d002b1bfac37b84746e69d526a120a")


class BrokenVariants(unittest.TestCase):
    """Configs that widen Java/deploy must fail the check (the check is not a copy of the config)."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="ai-ci-rules-")
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name)
        (self.repo / ".gitlab" / "ci").mkdir(parents=True)
        shutil.copyfile(REPO / ".gitlab" / "ci" / "ai.yml", self.repo / ".gitlab" / "ci" / "ai.yml")
        test_src = self.repo / "Backend_" / "sai42" / "src" / "test" / "java" / "ExampleTest.java"
        test_src.parent.mkdir(parents=True)
        test_src.write_text("class ExampleTest {}", encoding="utf-8")
        self.current = yaml.safe_load((REPO / ".gitlab-ci.yml").read_text(encoding="utf-8"))
        self.baseline = yaml.safe_load(BASELINE.read_text(encoding="utf-8"))

    def check(self, cfg):
        path = self.repo / ".gitlab-ci.yml"
        path.write_text(yaml.safe_dump(cfg, sort_keys=False), encoding="utf-8")
        return run_check("--config", str(path), "--repo", str(self.repo))

    def test_unchanged_dump_still_passes(self):
        code, log = self.check(copy.deepcopy(self.current))
        self.assertEqual(code, 0, log)

    def test_workflow_only_change_is_caught(self):
        cfg = copy.deepcopy(self.current)
        for job in ("test_backend", "package_backend", "validate_deploy_config", "deploy_backend"):
            cfg[job] = copy.deepcopy(self.baseline[job])  # Java jobs as before, only workflow widened
        code, log = self.check(cfg)
        self.assertEqual(code, 1, log)
        self.assertIn("01_mr_ai_only: backend job added where baseline had no pipeline", log)
        self.assertIn("11_push_backend_ai_only", log)

    def test_deploy_without_path_condition_is_caught(self):
        cfg = copy.deepcopy(self.current)
        cfg["deploy_backend"]["rules"] = copy.deepcopy(self.baseline["deploy_backend"]["rules"])
        code, log = self.check(cfg)
        self.assertEqual(code, 1, log)
        self.assertIn("11_push_backend_ai_only", log)
        self.assertIn("deploy_backend", log)

    def test_unmodelled_construct_is_invalid_not_guessed(self):
        path = self.repo / ".gitlab-ci.yml"
        path.write_text("job:\n  script: [true]\n  rules: !reference [.x, rules]\n", encoding="utf-8")
        code, log = run_check("--config", str(path), "--repo", str(self.repo))
        self.assertEqual(code, 4, log)


class Semantics(unittest.TestCase):
    """Documented GitLab behaviours the checker relies on (docs.gitlab.com/ci/yaml, rules:changes)."""

    def test_current_backend_pipeline_is_preserved_and_ai_is_connected(self):
        import hashlib
        current = AI_LAB.parent
        baseline = AI_LAB / 'ci/fixtures/backend-before-ai-346.yml'
        data = baseline.read_bytes().replace(b'\r\n', b'\n')
        self.assertEqual(hashlib.sha256(data).hexdigest(),
                         '5e34d9735173062095f65f9c31dbe27ff9f36291315e51e91a4739c47264ec1b')
        cfg = gr.load_config(current / '.gitlab-ci.yml', current)
        old = gr.load_config(baseline, current)
        self.assertIn(AI_JOB, cfg['jobs'])
        for name in ('test_backend', 'package_backend', 'validate_deploy_config', 'deploy_backend'):
            for key in ('script', 'services', 'variables', 'image', 'environment'):
                self.assertEqual(cfg['jobs'][name].get(key), old['jobs'][name].get(key), (name, key))
        files = ['Backend_/sai42/src/test/java/ExampleTest.java']
        for branch, tested in [('backend', False), ('dev', True)]:
            event = {'variables': {'CI_PIPELINE_SOURCE': 'push', 'CI_COMMIT_BRANCH': branch},
                     'changedFiles': ['Backend_/sai42/src/main/java/Example.java']}
            result = gr.evaluate(cfg, event, files)
            self.assertIn('package_backend', result['jobs'])
            self.assertEqual('test_backend' in result['jobs'], tested)
            self.assertEqual(result['jobs'], gr.evaluate(old, event, files)['jobs'])
        for source, branch in [('push', 'backend'), ('push', 'dev'), ('merge_request_event', 'backend')]:
            variables = {'CI_PIPELINE_SOURCE': source, 'CI_COMMIT_BRANCH': branch,
                         'CI_MERGE_REQUEST_TARGET_BRANCH_NAME': branch,
                         'CI_COMMIT_REF_PROTECTED': 'true', 'SAI42_CD_ENABLED': 'true'}
            event = {'variables': variables, 'changedFiles': ['ai-lab/notice_ai/example.py']}
            result = gr.evaluate(cfg, event, files)
            self.assertTrue(result['pipeline'], result)
            self.assertIn(AI_JOB, result['jobs'])
            self.assertNotIn('package_backend', result['jobs'])
            self.assertNotIn('deploy_backend', result['jobs'])
            self.assertEqual('deploy_ai' in result['jobs'], source == 'push' and branch == 'backend')

    def test_glob_pathname_and_recursive(self):
        self.assertTrue(gr.glob_match("ai-lab/notice_ai/**/*", "ai-lab/notice_ai/app.py"))
        self.assertTrue(gr.glob_match("ai-lab/notice_ai/**/*", "ai-lab/notice_ai/a/b/openapi.json"))
        self.assertFalse(gr.glob_match("ai-lab/notice_ai/**/*", "ai-lab/README.md"))
        self.assertFalse(gr.glob_match("infra/*.yml", "infra/ci/compose.yaml"))
        self.assertTrue(gr.glob_match("infra/**/*.yml", "infra/a.yml"))
        self.assertTrue(gr.glob_match("Backend_/sai42/src/**/resources/**/*", "Backend_/sai42/src/main/resources/x.sql"))
        self.assertTrue(gr.glob_match(".gitlab/ci/ai.yml", ".gitlab/ci/ai.yml"))

    def test_changes_true_without_push_event_or_new_branch(self):
        rule = {"if": '$CI_PIPELINE_SOURCE == "web"', "changes": ["nothing/**/*"]}
        ev = {"variables": {"CI_PIPELINE_SOURCE": "web"}, "changedFiles": []}
        self.assertTrue(gr.evaluate_rules([rule], ev, []))
        ev = {"variables": {"CI_PIPELINE_SOURCE": "push"}, "changedFiles": [], "newBranch": True}
        self.assertTrue(gr.evaluate_rules([{"changes": ["nothing/**/*"]}], ev, []))
        ev = {"variables": {"CI_PIPELINE_SOURCE": "push"}, "changedFiles": ["README.md"]}
        self.assertFalse(gr.evaluate_rules([{"changes": ["nothing/**/*"]}], ev, []))

    def test_if_expressions(self):
        v = {"CI_PIPELINE_SOURCE": "web", "CI_COMMIT_BRANCH": "infra"}
        self.assertTrue(gr.eval_if('$CI_PIPELINE_SOURCE == "web" && ($CI_COMMIT_BRANCH == "backend" || '
                                   '$CI_COMMIT_BRANCH == "infra")', v))
        self.assertFalse(gr.eval_if('$SAI42_CD_ENABLED == "true"', v))
        self.assertTrue(gr.eval_if('$UNSET != "x"', v))
        with self.assertRaises(gr.RulesError):
            gr.eval_if('$CI_COMMIT_BRANCH =~ /back/', v)

    def test_missing_required_need_fails_pipeline_creation(self):
        cfg = {"workflow": {}, "jobs": {"a": {"rules": [{"when": "never"}]}, "b": {"needs": ["a"]},
                                         "c": {"needs": [{"job": "a", "optional": True}]}}}
        got = gr.evaluate(cfg, {"variables": {}, "changedFiles": []}, [])
        self.assertFalse(got["pipeline"])
        self.assertIn("'b' job needs 'a' job", got["error"])


if __name__ == "__main__":
    unittest.main()
