"""The CI dependency set stays minimal and on the same versions as the API stack; the manifest matches the tests."""
import json
import re
import unittest
from pathlib import Path

AI_LAB = Path(__file__).resolve().parents[2]
REQ = AI_LAB / "requirements"
HEAVY = ("torch", "transformers", "tokenizers", "sentencepiece", "safetensors", "huggingface-hub", "docling",
         "docling-core", "python-hwpx", "python-docx", "paddleocr", "paddlepaddle", "easyocr", "rapidocr",
         "sentence-transformers", "numpy", "onnxruntime")


def pins(path):
    out = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        m = re.match(r"^([A-Za-z0-9_.\-]+)==([^\s;\\]+)", line.split("#", 1)[0].strip())
        if m:
            out[re.sub(r"[-_.]+", "-", m.group(1)).lower()] = m.group(2)
    return out


class Dependencies(unittest.TestCase):
    def test_ci_lock_is_hashed_and_has_no_model_or_ocr_packages(self):
        lock = pins(REQ / "ci.lock.txt")
        self.assertEqual(sorted(set(HEAVY) & set(lock)), [])
        blocks, current = {}, None  # requirement line, then its indented --hash lines
        for line in (REQ / "ci.lock.txt").read_text(encoding="utf-8").splitlines():
            m = re.match(r"^([A-Za-z0-9_.\-]+)==", line)
            if m:
                current = m.group(1)
                blocks[current] = 0
            elif current and line.strip().startswith("--hash=sha256:"):
                blocks[current] += 1
        self.assertEqual(len(blocks), len(lock))
        self.assertEqual([n for n, k in blocks.items() if k == 0], [])

    def test_ci_direct_pins_are_locked(self):
        direct, lock = pins(REQ / "ci.in"), pins(REQ / "ci.lock.txt")
        self.assertTrue(direct)
        for name, version in direct.items():
            self.assertEqual(lock.get(name), version, name)

    def test_shared_versions_equal_api_lock_and_api_tests(self):
        api = pins(REQ / "api.lock.txt")
        api.update(pins(REQ / "api-tests.in"))
        lock = pins(REQ / "ci.lock.txt")
        shared = sorted(set(api) & set(lock))
        self.assertGreaterEqual(len(shared), 15)
        diff = {n: (lock[n], api[n]) for n in shared if lock[n] != api[n]}
        self.assertEqual(diff, {})
        only_ci = sorted(set(lock) - set(api))
        self.assertTrue(set(only_ci) <= {"httpx2-jsfetch", "lxml", "pymupdf"}, only_ci)  # extras: platform marker


class Manifest(unittest.TestCase):
    def test_manifest_entries_name_existing_tests(self):
        import unittest as ut
        m = json.loads((AI_LAB / "ci" / "required_suites.json").read_text(encoding="utf-8"))
        self.assertEqual([s["name"] for s in m["suites"]],
                         ["parse_api", "evidence_api", "integration_api", "company_extraction", "rerank_evaluation",
                          "ci_contract", "ci_selftest", "integration_ocr_offline", "chat", "transmission_security", "be3_task_match"])
        ocr = next(s for s in m["suites"] if s["name"] == "integration_ocr_offline")
        self.assertEqual(ocr["allowedSkips"], {})  # model-free: every OCR test must really pass
        self.assertIn("rapidocr", m["preflight"]["absentInStrict"])
        self.assertFalse([t for s in m["suites"] for t in [*s["requiredTests"], *s["allowedSkips"]]
                          if ".ocr_live_check." in t])  # the real-model check stays an optional manual run

        def ids(suite):
            for t in suite:
                if isinstance(t, ut.TestSuite):
                    yield from ids(t)
                else:
                    yield t.id()

        for s in m["suites"]:
            found = set(ids(ut.TestLoader().discover(str(AI_LAB / s["start"]), pattern=s.get("pattern", "test*.py"),
                                                     top_level_dir=str(AI_LAB))))
            listed = set(s["requiredTests"]) | set(s["allowedSkips"])
            self.assertEqual(sorted(listed - found), [], s["name"])  # no stale entries
            self.assertEqual(sorted(found - listed), [], s["name"])  # every test is classified required/optional
            self.assertFalse(any(i.startswith("unittest.loader") for i in found), s["name"])


if __name__ == "__main__":
    unittest.main()
