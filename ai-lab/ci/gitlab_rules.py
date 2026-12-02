"""Static evaluation of this repository's GitLab CI rules for given events. NOT GitLab and NOT its lint.

  python -B ci/gitlab_rules.py check [--fixtures ci/fixtures/events] [--config .gitlab-ci.yml]
                                     [--baseline ci/fixtures/baseline-gitlab-ci.yml] [--out FILE]
  python -B ci/gitlab_rules.py eval --event EVENT.json [--config ...]

Implements only the subset this repository uses, following docs.gitlab.com/ci/yaml (checked 2026-11-02):
  * workflow:rules / job rules: first matching rule wins; `if` + `changes` + `exists` in one rule are ANDed;
    `when: never` excludes; no matching rule excludes; a job without rules is added.
  * `changes`: Ruby File.fnmatch with FNM_PATHNAME | FNM_DOTMATCH | FNM_EXTGLOB against the changed paths
    (MR = diff to target branch, push = diff to previous commit, given by the event fixture). For a new branch or
    a pipeline without a Git push event (web, schedule) `changes` is always true.
  * `exists`: true if any pattern matches a file of the checkout (OR).
  * `if`: $VAR, quoted strings, ==, !=, &&, ||, parentheses. Unset variables are null.
  * `include: local`, `extends` (deep merge, job keys win), YAML anchors within one file.
  * `needs`: a needed job that is not in the pipeline and not `optional: true` makes pipeline creation fail.
Anything else (e.g. `!reference`, `rules:changes:compare_to`, `=~`) raises an error instead of being guessed.
Real validation still needs GitLab's CI Lint / an actual MR pipeline on the runner.

check: every fixture's expected result for the current config (and the baseline config, if given) must match,
and for every fixture the Java/package/deploy jobs must equal the baseline's whenever the baseline created a
pipeline (existing backend behaviour preserved). Exit 0 ok, 1 mismatch, 4 invalid input.
"""
import argparse
import copy
import json
import os
import re
import sys
from pathlib import Path

import yaml

AI_LAB = Path(__file__).resolve().parents[1]
REPO = AI_LAB.parent
RESERVED = {"workflow", "stages", "include", "default", "variables", "image", "services", "cache", "before_script",
            "after_script", "spec"}
# Jobs whose behaviour must not change for events the baseline config already handled.
PRESERVED_JOBS = ("test_backend", "package_backend", "validate_deploy_config", "deploy_backend")


class RulesError(ValueError):
    pass


# ---- YAML loading ------------------------------------------------------------------------------------------------
class _Loader(yaml.SafeLoader):
    pass


def _unsupported_tag(loader, suffix, node):
    raise RulesError(f"unsupported YAML tag !{suffix} (not modelled by this checker)")


_Loader.add_multi_constructor("!", _unsupported_tag)


def _deep_merge(base, over):
    out = copy.deepcopy(base)
    for k, v in over.items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = _deep_merge(out[k], v)
        else:
            out[k] = copy.deepcopy(v)
    return out


def load_config(config_path, repo=REPO):
    config_path = Path(config_path)
    main = yaml.load(config_path.read_text(encoding="utf-8"), Loader=_Loader) or {}
    merged = {}
    inc = main.get("include", [])
    for item in inc if isinstance(inc, list) else [inc]:
        if isinstance(item, str):
            item = {"local": item}
        if set(item) != {"local"}:
            raise RulesError(f"only include:local is modelled, got {item}")
        path = Path(repo) / item["local"].lstrip("/")
        part = yaml.load(path.read_text(encoding="utf-8"), Loader=_Loader) or {}
        if "include" in part:
            raise RulesError("nested include is not modelled")
        merged = _deep_merge(merged, part)
    merged = _deep_merge(merged, {k: v for k, v in main.items() if k != "include"})
    jobs = {}
    for name, body in merged.items():
        if name in RESERVED or name.startswith(".") or not isinstance(body, dict):
            continue
        jobs[name] = _resolve_extends(name, merged, ())
    return {"workflow": merged.get("workflow", {}), "jobs": jobs}


def _resolve_extends(name, merged, seen):
    if name in seen:
        raise RulesError(f"extends cycle at {name}")
    body = merged[name]
    ext = body.get("extends", [])
    base = {}
    for parent in [ext] if isinstance(ext, str) else ext:
        if parent not in merged:
            raise RulesError(f"{name} extends unknown {parent}")
        base = _deep_merge(base, _resolve_extends(parent, merged, seen + (name,)))
    return _deep_merge(base, {k: v for k, v in body.items() if k != "extends"})


# ---- `if` expressions --------------------------------------------------------------------------------------------
_TOKEN = re.compile(r"""\s*(?:(\$[A-Za-z_][A-Za-z0-9_]*)|"([^"]*)"|'([^']*)'|(==|!=|&&|\|\||\(|\)|=~|!~)|(null)|(\S))""")


def _tokens(expr):
    out, pos = [], 0
    while pos < len(expr):
        m = _TOKEN.match(expr, pos)
        if not m or m.end() == pos:
            break
        pos = m.end()
        var, dq, sq, op, null, other = m.groups()
        if other:
            raise RulesError(f"unsupported token {other!r} in {expr!r}")
        if op in ("=~", "!~"):
            raise RulesError(f"regex match is not modelled: {expr!r}")
        out.append(("var", var[1:]) if var else ("str", dq if dq is not None else sq) if (dq is not None or
                   sq is not None) else ("null", None) if null else ("op", op))
    return out


def eval_if(expr, variables):
    toks = _tokens(expr)
    pos = [0]

    def peek():
        return toks[pos[0]] if pos[0] < len(toks) else (None, None)

    def take():
        pos[0] += 1
        return toks[pos[0] - 1]

    def value(tok):
        kind, v = tok
        return variables.get(v) if kind == "var" else v

    def primary():
        kind, v = peek()
        if (kind, v) == ("op", "("):
            take()
            r = disj()
            if take() != ("op", ")"):
                raise RulesError(f"missing ) in {expr!r}")
            return r
        left = take()
        if left[0] not in ("var", "str", "null"):
            raise RulesError(f"unexpected {left} in {expr!r}")
        if peek() in (("op", "=="), ("op", "!=")):
            op = take()[1]
            right = take()
            eq = value(left) == value(right)
            return eq if op == "==" else not eq
        return bool(value(left))  # bare $VAR: set and non-empty

    def conj():
        r = primary()
        while peek() == ("op", "&&"):
            take()
            r = primary() and r
        return r

    def disj():
        r = conj()
        while peek() == ("op", "||"):
            take()
            r = conj() or r
        return r

    result = disj()
    if pos[0] != len(toks):
        raise RulesError(f"trailing tokens in {expr!r}")
    return result


# ---- globbing (Ruby File.fnmatch, FNM_PATHNAME | FNM_DOTMATCH | FNM_EXTGLOB) -------------------------------------
def _glob_regex(pattern):
    i, out = 0, ""
    while i < len(pattern):
        c = pattern[i]
        if pattern.startswith("**/", i):
            out += r"(?:[^/]*/)*"  # zero or more directories
            i += 3
            continue
        if c == "*":
            out += r"[^/]*"
        elif c == "?":
            out += r"[^/]"
        elif c == "{":
            end = pattern.index("}", i)
            out += "(?:" + "|".join(re.escape(p) for p in pattern[i + 1:end].split(",")) + ")"
            i = end
        elif c == "[":
            end = pattern.index("]", i)
            out += pattern[i:end + 1].replace("[!", "[^")
            i = end
        else:
            out += re.escape(c)
        i += 1
    return re.compile(out + r"\Z")


def glob_match(pattern, path):
    return bool(_glob_regex(pattern).match(path))


# ---- rules -------------------------------------------------------------------------------------------------------
def _patterns(value):
    if isinstance(value, dict):
        if set(value) - {"paths"}:
            raise RulesError(f"only changes/exists paths are modelled, got {sorted(value)}")
        value = value["paths"]
    return list(value)


def _rule_matches(rule, event, repo_files):
    unknown = set(rule) - {"if", "changes", "exists", "when", "allow_failure", "variables"}
    if unknown:
        raise RulesError(f"rule keys not modelled: {sorted(unknown)}")
    if "if" in rule and not eval_if(rule["if"], event["variables"]):
        return False
    if "changes" in rule:
        no_push = event["variables"].get("CI_PIPELINE_SOURCE") not in ("push", "merge_request_event")
        if not (no_push or event.get("newBranch")):
            pats = _patterns(rule["changes"])
            if not any(glob_match(p, f) for p in pats for f in event["changedFiles"]):
                return False
    if "exists" in rule:
        pats = _patterns(rule["exists"])
        if not any(glob_match(p, f) for p in pats for f in repo_files):
            return False
    return True


def evaluate_rules(rules, event, repo_files):
    """-> True (added) / False (not added)."""
    if rules is None:
        return True
    for rule in rules:
        if _rule_matches(rule, event, repo_files):
            return rule.get("when", "on_success") != "never"
    return False


def evaluate(config, event, repo_files):
    wf = config["workflow"].get("rules")
    if not evaluate_rules(wf, event, repo_files):
        return {"pipeline": False, "error": None, "jobs": [], "needs": {}}
    jobs = sorted(n for n, j in config["jobs"].items() if evaluate_rules(j.get("rules"), event, repo_files))
    needs, errors = {}, []
    for name in jobs:
        lst = []
        for n in config["jobs"][name].get("needs", []) or []:
            job, optional = (n, False) if isinstance(n, str) else (n["job"], bool(n.get("optional", False)))
            if job in jobs:
                lst.append(job)
            elif not optional:
                errors.append(f"'{name}' job needs '{job}' job, but '{job}' is not in any previous stage")
        needs[name] = lst
    if not jobs:
        return {"pipeline": False, "error": "NO_JOBS", "jobs": [], "needs": {}}
    if errors:
        return {"pipeline": False, "error": "; ".join(errors), "jobs": jobs, "needs": needs}
    return {"pipeline": True, "error": None, "jobs": jobs, "needs": needs}


def repo_file_list(repo=REPO):
    out = []
    for root, dirs, files in os.walk(repo):
        dirs[:] = [d for d in dirs if d not in (".git", ".cache", "node_modules") and not d.startswith(".venv")]
        rel = Path(root).relative_to(repo).as_posix()
        out += [f if rel == "." else f"{rel}/{f}" for f in files]
    return out


# ---- fixtures ----------------------------------------------------------------------------------------------------
def load_event(path):
    path = Path(path)
    ev = json.loads(path.read_text(encoding="utf-8"))
    for key in ("name", "variables", "expected"):
        if key not in ev:
            raise RulesError(f"{path.name}: missing {key}")
    files = list(ev.get("changedFiles", []))
    sources = ev.get("changedFilesFrom", [])
    for name in [sources] if isinstance(sources, str) else sources:
        files += [line.strip() for line in (path.parent / name).read_text(encoding="utf-8")
                  .splitlines() if line.strip() and not line.startswith("#")]
    src = ev["variables"].get("CI_PIPELINE_SOURCE")
    if src in ("push", "merge_request_event") and not files and not ev.get("newBranch"):
        raise RulesError(f"{path.name}: push/MR event without changed files")
    ev["changedFiles"] = files
    return ev


def check(fixtures_dir, config_path, baseline_path, repo=REPO, repo_files=None):
    current = load_config(config_path, repo)
    baseline = load_config(baseline_path, repo) if baseline_path else None
    files = json.loads(Path(repo_files).read_text(encoding="utf-8"))["paths"] if repo_files else repo_file_list(repo)
    rows, problems = [], []
    events = sorted(Path(fixtures_dir).glob("*.json"))
    if not events:
        raise RulesError("no event fixtures")
    for p in events:
        ev = load_event(p)
        got = evaluate(current, ev, files)
        row = {"name": ev["name"], "description": ev.get("description"), "source": ev.get("source"),
               "changedFileCount": len(ev["changedFiles"]), "current": got}
        exp = ev["expected"]["current"]
        if (got["pipeline"], got["jobs"]) != (exp["pipeline"], sorted(exp["jobs"])):
            problems.append(f"{ev['name']}: current expected pipeline={exp['pipeline']} jobs={sorted(exp['jobs'])}"
                            f" got pipeline={got['pipeline']} jobs={got['jobs']} error={got['error']}")
        if got["error"] and got["error"] != "NO_JOBS":
            problems.append(f"{ev['name']}: current config would fail to create the pipeline: {got['error']}")
        if baseline is not None:
            base = evaluate(baseline, ev, files)
            row["baseline"] = base
            bexp = ev["expected"].get("baseline")
            if bexp is not None and (base["pipeline"], base["jobs"]) != (bexp["pipeline"], sorted(bexp["jobs"])):
                problems.append(f"{ev['name']}: baseline expected pipeline={bexp['pipeline']} "
                                f"jobs={sorted(bexp['jobs'])} got pipeline={base['pipeline']} jobs={base['jobs']}")
            if base["pipeline"]:
                keep_b = [j for j in base["jobs"] if j in PRESERVED_JOBS]
                keep_c = [j for j in got["jobs"] if j in PRESERVED_JOBS]
                if keep_b != keep_c or not got["pipeline"]:
                    problems.append(f"{ev['name']}: backend jobs changed baseline={keep_b} current={keep_c}")
                for j in keep_b:
                    if base["needs"].get(j) != got["needs"].get(j):
                        problems.append(f"{ev['name']}: needs of {j} changed {base['needs'].get(j)} -> "
                                        f"{got['needs'].get(j)}")
            elif any(j in PRESERVED_JOBS for j in got["jobs"]):
                problems.append(f"{ev['name']}: backend job added where baseline had no pipeline: {got['jobs']}")
        rows.append(row)
    return rows, problems


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("check")
    c.add_argument("--fixtures", default=str(AI_LAB / "ci" / "fixtures" / "events"))
    c.add_argument("--config", default=str(REPO / ".gitlab-ci.yml"))
    c.add_argument("--baseline", default=str(AI_LAB / "ci" / "fixtures" / "baseline-gitlab-ci.yml"))
    c.add_argument("--repo", default=str(REPO))
    c.add_argument("--out")
    c.add_argument("--repo-files", help="Explicit repository path inventory for source-free static fixtures")
    e = sub.add_parser("eval")
    e.add_argument("--event", required=True)
    e.add_argument("--config", default=str(REPO / ".gitlab-ci.yml"))
    e.add_argument("--repo", default=str(REPO))
    args = ap.parse_args(argv)
    try:
        if args.cmd == "eval":
            ev = load_event(args.event)
            print(json.dumps(evaluate(load_config(args.config, args.repo), ev, repo_file_list(args.repo)), indent=2))
            return 0
        rows, problems = check(args.fixtures, args.config, args.baseline or None, args.repo, args.repo_files)
    except (RulesError, OSError, yaml.YAMLError, KeyError, ValueError) as ex:
        print(f"[gitlab-rules] INVALID {type(ex).__name__}: {ex}", file=sys.stderr)
        return 4
    report = {"schema": "ai-ci-rules-check-1", "note": "static evaluation, not GitLab CI Lint or a real pipeline",
              "events": rows, "problems": problems}
    if args.out:
        Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    for r in rows:
        base = r.get("baseline")
        print(f"[gitlab-rules] {r['name']}: current={r['current']['jobs'] if r['current']['pipeline'] else '-'}"
              + (f" baseline={base['jobs'] if base['pipeline'] else '-'}" if base else ""))
    for p in problems:
        print(f"[gitlab-rules] ! {p}")
    print(f"[gitlab-rules] {'OK' if not problems else 'MISMATCH'} events={len(rows)} problems={len(problems)}")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
