"""HWP OSS converter fallback (hwplib/hwp2hwpx). Synthetic only: no Java, jar or source documents needed."""
import os
from pathlib import Path
import sys
import tempfile
import unittest

from notice_ai.integration_api import hwp_oss
from notice_ai.integration_api.hwp_oss import OssHwpStep, with_fallback, SDK_INFRA_FAILURES
from notice_ai.integration_api.hwp_sdk import SdkFailure, sha256
from notice_ai.integration_api.parsing.document import not_parsed, FAILED
from notice_ai.integration_api.tests.test_hwp_sdk import kw, hwpx, parsed

CHILD = '''import sys, zipfile
mode, out = sys.argv[1], sys.argv[3]
if mode != "ok": sys.exit(int(mode))
with zipfile.ZipFile(out, "w") as z:
    z.writestr("mimetype", "application/hwp+zip")
    z.writestr("Contents/content.hpf", "<package/>")
    z.writestr("Contents/section0.xml", '<section><fieldBegin id="1"/><fieldEnd beginIDRef="1"/></section>')
'''


def reason(doc):
    return doc["coverage"]["reasons"][0]["code"]


class FakeParser:
    timeout = 60

    def __init__(self):
        self.calls = []

    def __call__(self, path, **kw_):
        self.calls.append((Path(path), kw_))
        assert kw_["declared_format"] == "HWPX"
        return parsed({k: v for k, v in kw_.items() if k not in ("checkpoint", "clock", "deadline")})


class StubOss(OssHwpStep):
    mode = "ok"

    def command(self, src, out):
        return [sys.executable, "-B", str(self.fixture), self.mode, str(src), str(out)]


class StubSdk:
    def __init__(self, ready=True, code=None):
        self.enabled, self.ready, self.code, self.calls = True, ready, code, 0

    def readiness(self):
        return {"state": "READY" if self.ready else "UNAVAILABLE",
                "reason": None if self.ready else "SDK_REMOTE_WORKER_UNAVAILABLE"}

    def __call__(self, path, **kw_):
        self.calls += 1
        args = {k: v for k, v in kw_.items() if k not in ("checkpoint", "clock", "deadline")}
        meta = dict(args, declared="HWP", declared_normalized="HWP", detected="HWP", parser_version=None,
                    parser_libraries={})
        code = self.code if self.ready else "SDK_REMOTE_WORKER_UNAVAILABLE"
        if code is None:
            doc = parsed(args)
            doc["extensions"]["parseApi"]["conversion"] = {"engine": "Hancom HwpSDK"}
            return doc
        return not_parsed(meta, FAILED, code, "synthetic sdk failure")


class Oss(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="hwp-oss-")
        root = Path(self.tmp.name)
        self.fixture = root / "fake-java.py"
        self.fixture.write_text(CHILD, encoding="utf-8")
        self.jar = root / "sai42-hwp2hwpx.jar"
        self.jar.write_bytes(b"synthetic jar")
        self.src = root / "input.hwp"
        self.src.write_bytes(bytes.fromhex("d0cf11e0a1b11ae1") + b"synthetic container")
        self.parser = FakeParser()
        self.oss = StubOss(self.parser, java=sys.executable, jar=str(self.jar), jar_sha256=sha256(self.jar),
                           work_root=str(root))
        self.oss.fixture = self.fixture
        self.root = root

    def tearDown(self):
        self.tmp.cleanup()

    def test_converts_parses_and_keeps_original_identity(self):
        doc = self.oss(self.src, **kw(self.src))
        self.assertEqual(doc["documentStatus"], "PARSED")
        self.assertEqual(doc["fileSha256"], sha256(self.src))
        conv = doc["extensions"]["parseApi"]["conversion"]
        self.assertEqual((conv["engine"], conv["adapterVersion"], conv["derivedFormat"]),
                         (hwp_oss.ENGINE, hwp_oss.ADAPTER_VERSION, "HWPX"))
        self.assertNotIn("preview", conv)
        self.assertEqual(doc["extensions"]["parseApi"]["format"]["declared"], "HWP")
        self.assertIn("HWP_DERIVED_COORDINATES", [w["code"] for w in doc["warnings"]])
        self.assertTrue(doc["versions"]["pipelineVersion"].endswith("+" + hwp_oss.ADAPTER_VERSION))
        self.assertFalse([p for p in self.root.iterdir() if p.name.startswith("hwp-oss-")])  # workspace removed

    def test_exit_codes_and_missing_or_unpinned_jar(self):
        for mode, code in (("20", "HWP_OSS_READ_FAILED"), ("21", "HWP_OSS_CONVERT_FAILED"), ("22", "HWP_OSS_WRITE_FAILED")):
            self.oss.mode = mode
            with self.assertRaises(SdkFailure) as ctx:
                self.oss(self.src, **kw(self.src))
            self.assertEqual(ctx.exception.code, code)
        self.assertEqual(OssHwpStep(self.parser, java=sys.executable, jar=str(self.root / "none.jar")).readiness()["reason"],
                         "HWP_OSS_NOT_INSTALLED")
        self.assertEqual(OssHwpStep(self.parser, java=sys.executable, jar=str(self.jar), jar_sha256="0" * 64).readiness()["reason"],
                         "HWP_OSS_JAR_PIN_MISMATCH")

    # ---- default: SDK first (preview PDF stays), HWPX kept alongside ----
    def test_default_is_sdk_first_and_switch_is_off(self):
        import os
        from unittest.mock import patch
        with patch.dict(os.environ, {"NOTICE_AI_HWP_OSS_FIRST": ""}):
            self.assertFalse(hwp_oss.oss_first_enabled())
            sdk = StubSdk(ready=True)
            doc = with_fallback(sdk, self.oss)(self.src, **kw(self.src))
        self.assertEqual(doc["extensions"]["parseApi"]["conversion"]["engine"], "Hancom HwpSDK")
        self.assertEqual((sdk.calls, self.parser.calls), (1, []))  # converter made HWPX only, did not parse
        with patch.dict(os.environ, {"NOTICE_AI_HWP_OSS_FIRST": "true"}):
            self.assertTrue(hwp_oss.oss_first_enabled())

    def test_sdk_first_keeps_hwpx_and_serves_it(self):
        results = self.root / "results"
        self.oss.artifact_dir = results
        args = kw(self.src)
        doc = with_fallback(StubSdk(ready=True), self.oss, oss_first=False)(self.src, **args)
        kept = doc["extensions"]["parseApi"]["hwpOss"]
        self.assertEqual(kept["status"], "KEPT")
        path = results / (args["parse_result_id"] + ".hwpx")
        self.assertEqual(kept["derivedArtifact"]["sha256"], sha256(path))
        response = hwp_oss.derived_hwpx_response({"parsedDocument": doc}, results, args["parse_result_id"])
        self.assertEqual((response.body, response.headers["X-Source-Sha256"]), (path.read_bytes(), sha256(self.src)))

    def test_sdk_first_converter_failure_never_breaks_the_sdk_result(self):
        self.oss.artifact_dir = self.root / "results"
        self.oss.mode = "21"
        doc = with_fallback(StubSdk(ready=True), self.oss, oss_first=False)(self.src, **kw(self.src))
        self.assertEqual(doc["documentStatus"], "PARSED")
        self.assertEqual(doc["extensions"]["parseApi"]["hwpOss"], {"status": "FAILED", "code": "HWP_OSS_CONVERT_FAILED"})
        self.assert_api(lambda: hwp_oss.derived_hwpx_response({"parsedDocument": doc}, self.root, "prs-" + "0" * 32),
                        "HWP_OSS_CONVERT_FAILED")

    def test_sdk_first_converter_on_worker_problems(self):
        for sdk in (StubSdk(ready=False), StubSdk(ready=True, code="SDK_TIMEOUT"), StubSdk(ready=True, code="SDK_QUEUE_TIMEOUT")):
            doc = with_fallback(sdk, self.oss, oss_first=False)(self.src, **kw(self.src))
            self.assertEqual(doc["extensions"]["parseApi"]["conversion"]["engine"], hwp_oss.ENGINE)
        self.assertIn("SDK_REMOTE_WORKER_UNAVAILABLE", SDK_INFRA_FAILURES)

    def test_sdk_first_document_failures_do_not_switch(self):
        doc = with_fallback(StubSdk(ready=True, code="HWP_DAMAGED_CONTAINER"), self.oss, oss_first=False)(self.src, **kw(self.src))
        self.assertEqual(reason(doc), "HWP_DAMAGED_CONTAINER")
        self.assertNotIn("hwpOss", doc["extensions"]["parseApi"])
        self.oss.mode = "21"
        doc = with_fallback(StubSdk(ready=False), self.oss, oss_first=False)(self.src, **kw(self.src))
        self.assertEqual(reason(doc), "SDK_REMOTE_WORKER_UNAVAILABLE")
        self.assertEqual(doc["extensions"]["parseApi"]["hwpOss"]["code"], "HWP_OSS_CONVERT_FAILED")

    # ---- switch: converter first ----
    def test_oss_first_even_while_worker_ready(self):
        for sdk in (StubSdk(ready=True), StubSdk(ready=False), StubSdk(ready=True, code="SDK_TIMEOUT")):
            doc = with_fallback(sdk, self.oss, oss_first=True)(self.src, **kw(self.src))
            self.assertEqual(doc["extensions"]["parseApi"]["conversion"]["engine"], hwp_oss.ENGINE)
            self.assertEqual(sdk.calls, 0)
            self.assertNotIn("hwpOss", doc["extensions"]["parseApi"])
            # BE3 document port: the parse result keeps the original format, never HWPX
            self.assertEqual(doc["extensions"]["parseApi"]["format"],
                             {"declared": "HWP", "declaredNormalized": "HWP", "detected": "HWP"})

    def test_other_formats_and_v3_do_not_use_the_converter(self):
        args = dict(kw(self.src), declared_format="OTHER")
        for first in (True, False):
            doc = with_fallback(StubSdk(ready=False), self.oss, oss_first=first)(self.src, **args)
            self.assertEqual(reason(doc), "SDK_REMOTE_WORKER_UNAVAILABLE")
            self.assertNotIn("hwpOss", doc["extensions"]["parseApi"])
        self.assertEqual(self.parser.calls, [])

    def test_oss_first_failure_uses_sdk_and_records_the_cause(self):
        self.oss.mode = "21"
        doc = with_fallback(StubSdk(ready=True), self.oss, oss_first=True)(self.src, **kw(self.src))
        self.assertEqual(doc["extensions"]["parseApi"]["conversion"]["engine"], "Hancom HwpSDK")
        self.assertEqual(doc["extensions"]["parseApi"]["hwpOss"], {"status": "FAILED", "code": "HWP_OSS_CONVERT_FAILED"})
        doc = with_fallback(StubSdk(ready=True, code="HWP_DAMAGED_CONTAINER"), self.oss, oss_first=True)(self.src, **kw(self.src))
        self.assertEqual(reason(doc), "HWP_DAMAGED_CONTAINER")

    def test_oss_first_not_installed_falls_back_to_sdk(self):
        missing = OssHwpStep(self.parser, java=sys.executable, jar=str(self.root / "none.jar"))
        doc = with_fallback(StubSdk(ready=True), missing, oss_first=True)(self.src, **kw(self.src))
        self.assertEqual(doc["extensions"]["parseApi"]["conversion"]["engine"], "Hancom HwpSDK")
        self.assertEqual(doc["extensions"]["parseApi"]["hwpOss"]["code"], "HWP_OSS_NOT_INSTALLED")

    def test_keeps_derived_hwpx_beside_result_and_serves_it(self):
        results = self.root / "results"
        self.oss.artifact_dir = results
        args = kw(self.src)
        doc = self.oss(self.src, **args)
        art = doc["extensions"]["parseApi"]["conversion"]["derivedArtifact"]
        kept = results / (args["parse_result_id"] + ".hwpx")
        self.assertEqual((art["format"], art["sha256"], art["bytes"]), ("HWPX", sha256(kept), kept.stat().st_size))
        self.assertEqual(art["sha256"], doc["extensions"]["parseApi"]["conversion"]["derivedSha256"])
        env = {"parsedDocument": doc}
        response = hwp_oss.derived_hwpx_response(env, results, args["parse_result_id"])
        self.assertEqual(response.media_type, "application/hwp+zip")
        self.assertEqual(response.body, kept.read_bytes())
        self.assertEqual(response.headers["X-Source-Sha256"], sha256(self.src))
        self.assertEqual(response.headers["X-Derived-Sha256"], art["sha256"])
        kept.write_bytes(b"PK tampered")
        self.assert_api(lambda: hwp_oss.derived_hwpx_response(env, results, args["parse_result_id"]), "HWPX_INTEGRITY_FAILED")
        kept.unlink()
        self.assert_api(lambda: hwp_oss.derived_hwpx_response(env, results, args["parse_result_id"]), "HWPX_INTEGRITY_FAILED")
        self.assert_api(lambda: hwp_oss.derived_hwpx_response(env, results, "../x"), "HWPX_NOT_AVAILABLE")

    def test_no_artifact_dir_keeps_nothing(self):
        doc = self.oss(self.src, **kw(self.src))
        self.assertNotIn("derivedArtifact", doc["extensions"]["parseApi"]["conversion"])
        self.assertFalse((self.root / "results").exists())

    def test_sdk_only_and_failed_results_are_distinct_errors(self):
        sdk_doc = StubSdk(ready=True)(self.src, **kw(self.src))
        self.assert_api(lambda: hwp_oss.derived_hwpx_response({"parsedDocument": sdk_doc}, self.root, "prs-" + "0" * 32),
                        "HWPX_NOT_AVAILABLE")
        sdk_doc["extensions"]["parseApi"]["hwpOss"] = {"status": "FAILED", "code": "HWP_OSS_CONVERT_FAILED"}
        err = self.assert_api(lambda: hwp_oss.derived_hwpx_response({"parsedDocument": sdk_doc}, self.root, "prs-" + "0" * 32),
                              "HWP_OSS_CONVERT_FAILED")
        self.assertEqual(err.details, {"cause": "HWP_OSS_CONVERT_FAILED"})

    def assert_api(self, call, code):
        from notice_ai.api.errors import ApiError
        with self.assertRaises(ApiError) as ctx:
            call()
        self.assertEqual((ctx.exception.status, ctx.exception.code), (409, code))
        return ctx.exception


if __name__ == "__main__":
    unittest.main()
